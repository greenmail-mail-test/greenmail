/*
 * Copyright (c) 2014 Wael Chatila / Icegreen Technologies. All Rights Reserved.
 * This software is released under the Apache license 2.0
 * This file has been modified by the copyright holder.
 * Original file can be found at http://james.apache.org
 */
package com.icegreen.greenmail.imap.commands;

import com.icegreen.greenmail.imap.ImapRequestLineReader;
import com.icegreen.greenmail.imap.ProtocolException;
import jakarta.mail.search.AndTerm;
import jakarta.mail.search.NotTerm;
import jakarta.mail.search.OrTerm;
import jakarta.mail.search.SearchTerm;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.charset.Charset;
import java.nio.charset.IllegalCharsetNameException;
import java.nio.charset.StandardCharsets;
import java.nio.charset.UnsupportedCharsetException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import static com.icegreen.greenmail.imap.commands.IdRange.SEQUENCE;

/**
 * Parses IMAP {@code SEARCH} criteria per
 * <a href="https://www.rfc-editor.org/rfc/rfc3501#section-6.4.4">RFC 3501 §6.4.4</a> and
 * <a href="https://www.rfc-editor.org/rfc/rfc3501#section-9">§9</a>.
 *
 * @author Darrell DeBoer <darrell@apache.org>
 * @author Marcel May
 */
class SearchCommandParser extends CommandParser {
    private final Logger log = LoggerFactory.getLogger(SearchCommandParser.class);
    private static final String CHARSET_TOKEN = "CHARSET";
    /**
     * Bounds nested parentheses and chained {@code NOT}/{@code OR} expressions to prevent stack exhaustion.
     */
    static final int MAX_NESTING_DEPTH = 64;

    private static final CharacterValidator DECIMAL_DIGIT_CHAR_VALIDATOR = chr -> chr >= '0' && chr <= '9';
    private final CharacterValidator astringCharValidator = new AstringCharValidator();
    private final CharacterValidator searchTokenCharValidator = new SearchTokenCharValidator();

    /**
     * IMAP <a href="https://www.rfc-editor.org/rfc/rfc3501.html#section-4">RFC 3501 Data Formats</a>
     */
    protected enum DataFormats {
        ATOM,
        STRING,
        SEQUENCE_SET,
        NUMBER,
        DATE
    }

    private static final class ParseState {
        Charset charset;
        String unsupportedCharset;
        int depth;

        ParseState(Charset initialCharset, String unsupportedCharset) {
            this.charset = initialCharset;
            this.unsupportedCharset = unsupportedCharset;
        }
    }

    /**
     * Parses a {@code SEARCH} command argument list into a {@link SearchTerm}.
     *
     * @throws UnsupportedCharsetException if the specified {@code CHARSET} is not supported
     * @throws ProtocolException           if the search criteria violate RFC 3501 §9 syntax
     */
    public SearchTerm searchTerm(ImapRequestLineReader request)
            throws ProtocolException {
        return searchTerm(request, StandardCharsets.US_ASCII, null, true);
    }

    SearchTerm searchTerm(ImapRequestLineReader request, Charset initialCharset, boolean allowCharsetClause)
            throws ProtocolException {
        return searchTerm(request, initialCharset, null, allowCharsetClause);
    }

    SearchTerm searchTerm(ImapRequestLineReader request, Charset initialCharset,
                          String unsupportedCharset, boolean allowCharsetClause)
            throws ProtocolException {
        ParseState state = new ParseState(initialCharset, unsupportedCharset);
        List<SearchTerm> terms = new ArrayList<>();

        char next = request.consumeAll(CHR_SPACE);
        if (isCrOrLf(next)) {
            throw new ProtocolException("Missing search criteria");
        }

        if (next == '(') {
            terms.add(parseSearchKey(request, state));
        } else {
            String firstToken = consumeSearchToken(request, next);
            if (CHARSET_TOKEN.equalsIgnoreCase(firstToken)) {
                if (!allowCharsetClause) {
                    throw new ProtocolException("CHARSET clause is only allowed at the beginning of SEARCH criteria");
                }
                parseCharsetClause(request, state);
                terms.add(parseSearchKey(request, state));
            } else {
                terms.add(parseSearchKeyFromToken(firstToken, request, state));
            }
        }

        while (request.nextChar() == CHR_SPACE) {
            char afterSpace = request.consumeAll(CHR_SPACE);
            if (isCrOrLf(afterSpace)) {
                throw new ProtocolException("Unexpected trailing space in search criteria");
            }
            terms.add(parseSearchKey(request, state));
        }

        char endChar = request.nextChar();
        if (!isCrOrLf(endChar)) {
            throw new ProtocolException("Unexpected character " + formatChar(endChar) + " in search criteria");
        }

        if (state.unsupportedCharset != null) {
            endLine(request);
            throw new UnsupportedCharsetException(state.unsupportedCharset);
        }

        return terms.size() == 1 ? terms.get(0) : new AndTerm(terms.toArray(new SearchTerm[0]));
    }

    private void parseCharsetClause(ImapRequestLineReader request, ParseState state) throws ProtocolException {
        if (request.nextChar() != CHR_SPACE) {
            throw new ProtocolException("Missing charset argument after CHARSET");
        }
        char csNext = request.consumeAll(CHR_SPACE);
        if (isCrOrLf(csNext)) {
            throw new ProtocolException("Missing charset argument after CHARSET");
        }

        final String charsetName = astring(request);
        char afterCharset = request.nextChar();
        if (isCrOrLf(afterCharset)) {
            throw new ProtocolException("Missing search criteria after CHARSET");
        }
        if (afterCharset != CHR_SPACE) {
            throw new ProtocolException("Expected space after CHARSET argument, found " + formatChar(afterCharset));
        }

        // RFC 3501 §6.4.4: Unsupported charsets MUST return tagged NO [BADCHARSET], not BAD.
        // Record the failure and finish validating/draining non-synchronizing LITERAL+ arguments
        // so the command stream stays synchronized, while rejecting synchronizing literals before "+ OK".
        try {
            state.charset = Charset.forName(charsetName);
        } catch (UnsupportedCharsetException | IllegalCharsetNameException ex) {
            log.debug("Unsupported charset '{}'", charsetName);
            state.unsupportedCharset = charsetName;
            state.charset = StandardCharsets.ISO_8859_1;
        }

        char criteriaNext = request.consumeAll(CHR_SPACE);
        if (isCrOrLf(criteriaNext)) {
            throw new ProtocolException("Missing search criteria after CHARSET");
        }
    }

    private SearchTerm parseSearchKey(ImapRequestLineReader request, ParseState state) throws ProtocolException {
        if (++state.depth > MAX_NESTING_DEPTH) {
            throw new ProtocolException("Search criteria nesting exceeds maximum depth of " + MAX_NESTING_DEPTH);
        }
        try {
            char next = request.nextChar();
            if (next == '(') {
                return parseParenthesizedGroup(request, state);
            }
            String token = consumeSearchToken(request, next);
            return parseSearchKeyFromToken(token, request, state);
        } finally {
            state.depth--;
        }
    }

    private SearchTerm parseParenthesizedGroup(ImapRequestLineReader request, ParseState state)
            throws ProtocolException {
        consumeChar(request, '(');
        char next = request.nextChar();
        if (next == ')') {
            throw new ProtocolException("Empty parenthesized search criteria");
        }
        if (isCrOrLf(next)) {
            throw new ProtocolException("Unclosed parenthesis in search criteria");
        }
        if (next == CHR_SPACE) {
            throw new ProtocolException("Unexpected space after '(' in search criteria");
        }

        List<SearchTerm> groupTerms = new ArrayList<>();
        groupTerms.add(parseSearchKey(request, state));

        while (request.nextChar() == CHR_SPACE) {
            char afterSpace = request.consumeAll(CHR_SPACE);
            if (afterSpace == ')') {
                throw new ProtocolException("Unexpected space before ')' in search criteria");
            }
            if (isCrOrLf(afterSpace)) {
                throw new ProtocolException("Unclosed parenthesis in search criteria");
            }
            groupTerms.add(parseSearchKey(request, state));
        }

        if (request.nextChar() != ')') {
            throw new ProtocolException("Expected ')' in search criteria, found " + formatChar(request.nextChar()));
        }
        consumeChar(request, ')');

        char afterClose = request.nextChar();
        if (!isTokenTerminator(afterClose)) {
            throw new ProtocolException("Expected delimiter after ')' in search criteria, found " + formatChar(afterClose));
        }

        return groupTerms.size() == 1
                ? groupTerms.get(0)
                : new AndTerm(groupTerms.toArray(new SearchTerm[0]));
    }

    private String consumeSearchToken(ImapRequestLineReader request, char next) throws ProtocolException {
        if (isAtomSpecial(next) && next != '*') {
            throw new ProtocolException("Unsupported or misplaced character " + formatChar(next) + " in search criteria");
        }
        String token = consumeWordOnly(request, searchTokenCharValidator);
        if (token.isEmpty() || !isTokenTerminator(request.nextChar())) {
            throw new ProtocolException("Invalid character " + formatChar(request.nextChar()) + " in search criteria");
        }
        return token;
    }

    private SearchTerm parseSearchKeyFromToken(String token, ImapRequestLineReader request, ParseState state)
            throws ProtocolException {
        if (SEQUENCE.matcher(token).matches()) {
            return SearchTermBuilder.create(SearchKey.SEQUENCE_SET).addParameter(token).build();
        }
        if (CHARSET_TOKEN.equalsIgnoreCase(token)) {
            throw new ProtocolException("CHARSET clause is only allowed at the beginning of SEARCH criteria");
        }

        final SearchKey key;
        try {
            key = SearchKey.valueOf(token.toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException ex) {
            throw new ProtocolException("Unsupported search key '" + token + '\'', ex);
        }
        if (key == SearchKey.SEQUENCE_SET) {
            throw new ProtocolException("Unsupported search key '" + token + '\'');
        }

        if (key == SearchKey.NOT) {
            consumeRequiredArgumentSpace(request, key);
            return new NotTerm(parseSearchKey(request, state));
        }
        if (key == SearchKey.OR) {
            consumeRequiredArgumentSpace(request, key);
            SearchTerm first = parseSearchKey(request, state);
            consumeRequiredArgumentSpace(request, key);
            SearchTerm second = parseSearchKey(request, state);
            return new OrTerm(first, second);
        }

        SearchTermBuilder builder = SearchTermBuilder.create(key);
        for (int pi = 0; pi < key.getNumberOfParameters(); pi++) {
            consumeRequiredArgumentSpace(request, key);
            handleSearchArg(request, key, builder, state);
        }
        try {
            return builder.build();
        } catch (IllegalArgumentException ex) {
            throw new ProtocolException(ex.getMessage(), ex);
        }
    }

    private void consumeRequiredArgumentSpace(ImapRequestLineReader request, SearchKey key) throws ProtocolException {
        if (request.nextChar() != CHR_SPACE) {
            throw new ProtocolException("Missing argument for " + key);
        }
        char argNext = request.consumeAll(CHR_SPACE);
        if (isCrOrLf(argNext) || argNext == ')') {
            throw new ProtocolException("Missing argument for " + key);
        }
    }

    private void handleSearchArg(ImapRequestLineReader request, SearchKey key,
                                 SearchTermBuilder searchTermBuilder, ParseState state) throws ProtocolException {
        String paramValue;
        switch (key.getArgDataFormat()) {
            case STRING:
                paramValue = searchString(request, state);
                break;
            case ATOM:
                paramValue = atomOnly(request);
                if (paramValue.isEmpty() || !isTokenTerminator(request.nextChar())) {
                    throw new ProtocolException("Invalid character " + formatChar(request.nextChar())
                            + " in argument of " + key);
                }
                break;
            case SEQUENCE_SET: {
                char next = request.nextChar();
                if (next == '"' || next == '{') {
                    throw new ProtocolException("Invalid sequence-set argument for " + key);
                }
                paramValue = consumeWordOnly(request, searchTokenCharValidator);
                if (!SEQUENCE.matcher(paramValue).matches() || !isTokenTerminator(request.nextChar())) {
                    throw new ProtocolException("Invalid sequence-set '" + paramValue + "' in argument of " + key);
                }
                break;
            }
            case NUMBER:
                paramValue = consumeWordOnly(request, DECIMAL_DIGIT_CHAR_VALIDATOR);
                if (paramValue.isEmpty() || !isTokenTerminator(request.nextChar())) {
                    throw new ProtocolException("Invalid number argument for " + key);
                }
                // RFC 3501 §9: number = 1*DIGIT (0 <= n < 4,294,967,296)
                parseUnsigned32BitNumber(paramValue);
                break;
            case DATE: {
                char next = request.nextChar();
                if (next == '"') {
                    paramValue = consumeQuoted(request);
                    validateQuotedOrLiteralDelimiter(request);
                } else {
                    paramValue = consumeWordOnly(request, astringCharValidator);
                    if (paramValue.isEmpty() || !isTokenTerminator(request.nextChar())) {
                        throw new ProtocolException("Invalid date argument for " + key);
                    }
                }
                break;
            }
            default:
                throw new IllegalStateException("Argument type " + key.getArgDataFormat()
                        + " not implemented for key " + key);
        }
        searchTermBuilder.addParameter(paramValue);
    }

    private String searchString(ImapRequestLineReader request, ParseState state) throws ProtocolException {
        char next = request.nextChar();
        switch (next) {
            case '"': {
                String value = consumeQuoted(request);
                validateQuotedOrLiteralDelimiter(request);
                return value;
            }
            case '{': {
                if (state.unsupportedCharset != null) {
                    LiteralHeader header = parseLiteralHeader(request, MAX_TOKEN_LENGTH);
                    if (header.synchronizedLiteral) {
                        throw new UnsupportedCharsetException(state.unsupportedCharset);
                    }
                    discardLiteralPayload(request, header);
                    validateQuotedOrLiteralDelimiter(request);
                    return "";
                }
                String value = new String(consumeLiteralAsBytes(request, MAX_TOKEN_LENGTH), state.charset);
                validateQuotedOrLiteralDelimiter(request);
                return value;
            }
            default: {
                // RFC 3501 §9: astring = 1*ASTRING-CHAR / string
                String value = consumeWordOnly(request, astringCharValidator);
                if (value.isEmpty() || !isTokenTerminator(request.nextChar())) {
                    throw new ProtocolException("Missing or invalid search argument at "
                            + formatChar(request.nextChar()));
                }
                return value;
            }
        }
    }

    private static boolean isTokenTerminator(char c) {
        return c == ' ' || c == ')' || c == '\r' || c == '\n';
    }

    static String formatChar(char c) {
        if (c < 0x20 || c >= 0x7f) {
            return String.format("0x%02x", (int) c);
        }
        return "'" + c + "'";
    }

    /**
     * An atom, or a sequence-set where '*' stands for the largest number in use.
     */
    private class SearchTokenCharValidator extends AtomCharValidator {
        @Override
        public boolean isValid(char chr) {
            return chr == '*' || super.isValid(chr);
        }
    }
}
