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
import com.icegreen.greenmail.imap.ProtocolException;
import com.icegreen.greenmail.store.FolderException;
import com.icegreen.greenmail.store.MailFolder;
import com.icegreen.greenmail.user.GreenMailUser;
import org.eclipse.angus.mail.imap.protocol.BASE64MailboxEncoder; // NOSONAR

/**
 * Handles processing for the {@code STATUS} IMAP command (RFC 3501 §§6.3.10, 7.2.4).
 *
 * @author Darrell DeBoer <darrell@apache.org>
 */
class StatusCommand extends AuthenticatedStateCommand {
    public static final String NAME = "STATUS";
    public static final String ARGS = "<mailbox> (<status-data-item>+)";

    private static final String MESSAGES = "MESSAGES";
    private static final String RECENT = "RECENT";
    private static final String UIDNEXT = "UIDNEXT";
    private static final String UIDVALIDITY = "UIDVALIDITY";
    private static final String UNSEEN = "UNSEEN";

    private static final StatusCommandParser STATUS_PARSER = new StatusCommandParser();

    StatusCommand() {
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
        String mailboxName = STATUS_PARSER.mailbox(request);
        StatusDataItems statusDataItems = STATUS_PARSER.statusDataItems(request);
        STATUS_PARSER.endLine(request);

        GreenMailUser user = session.getUser();
        if (user == null) {
            throw new FolderException("No authenticated user");
        }

        MailFolder folder = getHost(session).getFolder(user, mailboxName, false);
        if (folder == null) {
            response.commandFailed(this, "No such mailbox");
            return;
        }
        if (!folder.isSelectable()) {
            // RFC 3501 §§6.3.10, 7.2.2: \Noselect names are hierarchy placeholders, not selectable mailboxes.
            response.commandFailed(this, "Mailbox is not selectable");
            return;
        }

        // Read RECENT and UNSEEN before MESSAGES so concurrent arrivals cannot produce
        // impossible RECENT > MESSAGES or UNSEEN > MESSAGES values; never reset \Recent.
        int recentCount = statusDataItems.recent ? folder.getRecentCount(false) : 0;
        int unseenCount = statusDataItems.unseen ? folder.getUnseenCount() : 0;
        int messageCount = statusDataItems.messages ? folder.getMessageCount() : 0;
        long uidNext = statusDataItems.uidNext ? folder.getUIDNext() : 0L;
        long uidValidity = statusDataItems.uidValidity ? folder.getUidValidity() : 0L;

        StringBuilder buffer = new StringBuilder();
        buffer.append('"')
                .append(CommandParser.escapeQuotedSpecials(BASE64MailboxEncoder.encode(mailboxName)))
                .append('"')
                .append(SP)
                .append('(');

        if (statusDataItems.messages) {
            appendStatusItem(buffer, MESSAGES, messageCount);
        }
        if (statusDataItems.recent) {
            appendStatusItem(buffer, RECENT, recentCount);
        }
        if (statusDataItems.uidNext) {
            appendStatusItem(buffer, UIDNEXT, uidNext);
        }
        if (statusDataItems.uidValidity) {
            appendStatusItem(buffer, UIDVALIDITY, uidValidity);
        }
        if (statusDataItems.unseen) {
            appendStatusItem(buffer, UNSEEN, unseenCount);
        }

        buffer.append(')');
        response.commandResponse(this, buffer.toString());

        session.unsolicitedResponses(response);
        response.commandComplete(this);
    }

    private static void appendStatusItem(StringBuilder buffer, String name, long value) {
        if (buffer.charAt(buffer.length() - 1) != '(') {
            buffer.append(SP);
        }
        buffer.append(name).append(SP).append(value);
    }

    private static class StatusCommandParser extends CommandParser {
        private final CharacterValidator atomCharValidator = new AtomCharValidator();

        /**
         * Reads the parenthesized RFC 3501 §9 {@code "(" status-att *(SP status-att) ")"} list.
         */
        StatusDataItems statusDataItems(ImapRequestLineReader request)
                throws ProtocolException {
            StatusDataItems items = new StatusDataItems();

            request.nextWordChar();
            consumeChar(request, '(');

            char next = request.nextChar();
            if (next == ')') {
                throw new ProtocolException("Status data item list must not be empty");
            }

            while (true) {
                if (isCrOrLf(next)) {
                    throw new ProtocolException("Unterminated status data item list");
                }
                if (next == ' ') {
                    throw new ProtocolException("Unexpected space in status data item list");
                }

                String item = consumeStatusItem(request);
                addItem(item, items);

                next = request.nextChar();
                if (next == ')') {
                    request.consume();
                    return items;
                }
                if (isCrOrLf(next)) {
                    throw new ProtocolException("Unterminated status data item list");
                }
                if (next != ' ') {
                    throw new ProtocolException("Expected space or ')' in status data item list, found: '" + next + '\'');
                }
                request.consume();
                next = request.nextChar();
                if (next == ')') {
                    throw new ProtocolException("Unexpected space before ')' in status data item list");
                }
            }
        }

        private String consumeStatusItem(ImapRequestLineReader request) throws ProtocolException {
            StringBuilder item = new StringBuilder();
            char next = request.nextChar();
            while (next != ' ' && next != ')' && !isCrOrLf(next)) {
                if (!atomCharValidator.isValid(next)) {
                    throw new ProtocolException("Invalid character in status item: '" + next + '\'');
                }
                if (item.length() >= MAX_TOKEN_LENGTH) {
                    throw new ProtocolException("Status item exceeds maximum length of " + MAX_TOKEN_LENGTH + " characters");
                }
                item.append(next);
                request.consume();
                next = request.nextChar();
            }
            if (item.length() == 0) {
                throw new ProtocolException("Empty status item");
            }
            return item.toString();
        }

        private void addItem(String nextWord, StatusDataItems items)
                throws ProtocolException {
            if (nextWord.equalsIgnoreCase(MESSAGES)) {
                items.messages = true;
            } else if (nextWord.equalsIgnoreCase(RECENT)) {
                items.recent = true;
            } else if (nextWord.equalsIgnoreCase(UIDNEXT)) {
                items.uidNext = true;
            } else if (nextWord.equalsIgnoreCase(UIDVALIDITY)) {
                items.uidValidity = true;
            } else if (nextWord.equalsIgnoreCase(UNSEEN)) {
                items.unseen = true;
            } else {
                throw new ProtocolException("Unknown status item: '" + nextWord + '\'');
            }
        }
    }

    private static class StatusDataItems {
        boolean messages;
        boolean recent;
        boolean uidNext;
        boolean uidValidity;
        boolean unseen;
    }
}

/*
6.3.10. STATUS Command

   Arguments:  mailbox name
               status data item names

   Responses:  untagged responses: STATUS

   Result:     OK - status completed
               NO - status failure: no status for that name
               BAD - command unknown or arguments invalid

      The STATUS command requests the status of the indicated mailbox.
      It does not change the currently selected mailbox, nor does it
      affect the state of any messages in the queried mailbox (in
      particular, STATUS MUST NOT cause messages to lose the \Recent
      flag).

      The STATUS command provides an alternative to opening a second
      IMAP4rev1 connection and doing an EXAMINE command on a mailbox to
      query that mailbox's status without deselecting the current
      mailbox in the first IMAP4rev1 connection.

      Unlike the LIST command, the STATUS command is not guaranteed to
      be fast in its response.  In some implementations, the server is
      obliged to open the mailbox read-only internally to obtain certain
      status information.  Also unlike the LIST command, the STATUS
      command does not accept wildcards.

      The currently defined status data items that can be requested are:

      MESSAGES       The number of messages in the mailbox.

      RECENT         The number of messages with the \Recent flag set.

      UIDNEXT        The next UID value that will be assigned to a new
                     message in the mailbox.  It is guaranteed that this
                     value will not change unless new messages are added
                     to the mailbox; and that it will change when new
                     messages are added even if those new messages are
                     subsequently expunged.

      UIDVALIDITY    The unique identifier validity value of the
                     mailbox.

      UNSEEN         The number of messages which do not have the \Seen
                     flag set.


      Example:    C: A042 STATUS blurdybloop (UIDNEXT MESSAGES)
                  S: * STATUS blurdybloop (MESSAGES 231 UIDNEXT 44292)
                  S: A042 OK STATUS completed

*/
