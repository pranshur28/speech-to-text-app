package com.speechtotext.keyboard

import android.os.Looper
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class DictationSessionTest : DictationSession.Listener {
    private val main = shadowOf(Looper.getMainLooper())
    private val input = LinkedBlockingQueue<Int>()
    private val reading = LinkedBlockingQueue<Boolean>()
    private val released = CountDownLatch(1)
    private val requested = CountDownLatch(1)
    private val flushed = CountDownLatch(1)
    private val cancelled = CountDownLatch(1)
    private val outputs = LinkedBlockingQueue<Any>()
    private lateinit var callbacks: WebSocketListener
    private lateinit var session: DictationSession
    private var listening = false
    private var levels = 0
    private val results = mutableListOf<String>()

    override fun onListening() { listening = true }
    override fun onLevel(level: Float) { levels++ }
    override fun onTranscript(event: TranscriptEvent) { results.add(event.text) }
    override fun onFinished(error: String?) { results.add(error ?: "done") }

    private val mic = object : Microphone {
        override fun start() {}
        override fun read(frame: ByteArray): Int {
            reading.add(true)
            val value = input.poll(5, TimeUnit.SECONDS) ?: error("test frame timeout")
            frame.fill(value.toByte())
            return frame.size
        }
        override fun close() { released.countDown() }
    }

    private val socket = object : WebSocket {
        override fun request() = Request.Builder().url("https://example.invalid").build()
        override fun queueSize() = 0L
        override fun send(bytes: ByteString) = outputs.add(bytes)
        override fun send(text: String): Boolean {
            outputs.add(text)
            flushed.countDown()
            return true
        }
        override fun close(code: Int, reason: String?) = true
        override fun cancel() { cancelled.countDown() }
    }

    private fun open() {
        callbacks.onOpen(socket, Response.Builder().request(socket.request()).protocol(Protocol.HTTP_1_1)
            .code(101).message("Switching Protocols").build())
    }

    private fun begin(engine: SttEngine = SttEngine.FLUX) {
        session = DictationSession({ "fake" }, engine, this, { mic }) { _, listener ->
            callbacks = listener
            requested.countDown()
            socket
        }
        session.start()
        assertTrue(requested.await(5, TimeUnit.SECONDS))
        assertEquals(true, reading.poll(5, TimeUnit.SECONDS))
    }

    // Wait until the capture loop has processed this frame and requested the next.
    private fun frame(value: Int) {
        input.add(value)
        assertEquals(true, reading.poll(5, TimeUnit.SECONDS))
    }

    private fun stopWithLastFrame(value: Int) {
        session.stop()
        input.add(value)
        assertTrue(released.await(5, TimeUnit.SECONDS))
    }

    private fun assertSent(count: Int, engine: SttEngine) {
        assertTrue(flushed.await(5, TimeUnit.SECONDS))
        for (value in 1..count) {
            assertArrayEquals(ByteArray(DeepgramProtocol.CHUNK_BYTES) { value.toByte() },
                (outputs.remove() as ByteString).toByteArray())
        }
        assertEquals(DeepgramProtocol.flushMessage(engine), outputs.remove())
        assertTrue(outputs.isEmpty())
    }

    @After fun cleanup() {
        session.cancel()
        input.offer(0)
    }

    @Test fun `capture and levels precede handshake and backlog is sent before live frames exactly once`() {
        begin()
        frame(1)
        frame(2)
        main.idle()
        assertTrue(listening)
        assertEquals(2, levels)
        assertTrue(outputs.isEmpty())
        open()
        frame(3)
        stopWithLastFrame(4)
        assertSent(4, SttEngine.FLUX)
        callbacks.onMessage(socket, """{"type":"TurnInfo","event":"EndOfTurn","trigger":"manual","transcript":"first words"}""")
        main.idle()
        assertEquals(listOf("first words", "done"), results)
    }

    @Test fun `short speech stopped before open releases mic and waits for Nova before flushing`() {
        begin(SttEngine.NOVA)
        frame(1)
        stopWithLastFrame(2)
        main.idleFor(Duration.ofSeconds(4))
        assertTrue(outputs.isEmpty())
        assertTrue(results.isEmpty())
        open()
        assertSent(2, SttEngine.NOVA)
    }

    @Test fun `cancel while connecting discards all buffered speech even on late open`() {
        begin()
        frame(1)
        session.cancel()
        input.add(2)
        assertTrue(released.await(5, TimeUnit.SECONDS))
        open()
        main.idle()
        assertTrue(outputs.isEmpty())
        assertTrue(results.isEmpty())
        assertFalse(listening)
    }

    @Test fun `connection timeout wakes early stop and never replays to a late socket`() {
        begin()
        stopWithLastFrame(1)
        main.idleFor(Duration.ofSeconds(11))
        assertTrue(cancelled.await(5, TimeUnit.SECONDS))
        open()
        assertTrue(results.single().contains("timed out"))
        assertTrue(outputs.isEmpty())
    }

    @Test fun `buffer limit fails explicitly without dropping the beginning or sending a partial recording`() {
        begin()
        for (i in 1..125) frame(i)
        input.add(126)
        assertTrue(released.await(5, TimeUnit.SECONDS))
        main.idle()
        assertTrue(results.single().contains("timed out"))
        assertTrue(outputs.isEmpty())
    }
}
