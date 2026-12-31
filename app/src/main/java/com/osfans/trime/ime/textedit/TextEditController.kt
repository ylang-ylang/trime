/*
 * SPDX-FileCopyrightText: 2026 ylang-ylang
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.ime.textedit

import android.view.KeyEvent

/**
 * Pure Kotlin state & key-event mapping for [TextEditWindow], covering
 * selection toggle mode, navigation metaState (`META_SHIFT_ON` when selecting),
 * and automatic selection reset on non-navigation commands.
 */
class TextEditController {
    enum class Direction(val keyCode: Int) {
        UP(KeyEvent.KEYCODE_DPAD_UP),
        DOWN(KeyEvent.KEYCODE_DPAD_DOWN),
        LEFT(KeyEvent.KEYCODE_DPAD_LEFT),
        RIGHT(KeyEvent.KEYCODE_DPAD_RIGHT),
        HOME(KeyEvent.KEYCODE_MOVE_HOME),
        END(KeyEvent.KEYCODE_MOVE_END),
    }

    enum class Action(val keyCode: Int, val metaState: Int) {
        SELECT_ALL(KeyEvent.KEYCODE_A, KeyEvent.META_CTRL_ON),
        COPY(KeyEvent.KEYCODE_C, KeyEvent.META_CTRL_ON),
        PASTE(KeyEvent.KEYCODE_V, KeyEvent.META_CTRL_ON),
        BACKSPACE(KeyEvent.KEYCODE_DEL, 0),
        ENTER(KeyEvent.KEYCODE_ENTER, 0),
    }

    data class KeyDispatch(
        val keyCode: Int,
        val metaState: Int,
    )

    var selecting: Boolean = false
        private set

    fun toggleSelecting(): Boolean {
        selecting = !selecting
        return selecting
    }

    fun reset() {
        selecting = false
    }

    fun dispatchNavigation(direction: Direction): KeyDispatch = KeyDispatch(
        keyCode = direction.keyCode,
        metaState = if (selecting) KeyEvent.META_SHIFT_ON else 0,
    )

    fun dispatchAction(action: Action): KeyDispatch {
        // Non-navigation editing commands complete/exit active selection mode.
        selecting = false
        return KeyDispatch(keyCode = action.keyCode, metaState = action.metaState)
    }

    companion object {
        /**
         * Classifies a touch offset `(dx, dy)` relative to the D-pad center into either
         * the inner center Select button (`null`) or one of the 4 directional quadrants.
         */
        fun classifyDpadHit(
            dx: Float,
            dy: Float,
            innerRadius: Float,
            outerRadius: Float,
        ): HitTarget {
            val distSq = dx * dx + dy * dy
            if (distSq > outerRadius * outerRadius) return HitTarget.Outside
            if (distSq <= innerRadius * innerRadius) return HitTarget.CenterSelect
            return if (kotlin.math.abs(dx) >= kotlin.math.abs(dy)) {
                if (dx < 0f) HitTarget.Quadrant(Direction.LEFT) else HitTarget.Quadrant(Direction.RIGHT)
            } else {
                if (dy < 0f) HitTarget.Quadrant(Direction.UP) else HitTarget.Quadrant(Direction.DOWN)
            }
        }
    }

    sealed interface HitTarget {
        data object Outside : HitTarget

        data object CenterSelect : HitTarget

        data class Quadrant(val direction: Direction) : HitTarget
    }
}
