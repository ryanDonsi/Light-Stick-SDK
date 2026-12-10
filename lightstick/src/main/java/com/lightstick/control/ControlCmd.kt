package com.lightstick.control

/**
 * Show-control command sent to FF0A via `Device.sendControl` (BLE protocol v2.2 §2.6.3, v2.3 changes).
 *
 * All commands are idempotent on the wand side (a command only acts when meaningful in the
 * current state), so resending is safe. There is no ACK — see the protocol document.
 *
 * @property cmdIndex Protocol cmdIndex value written at offset 5 of the control frame.
 * @since 2.200.0
 */
enum class ControlCmd(val cmdIndex: Int) {
    /**
     * v2.2 "enter show mode". **Unused since protocol v2.3**: v2.3 wands ignore it and lock their
     * buttons by themselves once a payload is applied (button-state model, §2.6.4). Kept only so
     * v2.2 wands still on site keep working. Do not send it to v2.3 systems.
     */
    @Deprecated("Protocol v2.3 wands ignore SHOW_ENTER; buttons lock automatically when a payload is applied.")
    SHOW_ENTER(1),

    /**
     * Unlock (v2.3): a LOCKED wand returns to IDLE so its buttons work again; if it was paused it
     * is also un-paused and turned off, otherwise the last LED is kept. Ignored during a game and
     * while waiting for group setup. A v2.3 relay also broadcasts this itself 10 s after the app
     * (payload) connection drops (§2.6.5). Send with groupMask 0 so ungrouped wands are reached.
     */
    SHOW_EXIT(2),

    /** Freeze the current effect on its current color (also stops the duration timer). */
    PAUSE(3),

    /** Restart the last effect from the beginning. Only acts while paused. */
    RESUME(4),

    /**
     * Powers the wand off. **Irreversible remotely** — the wand can only be turned back on by
     * its button. Always confirm with the user before sending.
     */
    SYSTEM_OFF(5)
}
