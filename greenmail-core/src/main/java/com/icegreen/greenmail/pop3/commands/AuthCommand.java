/*
 * Copyright (c) 2014 Wael Chatila / Icegreen Technologies. All Rights Reserved.
 * This software is released under the Apache license 2.0
 * This file has been used and modified.
 * Original file can be found on http://foedus.sourceforge.net
 */
package com.icegreen.greenmail.pop3.commands;

import com.icegreen.greenmail.pop3.MaildropLockedException;
import com.icegreen.greenmail.pop3.Pop3Connection;
import com.icegreen.greenmail.pop3.Pop3State;
import com.icegreen.greenmail.store.FolderException;
import com.icegreen.greenmail.user.GreenMailUser;
import com.icegreen.greenmail.user.UserException;
import com.icegreen.greenmail.util.EncodingUtil;
import com.icegreen.greenmail.util.SaslMessage;
import com.icegreen.greenmail.util.SaslXoauth2Message;

import java.io.IOException;
import java.util.Arrays;

/**
 * <a href="https://www.rfc-editor.org/rfc/rfc5034">AUTH</a> command for POP3 (RFC 5034).
 * SASL: PLAIN XOAUTH2
 * <p>
 * AUTH mechanism [initial-response]
 * <ul>
 *     <li>mechanism PLAIN: See <a href="https://www.rfc-editor.org/rfc/rfc4616">RFC 4616</a></li>
 *     <li>mechanism XOAUTH2: See <a href="https://learn.microsoft.com/en-us/exchange/client-developer/legacy-protocols/how-to-authenticate-an-imap-pop-smtp-application-by-using-oauth#pop-protocol-exchange">POP3 XOAUTH2</a></li>
 * </ul>
 */
public class AuthCommand
        extends Pop3Command {

    public static final String CONTINUATION = "+ ";
    static final int MAX_CONTINUATION_LINE_LENGTH = 12288;

    @Override
    public boolean isValidForState(Pop3State state) {
        return !state.isAuthenticated();
    }

    public enum Pop3SaslAuthMechanism {
        PLAIN,
        XOAUTH2;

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
    public void execute(Pop3Connection conn, Pop3State state, String cmd) {
        if (state.isAuthenticated()) {
            conn.println("-ERR Already authenticated");
            return;
        }
        state.setUser(null);

        String[] args = cmd.split(" ", -1);
        if (args.length < 2 || args[1].isEmpty()) {
            conn.println("-ERR Required syntax: AUTH mechanism [initial-response]");
            return;
        }

        String mechanism = args[1];
        if (Pop3SaslAuthMechanism.PLAIN.name().equalsIgnoreCase(mechanism)) {
            authPlain(conn, state, args);
        } else if (Pop3SaslAuthMechanism.XOAUTH2.name().equalsIgnoreCase(mechanism)) {
            authXoauth2(conn, state, args);
        } else {
            conn.println("-ERR Required syntax: AUTH mechanism <" + stripLineBreaks(mechanism) +
                "> not supported, expected one of " + Arrays.toString(Pop3SaslAuthMechanism.values()));
        }
    }

    private void authPlain(Pop3Connection conn, Pop3State state, String[] args) {
        // https://www.rfc-editor.org/rfc/rfc4616
        String initialResponse = readInitialResponse(conn, args, "PLAIN");
        if (null == initialResponse) {
            return;
        }

        // authorization-id\0authentication-id\0passwd
        final SaslMessage saslMessage;
        try {
            saslMessage = SaslMessage.parse(EncodingUtil.decodeBase64(initialResponse));
        } catch (IllegalArgumentException ex) { // Invalid Base64 or malformed SASL PLAIN
            if (log.isDebugEnabled()) {
                log.debug("Expected base64 encoded SASL PLAIN message", ex);
            }
            log.warn("Invalid SASL PLAIN authentication response. Enable debug logging for details.");
            conn.println("-ERR Authentication failed, expected base64 encoding : " + ex.getMessage());
            return;
        }

        if (saslMessage.getAuthcid().trim().isEmpty()) {
            conn.println("-ERR Authentication failed: empty username");
            return;
        }

        authenticateUser(conn, state, saslMessage.getAuthcid(), saslMessage.getPasswd(), saslMessage.getAuthzid());
    }

    private void authXoauth2(Pop3Connection conn, Pop3State state, String[] args) {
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
            }
            log.warn("Invalid base64 in XOAUTH2 authentication response. Enable debug logging for details.");
            conn.println("-ERR Authentication failed, expected base64 encoding : " + ex.getMessage());
            return;
        }

        final SaslXoauth2Message xoauth2Message;
        try {
            xoauth2Message = SaslXoauth2Message.parse(decoded);
        } catch (IllegalArgumentException ex) {
            if (log.isDebugEnabled()) {
                log.debug("Invalid XOAUTH2 message payload", ex);
            }
            log.warn("Invalid XOAUTH2 authentication response. Enable debug logging for details.");
            conn.println("-ERR Authentication failed, expected XOAUTH2 format : " + ex.getMessage());
            return;
        }

        if (xoauth2Message.getUsername().trim().isEmpty()) {
            conn.println("-ERR Authentication failed: empty username");
            return;
        }

        authenticateUser(conn, state, xoauth2Message.getUsername(), xoauth2Message.getAccessToken(), null);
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
    private String readInitialResponse(Pop3Connection conn, String[] args, String mechanism) {
        if (args.length == 2) {
            conn.println(CONTINUATION);
            return readContinuationResponse(conn);
        } else if (args.length == 3 && !args[2].isEmpty()) {
            return "=".equals(args[2]) ? "" : args[2];
        } else {
            conn.println("-ERR Invalid syntax, expected initial-response : AUTH " + mechanism + " [initial-response]");
            return null;
        }
    }

    private String readContinuationResponse(Pop3Connection conn) {
        final String line;
        try {
            line = conn.readLine(MAX_CONTINUATION_LINE_LENGTH);
        } catch (IOException e) {
            conn.quit();
            return null;
        }
        if (line == null) {
            conn.quit();
            return null;
        }
        if (line.length() > MAX_CONTINUATION_LINE_LENGTH) {
            conn.println("-ERR Authentication response too long");
            return null;
        }
        if ("*".equals(line)) {
            conn.println("-ERR Authentication cancelled");
            return null;
        }
        return line;
    }

    private void authenticateUser(Pop3Connection conn, Pop3State state, String username, String credentials,
                                  String authzid) {
        GreenMailUser user;
        try {
            user = state.isAuthRequired()
                ? state.getUser(username)
                : state.findOrCreateUser(username);
        } catch (UserException e) {
            log.error("Can not get user <{}>", username, e);
            conn.println("-ERR Authentication failed: " + e.getMessage() /* GreenMail is just a test server */);
            return;
        }

        if (authzid != null && !authzid.isEmpty() && state.isAuthRequired()
            && !authzid.equalsIgnoreCase(username)
            && !authzid.equalsIgnoreCase(user.getLogin())
            && !authzid.equalsIgnoreCase(user.getEmail())) {
            conn.println("-ERR Authentication failed: authorization identity mismatch");
            return;
        }

        state.setUser(user);
        try {
            state.authenticate(credentials);
            conn.println("+OK");
        } catch (UserException e) {
            state.setUser(null);
            log.error("Can not authenticate using user <{}>", user.getLogin(), e);
            conn.println("-ERR Authentication failed: " + e.getMessage());
        } catch (MaildropLockedException e) {
            state.setUser(null);
            conn.println("-ERR [IN-USE] " + e.getMessage());
        } catch (FolderException e) {
            state.setUser(null);
            log.error("Can not authenticate using user {}, internal error", user, e);
            conn.println("-ERR Authentication failed, internal error: " + e.getMessage());
        }
    }

    private static String stripLineBreaks(String value) {
        if (value == null || (value.indexOf('\r') < 0 && value.indexOf('\n') < 0)) {
            return value;
        }
        return value.replace("\r", "").replace("\n", "");
    }
}
