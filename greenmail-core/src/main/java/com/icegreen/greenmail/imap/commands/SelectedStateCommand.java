/*
 * Copyright (c) 2014 Wael Chatila / Icegreen Technologies. All Rights Reserved.
 * This software is released under the Apache license 2.0
 * This file has been modified by the copyright holder.
 * Original file can be found at http://james.apache.org
 */
package com.icegreen.greenmail.imap.commands;

import com.icegreen.greenmail.imap.ImapSessionFolder;
import com.icegreen.greenmail.imap.ImapSessionState;
import com.icegreen.greenmail.imap.ProtocolException;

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

    protected boolean includes(IdRange[] idSet, long id) {
        for (IdRange idRange : idSet) {
            if (idRange.includes(id)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Same as {@link #includes(IdRange[], long)}, but a wildcard always includes the last message,
     * as per <a href="https://www.rfc-editor.org/rfc/rfc3501#section-6.4.8">rfc3501#section-6.4.8</a>
     */
    protected boolean includes(IdRange[] idSet, long id, boolean isLastMessage) {
        return includes(idSet, id) || (isLastMessage && includes(idSet, IdRange.VALUE_WILDCARD));
    }

    /**
     * Validates a non-UID message sequence set against the session's client-visible mailbox size.
     * Per RFC 3501 §9 ({@code seq-number}), message sequence numbers greater than the number of
     * messages in the selected mailbox—including {@code *} when the mailbox is empty—and zero
     * ({@code nz-number}) must be rejected with a tagged {@code BAD} response.
     */
    protected void validateMsnSequenceSet(IdRange[] idSet, ImapSessionFolder mailbox) throws ProtocolException {
        int visibleMessageCount = mailbox.getVisibleMessageCount();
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
}
