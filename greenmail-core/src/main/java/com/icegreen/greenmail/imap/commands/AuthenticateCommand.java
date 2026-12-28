/*
 * Copyright (c) 2014 Wael Chatila / Icegreen Technologies. All Rights Reserved.
 * This software is released under the Apache license 2.0
 * This file has been modified by the copyright holder.
 * Original file can be found at http://james.apache.org
 */
package com.icegreen.greenmail.imap.commands;

import com.icegreen.greenmail.imap.ImapRequestLineReader;
import com.icegreen.greenmail.imap.ImapResponse;
import com.icegreen.greenmail.imap.ImapSession;
import com.icegreen.greenmail.imap.ProtocolException;
import com.icegreen.greenmail.user.GreenMailUser;
import com.icegreen.greenmail.user.UserManager;
import com.icegreen.greenmail.util.SaslXoauth2Message;

/**
 * Handles processing for the AUTHENTICATE imap command.
 * <a href="https://datatracker.ietf.org/doc/html/rfc3501#section-6.2.2">RFC 3501 / Section 6.2.2</a>
 * <a href="https://datatracker.ietf.org/doc/html/rfc4959">RFC 4959</a>
 * <p>
 * Syntax RFC 4959:
 * <code>
 * authenticate  = "AUTHENTICATE" SP auth-type [SP (base64 / "=")]
 * *(CRLF base64)
 * ;;redefine AUTHENTICATE from [RFC3501]
 * </code>
 *
 * @author Darrell DeBoer <darrell@apache.org>
 */
class AuthenticateCommand extends NonAuthenticatedStateCommand {
    public static final String NAME = "AUTHENTICATE";
    public static final String ARGS = "<auth_type> [base64 | =] *(CRLF base64)";
    public static final String CAPABILITY = "SASL-IR" + SP + "AUTH=XOAUTH2";
    static final int MAX_CONTINUATION_LINE_LENGTH = 12288;

    AuthenticateCommand() {
        super(NAME, ARGS);
    }

    /**
     * @see CommandTemplate#doProcess
     */
    @Override
    protected void doProcess(ImapRequestLineReader request,
                             ImapResponse response,
                             ImapSession session) throws ProtocolException {
        // RFC 3501 §9: auth-type = atom (quoted strings and literals are not permitted).
        String authType = parser.atom(request);
        // RFC 4959 §4: validate the optional SASL-IR initial-response and EOL before
        // dispatching on authType so syntactically malformed commands always return BAD.
        String initialResponse = readOptionalInitialResponse(request);

        if ("XOAUTH2".equalsIgnoreCase(authType)) {
            String base64 = initialResponse;
            if (base64 == null) {
                base64 = readContinuationChallengeResponse(request, response, session);
                if (base64 == null) {
                    return;
                }
            }
            authenticateXoauth2(base64, response, session);
        } else {
            response.commandFailed(this, "Unsupported authentication mechanism");
        }
    }

    /**
     * Authenticates a decoded XOAUTH2 SASL response.
     * <p>
     * On invalid XOAUTH2 payloads or rejected credentials, this replies directly with a tagged
     * {@code NO} (matching Exchange Online IMAP XOAUTH2 semantics and avoiding Eclipse Angus Mail
     * {@code IMAPProtocol.authoauth2()} resending credentials in response to a {@code + <json>}
     * error continuation).
     */
    private void authenticateXoauth2(String base64, ImapResponse response, ImapSession session) {
        // The decoder rejects malformed payloads (invalid UTF-8, wrong part count,
        // CR/LF in decoded fields) with an IllegalArgumentException, so fail the attempt
        // with a tagged NO instead of letting that escape and tear down the connection.
        final SaslXoauth2Message xoauth2Message;
        try {
            xoauth2Message = SaslXoauth2Message.parseBase64Encoded(base64);
        } catch (IllegalArgumentException ex) {
            if (log.isDebugEnabled()) {
                log.debug("Invalid XOAUTH2 authentication response", ex);
            } else {
                log.warn("Invalid XOAUTH2 authentication response. Enable debug logging for details.");
            }
            response.commandFailed(this, "Invalid XOAUTH2 authentication string");
            return;
        }

        UserManager userManager = session.getUserManager();
        if (userManager == null) {
            response.commandFailed(this, "Authentication service unavailable");
            return;
        }

        String username = xoauth2Message.getUsername();
        if (username.trim().isEmpty()) {
            response.commandFailed(this, "Invalid login/password for user id " + username);
            return;
        }

        if (userManager.test(username, xoauth2Message.getAccessToken())) {
            GreenMailUser user = userManager.getUser(username);
            if (user == null && !userManager.isAuthRequired()) {
                user = userManager.getUserByEmail(username);
            }
            if (user == null) {
                response.commandFailed(this, "Invalid login/password for user id " + username);
                return;
            }
            session.setAuthenticated(user);
            response.commandComplete(this);
        } else {
            response.commandFailed(this, "Invalid login/password for user id " + username);
        }
    }

    /**
     * Parses an optional RFC 4959 SASL-IR initial-response ({@code [SP (base64 / "=")]})
     * and validates end-of-line (leaving {@code '\n'} unconsumed).
     *
     * @return {@code null} when no initial-response is present, {@code ""} for {@code "="},
     *         or the validated base64 initial-response token
     */
    private String readOptionalInitialResponse(ImapRequestLineReader request) throws ProtocolException {
        char next = request.nextChar();
        if (next != ' ') {
            parser.endLine(request);
            return null;
        }

        request.consume(); // consume the single SP before initial-response
        next = request.nextChar();
        if (next == ' ') {
            throw new ProtocolException("Unexpected space before SASL initial response.");
        }
        if (next == '\r' || next == '\n') {
            throw new ProtocolException("Missing SASL initial response after space.");
        }

        StringBuilder sb = new StringBuilder();
        while (next != ' ' && next != '\r' && next != '\n') {
            if (sb.length() >= MAX_CONTINUATION_LINE_LENGTH) {
                throw new ProtocolException("SASL initial response exceeds maximum length of "
                    + MAX_CONTINUATION_LINE_LENGTH + " characters.");
            }
            sb.append(next);
            request.consume();
            next = request.nextChar();
        }
        parser.endLine(request);

        String token = sb.toString();
        if ("=".equals(token)) {
            return "";
        }
        if (!isValidBase64(token)) {
            throw new ProtocolException("Invalid base64 encoding in SASL initial response.");
        }
        return token;
    }

    /**
     * Sends an empty {@code "+ \r\n"} continuation challenge and reads the client's
     * continuation response line (RFC 3501 §6.2.2).
     *
     * @return the validated base64 continuation line, or {@code null} if cancelled or closed
     */
    private String readContinuationChallengeResponse(ImapRequestLineReader request,
                                                     ImapResponse response,
                                                     ImapSession session) throws ProtocolException {
        request.consume(); // consume '\n' so the next read starts at the continuation line
        response.continuationResponse();
        if (response.checkError()) {
            session.closeConnection();
            return null;
        }

        String continuationLine = readContinuationLine(request);
        if ("*".equals(continuationLine)) {
            response.commandError("Authentication cancelled.");
            return null;
        }
        if (!isValidBase64(continuationLine)) {
            throw new ProtocolException("Invalid base64 encoding in SASL continuation response.");
        }
        return continuationLine;
    }

    private String readContinuationLine(ImapRequestLineReader request) throws ProtocolException {
        StringBuilder sb = new StringBuilder();
        char next = request.nextChar();
        while (next != '\r' && next != '\n') {
            if (sb.length() >= MAX_CONTINUATION_LINE_LENGTH) {
                throw new ProtocolException("SASL continuation line exceeds maximum length of "
                    + MAX_CONTINUATION_LINE_LENGTH + " characters.");
            }
            sb.append(next);
            request.consume();
            next = request.nextChar();
        }
        parser.endLine(request);
        return sb.toString();
    }

    /**
     * Validates RFC 3501 §9 {@code base64 = *(4base64-char) [base64-terminal]}.
     */
    private static boolean isValidBase64(String value) {
        int len = value.length();
        if (len == 0) {
            return true;
        }
        if (len % 4 != 0) {
            return false;
        }
        int padStart = len;
        if (value.charAt(len - 1) == '=') {
            padStart = len - 1;
            if (value.charAt(len - 2) == '=') {
                padStart = len - 2;
            }
        }
        for (int i = 0; i < padStart; i++) {
            if (!isBase64Char(value.charAt(i))) {
                return false;
            }
        }
        return true;
    }

    private static boolean isBase64Char(char c) {
        return (c >= 'A' && c <= 'Z')
            || (c >= 'a' && c <= 'z')
            || (c >= '0' && c <= '9')
            || c == '+'
            || c == '/';
    }
}

/*
6.2.1.  AUTHENTICATE Command

   Arguments:  authentication mechanism name

   Responses:  continuation data can be requested

   Result:     OK - authenticate completed, now in authenticated state
               NO - authenticate failure: unsupported authentication
                    mechanism, credentials rejected
              BAD - command unknown or arguments invalid,
                    authentication exchange canceled

      The AUTHENTICATE command indicates an authentication mechanism,
      such as described in [IMAP-AUTH], to the server.  If the server
      supports the requested authentication mechanism, it performs an
      authentication protocol exchange to authenticate and identify the
      client.  It MAY also negotiate an OPTIONAL protection mechanism
      for subsequent protocol interactions.  If the requested
      authentication mechanism is not supported, the server SHOULD
      reject the AUTHENTICATE command by sending a tagged NO response.

      The authentication protocol exchange consists of a series of
      server challenges and client answers that are specific to the
      authentication mechanism.  A server challenge consists of a
      command continuation request response with the "+" token followed
      by a BASE64 encoded string.  The client answer consists of a line
      consisting of a BASE64 encoded string.  If the client wishes to
      cancel an authentication exchange, it issues a line with a single
      "*".  If the server receives such an answer, it MUST reject the
      AUTHENTICATE command by sending a tagged BAD response.

      A protection mechanism provides integrity and privacy protection
      to the connection.  If a protection mechanism is negotiated, it is
      applied to all subsequent data sent over the connection.  The
      protection mechanism takes effect immediately following the CRLF
      that concludes the authentication exchange for the client, and the
      CRLF of the tagged OK response for the server.  Once the
      protection mechanism is in effect, the stream of command and
      response octets is processed into buffers of ciphertext.  Each
      buffer is transferred over the connection as a stream of octets
      prepended with a four octet field in network byte order that
      represents the length of the following data.  The maximum
      ciphertext buffer length is defined by the protection mechanism.

      Authentication mechanisms are OPTIONAL.  Protection mechanisms are
      also OPTIONAL; an authentication mechanism MAY be implemented
      without any protection mechanism.  If an AUTHENTICATE command
      fails with a NO response, the client MAY try another
      authentication mechanism by issuing another AUTHENTICATE command,
      or MAY attempt to authenticate by using the LOGIN command.  In
      other words, the client MAY request authentication types in
      decreasing order of preference, with the LOGIN command as a last
      resort.

   Example:    S: * OK KerberosV4 IMAP4rev1 Server
               C: A001 AUTHENTICATE KERBEROS_V4
               S: + AmFYig==
               C: BAcAQU5EUkVXLkNNVS5FRFUAOCAsho84kLN3/IJmrMG+25a4DT
                  +nZImJjnTNHJUtxAA+o0KPKfHEcAFs9a3CL5Oebe/ydHJUwYFd
                  WwuQ1MWiy6IesKvjL5rL9WjXUb9MwT9bpObYLGOKi1Qh
               S: + or//EoAADZI=
               C: DiAF5A4gA+oOIALuBkAAmw==
               S: A001 OK Kerberos V4 authentication successful

      Note: the line breaks in the first client answer are for editorial
      clarity and are not in real authenticators.
*/
