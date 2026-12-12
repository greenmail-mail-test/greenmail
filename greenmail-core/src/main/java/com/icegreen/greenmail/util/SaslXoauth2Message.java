package com.icegreen.greenmail.util;

import java.nio.charset.StandardCharsets;
import java.util.Base64;

/**
 * Parses and holds the details of a SASL XOAUTH2 message.
 */
public class SaslXoauth2Message {
    private final String username;
    private final String accessToken;

    /**
     * Constructs a new SASL XOAUTH2 message.
     * @param username the username
     * @param accessToken the XOAUTH2 access token
     */
    public SaslXoauth2Message(String username, String accessToken) {
        if (username == null || accessToken == null) {
            throw new IllegalArgumentException("Username and access token must not be null");
        }
        this.username = username;
        this.accessToken = accessToken;
    }

    public String getUsername() {
        return username;
    }

    public String getAccessToken() {
        return accessToken;
    }

    /**
     * Parses a base64-encoded SASL XOAUTH2 mechanism message.
     * See {@link #parse(String)} for details.
     *
     * @param message the base64-encoded SASL message
     * @return the parsed SASL XOAUTH2 message
     * @throws IllegalArgumentException on invalid format or Base64 decoding errors
     */
    public static SaslXoauth2Message parseBase64Encoded(String message) {
        if (message == null) {
            throw new IllegalArgumentException("Invalid Base64 input: message must not be null");
        }
        final byte[] decodedBytes;
        try {
            decodedBytes = Base64.getDecoder().decode(message);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("Invalid Base64 input: " + e.getMessage(), e);
        }
        String decodedString = new String(decodedBytes, StandardCharsets.UTF_8);
        return parse(decodedString);
    }

    /**
     * Parses a SASL XOAUTH2 mechanism message.
     * See <a href="https://learn.microsoft.com/en-us/exchange/client-developer/legacy-protocols/how-to-authenticate-an-imap-pop-smtp-application-by-using-oauth#sasl-xoauth2">SASL XOAUTH2</a> for details.
     * <p>
     *     Message format: base64("user=" + userName + "^Aauth=Bearer " + accessToken + "^A^A")
     *     ^A represents a Control + A (%x01).
     * </p>
     *
     * @param message the SASL message
     * @return the parsed SASL XOAUTH2 message
     * @throws IllegalArgumentException on invalid format
     */
    public static SaslXoauth2Message parse(String message) {
        if (message == null) {
            throw new IllegalArgumentException("Invalid XOAUTH2 message: message must not be null");
        }
        // The decoded username is echoed back verbatim in line-oriented auth-failure
        // responses (POP3 "-ERR ... User <...>", IMAP tagged NO), so a CR or LF smuggled
        // in through the base64 transport would forge additional response lines.
        if (containsLineBreak(message)) {
            throw new IllegalArgumentException("Invalid XOAUTH2 message: CR and LF are not allowed");
        }
        String[] parts = message.split("\u0001", -1);
        // A valid message has the exact format "user=<name>^Aauth=Bearer <token>^A^A",
        // which splits (preserving trailing empties) into 4 parts where parts[2] and
        // parts[3] are empty. Validating the length before reading parts[1] also ensures
        // malformed inputs raise IllegalArgumentException rather than ArrayIndexOutOfBoundsException.
        if (parts.length != 4
            || !parts[0].startsWith("user=")
            || parts[0].length() == 5
            || !parts[1].startsWith("auth=Bearer ")
            || parts[1].length() == 12
            || !parts[2].isEmpty()
            || !parts[3].isEmpty()) {
            throw new IllegalArgumentException("Invalid authentication string format");
        }

        return new SaslXoauth2Message(parts[0].substring(5), parts[1].substring(12));
    }

    private static boolean containsLineBreak(String value) {
        return value.indexOf((char) 13) >= 0 || value.indexOf((char) 10) >= 0;
    }

}
