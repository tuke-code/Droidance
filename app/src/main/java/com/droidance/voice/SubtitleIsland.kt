// SPDX-FileCopyrightText: 2026 YBBLab
// SPDX-License-Identifier: Apache-2.0
package com.droidance.voice

import android.content.Context
import android.content.res.Configuration
import com.droidance.settings.AppThemeMode
import com.droidance.settings.GeneralSettingsRepository
import android.graphics.*
import android.graphics.drawable.*
import android.text.TextUtils
import android.view.*
import android.widget.*
import com.droidance.R
import com.droidance.ui.mascot.*

/** One shell surface for both ordinary main-screen turns and continuous Live. */
internal class SubtitleIsland(context: Context, val live: Boolean) : LinearLayout(context) {
    private val density = resources.displayMetrics.density
    private fun dp(value: Int) = (value * density).toInt()
    private val header = LinearLayout(context)
    private val mascot = IslandMascot(context)
    private val status = TextView(context)
    private val arrow = ImageView(context)
    val caption = TextView(context)
    val mic = ImageButton(context)
    val sound = ImageButton(context)
    val resume = ImageButton(context)
    val end = ImageButton(context)
    private val buttons = listOf(mic, sound, resume, end)
    private val actions = LinearLayout(context)
    var changed: () -> Unit = {}
    private var compact = false
    private val dark = when (GeneralSettingsRepository(context).themeMode()) {
        AppThemeMode.DARK -> true
        AppThemeMode.LIGHT -> false
        AppThemeMode.SYSTEM -> resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK ==
            Configuration.UI_MODE_NIGHT_YES
    }
    private val ink = if (dark) 0xfff2f6ff.toInt() else 0xff202b40.toInt()

    init {
        orientation = VERTICAL
        gravity = Gravity.CENTER_HORIZONTAL
        background = GradientDrawable(GradientDrawable.Orientation.TL_BR,
            if (dark) intArrayOf(0xff26384a.toInt(), 0xff222236.toInt())
            else intArrayOf(0xffe0f5ff.toInt(), 0xfff5f7ff.toInt(), 0xffe8e6ff.toInt())).apply {
            cornerRadius = dp(25).toFloat()
            setStroke(dp(1), if (dark) 0x34ffffff else 0x445f7bbe)
        }
        header.gravity = Gravity.CENTER_VERTICAL
        header.filterTouchesWhenObscured = true
        header.addView(mascot, dp(44), dp(44))
        resume.visibility = GONE
        status.setTextColor(ink)
        status.typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        status.textSize = 13f
        status.setSingleLine()
        status.ellipsize = TextUtils.TruncateAt.END
        status.setPadding(dp(7), 0, 0, 0)
        header.addView(status, LayoutParams(0, -2, 1f))
        arrow.setImageResource(R.drawable.ic_island_fold)
        arrow.setColorFilter(if (dark) 0xffc2ccdc.toInt() else 0xff61718c.toInt())
        header.addView(arrow, dp(20), dp(20))
        caption.textSize = 14f
        caption.setTextColor(ink)
        caption.maxLines = 2
        caption.ellipsize = TextUtils.TruncateAt.END
        caption.setPadding(dp(12), dp(1), dp(12), dp(11))
        caption.filterTouchesWhenObscured = true
        buttons.forEach { button ->
            button.filterTouchesWhenObscured = true
            button.scaleType = ImageView.ScaleType.FIT_CENTER
        }
        header.setOnClickListener { toggleDetails() }
        end.setImageResource(R.drawable.ic_island_end)
        end.contentDescription = context.getString(if (live) R.string.live_stop else R.string.voice_stop)
        arrange()
    }

    fun toggleDetails() {
        compact = !compact
        arrange()
        changed()
    }

    fun showCaption(text: String) {
        caption.text = text
        caption.visibility = if (text.isBlank()) GONE else VISIBLE
        changed()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val max = (resources.displayMetrics.widthPixels - dp(32)).coerceAtLeast(dp(240))
        val width = resolveSize(minOf(dp(if (compact && resume.visibility != VISIBLE) 204 else 304), max), widthMeasureSpec)
        super.onMeasure(MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY), heightMeasureSpec)
    }

    private fun arrange() {
        if (actions.parent == null) {
            setPadding(dp(5), dp(2), dp(5), dp(2))
            addView(actions, 0, LayoutParams(-1, dp(44)))
            actions.addView(header, LayoutParams(0, -1, 1f))
            buttons.forEach { button ->
                actions.addView(button, dp(44), dp(44))
                style(button)
            }
        }
        header.gravity = if (compact) Gravity.CENTER else Gravity.CENTER_VERTICAL
        header.setPadding(if (compact) 0 else dp(10), 0, 0, 0)
        status.visibility = if (compact) GONE else VISIBLE
        arrow.visibility = if (compact) GONE else VISIBLE
        header.contentDescription = context.getString(if (compact) R.string.island_expand else R.string.island_fold)
        if (live) {
            caption.setSingleLine(compact)
            caption.setHorizontallyScrolling(false)
            caption.maxLines = if (compact) 1 else 2
            caption.ellipsize = if (compact) TextUtils.TruncateAt.START else TextUtils.TruncateAt.END
            caption.gravity = if (compact) Gravity.CENTER else Gravity.START
            caption.visibility = if (caption.text.isBlank()) GONE else VISIBLE
        }
        if (!live && compact) removeView(caption)
        else if (caption.parent == null) addView(caption, 1, LayoutParams(-1, -2))
    }

    private fun style(button: ImageButton) {
        val fill = when {
            button === end -> 0xffed424e.toInt()
            button.isSelected -> if (dark) 0xff42485c.toInt() else 0xffd5dcef.toInt()
            else -> Color.TRANSPARENT
        }
        button.setColorFilter(if (button === end) Color.WHITE else ink)
        val circle = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(fill) }
        button.background = InsetDrawable(RippleDrawable(android.content.res.ColorStateList.valueOf(if (dark) 0x44ffffff else 0x226077aa),
            circle, null), dp(7))
        val padding = dp(if (button === resume) 12 else 13)
        button.setPadding(padding, padding, padding, padding)
    }

    fun render(listening: Boolean, reading: Boolean, paused: Boolean, state: Int) {
        status.setText(state)
        androidx.core.view.ViewCompat.setStateDescription(header, context.getString(state))
        mascot.dance = !paused && (!live || listening)
        resume.visibility = if (!live && paused) VISIBLE else GONE
        fun icon(button: ImageButton, off: Boolean, drawable: Int, description: Int) {
            button.isSelected = off
            button.setImageResource(drawable)
            button.contentDescription = context.getString(description)
            style(button)
        }
        icon(mic, live && !listening, if (live && !listening) R.drawable.ic_island_mic_off else R.drawable.ic_live_mic,
            if (!live) R.string.voice_input else if (listening) R.string.island_mic_off else R.string.island_mic_on)
        icon(sound, !reading, if (reading) R.drawable.ic_live_sound else R.drawable.ic_live_mute,
            if (reading) R.string.voice_read_off else R.string.voice_read_on)
        if (!live && paused) icon(resume, false, R.drawable.ic_overlay_play, R.string.voice_continue)
    }

    private class IslandMascot(context: Context) : View(context) {
        private val painter = MascotPainter(context)
        private val frame = RectF()
        var dance = true
            set(value) { field = value; invalidate() }

        override fun onDraw(canvas: Canvas) {
            val reduced = !android.animation.ValueAnimator.areAnimatorsEnabled()
            val pose = if (dance) MascotMotion.loopingDancePose(drawingTime, reduced)
                else MascotMotion.pose(drawingTime, MascotMood.LISTENING, reduced)
            frame.set(0f, 0f, width.toFloat(), height.toFloat())
            painter.draw(canvas, frame, MascotFraming.FULL, pose)
            if (!reduced) postInvalidateDelayed(40)
        }
    }
}
