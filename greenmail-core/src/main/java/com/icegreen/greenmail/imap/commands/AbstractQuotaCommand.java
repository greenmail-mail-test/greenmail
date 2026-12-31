package com.icegreen.greenmail.imap.commands;

import jakarta.mail.Quota;

import com.icegreen.greenmail.imap.ImapResponse;
import com.icegreen.greenmail.imap.ImapSession;
import com.icegreen.greenmail.store.FolderException;
import com.icegreen.greenmail.store.Store;
import com.icegreen.greenmail.user.GreenMailUser;

/**
 * Shared base class for RFC 2087 IMAP QUOTA commands ({@code GETQUOTA}, {@code GETQUOTAROOT},
 * {@code SETQUOTA}).
 * <p>
 * See <a href="https://www.rfc-editor.org/rfc/rfc2087">RFC 2087</a>.
 */
abstract class AbstractQuotaCommand extends AuthenticatedStateCommand {
    static final String CAPABILITY = "QUOTA";
    static final String QUOTA_RESPONSE = "QUOTA";
    static final String QUOTA_NOT_SUPPORTED_MESSAGE =
        "Quota is not supported. Activate quota capability first";

    AbstractQuotaCommand(String name, String argSyntax) {
        super(name, argSyntax);
    }

    protected GreenMailUser requireAuthenticatedUser(ImapSession session) throws FolderException {
        GreenMailUser user = session.getUser();
        if (user == null) {
            throw new FolderException("No authenticated user");
        }
        return user;
    }

    /**
     * Resolves the backing {@link Store} and verifies that the {@code QUOTA} capability is enabled.
     * Emits a tagged {@code NO} response and returns {@code null} when quota support is disabled.
     */
    protected Store requireQuotaStore(ImapSession session, ImapResponse response) throws FolderException {
        Store store = getHost(session).getStore();
        if (store == null) {
            throw new FolderException("Mail store unavailable");
        }
        if (!store.isQuotaSupported()) {
            response.commandFailed(this, QUOTA_NOT_SUPPORTED_MESSAGE);
            return null;
        }
        return store;
    }

    protected void emitQuotaResponses(Quota[] quotas, ImapResponse response) {
        if (quotas == null) {
            return;
        }
        for (Quota q : quotas) {
            StringBuilder buf = new StringBuilder();
            appendQuota(q, buf);
            response.untaggedResponse(buf.toString());
        }
    }

    protected void appendQuota(Quota quota, StringBuilder buf) {
        buf.append(QUOTA_RESPONSE).append(SP);
        appendQuotaRootName(quota, buf);
        buf.append(SP).append('(');
        if (quota.resources != null) {
            boolean pad = false;
            for (Quota.Resource resource : quota.resources) {
                if (pad) {
                    buf.append(SP);
                }
                buf.append(resource.name)
                    .append(SP).append(resource.usage)
                    .append(SP).append(resource.limit);
                pad = true;
            }
        }
        buf.append(')');
    }

    protected void appendQuotaRootName(Quota quota, StringBuilder buf) {
        String rootName = quota.quotaRoot;
        if (null == rootName) {
            rootName = "";
        }
        buf.append(quoteName(rootName));
    }

    /**
     * Renders a client-supplied quota root / mailbox name as an IMAP quoted string,
     * escaping the quoted-specials and dropping CR, LF, and NUL so it cannot terminate
     * the quoted string early or inject extra response lines (RFC 3501 §9 {@code QUOTED-CHAR}).
     */
    protected static String quoteName(String name) {
        String sanitized = stripQuotedDisallowedChars(name);
        return '"' + CommandParser.escapeQuotedSpecials(sanitized) + '"';
    }

    protected static String stripQuotedDisallowedChars(String value) {
        return value
            .replace("\r", "")
            .replace("\n", "")
            .replace("\0", "");
    }
}
