package com.icegreen.greenmail.imap.commands;

import com.icegreen.greenmail.imap.ImapRequestLineReader;
import com.icegreen.greenmail.imap.ProtocolException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.charset.Charset;
import java.nio.charset.IllegalCharsetNameException;
import java.nio.charset.StandardCharsets;
import java.nio.charset.UnsupportedCharsetException;
import java.util.List;
import java.util.Locale;

/**
 * Parses IMAP {@code SORT} command arguments per
 * <a href="https://www.rfc-editor.org/rfc/rfc5256#section-5">RFC 5256 §5</a>.
 *
 * @author Reda.Housni-Alaoui
 */
class SortCommandParser extends CommandParser {
    private static final Logger LOG = LoggerFactory.getLogger(SortCommandParser.class);
    private static final SearchCommandParser SEARCH_PARSER = new SearchCommandParser();
    /**
     * Bounds the number of sort criteria tokens in a single {@code SORT} command to prevent
     * pathological repetition DoS while comfortably exceeding all distinct RFC 5256 sort criteria.
     */
    static final int MAX_SORT_CRITERIA = 64;

    public SortTerm sortTerm(ImapRequestLineReader request) throws ProtocolException {
        SortTerm sortTerm = new SortTerm();

        /* Sort criteria: "(" sort-criterion *(SP sort-criterion) ")" (RFC 5256 §5) */
        parseSortCriteria(request, sortTerm.getSortCriteria());

        /* Mandatory SP between sort-criteria and search-criteria (RFC 5256 §5) */
        char afterCriteria = request.nextChar();
        if (isCrOrLf(afterCriteria)) {
            throw new ProtocolException("Missing charset and search criteria in SORT command");
        }
        if (afterCriteria != CHR_SPACE) {
            throw new ProtocolException("Expected space after sort criteria, found "
                    + SearchCommandParser.formatChar(afterCriteria));
        }

        /* Charset: atom / quoted (RFC 5256 §5) */
        String charsetName = parseCharset(request);
        sortTerm.setCharset(charsetName);

        /* Search criteria: 1*(SP search-key) — CHARSET keyword is not allowed in SORT */
        char afterCharset = request.nextChar();
        if (isCrOrLf(afterCharset)) {
            throw new ProtocolException("Missing search criteria in SORT command");
        }
        if (afterCharset != CHR_SPACE) {
            throw new ProtocolException("Expected space after charset argument, found "
                    + SearchCommandParser.formatChar(afterCharset));
        }
        char criteriaNext = request.consumeAll(CHR_SPACE);
        if (isCrOrLf(criteriaNext)) {
            throw new ProtocolException("Missing search criteria in SORT command");
        }

        // RFC 5256 §3 / RFC 3501 §6.4.4: Unsupported charsets MUST return tagged NO [BADCHARSET],
        // not BAD. Delegate to SearchCommandParser so synchronizing literals reject BEFORE "+ OK"
        // while non-synchronizing LITERAL+ payloads are drained cleanly without connection desync.
        Charset charset;
        String unsupportedCharset = null;
        try {
            charset = Charset.forName(charsetName);
        } catch (UnsupportedCharsetException | IllegalCharsetNameException ex) {
            LOG.debug("Unsupported charset '{}' in SORT", charsetName);
            unsupportedCharset = charsetName;
            charset = StandardCharsets.ISO_8859_1;
        }

        sortTerm.setSearchTerm(SEARCH_PARSER.searchTerm(request, charset, unsupportedCharset, false));
        endLine(request);

        return sortTerm;
    }

    private void parseSortCriteria(ImapRequestLineReader request, List<SortKey> criteria) throws ProtocolException {
        char first = request.nextWordChar();
        if (first != '(') {
            throw new ProtocolException("Expected '(' to start sort criteria, found "
                    + SearchCommandParser.formatChar(first));
        }
        consumeChar(request, '(');

        char next = request.nextChar();
        if (next == ')') {
            throw new ProtocolException("Sort criteria list cannot be empty");
        }
        if (isCrOrLf(next)) {
            throw new ProtocolException("Unclosed sort criteria list");
        }
        if (next == CHR_SPACE) {
            throw new ProtocolException("Unexpected space after '(' in sort criteria");
        }

        boolean expectKeyAfterReverse = false;
        while (true) {
            String token = atomOnly(request);
            if (token.isEmpty()) {
                throw new ProtocolException("Invalid character in sort criteria: "
                        + SearchCommandParser.formatChar(request.nextChar()));
            }
            SortKey key;
            try {
                key = SortKey.valueOf(token.toUpperCase(Locale.ROOT));
            } catch (IllegalArgumentException ex) {
                throw new ProtocolException("Unsupported sort key '" + token + '\'', ex);
            }
            if (key == SortKey.REVERSE) {
                if (expectKeyAfterReverse) {
                    throw new ProtocolException("Duplicate REVERSE modifier in sort criteria");
                }
                expectKeyAfterReverse = true;
            } else {
                expectKeyAfterReverse = false;
            }
            if (criteria.size() >= MAX_SORT_CRITERIA) {
                throw new ProtocolException("Sort criteria exceeds maximum length of " + MAX_SORT_CRITERIA);
            }
            criteria.add(key);

            char after = request.nextChar();
            if (after == ')') {
                if (expectKeyAfterReverse) {
                    throw new ProtocolException("REVERSE modifier must be followed by a sort key");
                }
                consumeChar(request, ')');
                return;
            }
            if (after == CHR_SPACE) {
                consumeChar(request, CHR_SPACE);
                char afterSpace = request.nextChar();
                if (afterSpace == ')') {
                    throw new ProtocolException("Unexpected space before ')' in sort criteria");
                }
                if (afterSpace == CHR_SPACE) {
                    throw new ProtocolException("Unexpected consecutive space in sort criteria");
                }
                if (isCrOrLf(afterSpace)) {
                    throw new ProtocolException("Unclosed sort criteria list");
                }
                continue;
            }
            if (isCrOrLf(after)) {
                throw new ProtocolException("Unclosed sort criteria list");
            }
            throw new ProtocolException("Unexpected character in sort criteria: "
                    + SearchCommandParser.formatChar(after));
        }
    }

    /**
     * Parses RFC 5256 §5 {@code charset = atom / quoted}.
     */
    private String parseCharset(ImapRequestLineReader request) throws ProtocolException {
        char next = request.consumeAll(CHR_SPACE);
        if (isCrOrLf(next)) {
            throw new ProtocolException("Missing charset and search criteria in SORT command");
        }
        if (next == '"') {
            return consumeQuoted(request);
        }
        String charsetName = atomOnly(request);
        if (charsetName.isEmpty()) {
            throw new ProtocolException("Invalid charset argument at "
                    + SearchCommandParser.formatChar(request.nextChar()));
        }
        return charsetName;
    }
}
