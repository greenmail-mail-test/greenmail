/*
 * Copyright (c) 2014 Wael Chatila / Icegreen Technologies. All Rights Reserved.
 * This software is released under the Apache license 2.0
 * This file has been used and modified.
 * Original file can be found on http://foedus.sourceforge.net
 */
package com.icegreen.greenmail.pop3.commands;

import com.icegreen.greenmail.pop3.MaildropLockedException;
import com.icegreen.greenmail.pop3.Pop3Connection;
import com.icegreen.greenmail.pop3.Pop3Handler;
import com.icegreen.greenmail.pop3.Pop3State;
import com.icegreen.greenmail.store.FolderException;
import com.icegreen.greenmail.user.GreenMailUser;
import com.icegreen.greenmail.user.UserException;
import com.icegreen.greenmail.util.EncodingUtil;
import com.icegreen.greenmail.util.SaslMessage;
import com.icegreen.greenmail.util.SaslOAuthBearerMessage;
import com.icegreen.greenmail.util.SaslXoauth2Message;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Base64;

/**
 * <a href="https://www.rfc-editor.org/rfc/rfc5034">AUTH</a> command for POP3 (RFC 5034).
 * SASL: PLAIN LOGIN XOAUTH2 OAUTHBEARER
 * <p>
 * AUTH mechanism [initial-response]
 * <ul>
 *     <li>mechanism PLAIN: See <a href="https://www.rfc-editor.org/rfc/rfc4616">RFC 4616</a></li>
 *     <li>mechanism LOGIN: See <a href="https://datatracker.ietf.org/doc/draft-murchison-sasl-login/">SASL LOGIN</a></li>
 *     <li>mechanism XOAUTH2: See <a href="https://learn.microsoft.com/en-us/exchange/client-developer/legacy-protocols/how-to-authenticate-an-imap-pop-smtp-application-by-using-oauth#pop-protocol-exchange">POP3 XOAUTH2</a></li>
 *     <li>mechanism OAUTHBEARER: See <a href="https://www.rfc-editor.org/rfc/rfc7628">RFC 7628</a></li>
 * </ul>
 */
public class AuthCommand
        extends Pop3Command {

    public static final String CONTINUATION = "+ ";
    public static final String LOGIN_USERNAME_CHALLENGE = CONTINUATION + "VXNlcm5hbWU6"; // "Username:"
    public static final String LOGIN_PASSWORD_CHALLENGE = CONTINUATION + "UGFzc3dvcmQ6"; // "Password:"
    public static final String OAUTHBEARER_ERROR_CHALLENGE = CONTINUATION
        + Base64.getEncoder().encodeToString("{\"status\":\"invalid_token\"}".getBytes(StandardCharsets.UTF_8));
    static final int MAX_CONTINUATION_LINE_LENGTH = Pop3Handler.MAX_COMMAND_LINE_LENGTH;

    @Override
    public boolean isValidForState(Pop3State state) {
        return !state.isAuthenticated();
    }

    public enum Pop3SaslAuthMechanism {
        PLAIN,
        LOGIN,
        XOAUTH2,
        OAUTHBEARER;

        /**
         * Returns WS-separated list of the supported auth mechanism.
         *
         * @return a list of supported auth mechanism.
         */
        static String list() {
            StringBuilder buf = new StringBuilder();
            for (Pop3SaslAuthMechanism mechanism : values()) {
                if (buf.length() > 0) {
                    buf.append(' ');
                }
                buf.append(mechanism.name());
            }
            return buf.toString();
        }
    }

    @Override
    public void execute(Pop3Connection conn, Pop3State state, String cmd) throws IOException {
        if (state.isAuthenticated()) {
            conn.printlnErr("Already authenticated");
            return;
        }
        state.setUser(null);

        String[] args = cmd.split(" ", -1);
        if (args.length < 2 || args[1].isEmpty()) {
            conn.printlnErr("Required syntax: AUTH mechanism [initial-response]");
            return;
        }

        String mechanism = args[1];
        if (Pop3SaslAuthMechanism.PLAIN.name().equalsIgnoreCase(mechanism)) {
            authPlain(conn, state, args);
        } else if (Pop3SaslAuthMechanism.LOGIN.name().equalsIgnoreCase(mechanism)) {
            authLogin(conn, state, args);
        } else if (Pop3SaslAuthMechanism.XOAUTH2.name().equalsIgnoreCase(mechanism)) {
            authXoauth2(conn, state, args);
        } else if (Pop3SaslAuthMechanism.OAUTHBEARER.name().equalsIgnoreCase(mechanism)) {
            authOAuthBearer(conn, state, args);
        } else {
            conn.printlnErr("Required syntax: AUTH mechanism <" + mechanism +
                "> not supported, expected one of " + Arrays.toString(Pop3SaslAuthMechanism.values()));
        }
    }

    private void authPlain(Pop3Connection conn, Pop3State state, String[] args) throws IOException {
        // https://www.rfc-editor.org/rfc/rfc4616
        String initialResponse = readInitialResponse(conn, args, "PLAIN");
        if (null == initialResponse) {
            return;
        }

        final String decoded;
        try {
            decoded = EncodingUtil.decodeBase64(initialResponse);
        } catch (IllegalArgumentException ex) {
            if (log.isDebugEnabled()) {
                log.debug("Expected base64 encoded SASL PLAIN message", ex);
            } else {
                log.warn("Invalid base64 in SASL PLAIN authentication response. Enable debug logging for details.");
            }
            conn.printlnErr("Authentication failed, expected base64 encoding : " + errorMessage(ex));
            return;
        }

        // authorization-id\0authentication-id\0passwd
        final SaslMessage saslMessage;
        try {
            saslMessage = SaslMessage.parse(decoded);
        } catch (IllegalArgumentException ex) {
            if (log.isDebugEnabled()) {
                log.debug("Invalid SASL PLAIN message payload", ex);
            } else {
                log.warn("Invalid SASL PLAIN authentication response. Enable debug logging for details.");
            }
            conn.printlnErr("Authentication failed, expected PLAIN format : " + errorMessage(ex));
            return;
        }

        if (saslMessage.getAuthcid().trim().isEmpty()) {
            conn.printlnErr("Authentication failed: empty username");
            return;
        }

        authenticateUser(conn, state, saslMessage.getAuthcid(), saslMessage.getPasswd(), saslMessage.getAuthzid());
    }

    private void authLogin(Pop3Connection conn, Pop3State state, String[] args) throws IOException {
        // RFC 5034 §4: AUTH LOGIN supports an optional initial-response carrying the base64 username.
        String usernameB64 = readInitialResponse(conn, args, "LOGIN", "VXNlcm5hbWU6"); // "Username:"
        if (null == usernameB64) {
            return;
        }

        final String username;
        try {
            username = EncodingUtil.decodeBase64(usernameB64);
        } catch (IllegalArgumentException ex) {
            if (log.isDebugEnabled()) {
                log.debug("Expected base64 encoded username for AUTH LOGIN", ex);
            } else {
                log.warn("Invalid base64 in AUTH LOGIN username. Enable debug logging for details.");
            }
            conn.printlnErr("Authentication failed, expected base64 encoding : " + errorMessage(ex));
            return;
        }

        if (username.trim().isEmpty() || containsLineBreak(username)) {
            conn.printlnErr("Authentication failed: invalid credentials");
            return;
        }

        conn.printlnResponseLine(LOGIN_PASSWORD_CHALLENGE);
        String pwdB64 = readContinuationResponse(conn);
        if (null == pwdB64) {
            return;
        }

        final String password;
        try {
            password = EncodingUtil.decodeBase64(pwdB64);
        } catch (IllegalArgumentException ex) {
            if (log.isDebugEnabled()) {
                log.debug("Expected base64 encoded password for AUTH LOGIN", ex);
            } else {
                log.warn("Invalid base64 in AUTH LOGIN password. Enable debug logging for details.");
            }
            conn.printlnErr("Authentication failed, expected base64 encoding : " + errorMessage(ex));
            return;
        }

        if (containsLineBreak(password)) {
            conn.printlnErr("Authentication failed: invalid credentials");
            return;
        }

        authenticateUser(conn, state, username, password, null);
    }

    private void authXoauth2(Pop3Connection conn, Pop3State state, String[] args) throws IOException {
        // args: [AUTH, XOAUTH2, <xoauth2-auth-string>]
        String initialResponse = readInitialResponse(conn, args, "XOAUTH2");
        if (null == initialResponse) {
            return;
        }

        // POP3 XOAUTH2 replies directly with -ERR on failure (matching Exchange Online POP3
        // and required for Eclipse Angus Mail POP3Store compatibility, whose OAuth2Authenticator
        // treats "+ <base64-json>" continuation errors as r.ok=true and silently succeeds).
        final String decoded;
        try {
            decoded = EncodingUtil.decodeBase64(initialResponse);
        } catch (IllegalArgumentException ex) {
            if (log.isDebugEnabled()) {
                log.debug("Expected base64 encoded XOAUTH2 message", ex);
            } else {
                log.warn("Invalid base64 in XOAUTH2 authentication response. Enable debug logging for details.");
            }
            conn.printlnErr("Authentication failed, expected base64 encoding : " + errorMessage(ex));
            return;
        }

        final SaslXoauth2Message xoauth2Message;
        try {
            xoauth2Message = SaslXoauth2Message.parse(decoded);
        } catch (IllegalArgumentException ex) {
            if (log.isDebugEnabled()) {
                log.debug("Invalid XOAUTH2 message payload", ex);
            } else {
                log.warn("Invalid XOAUTH2 authentication response. Enable debug logging for details.");
            }
            conn.printlnErr("Authentication failed, expected XOAUTH2 format : " + errorMessage(ex));
            return;
        }

        if (xoauth2Message.getUsername().trim().isEmpty()) {
            conn.printlnErr("Authentication failed: empty username");
            return;
        }

        authenticateUser(conn, state, xoauth2Message.getUsername(), xoauth2Message.getAccessToken(), null);
    }

    private void authOAuthBearer(Pop3Connection conn, Pop3State state, String[] args) throws IOException {
        // https://www.rfc-editor.org/rfc/rfc7628
        String initialResponse = readInitialResponse(conn, args, "OAUTHBEARER");
        if (null == initialResponse) {
            return;
        }

        // RFC 5034 §4: undecodable base64 must be rejected directly with -ERR without an error challenge.
        final String decoded;
        try {
            decoded = EncodingUtil.decodeBase64(initialResponse);
        } catch (IllegalArgumentException ex) {
            if (log.isDebugEnabled()) {
                log.debug("Expected base64 encoded OAUTHBEARER message", ex);
            } else {
                log.warn("Invalid base64 in OAUTHBEARER authentication response. Enable debug logging for details.");
            }
            conn.printlnErr("Authentication failed, expected base64 encoding : " + errorMessage(ex));
            return;
        }

        final SaslOAuthBearerMessage oauthBearerMessage;
        try {
            oauthBearerMessage = SaslOAuthBearerMessage.parse(decoded);
        } catch (IllegalArgumentException ex) {
            if (log.isDebugEnabled()) {
                log.debug("Invalid OAUTHBEARER message payload", ex);
            } else {
                log.warn("Invalid OAUTHBEARER authentication response. Enable debug logging for details.");
            }
            failOAuthBearer(conn, "Authentication failed, expected OAUTHBEARER format : " + errorMessage(ex));
            return;
        }

        if (oauthBearerMessage.getUsername() == null || oauthBearerMessage.getUsername().trim().isEmpty()) {
            failOAuthBearer(conn, "Authentication failed: empty username");
            return;
        }

        authenticateUser(conn, state, oauthBearerMessage.getUsername(), oauthBearerMessage.getAccessToken(), null,
            errorDetail -> failOAuthBearer(conn, errorDetail));
    }

    /**
     * Completes a failed OAUTHBEARER exchange per RFC 7628 §3.2.2 and §3.2.3 by sending the
     * base64-encoded JSON error challenge, awaiting the client's dummy {@code %x01} ({@code AQ==})
     * completion response (or {@code "*"} to cancel), and replying with {@code -ERR}.
     */
    private void failOAuthBearer(Pop3Connection conn, String errorDetail) throws IOException {
        conn.printlnResponseLine(OAUTHBEARER_ERROR_CHALLENGE);
        String clientAck = readContinuationResponse(conn);
        if (clientAck == null) {
            return;
        }
        final String decodedAck;
        try {
            decodedAck = EncodingUtil.decodeBase64(clientAck);
        } catch (IllegalArgumentException ex) {
            if (log.isDebugEnabled()) {
                log.debug("Expected base64 encoded OAUTHBEARER error acknowledgement", ex);
            } else {
                log.warn("Invalid base64 in OAUTHBEARER error acknowledgement. Enable debug logging for details.");
            }
            conn.printlnErr("Authentication failed, expected base64 encoding : " + errorMessage(ex));
            return;
        }
        if (!"\u0001".equals(decodedAck)) {
            conn.printlnErr("Authentication failed, expected OAUTHBEARER error acknowledgement");
            return;
        }
        conn.printlnErr(errorDetail);
    }

    /**
     * Resolves the SASL initial response per RFC 5034 §4:
     * <ul>
     *     <li>2 args ({@code AUTH mechanism}): sends {@code "+ "} continuation, handles EOF and {@code "*"} cancel.</li>
     *     <li>3 args ({@code AUTH mechanism initial-response}): treats {@code "="} as empty initial response.</li>
     *     <li>Otherwise replies with {@code -ERR} syntax error.</li>
     * </ul>
     *
     * @return the base64 response string, or {@code null} if the exchange already terminated
     */
    private String readInitialResponse(Pop3Connection conn, String[] args, String mechanism) throws IOException {
        return readInitialResponse(conn, args, mechanism, "");
    }

    private String readInitialResponse(Pop3Connection conn, String[] args, String mechanism, String challenge)
            throws IOException {
        if (args.length == 2) {
            conn.printlnResponseLine(CONTINUATION + challenge);
            return readContinuationResponse(conn);
        } else if (args.length == 3 && !args[2].isEmpty()) {
            return "=".equals(args[2]) ? "" : args[2];
        } else {
            conn.printlnErr("Invalid syntax, expected initial-response : AUTH " + mechanism + " [initial-response]");
            return null;
        }
    }

    private String readContinuationResponse(Pop3Connection conn) throws IOException {
        final String line = conn.readLine(MAX_CONTINUATION_LINE_LENGTH);
        if (line == null) {
            conn.quit();
            return null;
        }
        if (line.length() > MAX_CONTINUATION_LINE_LENGTH) {
            conn.printlnErr("Authentication response too long");
            return null;
        }
        if ("*".equals(line)) {
            conn.printlnErr("Authentication cancelled");
            return null;
        }
        return line;
    }

    private void authenticateUser(Pop3Connection conn, Pop3State state, String username, String credentials,
                                  String authzid) throws IOException {
        authenticateUser(conn, state, username, credentials, authzid, conn::printlnErr);
    }

    private void authenticateUser(Pop3Connection conn, Pop3State state, String username, String credentials,
                                  String authzid, AuthFailureResponder onAuthFailure) throws IOException {
        GreenMailUser user;
        try {
            user = state.isAuthRequired()
                ? state.getUser(username)
                : state.findOrCreateUser(username);
        } catch (UserException e) {
            log.debug("Can not get user <{}>", username, e);
            onAuthFailure.respond("Authentication failed: " + errorMessage(e) /* GreenMail is just a test server */);
            return;
        }

        if (authzid != null && !authzid.isEmpty() && state.isAuthRequired()
            && !authzid.equalsIgnoreCase(username)
            && !authzid.equalsIgnoreCase(user.getLogin())
            && !authzid.equalsIgnoreCase(user.getEmail())) {
            onAuthFailure.respond("Authentication failed: authorization identity mismatch");
            return;
        }

        state.setUser(user);
        try {
            state.authenticate(credentials);
            conn.printlnOk();
        } catch (UserException e) {
            state.setUser(null);
            log.debug("Can not authenticate using user <{}>", user.getLogin(), e);
            onAuthFailure.respond("Authentication failed: " + errorMessage(e));
        } catch (MaildropLockedException e) {
            state.setUser(null);
            conn.printlnErr("[IN-USE] " + errorMessage(e));
        } catch (FolderException e) {
            state.setUser(null);
            log.error("Can not authenticate using user {}, internal error", user, e);
            conn.printlnErr("Authentication failed, internal error: " + errorMessage(e));
        }
    }

    @FunctionalInterface
    private interface AuthFailureResponder {
        void respond(String errorDetail) throws IOException;
    }

    private static boolean containsLineBreak(String value) {
        return value.indexOf('\r') >= 0 || value.indexOf('\n') >= 0;
    }
}
