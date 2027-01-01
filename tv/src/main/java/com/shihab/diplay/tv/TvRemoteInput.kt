package com.shihab.diplay.tv

import android.view.KeyEvent
import com.shilapi.xcertplay.airplay.AirPlayKnobState
import com.shilapi.xcertplay.orchestration.CarPlayController

/**
 * Translates TV remote keys into CarPlay's Multi-axis Controller HID interface:
 * - D-pad Up / Down / Left / Right -> 4-way directional nudge (X/Y axes) for 2D focus navigation.
 * - Channel / Page Up & Down -> rotary wheel (-1 / +1) for linear scrolling.
 * - Center / Enter -> Select, Back -> Back, Home -> Home.
 */
internal object TvRemoteInput {
    private const val NUDGE_AXIS = 127
    private const val WHEEL_STEP = 1
    private const val HELD_REPEAT_INTERVAL = 3

    fun dispatch(event: KeyEvent, controller: CarPlayController?): Boolean {
        if (controller == null) return false

        val nudgeState = when (event.keyCode) {
            KeyEvent.KEYCODE_DPAD_LEFT -> AirPlayKnobState(x = -NUDGE_AXIS)
            KeyEvent.KEYCODE_DPAD_RIGHT -> AirPlayKnobState(x = NUDGE_AXIS)
            KeyEvent.KEYCODE_DPAD_UP -> AirPlayKnobState(y = -NUDGE_AXIS)
            KeyEvent.KEYCODE_DPAD_DOWN -> AirPlayKnobState(y = NUDGE_AXIS)
            else -> null
        }
        if (nudgeState != null) {
            return when (event.action) {
                KeyEvent.ACTION_DOWN -> {
                    val shouldSend = event.repeatCount == 0 || event.repeatCount % HELD_REPEAT_INTERVAL == 0
                    if (!shouldSend) true else controller.sendKnob(nudgeState, true)
                }
                KeyEvent.ACTION_UP -> true
                else -> false
            }
        }

        val wheelDelta = when (event.keyCode) {
            KeyEvent.KEYCODE_CHANNEL_UP,
            KeyEvent.KEYCODE_PAGE_UP -> -WHEEL_STEP
            KeyEvent.KEYCODE_CHANNEL_DOWN,
            KeyEvent.KEYCODE_PAGE_DOWN -> WHEEL_STEP
            else -> null
        }
        if (wheelDelta != null) {
            return when (event.action) {
                KeyEvent.ACTION_DOWN -> {
                    val shouldSend = event.repeatCount == 0 || event.repeatCount % HELD_REPEAT_INTERVAL == 0
                    if (!shouldSend) true else controller.sendKnob(AirPlayKnobState(wheel = wheelDelta), true)
                }
                KeyEvent.ACTION_UP -> true
                else -> false
            }
        }

        val stateDown = when (event.keyCode) {
            KeyEvent.KEYCODE_DPAD_CENTER,
            KeyEvent.KEYCODE_ENTER,
            KeyEvent.KEYCODE_NUMPAD_ENTER -> AirPlayKnobState(select = true)
            KeyEvent.KEYCODE_BACK -> AirPlayKnobState(back = true)
            KeyEvent.KEYCODE_HOME -> AirPlayKnobState(home = true)
            else -> return false
        }
        return when (event.action) {
            KeyEvent.ACTION_DOWN -> if (event.repeatCount == 0) controller.sendKnob(stateDown, false) else true
            KeyEvent.ACTION_UP -> controller.sendKnob(AirPlayKnobState(), false)
            else -> false
        }
    }
}
