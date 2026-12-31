/*
 * Copyright (c) 2014 Wael Chatila / Icegreen Technologies. All Rights Reserved.
 * This software is released under the Apache license 2.0
 * This file has been modified by the copyright holder.
 * Original file can be found at http://james.apache.org
 */
package com.icegreen.greenmail.imap.commands;

import com.icegreen.greenmail.imap.*;
import com.icegreen.greenmail.store.FolderException;
import com.icegreen.greenmail.store.MailFolder;

import java.util.ArrayList;
import java.util.List;

/**
 * Handles processing for the {@code MOVE} and {@code UID MOVE} IMAP commands
 * (<a href="https://www.rfc-editor.org/rfc/rfc6851#section-3.1">RFC 6851 §§3.1–3.3, 4.3</a>,
 * <a href="https://www.rfc-editor.org/rfc/rfc4315#section-3">RFC 4315 §3 {@code COPYUID}</a>).
 * <p>
 * {@code capability     =/ "MOVE"}<br>
 * {@code command-select =/ move}<br>
 * {@code move           = "MOVE" SP sequence-set SP mailbox}<br>
 * {@code uid            = "UID" SP (copy / fetch / search / store / move)}
 */
class MoveCommand extends SelectedStateCommand implements UidEnabledCommand {
    public static final String NAME = "MOVE";
    public static final String ARGS = "<sequence-set> <mailbox>";
    public static final String CAPABILITY = "MOVE";

    MoveCommand() {
        super(NAME, ARGS);
    }

    /**
     * @see CommandTemplate#doProcess
     */
    @Override
    protected void doProcess(ImapRequestLineReader request,
                             ImapResponse response,
                             ImapSession session)
        throws ProtocolException, FolderException {
        doProcess(request, response, session, false);
    }

    @Override
    public void doProcess(ImapRequestLineReader request,
                          ImapResponse response,
                          ImapSession session,
                          boolean useUids)
        throws ProtocolException, FolderException {
        IdRange[] idSet = parser.parseIdRange(request);
        String mailboxName = parser.mailbox(request);
        parser.endLine(request);

        if (isSessionClosing(session)) {
            return;
        }
        ImapSessionFolder currentMailbox = requireSelectedFolder(session);
        ImapSessionFolder.MessageSnapshot snapshot = currentMailbox.captureSnapshot();
        if (snapshot == null) {
            throw new FolderException("No mailbox selected.");
        }

        if (!useUids) {
            validateMsnSequenceSet(idSet, snapshot.getVisibleMessageCount());
        }

        ImapCommand responseCmd = responseCommand(useUids);
        if (currentMailbox.isReadonly()) {
            response.commandFailed(responseCmd, "Mailbox selected read only.");
            return;
        }

        MailFolder toFolder = resolveSelectableDestination(mailboxName, session, responseCmd, response);
        if (toFolder == null) {
            return;
        }

        List<Long> matchedUids = collectMatchingUids(snapshot, idSet, useUids);
        List<Long> movedSourceUids = new ArrayList<>(matchedUids.size());
        List<Long> movedDestUids = new ArrayList<>(matchedUids.size());
        moveMatchedMessages(currentMailbox, toFolder, matchedUids, movedSourceUids, movedDestUids, response, session);

        if (isSessionClosing(session)) {
            return;
        }

        // RFC 6851 §§3.3, 4.3 & RFC 4315 §3: Send COPYUID in an untagged OK response BEFORE
        // EXPUNGE responses when at least one message was moved, and do not repeat it on tagged OK.
        if (!movedSourceUids.isEmpty()) {
            response.okResponse(
                CopyCommand.generateCopyUidResponseCode(toFolder, movedSourceUids, movedDestUids), "Moved");
        }

        session.unsolicitedResponses(response); // EXISTS/RECENT/FETCH + EXPUNGE responses
        response.commandComplete(responseCmd);
    }

    private void moveMatchedMessages(ImapSessionFolder currentMailbox,
                                     MailFolder toFolder,
                                     List<Long> matchedUids,
                                     List<Long> movedSourceUids,
                                     List<Long> movedDestUids,
                                     ImapResponse response,
                                     ImapSession session)
        throws FolderException {
        for (long uid : matchedUids) {
            try {
                long destUid = currentMailbox.moveMessage(uid, toFolder);
                movedSourceUids.add(uid);
                movedDestUids.add(destUid);
            } catch (FolderException e) {
                if (currentMailbox.getUnderlyingFolder() != null && currentMailbox.getMessage(uid) == null) {
                    // Message was concurrently expunged or moved by another session; skip it and
                    // omit its UID from COPYUID so source and destination UID sets stay equal in length.
                    continue;
                }
                // RFC 6851 §3.3: If MOVE fails partway through after moving earlier messages,
                // report COPYUID and EXPUNGE for the already-moved subset before returning tagged NO.
                if (!movedSourceUids.isEmpty() && !isSessionClosing(session)) {
                    response.okResponse(
                        CopyCommand.generateCopyUidResponseCode(toFolder, movedSourceUids, movedDestUids), "Moved");
                    session.unsolicitedResponses(response);
                }
                throw e;
            }
        }
    }
}
