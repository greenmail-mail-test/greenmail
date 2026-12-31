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
import com.icegreen.greenmail.store.StoredMessage;
import com.icegreen.greenmail.user.GreenMailUser;

import java.util.ArrayList;
import java.util.List;

/**
 * Handles processing for the {@code COPY} and {@code UID COPY} IMAP commands
 * (<a href="https://www.rfc-editor.org/rfc/rfc3501#section-6.4.7">RFC 3501 §6.4.7</a>,
 * <a href="https://www.rfc-editor.org/rfc/rfc3501#section-6.4.8">RFC 3501 §6.4.8</a>,
 * <a href="https://www.rfc-editor.org/rfc/rfc4315#section-3">RFC 4315 §3 {@code COPYUID}</a>).
 *
 * @author Darrell DeBoer <darrell@apache.org>
 */
class CopyCommand extends SelectedStateCommand implements UidEnabledCommand {
    public static final String NAME = "COPY";
    public static final String ARGS = "<message-set> <mailbox>";

    private static final String TRYCREATE = "TRYCREATE";

    CopyCommand() {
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
        MailFolder toFolder = resolveDestinationFolder(mailboxName, session, responseCmd, response);
        if (toFolder == null) {
            return;
        }

        List<Long> matchedUids = collectMatchingUids(snapshot, idSet, useUids);
        List<Long> copiedSourceUids = new ArrayList<>(matchedUids.size());
        List<Long> copiedDestUids = new ArrayList<>(matchedUids.size());
        copyMatchedMessages(currentMailbox, toFolder, matchedUids, copiedSourceUids, copiedDestUids);

        if (isSessionClosing(session)) {
            return;
        }
        session.unsolicitedResponses(response);
        // RFC 4315 §3: COPYUID uid-sets must be non-empty; omit COPYUID when no messages were copied.
        if (copiedSourceUids.isEmpty()) {
            response.commandComplete(responseCmd);
        } else {
            response.commandComplete(responseCmd,
                generateCopyUidResponseCode(toFolder, copiedSourceUids, copiedDestUids));
        }
    }

    private MailFolder resolveDestinationFolder(String mailboxName,
                                                ImapSession session,
                                                ImapCommand responseCmd,
                                                ImapResponse response)
        throws FolderException {
        GreenMailUser user = session.getUser();
        if (user == null) {
            throw new FolderException("No authenticated user");
        }
        ImapHostManager host = getHost(session);
        MailFolder toFolder = host.getFolder(user, mailboxName, false);
        if (toFolder == null) {
            response.commandFailed(responseCmd, TRYCREATE, "No such mailbox");
            return null;
        }
        if (!toFolder.isSelectable()) {
            // RFC 3501 §§6.4.7, 7.2.2: \Noselect hierarchy placeholders cannot hold messages,
            // but CREATE can upgrade them to selectable, so hint with [TRYCREATE].
            response.commandFailed(responseCmd, TRYCREATE, "Mailbox is not selectable");
            return null;
        }
        return toFolder;
    }

    private List<Long> collectMatchingUids(ImapSessionFolder.MessageSnapshot snapshot,
                                           IdRange[] idSet,
                                           boolean useUids) {
        List<StoredMessage> messages = snapshot.getMessages();
        int visibleMessageCount = snapshot.getVisibleMessageCount();
        List<Long> matchedUids = new ArrayList<>();
        for (int i = 0; i < messages.size(); i++) {
            long uid = messages.get(i).getUid();
            int clientMsn = snapshot.getClientMsn(i);
            // For non-UID COPY, '*' refers to the session's client-visible last MSN (visibleMessageCount),
            // NOT the last surviving message when the tail was expunged by another session.
            boolean isLastMessage = useUids ? (i == messages.size() - 1) : (clientMsn == visibleMessageCount);
            if (includes(idSet, useUids ? uid : clientMsn, isLastMessage)) {
                matchedUids.add(uid);
            }
        }
        return matchedUids;
    }

    private static void copyMatchedMessages(ImapSessionFolder currentMailbox,
                                            MailFolder toFolder,
                                            List<Long> matchedUids,
                                            List<Long> copiedSourceUids,
                                            List<Long> copiedDestUids)
        throws FolderException {
        for (long uid : matchedUids) {
            try {
                long copiedUid = currentMailbox.copyMessage(uid, toFolder);
                copiedSourceUids.add(uid);
                copiedDestUids.add(copiedUid);
            } catch (FolderException e) {
                if (currentMailbox.getUnderlyingFolder() != null && currentMailbox.getMessage(uid) == null) {
                    // Message was expunged concurrently by another session; per RFC 2180 §4.1.4,
                    // skip expunged messages and omit their UID from COPYUID to preserve equal cardinality.
                    continue;
                }
                throw e;
            }
        }
    }

    /**
     * Generates a <b>COPYUID</b> response code
     * (<a href="https://www.rfc-editor.org/rfc/rfc4315#section-3">RFC 4315 §3</a>)
     * using format {@code COPYUID <uidvalidity> <source-uids> <target-uids>}.
     * <p>
     * For example: {@code COPYUID 38505 304,319,320 3956,3957,3958}.
     *
     * @param destinationFolder destination IMAP folder of the copy/move command
     * @param copiedUidsFrom    list of source UIDs that were successfully copied
     * @param copiedUidsTo      list of destination UIDs assigned to the copied messages
     * @return formatted {@code COPYUID} response code
     */
    static String generateCopyUidResponseCode(MailFolder destinationFolder,
                                              List<Long> copiedUidsFrom, List<Long> copiedUidsTo) {
        return "COPYUID" + SP +
            destinationFolder.getUidValidity() + SP +
            IdRange.uidsToRangeString(copiedUidsFrom) + SP +
            IdRange.uidsToRangeString(copiedUidsTo);
    }
}
