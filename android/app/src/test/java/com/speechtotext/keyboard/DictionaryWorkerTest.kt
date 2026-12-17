package com.speechtotext.keyboard

import android.content.Context
import android.os.Looper
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class DictionaryWorkerTest {
    private val app: Context = RuntimeEnvironment.getApplication()
    private val queue = ScheduledThreadPoolExecutor(1)
    private val worker = DictionaryWorker(app, queue)

    @After fun close() {
        queue.shutdownNow()
    }

    private fun drain() {
        queue.submit {}.get(5, TimeUnit.SECONDS)
        shadowOf(Looper.getMainLooper()).idle()
    }

    @Test fun `rapid backspace supersedes queued searches and field changes discard posted results`() {
        val gate = CountDownLatch(1)
        queue.execute { gate.await(5, TimeUnit.SECONDS) }
        val results = mutableListOf<String>()
        for (prefix in listOf("hel", "hell", "hello", "hell", "hel")) {
            worker.search(prefix) { words ->
                assertSame(Looper.getMainLooper(), Looper.myLooper())
                assertTrue("hello" in words)
                results.add(prefix)
            }
        }
        gate.countDown()
        drain()
        assertEquals(listOf("hel"), results)
        worker.search("hel") { results.add("old field") }
        queue.submit {}.get(5, TimeUnit.SECONDS)
        worker.invalidate()
        worker.search("hel") { results.add("new field") }
        drain()
        assertEquals(listOf("hel", "new field"), results)
        worker.search("hel") { fail("delivery after teardown") }
        worker.invalidate()
        drain()
    }

    @Test fun `learning batches survive flush and clear cannot resurrect pending writes`() {
        worker.learn("zzyalpha")
        worker.learn("zzybeta")
        worker.learn("zzybeta")
        worker.flush()
        drain()
        assertEquals(listOf("zzybeta", "zzyalpha"), WordDictionary(app).suggest("zzy"))
        worker.learn("zzyold")
        worker.clear {}
        worker.learn("zzynew")
        worker.flush()
        drain()
        assertEquals(listOf("zzynew"), WordDictionary(app).suggest("zzy"))
    }

    @Test fun `profile caller cost of direct and queued searches with synthetic prefixes`() {
        // Host microbenchmark only. No editor, UI frame or remote service is involved.
        for (size in listOf(0, 2000)) {
            val direct = WordDictionary(app)
            direct.clearLearned()
            repeat(size) { direct.recordWord("hello$it", persist = false) }
            direct.persistWords()
            val measured = DictionaryWorker(app, queue)
            val prefixes = listOf("h", "he", "hel", "hell", "hello")
            fun sample(search: (String) -> Unit): Long {
                val start = System.nanoTime()
                repeat(100) { search(prefixes[it % prefixes.size]) }
                return (System.nanoTime() - start) / 100
            }
            repeat(10) { direct.suggest("h") }
            measured.search("h") {}
            drain()
            val before = sample { direct.suggest(it) }
            var last = emptyList<String>()
            val after = sample { measured.search(it) { words -> last = words } }
            drain()
            assertEquals(direct.suggest("hello"), last)
            println("dictionarySize=$size samples=100 directNsPerCall=$before queuedNsPerCall=$after")
        }
    }

    @Test fun `import follows pending saves and updates the live dictionary`() {
        val file = java.io.File(app.cacheDir, "dictionary-test.txt")
        file.writeText("zzy\tTest expansion\ten-US\n")
        worker.learn("zzyprior")
        var imported = false
        worker.importFile(android.net.Uri.fromFile(file)) { imported = it?.shortcutsImported == 1 }
        drain()
        assertTrue(imported)
        var matches = emptyList<String>()
        worker.search("zzy") { matches = it }
        drain()
        assertEquals(listOf("Test expansion", "zzyprior"), matches)
        assertEquals(matches, WordDictionary(app).suggest("zzy"))
    }
}
