package com.icegreen.greenmail.imap.commands;

import com.icegreen.greenmail.imap.ImapRequestLineReader;
import com.icegreen.greenmail.imap.ProtocolException;

import java.nio.charset.Charset;
import java.util.List;
import java.util.Locale;

/**
 * Parses IMAP SORT command arguments per <a href="https://www.rfc-editor.org/rfc/rfc5256">RFC 5256</a>.
 *
 * @author Reda.Housni-Alaoui
 */
class SortCommandParser extends CommandParser {

    private final SearchCommandParser searchCommandParser = new SearchCommandParser();

    public SortTerm sortTerm(ImapRequestLineReader request) throws ProtocolException {
        SortTerm sortTerm = new SortTerm();

        /* Sort criteria: "(" sort-criterion *(SP sort-criterion) ")" */
        parseSortCriteria(request, sortTerm.getSortCriteria());

        /* Charset: atom / quoted (RFC 5256 §5) */
        String charsetName = astring(request);
        Charset charset = Charset.forName(charsetName);
        sortTerm.setCharset(charsetName);

        /* Search criteria: 1*(SP search-key) — CHARSET keyword is not allowed in SORT */
        char next = request.consumeAll(CHR_SPACE);
        if (isCrOrLf(next)) {
            throw new ProtocolException("Missing search criteria in SORT command");
        }
        sortTerm.setSearchTerm(searchCommandParser.searchTerm(request, charset, false));
        searchCommandParser.endLine(request);

        return sortTerm;
    }

    private void parseSortCriteria(ImapRequestLineReader request, List<SortKey> criteria) throws ProtocolException {
        request.nextWordChar();
        consumeChar(request, '(');

        boolean closed = false;
        boolean expectKeyAfterReverse = false;
        while (true) {
            char next = request.consumeAll(CHR_SPACE);
            if (next == ')') {
                request.consume();
                closed = true;
                break;
            }
            if (isCrOrLf(next)) {
                break;
            }
            String token = atomOnly(request);
            if (token.isEmpty()) {
                throw new ProtocolException("Invalid character in sort criteria: '" + next + '\'');
            }
            char after = request.nextChar();
            if (after != ' ' && after != ')') {
                throw new ProtocolException("Unexpected character in sort criteria: '" + after + '\'');
            }
            SortKey key = SortKey.valueOf(token.toUpperCase(Locale.ROOT));
            if (key == SortKey.REVERSE) {
                if (expectKeyAfterReverse) {
                    throw new ProtocolException("Duplicate REVERSE modifier in sort criteria");
                }
                expectKeyAfterReverse = true;
            } else {
                expectKeyAfterReverse = false;
            }
            criteria.add(key);
        }

        if (!closed) {
            throw new ProtocolException("Unclosed sort criteria list");
        }
        if (criteria.isEmpty()) {
            throw new ProtocolException("Sort criteria list cannot be empty");
        }
        if (expectKeyAfterReverse) {
            throw new ProtocolException("REVERSE modifier must be followed by a sort key");
        }
    }
}
