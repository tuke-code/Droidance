// SPDX-FileCopyrightText: 2026 YBBLab
// SPDX-License-Identifier: Apache-2.0
package com.droidance.voice

import android.content.Context
import android.graphics.*
import android.graphics.drawable.*
import android.text.TextUtils
import android.view.*
import android.widget.*
import com.droidance.R
import kotlin.math.sin

/** One shell surface for both ordinary main-screen turns and continuous Live. */
internal class SubtitleIsland(context: Context, val live: Boolean) : LinearLayout(context) {
    private val density = resources.displayMetrics.density
    private fun dp(value: Int) = (value * density).toInt()
    private val header = LinearLayout(context)
    private val bars = Wave(context)
    private val status = TextView(context)
    private val arrow = ImageView(context)
    val caption = TextView(context)
    val mic = ImageButton(context)
    val sound = ImageButton(context)
    val pause = ImageButton(context)
    val end = ImageButton(context)
    private val buttons = listOf(mic, sound, pause, end)
    private val actions = LinearLayout(context)
    var changed: () -> Unit = {}
    private var compact = live

    init {
        orientation = VERTICAL
        gravity = Gravity.CENTER_HORIZONTAL
        background = GradientDrawable(GradientDrawable.Orientation.TL_BR,
            intArrayOf(0xff1a1b1f.toInt(), 0xff08090b.toInt())).apply {
            cornerRadius = dp(25).toFloat()
            setStroke(dp(1), 0x19ffffff)
        }
        header.gravity = Gravity.CENTER_VERTICAL
        header.filterTouchesWhenObscured = true
        header.addView(bars, dp(24), dp(30))
        status.setTextColor(Color.WHITE)
        status.textSize = 13f
        status.setSingleLine()
        status.ellipsize = TextUtils.TruncateAt.END
        status.setPadding(dp(7), 0, 0, 0)
        header.addView(status, LayoutParams(0, -2, 1f))
        arrow.setImageResource(R.drawable.ic_island_fold)
        arrow.setColorFilter(0xffa8a9af.toInt())
        header.addView(arrow, dp(20), dp(20))
        caption.textSize = 14f
        caption.setTextColor(0xfff4f4f7.toInt())
        caption.maxLines = 2
        caption.ellipsize = TextUtils.TruncateAt.END
        caption.setPadding(dp(12), dp(1), dp(12), dp(11))
        caption.filterTouchesWhenObscured = true
        buttons.forEach { button ->
            button.filterTouchesWhenObscured = true
            button.scaleType = ImageView.ScaleType.FIT_CENTER
        }
        header.setOnClickListener { compact = !compact; arrange(); changed() }
        end.setImageResource(R.drawable.ic_island_end)
        end.contentDescription = context.getString(if (live) R.string.live_stop else R.string.voice_stop)
        arrange()
    }

    fun showCaption(text: String) {
        caption.text = text
        caption.visibility = if (text.isBlank()) GONE else VISIBLE
        changed()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val max = (resources.displayMetrics.widthPixels - dp(32)).coerceAtLeast(dp(240))
        val width = resolveSize(minOf(dp(if (compact) 240 else 288), max), widthMeasureSpec)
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
            button.isSelected -> 0xff303137.toInt()
            else -> Color.TRANSPARENT
        }
        button.setColorFilter(if (button.isSelected) 0xffc9cbd2.toInt() else 0xfff5f6f8.toInt())
        val circle = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(fill) }
        button.background = InsetDrawable(RippleDrawable(android.content.res.ColorStateList.valueOf(0x44ffffff),
            circle, null), dp(if (button === end) 5 else 6))
        val padding = dp(if (button === pause) 10 else 12)
        button.setPadding(padding, padding, padding, padding)
    }

    fun render(listening: Boolean, reading: Boolean, paused: Boolean, state: Int) {
        status.setText(state)
        androidx.core.view.ViewCompat.setStateDescription(header, context.getString(state))
        bars.running = !paused && (!live || listening)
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
        icon(pause, paused, if (paused) R.drawable.ic_overlay_play else R.drawable.ic_overlay_pause,
            if (paused) R.string.voice_continue else R.string.voice_pause)
    }

    private class Wave(context: Context) : View(context) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeCap = Paint.Cap.ROUND }
        private val heights = floatArrayOf(.32f,.65f,.84f,.59f,.32f)
        private val colors = intArrayOf(0x78e1ed,0x83d4fc,0xa3baff,0xb4a6ff,0xc3a0ff)
        var running = true
            set(value) { field = value; invalidate() }

        override fun onDraw(canvas: Canvas) {
            paint.strokeWidth = width / 8f
            val animate = running && android.animation.ValueAnimator.areAnimatorsEnabled()
            for (i in colors.indices) {
                paint.color = if (running) colors[i] or Color.BLACK else Color.GRAY
                val x = (i + .5f) * width / 5
                val amount = if (animate) .7f + .28f * sin(drawingTime / 200.0 + i * 1.6).toFloat() else .75f
                val half = if (running) heights[i] * height * .5f * amount else .5f
                canvas.drawLine(x, height / 2f - half, x, height / 2f + half, paint)
            }
            if (animate) postInvalidateDelayed(40)
        }
    }
}
