package org.mlm.mages.storage

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.mlm.mages.matrix.MxcNotFoundException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class AvatarLoaderTest {

    @Test
    fun transientFailuresAreRetriedWithinOneResolve(): Unit = runTest {
        var calls = 0
        val loader = AvatarLoader(
            fetch = { _, _, _ ->
                calls++
                if (calls < 3) throw IllegalStateException("client switching") else "/tmp/a.png"
            },
            dispatcher = StandardTestDispatcher(testScheduler),
            retryBackoffMs = listOf(100L, 200L),
            nowMs = { 0L },
        )

        val pending = async { loader.resolve("mxc://server/1", 64) }
        advanceUntilIdle()

        assertEquals("/tmp/a.png", pending.await())
        assertEquals(3, calls)
    }

    @Test
    fun exhaustedFailureIsRememberedUntilTtl(): Unit = runTest {
        var now = 0L
        var calls = 0
        val loader = AvatarLoader(
            fetch = { _, _, _ ->
                calls++
                throw IllegalStateException("404")
            },
            dispatcher = StandardTestDispatcher(testScheduler),
            retryBackoffMs = listOf(100L),
            failureTtlMs = 10_000L,
            nowMs = { now },
        )

        val first = async { loader.resolve("mxc://server/1", 64) }
        advanceUntilIdle()
        assertNull(first.await())
        assertEquals(2, calls)

        assertNull(loader.resolve("mxc://server/1", 64))
        assertEquals(2, calls)

        now = 10_001L
        val second = async { loader.resolve("mxc://server/1", 64) }
        advanceUntilIdle()
        assertNull(second.await())
        assertEquals(4, calls)
    }

    @Test
    fun cancelledCallerDoesNotRecordFailureOrLoseResult(): Unit = runTest {
        var calls = 0
        val loader = AvatarLoader(
            fetch = { _, _, _ ->
                calls++
                delay(1_000)
                "/tmp/a.png"
            },
            dispatcher = StandardTestDispatcher(testScheduler),
            retryBackoffMs = emptyList(),
            nowMs = { 0L },
        )

        val pending = async { loader.resolve("mxc://server/1", 64) }
        pending.cancel()
        assertFailsWith<CancellationException> { pending.await() }

        advanceUntilIdle()
        assertEquals("/tmp/a.png", loader.resolve("mxc://server/1", 64))
        assertEquals(1, calls)
    }

    @Test
    fun shutdownUnderLiveCallerReturnsNullInsteadOfThrowing(): Unit = runTest {
        val loader = AvatarLoader(
            fetch = { _, _, _ ->
                delay(60_000)
                "/tmp/a.png"
            },
            dispatcher = StandardTestDispatcher(testScheduler),
            retryBackoffMs = emptyList(),
            nowMs = { 0L },
        )

        val pending = async { loader.resolve("mxc://server/1", 64) }
        loader.shutdown()
        advanceUntilIdle()

        assertNull(pending.await())
    }

    @Test
    fun concurrentResolvesShareOneFetch(): Unit = runTest {
        var calls = 0
        val loader = AvatarLoader(
            fetch = { _, _, _ ->
                calls++
                delay(500)
                "/tmp/a.png"
            },
            dispatcher = StandardTestDispatcher(testScheduler),
            retryBackoffMs = emptyList(),
            nowMs = { 0L },
        )

        val first = async { loader.resolve("mxc://server/1", 64) }
        val second = async { loader.resolve("mxc://server/1", 64) }
        advanceUntilIdle()

        assertEquals("/tmp/a.png", first.await())
        assertEquals("/tmp/a.png", second.await())
        assertEquals(1, calls)
    }

    @Test
    fun nonMxcUrlsPassThroughWithoutFetching(): Unit = runTest {
        var calls = 0
        val loader = AvatarLoader(
            fetch = { _, _, _ ->
                calls++
                "/tmp/a.png"
            },
            dispatcher = StandardTestDispatcher(testScheduler),
            nowMs = { 0L },
        )

        assertEquals("https://server/a.png", loader.resolve("https://server/a.png", 64))
        assertNull(loader.resolve(null, 64))
        assertEquals(0, calls)
    }

    @Test
    fun notFoundIsNotRetriedAndRememberedLongerThanTransientFailures(): Unit = runTest {
        var now = 0L
        var calls = 0
        val loader = AvatarLoader(
            fetch = { _, _, _ ->
                calls++
                throw MxcNotFoundException()
            },
            dispatcher = StandardTestDispatcher(testScheduler),
            retryBackoffMs = listOf(100L, 200L),
            failureTtlMs = 10_000L,
            notFoundTtlMs = 60_000L,
            nowMs = { now },
        )

        val first = async { loader.resolve("mxc://server/gone", 64) }
        advanceUntilIdle()
        assertNull(first.await())
        assertEquals(1, calls)

        now = 10_001L
        assertNull(loader.resolve("mxc://server/gone", 64))
        assertEquals(1, calls)

        now = 60_001L
        val second = async { loader.resolve("mxc://server/gone", 64) }
        advanceUntilIdle()
        assertNull(second.await())
        assertEquals(2, calls)
    }

    @Test
    fun notFoundAfterTransientFailureStopsRetrying(): Unit = runTest {
        var calls = 0
        val loader = AvatarLoader(
            fetch = { _, _, _ ->
                calls++
                if (calls == 1) throw IllegalStateException("boom") else throw MxcNotFoundException()
            },
            dispatcher = StandardTestDispatcher(testScheduler),
            retryBackoffMs = listOf(100L, 200L, 400L),
            nowMs = { 0L },
        )

        val pending = async { loader.resolve("mxc://server/gone", 64) }
        advanceUntilIdle()

        assertNull(pending.await())
        assertEquals(2, calls)
    }
}
