// SPDX-FileCopyrightText: 2026 YBBLab
// SPDX-License-Identifier: Apache-2.0

package com.droidance.core.device.agent.device;

import android.view.SurfaceControl;

import java.lang.reflect.Constructor;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;

/** Tracks Droidance-owned overlay layers so sidecar screen captures can exclude them safely. */
public final class OverlayLayerExclusion {
    private static final Set<SurfaceControl> LAYERS =
            Collections.newSetFromMap(new IdentityHashMap<>());
    private static final Object CAPTURE_LOCK = new Object();
    private static final Constructor<SurfaceControl> COPY_CTOR = resolveCopyConstructor();

    private OverlayLayerExclusion() {}

    private static Constructor<SurfaceControl> resolveCopyConstructor() {
        try {
            return SurfaceControl.class.getConstructor(SurfaceControl.class, String.class);
        } catch (Throwable ignored) {
            return null;
        }
    }

    public static void register(SurfaceControl control) {
        if (control == null) return;
        synchronized (CAPTURE_LOCK) {
            LAYERS.add(control);
        }
    }

    public static void unregister(SurfaceControl control) {
        if (control == null) return;
        synchronized (CAPTURE_LOCK) {
            LAYERS.remove(control);
        }
    }

    /**
     * Unregisters a layer and runs its release action under [CAPTURE_LOCK] so a concurrent
     * `captureDisplay` parceling call can never dereference a released native `SurfaceControl`.
     */
    public static void unregisterAndRelease(SurfaceControl control, Runnable releaseAction) {
        synchronized (CAPTURE_LOCK) {
            if (control != null) LAYERS.remove(control);
            if (releaseAction != null) releaseAction.run();
        }
    }

    private static final class Snapshot {
        final SurfaceControl[] layers;
        final List<SurfaceControl> ownedCopies;

        Snapshot(SurfaceControl[] layers, List<SurfaceControl> ownedCopies) {
            this.layers = layers;
            this.ownedCopies = ownedCopies;
        }
    }

    /**
     * Captures using independent `SurfaceControl` copies so `captureDisplay` can run
     * outside [CAPTURE_LOCK] without ever racing a concurrent layer release.
     * Any fallback reference to an original layer is never released here.
     */
    public static <T> T withSnapshot(CaptureAction<T> action) throws Exception {
        Snapshot snapshot;
        synchronized (CAPTURE_LOCK) {
            snapshot = snapshotCopiesLocked();
        }
        try {
            return action.run(snapshot != null ? snapshot.layers : null);
        } finally {
            if (snapshot != null && snapshot.ownedCopies != null) {
                for (SurfaceControl copy : snapshot.ownedCopies) {
                    try {
                        if (copy != null) copy.release();
                    } catch (Throwable ignored) {}
                }
            }
        }
    }

    @FunctionalInterface
    public interface CaptureAction<T> {
        T run(SurfaceControl[] excludedLayers) throws Exception;
    }

    public static SurfaceControl[] snapshot() {
        synchronized (CAPTURE_LOCK) {
            return snapshotLocked();
        }
    }

    private static SurfaceControl[] snapshotLocked() {
        if (LAYERS.isEmpty()) return null;
        List<SurfaceControl> valid = new ArrayList<>(LAYERS.size());
        LAYERS.removeIf(layer -> !isLayerValid(layer));
        for (SurfaceControl layer : LAYERS) {
            valid.add(layer);
        }
        return valid.isEmpty() ? null : valid.toArray(new SurfaceControl[0]);
    }

    private static Snapshot snapshotCopiesLocked() {
        if (LAYERS.isEmpty()) return null;
        LAYERS.removeIf(layer -> !isLayerValid(layer));
        if (LAYERS.isEmpty()) return null;
        List<SurfaceControl> result = new ArrayList<>(LAYERS.size());
        List<SurfaceControl> ownedCopies = new ArrayList<>(LAYERS.size());
        for (SurfaceControl layer : LAYERS) {
            if (COPY_CTOR != null) {
                try {
                    SurfaceControl copy = COPY_CTOR.newInstance(layer, "DroidanceCapture");
                    if (isLayerValid(copy)) {
                        result.add(copy);
                        ownedCopies.add(copy);
                    } else {
                        try { copy.release(); } catch (Throwable ignored) {}
                    }
                } catch (Throwable ignored) {
                    if (isLayerValid(layer)) result.add(layer);
                }
            } else if (isLayerValid(layer)) {
                result.add(layer);
            }
        }
        if (result.isEmpty()) return null;
        return new Snapshot(result.toArray(new SurfaceControl[0]), ownedCopies.isEmpty() ? null : ownedCopies);
    }

    private static boolean isLayerValid(SurfaceControl control) {
        try {
            return control.isValid();
        } catch (Throwable ignored) {
            return false;
        }
    }
}
