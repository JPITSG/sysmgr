package com.jpitsg.sysman;

import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Locale;

/**
 * Addresses on a calendar or contacts server.
 *
 * <p>Servers don't always spell the same address the same way twice ("a%40b" in one reply, "a@b" in
 * the next). Everything here is brought into one spelling, so addresses can be compared as text.
 */
final class DavUrl {
    private static final String KEEP = "-._~!$'()*+,;=:@";

    private DavUrl() {
    }

    /**
     * The https address for what the user typed, which may lack the scheme. Null when it can't be
     * an address, or when it asks for an unencrypted connection on a port of its own.
     */
    static URI fromTyped(String typed) {
        String text = typed == null ? "" : typed.trim();
        if (text.isEmpty()) {
            return null;
        }
        String lower = text.toLowerCase(Locale.US);
        if (lower.startsWith("http://")) {
            // Only https is ever used, so "http://" is read as the same server's encrypted side.
            text = "https://" + text.substring(7);
        } else if (!lower.startsWith("https://")) {
            if (text.contains("://")) {
                return null;
            }
            text = "https://" + text;
        }
        int cut = text.indexOf('#');
        if (cut >= 0) {
            text = text.substring(0, cut);
        }
        cut = text.indexOf('?');
        if (cut >= 0) {
            text = text.substring(0, cut);
        }
        int slash = text.indexOf('/', 8);
        String authority = slash < 0 ? text.substring(8) : text.substring(8, slash);
        String path = slash < 0 ? "/" : text.substring(slash);
        // Copied from the browser's address bar, the address often carries the page as well.
        int index = path.indexOf("/index.php");
        if (index >= 0) {
            path = path.substring(0, index + 1);
        }
        if (path.endsWith("/apps/dashboard/") || path.endsWith("/apps/files/") || path.endsWith("/login")) {
            path = path.replaceAll("(apps/(dashboard|files)/|login)$", "");
        }
        try {
            URI uri = new URI("https://" + authority + canonicalPath(path));
            if (uri.getHost() == null || uri.getHost().isEmpty() || uri.getUserInfo() != null
                    || uri.getPort() == 0 || uri.getPort() > 65535) {
                return null;
            }
            return uri;
        } catch (Exception e) {
            return null;
        }
    }

    /** {@code href} from a server's reply, as a full address. */
    static URI resolve(URI base, String href) throws DavException {
        String text = href == null ? "" : href.trim();
        try {
            String scheme = base.getScheme();
            String authority = base.getRawAuthority();
            String path;
            String query = null;
            int hash = text.indexOf('#');
            if (hash >= 0) {
                text = text.substring(0, hash);
            }
            int mark = text.indexOf('?');
            if (mark >= 0) {
                query = text.substring(mark + 1);
                text = text.substring(0, mark);
            }
            int sep = text.indexOf("://");
            if (sep > 0 && text.lastIndexOf('/', sep - 1) < 0) {
                scheme = text.substring(0, sep).toLowerCase(Locale.US);
                int slash = text.indexOf('/', sep + 3);
                authority = slash < 0 ? text.substring(sep + 3) : text.substring(sep + 3, slash);
                path = slash < 0 ? "/" : text.substring(slash);
            } else if (text.startsWith("//")) {
                int slash = text.indexOf('/', 2);
                authority = slash < 0 ? text.substring(2) : text.substring(2, slash);
                path = slash < 0 ? "/" : text.substring(slash);
            } else if (text.startsWith("/")) {
                path = text;
            } else {
                String basePath = base.getRawPath() == null || base.getRawPath().isEmpty() ? "/" : base.getRawPath();
                path = basePath.substring(0, basePath.lastIndexOf('/') + 1) + text;
            }
            return new URI(scheme + "://" + authority.toLowerCase(Locale.US) + canonicalPath(removeDots(path))
                    + (query == null ? "" : "?" + query));
        } catch (Exception e) {
            throw new DavException(DavException.PROTOCOL, "The server named an address that can't be used");
        }
    }

    static URI child(URI base, String relative) throws DavException {
        return resolve(collection(base), relative);
    }

    /** The address with a slash at the end, as addresses of calendars and address books have. */
    static URI collection(URI uri) throws DavException {
        String path = uri.getRawPath() == null ? "" : uri.getRawPath();
        return path.endsWith("/") ? uri : resolve(uri, uri.getScheme() + "://" + uri.getRawAuthority() + path + "/");
    }

    /** The last part of an address, still encoded: how an item is named inside its calendar. */
    static String fileName(URI uri) {
        String path = uri.getRawPath() == null ? "" : uri.getRawPath();
        return path.substring(path.lastIndexOf('/') + 1);
    }

    /** Scheme, host and port, for comparing where two addresses lead. */
    static String origin(URI uri) {
        int port = uri.getPort();
        boolean tls = "https".equalsIgnoreCase(uri.getScheme());
        if (port < 0) {
            port = tls ? 443 : 80;
        }
        return (tls ? "https" : "http") + "://" + host(uri) + ":" + port;
    }

    static String host(URI uri) {
        return uri.getHost() == null ? "" : uri.getHost().toLowerCase(Locale.US);
    }

    /** Host and port as a person would write them: the port only when it isn't the usual one. */
    static String shownHost(URI uri) {
        int port = uri.getPort();
        return host(uri) + (port > 0 && port != 443 ? ":" + port : "");
    }

    /** One spelling for every path: decoded once, then only what has to be encoded is. */
    static String canonicalPath(String path) {
        StringBuilder out = new StringBuilder();
        String[] segments = path.split("/", -1);
        for (int i = 0; i < segments.length; i++) {
            // An empty part in the middle is a doubled slash, which servers ignore too.
            if (i > 0 && (i == segments.length - 1 || !segments[i].isEmpty())) {
                out.append('/');
            }
            out.append(encodeSegment(decode(segments[i])));
        }
        return out.toString();
    }

    static String encodeSegment(byte[] raw) {
        StringBuilder out = new StringBuilder();
        for (byte b : raw) {
            int c = b & 0xff;
            if (c >= 'a' && c <= 'z' || c >= 'A' && c <= 'Z' || c >= '0' && c <= '9'
                    || c < 128 && KEEP.indexOf(c) >= 0) {
                out.append((char) c);
            } else {
                out.append('%').append(Character.toUpperCase(Character.forDigit(c >> 4, 16)))
                        .append(Character.toUpperCase(Character.forDigit(c & 15, 16)));
            }
        }
        return out.toString();
    }

    private static byte[] decode(String segment) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] raw = segment.getBytes(StandardCharsets.UTF_8);
        for (int i = 0; i < raw.length; i++) {
            if (raw[i] == '%' && i + 2 < raw.length) {
                int high = Character.digit(raw[i + 1], 16);
                int low = Character.digit(raw[i + 2], 16);
                if (high >= 0 && low >= 0) {
                    out.write(high << 4 | low);
                    i += 2;
                    continue;
                }
            }
            out.write(raw[i]);
        }
        return out.toByteArray();
    }

    private static String removeDots(String path) {
        if (!path.contains("/.")) {
            return path;
        }
        java.util.ArrayList<String> parts = new java.util.ArrayList<>();
        String[] segments = path.split("/", -1);
        for (int i = 0; i < segments.length; i++) {
            boolean last = i == segments.length - 1;
            if (".".equals(segments[i])) {
                if (last) {
                    parts.add("");
                }
            } else if ("..".equals(segments[i])) {
                if (parts.size() > 1) {
                    parts.remove(parts.size() - 1);
                }
                if (last) {
                    parts.add("");
                }
            } else {
                parts.add(segments[i]);
            }
        }
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < parts.size(); i++) {
            out.append(i == 0 ? "" : "/").append(parts.get(i));
        }
        return out.toString();
    }
}
