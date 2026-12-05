package com.boox.day.devicesync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HybridLogicalClockTest {

    @Test
    fun monotonicTicksAndLexicographicFormattingPreserveTotalOrder() {
        var now = 1_764_950_400_000L
        val clockA = HybridLogicalClock("devA", wallClock = { now })
        val clockB = HybridLogicalClock("devB", wallClock = { now })

        val a1 = clockA.tick()
        val a2 = clockA.tick()
        val b1 = clockB.tick()

        assertTrue(a1 < a2)
        assertTrue(a1.format() < a2.format())
        assertTrue(a1 < b1)
        assertTrue(a1.format() < b1.format())
        assertEquals(a2, HlcTimestamp.parse(a2.format()))
    }

    @Test
    fun twoHourClockSkewStillPreservesCausalOrderAcrossDevices() {
        // AC-8: Device A's clock is 2 hours behind Device B's clock
        val twoHoursMs = 2L * 60 * 60 * 1000
        val wallB = 1_764_950_400_000L
        val wallA = wallB - twoHoursMs

        val clockA = HybridLogicalClock("devA", wallClock = { wallA })
        val clockB = HybridLogicalClock("devB", wallClock = { wallB })

        // Sequential causal chain: A -> B -> A
        val edit1OnA = clockA.tick()
        val recvOnB = clockB.receive(edit1OnA)
        assertFalse(recvOnB.clockSkewDetected)
        val edit2OnB = clockB.tick()
        assertTrue("Edit 2 on B must sort after Edit 1 on A", edit2OnB > edit1OnA)

        val recvOnA = clockA.receive(edit2OnB)
        assertFalse(recvOnA.clockSkewDetected)
        val edit3OnA = clockA.tick()
        assertTrue("Edit 3 on slow-clock A must sort strictly after Edit 2 on fast-clock B", edit3OnA > edit2OnB)
    }

    @Test
    fun absurdFutureRemoteTimestampIsClampedWithSkewWarning() {
        val localNow = 1_764_950_400_000L
        val clock = HybridLogicalClock("devA", wallClock = { localNow })
        val farFuture = HlcTimestamp(localNow + 10L * 24 * 60 * 60 * 1000, 5, "rogue")

        val res = clock.receive(farFuture)

        assertTrue(res.clockSkewDetected)
        assertEquals(localNow + HybridLogicalClock.MAX_FUTURE_DRIFT_MS, res.timestamp.wallMs)
    }
}
