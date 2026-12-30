/*
 * Copyright (c) 2014 Wael Chatila / Icegreen Technologies. All Rights Reserved.
 * This software is released under the Apache license 2.0
 * This file has been modified by the copyright holder.
 * Original file can be found at http://james.apache.org
 */
package com.icegreen.greenmail.imap.commands;

import com.icegreen.greenmail.imap.ImapSession;
import com.icegreen.greenmail.store.FolderException;
import com.icegreen.greenmail.store.MailFolder;

import java.util.Collection;

/**
 * Handles processing for the {@code LSUB} IMAP command (RFC 3501 §§6.3.9, 7.2.3).
 *
 * @author Darrell DeBoer <darrell@apache.org>
 */
class LsubCommand extends ListCommand {
    public static final String NAME = "LSUB";

    LsubCommand() {
        super(NAME);
    }

    @Override
    protected Collection<MailFolder> doList(ImapSession session, String searchPattern)
            throws FolderException {
        return getHost(session).listSubscribedMailboxes(session.getUser(), searchPattern);
    }
}
