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
import com.icegreen.greenmail.imap.ProtocolException;
import com.icegreen.greenmail.store.FolderException;
import com.icegreen.greenmail.store.MailFolder;

/**
 * Handles processing for the CLOSE imap command
 * (<a href="https://www.rfc-editor.org/rfc/rfc3501#section-6.4.2">RFC 3501 §6.4.2</a>).
 *
 * @author Darrell DeBoer <darrell@apache.org>
 */
class CloseCommand extends SelectedStateCommand {
    public static final String NAME = "CLOSE";
    public static final String ARGS = null;

    CloseCommand() {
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
        parser.endLine(request);
        if (isSessionClosing(session)) {
            return;
        }

        ImapSessionFolder selected = session.getSelected();
        if (selected == null) {
            if (!isSessionClosing(session)) {
                response.commandFailed(this, "No mailbox selected.");
            }
            return;
        }

        MailFolder backingFolder = selected.getUnderlyingFolder();
        if (backingFolder == null) {
            if (!isSessionClosing(session)) {
                session.deselect();
                response.commandFailed(this, "No mailbox selected.");
            }
            return;
        }

        if (!selected.isReadonly()) {
            backingFolder.expunge();
        }
        session.deselect();

        // RFC 3501 §6.4.2: No untagged EXPUNGE (or other mailbox) responses are sent on CLOSE.
        if (!isSessionClosing(session)) {
            response.commandComplete(this);
        }
    }
}

/*
6.4.2.  CLOSE Command

   Arguments:  none

   Responses:  no specific responses for this command

   Result:     OK - close completed, now in authenticated state
               NO - close failure: no mailbox selected
               BAD - command unknown or arguments invalid

      The CLOSE command permanently removes from the currently selected
      mailbox all messages that have the \Deleted flag set, and returns
      to authenticated state from selected state.  No untagged EXPUNGE
      responses are sent.

      No messages are removed, and no error is given, if the mailbox is
      selected by an EXAMINE command or is otherwise selected read-only.

      Even if a mailbox is selected, a SELECT, EXAMINE, or LOGOUT
      command MAY be issued without previously issuing a CLOSE command.
      The SELECT, EXAMINE, and LOGOUT commands implicitly close the
      currently selected mailbox without doing an expunge.  However,
      when many messages are deleted, a CLOSE-LOGOUT or CLOSE-SELECT

      sequence is considerably faster than an EXPUNGE-LOGOUT or
      EXPUNGE-SELECT because no untagged EXPUNGE responses (which the
      client would probably ignore) are sent.

   Example:    C: A341 CLOSE
               S: A341 OK CLOSE completed
*/
