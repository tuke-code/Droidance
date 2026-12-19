// SPDX-FileCopyrightText: 2026 YBBLab
// SPDX-License-Identifier: Apache-2.0

package com.droidance.agent.device

import android.content.Context
import android.text.InputType
import android.view.KeyEvent
import android.view.SurfaceView
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputMethodManager

/** A focused mirror can serve the selected system keyboard without an intermediate text field. */
internal class ViewerKeyboardSurface(
    context: Context,
    private val dispatch: (String, String?, Int) -> Boolean
) : SurfaceView(context) {
    private var target: String? = null
    private var connection: ViewerConnection? = null
    private val keyboard get() = context.getSystemService(InputMethodManager::class.java)
    val editing get() = target != null

    fun showKeyboard(window: String) {
        disconnect()
        target = window
        isFocusableInTouchMode = true
        requestFocus()
        keyboard.restartInput(this)
        keyboard.showSoftInput(this, InputMethodManager.SHOW_IMPLICIT)
    }

    fun hideKeyboard() {
        if (!editing) return
        disconnect()
        if (hasWindowFocus()) keyboard.hideSoftInputFromWindow(windowToken, 0)
        clearFocus()
    }

    private fun disconnect() {
        target = null
        connection?.closeConnection()
        connection = null
    }

    override fun onCheckIsTextEditor() = editing

    override fun onCreateInputConnection(outAttrs: EditorInfo): InputConnection? {
        val window = target ?: return null
        outAttrs.inputType = InputType.TYPE_CLASS_TEXT
        outAttrs.imeOptions = EditorInfo.IME_ACTION_NONE or EditorInfo.IME_FLAG_NO_EXTRACT_UI or
            EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
        outAttrs.initialSelStart = 0
        outAttrs.initialSelEnd = 0
        connection?.closeConnection()
        return ViewerConnection(window).also { connection = it }
    }

    /** Only uncommitted composition lives here. A candidate or emoji is sent as one Unicode string. */
    private inner class ViewerConnection(private val window: String) :
        BaseInputConnection(this@ViewerKeyboardSurface, true) {
        private var closed = false

        override fun closeConnection() {
            closed = true
            super.closeConnection()
            editable?.clear()
        }

        override fun commitText(text: CharSequence, newCursorPosition: Int): Boolean {
            if (closed) return false
            super.finishComposingText()
            editable?.clear()
            return when {
                text.isEmpty() -> true
                text.toString() == "\n" -> sendKey(KeyEvent.KEYCODE_ENTER)
                else -> dispatch(window, text.toString(), 0)
            }
        }

        override fun finishComposingText(): Boolean {
            if (closed) return super.finishComposingText()
            return commitText(editable?.toString().orEmpty(), 1)
        }

        override fun performEditorAction(actionCode: Int) = finishComposingText() && sendKey(KeyEvent.KEYCODE_ENTER)

        override fun sendKeyEvent(event: KeyEvent): Boolean {
            if (closed) return false
            if (event.action == KeyEvent.ACTION_UP) return true
            if (event.action != KeyEvent.ACTION_DOWN) return false
            return when (event.keyCode) {
                KeyEvent.KEYCODE_ENTER -> performEditorAction(EditorInfo.IME_ACTION_NONE)
                KeyEvent.KEYCODE_DEL -> deleteSurroundingText(1, 0)
                KeyEvent.KEYCODE_FORWARD_DEL -> deleteSurroundingText(0, 1)
                else -> event.unicodeChar.takeIf { it > 0 }?.let {
                    commitText(String(Character.toChars(it)), 1)
                } ?: false
            }
        }

        override fun deleteSurroundingTextInCodePoints(beforeLength: Int, afterLength: Int): Boolean =
            deleteSurroundingText(beforeLength, afterLength)

        override fun deleteSurroundingText(beforeLength: Int, afterLength: Int): Boolean {
            if (closed || beforeLength < 0 || afterLength < 0) return false
            val composing = editable?.toString().orEmpty()
            if (composing.isNotEmpty()) {
                val count = minOf(beforeLength, composing.codePointCount(0, composing.length))
                return setComposingText(composing.substring(0, composing.offsetByCodePoints(composing.length, -count)), 1)
            }
            // Android editor key handling deletes a whole grapheme (including joined emoji).
            // Never expand a UTF-16 length from an IME into multiple unknown remote deletions.
            if (beforeLength > 0 && !sendKey(KeyEvent.KEYCODE_DEL)) return false
            return afterLength == 0 || sendKey(KeyEvent.KEYCODE_FORWARD_DEL)
        }

        private fun sendKey(key: Int) = !closed && dispatch(window, null, key)
    }
}
