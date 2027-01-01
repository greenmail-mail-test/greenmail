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
import com.icegreen.greenmail.imap.ImapSessionFolder;
import com.icegreen.greenmail.imap.ImapSessionState;
import com.icegreen.greenmail.imap.ProtocolException;
import com.icegreen.greenmail.store.FolderException;
import com.icegreen.greenmail.store.MailFolder;
import com.icegreen.greenmail.store.StoredMessage;

import java.util.ArrayList;
import java.util.List;

/**
 * A base class for ImapCommands only valid in the SELECTED state.
 *
 * @author Darrell DeBoer <darrell@apache.org>
 */
abstract class SelectedStateCommand extends CommandTemplate {

    SelectedStateCommand(String name, String argSyntax) {
        super(name, argSyntax);
    }

    /**
     * Subclasses of this command are only valid in the
     * {@link ImapSessionState#SELECTED} state.
     */
    @Override
    public boolean validForState(ImapSessionState state) {
        return state == ImapSessionState.SELECTED;
    }

    /**
     * Returns the command identity for tagged completion/failure responses: {@code this} for
     * plain invocation, or a {@code UID <name>} wrapper when invoked via {@link UidCommand}.
     */
    protected final ImapCommand responseCommand(boolean useUids) {
        return useUids ? UidCommand.uidNamed(this) : this;
    }

    /**
     * Returns the argument syntax when invoked via {@link UidCommand} (defaults to {@link #getArgSyntax()}).
     */
    protected String getUidArgSyntax() {
        return getArgSyntax();
    }

    protected boolean isSessionClosing(ImapSession session) {
        return session.getState() == ImapSessionState.LOGOUT
                || (session.getHandler() != null && session.getHandler().isQuitting());
    }

    /**
     * Returns the active selected {@link ImapSessionFolder}, throwing a {@link FolderException}
     * if the mailbox was concurrently deselected or deleted.
     */
    protected ImapSessionFolder requireSelectedFolder(ImapSession session) throws FolderException {
        ImapSessionFolder mailbox = session.getSelected();
        if (mailbox == null || mailbox.getUnderlyingFolder() == null) {
            throw new FolderException("No mailbox selected.");
        }
        return mailbox;
    }

    protected boolean includes(IdRange[] idSet, long id) {
        return IdRange.containsUid(idSet, id, false);
    }

    /**
     * Same as {@link #includes(IdRange[], long)}, but a wildcard always includes the last message,
     * as per <a href="https://www.rfc-editor.org/rfc/rfc3501#section-6.4.8">rfc3501#section-6.4.8</a>
     */
    protected boolean includes(IdRange[] idSet, long id, boolean isLastMessage) {
        return IdRange.containsUid(idSet, id, isLastMessage);
    }

    /**
     * Collects the UIDs of messages in {@code snapshot} matching {@code idSet} in ascending mailbox
     * order. For non-UID commands, {@code *} refers to the session's client-visible last MSN
     * ({@code visibleMessageCount}), not the last surviving message when the tail was expunged by
     * another session.
     */
    protected List<Long> collectMatchingUids(ImapSessionFolder.MessageSnapshot snapshot,
                                             IdRange[] idSet,
                                             boolean useUids) {
        List<StoredMessage> messages = snapshot.getMessages();
        int visibleMessageCount = snapshot.getVisibleMessageCount();
        List<Long> matchedUids = new ArrayList<>();
        for (int i = 0; i < messages.size(); i++) {
            long uid = messages.get(i).getUid();
            int clientMsn = snapshot.getClientMsn(i);
            boolean isLastMessage = useUids ? (i == messages.size() - 1) : (clientMsn == visibleMessageCount);
            if (includes(idSet, useUids ? uid : clientMsn, isLastMessage)) {
                matchedUids.add(uid);
            }
        }
        return matchedUids;
    }

    /**
     * Validates a non-UID message sequence set against the session's client-visible mailbox size.
     * Per RFC 3501 §9 ({@code seq-number}), message sequence numbers greater than the number of
     * messages in the selected mailbox—including {@code *} when the mailbox is empty—and zero
     * ({@code nz-number}) must be rejected with a tagged {@code BAD} response.
     */
    protected void validateMsnSequenceSet(IdRange[] idSet, ImapSessionFolder mailbox) throws ProtocolException {
        int visibleMessageCount = mailbox != null ? mailbox.getVisibleMessageCount() : 0;
        validateMsnSequenceSet(idSet, visibleMessageCount);
    }

    /**
     * Validates a non-UID message sequence set against a pre-captured client-visible mailbox size.
     */
    protected void validateMsnSequenceSet(IdRange[] idSet, int visibleMessageCount) throws ProtocolException {
        if (visibleMessageCount == 0) {
            throw new ProtocolException("Message sequence set is invalid for an empty mailbox");
        }
        for (IdRange range : idSet) {
            long low = range.getLowVal();
            long high = range.getHighVal();
            if (low <= 0 || high <= 0
                || (low != IdRange.VALUE_WILDCARD && low > visibleMessageCount)
                || (high != IdRange.VALUE_WILDCARD && high > visibleMessageCount)) {
                throw new ProtocolException("Message sequence number out of range (1.." + visibleMessageCount + ")");
            }
        }
    }

    /**
     * Parses, validates, and snapshots a selected-mailbox transfer command ({@code COPY} / {@code MOVE}).
     *
     * @param request         the client request reader
     * @param response        the server response writer
     * @param session         the current IMAP session
     * @param useUids         {@code true} when invoked via {@code UID}
     * @param requireWritable {@code true} when the selected mailbox must not be read-only
     * @return the prepared {@link TransferContext}, or {@code null} if the session is closing or
     *         a tagged {@code NO} failure response was already emitted
     * @throws ProtocolException if request syntax or MSN range validation fails
     * @throws FolderException   if no mailbox is selected or store lookup fails
     */
    protected final TransferContext parseAndPrepareTransfer(ImapRequestLineReader request,
                                                            ImapResponse response,
                                                            ImapSession session,
                                                            boolean useUids,
                                                            boolean requireWritable)
            throws ProtocolException, FolderException {
        IdRange[] idSet = parser.parseIdRange(request);
        String mailboxName = parser.mailbox(request);
        parser.endLine(request);

        if (isSessionClosing(session)) {
            return null;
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
        if (requireWritable && currentMailbox.isReadonly()) {
            response.commandFailed(responseCmd, "Mailbox selected read only.");
            return null;
        }

        MailFolder toFolder = resolveSelectableDestination(mailboxName, session, responseCmd, response);
        if (toFolder == null) {
            return null;
        }

        List<Long> matchedUids = collectMatchingUids(snapshot, idSet, useUids);
        return new TransferContext(currentMailbox, toFolder, responseCmd, matchedUids);
    }

    /**
     * Validated source, destination, response command, and matched UIDs for {@code COPY}/{@code MOVE}.
     */
    protected static final class TransferContext {
        private final ImapSessionFolder currentMailbox;
        private final MailFolder destinationFolder;
        private final ImapCommand responseCommand;
        private final List<Long> matchedUids;

        TransferContext(ImapSessionFolder currentMailbox,
                        MailFolder destinationFolder,
                        ImapCommand responseCommand,
                        List<Long> matchedUids) {
            this.currentMailbox = currentMailbox;
            this.destinationFolder = destinationFolder;
            this.responseCommand = responseCommand;
            this.matchedUids = matchedUids;
        }

        ImapSessionFolder getCurrentMailbox() {
            return currentMailbox;
        }

        MailFolder getDestinationFolder() {
            return destinationFolder;
        }

        ImapCommand getResponseCommand() {
            return responseCommand;
        }

        List<Long> getMatchedUids() {
            return matchedUids;
        }
    }
}
