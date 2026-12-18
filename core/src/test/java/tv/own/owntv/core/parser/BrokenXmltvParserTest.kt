package tv.own.owntv.core.parser

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import tv.own.owntv.core.repository.EpgRepository
import tv.own.owntv.core.util.FriendlySyncFailure
import tv.own.owntv.core.util.classifySyncFailure
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.SequenceInputStream
import java.util.zip.GZIPOutputStream

/**
 * XMLTV that is cut off, enormous, wrongly encoded or not XMLTV at all. The parser runs on the JVM
 * through the test copy of android.util.Xml (KXmlParser, as on devices).
 */
class BrokenXmltvParserTest {

    private data class Programme(val channel: String, val start: Long, val stop: Long, val title: String, val desc: String?)

    private class Collected(val result: XmltvParseResult, val channels: List<String>, val programmes: List<Programme>)

    private fun parse(input: InputStream): Collected = runBlocking {
        val channels = ArrayList<String>()
        val programmes = ArrayList<Programme>()
        val result = XmltvParser.parse(
            input,
            onChannel = { id, _, _ -> channels.add(id) },
            onProgramme = { ch, start, stop, title, desc, _ -> programmes.add(Programme(ch, start, stop, title, desc)) },
        )
        Collected(result, channels, programmes)
    }

    private fun parse(xml: String): Collected = parse(ByteArrayInputStream(xml.toByteArray(Charsets.UTF_8)))

    private fun programme(i: Int, title: String = "Show $i", channel: String = "one") =
        """<programme start="202612170${i}00000 +0000" stop="202612170${i}30000 +0000" channel="$channel">""" +
            """<title>$title</title><desc>About $i</desc></programme>"""

    private val head = """<?xml version="1.0" encoding="UTF-8"?>
        |<tv generator-info-name="test">
        |<channel id="one"><display-name>One</display-name></channel>
        |""".trimMargin()

    private val whole = head + (1..5).joinToString("\n") { programme(it) } + "\n</tv>\n"

    @Test fun `a whole file is complete and fully delivered`() {
        val got = parse(whole)
        assertTrue(got.result.problem, got.result.complete)
        assertEquals(listOf("one"), got.channels)
        assertEquals((1..5).map { "Show $it" }, got.programmes.map { it.title })
        assertEquals("About 3", got.programmes[2].desc)
        assertEquals(5, got.result.programmes)
        assertEquals(1, got.result.channels)
    }

    @Test fun `a gzipped whole file is complete`() {
        val got = parse(ByteArrayInputStream(gzip(whole.toByteArray())))
        assertTrue(got.result.complete)
        assertEquals(5, got.programmes.size)
    }

    @Test fun `a file cut inside a title drops that programme and keeps the earlier ones`() {
        val cut = whole.substring(0, whole.indexOf("<title>Show 4</title>") + "<title>Sh".length)
        val got = parse(cut)
        assertFalse(got.result.complete)
        assertEquals(listOf("Show 1", "Show 2", "Show 3"), got.programmes.map { it.title })
        assertTrue(got.programmes.none { it.title == "Sh" })
    }

    @Test fun `a file cut inside a programme's attributes keeps the earlier ones`() {
        val cut = whole.substring(0, whole.indexOf("""channel="one"><title>Show 3""") - 10)
        val got = parse(cut)
        assertFalse(got.result.complete)
        assertEquals(listOf("Show 1", "Show 2"), got.programmes.map { it.title })
    }

    @Test fun `a file cut after a programme's description keeps the earlier ones`() {
        val cut = whole.substring(0, whole.indexOf("<desc>About 5</desc>") + "<desc>About 5</desc>".length)
        val got = parse(cut)
        assertFalse(got.result.complete)
        assertEquals((1..4).map { "Show $it" }, got.programmes.map { it.title })
    }

    @Test fun `a file missing only the closing tv tag is incomplete`() {
        val got = parse(whole.substringBefore("</tv>"))
        assertFalse(got.result.complete)
        // The last programme is the one a cut-off file may have been cut in, so it is held back.
        assertEquals((1..4).map { "Show $it" }, got.programmes.map { it.title })
    }

    @Test fun `a gzipped file cut short keeps the programmes read in full`() {
        val random = java.util.Random(42)
        val descs = (1..9).map { String(CharArray(5_000) { 'a' + random.nextInt(26) }) }
        val big = head + (1..9).joinToString("\n") {
            programme(it).replace("<desc>About $it</desc>", "<desc>${descs[it - 1]}</desc>")
        } + "\n</tv>\n"
        val gz = gzip(big.toByteArray())
        val got = parse(ByteArrayInputStream(gz.copyOf(gz.size * 2 / 3)))
        assertFalse(got.result.complete)
        assertTrue(got.programmes.size in 1..8)
        got.programmes.forEachIndexed { i, p ->
            assertEquals("Show ${i + 1}", p.title)
            assertEquals(descs[i], p.desc)
        }
    }

    @Test fun `an enormous title is truncated without running out of memory`() {
        // 256 MB of title, generated on the fly: buffered whole it would need half a gigabyte of chars.
        val giant = 256L shl 20
        val input = SequenceInputStream(
            java.util.Collections.enumeration(
                listOf(
                    ByteArrayInputStream((head + programme(1) + """<programme start="20261217020000 +0000" stop="20261217023000 +0000" channel="one"><title>""").toByteArray()),
                    RepeatingInputStream('a'.code.toByte(), giant),
                    ByteArrayInputStream(("</title><desc>Giant</desc></programme>\n" + programme(3) + "\n</tv>\n").toByteArray()),
                ),
            ),
        )
        val got = parse(input)
        assertTrue(got.result.problem, got.result.complete)
        assertEquals(3, got.programmes.size)
        assertEquals(XmltvParser.MAX_TITLE_CHARS, got.programmes[1].title.length)
        assertTrue(got.programmes[1].title.all { it == 'a' })
        assertEquals("Giant", got.programmes[1].desc)
        assertEquals("Show 3", got.programmes[2].title)
    }

    @Test fun `long title and description are capped`() {
        val title = "T".repeat(5_000)
        val desc = "d".repeat(25_000)
        val xml = head + """<programme start="20261217010000 +0000" stop="20261217013000 +0000" channel="one">""" +
            "<title>$title</title><desc>$desc</desc></programme></tv>"
        val got = parse(xml)
        assertTrue(got.result.complete)
        assertEquals(XmltvParser.MAX_TITLE_CHARS, got.programmes.single().title.length)
        assertEquals(XmltvParser.MAX_DESC_CHARS, got.programmes.single().desc!!.length)
    }

    @Test fun `a title cap never splits a surrogate pair`() {
        val title = "a".repeat(XmltvParser.MAX_TITLE_CHARS - 1) + "\uD83D\uDCFA" + "tail"
        val xml = head + """<programme start="20261217010000 +0000" stop="20261217013000 +0000" channel="one">""" +
            "<title>$title</title></programme></tv>"
        val got = parse(xml)
        val kept = got.programmes.single().title
        assertEquals(XmltvParser.MAX_TITLE_CHARS - 1, kept.length)
        assertFalse(Character.isHighSurrogate(kept.last()))
    }

    @Test fun `an unknown encoding yields nothing and says why`() {
        val xml = """<?xml version="1.0" encoding="x-no-such-charset"?><tv>""" + programme(1) + "</tv>"
        val got = parse(xml)
        assertFalse(got.result.complete)
        assertTrue(got.programmes.isEmpty())
        assertTrue(got.channels.isEmpty())
    }

    @Test fun `an empty file is incomplete`() {
        val got = parse("")
        assertFalse(got.result.complete)
        assertEquals("empty file", got.result.problem)
        assertTrue(got.programmes.isEmpty())
    }

    @Test fun `an HTML error page is not a guide`() {
        val got = parse("<!DOCTYPE html><html><head><title>502 Bad Gateway</title></head><body><h1>502</h1></body></html>")
        assertFalse(got.result.complete)
        assertTrue(got.programmes.isEmpty())
        assertTrue(got.channels.isEmpty())
    }

    @Test fun `invalid times skip only that programme`() {
        val xml = head +
            programme(1) +
            """<programme start="garbage" stop="20261217013000 +0000" channel="one"><title>Bad start</title></programme>""" +
            """<programme start="20261217013000 +0000" stop="" channel="one"><title>No stop</title></programme>""" +
            """<programme start="20261217013000 +0000" stop="20261217010000 +0000" channel="one"><title>Backwards</title></programme>""" +
            """<programme channel="one"><title>No times</title></programme>""" +
            programme(2) + "</tv>"
        val got = parse(xml)
        assertTrue(got.result.complete)
        assertEquals(listOf("Show 1", "Show 2"), got.programmes.map { it.title })
    }

    @Test fun `a UTF-16 file is still recognised as complete`() {
        val got = parse(ByteArrayInputStream(whole.replace("UTF-8", "UTF-16").toByteArray(Charsets.UTF_16)))
        assertTrue(got.result.problem, got.result.complete)
        assertEquals(5, got.programmes.size)
    }

    @Test fun `an incomplete guide is reported as a malformed guide`() {
        val e = EpgRepository.IncompleteGuideException("no closing </tv> (truncated or not XMLTV)")
        assertEquals(FriendlySyncFailure.MalformedGuide, classifySyncFailure(e.message, online = true))
        assertNull(XmltvParseResult(1, 1, null).problem)
    }

    @Test fun `the guard drops only over-long runs`() {
        val text = "<a>" + "b".repeat(50) + "</a><c>" + "d".repeat(5) + "</c>"
        val guard = XmltvInputGuard(ByteArrayInputStream(text.toByteArray()), 10)
        val out = guard.readBytes().toString(Charsets.US_ASCII)
        assertEquals("<a>" + "b".repeat(8) + "</a><c>" + "d".repeat(5) + "</c>", out)
        assertEquals(42L, guard.bytesDropped)
        assertFalse(guard.sawClosingRootTag)
    }

    private fun gzip(bytes: ByteArray): ByteArray =
        ByteArrayOutputStream().also { bos -> GZIPOutputStream(bos).use { it.write(bytes) } }.toByteArray()

    /** [length] copies of [byte], produced on demand. */
    private class RepeatingInputStream(private val byte: Byte, private var length: Long) : InputStream() {
        override fun read(): Int = if (length-- > 0) byte.toInt() else -1
        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (length <= 0) return -1
            val n = minOf(len.toLong(), length).toInt()
            java.util.Arrays.fill(b, off, off + n, byte)
            length -= n
            return n
        }
    }
}
