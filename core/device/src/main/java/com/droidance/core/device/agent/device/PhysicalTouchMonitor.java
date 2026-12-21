// SPDX-FileCopyrightText: 2026 YBBLab
// SPDX-License-Identifier: Apache-2.0

package com.droidance.core.device.agent.device;

import android.graphics.Rect;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Process;
import android.util.Log;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

/**
 * Monitors physical touch events directly from kernel evdev nodes inside the authorized
 * shell/root process so Live mode can immediately hold queued AI inputs when a user touches
 * the screen. Injected InputManager events never traverse /dev/input, and denied nodes fail
 * closed silently.
 */
public final class PhysicalTouchMonitor implements AutoCloseable {
    private static final String TAG = "DroidanceTouchOverride";
    private static final long RELEASE_SETTLE_MS = 300L;
    private static final int EV_KEY = 0x01;
    private static final int EV_ABS = 0x03;
    private static final int BTN_TOUCH = 0x14A;
    private static final int ABS_MT_TRACKING_ID = 0x39;

    private final BooleanSupplier isSyntheticInput;
    @SuppressWarnings("unused")
    private final Supplier<Rect> excludedBounds;
    private final Runnable onTouchDown;
    private final Runnable onTouchSettled;

    private final AtomicBoolean closed = new AtomicBoolean(false);
    private final AtomicInteger activeContacts = new AtomicInteger(0);
    private final List<FileInputStream> streams = new ArrayList<>();
    private final List<Thread> readers = new ArrayList<>();
    private HandlerThread timerThread;
    private Handler timerHandler;
    private volatile boolean userTouching;
    private final Runnable releaseTask = new Runnable() {
        @Override
        public void run() {
            if (closed.get() || userTouching) return;
            onTouchSettled.run();
        }
    };

    public PhysicalTouchMonitor(
            BooleanSupplier isSyntheticInput,
            Supplier<Rect> excludedBounds,
            Runnable onTouchDown,
            Runnable onTouchSettled
    ) {
        this.isSyntheticInput = isSyntheticInput;
        this.excludedBounds = excludedBounds;
        this.onTouchDown = onTouchDown;
        this.onTouchSettled = onTouchSettled;
    }

    public boolean start() {
        if (closed.get()) return false;
        File dir = new File("/dev/input");
        File[] nodes = dir.listFiles((parent, name) -> name.startsWith("event"));
        if (nodes == null || nodes.length == 0) return false;
        int eventSize = Process.is64Bit() ? 24 : 16;
        int typeOffset = Process.is64Bit() ? 16 : 8;
        List<FileInputStream> opened = new ArrayList<>();
        for (File node : nodes) {
            if (!node.canRead()) continue;
            try {
                opened.add(new FileInputStream(node));
            } catch (IOException | SecurityException ignored) {
                // Skip unreadable nodes without failing the live session.
            }
        }
        if (opened.isEmpty()) return false;
        HandlerThread ht = new HandlerThread("droidance-live-touch-timer");
        ht.start();
        timerThread = ht;
        timerHandler = new Handler(ht.getLooper());
        synchronized (streams) {
            streams.addAll(opened);
        }
        for (int i = 0; i < opened.size(); i++) {
            final FileInputStream input = opened.get(i);
            Thread reader = new Thread(() -> readLoop(input, eventSize, typeOffset), "droidance-evdev-" + i);
            reader.setDaemon(true);
            readers.add(reader);
            reader.start();
        }
        Log.i(TAG, "Monitoring " + opened.size() + " input nodes for physical touch override");
        return true;
    }

    private void readLoop(FileInputStream input, int eventSize, int typeOffset) {
        byte[] buffer = new byte[eventSize * 8];
        ByteBuffer view = ByteBuffer.wrap(buffer).order(ByteOrder.LITTLE_ENDIAN);
        try {
            int carry = 0;
            while (!closed.get()) {
                int read = input.read(buffer, carry, buffer.length - carry);
                if (read <= 0) break;
                int total = carry + read;
                int offset = 0;
                while (offset + eventSize <= total) {
                    int type = view.getShort(offset + typeOffset) & 0xFFFF;
                    int code = view.getShort(offset + typeOffset + 2) & 0xFFFF;
                    int value = view.getInt(offset + typeOffset + 4);
                    if (type == EV_KEY && code == BTN_TOUCH) {
                        if (value == 1) handleDown();
                        else if (value == 0) handleUp();
                    } else if (type == EV_ABS && code == ABS_MT_TRACKING_ID) {
                        if (value >= 0) handleDown();
                        else handleUp();
                    }
                    offset += eventSize;
                }
                carry = total - offset;
                if (carry > 0) System.arraycopy(buffer, offset, buffer, 0, carry);
            }
        } catch (IOException ignored) {
            // Normal on close() or device removal.
        } finally {
            try { input.close(); } catch (IOException ignored) {}
        }
    }

    private void handleDown() {
        if (closed.get() || isSyntheticInput.getAsBoolean()) return;
        activeContacts.incrementAndGet();
        Handler h = timerHandler;
        if (h != null) h.removeCallbacks(releaseTask);
        if (!userTouching) {
            userTouching = true;
            onTouchDown.run();
        }
    }

    private void handleUp() {
        if (closed.get()) return;
        int remaining = activeContacts.decrementAndGet();
        if (remaining < 0) {
            activeContacts.set(0);
            remaining = 0;
        }
        if (remaining == 0 && userTouching) {
            userTouching = false;
            Handler h = timerHandler;
            if (h != null) h.postDelayed(releaseTask, RELEASE_SETTLE_MS);
        }
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) return;
        boolean wasTouching = userTouching;
        userTouching = false;
        activeContacts.set(0);
        Handler h = timerHandler;
        if (h != null) h.removeCallbacks(releaseTask);
        synchronized (streams) {
            for (FileInputStream stream : streams) {
                try { stream.close(); } catch (IOException ignored) {}
            }
            streams.clear();
        }
        for (Thread reader : readers) {
            reader.interrupt();
        }
        readers.clear();
        HandlerThread ht = timerThread;
        timerThread = null;
        timerHandler = null;
        if (ht != null) ht.quitSafely();
        if (wasTouching) onTouchSettled.run();
    }
}
