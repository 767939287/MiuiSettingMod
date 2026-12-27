package com.darknight.miuisettingmod.hook.systemserver

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class VolumeRefreshStateTest {
    private val speaker = MediaRoute.SPEAKER
    private val bt = MediaRoute.BLUETOOTH

    @Test fun routeChangeRunsOnceAndUnchangedRouteDoesNothing() {
        val state = VolumeRefreshState(speaker)
        assertEquals(RefreshAction.NONE, state.onRoute(speaker))
        assertEquals(RefreshAction.NOW, state.onRoute(bt))
        val ticket = state.beginRefresh(bt)
        assertEquals(bt, ticket?.route)
        assertEquals(RefreshAction.NONE, state.finishRefresh(ticket!!, complete = true))
        assertEquals(RefreshAction.NONE, state.onRoute(bt))
        assertNull(state.beginRefresh(bt))
    }

    @Test fun manualSetterDefersRefreshUntilLastSetterExits() {
        val state = VolumeRefreshState(speaker)
        state.beginManual()
        state.beginManual()
        assertEquals(RefreshAction.NONE, state.onRoute(bt))
        assertNull(state.beginRefresh(bt))
        assertEquals(RefreshAction.NONE, state.endManual())
        assertEquals(RefreshAction.NOW, state.endManual())
        assertEquals(bt, state.beginRefresh(bt)?.route)
    }

    @Test fun refreshOverlappingManualSetterRetriesWithNewEpoch() {
        val state = VolumeRefreshState(speaker)
        state.onRoute(bt)
        val old = state.beginRefresh(bt)!!
        state.beginManual()
        assertEquals(RefreshAction.NONE, state.finishRefresh(old, complete = true))
        assertEquals(RefreshAction.NOW, state.endManual())
        val current = state.beginRefresh(bt)
        assertNotNull(current)
        assertEquals(bt, current!!.route)
        assertEquals(true, current.epoch > old.epoch)
        assertEquals(RefreshAction.NONE, state.finishRefresh(current, complete = true))
    }

    @Test fun failedRefreshRetriesUntilBudgetAndDuplicateRouteDoesNotResetIt() {
        val state = VolumeRefreshState(speaker)
        assertEquals(RefreshAction.NOW, state.onRoute(bt))
        val first = state.beginRefresh(bt)!!
        assertEquals(RefreshAction.RETRY, state.finishRefresh(first, complete = false))
        assertEquals(RefreshAction.NONE, state.onRoute(bt))
        val second = state.beginRefresh(bt)!!
        assertEquals(RefreshAction.RETRY, state.finishRefresh(second, complete = false))
        assertEquals(RefreshAction.NONE, state.onRoute(bt))
        val third = state.beginRefresh(bt)!!
        assertEquals(RefreshAction.NONE, state.finishRefresh(third, complete = false))
        assertEquals(RefreshAction.NONE, state.onRoute(bt))
        assertNull(state.beginRefresh(bt))
        assertEquals(RefreshAction.NOW, state.onRoute(speaker))
        assertEquals(RefreshAction.NOW, state.onRoute(bt))
        val restarted = state.beginRefresh(bt)
        assertNotNull(restarted)
        assertEquals(1, restarted!!.attempt)
    }

    @Test fun routeChangeDuringRefreshReappliesLatestRoute() {
        val state = VolumeRefreshState(speaker)
        state.onRoute(bt)
        val old = state.beginRefresh(bt)!!
        assertEquals(RefreshAction.NONE, state.onRoute(speaker))
        assertEquals(RefreshAction.NOW, state.finishRefresh(old, complete = true))
        val current = state.beginRefresh(speaker)!!
        assertEquals(speaker, current.route)
        assertEquals(RefreshAction.NONE, state.finishRefresh(current, complete = true))
    }

    @Test fun abaRouteChangeInvalidatesOlderTicket() {
        val state = VolumeRefreshState(speaker)
        state.onRoute(bt)
        val old = state.beginRefresh(bt)!!
        assertEquals(RefreshAction.NONE, state.onRoute(speaker))
        assertEquals(RefreshAction.NONE, state.onRoute(bt))
        assertEquals(RefreshAction.NOW, state.finishRefresh(old, complete = true))
        val current = state.beginRefresh(bt)!!
        assertEquals(true, current.generation > old.generation)
        assertEquals(RefreshAction.NONE, state.finishRefresh(current, complete = true))
    }

    @Test fun unknownRouteSamplesOffThreadAndResamplingDoesNotApplyUnchangedRoute() {
        val state = VolumeRefreshState(speaker)
        assertEquals(RefreshAction.NOW, state.onUnknown())
        assertNull(state.beginRefresh(speaker))
        assertEquals(RefreshAction.NOW, state.onUnknown())

        val changed = VolumeRefreshState(speaker)
        assertEquals(RefreshAction.NOW, changed.onUnknown())
        val ticket = changed.beginRefresh(bt)!!
        assertEquals(bt, ticket.route)
        assertEquals(RefreshAction.NONE, changed.finishRefresh(ticket, complete = true))
    }

    @Test fun routingEventDuringRefreshForcesAFreshSample() {
        val state = VolumeRefreshState(speaker)
        state.onRoute(bt)
        val old = state.beginRefresh(bt)!!
        assertEquals(RefreshAction.NONE, state.onUnknown())
        assertEquals(RefreshAction.NOW, state.finishRefresh(old, complete = true))
        assertNull(state.beginRefresh(bt))
        assertEquals(RefreshAction.NOW, state.onUnknown())
        val sampled = state.beginRefresh(speaker)!!
        assertEquals(speaker, sampled.route)
        assertEquals(RefreshAction.NONE, state.finishRefresh(sampled, complete = true))
    }

    @Test fun samplingFailureRetriesWithBound() {
        val state = VolumeRefreshState(speaker)
        assertEquals(RefreshAction.NOW, state.onUnknown())
        assertEquals(RefreshAction.RETRY, state.samplingFailed())
        assertEquals(RefreshAction.RETRY, state.samplingFailed())
        assertEquals(RefreshAction.NONE, state.samplingFailed())
        assertEquals(RefreshAction.NONE, state.samplingFailed())
        assertEquals(RefreshAction.NONE, state.onUnknown())
        state.beginManual()
        assertEquals(RefreshAction.NOW, state.endManual())
        assertNull(state.beginRefresh(speaker))
    }
}
