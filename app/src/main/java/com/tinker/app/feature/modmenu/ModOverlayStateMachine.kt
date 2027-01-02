package com.tinker.app.feature.modmenu

/**
 * State machine overlay Mod Menu (murni, diuji JVM):
 *
 * ```
 * Floating --Tap--> Expanded --Close--> Floating
 *     |                  |
 *     +----(drag)--------+--Hide--> Hidden --Restore--> Floating
 * ```
 *
 * - Hidden: tombol FAB INVISIBLE, panel tertutup, edge handle transparan tampil.
 * - Floating: tombol terlihat, panel tertutup, edge handle hilang.
 * - Expanded: tombol + panel terlihat, edge handle hilang.
 */
enum class OverlayPanelState { Hidden, Floating, Expanded }

enum class OverlayEvent { Tap, Drag, Close, Hide, Restore, Stop }

object OverlayStateMachine {
    fun next(state: OverlayPanelState, event: OverlayEvent): OverlayPanelState = when (event) {
        OverlayEvent.Tap -> when (state) {
            OverlayPanelState.Floating -> OverlayPanelState.Expanded
            OverlayPanelState.Expanded -> OverlayPanelState.Floating
            OverlayPanelState.Hidden -> OverlayPanelState.Hidden
        }
        OverlayEvent.Drag -> state
        OverlayEvent.Close -> if (state == OverlayPanelState.Expanded) OverlayPanelState.Floating else state
        OverlayEvent.Hide -> if (state == OverlayPanelState.Expanded) OverlayPanelState.Hidden else state
        OverlayEvent.Restore -> if (state == OverlayPanelState.Hidden) OverlayPanelState.Floating else state
        OverlayEvent.Stop -> state
    }

    fun isFabVisible(state: OverlayPanelState): Boolean = state != OverlayPanelState.Hidden

    fun isPanelVisible(state: OverlayPanelState): Boolean = state == OverlayPanelState.Expanded

    fun isEdgeHandleVisible(state: OverlayPanelState): Boolean = state == OverlayPanelState.Hidden
}

/** Pembungkus state machine dengan listener perubahan (dipakai service). */
class OverlayStateHolder(initial: OverlayPanelState = OverlayPanelState.Floating) {
    var state: OverlayPanelState = initial
        private set

    fun dispatch(event: OverlayEvent): OverlayPanelState {
        state = OverlayStateMachine.next(state, event)
        return state
    }
}
