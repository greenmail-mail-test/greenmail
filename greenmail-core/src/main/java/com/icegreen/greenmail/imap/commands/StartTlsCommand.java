/*
 * Copyright (c) 2014 Wael Chatila / Icegreen Technologies. All Rights Reserved.
 * This software is released under the Apache license 2.0
 */
package com.icegreen.greenmail.imap.commands;

import com.icegreen.greenmail.imap.ImapHandler;
import com.icegreen.greenmail.imap.ImapRequestLineReader;
import com.icegreen.greenmail.imap.ImapResponse;
import com.icegreen.greenmail.imap.ImapSession;
import com.icegreen.greenmail.imap.ProtocolException;

import javax.net.ssl.SSLException;
import java.io.EOFException;
import java.io.IOException;
import java.net.SocketException;
import java.net.SocketTimeoutException;

/**
 * STARTTLS command.
 * <p>
 * <a href="https://www.rfc-editor.org/rfc/rfc3501#section-6.2.1">RFC 3501 §6.2.1</a>,
 * <a href="https://www.rfc-editor.org/rfc/rfc2595#section-3.1">RFC 2595 §3.1</a>
 */
class StartTlsCommand extends NonAuthenticatedStateCommand {
    public static final String NAME = "STARTTLS";

    StartTlsCommand() {
        super(NAME, null);
    }

    @Override
    protected void doProcess(ImapRequestLineReader request,
                             ImapResponse response,
                             ImapSession session)
            throws ProtocolException {
        // Leaves '\n' buffered in ImapRequestLineReader so ImapRequestHandler.consumeLine()
        // does not read from the pre-TLS stream after upgradeConnectionToSsl().
        parser.endLine(request);

        ImapHandler handler = session.getHandler();
        if (handler == null) {
            response.commandError("STARTTLS not available");
            return;
        }
        if (handler.isSecure()) {
            response.commandError("TLS already active");
            return;
        }
        if (!handler.isStartTlsEnabled()) {
            response.commandError("STARTTLS not available");
            return;
        }
        // RFC 3501 §6.2.1: clients MUST NOT send any more commands until receiving tagged OK.
        // Reject pipelined plaintext bytes before TLS upgrade to prevent command injection / desync.
        if (request.hasBufferedInput()) {
            String message = "Pipelining after STARTTLS is not allowed";
            response.commandError(message);
            session.closeConnection(message);
            return;
        }

        response.taggedResponse("OK BEGIN STARTTLS");
        if (response.checkError()) {
            session.closeConnection();
            return;
        }
        try {
            handler.upgradeConnectionToSsl();
            session.resetState();
        } catch (SSLException | EOFException | SocketTimeoutException | SocketException e) {
            if (!handler.isQuitting()) {
                log.debug("TLS handshake failed for IMAP STARTTLS connection", e);
            }
            session.closeConnection();
        } catch (IOException e) {
            if (!handler.isQuitting()) {
                log.warn("Failed to upgrade IMAP connection to STARTTLS", e);
            }
            session.closeConnection();
        }
    }
}
