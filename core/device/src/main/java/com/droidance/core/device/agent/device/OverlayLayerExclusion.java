// SPDX-FileCopyrightText: 2026 YBBLab
// SPDX-License-Identifier: Apache-2.0

package com.droidance.core.device.agent.device;

import android.view.SurfaceControl;

import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;

/** Tracks Droidance-owned overlay layers so sidecar screen captures can exclude them. */
public final class OverlayLayerExclusion {
    private static final Set<SurfaceControl> LAYERS =
            Collections.newSetFromMap(new IdentityHashMap<>());

    private OverlayLayerExclusion() {}

    public static void register(SurfaceControl control) {
        if (control == null) return;
        synchronized (LAYERS) {
            LAYERS.add(control);
        }
    }

    public static void unregister(SurfaceControl control) {
        if (control == null) return;
        synchronized (LAYERS) {
            LAYERS.remove(control);
        }
    }

    public static SurfaceControl[] snapshot() {
        synchronized (LAYERS) {
            if (LAYERS.isEmpty()) return null;
            List<SurfaceControl> valid = new ArrayList<>(LAYERS.size());
            LAYERS.removeIf(layer -> !isLayerValid(layer));
            for (SurfaceControl layer : LAYERS) {
                valid.add(layer);
            }
            return valid.isEmpty() ? null : valid.toArray(new SurfaceControl[0]);
        }
    }

    private static boolean isLayerValid(SurfaceControl control) {
        try {
            return control.isValid();
        } catch (Throwable ignored) {
            return false;
        }
    }
}
