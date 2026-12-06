/*
 * Copyright (c) 2014 Wael Chatila / Icegreen Technologies. All Rights Reserved.
 * This software is released under the Apache license 2.0
 * This file has been used and modified.
 * Original file can be found on http://foedus.sourceforge.net
 */
package com.icegreen.greenmail.smtp.commands;

import com.icegreen.greenmail.smtp.SmtpConnection;
import com.icegreen.greenmail.smtp.SmtpManager;
import com.icegreen.greenmail.smtp.SmtpState;
import com.icegreen.greenmail.smtp.auth.AuthenticationState;
import com.icegreen.greenmail.smtp.auth.LoginAuthenticationState;
import com.icegreen.greenmail.smtp.auth.PlainAuthenticationState;
import com.icegreen.greenmail.smtp.auth.XOAuth2AuthenticationState;
import com.icegreen.greenmail.user.UserManager;
import com.icegreen.greenmail.util.EncodingUtil;
import com.icegreen.greenmail.util.SaslMessage;
import com.icegreen.greenmail.util.SaslXoauth2Message;

import java.io.IOException;
import java.util.Arrays;

/**
 * AUTH command.
 * <p>
 * <pre>
 * Supported: PLAIN, LOGIN
 * AUTH mechanism [initial-response]
 * or
 * AUTH LOGIN [initial-response]
 * </pre>
 * <a href="https://tools.ietf.org/html/rfc4954">RFC4954</a>
 * <a href="https://tools.ietf.org/html/rfc2554">RFC2554</a>
 * <a href="http://www.iana.org/assignments/sasl-mechanisms/sasl-mechanisms.xhtml">SASL mechanisms</a>
 * <a href="https://datatracker.ietf.org/doc/draft-murchison-sasl-login/">SASL LOGIN</a>
 */
public class AuthCommand extends SmtpCommand {
    public static final String AUTH_SUCCEDED = "235 2.7.0  Authentication Succeeded";
    public static final String AUTH_CREDENTIALS_INVALID = "535 5.7.8  Authentication credentials invalid";
    public static final String AUTH_ALREADY_AUTHENTICATED = "503 already authenticated";
    public static final String AUTH_CANCELED = "501 Authentication cancelled";
    public static final String SMTP_SYNTAX_ERROR = "500 syntax error";
    public static final String SMTP_SERVER_CONTINUATION = "334 "; /* with space !!! */

    public enum AuthMechanism {
        PLAIN,
        LOGIN,
        XOAUTH2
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
        final String[] commandParts = commandLine.split(" ");

        if (commandParts.length < 2) {
            conn.send(SMTP_SYNTAX_ERROR + " : expected mechanism but received <" + commandLine + ">");
            return;
        }

        // Check auth mechanism
        final String authMechanismValue = commandParts[1];
        if (AuthMechanism.LOGIN.name().equalsIgnoreCase(authMechanismValue)) {
            authLogin(conn, state, manager, commandLine, commandParts, authMechanismValue);
        } else if (AuthMechanism.PLAIN.name().equalsIgnoreCase(authMechanismValue)) {
            authPlain(conn, state, manager, commandParts);
        } else if (AuthMechanism.XOAUTH2.name().equalsIgnoreCase(authMechanismValue)) {
          authXOAuth2(conn, state, manager, commandParts);
        } else {
            conn.send(SMTP_SYNTAX_ERROR + " : Unsupported auth mechanism " + authMechanismValue +
                ". Only auth mechanism <" + Arrays.toString(AuthMechanism.values()) + "> supported.");
        }
    }

    private void authPlain(SmtpConnection conn, SmtpState state, SmtpManager manager, String[] commandParts) throws IOException {
        // Continuation?
        String initialResponse;
        if (commandParts.length == 2) {
            conn.send(SMTP_SERVER_CONTINUATION);
            initialResponse = readContinuationResponse(conn);
            if (initialResponse == null) {
                return;
            }
        } else {
            initialResponse = commandParts[2];
        }

        // decodeBase64 and SaslMessage.parse reject malformed input (invalid base64,
        // wrong part count, CR/LF in the decoded fields) with an IllegalArgumentException.
        // Fail the attempt with 535 instead of letting that escape and close the connection.
        final SaslMessage saslMessage;
        try {
            saslMessage = parseInitialResponse(initialResponse);
        } catch (IllegalArgumentException ex) {
            if(log.isDebugEnabled()) {
                log.debug("Expected base64 encoded SASL PLAIN message", ex);
            }
            log.warn("Invalid SASL PLAIN authentication response. Enable debug logging for details.");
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

    private void authLogin(SmtpConnection conn, SmtpState state, SmtpManager manager, String commandLine,
            String[] commandParts, String authMechanismValue) throws IOException {
        // https://www.samlogic.net/articles/smtp-commands-reference-auth.htm
        if (commandParts.length != 2) {
            conn.send(SMTP_SYNTAX_ERROR + " : Unsupported auth mechanism " + authMechanismValue +
                " with unexpected values. Line is: <" + commandLine + ">");
        } else {
            conn.send(SMTP_SERVER_CONTINUATION + "VXNlcm5hbWU6"); // "Username:"
            String username = readContinuationResponse(conn);
            if (username == null) {
                return;
            }
            conn.send(SMTP_SERVER_CONTINUATION + "UGFzc3dvcmQ6"); // "Password:"
            String pwd = readContinuationResponse(conn);
            if (pwd == null) {
                return;
            }
            try {
                String plainUsername = EncodingUtil.decodeBase64(username);
                String plainPwd = EncodingUtil.decodeBase64(pwd);
                if (manager.getUserManager().test(plainUsername, plainPwd)) {
                    AuthenticationState authenticationContext = new LoginAuthenticationState(plainUsername, plainPwd);
                    state.setAuthenticationState(authenticationContext);
                    conn.send(AUTH_SUCCEDED);
                } else {
                    conn.send(AUTH_CREDENTIALS_INVALID);
                }
            } catch (IllegalArgumentException ex) {
                // Not valid base64: fail the attempt with 535 instead of closing the connection.
                if(log.isDebugEnabled()) {
                    log.debug("Expected base64 encoded user name and password for AUTH LOGIN", ex);
                }
                log.warn("Invalid AUTH LOGIN authentication response. Enable debug logging for details.");
                conn.send(AUTH_CREDENTIALS_INVALID);
            }
        }
    }

    private void authXOAuth2(SmtpConnection conn, SmtpState state, SmtpManager manager, String[] commandParts) {
        if (commandParts.length != 3) {
            conn.send(SMTP_SYNTAX_ERROR +
                " : Unsupported auth mechanism with unexpected values. Line is: <" + Arrays.toString(commandParts) + ">");
        } else {
            try {
                XOAuth2AuthenticationState authenticationContext = new XOAuth2AuthenticationState(
                    SaslXoauth2Message.parseBase64Encoded(commandParts[2]));

                if (manager.getUserManager().test(authenticationContext.getUsername(),
                    authenticationContext.getAccessToken())) {
                    state.setAuthenticationState(authenticationContext);
                    conn.send(AUTH_SUCCEDED);
                } else {
                    conn.send(AUTH_CREDENTIALS_INVALID);
                }
            } catch (IllegalArgumentException ex) {
                // Not valid base64 or malformed XOAUTH2 message: fail the attempt with
                // 535 instead of closing the connection.
                if(log.isDebugEnabled()) {
                    log.debug("Expected base64 encoded XOAUTH2 message", ex);
                }
                log.warn("Invalid XOAUTH2 authentication response. Enable debug logging for details.");
                conn.send(AUTH_CREDENTIALS_INVALID);
            }
        }
    }

    /**
     * Reads a client continuation response line during a SASL exchange.
     * Closes the connection on EOF and replies {@code 501} if the client cancels
     * the exchange with {@code "*"} (RFC 4954 §4).
     *
     * @param conn the SMTP connection
     * @return the response line, or {@code null} if the exchange terminated (EOF or cancel)
     * @throws IOException if reading fails
     */
    private String readContinuationResponse(SmtpConnection conn) throws IOException {
        String response = conn.readLine();
        if (response == null) {
            conn.quit();
            return null;
        }
        if ("*".equals(response)) {
            conn.send(AUTH_CANCELED);
            return null;
        }
        return response;
    }

    private boolean authenticate(UserManager userManager, SaslMessage saslMessage) {
        return userManager.test(saslMessage.getAuthcid(), saslMessage.getPasswd());
    }

    private SaslMessage parseInitialResponse(String initialResponse) {
        String value = EncodingUtil.decodeBase64(initialResponse);
        // authorization-id\0authentication-id\0passwd
        return SaslMessage.parse(value);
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
