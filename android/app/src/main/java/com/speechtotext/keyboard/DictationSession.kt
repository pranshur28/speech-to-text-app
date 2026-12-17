package com.speechtotext.keyboard

import android.os.Handler
import java.util.concurrent.CountDownLatch
import okio.Buffer
import android.os.Looper
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString.Companion.toByteString
import org.json.JSONObject
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** One microphone/socket lifetime. No retry or recording outside the visible keyboard. */
internal class DictationSession(
    private val readApiKey: () -> String,
    private val engine: SttEngine,
    private val listener: Listener,
    private val microphone: () -> Microphone = ::AndroidMicrophone,
    private val openSocket: (Request, WebSocketListener) -> WebSocket = { request, callbacks ->
        client.newWebSocket(request, callbacks)
    },
) {
    interface Listener {
        fun onListening()
        fun onLevel(level: Float)
        fun onTranscript(event: TranscriptEvent)
        fun onFinished(error: String?)
    }

    private val main = Handler(Looper.getMainLooper())
    private val finished = AtomicBoolean(false)
    private val stopping = AtomicBoolean(false)
    private val workers = Executors.newFixedThreadPool(2)
    private val connected = CountDownLatch(1)
    @Volatile private var socket: WebSocket? = null
    @Volatile private var ready: WebSocket? = null
    @Volatile private var flushRequested = false

    private companion object {
        const val CONNECT_MS = 10_000L
        const val BYTES_PER_SECOND = DeepgramProtocol.SAMPLE_RATE * 2L
        const val MAX_STARTUP_BYTES = BYTES_PER_SECOND * CONNECT_MS / 1000
        val client by lazy {
            OkHttpClient.Builder()
                .connectTimeout(CONNECT_MS, TimeUnit.MILLISECONDS)
                .readTimeout(0, TimeUnit.SECONDS)
                .pingInterval(10, TimeUnit.SECONDS)
                .build()
        }
    }

    private val stopTimeout = Runnable { finish("Final transcription timed out. The last words may be missing.") }
    private val connectTimeout = Runnable { finish("Connection timed out. Check your internet connection.") }

    fun start() {
        main.postDelayed(connectTimeout, CONNECT_MS)
        workers.execute { capture() }
        if (!finished.get()) {
            try { workers.execute { connect() } }
            catch (_: java.util.concurrent.RejectedExecutionException) { if (!finished.get()) finish("Could not connect.") }
        }
    }

    private fun connect() {
        if (finished.get()) return
        val key = try { readApiKey() } catch (_: Exception) { "" }
        if (key.isBlank()) { finish("Save your API key again in Settings"); return }
        if (finished.get()) return
        try {
            val request = Request.Builder().url(DeepgramProtocol.url(engine))
                .header("Authorization", "Token $key").build()
            val created = openSocket(request, callbacks)
            socket = created
            if (finished.get()) created.cancel()
        } catch (_: Exception) {
            finish("Could not connect. Check your connection and settings.")
        }
    }

    private val callbacks = object : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) {
            main.removeCallbacks(connectTimeout)
            if (finished.get()) { webSocket.cancel(); return }
            ready = webSocket
            connected.countDown()
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            if (finished.get()) return
            val message = try { JSONObject(text) } catch (_: Exception) {
                finish("Unexpected transcription response. Tap Mic to try again.")
                return
            }
            if (message.optString("type") == "Error") {
                finish("Deepgram could not transcribe this session. Check your key and selected model.")
                return
            }
            DeepgramProtocol.transcript(engine, message)?.let { event ->
                main.post { if (!finished.get()) listener.onTranscript(event) }
            }
            if (flushRequested && DeepgramProtocol.flushed(engine, message)) {
                // Keep transcript callbacks ordered ahead of the completion callback.
                main.post { finish(null) }
            }
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            finish(DeepgramProtocol.connectionError(response?.code))
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
            main.post { finish(if (flushRequested) null else "Connection closed. Tap Mic to retry.") }
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            webSocket.close(code, null)
        }
    }

    /** Keep connecting if the user finishes a short utterance during startup. */
    fun stop() { stopping.set(true) }

    fun cancel() { finish(null, notify = false) }

    private fun capture() {
        // Single writer: onOpen only publishes the socket. No live frame can pass the backlog.
        val pending = Buffer()
        var sentAudio = false
        var startupAllowance = 0L
        fun drain(ws: WebSocket): Boolean {
            while (pending.size > 0) {
                if (finished.get()) return false
                val chunk = pending.readByteString(minOf(pending.size, DeepgramProtocol.CHUNK_BYTES.toLong()))
                if (!ws.send(chunk)) return false
                startupAllowance += chunk.size
            }
            return true
        }

        try {
            if (finished.get() || stopping.get()) { finish(null); return }
            microphone().use { audio ->
                if (finished.get() || stopping.get()) { finish(null); return }
                audio.start()
                main.post { if (!finished.get() && !stopping.get()) listener.onListening() }
                val frame = ByteArray(DeepgramProtocol.CHUNK_BYTES)
                while (!finished.get() && !stopping.get()) {
                    val count = audio.read(frame)
                    if (finished.get()) return
                    check(count >= 0)
                    if (count == 0) continue
                    val level = pcmLevel(frame, count)
                    main.post { if (!finished.get() && !stopping.get()) listener.onLevel(level) }
                    val ws = ready
                    if (ws == null) {
                        if (pending.size + count > MAX_STARTUP_BYTES) {
                            finish("Connection timed out. Tap Mic to retry.")
                            return
                        }
                        pending.write(frame, 0, count)
                        continue
                    }
                    if (!drain(ws)) { finish("Could not send recorded audio."); return }
                    val queued = ws.queueSize()
                    // Restore the normal three-second limit as the initial burst drains.
                    startupAllowance = minOf(startupAllowance, queued)
                    if (queued > startupAllowance + BYTES_PER_SECOND * 3 ||
                        finished.get() || !ws.send(frame.toByteString(0, count))) {
                        finish("Connection is too slow. Recording stopped. Tap Mic to retry.")
                        return
                    }
                    sentAudio = true
                }
            }
            if (finished.get()) return
            if (!sentAudio && pending.size == 0L) { finish(null); return }
            // The microphone is released before waiting. Cancel and timeout also wake this worker.
            connected.await()
            if (finished.get()) return
            val ws = ready ?: return
            if (!drain(ws)) { finish("Could not send recorded audio."); return }
            if (finished.get()) return
            flushRequested = true
            if (!ws.send(DeepgramProtocol.flushMessage(engine))) {
                finish("Could not finalize dictation. The last words may be missing.")
                return
            }
            // Start the final-response budget only after all audio and the flush are queued.
            main.postDelayed(stopTimeout, 2500L + ws.queueSize() * 1000 / BYTES_PER_SECOND)
        } catch (_: SecurityException) {
            finish("Allow microphone access in Speech Keyboard settings.")
        } catch (_: Exception) {
            finish("Could not record audio. Check microphone access and try again.")
        } finally {
            pending.clear()
        }
    }

    private fun finish(error: String?, notify: Boolean = true) {
        if (!finished.compareAndSet(false, true)) return
        connected.countDown()
        main.removeCallbacks(stopTimeout)
        main.removeCallbacks(connectTimeout)
        socket?.cancel()
        workers.shutdown()
        if (notify) main.post { listener.onFinished(error) }
    }
}
