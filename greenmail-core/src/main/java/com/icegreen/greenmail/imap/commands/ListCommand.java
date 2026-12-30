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
import org.eclipse.angus.mail.imap.protocol.BASE64MailboxDecoder; // NOSONAR
import org.eclipse.angus.mail.imap.protocol.BASE64MailboxEncoder; // NOSONAR

import java.util.Collection;

/**
 * Handles processing for the {@code LIST} IMAP command (RFC 3501 §§6.3.8, 7.2.2).
 *
 * @author Darrell DeBoer <darrell@apache.org>
 */
class ListCommand extends AuthenticatedStateCommand {
    public static final String NAME = "LIST";
    public static final String ARGS = "<reference-name> <mailbox-name-with-wildcards>";

    private static final ListCommandParser LIST_PARSER = new ListCommandParser();

    ListCommand() {
        super(NAME, ARGS);
    }

    ListCommand(String name) {
        super(name, ARGS);
    }

    /**
     * @see CommandTemplate#doProcess
     */
    @Override
    protected void doProcess(ImapRequestLineReader request,
                             ImapResponse response,
                             ImapSession session)
            throws ProtocolException, FolderException {
        String rawReferenceName = LIST_PARSER.rawMailbox(request);
        String rawMailboxPattern = LIST_PARSER.rawListMailbox(request);
        LIST_PARSER.endLine(request);

        ImapHostManager host = getHost(session);
        GreenMailUser user = session.getUser();
        if (user == null) {
            throw new FolderException("No authenticated user");
        }
        char hierarchyDelimiter = host.getHierarchyDelimiter();
        String referenceName = decodeMailboxName(rawReferenceName);

        if (rawMailboxPattern.isEmpty()) {
            // RFC 3501 §6.3.8: An empty mailbox name argument is a special request to
            // return the hierarchy delimiter and the root name of the reference argument.
            String rootName = "";
            if (referenceName.startsWith(NAMESPACE_PREFIX)) {
                int firstDelimiter = referenceName.indexOf(hierarchyDelimiter);
                String referenceRoot = firstDelimiter == -1
                        ? referenceName
                        : referenceName.substring(0, firstDelimiter);
                if (USER_NAMESPACE.equalsIgnoreCase(referenceRoot)) {
                    rootName = USER_NAMESPACE;
                }
            }

            response.commandResponse(this, formatListResponse(false, hierarchyDelimiter, rootName));

            session.unsolicitedResponses(response);
            response.commandComplete(this);
            return;
        }

        String mailboxPattern = BASE64MailboxDecoder.decode(rawMailboxPattern);
        if (mailboxPattern.isEmpty()) {
            // Non-empty malformed modified UTF-7 (e.g. "&") decoded to empty:
            // never misinterpret as the empty-pattern hierarchy inquiry.
            session.unsolicitedResponses(response);
            response.commandComplete(this);
            return;
        }

        // Should the #mail.userName section be removed from names returned?
        String searchPattern;

        // If the mailboxPattern is fully qualified, ignore the
        // reference name.
        if (mailboxPattern.charAt(0) == NAMESPACE_PREFIX_CHAR) {
            searchPattern = mailboxPattern;
        } else if (!rawReferenceName.isEmpty() && referenceName.isEmpty()) {
            // Non-empty malformed modified UTF-7 reference decoded to empty:
            // do not silently fall back to an empty reference matching all mailboxes.
            session.unsolicitedResponses(response);
            response.commandComplete(this);
            return;
        } else {
            searchPattern = combineSearchTerms(referenceName, mailboxPattern, hierarchyDelimiter);
        }

        // If the search pattern is relative, need to remove user prefix from results.
        boolean removeUserPrefix = searchPattern.charAt(0) != NAMESPACE_PREFIX_CHAR;

        Collection<MailFolder> mailboxes = doList(session, searchPattern);

        String personalNamespace = USER_NAMESPACE + hierarchyDelimiter + user.getQualifiedMailboxName();
        String personalPrefix = personalNamespace + hierarchyDelimiter;

        for (final MailFolder folder : mailboxes) {
            String mailboxName = folder.getFullName();
            if (removeUserPrefix) {
                if (mailboxName.regionMatches(true, 0, personalPrefix, 0, personalPrefix.length())) {
                    mailboxName = mailboxName.substring(personalPrefix.length());
                } else if (mailboxName.equalsIgnoreCase(personalNamespace)) {
                    mailboxName = "";
                }
            }

            response.commandResponse(this, formatListResponse(folder.isSelectable(), hierarchyDelimiter, mailboxName));
        }

        session.unsolicitedResponses(response);
        response.commandComplete(this);
    }

    protected Collection<MailFolder> doList(ImapSession session, String searchPattern) throws FolderException {
        return getHost(session).listMailboxes(session.getUser(), searchPattern);
    }

    private static String decodeMailboxName(String raw) {
        if (raw.equalsIgnoreCase(INBOX_NAME)) {
            return INBOX_NAME;
        }
        return BASE64MailboxDecoder.decode(raw);
    }

    private static String formatListResponse(boolean selectable, char hierarchyDelimiter, String mailboxName) {
        StringBuilder message = new StringBuilder("(");
        if (!selectable) {
            message.append("\\Noselect");
        }
        message.append(") \"");
        message.append(CommandParser.escapeQuotedSpecials(String.valueOf(hierarchyDelimiter)));
        message.append("\" ");
        if (mailboxName.isEmpty()) {
            message.append("\"\"");
        } else {
            message.append('"')
                    .append(CommandParser.escapeQuotedSpecials(BASE64MailboxEncoder.encode(mailboxName)))
                    .append('"');
        }
        return message.toString();
    }

    private static String combineSearchTerms(String referenceName, String mailboxMatch, char hierarchyDelimiter) {
        if (referenceName.isEmpty()) {
            return mailboxMatch;
        }
        boolean refEndsWithDelimiter = referenceName.charAt(referenceName.length() - 1) == hierarchyDelimiter;
        boolean matchStartsWithDelimiter = mailboxMatch.charAt(0) == hierarchyDelimiter;
        if (refEndsWithDelimiter && matchStartsWithDelimiter) {
            return referenceName + mailboxMatch.substring(1);
        }
        if (!refEndsWithDelimiter && !matchStartsWithDelimiter) {
            return referenceName + hierarchyDelimiter + mailboxMatch;
        }
        return referenceName + mailboxMatch;
    }

    private static class ListCommandParser extends CommandParser {
        private final CharacterValidator listCharValidator = new ListCharValidator();

        /**
         * Reads the raw {@code mailbox} reference argument before modified UTF-7 decoding.
         */
        public String rawMailbox(ImapRequestLineReader request) throws ProtocolException {
            return astring(request);
        }

        /**
         * Reads the raw {@code list-mailbox} pattern argument (RFC 3501 §9:
         * {@code 1*list-char / string}) before modified UTF-7 decoding.
         *
         * @return raw {@code list-mailbox} argument
         */
        public String rawListMailbox(ImapRequestLineReader request) throws ProtocolException {
            char next = request.nextWordChar();
            switch (next) {
                case '"': {
                    String name = consumeQuoted(request);
                    validateQuotedOrLiteralDelimiter(request);
                    return name;
                }
                case '{': {
                    String name = consumeLiteral(request);
                    validateQuotedOrLiteralDelimiter(request);
                    return name;
                }
                default:
                    return consumeWord(request, listCharValidator);
            }
        }

        private class ListCharValidator extends AstringCharValidator {
            @Override
            public boolean isValid(char chr) {
                return isListWildcard(chr) || super.isValid(chr);
            }
        }
    }
}

/*
6.3..8.  LIST Command

   Arguments:  reference name
               mailbox name with possible wildcards

   Responses:  untagged responses: LIST

   Result:     OK - list completed
               NO - list failure: can't list that reference or name
               BAD - command unknown or arguments invalid

      The LIST command returns a subset of names from the complete set
      of all names available to the client.  Zero or more untagged LIST
      replies are returned, containing the name attributes, hierarchy
      delimiter, and name; see the description of the LIST reply for
      more detail.

      The LIST command SHOULD return its data quickly, without undue
      delay.  For example, it SHOULD NOT go to excess trouble to
      calculate \Marked or \Unmarked status or perform other processing;
      if each name requires 1 second of processing, then a list of 1200
      names would take 20 minutes!

      An empty ("" string) reference name argument indicates that the
      mailbox name is interpreted as by SELECT. The returned mailbox
      names MUST match the supplied mailbox name pattern.  A non-empty
      reference name argument is the name of a mailbox or a level of
      mailbox hierarchy, and indicates a context in which the mailbox
      name is interpreted in an implementation-defined manner.

      An empty ("" string) mailbox name argument is a special request to
      return the hierarchy delimiter and the root name of the name given
      in the reference.  The value returned as the root MAY be null if
      the reference is non-rooted or is null.  In all cases, the
      hierarchy delimiter is returned.  This permits a client to get the
      hierarchy delimiter even when no mailboxes by that name currently
      exist.

      The reference and mailbox name arguments are interpreted, in an
      implementation-dependent fashion, into a canonical form that
      represents an unambiguous left-to-right hierarchy.  The returned
      mailbox names will be in the interpreted form.

      Any part of the reference argument that is included in the
      interpreted form SHOULD prefix the interpreted form.  It SHOULD
      also be in the same form as the reference name argument.  This
      rule permits the client to determine if the returned mailbox name
      is in the context of the reference argument, or if something about
      the mailbox argument overrode the reference argument.  Without
      this rule, the client would have to have knowledge of the server's
      naming semantics including what characters are "breakouts" that
      override a naming context.

      For example, here are some examples of how references and mailbox
      names might be interpreted on a UNIX-based server:

               Reference     Mailbox Name  Interpretation
               ------------  ------------  --------------
               ~smith/Mail/  foo.*         ~smith/Mail/foo.*
               archive/      %             archive/%
               #news.        comp.mail.*   #news.comp.mail.*
               ~smith/Mail/  /usr/doc/foo  /usr/doc/foo
               archive/      ~fred/Mail/*  ~fred/Mail/*

      The first three examples demonstrate interpretations in the
      context of the reference argument.  Note that "~smith/Mail" SHOULD
      NOT be transformed into something like "/u2/users/smith/Mail", or
      it would be impossible for the client to determine that the
      interpretation was in the context of the reference.

      The character "*" is a wildcard, and matches zero or more
      characters at this position.  The character "%" is similar to "*",
      but it does not match a hierarchy delimiter.  If the "%" wildcard
      is the last character of a mailbox name argument, matching levels
      of hierarchy are also returned.  If these levels of hierarchy are
      not also selectable mailboxes, they are returned with the
      \Noselect mailbox name attribute (see the description of the LIST
      response for more details).

      Server implementations are permitted to "hide" otherwise
      accessible mailboxes from the wildcard characters, by preventing
      certain characters or names from matching a wildcard in certain
      situations.  For example, a UNIX-based server might restrict the
      interpretation of "*" so that an initial "/" character does not
      match.

      The special name INBOX is included in the output from LIST, if
      INBOX is supported by this server for this user and if the
      uppercase string "INBOX" matches the interpreted reference and
      mailbox name arguments with wildcards as described above.  The
      criteria for omitting INBOX is whether SELECT INBOX will return
      failure; it is not relevant whether the user's real INBOX resides
      on this or some other server.

   Example:    C: A101 LIST "" ""
               S: * LIST (\Noselect) "/" ""
               S: A101 OK LIST Completed
               C: A102 LIST #news.comp.mail.misc ""
               S: * LIST (\Noselect) "." #news.
               S: A102 OK LIST Completed
               C: A103 LIST /usr/staff/jones ""
               S: * LIST (\Noselect) "/" /
               S: A103 OK LIST Completed
               C: A202 LIST ~/Mail/ %
               S: * LIST (\Noselect) "/" ~/Mail/foo
               S: * LIST () "/" ~/Mail/meetings
               S: A202 OK LIST completed

7.2.2.  LIST Response

   Contents:   name attributes
               hierarchy delimiter
               name

      The LIST response occurs as a result of a LIST command.  It
      returns a single name that matches the LIST specification.  There
      can be multiple LIST responses for a single LIST command.

      Four name attributes are defined:

      \Noinferiors   It is not possible for any child levels of
                     hierarchy to exist under this name; no child levels
                     exist now and none can be created in the future.

      \Noselect      It is not possible to use this name as a selectable
                     mailbox.

      \Marked        The mailbox has been marked "interesting" by the
                     server; the mailbox probably contains messages that
                     have been added since the last time the mailbox was
                     selected.

      \Unmarked      The mailbox does not contain any additional
                     messages since the last time the mailbox was
                     selected.

      If it is not feasible for the server to determine whether the
      mailbox is "interesting" or not, or if the name is a \Noselect
      name, the server SHOULD NOT send either \Marked or \Unmarked.

      The hierarchy delimiter is a character used to delimit levels of
      hierarchy in a mailbox name.  A client can use it to create child
      mailboxes, and to search higher or lower levels of naming
      hierarchy.  All children of a top-level hierarchy node MUST use
      the same separator character.  A NIL hierarchy delimiter means
      that no hierarchy exists; the name is a "flat" name.

      The name represents an unambiguous left-to-right hierarchy, and
      MUST be valid for use as a reference in LIST and LSUB commands.
      Unless \Noselect is indicated, the name MUST also be valid as an
            argument for commands, such as SELECT, that accept mailbox
      names.

   Example:    S: * LIST (\Noselect) "/" ~/Mail/foo
*/
