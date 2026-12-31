package com.icegreen.greenmail.imap.commands;

import jakarta.mail.Quota;

import org.eclipse.angus.mail.imap.protocol.BASE64MailboxDecoder; // NOSONAR
import org.eclipse.angus.mail.imap.protocol.BASE64MailboxEncoder; // NOSONAR

import com.icegreen.greenmail.imap.AuthorizationException;
import com.icegreen.greenmail.imap.ImapRequestLineReader;
import com.icegreen.greenmail.imap.ImapResponse;
import com.icegreen.greenmail.imap.ImapSession;
import com.icegreen.greenmail.imap.ProtocolException;
import com.icegreen.greenmail.store.FolderException;
import com.icegreen.greenmail.store.MailFolder;
import com.icegreen.greenmail.store.Store;
import com.icegreen.greenmail.user.GreenMailUser;

/**
 * Implements IMAP Quota Extension {@code GETQUOTAROOT} command.
 * <p>
 * Supports {@code MESSAGES} and {@code STORAGE}.
 * <p>
 * See <a href="https://www.rfc-editor.org/rfc/rfc2087#section-4.3">RFC 2087 Section 4.3</a>.
 */
public class GetQuotaRootCommand extends GetQuotaCommand {
    public static final String NAME = "GETQUOTAROOT";
    public static final String ARGS = "<mailbox>";
    private static final String QUOTAROOT_RESPONSE = "QUOTAROOT";

    GetQuotaRootCommand() {
        super(NAME, ARGS);
    }

    @Override
    protected void doProcess(final ImapRequestLineReader request, final ImapResponse response,
                             final ImapSession session) throws ProtocolException, FolderException, AuthorizationException {
        String rawMailbox = parser.astring(request);
        parser.endLine(request);

        GreenMailUser user = requireAuthenticatedUser(session);
        Store store = requireQuotaStore(session, response);
        if (store == null) {
            return;
        }

        String lookupRoot;
        String responseMailbox;
        if (rawMailbox.isEmpty()) {
            // Permit GETQUOTAROOT "" for Jakarta Mail's default quota root lookup (IMAPStore.getQuota("")).
            lookupRoot = "";
            responseMailbox = "";
        } else {
            // Decode modified UTF-7 only after checking raw emptiness so malformed shift sequences
            // such as "&" or "&A" cannot collapse to "" and bypass mailbox existence validation.
            String decodedMailbox = rawMailbox.equalsIgnoreCase(INBOX_NAME)
                ? INBOX_NAME
                : BASE64MailboxDecoder.decode(rawMailbox);
            MailFolder folder = getMailbox(decodedMailbox, session, true);
            lookupRoot = toRelativeMailboxPath(folder, user, decodedMailbox);
            responseMailbox = BASE64MailboxEncoder.encode(stripQuotedDisallowedChars(decodedMailbox));
        }

        // QUOTAROOT lists every quota root that applies to the mailbox, including the
        // user's default root (RFC 2087 section 4.3).
        Quota[] quotas = store.getQuota(lookupRoot, user.getQualifiedMailboxName(), true);
        StringBuilder buf = new StringBuilder(QUOTAROOT_RESPONSE).append(SP);
        buf.append(quoteName(responseMailbox));
        if (quotas != null) {
            for (Quota q : quotas) {
                buf.append(SP);
                appendQuotaRootName(q, buf);
            }
        }
        response.untaggedResponse(buf.toString());
        emitQuotaResponses(quotas, response);
        session.unsolicitedResponses(response);
        response.commandComplete(this);
    }

    private static String toRelativeMailboxPath(MailFolder folder, GreenMailUser user, String fallback) {
        if (folder == null || folder.getFullName() == null) {
            return fallback;
        }
        String prefix = USER_NAMESPACE + HIERARCHY_DELIMITER + user.getQualifiedMailboxName() + HIERARCHY_DELIMITER;
        String fullName = folder.getFullName();
        if (fullName.regionMatches(true, 0, prefix, 0, prefix.length())) {
            return fullName.substring(prefix.length());
        }
        return fallback;
    }
}

/*
4.3. GETQUOTAROOT Command

   Arguments:  mailbox name

   Data:       untagged responses: QUOTAROOT, QUOTA

   Result:     OK - getquotaroot completed
               NO - getquotaroot error: no such mailbox, permission denied
               BAD - command unknown or arguments invalid

The GETQUOTAROOT command takes the name of a mailbox and returns the list of quota roots for the mailbox in an untagged QUOTAROOT response. For each listed quota root, it also returns the quota root's resource usage and limits in an untagged QUOTA response.

   Example:    C: A003 GETQUOTAROOT INBOX
               S: * QUOTAROOT INBOX ""
               S: * QUOTA "" (STORAGE 10 512)
               S: A003 OK Getquotaroot completed

5.2. QUOTAROOT Response

   Data:       mailbox name
               zero or more quota root names

This response occurs as a result of a GETQUOTAROOT command. The first string is the mailbox and the remaining strings are the names of the quota roots for the mailbox.

      Example:    S: * QUOTAROOT INBOX ""
                  S: * QUOTAROOT comp.mail.mime

*/
