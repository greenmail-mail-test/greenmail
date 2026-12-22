/*
 * Copyright (c) 2014 Wael Chatila / Icegreen Technologies. All Rights Reserved.
 * This software is released under the Apache license 2.0
 */
package com.icegreen.greenmail.imap.commands;

import com.icegreen.greenmail.imap.ImapRequestLineReader;
import com.icegreen.greenmail.imap.ImapResponse;
import com.icegreen.greenmail.imap.ImapSession;
import com.icegreen.greenmail.imap.ProtocolException;

import java.io.IOException;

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

        if (session.getHandler().isSecure()) {
            response.commandError("TLS already active");
            return;
        }
        if (!session.getHandler().isStartTlsEnabled()) {
            response.commandError("STARTTLS not available");
            return;
        }

        response.taggedResponse("OK BEGIN STARTTLS");
        try {
            session.getHandler().upgradeConnectionToSsl();
            session.resetState();
        } catch (IOException e) {
            if (!session.getHandler().isQuitting()) {
                log.warn("Failed to upgrade IMAP connection to STARTTLS", e);
            }
            session.closeConnection();
        }
    }
}
