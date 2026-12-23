// SPDX-FileCopyrightText: 2026 YBBLab
// SPDX-License-Identifier: Apache-2.0

package com.droidance.core.device.agent.device;

import java.util.HashSet;
import java.util.Set;

/** Contact state for one evdev node. A synchronization report commits the whole frame. */
final class PhysicalTouchContacts {
    private static final int EV_SYN = 0;
    private static final int EV_KEY = 1;
    private static final int EV_ABS = 3;
    private static final int SYN_REPORT = 0;
    private static final int SYN_MT_REPORT = 2;
    private static final int SYN_DROPPED = 3;
    private static final int BTN_TOUCH = 0x14a;
    private static final int ABS_MT_SLOT = 0x2f;
    private static final int ABS_MT_POSITION_X = 0x35;
    private static final int ABS_MT_TRACKING_ID = 0x39;

    private final Set<Integer> activeSlots = new HashSet<>();
    private boolean touching;
    private boolean buttonSeen;
    private boolean buttonDown;
    private boolean legacyMultitouch;
    private boolean contactInFrame;
    private boolean dropped;
    private boolean resyncPending;
    private int slot;

    boolean isTouching() {
        return touching;
    }

    boolean needsResync() {
        return resyncPending;
    }

    /** Applies an out-of-band contact resync once device state has been re-confirmed. */
    boolean applyResync(boolean confirmedTouching) {
        boolean wasTouching = touching;
        resyncPending = false;
        dropped = false;
        activeSlots.clear();
        buttonDown = confirmedTouching;
        contactInFrame = false;
        slot = -1;
        touching = confirmedTouching;
        return wasTouching != touching;
    }

    /** Returns true only when a completed frame changes the node's contact state. */
    boolean accept(int type, int code, int value) {
        if (type == EV_SYN && code == SYN_REPORT) {
            // A dropped frame may omit any DOWN or UP. Discard partial events up to this
            // boundary, and if a contact was already active fail-safe until resync or an
            // explicit release confirms the finger is up.
            boolean wasTouching = touching;
            if (dropped) {
                activeSlots.clear();
                buttonDown = false;
                slot = -1;
                dropped = false;
                contactInFrame = false;
                if (wasTouching) {
                    resyncPending = true;
                    return false;
                }
                touching = false;
                return false;
            }
            if (resyncPending) {
                // Keep the hold active until an explicit contact state update or applyResync().
                contactInFrame = false;
                return false;
            }
            touching = buttonSeen ? buttonDown
                    : legacyMultitouch ? contactInFrame : !activeSlots.isEmpty();
            contactInFrame = false;
            return wasTouching != touching;
        }
        if (type == EV_SYN && code == SYN_DROPPED) {
            dropped = true;
        } else if (!dropped) {
            if (type == EV_KEY && code == BTN_TOUCH && (value == 0 || value == 1)) {
                buttonSeen = true;
                buttonDown = value == 1;
                activeSlots.clear();
                resyncPending = false;
            } else if (!buttonSeen) {
                updateMultitouch(type, code, value);
            }
        }
        return false;
    }

    private void updateMultitouch(int type, int code, int value) {
        if (type == EV_SYN && code == SYN_MT_REPORT) {
            legacyMultitouch = true;
            activeSlots.clear();
        } else if (type == EV_ABS) {
            switch (code) {
                case ABS_MT_SLOT:
                    slot = value;
                    break;
                case ABS_MT_TRACKING_ID:
                    if (value >= 0) {
                        contactInFrame = true;
                        if (!legacyMultitouch && slot >= 0) activeSlots.add(slot);
                    } else if (value == -1) {
                        activeSlots.remove(slot);
                    }
                    break;
                case ABS_MT_POSITION_X:
                    contactInFrame = true;
                    break;
                default:
                    break;
            }
        }
    }
}
