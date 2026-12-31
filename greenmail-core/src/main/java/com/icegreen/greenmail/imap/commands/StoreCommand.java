/*
 * Copyright (c) 2014 Wael Chatila / Icegreen Technologies. All Rights Reserved.
 * This software is released under the Apache license 2.0
 * This file has been modified by the copyright holder.
 * Original file can be found at http://james.apache.org
 */
package com.icegreen.greenmail.imap.commands;

import com.icegreen.greenmail.imap.*;
import com.icegreen.greenmail.store.FolderException;
import com.icegreen.greenmail.store.FolderListener;
import com.icegreen.greenmail.store.StoredMessage;

import jakarta.mail.Flags;

import java.util.List;

/**
 * Handles processing for the {@code STORE} and {@code UID STORE} IMAP commands
 * (<a href="https://www.rfc-editor.org/rfc/rfc3501#section-6.4.6">RFC 3501 §6.4.6</a>,
 * <a href="https://www.rfc-editor.org/rfc/rfc3501#section-6.4.8">RFC 3501 §6.4.8</a>).
 *
 * @author Darrell DeBoer <darrell@apache.org>
 */
class StoreCommand extends SelectedStateCommand implements UidEnabledCommand {
    public static final String NAME = "STORE";
    public static final String ARGS = "<message-set> ['+'|'-']FLAGS[.SILENT] (<flag-list> | <flag>+)";

    private static final StoreCommandParser STORE_PARSER = new StoreCommandParser();

    StoreCommand() {
        super(NAME, ARGS);
    }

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
        IdRange[] idSet = STORE_PARSER.parseIdRange(request);
        StoreDirective directive = STORE_PARSER.storeDirective(request);
        Flags flags = STORE_PARSER.storeFlags(request);
        STORE_PARSER.endLine(request);

        if (isSessionClosing(session)) {
            return;
        }
        ImapSessionFolder mailbox = requireSelectedFolder(session);
        ImapSessionFolder.MessageSnapshot snapshot = mailbox.captureSnapshot();
        if (snapshot == null) {
            throw new FolderException("No mailbox selected.");
        }

        int visibleMessageCount = snapshot.getVisibleMessageCount();
        if (!useUids) {
            validateMsnSequenceSet(idSet, visibleMessageCount);
        }
        if (mailbox.isReadonly()) {
            response.commandFailed(responseCommand(useUids), "Mailbox selected read only.");
            return;
        }

        FolderListener silentListener = directive.isSilent() ? mailbox : null;
        List<StoredMessage> messages = snapshot.getMessages();
        for (int i = 0; i < messages.size(); i++) {
            long uid = messages.get(i).getUid();
            int clientMsn = snapshot.getClientMsn(i);
            // For non-UID STORE, '*' refers to the session's client-visible last MSN (visibleMessageCount),
            // NOT the last surviving message when the tail was expunged by another session.
            boolean isLastMessage = useUids ? (i == messages.size() - 1) : (clientMsn == visibleMessageCount);

            if (includes(idSet, useUids ? uid : clientMsn, isLastMessage)) {
                applyStoreDirective(mailbox, directive, flags, uid, silentListener, useUids);
            }
        }

        if (isSessionClosing(session)) {
            return;
        }
        // RFC 3501 §7.4.1: EXPUNGE MUST NOT be sent during STORE; UID STORE MAY emit EXPUNGE
        // after FETCH responses (which already carry pre-EXPUNGE client-visible MSNs).
        boolean omitExpunged = !useUids;
        session.unsolicitedResponses(response, omitExpunged);
        response.commandComplete(responseCommand(useUids));
    }

    private static void applyStoreDirective(ImapSessionFolder mailbox,
                                            StoreDirective directive,
                                            Flags flags,
                                            long uid,
                                            FolderListener silentListener,
                                            boolean useUids) throws FolderException {
        try {
            switch (directive.getOperation()) {
                case REMOVE:
                    mailbox.setFlags(flags, false, uid, silentListener, useUids);
                    break;
                case ADD:
                    mailbox.setFlags(flags, true, uid, silentListener, useUids);
                    break;
                case REPLACE:
                    mailbox.replaceFlags(flags, uid, silentListener, useUids);
                    break;
            }
        } catch (FolderException e) {
            if (mailbox.getUnderlyingFolder() != null && mailbox.getMessage(uid) == null) {
                // Message was expunged concurrently by another session; per RFC 2180 §4.1.1 /
                // RFC 3501 §6.4.6, skip expunged messages without failing the STORE command.
                return;
            }
            throw e;
        }
    }

    private enum StoreOperation {
        REPLACE,
        ADD,
        REMOVE
    }

    private static class StoreCommandParser extends CommandParser {
        private final CharacterValidator atomValidator = new AtomCharValidator();

        /**
         * Parses the RFC 3501 §9 store data item name: {@code ["+" / "-"] "FLAGS" [".SILENT"]}.
         */
        StoreDirective storeDirective(ImapRequestLineReader request) throws ProtocolException {
            String rawDirective = consumeWord(request, atomValidator);
            if (rawDirective.isEmpty()) {
                throw new ProtocolException("Missing Store Directive");
            }

            StoreOperation operation = StoreOperation.REPLACE;
            String baseDirective = rawDirective;
            char first = rawDirective.charAt(0);
            if (first == '+') {
                operation = StoreOperation.ADD;
                baseDirective = rawDirective.substring(1);
            } else if (first == '-') {
                operation = StoreOperation.REMOVE;
                baseDirective = rawDirective.substring(1);
            }

            boolean silent;
            if ("FLAGS".equalsIgnoreCase(baseDirective)) {
                silent = false;
            } else if ("FLAGS.SILENT".equalsIgnoreCase(baseDirective)) {
                silent = true;
            } else {
                throw new ProtocolException("Invalid Store Directive: '" + rawDirective + '\'');
            }
            return new StoreDirective(operation, silent);
        }

        /**
         * Parses the RFC 3501 §9 store flag value: {@code flag-list / (flag *(SP flag))}.
         */
        Flags storeFlags(ImapRequestLineReader request) throws ProtocolException {
            char next = request.nextWordChar();
            if (isCrOrLf(next)) {
                throw new ProtocolException("Missing flag list");
            }
            if (next == '(') {
                return flagList(request);
            }

            Flags flags = new Flags();
            while (true) {
                String flagToken = consumeUnparenthesizedFlagToken(request);
                setFlag(flagToken, flags);

                char after = request.nextChar();
                if (isCrOrLf(after)) {
                    return flags;
                }
                if (after != ' ') {
                    throw new ProtocolException("Expected space or end-of-line after flag, found: '" + after + '\'');
                }
                request.consume();
                char peek = request.nextChar();
                if (isCrOrLf(peek)) {
                    throw new ProtocolException("Unexpected trailing space after flag list");
                }
                if (peek == ' ') {
                    throw new ProtocolException("Unexpected consecutive space in flag list");
                }
            }
        }

        private String consumeUnparenthesizedFlagToken(ImapRequestLineReader request) throws ProtocolException {
            StringBuilder token = new StringBuilder();
            char next = request.nextChar();
            while (next != ' ' && next != '\r' && next != '\n') {
                if (token.length() >= MAX_TOKEN_LENGTH) {
                    throw new ProtocolException("Flag token exceeds maximum length of " + MAX_TOKEN_LENGTH + " characters");
                }
                token.append(next);
                request.consume();
                next = request.nextChar();
            }
            return token.toString();
        }
    }

    private static final class StoreDirective {
        private final StoreOperation operation;
        private final boolean silent;

        StoreDirective(StoreOperation operation, boolean silent) {
            this.operation = operation;
            this.silent = silent;
        }

        StoreOperation getOperation() {
            return operation;
        }

        boolean isSilent() {
            return silent;
        }
    }
}

/*
6.4.6.  STORE Command

   Arguments:  message set
               message data item name
               value for message data item

   Responses:  untagged responses: FETCH

   Result:     OK - store completed
               NO - store error: can't store that data
               BAD - command unknown or arguments invalid

      The STORE command alters data associated with a message in the
      mailbox.  Normally, STORE will return the updated value of the
      data with an untagged FETCH response.  A suffix of ".SILENT" in
      the data item name prevents the untagged FETCH, and the server
      SHOULD assume that the client has determined the updated value
      itself or does not care about the updated value.

         Note: regardless of whether or not the ".SILENT" suffix was
         used, the server SHOULD send an untagged FETCH response if a
         change to a message's flags from an external source is
         observed.  The intent is that the status of the flags is
         determinate without a race condition.

      The currently defined data items that can be stored are:

      FLAGS <flag list>
                     Replace the flags for the message with the
                     argument.  The new value of the flags are returned
                     as if a FETCH of those flags was done.

      FLAGS.SILENT <flag list>
                     Equivalent to FLAGS, but without returning a new
                     value.

      +FLAGS <flag list>
                     Add the argument to the flags for the message.  The
                     new value of the flags are returned as if a FETCH
                     of those flags was done.

      +FLAGS.SILENT <flag list>
                     Equivalent to +FLAGS, but without returning a new
                     value.

      -FLAGS <flag list>
                     Remove the argument from the flags for the message.
                     The new value of the flags are returned as if a
                     FETCH of those flags was done.

      -FLAGS.SILENT <flag list>
                     Equivalent to -FLAGS, but without returning a new
                     value.

   Example:    C: A003 STORE 2:4 +FLAGS (\Deleted)
               S: * 2 FETCH FLAGS (\Deleted \Seen)
               S: * 3 FETCH FLAGS (\Deleted)
               S: * 4 FETCH FLAGS (\Deleted \Flagged \Seen)
               S: A003 OK STORE completed

*/
