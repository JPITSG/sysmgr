package com.jpitsg.sysman;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * A short check value per detail (title, time, phone numbers and so on) of one event or contact.
 * Comparing two of them tells which details changed without keeping the details.
 *
 * <p>Written as "2;title=3fa9c2d1;time=..." where the first part is the mapping version: values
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

    boolean has(String group) {
        return parts.containsKey(group);
    }

    Set<String> groups() {
        return parts.keySet();
    }

    /** Takes a part over from another one as it is there, which may be not at all. */
    void copy(String group, Fingerprint from) {
        if (from.has(group)) {
            parts.put(group, from.part(group));
        } else {
            parts.remove(group);
        }
    }

    /** Puts in a check value made earlier; "" stands for "not there". */
    void set(String group, String part) {
        if (part.isEmpty()) {
            parts.remove(group);
        } else {
            parts.put(group, part);
        }
    }

    Fingerprint copy() {
        Fingerprint out = new Fingerprint(version);
        out.parts.putAll(parts);
        return out;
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

    /** Whether both say something, and say it about the same version of the translation. */
    boolean comparable(Fingerprint other) {
        return version == other.version && !parts.isEmpty() && !other.parts.isEmpty();
    }

    /** The groups in which two differ, those only one of them has included. Null when they can't be compared. */
    List<String> differences(Fingerprint other) {
        if (!comparable(other)) {
            return null;
        }
        Set<String> names = new LinkedHashSet<>(parts.keySet());
        names.addAll(other.parts.keySet());
        List<String> out = new ArrayList<>();
        for (String name : names) {
            if (!part(name).equals(other.part(name))) {
                out.add(name);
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
