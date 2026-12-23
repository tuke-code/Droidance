// SPDX-FileCopyrightText: 2026 YBBLab
// SPDX-License-Identifier: Apache-2.0
package com.droidance.core.device.agent.device;

import android.os.Bundle;

/**
 * Restricted real-time device control capability for one active Live session on display 0.
 * Never exposes shell commands, arbitrary binder calls, or raw video frames.
 */
interface ILiveDeviceSession {
    Bundle state();
    boolean movePointer(int x, int y, boolean showHand);
    boolean tap(int x, int y, boolean rightClick, int expectedWindow, int expectedAuthority, int continuationKind, boolean showHand);
    boolean scroll(int fromX, int fromY, int toX, int toY, int durationMs, int expectedWindow, int expectedAuthority, boolean showHand);
    boolean touchPhase(int phase, long gestureId, int x, int y, int expectedWindow, int expectedAuthority, boolean showHand);
    boolean pressKey(int keyCode, int expectedWindow, int expectedAuthority, int continuationKind);
    boolean pressKeyCombo(in int[] keyCodes, int expectedWindow, int expectedAuthority, int continuationKind);
    boolean typeText(String text, int expectedWindow, int expectedAuthority, int continuationKind);
    void endContinuation();
    boolean setPaused(boolean paused);
    boolean startVideoStream(in android.view.Surface surface, int width, int height, int fps);
    void stopVideoStream();
    void close();
}
