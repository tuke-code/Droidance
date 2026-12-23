// SPDX-FileCopyrightText: 2026 YBBLab
// SPDX-License-Identifier: Apache-2.0

package com.droidance.core.device.agent.device;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;

/** The robot's own hand, shared by the main display and preview. Pivot is always the fingertip. */
public final class RobotHandPainter {
    private static final int TRAIL_SEGMENTS = 10;
    private static final int GLOW_R = 139;
    private static final int GLOW_G = 127;
    private static final int GLOW_B = 246;
    private static final int CORE_R = 232;
    private static final int CORE_G = 230;
    private static final int CORE_B = 255;

    private final Paint bitmapPaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG | Paint.DITHER_FLAG);
    private final Paint feedbackPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint shadowPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF bounds = new RectF();

    public void draw(Canvas canvas, Bitmap hand, float sx, float sy, float ex, float ey,
                     CursorMotion.Frame frame, boolean swipe, boolean animate, float density) {
        if (frame.alpha <= 0f) return;
        float x = sx + (ex - sx) * frame.progress;
        float y = sy + (ey - sy) * frame.progress;
        if (swipe && frame.animating) {
            float dx = ex - sx, dy = ey - sy;
            float distance = (float) Math.hypot(dx, dy);
            float tail = Math.max(0f, frame.progress - 68f * density / Math.max(1f, distance));
            drawTaperedSegmentTrail(canvas, sx + dx * tail, sy + dy * tail, x, y, frame.alpha, density);
        } else if (animate && frame.feedback > 0f) {
            drawTapRipple(canvas, x, y, frame.feedback, frame.alpha, density);
        }
        float tilt = (animate && swipe)
                ? Math.max(-10f, Math.min(10f, (ex - sx) / 80f)) * (float) Math.sin(Math.PI * frame.progress)
                : 0f;
        drawHandSprite(canvas, hand, x, y, tilt, frame.press, frame.alpha, animate, false, density);
    }

    public void draw(Canvas canvas, Bitmap hand, float swipeStartX, float swipeStartY,
                     CursorMotion.MotionSample sample, boolean animate, float density) {
        draw(canvas, hand, swipeStartX, swipeStartY, sample, null, 0, animate, density);
    }

    public void draw(Canvas canvas, Bitmap hand, float swipeStartX, float swipeStartY,
                     CursorMotion.MotionSample sample, float[] dragPoints, int dragPointCount,
                     boolean animate, float density) {
        if (sample.alpha <= 0f) return;
        float x = sample.x;
        float y = sample.y;
        if (sample.isSwiping && sample.animating) {
            if (dragPoints != null && dragPointCount >= 2) {
                drawPolylineTrail(canvas, dragPoints, dragPointCount, sample.alpha, density);
            } else {
                float dx = x - swipeStartX, dy = y - swipeStartY;
                float distance = (float) Math.hypot(dx, dy);
                float tail = Math.max(0f, sample.swipeProgress - 72f * density / Math.max(1f, distance));
                drawTaperedSegmentTrail(canvas, swipeStartX + dx * tail, swipeStartY + dy * tail, x, y, sample.alpha, density);
            }
            drawContactGlow(canvas, x, y, 0.72f, sample.alpha, density);
        } else if (animate && sample.feedback > 0f) {
            drawTapRipple(canvas, x, y, sample.feedback, sample.alpha, density);
        } else if (sample.isTraveling) {
            // Subtle trailing glow while zipping toward the next target.
            drawContactGlow(canvas, x, y, 0.25f, sample.alpha, density);
        }
        drawHandSprite(canvas, hand, x, y, sample.tilt, sample.press, sample.alpha, animate, sample.isTraveling, density);
    }

    private void drawTapRipple(Canvas canvas, float x, float y, float feedback, float alpha, float density) {
        float p = 1f - Math.max(0f, Math.min(1f, feedback));
        // Smooth ease-out expansion so the ring bursts crisply then drifts away.
        float inv = 1f - p;
        float eased = 1f - inv * inv * inv;

        // Soft luminous contact pulse right under the fingertip.
        if (p < 0.75f) {
            float glowFade = (1f - p / 0.75f);
            float glowAlpha = glowFade * glowFade * alpha;
            feedbackPaint.setStyle(Paint.Style.FILL);
            feedbackPaint.setColor(Color.rgb(GLOW_R, GLOW_G, GLOW_B));
            feedbackPaint.setAlpha(Math.round(74f * glowAlpha));
            canvas.drawCircle(x, y, (6f + 10f * eased) * density, feedbackPaint);

            feedbackPaint.setColor(Color.rgb(CORE_R, CORE_G, CORE_B));
            feedbackPaint.setAlpha(Math.round(135f * glowAlpha));
            canvas.drawCircle(x, y, (3f + 4f * eased) * density, feedbackPaint);
        }

        // Primary crisp expanding ring with tapering stroke.
        float ringAlpha = (1f - p) * (1f - p * 0.4f) * alpha;
        feedbackPaint.setStyle(Paint.Style.STROKE);
        feedbackPaint.setColor(Color.rgb(GLOW_R, GLOW_G, GLOW_B));
        feedbackPaint.setStrokeWidth((2.4f - 1.5f * eased) * density);
        feedbackPaint.setAlpha(Math.round(190f * ringAlpha));
        canvas.drawCircle(x, y, (5f + 22f * eased) * density, feedbackPaint);

        // Delayed inner echo ring for tactile depth.
        if (p > 0.14f) {
            float p2 = (p - 0.14f) / 0.86f;
            float inv2 = 1f - p2;
            float eased2 = 1f - inv2 * inv2;
            feedbackPaint.setColor(Color.rgb(CORE_R, CORE_G, CORE_B));
            feedbackPaint.setStrokeWidth((1.5f - 0.9f * eased2) * density);
            feedbackPaint.setAlpha(Math.round(135f * (1f - p2) * alpha));
            canvas.drawCircle(x, y, (3f + 14f * eased2) * density, feedbackPaint);
        }
    }

    private void drawContactGlow(Canvas canvas, float x, float y, float intensity, float alpha, float density) {
        feedbackPaint.setStyle(Paint.Style.FILL);
        feedbackPaint.setColor(Color.rgb(GLOW_R, GLOW_G, GLOW_B));
        feedbackPaint.setAlpha(Math.round(62f * intensity * alpha));
        canvas.drawCircle(x, y, 10f * density, feedbackPaint);
        feedbackPaint.setColor(Color.rgb(CORE_R, CORE_G, CORE_B));
        feedbackPaint.setAlpha(Math.round(120f * intensity * alpha));
        canvas.drawCircle(x, y, 3.8f * density, feedbackPaint);
    }

    private void drawTaperedSegmentTrail(Canvas canvas, float sx, float sy, float ex, float ey,
                                         float alpha, float density) {
        feedbackPaint.setStyle(Paint.Style.STROKE);
        feedbackPaint.setStrokeCap(Paint.Cap.ROUND);
        for (int i = 0; i < TRAIL_SEGMENTS; i++) {
            float t0 = i / (float) TRAIL_SEGMENTS;
            float t1 = (i + 1) / (float) TRAIL_SEGMENTS;
            float x0 = sx + (ex - sx) * t0;
            float y0 = sy + (ey - sy) * t0;
            float x1 = sx + (ex - sx) * t1;
            float y1 = sy + (ey - sy) * t1;
            float fade = t1 * t1;
            // Soft outer halo.
            feedbackPaint.setColor(Color.rgb(GLOW_R, GLOW_G, GLOW_B));
            feedbackPaint.setStrokeWidth((1.5f + 6.5f * t1) * density);
            feedbackPaint.setAlpha(Math.round(78f * fade * alpha));
            canvas.drawLine(x0, y0, x1, y1, feedbackPaint);
            // Crisp bright core.
            feedbackPaint.setColor(Color.rgb(CORE_R, CORE_G, CORE_B));
            feedbackPaint.setStrokeWidth((0.8f + 2.4f * t1) * density);
            feedbackPaint.setAlpha(Math.round(165f * fade * alpha));
            canvas.drawLine(x0, y0, x1, y1, feedbackPaint);
        }
    }

    private void drawPolylineTrail(Canvas canvas, float[] points, int count, float alpha, float density) {
        feedbackPaint.setStyle(Paint.Style.STROKE);
        feedbackPaint.setStrokeCap(Paint.Cap.ROUND);
        feedbackPaint.setStrokeJoin(Paint.Join.ROUND);
        int segments = count - 1;
        for (int i = 0; i < segments; i++) {
            float t = (i + 1) / (float) segments;
            float fade = t * t;
            float x0 = points[i * 2];
            float y0 = points[i * 2 + 1];
            float x1 = points[(i + 1) * 2];
            float y1 = points[(i + 1) * 2 + 1];
            feedbackPaint.setColor(Color.rgb(GLOW_R, GLOW_G, GLOW_B));
            feedbackPaint.setStrokeWidth((1.5f + 6.5f * t) * density);
            feedbackPaint.setAlpha(Math.round(78f * fade * alpha));
            canvas.drawLine(x0, y0, x1, y1, feedbackPaint);
            feedbackPaint.setColor(Color.rgb(CORE_R, CORE_G, CORE_B));
            feedbackPaint.setStrokeWidth((0.8f + 2.4f * t) * density);
            feedbackPaint.setAlpha(Math.round(165f * fade * alpha));
            canvas.drawLine(x0, y0, x1, y1, feedbackPaint);
        }
    }

    private void drawHandSprite(Canvas canvas, Bitmap hand, float x, float y, float tilt,
                                float press, float alpha, boolean animate, boolean hovering, float density) {
        float width = hand.getWidth(), height = hand.getHeight();
        // Subtle lift shadow under the fingertip when hovering; tightens down cleanly when pressed.
        float lift = hovering ? 1f : Math.max(0f, (press - 0.86f) / 0.14f);
        if (animate) {
            shadowPaint.setStyle(Paint.Style.FILL);
            shadowPaint.setColor(Color.BLACK);
            shadowPaint.setAlpha(Math.round((hovering ? 36f : 26f + 16f * (1f - lift)) * alpha));
            float sx = x + (hovering ? 4f : 1.5f + 2f * lift) * density;
            float sy = y + (hovering ? 8f : 3f + 4f * lift) * density;
            canvas.drawCircle(sx, sy, (8.5f + 2.5f * lift) * density, shadowPaint);
        }
        bounds.set(x - width * CursorMotion.HOTSPOT_X, y - height * CursorMotion.HOTSPOT_Y,
                x + width * (1f - CursorMotion.HOTSPOT_X), y + height * (1f - CursorMotion.HOTSPOT_Y));
        bitmapPaint.setAlpha(Math.round(255f * alpha));
        canvas.save();
        if (animate) {
            canvas.rotate(tilt, x, y);
            // Tactile squash-and-stretch plus slight elevation scale while traveling.
            float hoverScale = hovering ? 1.04f : 1f;
            float scaleX = hoverScale * (1f + (1f - press) * 0.28f);
            float scaleY = hoverScale * press;
            canvas.scale(scaleX, scaleY, x, y);
        }
        canvas.drawBitmap(hand, null, bounds, bitmapPaint);
        canvas.restore();
    }
}
