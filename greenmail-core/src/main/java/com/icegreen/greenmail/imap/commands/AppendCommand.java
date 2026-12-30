/*
 * Copyright (c) 2014 Wael Chatila / Icegreen Technologies. All Rights Reserved.
 * This software is released under the Apache license 2.0
 * This file has been modified by the copyright holder.
 * Original file can be found at http://james.apache.org
 */
package com.icegreen.greenmail.imap.commands;

import com.icegreen.greenmail.imap.ImapHostManager;
import com.icegreen.greenmail.imap.ImapRequestLineReader;
import com.icegreen.greenmail.imap.ImapResponse;
import com.icegreen.greenmail.imap.ImapSession;
import com.icegreen.greenmail.imap.ProtocolException;
import com.icegreen.greenmail.store.FolderException;
import com.icegreen.greenmail.store.MailFolder;
import com.icegreen.greenmail.user.GreenMailUser;
import com.icegreen.greenmail.util.GreenMailUtil;

import jakarta.mail.Flags;
import jakarta.mail.internet.MimeMessage;
import java.io.ByteArrayInputStream;
import java.util.Date;

/**
 * Handles processing for the {@code APPEND} IMAP command
 * (RFC 3501 §6.3.11, RFC 4315 §3 {@code APPENDUID}, RFC 2088 {@code LITERAL+}).
 *
 * @author Darrell DeBoer <darrell@apache.org>
 */
class AppendCommand extends AuthenticatedStateCommand {
    public static final String NAME = "APPEND";
    public static final String ARGS = "<mailbox> [<flag_list>] [<date_time>] literal";

    private static final String TRYCREATE = "TRYCREATE";
    private static final AppendCommandParser APPEND_PARSER = new AppendCommandParser();

    AppendCommand() {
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
        String mailboxName = APPEND_PARSER.mailbox(request);
        Flags flags = APPEND_PARSER.optionalAppendFlags(request);
        Date receivedDate = APPEND_PARSER.optionalDateTime(request);
        CommandParser.LiteralHeader literalHeader = APPEND_PARSER.messageLiteralHeader(request);

        GreenMailUser user = session.getUser();
        ImapHostManager host = session.getHost();
        MailFolder folder = (user != null && host != null)
                ? host.getFolder(user, mailboxName, false)
                : null;

        byte[] mailBytes;
        if (literalHeader.synchronizedLiteral) {
            // RFC 3501 §§6.3.11, 7.5: Reject unavailable, missing, or \Noselect destinations
            // before sending "+ OK" so clients do not upload the literal only to receive NO.
            if (!validateDestination(user, host, folder, response)) {
                return;
            }
            mailBytes = APPEND_PARSER.readLiteralPayload(request, literalHeader);
            APPEND_PARSER.endLine(request);
        } else if (folder != null && folder.isSelectable()) {
            mailBytes = APPEND_PARSER.readLiteralPayload(request, literalHeader);
            APPEND_PARSER.endLine(request);
        } else {
            // RFC 2088 (LITERAL+): The client streams the payload immediately without waiting
            // for "+ OK", so drain the literal in bounded chunks and verify EOL before replying
            // NO to keep the connection synchronized.
            APPEND_PARSER.discardLiteralPayload(request, literalHeader);
            APPEND_PARSER.endLine(request);
            validateDestination(user, host, folder, response);
            return;
        }

        // Re-resolve after streaming the literal in case the destination mailbox was
        // concurrently deleted, renamed, or downgraded to \Noselect during upload.
        folder = host.getFolder(user, mailboxName, false);
        if (!validateDestination(user, host, folder, response)) {
            return;
        }

        MimeMessage message = parseMimeMessage(mailBytes);
        if (receivedDate == null) {
            receivedDate = new Date();
        }
        long uid;
        long uidValidity;
        try {
            uid = folder.appendMessage(message, flags, receivedDate);
            uidValidity = folder.getUidValidity();
        } catch (IllegalStateException e) {
            throw new FolderException("Can not append message", e);
        }

        session.unsolicitedResponses(response);
        response.commandComplete(this, "APPENDUID" + SP + uidValidity + SP + uid);
    }

    private boolean validateDestination(GreenMailUser user,
                                        ImapHostManager host,
                                        MailFolder folder,
                                        ImapResponse response)
            throws FolderException {
        if (user == null) {
            throw new FolderException("No authenticated user");
        }
        if (host == null) {
            throw new FolderException("Mail store unavailable");
        }
        if (folder == null) {
            response.commandFailed(this, TRYCREATE, "No such mailbox");
            return false;
        }
        if (!folder.isSelectable()) {
            // RFC 3501 §§6.3.11, 7.2.2: \Noselect hierarchy placeholders cannot hold messages,
            // but CREATE can upgrade them to selectable, so hint with [TRYCREATE].
            response.commandFailed(this, TRYCREATE, "Mailbox is not selectable");
            return false;
        }
        return true;
    }

    private static MimeMessage parseMimeMessage(byte[] mailBytes) throws FolderException {
        try {
            return GreenMailUtil.newMimeMessage(new ByteArrayInputStream(mailBytes));
        } catch (RuntimeException e) {
            // RFC 3501 §6.3.11: Errors in message text return tagged NO.
            throw new FolderException("Can not parse appended message", e);
        }
    }

    private static class AppendCommandParser extends CommandParser {
        /**
         * If the next character in the request is a '(', reads a {@code flag-list} argument;
         * otherwise returns an empty {@link Flags} instance (RFC 3501 §6.3.11).
         */
        Flags optionalAppendFlags(ImapRequestLineReader request)
                throws ProtocolException {
            char next = request.nextWordChar();
            if (next == '(') {
                return flagList(request);
            }
            return new Flags();
        }

        /**
         * If the next character in the request is a '"', reads a {@code date-time} argument;
         * otherwise returns {@code null} so the caller defaults to the append completion time.
         */
        Date optionalDateTime(ImapRequestLineReader request)
                throws ProtocolException {
            char next = request.nextWordChar();
            if (next == '"') {
                return dateTime(request);
            }
            return null;
        }

        /**
         * Parses and validates the {@code literal} header for the appended message payload
         * without consuming the trailing {@code '\n'}.
         */
        LiteralHeader messageLiteralHeader(ImapRequestLineReader request)
                throws ProtocolException {
            request.nextWordChar();
            return parseLiteralHeader(request, MAX_LITERAL_SIZE);
        }
    }
}

/*
6.3.11. APPEND Command

   Arguments:  mailbox name
               OPTIONAL flag parenthesized list
               OPTIONAL date/time string
               message literal

   Responses:  no specific responses for this command

   Result:     OK - append completed
               NO - append error: can't append to that mailbox, error
                    in flags or date/time or message text
               BAD - command unknown or arguments invalid

      The APPEND command appends the literal argument as a new message
      to the end of the specified destination mailbox.  This argument
      SHOULD be in the format of an [RFC-822] message.  8-bit characters
      are permitted in the message.  A server implementation that is
      unable to preserve 8-bit data properly MUST be able to reversibly
      convert 8-bit APPEND data to 7-bit using a [MIME-IMB] content
      transfer encoding.

      Note: There MAY be exceptions, e.g. draft messages, in which
      required [RFC-822] header lines are omitted in the message literal
      argument to APPEND.  The full implications of doing so MUST be
      understood and carefully weighed.

   If a flag parenthesized list is specified, the flags SHOULD be set in
   the resulting message; otherwise, the flag list of the resulting
   message is set empty by default.

   If a date_time is specified, the internal date SHOULD be set in the
   resulting message; otherwise, the internal date of the resulting
   message is set to the current date and time by default.

   If the append is unsuccessful for any reason, the mailbox MUST be
   restored to its state before the APPEND attempt; no partial appending
   is permitted.

   If the destination mailbox does not exist, a server MUST return an
   error, and MUST NOT automatically create the mailbox.  Unless it is
   certain that the destination mailbox can not be created, the server
   MUST send the response code "[TRYCREATE]" as the prefix of the text
   of the tagged NO response.  This gives a hint to the client that it
   can attempt a CREATE command and retry the APPEND if the CREATE is
   successful.

   If the mailbox is currently selected, the normal new mail actions
   SHOULD occur.  Specifically, the server SHOULD notify the client
   immediately via an untagged EXISTS response.  If the server does not
   do so, the client MAY issue a NOOP command (or failing that, a CHECK
   command) after one or more APPEND commands.

   Example:    C: A003 APPEND saved-messages (\Seen) {310}
               C: Date: Mon, 7 Feb 1994 21:52:25 -0800 (PST)
               C: From: Fred Foobar <foobar@Blurdybloop.COM>
               C: Subject: afternoon meeting
               C: To: mooch@owatagu.siam.edu
               C: Message-Id: <B27397-0100000@Blurdybloop.COM>
               C: MIME-Version: 1.0
               C: Content-Type: TEXT/PLAIN; CHARSET=US-ASCII
               C:
               C: Hello Joe, do you think we can meet at 3:30 tomorrow?
               C:
               S: A003 OK APPEND completed

      Note: the APPEND command is not used for message delivery, because
      it does not provide a mechanism to transfer [SMTP] envelope
      information.

*/
