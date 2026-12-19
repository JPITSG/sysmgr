package com.jpitsg.sysman;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * A short check value per kind of detail (title, time, phone numbers and so on) of one event or
 * contact. Comparing two of them tells which details changed without keeping the details.
 *
 * <p>Written as "1;title=3fa9c2d1;time=..." where the first part is the mapping version: values
 * from another version can't be compared.
 */
final class Fingerprint {
    private final int version;
    private final LinkedHashMap<String, String> parts = new LinkedHashMap<>();

    Fingerprint(int version) {
        this.version = version;
    }

    void put(String group, String content) {
        parts.put(group, hash(content));
    }

    String part(String group) {
        String value = parts.get(group);
        return value == null ? "" : value;
    }

    /** Takes a part over from another one, as it is. */
    void copy(String group, Fingerprint from) {
        parts.put(group, from.part(group));
    }

    /** Forgets a part: nothing is known about it any more, so it no longer counts as different. */
    void remove(String group) {
        parts.remove(group);
    }

    static Fingerprint read(String text) {
        String[] pieces = (text == null ? "" : text).split(";");
        int version = 0;
        try {
            version = Integer.parseInt(pieces[0]);
        } catch (NumberFormatException ignored) {
            // None yet; it then differs from everything.
        }
        Fingerprint out = new Fingerprint(version);
        for (int i = 1; i < pieces.length; i++) {
            int equals = pieces[i].indexOf('=');
            if (equals > 0) {
                out.parts.put(pieces[i].substring(0, equals), pieces[i].substring(equals + 1));
            }
        }
        return out;
    }

    /** The groups in which two differ, or null when they can't be compared. */
    List<String> differences(Fingerprint other) {
        if (version != other.version || parts.isEmpty() || other.parts.isEmpty()) {
            return null;
        }
        List<String> out = new ArrayList<>();
        for (Map.Entry<String, String> part : parts.entrySet()) {
            if (!part.getValue().equals(other.part(part.getKey()))) {
                out.add(part.getKey());
            }
        }
        return out;
    }

    @Override
    public String toString() {
        StringBuilder out = new StringBuilder().append(version);
        for (Map.Entry<String, String> part : parts.entrySet()) {
            out.append(';').append(part.getKey()).append('=').append(part.getValue());
        }
        return out.toString();
    }

    static String hash(String content) {
        return hash(content.getBytes(StandardCharsets.UTF_8));
    }

    static String hash(byte[] content) {
        try {
            byte[] sum = MessageDigest.getInstance("SHA-256").digest(content);
            StringBuilder out = new StringBuilder();
            for (int i = 0; i < 5; i++) {
                out.append(Character.forDigit(sum[i] >> 4 & 15, 16)).append(Character.forDigit(sum[i] & 15, 16));
            }
            return out.toString();
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
