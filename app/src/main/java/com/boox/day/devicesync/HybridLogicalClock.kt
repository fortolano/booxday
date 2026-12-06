package com.boox.day.devicesync

import java.util.Locale

/**
 * Fixed-width lexicographic Hybrid Logical Clock timestamp:
 * `"<13-digit-wallMs>-<4-digit-counter>-<deviceId>"`.
 *
 * Strictly deterministic total order across offline BOOX tablets regardless of wall-clock drift.
 */
data class HlcTimestamp(
    val wallMs: Long,
    val counter: Int,
    val deviceId: String
) : Comparable<HlcTimestamp> {

    init {
        require(wallMs >= 0L) { "HLC wallMs must be non-negative: $wallMs" }
        require(counter in 0..MAX_COUNTER) { "HLC counter out of range: $counter" }
        require(deviceId.isNotBlank() && '-' !in deviceId.take(1)) { "Invalid deviceId" }
    }

    fun format(): String = String.format(Locale.US, "%013d-%04d-%s", wallMs, counter, deviceId)

    override fun compareTo(other: HlcTimestamp): Int {
        val w = wallMs.compareTo(other.wallMs)
        if (w != 0) return w
        val c = counter.compareTo(other.counter)
        if (c != 0) return c
        return deviceId.compareTo(other.deviceId)
    }

    override fun toString(): String = format()

    companion object {
        const val MAX_COUNTER = 9_999
        val ZERO = HlcTimestamp(0L, 0, "0")

        fun parse(raw: String): HlcTimestamp? {
            if (raw.length < 20) return null
            val firstDash = raw.indexOf('-')
            if (firstDash <= 0) return null
            val secondDash = raw.indexOf('-', firstDash + 1)
            if (secondDash <= firstDash + 1 || secondDash >= raw.length - 1) return null
            val wall = raw.substring(0, firstDash).toLongOrNull() ?: return null
            val counter = raw.substring(firstDash + 1, secondDash).toIntOrNull() ?: return null
            val device = raw.substring(secondDash + 1)
            if (wall < 0L || counter !in 0..MAX_COUNTER || device.isBlank()) return null
            return HlcTimestamp(wall, counter, device)
        }

        /** Lexicographic comparison safe for raw serialized HLC strings (empty string < any valid HLC). */
        fun compareRaw(a: String?, b: String?): Int {
            val left = a?.takeIf { it.isNotEmpty() }
            val right = b?.takeIf { it.isNotEmpty() }
            if (left == null && right == null) return 0
            if (left == null) return -1
            if (right == null) return 1
            val parsedA = parse(left)
            val parsedB = parse(right)
            return if (parsedA != null && parsedB != null) parsedA.compareTo(parsedB) else left.compareTo(right)
        }

        fun maxRaw(a: String?, b: String?): String = if (compareRaw(a, b) >= 0) a.orEmpty() else b.orEmpty()
    }
}

/**
 * Thread-safe Hybrid Logical Clock for one device.
 * Clamps absurd future remote timestamps (> 24 h ahead of local wall clock) while preserving
 * causal monotonicity through the logical counter.
 */
class HybridLogicalClock(
    private val deviceId: String,
    private val wallClock: () -> Long = System::currentTimeMillis,
    initialLastHlc: String? = null
) {
    data class ReceiveResult(
        val timestamp: HlcTimestamp,
        val clockSkewDetected: Boolean
    )

    private val lock = Any()
    private var lastWallMs: Long = 0L
    private var lastCounter: Int = 0

    init {
        initialLastHlc?.let { HlcTimestamp.parse(it) }?.let { parsed ->
            lastWallMs = parsed.wallMs
            lastCounter = parsed.counter
        }
    }

    fun current(): HlcTimestamp = synchronized(lock) {
        HlcTimestamp(lastWallMs, lastCounter, deviceId)
    }

    /** Advance clock for a local mutation. */
    fun tick(): HlcTimestamp = synchronized(lock) {
        val physical = wallClock().coerceAtLeast(0L)
        if (physical > lastWallMs) {
            lastWallMs = physical
            lastCounter = 0
        } else {
            advanceCounterLocked()
        }
        HlcTimestamp(lastWallMs, lastCounter, deviceId)
    }

    /** Merge a remote HLC on receive; clamps future drift exceeding [MAX_FUTURE_DRIFT_MS]. */
    fun receive(remote: HlcTimestamp): ReceiveResult = synchronized(lock) {
        val physical = wallClock().coerceAtLeast(0L)
        val maxAcceptableWall = physical + MAX_FUTURE_DRIFT_MS
        val skewDetected = remote.wallMs > maxAcceptableWall
        val effectiveRemoteWall = if (skewDetected) maxAcceptableWall else remote.wallMs

        val nextWall = maxOf(physical, lastWallMs, effectiveRemoteWall)
        when {
            nextWall == lastWallMs && nextWall == effectiveRemoteWall -> {
                lastCounter = maxOf(lastCounter, remote.counter)
                advanceCounterLocked()
            }
            nextWall == lastWallMs -> {
                advanceCounterLocked()
            }
            nextWall == effectiveRemoteWall -> {
                lastWallMs = nextWall
                lastCounter = remote.counter
                advanceCounterLocked()
            }
            else -> {
                lastWallMs = nextWall
                lastCounter = 0
            }
        }
        ReceiveResult(HlcTimestamp(lastWallMs, lastCounter, deviceId), skewDetected)
    }

    /**
     * Moves the clock past [remote] without the future-drift clamp, for the one case where the next
     * local stamp MUST beat a known remote one: a page kept against a delete is sent again, and the
     * peer only takes it back if its stamp is later than its own delete, however wrong its clock is.
     */
    fun advancePast(remote: HlcTimestamp) = synchronized(lock) {
        if (remote.wallMs > lastWallMs || (remote.wallMs == lastWallMs && remote.counter >= lastCounter)) {
            lastWallMs = remote.wallMs
            lastCounter = remote.counter
            advanceCounterLocked()
        }
    }

    fun receiveRaw(rawHlc: String): ReceiveResult? {
        val parsed = HlcTimestamp.parse(rawHlc) ?: return null
        return receive(parsed)
    }

    private fun advanceCounterLocked() {
        if (lastCounter < HlcTimestamp.MAX_COUNTER) {
            lastCounter += 1
        } else {
            lastWallMs += 1L
            lastCounter = 0
        }
    }

    companion object {
        const val MAX_FUTURE_DRIFT_MS = 24L * 60L * 60L * 1000L
    }
}
