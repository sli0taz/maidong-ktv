package com.local.ktv

import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class OrderedRangePrefetchTest {
    @Test fun downloaderUsesOneGlobalSongAndOneReader() {
        val budget = RangeBudget()
        assertEquals(1, RangeBudget.TOTAL)
        assertEquals(1, RangeBudget.PER_SONG)
        assertEquals(1, budget.limit())
        val firstRunning = CountDownLatch(1)
        val releaseFirst = CountDownLatch(1)
        val secondStarted = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(2)
        try {
            val first = pool.submit { budget.song("first", { false }) {
                firstRunning.countDown()
                assertTrue(releaseFirst.await(3, TimeUnit.SECONDS))
            } }
            assertTrue(firstRunning.await(2, TimeUnit.SECONDS))
            val second = pool.submit { budget.song("second", { false }) { secondStarted.countDown() } }
            assertFalse(secondStarted.await(250, TimeUnit.MILLISECONDS))
            releaseFirst.countDown()
            first.get(2, TimeUnit.SECONDS)
            second.get(2, TimeUnit.SECONDS)
            assertTrue(secondStarted.count == 0L)
        } finally { releaseFirst.countDown(); pool.shutdownNow() }
    }

    @Test fun rateDropsOldSamplesAndReturnsToZero() {
        val rate = TransferRate()
        assertEquals(0L, rate.bytesPerSecond(0))
        rate.record(3000, 0)
        assertEquals(3000L, rate.bytesPerSecond(1_000_000_000L))
        rate.record(6000, 2_000_000_000L)
        assertEquals(2000L, rate.bytesPerSecond(3_000_000_000L))
        assertEquals(0L, rate.bytesPerSecond(5_000_000_000L))
    }

    @Test fun rangeTransferFetchesAndCommitsOneChunkAtATime() {
        val workers = Executors.newFixedThreadPool(2)
        val active = AtomicInteger()
        val maximum = AtomicInteger()
        val committed = mutableListOf<Long>()
        try {
            OrderedRangePrefetch.transfer(0, 25, 10, workers, { false }, { start, stop ->
                val count = active.incrementAndGet()
                maximum.updateAndGet { maxOf(it, count) }
                try { ByteArray((stop - start).toInt()) { start.toByte() } }
                finally { active.decrementAndGet() }
            }, { start, stop, data ->
                committed += start
                assertEquals(stop - start, data.size.toLong())
            })
            assertEquals(listOf(0L, 10L, 20L), committed)
            assertEquals(1, maximum.get())
        } finally { workers.shutdownNow() }
    }

    @Test fun failedRangeNeverCommitsLaterData() {
        val workers = Executors.newFixedThreadPool(2)
        val committed = mutableListOf<Long>()
        try {
            val failure = assertThrows(IOException::class.java) {
                OrderedRangePrefetch.transfer(0, 40, 10, workers, { false },
                    { start, _ -> if (start == 10L) throw IOException("network"); start },
                    { start, _, _ -> committed += start })
            }
            assertEquals("network", failure.message)
            assertEquals(listOf(0L), committed)
        } finally { workers.shutdownNow() }
    }

    @Test fun cancelAfterFirstCommitStopsAllFurtherCommits() {
        val workers = Executors.newFixedThreadPool(2)
        val cancelled = AtomicBoolean()
        val committed = mutableListOf<Long>()
        try {
            assertThrows(IOException::class.java) {
                OrderedRangePrefetch.transfer(0, 100, 10, workers, cancelled::get,
                    { start, _ -> start }, { start, _, _ -> committed += start; cancelled.set(true) })
            }
            assertEquals(listOf(0L), committed)
        } finally { workers.shutdownNow() }
    }

    @Test fun resumesFromExistingPrefixAndIncludesOneByteTail() {
        val workers = Executors.newSingleThreadExecutor()
        val spans = mutableListOf<Pair<Long, Long>>()
        try {
            OrderedRangePrefetch.transfer(63, 84, 10, workers, { false },
                { start, stop -> start to stop }, { start, stop, data ->
                    assertEquals(start to stop, data)
                    spans += data
                })
            assertEquals(listOf(63L to 73L, 73L to 83L, 83L to 84L), spans)
        } finally { workers.shutdownNow() }
    }
}
