package com.icegreen.greenmail.imap.commands;

import jakarta.mail.Quota;

import com.icegreen.greenmail.imap.AuthorizationException;
import com.icegreen.greenmail.imap.ImapRequestLineReader;
import com.icegreen.greenmail.imap.ImapResponse;
import com.icegreen.greenmail.imap.ImapSession;
import com.icegreen.greenmail.imap.ProtocolException;
import com.icegreen.greenmail.store.FolderException;
import com.icegreen.greenmail.store.Store;
import com.icegreen.greenmail.user.GreenMailUser;

/**
 * Implements IMAP Quota Extension {@code GETQUOTA} command.
 * <p>
 * See <a href="https://www.rfc-editor.org/rfc/rfc2087#section-4.2">RFC 2087 Section 4.2</a>.
 */
public class GetQuotaCommand extends AbstractQuotaCommand {
    public static final String NAME = "GETQUOTA";
    public static final String ARGS = "<quota-root>";

    GetQuotaCommand() {
        super(NAME, ARGS);
    }

    public GetQuotaCommand(String name) {
        super(name, ARGS);
    }

    GetQuotaCommand(String name, String argSyntax) {
        super(name, argSyntax);
    }

    @Override
    protected void doProcess(final ImapRequestLineReader request, final ImapResponse response,
                             final ImapSession session) throws ProtocolException, FolderException, AuthorizationException {
        String quotaRoot = parser.astring(request);
        parser.endLine(request);

        GreenMailUser user = requireAuthenticatedUser(session);
        Store store = requireQuotaStore(session, response);
        if (store == null) {
            return;
        }

        // QUOTA root (name usage limit)
        // GETQUOTA resolves a single named quota root, so do not fall back to the
        // default root: an unknown root must be rejected (RFC 2087 section 4.2).
        Quota[] quotas = store.getQuota(quotaRoot, user.getQualifiedMailboxName(), false);
        if (null == quotas || quotas.length == 0) {
            response.commandFailed(this, "No such quota root: " + quotaRoot);
            return;
        }

        emitQuotaResponses(quotas, response);
        session.unsolicitedResponses(response);
        response.commandComplete(this);
    }
}

/*
4.2. GETQUOTA Command

   Arguments:  quota root

   Data:       untagged responses: QUOTA

   Result:     OK - getquota completed
               NO - getquota  error:  no  such  quota  root,  permission
               denied
               BAD - command unknown or arguments invalid

The GETQUOTA command takes the name of a quota root and returns the quota root's resource usage and limits in an untagged QUOTA response.

   Example:    C: A003 GETQUOTA ""
               S: * QUOTA "" (STORAGE 10 512)
               S: A003 OK Getquota completed

5.1. QUOTA Response

   Data:       quota root name
               list of resource names, usages, and limits

This response occurs as a result of a GETQUOTA or GETQUOTAROOT command. The first string is the name of the quota root for which this quota applies.

The name is followed by a S-expression format list of the resource usage and limits of the quota root. The list contains zero or more triplets. Each triplet contains a resource name, the current usage of the resource, and the resource limit.

Resources not named in the list are not limited in the quota root. Thus, an empty list means there are no administrative resource limits in the quota root.

      Example:    S: * QUOTA "" (STORAGE 10 512)

*/
