package com.icegreen.greenmail.test;

import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.Base64;

/**
 * Shared SASL payload encoders for wire-level SMTP, IMAP, and POP3 authentication tests.
 */
public final class SaslTestUtil {

    private SaslTestUtil() {
    }

    public static String base64(String value) {
        return base64(value, StandardCharsets.UTF_8);
    }

    public static String base64(String value, Charset charset) {
        return base64(value.getBytes(charset));
    }

    public static String base64(byte[] bytes) {
        return Base64.getEncoder().encodeToString(bytes);
    }

    public static String plain(String authzid, String authcid, String password) {
        return base64(authzid + "\u0000" + authcid + "\u0000" + password);
    }

    public static String xoauth2(String user, String token) {
        return base64("user=" + user + "\u0001auth=Bearer " + token + "\u0001\u0001");
    }

    public static String oauthBearer(String user, String token) {
        return base64("n,a=" + user + ",\u0001auth=Bearer " + token + "\u0001\u0001");
    }

    public static String oauthBearer(String user, String host, int port, String token) {
        return base64("n,a=" + user + ",\u0001host=" + host + "\u0001port=" + port
            + "\u0001auth=Bearer " + token + "\u0001\u0001");
    }
}
