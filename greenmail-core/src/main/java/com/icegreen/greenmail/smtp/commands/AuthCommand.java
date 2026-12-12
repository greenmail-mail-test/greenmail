/*
 * Copyright (c) 2014 Wael Chatila / Icegreen Technologies. All Rights Reserved.
 * This software is released under the Apache license 2.0
 * This file has been used and modified.
 * Original file can be found on http://foedus.sourceforge.net
 */
package com.icegreen.greenmail.smtp.commands;

import com.icegreen.greenmail.smtp.SmtpConnection;
import com.icegreen.greenmail.smtp.SmtpHandler;
import com.icegreen.greenmail.smtp.SmtpManager;
import com.icegreen.greenmail.smtp.SmtpState;
import com.icegreen.greenmail.smtp.auth.AuthenticationState;
import com.icegreen.greenmail.smtp.auth.LoginAuthenticationState;
import com.icegreen.greenmail.smtp.auth.OAuthBearerAuthenticationState;
import com.icegreen.greenmail.smtp.auth.PlainAuthenticationState;
import com.icegreen.greenmail.smtp.auth.XOAuth2AuthenticationState;
import com.icegreen.greenmail.user.GreenMailUser;
import com.icegreen.greenmail.user.UserManager;
import com.icegreen.greenmail.util.EncodingUtil;
import com.icegreen.greenmail.util.SaslMessage;
import com.icegreen.greenmail.util.SaslOAuthBearerMessage;
import com.icegreen.greenmail.util.SaslXoauth2Message;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Base64;

/**
 * AUTH command.
 * <pre>
 * Supported: PLAIN, LOGIN, XOAUTH2, OAUTHBEARER
 * AUTH mechanism [initial-response]
 * </pre>
 * <a href="https://tools.ietf.org/html/rfc4954">RFC4954</a>
 * <a href="https://tools.ietf.org/html/rfc4616">RFC4616</a>
 * <a href="https://tools.ietf.org/html/rfc2554">RFC2554</a>
 * <a href="https://www.rfc-editor.org/rfc/rfc7628">RFC7628</a>
 * <a href="https://developers.google.com/gmail/imap/xoauth2-protocol">XOAUTH2</a>
 * <a href="http://www.iana.org/assignments/sasl-mechanisms/sasl-mechanisms.xhtml">SASL mechanisms</a>
 * <a href="https://datatracker.ietf.org/doc/draft-murchison-sasl-login/">SASL LOGIN</a>
 */
public class AuthCommand extends SmtpCommand {
    public static final String AUTH_SUCCEDED = "235 2.7.0  Authentication Succeeded";
    public static final String AUTH_CREDENTIALS_INVALID = "535 5.7.8  Authentication credentials invalid";
    public static final String AUTH_ALREADY_AUTHENTICATED = "503 already authenticated";
    public static final String AUTH_CANCELED = "501 Authentication cancelled";
    public static final String AUTH_SYNTAX_ERROR = "501 5.5.2 Syntax error in parameters or arguments";
    public static final String AUTH_UNRECOGNIZED_MECHANISM = "504 5.5.4 Unrecognized authentication type";
    public static final String AUTH_EXCHANGE_LINE_TOO_LONG = "500 5.5.6 Authentication Exchange line is too long";
    /**
     * @deprecated Use {@link #AUTH_SYNTAX_ERROR} or {@link #AUTH_UNRECOGNIZED_MECHANISM}.
     */
    @Deprecated
    public static final String SMTP_SYNTAX_ERROR = "500 syntax error";
    public static final String SMTP_SERVER_CONTINUATION = "334 "; /* with space !!! */
    public static final String XOAUTH2_ERROR_CHALLENGE = SMTP_SERVER_CONTINUATION
        + Base64.getEncoder().encodeToString("{\"status\":\"400\",\"schemes\":\"Bearer\"}".getBytes(StandardCharsets.UTF_8));
    public static final String OAUTHBEARER_ERROR_CHALLENGE = SMTP_SERVER_CONTINUATION
        + Base64.getEncoder().encodeToString("{\"status\":\"invalid_token\"}".getBytes(StandardCharsets.UTF_8));

    public enum AuthMechanism {
        PLAIN,
        LOGIN,
        XOAUTH2,
        OAUTHBEARER
    }

    public static final String SUPPORTED_AUTH_MECHANISM = getValuesWsSeparated();

    @Override
    public String checkState(SmtpState state) {
        if (!state.isGreeted()) {
            return "503 Send HELO/EHLO first";
        }
        if (state.isAuthenticated()) {
            return AUTH_ALREADY_AUTHENTICATED;
        }
        if (state.isMailTransactionActive()) {
            return "503 AUTH not permitted during mail transaction";
        }
        return null;
    }

    @Override
    public void execute(SmtpConnection conn, SmtpState state,
                        SmtpManager manager, String commandLine) throws IOException {
        String stateError = checkState(state);
        if (stateError != null) {
            conn.send(stateError);
            return;
        }

        //  AUTH mechanism [initial-response]
        final String[] commandParts = commandLine.split(" ", -1);

        if (commandParts.length < 2 || commandParts[1].isEmpty() || hasInvalidParameterShape(commandParts)) {
            conn.send(AUTH_SYNTAX_ERROR);
            return;
        }

        // Check auth mechanism
        final String authMechanismValue = commandParts[1];
        if (AuthMechanism.LOGIN.name().equalsIgnoreCase(authMechanismValue)) {
            authLogin(conn, state, manager, commandParts);
        } else if (AuthMechanism.PLAIN.name().equalsIgnoreCase(authMechanismValue)) {
            authPlain(conn, state, manager, commandParts);
        } else if (AuthMechanism.XOAUTH2.name().equalsIgnoreCase(authMechanismValue)) {
            authXOAuth2(conn, state, manager, commandParts);
        } else if (AuthMechanism.OAUTHBEARER.name().equalsIgnoreCase(authMechanismValue)) {
            authOAuthBearer(conn, state, manager, commandParts);
        } else {
            conn.send(AUTH_UNRECOGNIZED_MECHANISM + ". Only auth mechanisms " +
                Arrays.toString(AuthMechanism.values()) + " supported.");
        }
    }

    private void authPlain(SmtpConnection conn, SmtpState state, SmtpManager manager, String[] commandParts) throws IOException {
        String initialResponse = readInitialResponse(conn, commandParts, "");
        if (initialResponse == null) {
            return;
        }

        // RFC 4954 §4: undecodable base64 SHOULD be rejected with 501; malformed
        // SASL PLAIN payload (wrong part count, empty/blank authcid, CR/LF) with 535.
        final String decoded;
        try {
            decoded = EncodingUtil.decodeBase64(initialResponse);
        } catch (IllegalArgumentException ex) {
            if (log.isDebugEnabled()) {
                log.debug("Expected base64 encoded SASL PLAIN message", ex);
            } else {
                log.warn("Invalid base64 in SASL PLAIN authentication response. Enable debug logging for details.");
            }
            conn.send(AUTH_SYNTAX_ERROR);
            return;
        }

        final SaslMessage saslMessage;
        try {
            // authorization-id\0authentication-id\0passwd
            saslMessage = SaslMessage.parse(decoded);
        } catch (IllegalArgumentException ex) {
            if (log.isDebugEnabled()) {
                log.debug("Invalid SASL PLAIN message payload", ex);
            } else {
                log.warn("Invalid SASL PLAIN authentication response. Enable debug logging for details.");
            }
            conn.send(AUTH_CREDENTIALS_INVALID);
            return;
        }
        if (saslMessage.getAuthcid().trim().isEmpty()) {
            conn.send(AUTH_CREDENTIALS_INVALID);
            return;
        }
        if (authenticate(manager.getUserManager(), saslMessage)) {
            AuthenticationState authenticationContext = new PlainAuthenticationState(saslMessage);
            state.setAuthenticationState(authenticationContext);
            conn.send(AUTH_SUCCEDED);
        } else {
            conn.send(AUTH_CREDENTIALS_INVALID);
        }
    }

    private void authLogin(SmtpConnection conn, SmtpState state, SmtpManager manager,
            String[] commandParts) throws IOException {
        // https://www.samlogic.net/articles/smtp-commands-reference-auth.htm
        // RFC 4954 §4: AUTH LOGIN supports an optional initial-response carrying the base64 username.
        String username = readInitialResponse(conn, commandParts, "VXNlcm5hbWU6"); // "Username:"
        if (username == null) {
            return;
        }

        final String plainUsername;
        try {
            plainUsername = EncodingUtil.decodeBase64(username);
        } catch (IllegalArgumentException ex) {
            // RFC 4954 §4: undecodable base64 SHOULD be rejected with 501.
            if (log.isDebugEnabled()) {
                log.debug("Expected base64 encoded user name for AUTH LOGIN", ex);
            } else {
                log.warn("Invalid base64 in AUTH LOGIN user name. Enable debug logging for details.");
            }
            conn.send(AUTH_SYNTAX_ERROR);
            return;
        }

        conn.send(SMTP_SERVER_CONTINUATION + "UGFzc3dvcmQ6"); // "Password:"
        String pwd = readContinuationResponse(conn);
        if (pwd == null) {
            return;
        }
        final String plainPwd;
        try {
            plainPwd = EncodingUtil.decodeBase64(pwd);
        } catch (IllegalArgumentException ex) {
            // RFC 4954 §4: undecodable base64 SHOULD be rejected with 501.
            if (log.isDebugEnabled()) {
                log.debug("Expected base64 encoded password for AUTH LOGIN", ex);
            } else {
                log.warn("Invalid base64 in AUTH LOGIN password. Enable debug logging for details.");
            }
            conn.send(AUTH_SYNTAX_ERROR);
            return;
        }
        if (plainUsername.trim().isEmpty() || containsLineBreak(plainUsername) || containsLineBreak(plainPwd)) {
            conn.send(AUTH_CREDENTIALS_INVALID);
            return;
        }
        if (manager.getUserManager().test(plainUsername, plainPwd)) {
            AuthenticationState authenticationContext = new LoginAuthenticationState(plainUsername, plainPwd);
            state.setAuthenticationState(authenticationContext);
            conn.send(AUTH_SUCCEDED);
        } else {
            conn.send(AUTH_CREDENTIALS_INVALID);
        }
    }

    private void authXOAuth2(SmtpConnection conn, SmtpState state, SmtpManager manager,
            String[] commandParts) throws IOException {
        String initialResponse = readInitialResponse(conn, commandParts, "");
        if (initialResponse == null) {
            return;
        }

        final String decoded;
        try {
            decoded = EncodingUtil.decodeBase64(initialResponse);
        } catch (IllegalArgumentException ex) {
            // RFC 4954 §4: undecodable base64 SHOULD be rejected with 501.
            if (log.isDebugEnabled()) {
                log.debug("Expected base64 encoded XOAUTH2 message", ex);
            } else {
                log.warn("Invalid base64 in XOAUTH2 authentication response. Enable debug logging for details.");
            }
            conn.send(AUTH_SYNTAX_ERROR);
            return;
        }

        final XOAuth2AuthenticationState authenticationContext;
        try {
            authenticationContext = new XOAuth2AuthenticationState(SaslXoauth2Message.parse(decoded));
        } catch (IllegalArgumentException ex) {
            if (log.isDebugEnabled()) {
                log.debug("Invalid XOAUTH2 message payload", ex);
            } else {
                log.warn("Invalid XOAUTH2 authentication response. Enable debug logging for details.");
            }
            failXOAuth2(conn);
            return;
        }
        if (authenticationContext.getUsername().trim().isEmpty()) {
            failXOAuth2(conn);
            return;
        }
        if (manager.getUserManager().test(authenticationContext.getUsername(),
            authenticationContext.getAccessToken())) {
            state.setAuthenticationState(authenticationContext);
            conn.send(AUTH_SUCCEDED);
        } else {
            failXOAuth2(conn);
        }
    }

    /**
     * Completes a failed XOAUTH2 exchange by sending the base64-encoded JSON error challenge,
     * reading the client's acknowledgement (typically an empty line), and replying with {@code 535}.
     */
    private void failXOAuth2(SmtpConnection conn) throws IOException {
        conn.send(XOAUTH2_ERROR_CHALLENGE);
        String clientAck = readContinuationResponse(conn);
        if (clientAck == null) {
            return;
        }
        conn.send(AUTH_CREDENTIALS_INVALID);
    }

    private void authOAuthBearer(SmtpConnection conn, SmtpState state, SmtpManager manager,
            String[] commandParts) throws IOException {
        String initialResponse = readInitialResponse(conn, commandParts, "");
        if (initialResponse == null) {
            return;
        }

        final String decoded;
        try {
            decoded = EncodingUtil.decodeBase64(initialResponse);
        } catch (IllegalArgumentException ex) {
            // RFC 4954 §4: undecodable base64 SHOULD be rejected with 501.
            if (log.isDebugEnabled()) {
                log.debug("Expected base64 encoded OAUTHBEARER message", ex);
            } else {
                log.warn("Invalid base64 in OAUTHBEARER authentication response. Enable debug logging for details.");
            }
            conn.send(AUTH_SYNTAX_ERROR);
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
            failOAuthBearer(conn);
            return;
        }

        if (oauthBearerMessage.getUsername() == null || oauthBearerMessage.getUsername().trim().isEmpty()) {
            failOAuthBearer(conn);
            return;
        }

        if (manager.getUserManager().test(oauthBearerMessage.getUsername(),
            oauthBearerMessage.getAccessToken())) {
            state.setAuthenticationState(new OAuthBearerAuthenticationState(oauthBearerMessage));
            conn.send(AUTH_SUCCEDED);
        } else {
            failOAuthBearer(conn);
        }
    }

    /**
     * Completes a failed OAUTHBEARER exchange per RFC 7628 §3.2.2 and §3.2.3 by sending the
     * base64-encoded JSON error challenge, awaiting the client's dummy {@code %x01} ({@code AQ==})
     * completion response, and replying with {@code 535}.
     */
    private void failOAuthBearer(SmtpConnection conn) throws IOException {
        conn.send(OAUTHBEARER_ERROR_CHALLENGE);
        String clientAck = readContinuationResponse(conn);
        if (clientAck == null) {
            return;
        }
        try {
            EncodingUtil.decodeBase64(clientAck);
        } catch (IllegalArgumentException ex) {
            // RFC 4954 §4: undecodable base64 SHOULD be rejected with 501.
            if (log.isDebugEnabled()) {
                log.debug("Expected base64 encoded OAUTHBEARER error acknowledgement", ex);
            } else {
                log.warn("Invalid base64 in OAUTHBEARER error acknowledgement. Enable debug logging for details.");
            }
            conn.send(AUTH_SYNTAX_ERROR);
            return;
        }
        conn.send(AUTH_CREDENTIALS_INVALID);
    }

    private String readInitialResponse(SmtpConnection conn, String[] commandParts, String challenge) throws IOException {
        if (commandParts.length == 2) {
            conn.send(SMTP_SERVER_CONTINUATION + challenge);
            return readContinuationResponse(conn);
        }
        return "=".equals(commandParts[2]) ? "" : commandParts[2];
    }

    private static boolean hasInvalidParameterShape(String[] commandParts) {
        return commandParts.length > 3 || (commandParts.length == 3 && commandParts[2].isEmpty());
    }

    private static boolean containsLineBreak(String value) {
        return value.indexOf('\r') >= 0 || value.indexOf('\n') >= 0;
    }

    /**
     * Reads a client continuation response line during a SASL exchange.
     * Closes the connection on EOF, rejects lines exceeding {@link SmtpHandler#LINE_LENGHT_LIMIT}
     * with {@code 500 5.5.6} (RFC 4954 §4.1), and replies {@code 501} if the client cancels
     * the exchange with {@code "*"} (RFC 4954 §4).
     *
     * @param conn the SMTP connection
     * @return the response line, or {@code null} if the exchange terminated (EOF, oversize, or cancel)
     * @throws IOException if reading fails
     */
    private String readContinuationResponse(SmtpConnection conn) throws IOException {
        String response = conn.readLine();
        if (response == null) {
            conn.quit();
            return null;
        }
        if (response.length() > SmtpHandler.LINE_LENGHT_LIMIT) {
            conn.send(AUTH_EXCHANGE_LINE_TOO_LONG);
            return null;
        }
        if ("*".equals(response)) {
            conn.send(AUTH_CANCELED);
            return null;
        }
        return response;
    }

    private boolean authenticate(UserManager userManager, SaslMessage saslMessage) {
        if (!userManager.test(saslMessage.getAuthcid(), saslMessage.getPasswd())) {
            return false;
        }
        String authzid = saslMessage.getAuthzid();
        if (authzid == null || authzid.isEmpty() || !userManager.isAuthRequired()) {
            return true;
        }
        if (authzid.equalsIgnoreCase(saslMessage.getAuthcid())) {
            return true;
        }
        GreenMailUser user = userManager.getUser(saslMessage.getAuthcid());
        return user != null
            && (authzid.equalsIgnoreCase(user.getLogin()) || authzid.equalsIgnoreCase(user.getEmail()));
    }

    private static String getValuesWsSeparated() {
        StringBuilder buf = new StringBuilder();
        for (AuthMechanism mechanism : AuthMechanism.values()) {
            if (buf.length() > 0) {
                buf.append(' ');
            }
            buf.append(mechanism);
        }
        return buf.toString();
    }
}
