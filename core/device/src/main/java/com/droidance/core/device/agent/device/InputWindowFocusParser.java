// SPDX-FileCopyrightText: 2026 YBBLab
// SPDX-License-Identifier: Apache-2.0

package com.droidance.core.device.agent.device;

import java.util.function.Predicate;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Reads the input dispatcher's focused window for one display, independently of IME ownership. */
final class InputWindowFocusParser {
    private static final String LIVE_DISPATCHER = "Input Dispatcher State:";
    private static final String FOCUSED_WINDOWS = "FocusedWindows:";
    private static final String NO_FOCUSED_WINDOWS = "FocusedWindows: <none>";
    private static final Pattern WINDOW = Pattern.compile("^displayId=(\\d+), name='(.+)'$");

    private InputWindowFocusParser() {}

    /** Excludes the second dispatcher snapshot saved at the time of the last ANR. */
    static Predicate<String> liveFocusLines() {
        return new Predicate<String>() {
            private int dispatcherIndent = -1;
            private int windowsIndent = -1;

            @Override
            public boolean test(String line) {
                String text = line.trim();
                if (text.isEmpty()) return false;
                int indent = 0;
                while (indent < line.length() && Character.isWhitespace(line.charAt(indent))) indent++;
                if (text.equals(LIVE_DISPATCHER)) {
                    dispatcherIndent = indent;
                    windowsIndent = -1;
                    return true;
                }
                if (dispatcherIndent < 0 || indent <= dispatcherIndent) {
                    dispatcherIndent = -1;
                    windowsIndent = -1;
                    return false;
                }
                if (windowsIndent >= 0 && indent > windowsIndent) return true;
                windowsIndent = -1;
                if (text.equals(NO_FOCUSED_WINDOWS)) return true;
                if (!text.equals(FOCUSED_WINDOWS)) return false;
                windowsIndent = indent;
                return true;
            }
        };
    }

    static final class Result {
        final String target;
        final String windowName;
        final String diagnostic;
        Result(String target, String windowName, String diagnostic) {
            this.target = target;
            this.windowName = windowName;
            this.diagnostic = diagnostic;
        }
    }

    static Result parse(String dump, int displayId) {
        if (dump == null || displayId < 0) return new Result(null, null, "INPUT_WINDOW_FORMAT_UNAVAILABLE");

        Predicate<String> liveFocus = liveFocusLines();
        boolean foundSection = false;
        boolean reportsNoWindows = false;
        String selected = null;
        for (String line : dump.split("\\r?\\n")) {
            if (!liveFocus.test(line)) continue;
            String text = line.trim();
            if (text.equals(LIVE_DISPATCHER)) continue;
            if (text.equals(NO_FOCUSED_WINDOWS)) {
                foundSection = true;
                reportsNoWindows = true;
                continue;
            }
            if (text.equals(FOCUSED_WINDOWS)) {
                foundSection = true;
                continue;
            }
            Matcher window = WINDOW.matcher(text);
            if (!window.matches()) return new Result(null, null, "INPUT_WINDOW_FORMAT_UNAVAILABLE");
            if (!window.group(1).equals(Integer.toString(displayId))) continue;
            if (selected != null && !selected.equals(window.group(2)))
                return new Result(null, null, "INPUT_WINDOW_CHANGED_DURING_QUERY");
            selected = window.group(2);
        }
        if (!foundSection) return new Result(null, null, "INPUT_WINDOW_FORMAT_UNAVAILABLE");
        if (selected == null) return new Result(null, null, "INPUT_WINDOW_NOT_FOCUSED");
        if (reportsNoWindows) return new Result(null, null, "INPUT_WINDOW_CHANGED_DURING_QUERY");
        String identity = com.droidance.core.agent.tools.TextInputReadback.hash(displayId + "|" + selected);
        return new Result("input_window=true;displayId=" + displayId + ";window_id=" + identity,
                selected, "INPUT_WINDOW_FOCUSED");
    }
}
