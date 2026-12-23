// SPDX-FileCopyrightText: 2026 YBBLab
// SPDX-License-Identifier: Apache-2.0
package com.droidance.core.device.agent.device

import android.view.KeyEvent
import kotlin.math.abs

/**
 * Shared continuation state machine for protected same-frame live control sequences.
 * Enforced identically in SkydiveProtocol and LiveDeviceSession so only explicit
 * double-tap and text-edit chains survive action-driven frame-epoch bumps.
 */
object LiveActionChain {
    const val CONT_NONE = 0
    const val CONT_DOUBLE_TAP = 1
    const val CONT_SELECT_ALL = 2
    const val CONT_DELETE = 3
    const val CONT_TYPE_TEXT = 4

    const val PROTOCOL_DOUBLE_TAP_MS = 220L
    const val DEVICE_DOUBLE_TAP_MS = 320L
    const val DOUBLE_TAP_TOLERANCE_PX = 12
    const val CHAIN_TTL_MS = 1_500L

    enum class Stage {
        NONE,
        AFTER_TAP,
        AFTER_SELECT_ALL,
        AFTER_DELETE
    }

    data class State(
        val stage: Stage = Stage.NONE,
        val authorityEpoch: Int = -1,
        val foreground: String? = null,
        val focusTarget: String? = null,
        val tapX: Int = 0,
        val tapY: Int = 0,
        val tapAtMs: Long = 0L,
        val expiresAtMs: Long = 0L
    ) {
        val active: Boolean
            get() = stage != Stage.NONE

        fun isExpired(nowMs: Long): Boolean = !active || nowMs > expiresAtMs
    }

    fun isSelectAllCombo(keyCodes: IntArray): Boolean {
        if (keyCodes.size != 2) return false
        val mod = keyCodes[0]
        val key = keyCodes[1]
        val isCtrlOrMeta = mod == KeyEvent.KEYCODE_CTRL_LEFT ||
            mod == KeyEvent.KEYCODE_CTRL_RIGHT ||
            mod == KeyEvent.KEYCODE_META_LEFT ||
            mod == KeyEvent.KEYCODE_META_RIGHT
        return isCtrlOrMeta && key == KeyEvent.KEYCODE_A
    }

    fun isDeleteKey(keyCode: Int): Boolean =
        keyCode == KeyEvent.KEYCODE_DEL || keyCode == KeyEvent.KEYCODE_FORWARD_DEL

    /**
     * Checks whether [continuationKind] may legally follow [current] under [authorityEpoch].
     * Does not check foreground equality (callers compare [State.foreground] directly).
     */
    fun canContinue(
        current: State?,
        continuationKind: Int,
        authorityEpoch: Int,
        nowMs: Long,
        tapX: Int = 0,
        tapY: Int = 0,
        maxTapAgeMs: Long = DEVICE_DOUBLE_TAP_MS,
        rightClick: Boolean = false
    ): Boolean {
        if (current == null || current.isExpired(nowMs)) return false
        if (current.authorityEpoch != authorityEpoch) return false
        return when (continuationKind) {
            CONT_DOUBLE_TAP -> {
                !rightClick &&
                    current.stage == Stage.AFTER_TAP &&
                    (nowMs - current.tapAtMs) in 0L..maxTapAgeMs &&
                    abs(tapX - current.tapX) <= DOUBLE_TAP_TOLERANCE_PX &&
                    abs(tapY - current.tapY) <= DOUBLE_TAP_TOLERANCE_PX
            }
            CONT_SELECT_ALL -> current.stage == Stage.AFTER_TAP
            CONT_DELETE -> current.stage == Stage.AFTER_TAP ||
                current.stage == Stage.AFTER_SELECT_ALL ||
                current.stage == Stage.AFTER_DELETE
            CONT_TYPE_TEXT -> current.stage == Stage.AFTER_TAP ||
                current.stage == Stage.AFTER_SELECT_ALL ||
                current.stage == Stage.AFTER_DELETE
            else -> false
        }
    }

    /** Returns the next continuation state after a successful tap, or null if no chain remains. */
    fun afterTap(
        rightClick: Boolean,
        continuationKind: Int,
        authorityEpoch: Int,
        foreground: String?,
        x: Int,
        y: Int,
        nowMs: Long,
        focusTarget: String? = null
    ): State? {
        if (rightClick || continuationKind == CONT_DOUBLE_TAP) return null
        return State(
            stage = Stage.AFTER_TAP,
            authorityEpoch = authorityEpoch,
            foreground = foreground,
            focusTarget = focusTarget,
            tapX = x,
            tapY = y,
            tapAtMs = nowMs,
            expiresAtMs = nowMs + CHAIN_TTL_MS
        )
    }

    /** Returns the next continuation state after a successful key press, or null if closed. */
    fun afterKey(
        keyCode: Int,
        authorityEpoch: Int,
        foreground: String?,
        nowMs: Long,
        focusTarget: String? = null
    ): State? {
        if (!isDeleteKey(keyCode)) return null
        return State(
            stage = Stage.AFTER_DELETE,
            authorityEpoch = authorityEpoch,
            foreground = foreground,
            focusTarget = focusTarget,
            expiresAtMs = nowMs + CHAIN_TTL_MS
        )
    }

    /** Returns the next continuation state after a successful key combo, or null if closed. */
    fun afterKeyCombo(
        keyCodes: IntArray,
        authorityEpoch: Int,
        foreground: String?,
        nowMs: Long,
        focusTarget: String? = null
    ): State? {
        if (!isSelectAllCombo(keyCodes)) return null
        return State(
            stage = Stage.AFTER_SELECT_ALL,
            authorityEpoch = authorityEpoch,
            foreground = foreground,
            focusTarget = focusTarget,
            expiresAtMs = nowMs + CHAIN_TTL_MS
        )
    }
}
