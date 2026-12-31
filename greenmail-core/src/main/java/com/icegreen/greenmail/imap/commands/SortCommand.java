package com.icegreen.greenmail.imap.commands;

import com.icegreen.greenmail.imap.ImapRequestLineReader;
import com.icegreen.greenmail.imap.ImapResponse;
import com.icegreen.greenmail.imap.ImapSession;
import com.icegreen.greenmail.imap.ImapSessionFolder;
import com.icegreen.greenmail.imap.ProtocolException;
import com.icegreen.greenmail.store.FolderException;

import java.nio.charset.UnsupportedCharsetException;
import java.util.List;

/**
 * Handles processing for the {@code SORT} and {@code UID SORT} IMAP commands
 * (<a href="https://www.rfc-editor.org/rfc/rfc5256">RFC 5256</a>,
 * <a href="https://www.rfc-editor.org/rfc/rfc3501#section-6.4.8">RFC 3501 §6.4.8</a>,
 * <a href="https://www.rfc-editor.org/rfc/rfc3501#section-7.4.1">§7.4.1</a>).
 * <br><br>
 * Created on 10/03/2016.
 *
 * @author Reda.Housni-Alaoui
 */
class SortCommand extends SelectedStateCommand implements UidEnabledCommand {

    public static final String NAME = "SORT";
    public static final String ARGS = "(<sort criteria>) <charset specification> <search term>";
    public static final String CAPABILITY = "SORT";

    private static final SortCommandParser SORT_PARSER = new SortCommandParser();

    SortCommand() {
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
    public void doProcess(final ImapRequestLineReader request,
                          ImapResponse response,
                          ImapSession session,
                          boolean useUids) throws ProtocolException, FolderException {
        final SortTerm sortTerm;
        try {
            sortTerm = SORT_PARSER.sortTerm(request);
        } catch (UnsupportedCharsetException e) {
            // Unsupported charset => return "NO [BADCHARSET]" (RFC 5256 §3, RFC 3501 §6.4.4)
            response.commandFailed(responseCommand(useUids), "BADCHARSET",
                    "Sort command does not support charset " + e.getMessage());
            return;
        }

        if (isSessionClosing(session)) {
            return;
        }

        ImapSessionFolder folder = requireSelectedFolder(session);
        ImapSessionFolder.MessageSnapshot snapshot = folder.captureSnapshot();
        if (snapshot == null) {
            if (!isSessionClosing(session)) {
                throw new FolderException("No mailbox selected.");
            }
            return;
        }

        List<ImapSessionFolder.MatchedMessage> matched =
                ImapSessionFolder.matchMessages(snapshot, sortTerm.getSearchTerm());
        if (isSessionClosing(session)) {
            return;
        }

        StoredMessageSorter sorter = new StoredMessageSorter(sortTerm);
        matched.sort((m1, m2) -> {
            int cmp = sorter.compare(m1.getMessage(), m2.getMessage());
            return cmp != 0 ? cmp : Integer.compare(m1.getClientMsn(), m2.getClientMsn());
        });

        StringBuilder idList = new StringBuilder();
        for (int i = 0; i < matched.size(); i++) {
            if (i > 0) {
                idList.append(SP);
            }
            ImapSessionFolder.MatchedMessage entry = matched.get(i);
            idList.append(useUids ? entry.getMessage().getUid() : entry.getClientMsn());
        }

        response.commandResponse(this, idList.toString());

        boolean omitExpunged = !useUids;
        session.unsolicitedResponses(response, omitExpunged);
        response.commandComplete(responseCommand(useUids));
    }

}
