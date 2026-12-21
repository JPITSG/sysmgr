package com.jpitsg.sysman;

import java.io.BufferedInputStream;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.zip.GZIPInputStream;

import javax.net.ssl.SSLException;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

/**
 * A small HTTPS client for calendar and contacts servers.
 *
 * <p>Android's own HttpURLConnection refuses the request methods these servers are built on
 * (PROPFIND, REPORT), so this speaks HTTP/1.1 over a socket itself, as {@link RemoteWebSocketClient}
 * does for the Remote Link. Connections are always encrypted, the certificate and the host name are
 * always checked, and the password only ever goes to hosts the user has agreed to.
 *
 * <p>One request at a time: an instance belongs to a single sync run.
 */
final class DavHttp implements Closeable {
    /** Opens the connection. Replaced in tests, which have no certificate to show. */
    interface Connector {
        Socket open(String host, int port, int connectTimeoutMillis, int readTimeoutMillis) throws IOException;
    }

    static final class Response {
        final int status;
        final URI uri;
        final byte[] body;
        private final Map<String, List<String>> headers;

        Response(int status, URI uri, Map<String, List<String>> headers, byte[] body) {
            this.status = status;
            this.uri = uri;
            this.headers = headers;
            this.body = body;
        }

        String header(String name) {
            List<String> values = headers.get(name.toLowerCase(Locale.US));
            return values == null || values.isEmpty() ? "" : values.get(0);
        }

        List<String> headers(String name) {
            List<String> values = headers.get(name.toLowerCase(Locale.US));
            return values == null ? new ArrayList<String>() : values;
        }

        String text() {
            Charset charset = StandardCharsets.UTF_8;
            String type = header("content-type").toLowerCase(Locale.US);
            int at = type.indexOf("charset=");
            if (at >= 0) {
                String name = type.substring(at + 8).split("[;,\\s]")[0].replace("\"", "");
                try {
                    charset = Charset.forName(name);
                } catch (RuntimeException ignored) {
                    // An unknown name; UTF-8 is what these servers use.
                }
            }
            return new String(body, charset);
        }
    }

    static final int MAX_ITEM_BYTES = 16 * 1024 * 1024;
    static final int MAX_LIST_BYTES = 32 * 1024 * 1024;
    private static final int CONNECT_TIMEOUT_MILLIS = 15_000;
    private static final int READ_TIMEOUT_MILLIS = 60_000;
    /** A server that trickles its answer forever must not keep a sync alive. */
    private static final long MAX_ANSWER_MILLIS = 10 * 60_000L;
    private static final int MAX_HEADER_BYTES = 64 * 1024;
    private static final int MAX_REDIRECTS = 5;
    private static final SecureRandom RANDOM = new SecureRandom();

    private final Connector connector;
    private final String userAgent;
    private final String username;
    private final String password;
    /** Where the user name and password may go, as {@link DavUrl#host}. */
    private final Set<String> trustedHosts = new HashSet<>();

    private Socket socket;
    private InputStream in;
    private OutputStream out;
    private String connectedTo = "";
    private volatile boolean closed;

    /** Whether every request carries the password right away, as Basic: once a server has asked for it. */
    private boolean basic;
    private Map<String, String> digest;
    private int digestCount;

    DavHttp(Connector connector, String userAgent, String username, String password, Set<String> trustedHosts) {
        this.connector = connector == null ? new TlsConnector() : connector;
        this.userAgent = userAgent;
        this.username = username == null ? "" : username;
        this.password = password == null ? "" : password;
        this.trustedHosts.addAll(trustedHosts);
    }

    /**
     * Sends the password without being asked. For addresses that only say no and not how to sign in,
     * as Nextcloud's own ones do.
     */
    void signInUnasked() {
        basic = true;
    }

    /** Which headers to send, in order. Null values are left out. */
    static Map<String, String> headers(String... namesAndValues) {
        LinkedHashMap<String, String> out = new LinkedHashMap<>();
        for (int i = 0; i + 1 < namesAndValues.length; i += 2) {
            if (namesAndValues[i + 1] != null) {
                out.put(namesAndValues[i], namesAndValues[i + 1]);
            }
        }
        return out;
    }

    /**
     * Sends one request and reads the whole answer.
     *
     * @param follow whether redirects are followed. Never for anything that changes the server.
     * @param compress whether the answer may come compressed. Not for single items: some servers
     *                 alter the version tag of compressed answers.
     */
    Response request(String method, URI uri, Map<String, String> headers, String body,
                     int maxBytes, boolean follow, boolean compress) throws IOException {
        URI target = uri;
        for (int hop = 0; ; hop++) {
            Response response = authorized(method, target, headers, body, maxBytes, compress);
            if (!follow || response.status < 301 || response.status > 308
                    || response.status == 304 || response.header("location").isEmpty()) {
                return response;
            }
            if (hop >= MAX_REDIRECTS) {
                throw new DavException(DavException.PROTOCOL, "The server keeps sending requests elsewhere");
            }
            URI next = DavUrl.resolve(target, response.header("location"));
            if (!"https".equalsIgnoreCase(next.getScheme())) {
                // Behind some proxies a server believes it is reached without encryption. The same
                // host is then simply asked over https; anything else is refused.
                if (!DavUrl.host(next).equals(DavUrl.host(target))) {
                    throw new DavException(DavException.PROTOCOL, "The server leads to an unencrypted address");
                }
                next = DavUrl.resolve(target, next.getRawPath());
            }
            target = next;
        }
    }

    private Response authorized(String method, URI uri, Map<String, String> headers, String body,
                                int maxBytes, boolean compress) throws IOException {
        boolean signIn = !username.isEmpty() || !password.isEmpty();
        if (signIn && !trustedHosts.contains(DavUrl.host(uri))) {
            throw DavException.otherHost(DavUrl.host(uri));
        }
        String sent = signIn ? authorization(method, uri) : null;
        Response response = exchange(method, uri, headers, body, maxBytes, compress, sent);
        if (response.status != 401 || !signIn) {
            return response;
        }
        List<Map<String, String>> challenges = challenges(response.headers("www-authenticate"));
        Map<String, String> offeredDigest = null;
        boolean offeredBasic = false;
        for (Map<String, String> challenge : challenges) {
            String scheme = challenge.get("");
            if ("digest".equals(scheme) && offeredDigest == null && digestHash(challenge) != null) {
                offeredDigest = challenge;
            } else if ("basic".equals(scheme)) {
                offeredBasic = true;
            }
        }
        // A one-time value that has run out isn't a refusal: it was accepted before, or the server says so.
        boolean stale = offeredDigest != null && ("true".equalsIgnoreCase(offeredDigest.get("stale"))
                || digestCount > 1 && !value(offeredDigest, "nonce").equals(value(digest, "nonce")));
        if (sent != null && !stale) {
            return response;
        }
        if (offeredDigest != null) {
            digest = offeredDigest;
            digestCount = 0;
            basic = false;
        } else if (offeredBasic) {
            basic = true;
        } else {
            throw new DavException(DavException.PROTOCOL, 401,
                    "The server asks for a way of signing in that isn't supported");
        }
        return exchange(method, uri, headers, body, maxBytes, compress, authorization(method, uri));
    }

    private Response exchange(String method, URI uri, Map<String, String> headers, String body,
                              int maxBytes, boolean compress, String authorization) throws IOException {
        byte[] payload = body == null ? null : body.getBytes(StandardCharsets.UTF_8);
        // Saving and deleting name the version they are meant for, so a second time does no harm: if
        // the first one did get through, the server says that the item has changed.
        boolean repeatable = !"POST".equals(method);
        for (int attempt = 0; ; attempt++) {
            boolean reused = connect(uri);
            boolean answered = false;
            try {
                write(method, uri, headers, payload, compress, authorization);
                int first = in.read();
                if (first < 0) {
                    throw new EOFException("The server closed the connection");
                }
                answered = true;
                return read(method, uri, first, maxBytes);
            } catch (IOException e) {
                disconnect();
                // A connection kept open from the last request may have been closed by the server
                // in the meantime. That says nothing about this request, so it gets a new one.
                if (reused && !answered && attempt == 0 && repeatable && !closed) {
                    continue;
                }
                throw asDavException(e);
            }
        }
    }

    private static IOException asDavException(IOException e) {
        if (e instanceof DavException) {
            return e;
        }
        String reason = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
        if (e instanceof SSLException) {
            return new DavException(DavException.TEMPORARY, 0, "No secure connection: " + reason, "", e);
        }
        return new DavException(DavException.TEMPORARY, 0, "Connection failed: " + reason, "", e);
    }

    /** True when an already open connection is used again. */
    private boolean connect(URI uri) throws IOException {
        if (closed) {
            throw new DavException(DavException.TEMPORARY, "Stopped");
        }
        String origin = DavUrl.origin(uri);
        if (socket != null && !socket.isClosed() && origin.equals(connectedTo)) {
            return true;
        }
        disconnect();
        if (!"https".equalsIgnoreCase(uri.getScheme())) {
            throw new DavException(DavException.PROTOCOL, "Only encrypted connections are used");
        }
        int port = uri.getPort() > 0 ? uri.getPort() : 443;
        String host = uri.getHost();
        if (host == null) {
            throw new DavException(DavException.PROTOCOL, "The address has no server name");
        }
        if (host.startsWith("[")) {
            host = host.substring(1, host.length() - 1);
        }
        try {
            socket = connector.open(host, port, CONNECT_TIMEOUT_MILLIS, READ_TIMEOUT_MILLIS);
            in = new BufferedInputStream(socket.getInputStream(), 16 * 1024);
            out = socket.getOutputStream();
            connectedTo = origin;
        } catch (IOException e) {
            disconnect();
            throw asDavException(e);
        }
        return false;
    }

    private void write(String method, URI uri, Map<String, String> headers, byte[] payload,
                       boolean compress, String authorization) throws IOException {
        StringBuilder head = new StringBuilder();
        head.append(method).append(' ').append(requestPath(uri)).append(" HTTP/1.1\r\n");
        int port = uri.getPort();
        head.append("Host: ").append(uri.getHost());
        if (port > 0 && port != 443) {
            head.append(':').append(port);
        }
        head.append("\r\nUser-Agent: ").append(clean(userAgent)).append("\r\n");
        head.append("Accept-Encoding: ").append(compress ? "gzip" : "identity").append("\r\n");
        if (authorization != null) {
            head.append("Authorization: ").append(authorization).append("\r\n");
        }
        if (headers != null) {
            for (Map.Entry<String, String> header : headers.entrySet()) {
                head.append(header.getKey()).append(": ").append(clean(header.getValue())).append("\r\n");
            }
        }
        if (payload != null || "PUT".equals(method) || "POST".equals(method)) {
            head.append("Content-Length: ").append(payload == null ? 0 : payload.length).append("\r\n");
        }
        head.append("\r\n");
        out.write(head.toString().getBytes(StandardCharsets.UTF_8));
        if (payload != null) {
            out.write(payload);
        }
        out.flush();
    }

    private Response read(String method, URI uri, int first, int maxBytes) throws IOException {
        long deadline = System.nanoTime() + MAX_ANSWER_MILLIS * 1_000_000L;
        int[] budget = {MAX_HEADER_BYTES};
        String statusLine = (char) first + readLine(budget);
        int status;
        while (true) {
            String[] parts = statusLine.split(" ", 3);
            if (!parts[0].startsWith("HTTP/1.") || parts.length < 2) {
                throw new DavException(DavException.PROTOCOL, "That address doesn't answer like a web server");
            }
            try {
                status = Integer.parseInt(parts[1].trim());
            } catch (NumberFormatException e) {
                throw new DavException(DavException.PROTOCOL, "That address doesn't answer like a web server");
            }
            if (status >= 200) {
                break;
            }
            // Interim answers (100, 103) come before the real one.
            while (!readLine(budget).isEmpty()) {
                continue;
            }
            statusLine = readLine(budget);
        }
        LinkedHashMap<String, List<String>> headers = new LinkedHashMap<>();
        String line;
        while (!(line = readLine(budget)).isEmpty()) {
            int colon = line.indexOf(':');
            if (colon > 0) {
                String name = line.substring(0, colon).trim().toLowerCase(Locale.US);
                List<String> values = headers.get(name);
                if (values == null) {
                    values = new ArrayList<>();
                    headers.put(name, values);
                }
                values.add(line.substring(colon + 1).trim());
            }
        }
        Response head = new Response(status, uri, headers, new byte[0]);
        boolean keep = !head.header("connection").toLowerCase(Locale.US).contains("close")
                && !statusLine.startsWith("HTTP/1.0");
        byte[] body;
        if ("HEAD".equals(method) || status == 204 || status == 304) {
            body = new byte[0];
        } else if (head.header("transfer-encoding").toLowerCase(Locale.US).contains("chunked")) {
            body = readChunked(maxBytes, deadline, budget);
        } else if (!head.header("content-length").isEmpty()) {
            long length;
            try {
                length = Long.parseLong(head.header("content-length"));
            } catch (NumberFormatException e) {
                throw new DavException(DavException.PROTOCOL, "The server's answer makes no sense");
            }
            if (length < 0 || length > maxBytes) {
                throw tooLarge();
            }
            body = readExactly((int) length, deadline);
        } else {
            body = readToEnd(in, maxBytes, deadline);
            keep = false;
        }
        if (!keep) {
            disconnect();
        }
        String encoding = head.header("content-encoding").toLowerCase(Locale.US);
        if (encoding.contains("gzip") && body.length > 0) {
            try (GZIPInputStream gzip = new GZIPInputStream(new ByteArrayInputStream(body))) {
                // The limit applies to what comes out, so a small answer can't unfold into a huge one.
                body = readToEnd(gzip, maxBytes, deadline);
            }
        }
        return new Response(status, uri, headers, body);
    }

    private byte[] readChunked(int maxBytes, long deadline, int[] headerBudget) throws IOException {
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        while (true) {
            int[] lineBudget = {1024};
            String size = readLine(lineBudget);
            int semicolon = size.indexOf(';');
            long length;
            try {
                length = Long.parseLong((semicolon < 0 ? size : size.substring(0, semicolon)).trim(), 16);
            } catch (NumberFormatException e) {
                throw new DavException(DavException.TEMPORARY, "The server's answer was cut off");
            }
            if (length < 0 || body.size() + length > maxBytes) {
                throw tooLarge();
            }
            if (length == 0) {
                while (!readLine(headerBudget).isEmpty()) {
                    continue;
                }
                return body.toByteArray();
            }
            body.write(readExactly((int) length, deadline));
            readLine(lineBudget);
        }
    }

    private byte[] readExactly(int length, long deadline) throws IOException {
        byte[] data = new byte[length];
        int at = 0;
        while (at < length) {
            int n = in.read(data, at, length - at);
            if (n < 0) {
                throw new DavException(DavException.TEMPORARY, "The server's answer was cut off");
            }
            at += n;
            checkDeadline(deadline);
        }
        return data;
    }

    private static byte[] readToEnd(InputStream stream, int maxBytes, long deadline) throws IOException {
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        byte[] buffer = new byte[16 * 1024];
        int n;
        while ((n = stream.read(buffer)) >= 0) {
            if (body.size() + n > maxBytes) {
                throw tooLarge();
            }
            body.write(buffer, 0, n);
            checkDeadline(deadline);
        }
        return body.toByteArray();
    }

    private static void checkDeadline(long deadline) throws DavException {
        if (System.nanoTime() - deadline > 0) {
            throw new DavException(DavException.TEMPORARY, "The server took too long to answer");
        }
    }

    private static DavException tooLarge() {
        return new DavException(DavException.TOO_LARGE, "The server's answer is too large");
    }

    private String readLine(int[] budget) throws IOException {
        ByteArrayOutputStream line = new ByteArrayOutputStream();
        int c;
        while ((c = in.read()) != '\n') {
            if (c < 0) {
                throw new DavException(DavException.TEMPORARY, "The server's answer was cut off");
            }
            if (--budget[0] < 0) {
                throw tooLarge();
            }
            if (c != '\r') {
                line.write(c);
            }
        }
        return new String(line.toByteArray(), StandardCharsets.UTF_8);
    }

    // ------------------------------------------------------------
    //  Signing in
    // ------------------------------------------------------------

    private String authorization(String method, URI uri) throws IOException {
        if (basic) {
            byte[] pair = (username + ":" + password).getBytes(StandardCharsets.UTF_8);
            return "Basic " + Base64.getEncoder().encodeToString(pair);
        }
        if (digest != null) {
            return digestAnswer(method, requestPath(uri), digest, ++digestCount, cnonce());
        }
        return null;
    }

    private String digestAnswer(String method, String path, Map<String, String> challenge, int count, String cnonce)
            throws IOException {
        return digestAnswer(username, password, method, path, challenge, count, cnonce);
    }

    /** RFC 7616 (and the older RFC 2617 form without "qop"). */
    static String digestAnswer(String username, String password, String method, String path,
                               Map<String, String> challenge, int count, String cnonce) throws IOException {
        String hash = digestHash(challenge);
        String realm = value(challenge, "realm");
        String nonce = value(challenge, "nonce");
        String algorithm = value(challenge, "algorithm");
        String a1 = hex(hash, username + ":" + realm + ":" + password);
        if (algorithm.toLowerCase(Locale.US).endsWith("-sess")) {
            a1 = hex(hash, a1 + ":" + nonce + ":" + cnonce);
        }
        String a2 = hex(hash, method + ":" + path);
        boolean qop = false;
        for (String option : value(challenge, "qop").split(",")) {
            qop |= "auth".equalsIgnoreCase(option.trim());
        }
        String nc = String.format(Locale.US, "%08x", count);
        String answer = qop
                ? hex(hash, a1 + ":" + nonce + ":" + nc + ":" + cnonce + ":auth:" + a2)
                : hex(hash, a1 + ":" + nonce + ":" + a2);
        StringBuilder out = new StringBuilder("Digest username=\"").append(quoted(username))
                .append("\", realm=\"").append(quoted(realm))
                .append("\", nonce=\"").append(quoted(nonce))
                .append("\", uri=\"").append(path)
                .append("\", response=\"").append(answer).append('"');
        if (!algorithm.isEmpty()) {
            out.append(", algorithm=").append(algorithm);
        }
        if (challenge.containsKey("opaque")) {
            out.append(", opaque=\"").append(quoted(value(challenge, "opaque"))).append('"');
        }
        if (qop) {
            out.append(", qop=auth, nc=").append(nc).append(", cnonce=\"").append(cnonce).append('"');
        }
        return out.toString();
    }

    /** The Java name of the challenge's hash, or null when it isn't one this can answer. */
    private static String digestHash(Map<String, String> challenge) {
        String algorithm = value(challenge, "algorithm").toUpperCase(Locale.US);
        if (algorithm.isEmpty() || algorithm.equals("MD5") || algorithm.equals("MD5-SESS")) {
            return "MD5";
        }
        if (algorithm.equals("SHA-256") || algorithm.equals("SHA-256-SESS")) {
            return "SHA-256";
        }
        return null;
    }

    /** Each challenge as its parameters, with the scheme's name under "". */
    static List<Map<String, String>> challenges(List<String> headers) {
        List<Map<String, String>> out = new ArrayList<>();
        for (String header : headers) {
            Map<String, String> current = null;
            int i = 0;
            int end = header.length();
            while (i < end) {
                char c = header.charAt(i);
                if (c == ',' || c == ' ' || c == '\t') {
                    i++;
                    continue;
                }
                int start = i;
                while (i < end && " \t,=".indexOf(header.charAt(i)) < 0) {
                    i++;
                }
                String token = header.substring(start, i);
                if (token.isEmpty()) {
                    i++;
                    continue;
                }
                int equals = i;
                while (equals < end && header.charAt(equals) == ' ') {
                    equals++;
                }
                if (equals >= end || header.charAt(equals) != '=') {
                    current = new LinkedHashMap<>();
                    current.put("", token.toLowerCase(Locale.US));
                    out.add(current);
                    continue;
                }
                i = equals + 1;
                while (i < end && header.charAt(i) == ' ') {
                    i++;
                }
                StringBuilder value = new StringBuilder();
                if (i < end && header.charAt(i) == '"') {
                    i++;
                    while (i < end && header.charAt(i) != '"') {
                        if (header.charAt(i) == '\\' && i + 1 < end) {
                            i++;
                        }
                        value.append(header.charAt(i++));
                    }
                    i++;
                } else {
                    while (i < end && header.charAt(i) != ',') {
                        value.append(header.charAt(i++));
                    }
                }
                if (current != null) {
                    current.put(token.toLowerCase(Locale.US), value.toString().trim());
                }
            }
        }
        return out;
    }

    private static String value(Map<String, String> map, String key) {
        String value = map.get(key);
        return value == null ? "" : value;
    }

    private static String quoted(String value) {
        return clean(value).replace("\\", "\\\\").replace("\"", "\\\"");
    }

    private static String hex(String hash, String text) throws IOException {
        try {
            byte[] sum = MessageDigest.getInstance(hash).digest(text.getBytes(StandardCharsets.UTF_8));
            StringBuilder out = new StringBuilder();
            for (byte b : sum) {
                out.append(Character.forDigit(b >> 4 & 15, 16)).append(Character.forDigit(b & 15, 16));
            }
            return out.toString();
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new DavException(DavException.PROTOCOL, "This phone can't sign in the way the server asks");
        }
    }

    private static String cnonce() {
        byte[] raw = new byte[12];
        RANDOM.nextBytes(raw);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(raw);
    }

    private static String requestPath(URI uri) {
        String path = uri.getRawPath() == null || uri.getRawPath().isEmpty() ? "/" : uri.getRawPath();
        return uri.getRawQuery() == null ? path : path + "?" + uri.getRawQuery();
    }

    /** No value may start a header line of its own. */
    private static String clean(String value) {
        return value == null ? "" : value.replace('\r', ' ').replace('\n', ' ');
    }

    private void disconnect() {
        Socket old = socket;
        socket = null;
        in = null;
        out = null;
        connectedTo = "";
        if (old != null) {
            try {
                old.close();
            } catch (IOException ignored) {
                // Nothing left to lose on it.
            }
        }
    }

    /** Also stops a request that is under way on another thread. */
    @Override
    public void close() {
        closed = true;
        Socket current = socket;
        if (current != null) {
            try {
                current.close();
            } catch (IOException ignored) {
                // It is going away either way.
            }
        }
    }

    /** The real thing: TLS, with the certificate and the server's name checked by Android. */
    private static final class TlsConnector implements Connector {
        @Override
        public Socket open(String host, int port, int connectTimeoutMillis, int readTimeoutMillis) throws IOException {
            Socket plain = new Socket();
            Socket current = plain;
            try {
                plain.connect(new InetSocketAddress(host, port), connectTimeoutMillis);
                plain.setSoTimeout(connectTimeoutMillis);
                plain.setTcpNoDelay(true);
                SSLSocket tls = (SSLSocket) ((SSLSocketFactory) SSLSocketFactory.getDefault())
                        .createSocket(plain, host, port, true);
                current = tls;
                SSLParameters parameters = tls.getSSLParameters();
                parameters.setEndpointIdentificationAlgorithm("HTTPS");
                tls.setSSLParameters(parameters);
                tls.startHandshake();
                tls.setSoTimeout(readTimeoutMillis);
                return tls;
            } catch (IOException e) {
                current.close();
                throw e;
            }
        }
    }
}
