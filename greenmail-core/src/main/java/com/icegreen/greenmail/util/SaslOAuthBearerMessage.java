package com.icegreen.greenmail.util;

import java.util.HashSet;
import java.util.Set;

/**
 * Parses and holds the details of a SASL OAUTHBEARER initial client response
 * as specified in <a href="https://www.rfc-editor.org/rfc/rfc7628#section-3.1">RFC 7628 Section 3.1</a>.
 * <p>
 * Wire format (before base64 encoding):
 * <pre>
 * gs2-header kvsep *kvpair kvsep
 * </pre>
 * where {@code kvsep} is {@code %x01} ({@code ^A}), {@code gs2-header} is {@code n,[a=<saslname>],},
 * and {@code kvpair} is {@code key=value%x01} (including {@code auth=Bearer <token>}, optional {@code host},
 * and optional {@code port}).
 */
public class SaslOAuthBearerMessage {
    private static final String BEARER_PREFIX = "Bearer ";

    private final String username;
    private final String accessToken;
    private final String host;
    private final Integer port;

    /**
     * Constructs a new SASL OAUTHBEARER message.
     *
     * @param username    the optional GS2 authorization identity ({@code a=...}), or {@code null} if omitted
     * @param accessToken the OAuth 2.0 bearer access token
     * @param host        the optional {@code host} attribute, or {@code null} if omitted
     * @param port        the optional {@code port} attribute, or {@code null} if omitted
     */
    public SaslOAuthBearerMessage(String username, String accessToken, String host, Integer port) {
        if (accessToken == null || accessToken.isEmpty()) {
            throw new IllegalArgumentException("Access token must not be null or empty");
        }
        this.username = username;
        this.accessToken = accessToken;
        this.host = host;
        this.port = port;
    }

    /**
     * Returns the GS2 authorization identity ({@code a=...}), or {@code null} if omitted.
     *
     * @return the authorization identity, or {@code null}
     */
    public String getUsername() {
        return username;
    }

    /**
     * Returns the OAuth 2.0 bearer access token.
     *
     * @return the access token
     */
    public String getAccessToken() {
        return accessToken;
    }

    /**
     * Returns the optional {@code host} attribute, or {@code null} if omitted.
     *
     * @return the host, or {@code null}
     */
    public String getHost() {
        return host;
    }

    /**
     * Returns the optional {@code port} attribute, or {@code null} if omitted.
     *
     * @return the port, or {@code null}
     */
    public Integer getPort() {
        return port;
    }

    /**
     * Parses a base64-encoded SASL OAUTHBEARER initial client response.
     *
     * @param message the base64-encoded SASL message
     * @return the parsed SASL OAUTHBEARER message
     * @throws IllegalArgumentException on invalid Base64 or invalid OAUTHBEARER format
     */
    public static SaslOAuthBearerMessage parseBase64Encoded(String message) {
        if (message == null) {
            throw new IllegalArgumentException("Invalid Base64 input: message must not be null");
        }
        final String decoded;
        try {
            decoded = EncodingUtil.decodeBase64(message);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("Invalid Base64 input: " + e.getMessage(), e);
        }
        return parse(decoded);
    }

    /**
     * Parses a decoded SASL OAUTHBEARER initial client response per RFC 7628 Section 3.1.
     *
     * @param message the decoded SASL message
     * @return the parsed SASL OAUTHBEARER message
     * @throws IllegalArgumentException on invalid format or missing bearer token
     */
    public static SaslOAuthBearerMessage parse(String message) {
        if (message == null) {
            throw new IllegalArgumentException("Invalid OAUTHBEARER message: message must not be null");
        }
        if (containsLineBreak(message)) {
            throw new IllegalArgumentException("Invalid OAUTHBEARER message: CR and LF are not allowed");
        }
        String[] parts = message.split("\u0001", -1);
        // Valid non-dummy client-resp has: gs2-header ^A kvpair ^A ... ^A
        // Splitting with limit -1 requires at least 4 parts (gs2-header, at least one kvpair, "", "")
        // with the last two parts empty.
        if (parts.length < 4
            || !parts[parts.length - 1].isEmpty()
            || !parts[parts.length - 2].isEmpty()) {
            throw new IllegalArgumentException("Invalid OAUTHBEARER authentication string format");
        }

        String authzid = parseGs2Header(parts[0]);

        String accessToken = null;
        String host = null;
        Integer port = null;
        Set<String> seenKeys = new HashSet<>();

        for (int i = 1; i < parts.length - 2; i++) {
            String kv = parts[i];
            int eq = kv.indexOf('=');
            if (eq <= 0) {
                throw new IllegalArgumentException("Invalid OAUTHBEARER key-value pair");
            }
            String key = kv.substring(0, eq);
            if (!isAlpha(key)) {
                throw new IllegalArgumentException("Invalid OAUTHBEARER attribute key");
            }
            if (!seenKeys.add(key)) {
                throw new IllegalArgumentException("Duplicate OAUTHBEARER attribute key: " + key);
            }
            String value = kv.substring(eq + 1);
            if ("auth".equals(key)) {
                if (value.length() <= BEARER_PREFIX.length()
                    || !value.regionMatches(true, 0, BEARER_PREFIX, 0, BEARER_PREFIX.length())) {
                    throw new IllegalArgumentException("Invalid OAUTHBEARER auth value");
                }
                // RFC 7628 §3.1: auth-value = "Bearer" 1*SP b64token
                int tokenStart = BEARER_PREFIX.length();
                while (tokenStart < value.length() && value.charAt(tokenStart) == ' ') {
                    tokenStart++;
                }
                accessToken = value.substring(tokenStart);
                if (accessToken.trim().isEmpty()) {
                    throw new IllegalArgumentException("Empty OAUTHBEARER access token");
                }
            } else if ("host".equals(key)) {
                if (value.isEmpty()) {
                    throw new IllegalArgumentException("Empty OAUTHBEARER host value");
                }
                host = value;
            } else if ("port".equals(key)) {
                port = parsePort(value);
            }
        }

        if (accessToken == null) {
            throw new IllegalArgumentException("Missing OAUTHBEARER auth attribute");
        }

        return new SaslOAuthBearerMessage(authzid, accessToken, host, port);
    }

    /**
     * Parses a GS2 header ({@code n,[a=<saslname>],}) per RFC 5801 Section 4 and RFC 7628 Section 3.1.
     */
    private static String parseGs2Header(String gs2Header) {
        if (!gs2Header.startsWith("n,") || !gs2Header.endsWith(",") || gs2Header.length() < 3) {
            throw new IllegalArgumentException("Invalid OAUTHBEARER GS2 header");
        }
        String middle = gs2Header.substring(2, gs2Header.length() - 1);
        if (middle.isEmpty()) {
            return null;
        }
        if (!middle.startsWith("a=") || middle.length() == 2) {
            throw new IllegalArgumentException("Invalid OAUTHBEARER GS2 authzid");
        }
        return unescapeSaslName(middle.substring(2));
    }

    private static String unescapeSaslName(String saslName) {
        StringBuilder sb = new StringBuilder(saslName.length());
        for (int i = 0; i < saslName.length(); i++) {
            char c = saslName.charAt(i);
            if (c == ',' || c == '\u0000') {
                throw new IllegalArgumentException("Invalid character in OAUTHBEARER GS2 authzid");
            }
            if (c == '=') {
                if (i + 2 >= saslName.length()) {
                    throw new IllegalArgumentException("Incomplete escape sequence in OAUTHBEARER GS2 authzid");
                }
                String hex = saslName.substring(i + 1, i + 3);
                if ("2C".equals(hex)) {
                    sb.append(',');
                } else if ("3D".equals(hex)) {
                    sb.append('=');
                } else {
                    throw new IllegalArgumentException("Invalid escape sequence in OAUTHBEARER GS2 authzid");
                }
                i += 2;
            } else {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    private static Integer parsePort(String value) {
        if (value.isEmpty() || value.charAt(0) == '0') {
            throw new IllegalArgumentException("Invalid OAUTHBEARER port value");
        }
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c < '0' || c > '9') {
                throw new IllegalArgumentException("Invalid OAUTHBEARER port value");
            }
        }
        final int parsed;
        try {
            parsed = Integer.parseInt(value);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("Invalid OAUTHBEARER port value", e);
        }
        if (parsed < 1 || parsed > 65535) {
            throw new IllegalArgumentException("Invalid OAUTHBEARER port value");
        }
        return parsed;
    }

    private static boolean isAlpha(String value) {
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (!((c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z'))) {
                return false;
            }
        }
        return !value.isEmpty();
    }

    private static boolean containsLineBreak(String value) {
        return value.indexOf('\r') >= 0 || value.indexOf('\n') >= 0;
    }
}
