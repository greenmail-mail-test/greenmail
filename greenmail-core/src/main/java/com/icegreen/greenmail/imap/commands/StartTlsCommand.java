/*
 * Copyright (c) 2014 Wael Chatila / Icegreen Technologies. All Rights Reserved.
 * This software is released under the Apache license 2.0
 */
package com.icegreen.greenmail.imap.commands;

import com.icegreen.greenmail.imap.ImapRequestLineReader;
import com.icegreen.greenmail.imap.ImapResponse;
import com.icegreen.greenmail.imap.ImapSession;
import com.icegreen.greenmail.imap.ProtocolException;
import com.icegreen.greenmail.store.FolderException;

import java.io.IOException;

/**
 * STARTTLS command.
 * <p>
 * <a href="https://tools.ietf.org/html/rfc2595">RFC2595</a>
 */
class StartTlsCommand extends CommandTemplate {
    public static final String NAME = "STARTTLS";

    StartTlsCommand() {
        super(NAME, null);
    }

    @Override
    protected void doProcess(ImapRequestLineReader request,
                             ImapResponse response,
                             ImapSession session)
            throws ProtocolException, FolderException {
        parser.endLine(request);

        if (session.getHandler().isSecure()) {
            response.badResponse("TLS already active");
            return;
        }
        if (!session.getHandler().getServerSetup().isStartTlsEnabled()) {
            response.badResponse("STARTTLS not available");
            return;
        }

        response.taggedResponse("OK BEGIN STARTTLS");
        try {
            session.getHandler().upgradeConnectionToSsl();
            session.resetState();
        } catch (IOException e) {
            throw new ProtocolException("Failed to upgrade to STARTTLS", e);
        }
    }
}
