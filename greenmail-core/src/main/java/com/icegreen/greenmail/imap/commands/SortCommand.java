package com.icegreen.greenmail.imap.commands;

import com.icegreen.greenmail.imap.*;
import com.icegreen.greenmail.store.FolderException;
import com.icegreen.greenmail.store.MailFolder;
import com.icegreen.greenmail.store.StoredMessage;

import java.io.IOException;
import java.nio.charset.UnsupportedCharsetException;
import java.util.*;

/**
 * Implements SORT command described in <a href="https://www.rfc-editor.org/rfc/rfc5256">RFC 5256</a>
 * <br><br>
 * Created on 10/03/2016.
 *
 * @author Reda.Housni-Alaoui
 */
class SortCommand extends SelectedStateCommand implements UidEnabledCommand {

    public static final String NAME = "SORT";
    public static final String ARGS = "(<sort criteria>) <charset specification> <search term>";
    public static final String CAPABILITY = "SORT";

    private final SortCommandParser sortCommandParser = new SortCommandParser();

    SortCommand() {
        super(NAME, ARGS);
    }

    @Override
    protected void doProcess(ImapRequestLineReader request,
                             ImapResponse response,
                             ImapSession session)
            throws ProtocolException, FolderException, AuthorizationException {
        doProcess(request, response, session, false);
    }

    @Override
    public void doProcess(final ImapRequestLineReader request,
                          ImapResponse response,
                          ImapSession session,
                          boolean useUids) throws ProtocolException, FolderException {
        final SortTerm sortTerm;
        try {
            sortTerm = sortCommandParser.sortTerm(request);
        } catch (UnsupportedCharsetException e) {
            // Unsupported charset => return "NO [BADCHARSET]" (RFC 5256 §3, RFC 3501 §6.4.4)
            response.commandFailed(responseCommand(useUids), "BADCHARSET",
                    "Sort command does not support charset " + e.getMessage());
            return;
        } catch (IllegalArgumentException e) {
            // Unknown sort key or search key => return "BAD"
            response.commandError("Sort/search command not supported");
            return;
        } catch (ProtocolException e) {
            if (e.isCloseConnection() || e.getCause() instanceof IOException) {
                throw e;
            }
            // Malformed => return "BAD"
            response.commandError("Sort/search command failed to parse: "+e.getMessage());
            return;
        }

        final MailFolder folder = session.getSelected();

        long[] uids = folder.search(sortTerm.getSearchTerm());
        List<StoredMessage> messages = new ArrayList<>();
        for (long uid : uids) {
            messages.add(folder.getMessage(uid));
        }

        messages.sort(new StoredMessageSorter(sortTerm));

        StringBuilder idList = new StringBuilder();
        for (int i = 0; i < messages.size(); i++) {
            if (i > 0) {
                idList.append(SP);
            }
            StoredMessage message = messages.get(i);
            if (useUids) {
                idList.append(message.getUid());
            } else {
                int msn = folder.getMsn(message.getUid());
                idList.append(msn);
            }
        }

        response.commandResponse(this, idList.toString());

        boolean omitExpunged = !useUids;
        session.unsolicitedResponses(response, omitExpunged);
        response.commandComplete(responseCommand(useUids));
    }

}
