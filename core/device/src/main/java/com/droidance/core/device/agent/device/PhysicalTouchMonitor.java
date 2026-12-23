// SPDX-FileCopyrightText: 2026 YBBLab
// SPDX-License-Identifier: Apache-2.0

package com.droidance.core.device.agent.device;

import android.os.Process;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructPollfd;
import android.util.Log;

import java.io.File;
import java.io.FileDescriptor;
import java.io.InterruptedIOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/**
 * Monitors physical touch events from evdev in the authorized runtime. Injected
 * InputManager events do not travel through these device nodes.
 */
public final class PhysicalTouchMonitor implements AutoCloseable {
    private static final String TAG = "DroidanceTouchOverride";
    private static final long RELEASE_SETTLE_MS = 300L;
    private static final long RESYNC_IDLE_TIMEOUT_MS = 1_500L;
    private static final int POLL_TIMEOUT_MS = 250;

    private final Runnable onTouchDown;
    private final Runnable onTouchSettled;
    private final ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor(runnable -> {
        Thread thread = new Thread(runnable, "droidance-live-touch-timer");
        thread.setDaemon(true);
        return thread;
    });
    private final List<Thread> readers = new ArrayList<>();
    private final Set<PhysicalTouchContacts> touchingNodes = new HashSet<>();
    private volatile boolean closed;
    private boolean holdActive;
    private long releaseVersion;
    private ScheduledFuture<?> releaseTask;

    public PhysicalTouchMonitor(Runnable onTouchDown, Runnable onTouchSettled) {
        this.onTouchDown = onTouchDown;
        this.onTouchSettled = onTouchSettled;
    }

    public synchronized boolean start() {
        if (closed) return false;
        if (!readers.isEmpty()) return true;
        File[] nodes = new File("/dev/input").listFiles((parent, name) -> name.matches("event[0-9]+"));
        if (nodes == null) return false;
        int typeOffset = Process.is64Bit() ? 16 : 8;
        for (File node : nodes) {
            try {
                FileDescriptor input = Os.open(node.getPath(),
                        OsConstants.O_RDONLY | OsConstants.O_NONBLOCK | OsConstants.O_CLOEXEC, 0);
                Thread reader = new Thread(() -> readLoop(input, typeOffset), "droidance-evdev-" + node.getName());
                reader.setDaemon(true);
                readers.add(reader);
                reader.start();
            } catch (ErrnoException | SecurityException unavailable) {
                // Device access depends on the runtime's existing authorization.
            }
        }
        if (!readers.isEmpty()) Log.i(TAG, "Monitoring " + readers.size() + " input nodes for physical touch override");
        return !readers.isEmpty();
    }

    private void readLoop(FileDescriptor input, int typeOffset) {
        PhysicalTouchContacts contacts = new PhysicalTouchContacts();
        int eventSize = typeOffset + 8;
        byte[] buffer = new byte[eventSize * 8];
        ByteBuffer view = ByteBuffer.wrap(buffer).order(ByteOrder.nativeOrder());
        StructPollfd poll = new StructPollfd();
        poll.fd = input;
        poll.events = (short) OsConstants.POLLIN;
        StructPollfd[] descriptors = {poll};
        long resyncLastActivityMs = 0L;
        try {
            while (!closed) {
                int ready;
                try {
                    ready = Os.poll(descriptors, POLL_TIMEOUT_MS);
                } catch (ErrnoException failure) {
                    if (failure.errno == OsConstants.EINTR) continue;
                    throw failure;
                }
                if (closed) break;
                if (ready == 0) {
                    if (maybeRecoverStaleResync(contacts, resyncLastActivityMs, monotonicMillis(), RESYNC_IDLE_TIMEOUT_MS)) {
                        Log.w(TAG, "Auto-releasing touch hold after SYN_DROPPED idle timeout");
                        resyncLastActivityMs = 0L;
                        updateContact(contacts, false);
                    }
                    continue;
                }
                if ((poll.revents & (OsConstants.POLLERR | OsConstants.POLLHUP | OsConstants.POLLNVAL)) != 0) break;
                if ((poll.revents & OsConstants.POLLIN) == 0) continue;
                int read;
                try {
                    read = Os.read(input, buffer, 0, buffer.length);
                } catch (ErrnoException failure) {
                    if (failure.errno == OsConstants.EAGAIN || failure.errno == OsConstants.EINTR) continue;
                    throw failure;
                }
                // evdev reads consist of whole input_event records.
                if (read <= 0 || read % eventSize != 0) break;
                boolean wasResyncPending = contacts.needsResync();
                for (int offset = typeOffset; offset + 8 <= read; offset += eventSize) {
                    int type = view.getShort(offset) & 0xffff;
                    int code = view.getShort(offset + 2) & 0xffff;
                    int value = view.getInt(offset + 4);
                    if (contacts.accept(type, code, value)) updateContact(contacts, contacts.isTouching());
                }
                if (contacts.needsResync()) {
                    resyncLastActivityMs = monotonicMillis();
                    if (!wasResyncPending) {
                        Log.w(TAG, "SYN_DROPPED while holding touch; waiting for explicit release or idle resync");
                    }
                } else {
                    resyncLastActivityMs = 0L;
                }
            }
        } catch (ErrnoException | InterruptedIOException unavailable) {
            // The device was removed or the reader was interrupted.
        } finally {
            try {
                Os.close(input);
            } catch (ErrnoException ignored) {
                // The reader owns the descriptor until it exits.
            } finally {
                readerFinished(contacts);
            }
        }
    }

    private static long monotonicMillis() {
        return System.nanoTime() / 1_000_000L;
    }

    /**
     * Recovers an MT-only node stuck in SYN_DROPPED resync-pending when no further touch
     * events arrive within the idle window (no BTN_TOUCH or EVIOCGMTSLOTS ioctl available).
     */
    static boolean maybeRecoverStaleResync(
            PhysicalTouchContacts contacts,
            long resyncLastActivityMs,
            long nowMs,
            long timeoutMs
    ) {
        if (!contacts.needsResync()) return false;
        if (resyncLastActivityMs <= 0L || nowMs - resyncLastActivityMs < timeoutMs) return false;
        return contacts.applyResync(false);
    }

    private synchronized void readerFinished(PhysicalTouchContacts contacts) {
        readers.remove(Thread.currentThread());
        updateContact(contacts, false);
    }

    synchronized void updateContact(PhysicalTouchContacts contacts, boolean touching) {
        if (closed) return;
        if (touching) {
            if (!touchingNodes.add(contacts)) return;
            cancelRelease();
            if (!holdActive) {
                holdActive = true;
                onTouchDown.run();
            }
        } else if (touchingNodes.remove(contacts) && touchingNodes.isEmpty()) {
            long version = ++releaseVersion;
            releaseTask = timer.schedule(() -> settle(version), RELEASE_SETTLE_MS, TimeUnit.MILLISECONDS);
        }
    }

    private synchronized void settle(long version) {
        if (closed || version != releaseVersion || !touchingNodes.isEmpty()) return;
        releaseTask = null;
        releaseHold();
    }

    private void cancelRelease() {
        releaseVersion++;
        if (releaseTask == null) return;
        releaseTask.cancel(false);
        releaseTask = null;
    }

    private void releaseHold() {
        if (!holdActive) return;
        holdActive = false;
        onTouchSettled.run();
    }

    @Override
    public synchronized void close() {
        if (closed) return;
        closed = true;
        cancelRelease();
        timer.shutdownNow();
        touchingNodes.clear();
        // A bounded poll allows each reader to close its own descriptor, avoiding
        // a close/read race if Android reuses a descriptor for a new live session.
        releaseHold();
    }
}
