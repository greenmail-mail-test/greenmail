package com.icegreen.greenmail.imap.commands;

import java.util.Locale;

import jakarta.mail.Quota;

import com.icegreen.greenmail.imap.ImapRequestLineReader;
import com.icegreen.greenmail.imap.ImapResponse;
import com.icegreen.greenmail.imap.ImapSession;
import com.icegreen.greenmail.imap.ProtocolException;
import com.icegreen.greenmail.store.FolderException;
import com.icegreen.greenmail.store.Store;
import com.icegreen.greenmail.user.GreenMailUser;

/**
 * Implements IMAP Quota Extension {@code SETQUOTA} command.
 * <p>
 * See <a href="https://www.rfc-editor.org/rfc/rfc2087#section-4.1">RFC 2087 Section 4.1</a>.
 */
public class SetQuotaCommand extends AbstractQuotaCommand {
    public static final String NAME = "SETQUOTA";
    public static final String ARGS = "<quota-root> ([<resource-name> <resource-limit> ...])";
    private static final int MAX_RESOURCE_LIMITS = 64;
    // Long.MAX_VALUE is 9223372036854775807 (19 decimal digits; supports RFC 2087 number and RFC 9208 number64).
    private static final int MAX_LIMIT_DIGITS = 19;
    private static final SetQuotaCommandParser SET_QUOTA_PARSER = new SetQuotaCommandParser();

    SetQuotaCommand() {
        super(NAME, ARGS);
    }

    @Override
    protected void doProcess(final ImapRequestLineReader request, final ImapResponse response,
                             final ImapSession session) throws ProtocolException, FolderException {
        // RFC 2087 §6: setquota ::= "SETQUOTA" SP astring SP setquota_list
        String quotaRoot = SET_QUOTA_PARSER.astring(request);
        Quota quota = SET_QUOTA_PARSER.setQuotaList(request, quotaRoot);
        SET_QUOTA_PARSER.endLine(request);

        GreenMailUser user = requireAuthenticatedUser(session);
        Store store = requireQuotaStore(session, response);
        if (store == null) {
            return;
        }

        String qualifiedPrefix = user.getQualifiedMailboxName();
        try {
            store.setQuota(quota, qualifiedPrefix);
        } catch (IllegalArgumentException | IllegalStateException e) {
            // RFC 2087 §4.1: unsupported resources or store-level rejections return tagged NO.
            response.commandFailed(this, e.getMessage());
            return;
        }

        // RFC 2087 §4.1: SETQUOTA emits an untagged QUOTA response reflecting updated usage and limits.
        Quota[] updated = store.getQuota(quotaRoot, qualifiedPrefix, false);
        if (updated != null && updated.length > 0) {
            emitQuotaResponses(updated, response);
        } else {
            emitQuotaResponses(new Quota[]{quota}, response);
        }
        session.unsolicitedResponses(response);
        response.commandComplete(this);
    }

    private static final class SetQuotaCommandParser extends CommandParser {
        private final CharacterValidator atomCharValidator = new AtomCharValidator();

        /**
         * Parses RFC 2087 §6 {@code SP "(" [setquota_resource *(SP setquota_resource)] ")"}
         * where {@code setquota_resource ::= atom SP number}.
         */
        Quota setQuotaList(ImapRequestLineReader request, String quotaRoot) throws ProtocolException {
            char next = request.nextChar();
            if (next != ' ') {
                throw new ProtocolException("Expected space before resource limit list, found: "
                    + SearchCommandParser.formatChar(next));
            }
            next = request.nextWordChar();
            if (next != '(') {
                throw new ProtocolException("Expected '(' to start resource limit list, found: "
                    + SearchCommandParser.formatChar(next));
            }
            request.consume();

            Quota quota = new Quota(quotaRoot);
            quota.resources = new Quota.Resource[0];

            next = request.nextChar();
            if (next == ')') {
                request.consume();
                return quota;
            }

            int resourceCount = 0;
            while (true) {
                if (isCrOrLf(next)) {
                    throw new ProtocolException("Unterminated resource limit list");
                }
                if (next == ' ') {
                    throw new ProtocolException("Unexpected space in resource limit list");
                }
                if (++resourceCount > MAX_RESOURCE_LIMITS) {
                    throw new ProtocolException("Too many resource limits in SETQUOTA (max " + MAX_RESOURCE_LIMITS + ')');
                }

                String resourceName = consumeResourceName(request);
                next = request.nextChar();
                if (next != ' ') {
                    throw new ProtocolException("Expected space after resource name '" + resourceName + '\'');
                }
                request.consume();

                long limit = consumeResourceLimit(request, resourceName);
                quota.setResourceLimit(resourceName.toUpperCase(Locale.ROOT), limit);

                next = request.nextChar();
                if (next == ')') {
                    request.consume();
                    return quota;
                }
                if (isCrOrLf(next)) {
                    throw new ProtocolException("Unterminated resource limit list");
                }
                if (next != ' ') {
                    throw new ProtocolException("Expected space or ')' in resource limit list, found: "
                        + SearchCommandParser.formatChar(next));
                }
                request.consume();
                next = request.nextChar();
                if (next == ')') {
                    throw new ProtocolException("Unexpected space before ')' in resource limit list");
                }
            }
        }

        private String consumeResourceName(ImapRequestLineReader request) throws ProtocolException {
            StringBuilder name = new StringBuilder();
            char next = request.nextChar();
            while (next != ' ' && next != ')' && !isCrOrLf(next)) {
                if (!atomCharValidator.isValid(next)) {
                    throw new ProtocolException("Invalid character in quota resource name: "
                        + SearchCommandParser.formatChar(next));
                }
                if (name.length() >= MAX_TOKEN_LENGTH) {
                    throw new ProtocolException("Quota resource name exceeds maximum length of "
                        + MAX_TOKEN_LENGTH + " characters");
                }
                name.append(next);
                request.consume();
                next = request.nextChar();
            }
            if (name.length() == 0) {
                throw new ProtocolException("Empty quota resource name");
            }
            return name.toString();
        }

        private long consumeResourceLimit(ImapRequestLineReader request, String resourceName) throws ProtocolException {
            char next = request.nextChar();
            if (next == ' ' || next == ')' || isCrOrLf(next)) {
                throw new ProtocolException("Missing resource limit for " + resourceName);
            }
            StringBuilder digits = new StringBuilder();
            while (next != ' ' && next != ')' && !isCrOrLf(next)) {
                if (next < '0' || next > '9') {
                    throw new ProtocolException("Invalid resource limit for " + resourceName
                        + ": expected non-negative integer, found " + SearchCommandParser.formatChar(next));
                }
                if (digits.length() >= MAX_LIMIT_DIGITS) {
                    throw new ProtocolException("Resource limit out of range for " + resourceName);
                }
                digits.append(next);
                request.consume();
                next = request.nextChar();
            }
            try {
                return Long.parseLong(digits.toString());
            } catch (NumberFormatException ex) {
                throw new ProtocolException("Resource limit out of range for " + resourceName, ex);
            }
        }
    }
}

/*
4.1. SETQUOTA Command


   Arguments:  quota root
               list of resource limits

   Data:       untagged responses: QUOTA

   Result:     OK - setquota completed
               NO - setquota error: can't set that data
               BAD - command unknown or arguments invalid

      The SETQUOTA command takes the name of a mailbox quota root and a
      list of resource limits.  The resource limits for the named quota
      root are changed to be the specified limits.  Any previous
      resource limits for the named quota root are discarded.

      If the named quota root did not previously exist, an
      implementation may optionally create it and change the quota roots
      for any number of existing mailboxes in an implementation-defined
      manner.

   Example:    C: A001 SETQUOTA "" (STORAGE 512)
               S: * QUOTA "" (STORAGE 10 512)
               S: A001 OK Setquota completed

 */
