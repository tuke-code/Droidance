// SPDX-FileCopyrightText: 2026 YBBLab
// SPDX-License-Identifier: Apache-2.0

package com.droidance.core.device.agent.device;

/** Android 14+ reports the app's requested IME inset even on a no-top-focus display. */
final class ViewerImeRequest {
    private static final String REQUEST = "Requested non-default-visibility types: ";

    private ViewerImeRequest() {}

    static String windowToken(String focusedWindowName) {
        if (focusedWindowName == null) return null;
        int separator = focusedWindowName.indexOf(' ');
        if (separator <= 0) return null;
        String token = focusedWindowName.substring(0, separator);
        return token.matches("[0-9a-fA-F]{1,8}") ? token : null;
    }

    static boolean requestedDuringTap(String header, String window, long sinceMs) {
        int start = window.indexOf(' ') + 1;
        int end = window.indexOf('/', start);
        if (start <= 0 || end <= start || sinceMs <= 0) return false;
        String[] lines = header.trim().split("\n");
        if (lines.length != 2 || !lines[0].contains(" TYPE_SHOW - STATUS_FAIL - " + window.substring(start, end) + ":")
                || !lines[1].endsWith(" ORIGIN_CLIENT")) return false;
        String time = lines[1].trim();
        if (!time.startsWith("startTime=")) return false;
        try {
            java.time.LocalDateTime requested = java.time.LocalDateTime.parse(
                    time.substring("startTime=".length(), time.indexOf(" ORIGIN_CLIENT")).replace(' ', 'T'));
            long delta = requested.atZone(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli() - sinceMs;
            return delta >= 0 && delta < 2000;
        } catch (java.time.DateTimeException invalidTime) {
            return false;
        }
    }

    static boolean requested(String dump, int id, String token) {
        boolean matched = false;
        boolean correctDisplay = false;
        for (String line : dump.split("\\n")) {
            String field = line.trim();
            if (field.startsWith("Window #")) {
                matched = field.contains(" Window{" + token + " ");
                correctDisplay = false;
            } else if (matched && field.startsWith("mDisplayId=")) {
                correctDisplay = field.startsWith("mDisplayId=" + id + " ");
            } else if (correctDisplay && field.startsWith(REQUEST)) {
                for (String type : field.substring(REQUEST.length()).split("[ |]+")) {
                    if ("ime".equals(type)) return true;
                }
            }
        }
        return false;
    }
}
