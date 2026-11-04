package com.taskforge.core.execution;

import java.nio.charset.StandardCharsets;

public final class Utf8Text {

    private Utf8Text() {
    }

    public static boolean exceeds(String text, int maxBytes) {
        return text != null && text.getBytes(StandardCharsets.UTF_8).length > maxBytes;
    }

    public static String truncate(String text, int maxBytes) {
        if (text == null || maxBytes <= 0) {
            return text == null ? null : "";
        }
        if (text.getBytes(StandardCharsets.UTF_8).length <= maxBytes) {
            return text;
        }
        if (maxBytes <= 3) {
            return "";
        }
        int budget = maxBytes - 3;
        StringBuilder result = new StringBuilder();
        int used = 0;
        for (int index = 0; index < text.length(); ) {
            int codePoint = text.codePointAt(index);
            int bytes = utf8Length(codePoint);
            if (used + bytes > budget) {
                break;
            }
            result.appendCodePoint(codePoint);
            used += bytes;
            index += Character.charCount(codePoint);
        }
        return result.append("...").toString();
    }

    private static int utf8Length(int codePoint) {
        if (codePoint <= 0x7F) {
            return 1;
        }
        if (codePoint <= 0x7FF) {
            return 2;
        }
        if (codePoint <= 0xFFFF) {
            return 3;
        }
        return 4;
    }
}
