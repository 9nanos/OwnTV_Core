package tv.own.owntv.core.sync.local

import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import org.junit.Assert.assertArrayEquals
import org.junit.Test

/** The far side of a local sync is another device on the network; its answers must be bounded. */
class LocalSyncClientBoundsTest {

    @Test
    fun `reads a response within the limit`() {
        val bytes = ByteArray(40_000) { (it % 251).toByte() }
        assertArrayEquals(bytes, LocalSyncClient.readBounded(ByteArrayInputStream(bytes), 40_000))
    }

    @Test(expected = IOException::class)
    fun `refuses a response over the limit`() {
        LocalSyncClient.readBounded(ByteArrayInputStream(ByteArray(1025)), 1024)
    }

    @Test(expected = IOException::class)
    fun `refuses an endless response instead of buffering it`() {
        val endless = object : InputStream() {
            override fun read(): Int = 0
            override fun read(b: ByteArray, off: Int, len: Int): Int = len
        }
        LocalSyncClient.readBounded(endless, LocalSyncClient.SMALL_RESPONSE_LIMIT)
    }
}
