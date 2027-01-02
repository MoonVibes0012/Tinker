package com.tinker.app.feature.modmenu

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ModOverlayStateMachineTest {

    @Test
    fun `floating tap expands and tap again closes`() {
        assertEquals(OverlayPanelState.Expanded, OverlayStateMachine.next(OverlayPanelState.Floating, OverlayEvent.Tap))
        assertEquals(OverlayPanelState.Floating, OverlayStateMachine.next(OverlayPanelState.Expanded, OverlayEvent.Tap))
    }

    @Test
    fun `close from expanded returns floating`() {
        assertEquals(OverlayPanelState.Floating, OverlayStateMachine.next(OverlayPanelState.Expanded, OverlayEvent.Close))
        assertEquals(OverlayPanelState.Floating, OverlayStateMachine.next(OverlayPanelState.Floating, OverlayEvent.Close))
    }

    @Test
    fun `hide only from expanded goes hidden`() {
        assertEquals(OverlayPanelState.Hidden, OverlayStateMachine.next(OverlayPanelState.Expanded, OverlayEvent.Hide))
        assertEquals(OverlayPanelState.Floating, OverlayStateMachine.next(OverlayPanelState.Floating, OverlayEvent.Hide))
        assertEquals(OverlayPanelState.Hidden, OverlayStateMachine.next(OverlayPanelState.Hidden, OverlayEvent.Hide))
    }

    @Test
    fun `restore from hidden returns floating and is noop elsewhere`() {
        assertEquals(OverlayPanelState.Floating, OverlayStateMachine.next(OverlayPanelState.Hidden, OverlayEvent.Restore))
        assertEquals(OverlayPanelState.Floating, OverlayStateMachine.next(OverlayPanelState.Floating, OverlayEvent.Restore))
        assertEquals(OverlayPanelState.Expanded, OverlayStateMachine.next(OverlayPanelState.Expanded, OverlayEvent.Restore))
    }

    @Test
    fun `hidden ignores tap and drag keeps state`() {
        assertEquals(OverlayPanelState.Hidden, OverlayStateMachine.next(OverlayPanelState.Hidden, OverlayEvent.Tap))
        assertEquals(OverlayPanelState.Hidden, OverlayStateMachine.next(OverlayPanelState.Hidden, OverlayEvent.Drag))
        assertEquals(OverlayPanelState.Expanded, OverlayStateMachine.next(OverlayPanelState.Expanded, OverlayEvent.Drag))
        assertEquals(OverlayPanelState.Floating, OverlayStateMachine.next(OverlayPanelState.Floating, OverlayEvent.Drag))
    }

    @Test
    fun `visibility helpers per state`() {
        // Hidden: FAB INVISIBLE, panel tertutup, edge handle tampil.
        assertFalse(OverlayStateMachine.isFabVisible(OverlayPanelState.Hidden))
        assertFalse(OverlayStateMachine.isPanelVisible(OverlayPanelState.Hidden))
        assertTrue(OverlayStateMachine.isEdgeHandleVisible(OverlayPanelState.Hidden))

        // Floating: FAB terlihat, panel tertutup, edge handle hilang.
        assertTrue(OverlayStateMachine.isFabVisible(OverlayPanelState.Floating))
        assertFalse(OverlayStateMachine.isPanelVisible(OverlayPanelState.Floating))
        assertFalse(OverlayStateMachine.isEdgeHandleVisible(OverlayPanelState.Floating))

        // Expanded: FAB + panel terlihat, edge handle hilang.
        assertTrue(OverlayStateMachine.isFabVisible(OverlayPanelState.Expanded))
        assertTrue(OverlayStateMachine.isPanelVisible(OverlayPanelState.Expanded))
        assertFalse(OverlayStateMachine.isEdgeHandleVisible(OverlayPanelState.Expanded))
    }

    @Test
    fun `full path floating expand hide restore`() {
        val holder = OverlayStateHolder()
        assertEquals(OverlayPanelState.Floating, holder.state)
        holder.dispatch(OverlayEvent.Tap)
        assertEquals(OverlayPanelState.Expanded, holder.state)
        holder.dispatch(OverlayEvent.Hide)
        assertEquals(OverlayPanelState.Hidden, holder.state)
        // Edge handle / notifikasi restore:
        holder.dispatch(OverlayEvent.Restore)
        assertEquals(OverlayPanelState.Floating, holder.state)
        // Buka lagi lalu Close: tetap Floating.
        holder.dispatch(OverlayEvent.Tap)
        holder.dispatch(OverlayEvent.Close)
        assertEquals(OverlayPanelState.Floating, holder.state)
    }
}
