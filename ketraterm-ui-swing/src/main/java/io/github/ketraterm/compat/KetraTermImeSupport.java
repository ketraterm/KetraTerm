/*
 * Copyright 2026 Gagik Sargsyan
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.github.ketraterm.compat;

import java.awt.Component;
import java.awt.Point;
import java.awt.Rectangle;
import java.awt.event.InputMethodEvent;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.text.AttributedCharacterIterator;
import java.text.AttributedString;
import java.text.DateFormat;
import java.util.Date;
import java.util.Map;
import java.util.WeakHashMap;
import java.awt.font.TextHitInfo;
import java.awt.im.InputMethodRequests;

/**
 * Minimal compatibility patches for KetraTerm on macOS:
 * - forwards committed IME text (Chinese/Japanese/Korean) to the PTY session;
 * - suppresses raw composition keystrokes reaching the terminal while composing;
 * - provides the InputMethodRequests hook required for AWT/macOS to activate the
 *   system input method for this custom JComponent.
 */
public final class KetraTermImeSupport {
    private static final Map<Component, InputMethodRequests> REQUESTS = new WeakHashMap<>();
    private static final Path LOG_FILE = Paths.get(System.getProperty("user.home", "/tmp"),
            "Library", "Logs", "opencode-ketraterm-ime.log");
    private static volatile boolean composing = false;

    private KetraTermImeSupport() {}

    public static boolean isComposing() {
        return composing;
    }

    /** Clears composition state when input focus or the terminal component goes away. */
    public static void resetComposing() {
        composing = false;
    }

    /** Returns the InputMethodRequests implementation installed on SwingTerminal. */
    public static InputMethodRequests getRequests(Component component) {
        if (component == null) return null;
        synchronized (REQUESTS) {
            InputMethodRequests existing = REQUESTS.get(component);
            if (existing != null) return existing;
            InputMethodRequests created = new Requests(component);
            REQUESTS.put(component, created);
            return created;
        }
    }

    public static void handle(Object listener, InputMethodEvent event) {
        try {
            AttributedCharacterIterator text = event.getText();
            int committed = event.getCommittedCharacterCount();
            int begin = text == null ? 0 : text.getBeginIndex();
            int end = text == null ? 0 : text.getEndIndex();
            boolean wasComposing = composing;
            composing = text != null && end - begin > committed;
            if (wasComposing != composing) {
                log("compose=" + composing + " len=" + (end - begin) + " committed=" + committed);
            }
            if (text == null || committed <= 0) return;
            int committedEnd = Math.min(end, begin + committed);
            if (committedEnd <= begin) return;
            StringBuilder sb = new StringBuilder();
            for (int i = begin; i < committedEnd; i++) {
                text.setIndex(i);
                sb.append(text.current());
            }
            if (sb.length() > 0) {
                log("commit len=" + sb.length());
                submit(listener, sb.toString());
            }
        } catch (Throwable t) {
            log("handle error: " + t);
        }
    }

    private static void submit(Object listener, String value) {
        try {
            Field outerField = listener.getClass().getDeclaredField("this$0");
            outerField.setAccessible(true);
            Object terminal = outerField.get(listener);
            if (terminal == null) {
                log("submit: terminal null");
                return;
            }
            Field sessionField = terminal.getClass().getDeclaredField("session");
            sessionField.setAccessible(true);
            Object session = sessionField.get(terminal);
            if (session == null) {
                log("submit: session null");
                return;
            }
            Method isClosed = session.getClass().getMethod("isClosed");
            Object closed = isClosed.invoke(session);
            if (Boolean.TRUE.equals(closed)) {
                log("submit: session closed");
                return;
            }
            Method submit = session.getClass().getMethod("submitBytes", byte[].class);
            submit.invoke(session, new Object[]{value.getBytes(StandardCharsets.UTF_8)});
            log("submit ok");
            try {
                Method scroll = terminal.getClass().getMethod("scrollToLiveViewport");
                scroll.invoke(terminal);
            } catch (Throwable ignored) {
                // Optional.
            }
        } catch (Throwable t) {
            log("submit error: " + t);
        }
    }

    private static void log(String message) {
        try {
            Path file = LOG_FILE;
            Files.createDirectories(file.getParent());
            if (Files.exists(file) && Files.size(file) > 262144) {
                Files.delete(file);
            }
            String line = DateFormat.getDateTimeInstance().format(new Date()) + " " + message + "\n";
            Files.write(file, line.getBytes(StandardCharsets.UTF_8),
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (Throwable ignored) {
            // Never break the UI event thread.
        }
    }

    /** Computes the screen rectangle of the terminal cursor cell so macOS places the candidate window there. */
    private static Rectangle terminalCaretRectangle(Component component) {
        try {
            Object cache = field(component, "renderCache");
            Object metrics = field(component, "metrics");
            if (cache == null || metrics == null) return null;
            int col = (Integer) cache.getClass().getMethod("getCursorColumn").invoke(cache);
            int row = (Integer) cache.getClass().getMethod("getCursorRow").invoke(cache);
            int cellWidth = (Integer) metrics.getClass().getMethod("getCellWidth").invoke(metrics);
            int cellHeight = (Integer) metrics.getClass().getMethod("getCellHeight").invoke(metrics);
            if (col < 0 || row < 0 || cellWidth <= 0 || cellHeight <= 0) return null;

            int paddingLeft = 0;
            int paddingTop = 0;
            Object chrome = field(component, "chrome");
            Object settings = field(component, "settings");
            Object buffer = cache.getClass().getMethod("getActiveBuffer").invoke(cache);
            if (chrome != null && settings != null && buffer != null) {
                try {
                    Object left = chrome.getClass()
                            .getMethod("left", settings.getClass(), buffer.getClass())
                            .invoke(chrome, settings, buffer);
                    Object top = chrome.getClass()
                            .getMethod("top", settings.getClass(), buffer.getClass())
                            .invoke(chrome, settings, buffer);
                    if (left instanceof Integer) paddingLeft = (Integer) left;
                    if (top instanceof Integer) paddingTop = (Integer) top;
                } catch (Throwable ignored) {
                    // Fall back to zero padding.
                }
            }
            Point location = component.getLocationOnScreen();
            int x = location.x + paddingLeft + col * cellWidth;
            int y = location.y + paddingTop + row * cellHeight;
            //log("caret col=" + col + " row=" + row + " cell=" + cellWidth + "x" + cellHeight
            //        + " pad=" + paddingLeft + "," + paddingTop + " screen=" + x + "," + y);
            return new Rectangle(x, y, cellWidth, cellHeight);
        } catch (Throwable t) {
            log("caret error: " + t);
            return null;
        }
    }

    private static Object field(Object target, String name) throws Exception {
        Class<?> type = target.getClass();
        while (type != null) {
            try {
                Field field = type.getDeclaredField(name);
                field.setAccessible(true);
                return field.get(target);
            } catch (NoSuchFieldException ignored) {
                type = type.getSuperclass();
            }
        }
        return null;
    }

    /**
     * Minimal InputMethodRequests implementation for a terminal-like component that does not
     * keep editable committed text. macOS uses getTextLocation to place the candidate window.
     */
    private static final class Requests implements InputMethodRequests {
        private final Component component;

        Requests(Component component) {
            this.component = component;
        }

        @Override
        public Rectangle getTextLocation(TextHitInfo offset) {
            Rectangle caret = terminalCaretRectangle(component);
            if (caret != null) return caret;
            try {
                Point location = component.getLocationOnScreen();
                int x = location.x + 140;
                int y = location.y + Math.max(24, component.getHeight() - 96);
                return new Rectangle(x, y, 1, 24);
            } catch (Throwable ignored) {
                return new Rectangle(0, 0, 1, 24);
            }
        }

        @Override
        public TextHitInfo getLocationOffset(int x, int y) {
            return null;
        }

        @Override
        public int getInsertPositionOffset() {
            return 0;
        }

        @Override
        public AttributedCharacterIterator getCommittedText(int beginIndex, int endIndex,
                                                            AttributedCharacterIterator.Attribute[] attributes) {
            if (beginIndex < 0 || endIndex < beginIndex || endIndex > 0) {
                throw new IndexOutOfBoundsException();
            }
            return new AttributedString("").getIterator();
        }

        @Override
        public int getCommittedTextLength() {
            return 0;
        }

        @Override
        public AttributedCharacterIterator cancelLatestCommittedText(
                AttributedCharacterIterator.Attribute[] attributes) {
            return null;
        }

        @Override
        public AttributedCharacterIterator getSelectedText(AttributedCharacterIterator.Attribute[] attributes) {
            return null;
        }
    }
}
