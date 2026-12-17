package tv.own.owntv.core.parser

import java.io.FilterInputStream
import java.io.InputStream

/**
 * Sits between the (already gunzipped) XMLTV bytes and the XML parser, and does two things in the one
 * pass over each buffer the parser reads anyway:
 *
 * - **Caps text runs.** The pull parser gathers a whole text node in memory before it hands any of it
 *   over, so one enormous `<title>` would exhaust the heap before [XmltvParser] could truncate it. Bytes
 *   past [maxRunBytes] without a `<` are dropped here; the next `<` starts a new run. Markup is never
 *   touched — a tag that long is not XMLTV.
 * - **Notices the closing `</tv>`.** A relaxed parser closes the open elements of a file that simply
 *   stops as if it had ended properly, so the bytes are the only place a cut-off file can be told
 *   apart from a whole one. NUL bytes are skipped while matching, so UTF-16 files match too.
 */
internal class XmltvInputGuard(input: InputStream, private val maxRunBytes: Int) : FilterInputStream(input) {
    /** True once `</tv>` has been seen. */
    var sawClosingRootTag = false
        private set

    var bytesRead = 0L
        private set

    var bytesDropped = 0L
        private set

    private var run = 0
    // How far into CLOSE_ROOT the bytes have matched; CLOSE_ROOT.size means "now expect '>' or space".
    private var match = 0
    private val single = ByteArray(1)

    override fun read(): Int {
        while (true) {
            val n = read(single, 0, 1)
            if (n < 0) return -1
            if (n == 1) return single[0].toInt() and 0xff
        }
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (len == 0) return 0
        while (true) {
            val n = `in`.read(b, off, len)
            if (n <= 0) return n
            bytesRead += n
            var write = off
            var run = run
            var match = match
            val end = off + n
            for (i in off until end) {
                val c = b[i]
                if (c == LT) {
                    run = 0
                } else if (++run > maxRunBytes) {
                    continue // dropped: part of an over-long text run
                }
                b[write++] = c
                if (c != NUL && !sawClosingRootTag) match = advance(match, c)
            }
            this.run = run
            this.match = match
            val kept = write - off
            bytesDropped += n - kept
            if (kept > 0) return kept
            // Everything in this read was dropped: read on rather than report 0 bytes.
        }
    }

    private fun advance(match: Int, c: Byte): Int {
        if (match == CLOSE_ROOT.size) {
            if (c == GT || c == SPACE || c == TAB || c == CR || c == LF) {
                sawClosingRootTag = true
                return 0
            }
        } else if (c == CLOSE_ROOT[match]) {
            return match + 1
        }
        return if (c == LT) 1 else 0
    }

    override fun skip(n: Long): Long {
        // Skipped bytes would bypass the run and tag tracking; read them instead.
        var left = n
        val buf = ByteArray(minOf(n, 8192L).toInt().coerceAtLeast(1))
        while (left > 0) {
            val r = read(buf, 0, minOf(left, buf.size.toLong()).toInt())
            if (r < 0) break
            left -= r
        }
        return n - left
    }

    override fun markSupported(): Boolean = false

    private companion object {
        const val NUL: Byte = 0
        const val LT = '<'.code.toByte()
        const val GT = '>'.code.toByte()
        const val SPACE = ' '.code.toByte()
        const val TAB = '\t'.code.toByte()
        const val CR = '\r'.code.toByte()
        const val LF = '\n'.code.toByte()
        val CLOSE_ROOT = "</tv".toByteArray(Charsets.US_ASCII)
    }
}
