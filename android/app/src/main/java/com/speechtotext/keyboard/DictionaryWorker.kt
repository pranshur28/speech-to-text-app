package com.speechtotext.keyboard

import android.app.Application
import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit

/** One queue for the IME and settings. Only the worker touches dictionary snapshots. */
internal class DictionaryWorker(
    context: Context,
    private val queue: ScheduledThreadPoolExecutor = ScheduledThreadPoolExecutor(1),
) {
    private val app = context.applicationContext as Application
    private val main = Handler(Looper.getMainLooper())
    private var dirty = false
    private val dictionary by lazy { WordDictionary(app) }

    // Requests and invalidation originate on the main thread. A running search may
    // finish, but both queued searches and queued deliveries check the same token.
    init { queue.removeOnCancelPolicy = true }

    private var pendingSearch: java.util.concurrent.Future<*>? = null
    @Volatile private var revision = 0L
    var onDictionaryChanged: (() -> Unit)? = null

    fun invalidate() {
        revision++
        pendingSearch?.cancel(false)
        pendingSearch = null
    }

    fun search(prefix: String, deliver: (List<String>) -> Unit) {
        invalidate()
        val token = revision
        pendingSearch = queue.submit {
            if (token != revision) return@submit
            val words = dictionary.suggest(prefix)
            main.post { if (token == revision) deliver(words) }
        }
    }

    fun learn(word: String) {
        queue.execute {
            dictionary.recordWord(word, persist = false)
            if (!dirty) {
                dirty = true
                // A fixed window also flushes during continuous typing.
                queue.schedule({ savePending() }, 500, TimeUnit.MILLISECONDS)
            }
        }
    }

    private fun savePending() {
        if (!dirty) return
        dictionary.persistWords()
        dirty = false
    }

    fun flush() { queue.execute { savePending() } }

    fun counts(deliver: (Int, Int) -> Unit) {
        queue.execute {
            val words = dictionary.learnedWordCount()
            val shortcuts = dictionary.shortcutCount()
            main.post { deliver(words, shortcuts) }
        }
    }

    fun clear(done: () -> Unit) {
        invalidate()
        queue.execute {
            dirty = false
            dictionary.clearLearned()
            main.post {
                onDictionaryChanged?.invoke()
                done()
            }
        }
    }

    fun importFile(uri: Uri, done: (WordDictionary.ImportResult?) -> Unit) {
        invalidate()
        queue.execute {
            savePending()
            val result = try {
                app.contentResolver.openInputStream(uri)?.use { dictionary.importStream(it) }
            } catch (_: Exception) {
                dictionary.reload()
                null
            }
            main.post {
                if (result != null) onDictionaryChanged?.invoke()
                done(result)
            }
        }
    }

    companion object {
        private var instance: DictionaryWorker? = null

        @Synchronized fun shared(context: Context): DictionaryWorker =
            instance?.takeIf { it.app === context.applicationContext }
                ?: DictionaryWorker(context).also { instance = it }
    }
}
