package com.jpitsg.sysman;

import java.nio.charset.StandardCharsets;
import java.util.Locale;

/** The addresses guests and calendar owners are known by: "mailto:" and little else. */
final class CalendarAddress {
    private CalendarAddress() {
    }

    /** The email address in {@code value}, lower case, or "" when it is some other kind of address. */
    static String email(String value) {
        String text = value == null ? "" : value.trim();
        if (text.regionMatches(true, 0, "mailto:", 0, 7)) {
            text = text.substring(7);
            int query = text.indexOf('?');
            if (query >= 0) {
                text = text.substring(0, query);
            }
            if (text.indexOf('%') >= 0) {
                try {
                    text = java.net.URLDecoder.decode(text.replace("+", "%2B"), StandardCharsets.UTF_8.name());
                } catch (Exception ignored) {
                    // Used as written.
                }
            }
        } else if (text.contains(":") || text.startsWith("/")) {
            return "";
        }
        text = text.trim();
        return text.indexOf('@') > 0 ? text.toLowerCase(Locale.US) : "";
    }
}
