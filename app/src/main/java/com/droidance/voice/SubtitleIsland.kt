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
internal class SubtitleIsland(context: Context, private val live: Boolean) : LinearLayout(context) {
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
    private var compact = false

    init {
        orientation = VERTICAL
        gravity = Gravity.CENTER_HORIZONTAL
        background = GradientDrawable(GradientDrawable.Orientation.TL_BR,
            intArrayOf(0xff26272c.toInt(), 0xff111216.toInt())).apply {
            cornerRadius = dp(25).toFloat()
            setStroke(1, 0x28ffffff)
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
        header.addView(arrow, dp(20), dp(20))
        caption.textSize = 15f
        caption.setTextColor(0xfff4f4f7.toInt())
        caption.maxLines = 2
        caption.ellipsize = TextUtils.TruncateAt.END
        caption.setPadding(0, 0, 0, dp(9))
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

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val max = (resources.displayMetrics.widthPixels - dp(32)).coerceAtLeast(dp(240))
        val width = resolveSize(minOf(dp(if (compact) 284 else 320), max), widthMeasureSpec)
        super.onMeasure(MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY), heightMeasureSpec)
    }

    private fun arrange() {
        actions.removeAllViews()
        (header.parent as? ViewGroup)?.removeView(header)
        removeView(caption)
        removeView(actions)
        setPadding(dp(if (compact) 12 else 17), dp(3), dp(if (compact) 6 else 17), dp(if (compact) 3 else 11))
        arrow.visibility = if (compact) GONE else VISIBLE
        header.contentDescription = context.getString(if (compact) R.string.island_expand else R.string.island_fold)
        if (compact) actions.addView(header, LayoutParams(0, dp(46), 1f))
        else {
            addView(header, 0, LayoutParams(-1, dp(44)))
            addView(caption, 1, LayoutParams(-1, -2))
        }
        buttons.forEachIndexed { index, button ->
            if (!compact && index > 0) actions.addView(Space(context), LayoutParams(0, 1, 1f))
            val size = if (compact) 44 else 48
            button.setPadding(dp(13), dp(13), dp(13), dp(13))
            actions.addView(button, dp(size), dp(size))
            style(button)
        }
        addView(actions, if (compact) 0 else 2, LayoutParams(-1, -2))
    }

    private fun style(button: ImageButton) {
        val fill = when {
            button === end -> 0xfff34550.toInt()
            button.isSelected -> 0xffeeeeef.toInt()
            else -> 0xff333439.toInt()
        }
        button.setColorFilter(if (button.isSelected) 0xff16171b.toInt() else Color.WHITE)
        val circle = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(fill) }
        button.background = InsetDrawable(RippleDrawable(android.content.res.ColorStateList.valueOf(0x44ffffff),
            circle, null), dp(if (compact) 4 else 3))
    }

    fun render(listening: Boolean, reading: Boolean, paused: Boolean, state: Int) {
        status.setText(state)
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
        private val colors = intArrayOf(0x77dbff,0x83c6ff,0xa8a2ff,0xd299fc,0xf7aad7)
        var running = true
            set(value) { field = value; invalidate() }

        override fun onDraw(canvas: Canvas) {
            paint.strokeWidth = width / 8f
            val animate = running && android.animation.ValueAnimator.areAnimatorsEnabled()
            for (i in colors.indices) {
                paint.color = if (running) colors[i] or Color.BLACK else Color.GRAY
                val x = (i + .5f) * width / 5
                val amount = if (animate) .7f + .28f * sin(drawingTime / 155.0 + i * 1.6).toFloat() else .75f
                val half = if (running) heights[i] * height * .5f * amount else .5f
                canvas.drawLine(x, height / 2f - half, x, height / 2f + half, paint)
            }
            if (animate) postInvalidateDelayed(40)
        }
    }
}
