// SPDX-FileCopyrightText: 2026 YBBLab
// SPDX-License-Identifier: Apache-2.0
package com.droidance.core.device.agent.device;

// This capability lives only as long as the visible controls for one direct request.
interface IMainScreenControl {
    boolean active(String requestId);
    boolean clearTarget(String requestId, int x, int y);
}
