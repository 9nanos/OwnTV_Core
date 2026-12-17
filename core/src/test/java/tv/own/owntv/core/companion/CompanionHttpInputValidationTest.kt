package tv.own.owntv.core.companion

import java.io.ByteArrayInputStream
import java.io.EOFException
import java.io.InputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.fail
import org.junit.Test
import tv.own.owntv.core.companion.CompanionHttpProtocol.BadRequestException

/**
 * Hostile or broken input to the companion listener. Anything on the LAN can reach it before a PIN
 * is checked, so every case here must end in a refusal the server can answer, never in an exception
 * that escapes the request (which kills the app) or in unbounded buffering.
 */
class CompanionHttpInputValidationTest {

    private val protocol = CompanionHttpProtocol

    private fun stream(text: String): InputStream = ByteArrayInputStream(text.toByteArray(Charsets.UTF_8))

    private fun assertBadRequest(block: () -> Unit) {
        try {
            block()
            fail("Expected BadRequestException")
        } catch (_: BadRequestException) {
        }
    }

    // ---- Content-Length ----

    @Test
    fun `negative content length is a bad request, not a crash`() {
        assertBadRequest { protocol.readBody(stream("pin=1"), mapOf("content-length" to "-1"), 1024) }
        assertBadRequest { protocol.readBody(stream(""), mapOf("content-length" to "-9223372036854775808"), 1024) }
    }

    @Test
    fun `non numeric content length is a bad request`() {
        for (value in listOf("abc", "", " ", "1.5", "+5", "0x10", "1e3", "5 5", "١٢")) {
            assertBadRequest { protocol.readBody(stream("hello"), mapOf("content-length" to value), 1024) }
        }
    }

    @Test
    fun `content length beyond a long is a bad request`() {
        assertBadRequest { protocol.readBody(stream(""), mapOf("content-length" to "99999999999999999999"), 1024) }
    }

    @Test
    fun `huge but valid content length is refused as too large without allocating`() {
        assertNull(protocol.readBody(stream(""), mapOf("content-length" to "999999999999999999"), 1024))
    }

    @Test
    fun `missing content length reads an empty body`() {
        assertEquals("", protocol.readBody(stream("ignored"), emptyMap(), 1024))
    }

    @Test
    fun `valid content length reads exactly that many bytes`() {
        assertEquals("pin=123456", protocol.readBody(stream("pin=123456EXTRA"), mapOf("content-length" to "10"), 1024))
        assertEquals("", protocol.readBody(stream("x"), mapOf("content-length" to "0"), 1024))
    }

    @Test(expected = EOFException::class)
    fun `body shorter than its content length still throws EOF`() {
        protocol.readBody(stream("abc"), mapOf("content-length" to "10"), 1024)
    }

    @Test
    fun `body over the limit returns null`() {
        assertNull(protocol.readBody(stream("x".repeat(20)), mapOf("content-length" to "20"), 10))
    }

    // ---- lines and headers ----

    @Test
    fun `readLine strips CRLF and returns null at end of stream`() {
        val input = stream("GET / HTTP/1.1\r\nHost: tv\n")
        assertEquals("GET / HTTP/1.1", protocol.readLine(input))
        assertEquals("Host: tv", protocol.readLine(input))
        assertNull(protocol.readLine(input))
    }

    @Test
    fun `endless line is refused instead of buffered`() {
        val endless = object : InputStream() {
            override fun read(): Int = 'a'.code
        }
        assertBadRequest { protocol.readLine(endless) }
    }

    @Test
    fun `line exactly at the limit is accepted`() {
        val line = "a".repeat(CompanionHttpProtocol.MAX_LINE_BYTES)
        assertEquals(line, protocol.readLine(stream("$line\r\n")))
    }

    @Test
    fun `headers are lower-cased and trimmed`() {
        val headers = protocol.readHeaders(stream("Content-Length: 5\r\nX-Companion-Pin:  123456 \r\nbogus\r\n\r\nbody"))
        assertEquals("5", headers["content-length"])
        assertEquals("123456", headers["x-companion-pin"])
        assertEquals(2, headers.size)
    }

    @Test
    fun `too many headers are refused`() {
        val many = (0..CompanionHttpProtocol.MAX_HEADER_LINES).joinToString("") { "X-$it: v\r\n" } + "\r\n"
        assertBadRequest { protocol.readHeaders(stream(many)) }
    }

    @Test
    fun `header count at the limit is accepted`() {
        val atLimit = (1..CompanionHttpProtocol.MAX_HEADER_LINES).joinToString("") { "X-$it: v\r\n" } + "\r\n"
        assertEquals(CompanionHttpProtocol.MAX_HEADER_LINES, protocol.readHeaders(stream(atLimit)).size)
    }

    @Test
    fun `conflicting content lengths are refused`() {
        assertBadRequest { protocol.readHeaders(stream("Content-Length: 5\r\nContent-Length: 6\r\n\r\n")) }
    }

    @Test
    fun `repeated identical content length is accepted`() {
        assertEquals("5", protocol.readHeaders(stream("Content-Length: 5\r\ncontent-length: 5\r\n\r\n"))["content-length"])
    }

    @Test
    fun `negative content length from the wire reaches readBody as a bad request`() {
        val input = stream("Content-Length: -1\r\n\r\npin=000000")
        val headers = protocol.readHeaders(input)
        assertBadRequest { protocol.readBody(input, headers, CompanionHttpProtocol.FORM_BODY_LIMIT) }
    }
}
