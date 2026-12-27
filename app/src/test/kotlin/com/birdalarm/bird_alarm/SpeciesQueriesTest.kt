package com.birdalarm.bird_alarm

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SpeciesQueriesTest {
    @Test fun changingKeyAllowsImmediateRetryAndKeepsDownloads() = runBlocking {
        val queries = SpeciesQueries()
        fun start(id: String) = launch(start = CoroutineStart.LAZY) {
            try {
                awaitCancellation()
            } finally {
                queries.finish(id, coroutineContext.job)
            }
        }.also { queries.start(id, it) }

        val id = "species-Turdus merula"
        val old = start(id)
        val other = start("species-Parus major")
        val downloading = start("species-Pica pica")
        yield()
        queries.finish("species-Pica pica", downloading)
        queries.cancelAll()
        assertFalse(id in queries)
        assertTrue(old.isCancelled && other.isCancelled)
        assertTrue(downloading.isActive)
        val retry = start(id)
        old.join()
        assertTrue(id in queries)
        retry.cancelAndJoin()
        downloading.cancelAndJoin()
        assertFalse(id in queries)
    }
}
