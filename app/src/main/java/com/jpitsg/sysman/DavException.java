package com.jpitsg.sysman;

import java.io.IOException;

/**
 * Why talking to a calendar or contacts server failed, sorted by what has to happen next: try
 * again later, ask the user to sign in, or treat the answer as unusable.
 */
class DavException extends IOException {
    /** No connection, a server error or a busy server: the next sync tries again. */
    static final int TEMPORARY = 0;
    /** The server refused the user name or password. Trying again would only get the phone blocked. */
    static final int SIGN_IN = 1;
    /** The server answered, but not with what was asked for. */
    static final int PROTOCOL = 2;
    /** The address isn't there (404, 410). */
    static final int NOT_FOUND = 3;
    /** The server wants to send the sign-in on to another host, which the user hasn't agreed to. */
    static final int OTHER_HOST = 4;
    /** The answer is larger than this app accepts. */
    static final int TOO_LARGE = 5;

    final int kind;
    /** The HTTP status, or 0 when there was none. */
    final int status;
    /** For {@link #OTHER_HOST}: the host in question. Otherwise empty. */
    final String host;

    DavException(int kind, String message) {
        this(kind, 0, message, "", null);
    }

    DavException(int kind, int status, String message) {
        this(kind, status, message, "", null);
    }

    DavException(int kind, int status, String message, String host, Throwable cause) {
        super(message, cause);
        this.kind = kind;
        this.status = status;
        this.host = host == null ? "" : host;
    }

    static DavException otherHost(String host) {
        return new DavException(OTHER_HOST, 0, "The server sends you on to " + host, host, null);
    }

    /** Whether the connection failed because this phone doesn't trust the server's certificate. */
    boolean untrusted() {
        for (Throwable t = getCause(); t != null; t = t.getCause()) {
            if (t instanceof java.security.cert.CertificateException
                    || t instanceof java.security.cert.CertPathValidatorException
                    || t instanceof javax.net.ssl.SSLPeerUnverifiedException) {
                return true;
            }
        }
        return false;
    }

    /** What an unsuccessful HTTP status means for the sync. */
    static DavException forStatus(int status, String what) {
        String message = what + ": the server answered " + status;
        if (status == 401) {
            return new DavException(SIGN_IN, status, message);
        }
        if (status == 404 || status == 410) {
            return new DavException(NOT_FOUND, status, message);
        }
        if (status == 408 || status == 423 || status == 429 || status >= 500) {
            return new DavException(TEMPORARY, status, message);
        }
        return new DavException(PROTOCOL, status, message);
    }
}
