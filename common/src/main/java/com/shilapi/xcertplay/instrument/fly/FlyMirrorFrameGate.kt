package com.shilapi.xcertplay.instrument.fly

/**
 * Decides when the single GL thread draws again and when the cluster window is skipped.
 *
 * Callbacks and draws share one handler, so this object does not lock. A frame that arrives
 * while a draw is already queued increments [waiting] and is consumed by the follow-up draw.
 */
internal class FlyMirrorFrameGate(
    private val clusterIntervalMs: Long = CLUSTER_INTERVAL_MS,
    private val faultLimit: Int = FAULT_LIMIT,
) {
    private var posted = false
    private var waiting = 0
    private var faults = 0
    private var broken = false
    private var lastClusterDrawMs = 0L

    fun onFrameArrived(): Boolean {
        if (waiting < MAX_WAITING) waiting++
        if (posted) return false
        posted = true
        return true
    }

    fun beginDraw() {
        posted = false
    }

    fun noteConsumedOne() {
        if (waiting > 0) waiting--
    }

    fun shouldDrawAgain(): Boolean {
        if (waiting <= 0 || posted) return false
        posted = true
        return true
    }

    fun shouldDrawCluster(nowMs: Long, cropPending: Boolean): Boolean {
        if (cropPending) return true
        if (lastClusterDrawMs == 0L) return true
        return nowMs - lastClusterDrawMs >= clusterIntervalMs
    }

    fun noteClusterDrawn(nowMs: Long) {
        lastClusterDrawMs = nowMs
    }

    fun noteFault(): Boolean {
        faults++
        // Keep retrying a stuck frame until the limit. Clearing the backlog on the first miss
        // leaves the buffer queued and no callback ever comes, so recovery never runs.
        // Stop only once the mirror is being torn down, otherwise the retries spin forever.
        if (faults < faultLimit) return false
        waiting = 0
        if (broken) return false
        broken = true
        return true
    }

    fun noteAborted() {
        waiting = 0
    }

    fun noteSuccess() {
        faults = 0
    }

    companion object {
        const val CLUSTER_INTERVAL_MS = 66L
        const val WATCHDOG_MS = 100L
        const val MAX_WAITING = 8
        const val FAULT_LIMIT = 3
    }
}
