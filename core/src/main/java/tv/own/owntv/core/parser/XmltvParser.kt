package tv.own.owntv.core.parser

import android.os.SystemClock
import android.util.Log
import android.util.Xml
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.xmlpull.v1.XmlPullParser
import java.io.InputStream
import java.io.PushbackInputStream
import java.util.zip.GZIPInputStream

/**
 * Streaming XMLTV guide parser. XMLTV files are large (and often gzipped), so this pulls events with
 * [XmlPullParser] and pushes each `<channel>` / `<programme>` to a callback instead of building a
 * tree — the caller stores them in chunks and filters to a time window.
 */
object XmltvParser {
    private const val TAG = "XmltvParser"
    private const val STREAM_LOG_ITEM_STEP = 10_000

    /** Longest title kept; anything past it is dropped as it is read. Real titles are far shorter. */
    internal const val MAX_TITLE_CHARS = 1_000

    /** Longest description kept. Real ones run to a few hundred characters. */
    internal const val MAX_DESC_CHARS = 10_000

    /** Longest text kept for every other element (display name, category, episode, rating…). */
    internal const val MAX_TEXT_CHARS = 1_000

    /**
     * Longest run of bytes without a `<` that reaches the XML parser. The parser collects a whole text
     * node in memory before [readText] sees any of it, so a cap in [readText] alone cannot stop a
     * multi-gigabyte "title" from exhausting the heap. A real XMLTV file never comes near this.
     */
    internal const val MAX_TEXT_RUN_BYTES = 1 shl 20

    /** Thrown by [readText] when the input ends inside the element being read. */
    private object InputEndedInsideElement : Exception() {
        override fun fillInStackTrace(): Throwable = this
    }

    /**
     * Parse an XMLTV stream. [onChannel] gets (id, displayName, iconUrl — the feed's `<icon src>`
     * channel logo, null when absent or not an http(s) URL); [onProgramme] gets
     * (channelId, startMs, stopMs, title, description, details — the optional [EpgDetails]). If
     * [channelFilter] is present, programmes whose normalized channel id is not in the set are skipped
     * before child parsing. Gzip is detected from the magic bytes.
     *
     * Broken input never throws here (cancellation and the callbacks' own exceptions still do): a
     * file that ends early keeps every programme read in full and drops the one it was cut in, an
     * unknown encoding or an HTML error page yields nothing, and over-long text is truncated. The
     * result says whether the file was complete XMLTV — the caller decides what an incomplete one
     * is worth (a partial guide is still stored, but must not replace a complete cache or prune).
     */
    suspend fun parse(
        input: InputStream,
        onChannel: suspend (id: String, displayName: String?, iconUrl: String?) -> Unit,
        onProgramme: suspend (channelId: String, startMs: Long, stopMs: Long, title: String, description: String?, details: EpgDetails) -> Unit,
        channelFilter: Set<String>? = null,
    ): XmltvParseResult {
        val startedAt = SystemClock.elapsedRealtime()
        var lastLogAt = startedAt
        var lastParseOrReadMs = 0L
        var lastCallbackMs = 0L
        var channels = 0
        var programmes = 0
        val normalizedFilter = channelFilter?.mapTo(HashSet(channelFilter.size)) { it.trim().lowercase() }
        val seenChannelIds = HashSet<String>()
        val metrics = ParseMetrics()
        val ctx = currentCoroutineContext()
        val parser = Xml.newPullParser()
        val guard: XmltvInputGuard
        try {
            guard = XmltvInputGuard(maybeGunzip(input), MAX_TEXT_RUN_BYTES)
            parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false)
            // Relaxed mode: real-world XMLTV feeds are frequently malformed (mismatched/unclosed tags, stray or
            // unescaped &/< characters). KXmlParser's relaxed mode tolerates these instead of throwing
            // "END_TAG expected …" and aborting the whole sync over a single bad tag.
            runCatching { parser.setFeature("http://xmlpull.org/v1/doc/features.html#relaxed", true) }
            // Reads the XML declaration: an encoding the device does not know fails right here.
            parser.setInput(guard, null)
        } catch (e: Exception) {
            Log.w(TAG, "parse could not start — unreadable stream or unknown encoding", e)
            return XmltvParseResult(0, 0, "unreadable stream or unknown encoding: ${e.message}")
        }
        Log.d(TAG, "parse start channelFilterSize=${normalizedFilter?.size ?: 0}")

        // A programme is handed on only once the next one starts or the file is known to be complete:
        // a cut-off file is closed by the relaxed parser as though it were whole, so the programme it
        // was cut in would otherwise arrive looking complete, with a cut-off title.
        val pending = PendingProgramme()
        var stoppedOnError: Exception? = null
        var event = parser.eventType
        while (event != XmlPullParser.END_DOCUMENT) {
            ctx.ensureActive()
            if (event == XmlPullParser.START_TAG) {
                when (parser.name) {
                    // A single bad <channel>/<programme> is skipped, not fatal — keep parsing the rest.
                    "channel" -> if (readChannel(parser, onChannel, metrics, normalizedFilter, seenChannelIds)) channels++
                    "programme" -> {
                        if (pending.present) {
                            pending.deliver(onProgramme, metrics)
                            programmes++
                        }
                        readProgramme(parser, pending, metrics, normalizedFilter)
                    }
                }
                val items = channels + programmes + metrics.skippedProgrammes + metrics.duplicateChannelsSkipped
                if (items > 0 && items % STREAM_LOG_ITEM_STEP == 0) {
                    val now = SystemClock.elapsedRealtime()
                    val parseOrReadDelta = metrics.parseOrReadMs - lastParseOrReadMs
                    val callbackDelta = metrics.callbackMs - lastCallbackMs
                    Log.d(
                        TAG,
                        "parse progress items=$items channels=$channels programmes=$programmes skipped=${metrics.skippedProgrammes} " +
                            "duplicateChannelsSkipped=${metrics.duplicateChannelsSkipped} " +
                            "channelFilterHit=${metrics.channelFilterHit} channelFilterMiss=${metrics.channelFilterMiss} " +
                            "programmeFilterHit=${metrics.programmeFilterHit} programmeFilterMiss=${metrics.programmeFilterMiss} " +
                            "deltaMs=${now - lastLogAt} " +
                            "parseOrReadMs=$parseOrReadDelta callbackMs=$callbackDelta " +
                            "totalParseOrReadMs=${metrics.parseOrReadMs} totalCallbackMs=${metrics.callbackMs} " +
                            "totalMs=${now - startedAt}",
                    )
                    lastLogAt = now
                    lastParseOrReadMs = metrics.parseOrReadMs
                    lastCallbackMs = metrics.callbackMs
                }
            }
            ctx.ensureActive()
            event = try {
                parser.next()
            } catch (e: Exception) {
                stoppedOnError = e // unrecoverable position → stop, keep what we have
                break
            }
        }
        // Whole means: the parser reached the end on its own, and the bytes held the closing </tv>. A
        // file cut short, an HTML error page and an empty body all lack it.
        val problem = when {
            stoppedOnError != null -> "stopped at an unreadable position: ${stoppedOnError.message}"
            !guard.sawClosingRootTag -> if (guard.bytesRead == 0L) "empty file" else "no closing </tv> (truncated or not XMLTV)"
            else -> null
        }
        // The last programme is kept unless the file ended without its closing tags: then it is the one
        // the file was cut in. After a read error it was complete — the one being read was dropped.
        if (pending.present && (problem == null || stoppedOnError != null)) {
            pending.deliver(onProgramme, metrics)
            programmes++
        }
        if (guard.bytesDropped > 0) Log.w(TAG, "parse dropped ${guard.bytesDropped} bytes of over-long text")
        if (problem != null) Log.w(TAG, "parse incomplete: $problem", stoppedOnError)
        Log.d(
            TAG,
            "parse end channels=$channels programmes=$programmes skipped=${metrics.skippedProgrammes} " +
                "duplicateChannelsSkipped=${metrics.duplicateChannelsSkipped} " +
                "channelFilterHit=${metrics.channelFilterHit} channelFilterMiss=${metrics.channelFilterMiss} " +
                "programmeFilterHit=${metrics.programmeFilterHit} programmeFilterMiss=${metrics.programmeFilterMiss} " +
                "parseOrReadMs=${metrics.parseOrReadMs} " +
                "callbackMs=${metrics.callbackMs} totalMs=${SystemClock.elapsedRealtime() - startedAt}",
        )
        return XmltvParseResult(channels, programmes, problem)
    }

    /**
     * Read the text content of the element the parser is currently positioned on (a START_TAG), tolerating
     * child elements (their markup is skipped) until the matching END_TAG. Replaces [XmlPullParser.nextText],
     * which throws "END_TAG expected" the moment an element contains anything other than plain text.
     */
    private suspend fun readText(parser: XmlPullParser, maxChars: Int = MAX_TEXT_CHARS): String {
        val ctx = currentCoroutineContext()
        val sb = StringBuilder()
        var depth = 1 // we're inside the element whose START_TAG we're on
        while (depth > 0) {
            ctx.ensureActive()
            val ev = parser.next()
            when (ev) {
                XmlPullParser.TEXT -> if (depth == 1) parser.text?.let { appendCapped(sb, it, maxChars) }
                XmlPullParser.START_TAG -> depth++
                XmlPullParser.END_TAG -> depth-- // hitting 0 consumes this element's own END_TAG
                XmlPullParser.END_DOCUMENT -> throw InputEndedInsideElement // cut off mid-text: not this element's whole text
            }
        }
        return sb.toString()
    }

    /** Appends [text] up to [maxChars] in all; past it the text is dropped, never buffered. */
    private fun appendCapped(sb: StringBuilder, text: String, maxChars: Int) {
        val room = maxChars - sb.length
        if (room <= 0) return
        if (text.length <= room) {
            sb.append(text)
            return
        }
        // Never end on half a surrogate pair.
        val end = if (Character.isHighSurrogate(text[room - 1])) room - 1 else room
        sb.append(text, 0, end)
    }

    private suspend fun readChannel(
        parser: XmlPullParser,
        onChannel: suspend (String, String?, String?) -> Unit,
        metrics: ParseMetrics,
        channelFilter: Set<String>?,
        seenChannelIds: MutableSet<String>,
    ): Boolean {
        val parseStart = SystemClock.elapsedRealtime()
        val ctx = currentCoroutineContext()
        val startDepth = parser.depth
        val id = parser.getAttributeValue(null, "id").orEmpty()
        val key = id.trim().lowercase()
        val trackedKey = key.isNotEmpty()
        if (trackedKey && !seenChannelIds.add(key)) {
            skipElement(parser, startDepth)
            metrics.parseOrReadMs += SystemClock.elapsedRealtime() - parseStart
            metrics.duplicateChannelsSkipped++
            return false
        }
        var displayName: String? = null
        // XMLTV `<icon src="…"/>` — the feed's own channel logo. Kept only when it looks like an http(s)
        // URL: some feeds put local paths or junk here, and a non-loadable value would blank the logo.
        var iconUrl: String? = null
        try {
            while (true) {
                ctx.ensureActive()
                when (parser.next()) {
                    XmlPullParser.START_TAG -> {
                        if (parser.name == "display-name" && displayName == null) {
                            displayName = readText(parser).trim().takeIf { it.isNotBlank() }
                        } else if (parser.name == "icon" && iconUrl == null) {
                            iconUrl = parser.getAttributeValue(null, "src")?.trim()
                                ?.takeIf { it.startsWith("http://", true) || it.startsWith("https://", true) }
                        }
                    }
                    XmlPullParser.END_TAG -> if (parser.name == "channel") break
                    XmlPullParser.END_DOCUMENT -> throw InputEndedInsideElement
                }
            }
        } catch (c: kotlin.coroutines.cancellation.CancellationException) {
            throw c
        } catch (e: InputEndedInsideElement) {
            // The file ended inside this <channel>: its name may be cut off, so it is not kept.
            if (trackedKey) seenChannelIds.remove(key)
            metrics.parseOrReadMs += SystemClock.elapsedRealtime() - parseStart
            return false
        } catch (e: Exception) {
            if (trackedKey) seenChannelIds.remove(key)
            recoverElement(parser, startDepth)
            Log.w(TAG, "Skipping malformed <channel> element", e)
            metrics.parseOrReadMs += SystemClock.elapsedRealtime() - parseStart
            return false
        }
        metrics.parseOrReadMs += SystemClock.elapsedRealtime() - parseStart
        if (id.isNotBlank()) {
            if (channelFilter != null) {
                if (key in channelFilter) {
                    metrics.channelFilterHit++
                } else {
                    metrics.channelFilterMiss++
                }
            }
            val callbackStart = SystemClock.elapsedRealtime()
            try {
                onChannel(id, displayName, iconUrl)
            } finally {
                metrics.callbackMs += SystemClock.elapsedRealtime() - callbackStart
            }
            return true
        }
        return false
    }

    /**
     * Reads one `<programme>` into [pending] (left empty when it is skipped, malformed, cut off or has
     * no usable channel/times). The caller hands it on — see [PendingProgramme].
     */
    private suspend fun readProgramme(
        parser: XmlPullParser,
        pending: PendingProgramme,
        metrics: ParseMetrics,
        channelFilter: Set<String>?,
    ) {
        val parseStart = SystemClock.elapsedRealtime()
        val ctx = currentCoroutineContext()
        val startDepth = parser.depth
        val channelId = parser.getAttributeValue(null, "channel").orEmpty()
        if (channelFilter != null) {
            val normalizedChannelId = channelId.trim().lowercase()
            if (normalizedChannelId !in channelFilter) {
                skipElement(parser, startDepth)
                metrics.parseOrReadMs += SystemClock.elapsedRealtime() - parseStart
                metrics.skippedProgrammes++
                metrics.programmeFilterMiss++
                return
            }
            metrics.programmeFilterHit++
        }
        val startMs = parseTime(parser.getAttributeValue(null, "start"))
        val stopMs = parseTime(parser.getAttributeValue(null, "stop"))
        var title = ""
        var desc: String? = null
        // The details line. Created only when a programme has an element other than title/desc:
        // most feeds carry none, and the guide reader must stay as fast for them as before.
        var details: DetailReader? = null
        try {
            while (true) {
                ctx.ensureActive()
                when (parser.next()) {
                    XmlPullParser.START_TAG -> when (parser.name) {
                        "title" -> if (title.isBlank()) title = readText(parser, MAX_TITLE_CHARS).trim()
                        "desc" -> if (desc == null) desc = EpgText.clean(readText(parser, MAX_DESC_CHARS))
                        else -> (details ?: DetailReader().also { details = it }).start(parser)
                    }
                    XmlPullParser.END_TAG -> when (parser.name) {
                        "programme" -> break
                        "rating" -> details?.inRating = false
                    }
                    XmlPullParser.END_DOCUMENT -> throw InputEndedInsideElement
                }
            }
        } catch (c: kotlin.coroutines.cancellation.CancellationException) {
            throw c
        } catch (e: InputEndedInsideElement) {
            // The file ended inside this <programme>: whatever was read of it is incomplete.
            metrics.parseOrReadMs += SystemClock.elapsedRealtime() - parseStart
            return
        } catch (e: Exception) {
            recoverElement(parser, startDepth)
            Log.w(TAG, "Skipping malformed <programme> element", e)
            metrics.parseOrReadMs += SystemClock.elapsedRealtime() - parseStart
            return
        }
        metrics.parseOrReadMs += SystemClock.elapsedRealtime() - parseStart
        if (channelId.isNotBlank() && startMs > 0 && stopMs > startMs) {
            pending.set(channelId, startMs, stopMs, title.ifBlank { "—" }, desc, details?.result() ?: EpgDetails.NONE)
        }
    }

    /**
     * The one programme read but not yet handed on. Reused, so holding it back costs no allocation.
     */
    private class PendingProgramme {
        var present = false
            private set
        private var channelId = ""
        private var startMs = 0L
        private var stopMs = 0L
        private var title = ""
        private var desc: String? = null
        private var details: EpgDetails = EpgDetails.NONE

        fun set(channelId: String, startMs: Long, stopMs: Long, title: String, desc: String?, details: EpgDetails) {
            this.channelId = channelId
            this.startMs = startMs
            this.stopMs = stopMs
            this.title = title
            this.desc = desc
            this.details = details
            present = true
        }

        suspend fun deliver(onProgramme: suspend (String, Long, Long, String, String?, EpgDetails) -> Unit, metrics: ParseMetrics) {
            present = false
            val callbackStart = SystemClock.elapsedRealtime()
            try {
                onProgramme(channelId, startMs, stopMs, title, desc, details)
            } finally {
                metrics.callbackMs += SystemClock.elapsedRealtime() - callbackStart
            }
        }
    }

    /** Collects one programme's optional details; each field keeps the first value the feed gives. */
    private class DetailReader {
        private var categories: ArrayList<String>? = null
        private var year: Int? = null
        private var rating: String? = null
        private var ratingSystem: String? = null
        var inRating = false
        private var lengthMin: Int? = null
        private var episode: String? = null

        suspend fun start(parser: XmlPullParser) {
            when (parser.name) {
                "category" -> {
                    val list = categories ?: ArrayList<String>(2).also { categories = it }
                    if (list.size < EpgDetails.MAX_CATEGORIES * 2) list.add(readText(parser))
                }
                "date" -> if (year == null) year = XmltvDetailRules.year(readText(parser))
                "rating" -> if (rating == null) {
                    inRating = true
                    ratingSystem = parser.getAttributeValue(null, "system")
                }
                // <value> also sits inside <star-rating>; only the age rating's is wanted.
                "value" -> if (inRating && rating == null) rating = XmltvDetailRules.rating(ratingSystem, readText(parser))
                "length" -> if (lengthMin == null) {
                    val units = parser.getAttributeValue(null, "units")
                    lengthMin = XmltvDetailRules.lengthMinutes(readText(parser), units)
                }
                "episode-num" -> {
                    val system = parser.getAttributeValue(null, "system")
                    val parsed = XmltvDetailRules.episode(system, readText(parser))
                    // xmltv_ns is normalised ("S1 E3"), so it wins over a broadcaster's own form.
                    if (parsed != null && (episode == null || system.equals("xmltv_ns", true))) episode = parsed
                }
            }
        }

        fun result(): EpgDetails =
            if (categories == null && year == null && rating == null && lengthMin == null && episode == null) {
                EpgDetails.NONE
            } else {
                EpgDetails(categories?.let(XmltvDetailRules::categories), year, rating, lengthMin, episode)
            }
    }


    private suspend fun skipElement(parser: XmlPullParser, startDepth: Int) {
        val ctx = currentCoroutineContext()
        var depth = parser.depth
        while (depth >= startDepth) {
            ctx.ensureActive()
            val event = try {
                parser.next()
            } catch (_: Exception) {
                return
            }
            when (event) {
                XmlPullParser.START_TAG -> depth++
                XmlPullParser.END_TAG -> {
                    depth--
                    if (depth < startDepth) return
                }
                XmlPullParser.END_DOCUMENT -> return
            }
        }
    }

    private suspend fun recoverElement(parser: XmlPullParser, startDepth: Int) {
        val ctx = currentCoroutineContext()
        var depth = parser.depth
        while (depth >= startDepth) {
            ctx.ensureActive()
            val event = try {
                parser.next()
            } catch (_: Exception) {
                return
            }
            when (event) {
                XmlPullParser.START_TAG -> depth++
                XmlPullParser.END_TAG -> {
                    depth--
                    if (depth < startDepth) return
                }
                XmlPullParser.END_DOCUMENT -> return
            }
        }
    }

    /**
     * XMLTV time is `yyyyMMddHHmmss` optionally followed by a ` +0000` style offset.
     * See [parseXmltvTime] — this used to build a `SimpleDateFormat` per timestamp, which is two
     * per programme and ~200,000 on a large guide.
     */
    private fun parseTime(raw: String?): Long = parseXmltvTime(raw)

    private fun maybeGunzip(input: InputStream): InputStream {
        val pb = PushbackInputStream(input, 2)
        val sig = ByteArray(2)
        val n = pb.read(sig, 0, 2)
        if (n > 0) pb.unread(sig, 0, n)
        val gzipped = n == 2 && sig[0] == 0x1f.toByte() && sig[1] == 0x8b.toByte()
        return if (gzipped) GZIPInputStream(pb) else pb
    }

    private data class ParseMetrics(
        var parseOrReadMs: Long = 0L,
        var callbackMs: Long = 0L,
        var skippedProgrammes: Int = 0,
        var channelFilterHit: Int = 0,
        var channelFilterMiss: Int = 0,
        var programmeFilterHit: Int = 0,
        var programmeFilterMiss: Int = 0,
        var duplicateChannelsSkipped: Int = 0,
    )
}
