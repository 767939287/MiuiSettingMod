package com.darknight.miuisettingmod.hook.systemserver

internal enum class RefreshAction { NONE, NOW, RETRY }

internal data class RefreshTicket(
    val route: MediaRoute?,
    val generation: Long,
    val epoch: Long,
    val attempt: Int,
)

/** Coordinates route refreshes with manual setters without holding a lock across native calls. */
internal class VolumeRefreshState(
    initialRoute: MediaRoute?,
    private val maxAttempts: Int = 3,
) {
    private val lock = Any()
    private var current = initialRoute
    private var wanted = false
    private var running = false
    private var setters = 0
    private var generation = 0L
    private var epoch = 0L
    private var attempts = 0
    private var needSample = false

    private fun readyLocked(): RefreshAction =
        if ((!wanted && !needSample) || running || setters > 0) RefreshAction.NONE else RefreshAction.NOW

    fun onRoute(selected: MediaRoute?): RefreshAction = synchronized(lock) {
        if (selected == current) return@synchronized RefreshAction.NONE
        current = selected
        generation++
        wanted = true
        attempts = 0
        needSample = false
        readyLocked()
    }

    /** A routing callback without a return value asks the worker to sample outside VSS locks. */
    fun onUnknown(): RefreshAction = synchronized(lock) {
        needSample = true
        if (running || setters > 0) return@synchronized RefreshAction.NONE
        if (attempts > 0) return@synchronized RefreshAction.NONE
        readyLocked()
    }

    fun beginManual() = synchronized(lock) {
        setters++
        epoch++
        attempts = 0
    }

    fun endManual(): RefreshAction = synchronized(lock) {
        if (setters == 0) return@synchronized RefreshAction.NONE
        setters--
        epoch++
        attempts = 0
        readyLocked()
    }

    fun beginRefresh(sampled: MediaRoute?): RefreshTicket? = synchronized(lock) {
        if (running || setters > 0) return@synchronized null
        needSample = false
        if (sampled != current) {
            current = sampled
            generation++
            wanted = true
            attempts = 0
        }
        if (!wanted || attempts >= maxAttempts) return@synchronized null
        running = true
        attempts++
        RefreshTicket(current, generation, epoch, attempts)
    }

    fun samplingFailed(): RefreshAction = synchronized(lock) {
        if (running || setters > 0 || (!wanted && !needSample)) {
            return@synchronized RefreshAction.NONE
        }
        if (attempts >= maxAttempts) return@synchronized RefreshAction.NONE
        attempts++
        if (attempts < maxAttempts) RefreshAction.RETRY else RefreshAction.NONE
    }

    fun finishRefresh(ticket: RefreshTicket, complete: Boolean): RefreshAction = synchronized(lock) {
        running = false
        val sameIntent = ticket.route == current &&
            ticket.generation == generation &&
            ticket.epoch == epoch
        if (complete && sameIntent && !needSample) {
            wanted = false
            attempts = 0
            return@synchronized RefreshAction.NONE
        }
        if (needSample) {
            if (complete && sameIntent) {
                wanted = false
                attempts = 0
            }
            if (!sameIntent) attempts = 0
            return@synchronized readyLocked()
        }
        if (sameIntent && !complete) {
            wanted = true
            return@synchronized if (ticket.attempt < maxAttempts) RefreshAction.RETRY else RefreshAction.NONE
        }
        // A route or manual edit superseded this pass; restart the retry budget.
        wanted = true
        attempts = 0
        readyLocked()
    }
}
