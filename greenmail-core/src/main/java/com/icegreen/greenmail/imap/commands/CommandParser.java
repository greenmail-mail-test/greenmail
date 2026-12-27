/*
 * Copyright (c) 2014 Wael Chatila / Icegreen Technologies. All Rights Reserved.
 * This software is released under the Apache license 2.0
 * This file has been modified by the copyright holder.
 * Original file can be found at http://james.apache.org
 */
package com.icegreen.greenmail.imap.commands;

import com.icegreen.greenmail.imap.ImapConstants;
import com.icegreen.greenmail.imap.ImapRequestLineReader;
import com.icegreen.greenmail.imap.ProtocolException;
import com.icegreen.greenmail.store.MessageFlags;
import com.icegreen.greenmail.util.EncodingUtil;
import org.eclipse.angus.mail.imap.protocol.BASE64MailboxDecoder;

import jakarta.mail.Flags;

import java.io.ByteArrayOutputStream;
import java.nio.charset.Charset;
import java.text.ParseException;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * @author Darrell DeBoer <darrell@apache.org>
 */
public class CommandParser {
    /**
     * SPACE character
     */
    static final char CHR_SPACE = ' ';
    /**
     * Carriage-Return '\r' character
     */
    static final char CHR_CR = '\r';
    /**
     * Chunk size used when reading a literal payload
     */
    private static final int LITERAL_CHUNK_SIZE = 8192;
    /**
     * Maximum permitted octet count for general/message literals such as APPEND payloads (64 MiB).
     */
    static final int MAX_LITERAL_SIZE = 64 * 1024 * 1024;
    /**
     * Maximum permitted length for non-payload tokens and string literals such as mailbox names,
     * credentials, and search arguments (64 KiB).
     */
    static final int MAX_TOKEN_LENGTH = 64 * 1024;
    /**
     * Maximum number of decimal digits in an RFC 3501 §9 unsigned 32-bit {@code number} (4294967295).
     */
    private static final int MAX_LITERAL_COUNT_DIGITS = 10;

    /**
     * Reads an argument of type "atom" from the request.
     */
    public String atom(ImapRequestLineReader request) throws ProtocolException {
        return consumeWord(request, new AtomCharValidator());
    }

    /**
     * Reads an argument of type "atom" from the request. Stops reading when non-atom chars are read.
     */
    public String atomOnly(ImapRequestLineReader request) throws ProtocolException {
        return consumeWordOnly(request, new AtomCharValidator());
    }

    /**
     * Reads a command "tag" from the request.
     */
    public String tag(ImapRequestLineReader request) throws ProtocolException {
        CharacterValidator validator = new TagCharValidator();
        return consumeWord(request, validator);
    }

    /**
     * Reads an argument of type "astring" from the request.
     * <pre>
     * astring         = 1*ASTRING-CHAR / string
     * ASTRING-CHAR    = ATOM-CHAR / resp-specials
     * </pre>
     */
    public String astring(ImapRequestLineReader request) throws ProtocolException {
        char next = request.nextWordChar();
        switch (next) {
            case '"': {
                String value = consumeQuoted(request);
                validateQuotedOrLiteralDelimiter(request);
                return value;
            }
            case '{': {
                String value = consumeLiteral(request);
                validateQuotedOrLiteralDelimiter(request);
                return value;
            }
            default:
                return consumeWord(request, new AstringCharValidator());
        }
    }

    /**
     * Reads an argument of type "string" from the request.
     * <pre>
     * string          = quoted / literal
     * </pre>
     */
    public String string(ImapRequestLineReader request, Charset charset) throws ProtocolException {
        char next = request.nextWordChar();
        switch (next) {
            case '"': {
                String value = consumeQuoted(request);
                validateQuotedOrLiteralDelimiter(request);
                return value;
            }
            case '{': {
                String value = new String(consumeLiteralAsBytes(request, MAX_TOKEN_LENGTH), charset);
                validateQuotedOrLiteralDelimiter(request);
                return value;
            }
            default:
                throw new ProtocolException("Invalid string value: expected quoted string '\"...\"' or literal '{n} CRLF ...'.");
        }
    }

    /**
     * Reads an argument of type <a href="https://www.rfc-editor.org/rfc/rfc3501#page-88">"nstring"</a> from the request.
     * <pre>
     * nstring         = string / nil
     * nil             = "NIL"
     * </pre>
     */
    public String nstring(ImapRequestLineReader request) throws ProtocolException {
        char next = request.nextWordChar();
        switch (next) {
            case '"': {
                String value = consumeQuoted(request);
                validateQuotedOrLiteralDelimiter(request);
                return value;
            }
            case '{': {
                String value = consumeLiteral(request);
                validateQuotedOrLiteralDelimiter(request);
                return value;
            }
            default:
                String value = consumeWord(request);
                if ("NIL".equalsIgnoreCase(value)) {
                    return null;
                } else {
                    throw new ProtocolException("Invalid nstring value: valid values are '\"...\"', '{12} CRLF *CHAR8', and 'NIL'.");
                }
        }
    }

    /**
     * Reads a "mailbox" argument from the request. Not implemented *exactly* as per spec,
     * since a quoted or literal "inbox" still yeilds "INBOX"
     * (ie still case-insensitive if quoted or literal). I think this makes sense.
     * <p>
     * mailbox         ::= "INBOX" / astring
     * ;; INBOX is case-insensitive.  All case variants of
     * ;; INBOX (e.g. "iNbOx") MUST be interpreted as INBOX
     * ;; not as an astring.
     */
    public String mailbox(ImapRequestLineReader request) throws ProtocolException {
        String mailbox = astring(request);
        if (mailbox.equalsIgnoreCase(ImapConstants.INBOX_NAME)) {
            return ImapConstants.INBOX_NAME;
        } else {
            return BASE64MailboxDecoder.decode(mailbox);
        }
    }

    /**
     * Reads a "date-time" argument from the request.
     */
    public Date dateTime(ImapRequestLineReader request) throws ProtocolException {
        char next = request.nextWordChar();
        String dateString;
        // From https://www.rfc-editor.org/rfc/rfc3501 :
        // date-time       = DQUOTE date-day-fixed "-" date-month "-" date-year
        //                   SP time SP zone DQUOTE
        // zone            = ("+" / "-") 4DIGIT
        if (next == '"') {
            dateString = consumeQuoted(request);
            validateQuotedOrLiteralDelimiter(request);
        } else {
            throw new ProtocolException("DateTime values must be quoted.");
        }

        try {
            // RFC 3501 time is a 24-hour clock (2DIGIT ":" 2DIGIT ":" 2DIGIT), so the hour
            // field must be HH. With the 12-hour hh and no am/pm marker a noon time such as
            // 12:33:30 is parsed as 00:33:30, storing a wrong INTERNALDATE.
            // You can use Z or zzzz
            return new SimpleDateFormat("dd-MMM-yyyy HH:mm:ss Z", Locale.US).parse(dateString);
        } catch (ParseException e) {
            throw new ProtocolException("Invalid date format <" + dateString + ">, should comply to dd-MMM-yyyy HH:mm:ss Z");
        }
    }

    /**
     * Reads the next "word" from the request, comprising all characters up to the next SPACE.
     */
    protected String consumeWord(ImapRequestLineReader request) throws ProtocolException {
        return consumeWord(request, new NoopCharValidator());
    }

    /**
     * Reads the next "word" from the request, comprising all characters up to the next SPACE.
     * Characters are tested by the supplied CharacterValidator, and an exception is thrown
     * if invalid characters are encountered.
     */
    protected String consumeWord(ImapRequestLineReader request,
                                 CharacterValidator validator)
            throws ProtocolException {
        StringBuilder atom = new StringBuilder();

        char next = request.nextWordChar();
        while (!isWhitespace(next)) {
            if (validator.isValid(next)) {
                if (atom.length() >= MAX_TOKEN_LENGTH) {
                    throw new ProtocolException("Token exceeds maximum length of " + MAX_TOKEN_LENGTH + " characters");
                }
                atom.append(next);
                request.consume();
            } else {
                throw new ProtocolException("Invalid character: '" + next + '\'');
            }
            next = request.nextChar();
        }
        return atom.toString();
    }

    /**
     * Reads the next "word from the request, comprising all characters up to the next SPACE.
     * Characters are tested by the supplied CharacterValidator, and
     * if invalid characters are encountered these are not consumed.
     */
    protected String consumeWordOnly(ImapRequestLineReader request,
                                     CharacterValidator validator)
            throws ProtocolException {
        StringBuilder atom = new StringBuilder();

        char next = request.nextWordChar();
        while (!isWhitespace(next)) {
            if (validator.isValid(next)) {
                if (atom.length() >= MAX_TOKEN_LENGTH) {
                    throw new ProtocolException("Token exceeds maximum length of " + MAX_TOKEN_LENGTH + " characters");
                }
                atom.append(next);
                request.consume();
            } else {
                return atom.toString();
            }
            next = request.nextChar();
        }
        return atom.toString();
    }

    private boolean isWhitespace(char next) {
        // RFC 3501 §9 defines SP as 0x20 only; TAB (0x09) is a CTL and must be validated/rejected.
        return next == ' ' || next == '\n' || next == '\r';
    }

    /**
     * Ensures a quoted string or literal argument is followed by a valid token delimiter
     * ({@code SP}, {@code CR}, {@code LF}, or {@code ')'} in parenthesized lists), rejecting
     * glued arguments such as {@code LOGIN "user"pass} or {@code LOGIN {4+}\r\nuserpass}.
     */
    protected void validateQuotedOrLiteralDelimiter(ImapRequestLineReader request)
            throws ProtocolException {
        char next = request.nextChar();
        if (next != ' ' && next != '\r' && next != '\n' && next != ')') {
            throw new ProtocolException("Expected delimiter after string argument, found: '" + next + '\'');
        }
    }

    public long consumeLong(ImapRequestLineReader request) throws ProtocolException {
        StringBuilder atom = new StringBuilder();
        char next = request.nextWordChar();
        while (Character.isDigit(next)) {
            atom.append(next);
            request.consume();
            next = request.nextChar();
        }
        String digits = atom.toString();
        try {
            return Long.parseLong(digits);
        } catch (NumberFormatException ex) {
            throw new ProtocolException("Can not parse '" + digits + "' as number", ex);
        }
    }

    /**
     * Reads an argument of type "literal" from the request, in the format:
     * "{" charCount "}" CRLF *CHAR8
     * Note before calling, the request should be positioned so that nextChar
     * is '{'. Leading whitespace is not skipped in this method.
     * <p>
     * The payload is 8-bit protocol data, so it is decoded octet per character, the way
     * {@link ImapRequestLineReader#nextChar()} reads the rest of the request and the way
     * {@link com.icegreen.greenmail.imap.ImapResponse} writes it back.
     */
    protected String consumeLiteral(ImapRequestLineReader request)
            throws ProtocolException {
        return new String(consumeLiteralAsBytes(request, MAX_TOKEN_LENGTH), EncodingUtil.CHARSET_EIGHT_BIT_ENCODING);
    }

    protected byte[] consumeLiteralAsBytes(ImapRequestLineReader request)
            throws ProtocolException {
        return consumeLiteralAsBytes(request, MAX_LITERAL_SIZE);
    }

    protected byte[] consumeLiteralAsBytes(ImapRequestLineReader request, int maxLiteralSize)
            throws ProtocolException {
        // The 1st character must be '{'
        consumeChar(request, '{');

        StringBuilder digits = new StringBuilder();
        char next = request.nextChar();
        while (next >= '0' && next <= '9') {
            if (digits.length() >= MAX_LITERAL_COUNT_DIGITS) {
                throw new ProtocolException("Literal octet count is out of range");
            }
            digits.append(next);
            request.consume();
            next = request.nextChar();
        }

        // If the number is *not* suffixed with a '+', we *are* using a synchronized literal,
        // and we need to send command continuation request before reading data.
        boolean synchronizedLiteral = true;
        // '+' indicates a non-synchronized literal (no command continuation request)
        if (next == '+') {
            synchronizedLiteral = false;
            request.consume();
            next = request.nextChar();
        }

        if (next != '}') {
            if (digits.length() == 0 && !isCrOrLf(next)) {
                throw new ProtocolException("Can not parse literal octet count starting with '" + next + '\'');
            }
            throw new ProtocolException("Expected '}' at end of literal header, found: '" + next + '\'');
        }

        // Validate octet count BEFORE consuming '}' and CRLF so malformed headers
        // never consume '\n' and desynchronize the following command.
        int size = literalOctetCount(digits.toString(), synchronizedLiteral, maxLiteralSize);

        // Consume the '}' and the newline
        consumeChar(request, '}');
        consumeCRLF(request);

        if (synchronizedLiteral) {
            request.commandContinuationRequest();
        }

        return readLiteral(request, size);
    }

    /**
     * Parses and bounds-checks the octet count of a literal, which RFC 3501 defines as
     * <code>number = 1*DIGIT</code>. A missing, non-numeric, out-of-range, or oversized count is
     * reported as a {@link ProtocolException}. For an oversized non-synchronizing {@code LITERAL+}
     * (RFC 2088 §4), the exception requests closing the connection because the client streams the
     * payload immediately without waiting for a continuation response.
     */
    private int literalOctetCount(String digits, boolean synchronizedLiteral, int maxLiteralSize)
            throws ProtocolException {
        if (digits.isEmpty()) {
            throw new ProtocolException("Invalid literal, octet count is missing");
        }
        long parsed;
        try {
            parsed = Long.parseLong(digits);
        } catch (NumberFormatException ex) {
            throw new ProtocolException("Literal octet count '" + digits + "' is out of range", ex);
        }
        if (parsed > IdRange.MAX_NZ_NUMBER) {
            throw new ProtocolException("Literal octet count '" + digits + "' is out of range",
                    !synchronizedLiteral);
        }
        if (parsed > maxLiteralSize) {
            throw new ProtocolException("Literal octet count " + parsed
                    + " exceeds maximum allowed size of " + maxLiteralSize + " bytes",
                    !synchronizedLiteral);
        }
        return (int) parsed;
    }

    /**
     * Reads the payload of a literal. Larger payloads are read in chunks so that the buffer
     * grows with the octets that really arrive: the octet count is client supplied, and sizing
     * a single buffer from it lets a client reserve arbitrary amounts of memory by announcing
     * a literal it never sends.
     */
    private byte[] readLiteral(ImapRequestLineReader request, int size) throws ProtocolException {
        if (size <= LITERAL_CHUNK_SIZE) {
            byte[] buffer = new byte[size];
            request.read(buffer);
            return buffer;
        }

        ByteArrayOutputStream payload = new ByteArrayOutputStream(LITERAL_CHUNK_SIZE);
        int remaining = size;
        while (remaining > 0) {
            byte[] chunk = new byte[Math.min(remaining, LITERAL_CHUNK_SIZE)];
            request.read(chunk);
            payload.write(chunk, 0, chunk.length);
            remaining -= chunk.length;
        }
        return payload.toByteArray();
    }

    /**
     * Consumes a CRLF from the request.
     * TODO we're being liberal, the spec insists on \r\n for new lines.
     *
     * @param request the imap request
     */
    private void consumeCRLF(ImapRequestLineReader request)
            throws ProtocolException {
        char next = request.nextChar();
        if (next != '\n') {
            consumeChar(request, '\r');
        }
        consumeChar(request, '\n');
    }

    /**
     * Consumes the next character in the request, checking that it matches the
     * expected one. This method should be used when the
     */
    protected void consumeChar(ImapRequestLineReader request, char expected)
            throws ProtocolException {
        char consumed = request.consume();
        if (consumed != expected) {
            throw new ProtocolException("Expected:'" + expected + "' found:'" + consumed + '\'');
        }
    }

    /**
     * Reads a quoted string value from the request.
     */
    protected String consumeQuoted(ImapRequestLineReader request)
            throws ProtocolException {
        // The 1st character must be '"'
        consumeChar(request, '"');

        StringBuilder quoted = new StringBuilder();
        char next = request.nextChar();
        while (next != '"') {
            // RFC 3501 §9: a quoted string is *QUOTED-CHAR, excluding CR, LF, and NUL.
            // Clients must use a literal to carry CR/LF. Note: 8-bit octets (>= 0x80) remain
            // accepted for compatibility with clients sending raw ISO-8859-1/UTF-8 mailbox names.
            if (isCrOrLf(next)) {
                throw new ProtocolException("Invalid character in quoted string: CR and LF are not allowed, use a literal instead");
            }
            if (next == '\0') {
                throw new ProtocolException("Invalid character in quoted string: NUL is not allowed");
            }
            if (next == '\\') {
                request.consume();
                next = request.nextChar();
                if (!isQuotedSpecial(next)) {
                    throw new ProtocolException("Invalid escaped character in quote: '" +
                            next + '\'');
                }
            }
            if (quoted.length() >= MAX_TOKEN_LENGTH) {
                throw new ProtocolException("Quoted string exceeds maximum length of " + MAX_TOKEN_LENGTH + " characters");
            }
            quoted.append(next);
            request.consume();
            next = request.nextChar();
        }

        consumeChar(request, '"');

        return quoted.toString();
    }

    /**
     * Reads a "flags" argument from the request.
     */
    public Flags flagList(ImapRequestLineReader request) throws ProtocolException {
        Flags flags = new Flags();
        request.nextWordChar();
        consumeChar(request, '(');
        CharacterValidator validator = new NoopCharValidator();
        String nextWord = consumeWord(request, validator);
        while (!nextWord.endsWith(")")) {
            setFlag(nextWord, flags);
            nextWord = consumeWord(request, validator);
        }
        // Got the closing ")", may be attached to a word.
        if (nextWord.length() > 1) {
            setFlag(nextWord.substring(0, nextWord.length() - 1), flags);
        }

        return flags;
    }

    public void setFlag(String flagString, Flags flags) throws ProtocolException {
        if (flagString.equalsIgnoreCase(MessageFlags.ANSWERED)) {
            flags.add(Flags.Flag.ANSWERED);
        } else if (flagString.equalsIgnoreCase(MessageFlags.DELETED)) {
            flags.add(Flags.Flag.DELETED);
        } else if (flagString.equalsIgnoreCase(MessageFlags.DRAFT)) {
            flags.add(Flags.Flag.DRAFT);
        } else if (flagString.equalsIgnoreCase(MessageFlags.FLAGGED)) {
            flags.add(Flags.Flag.FLAGGED);
        } else if (flagString.equalsIgnoreCase(MessageFlags.SEEN)) {
            flags.add(Flags.Flag.SEEN);
        } else if (flagString.equalsIgnoreCase(MessageFlags.RECENT)) {
            throw new ProtocolException("\\Recent flag is read-only and cannot be set by client");
        } else {
            // User flag (flag-keyword = atom). Keywords are echoed verbatim in
            // FLAGS/PERMANENTFLAGS/FETCH FLAGS responses, so reject anything that is
            // not a valid atom before it can break the parenthesized flag list.
            flags.add(validateKeyword(flagString));
        }
    }

    private String validateKeyword(String keyword) throws ProtocolException {
        if (keyword.isEmpty()) {
            throw new ProtocolException("Invalid flag keyword: empty");
        }
        for (int i = 0; i < keyword.length(); i++) {
            char chr = keyword.charAt(i);
            if (!isCHAR(chr) || isAtomSpecial(chr) || isQuotedSpecial(chr)) {
                throw new ProtocolException("Invalid flag keyword: '" + keyword + '\'');
            }
        }
        return keyword;
    }

    /**
     * Reads an argument of type "number" from the request.
     */
    public long number(ImapRequestLineReader request) throws ProtocolException {
        String digits = consumeWord(request, new DigitCharValidator());
        try {
            return Long.parseLong(digits);
        } catch (NumberFormatException ex) {
            throw new ProtocolException("Can not parse '" + digits + "' as number", ex);
        }
    }

    /**
     * Reads an argument of type "nznumber" (a non-zero number)
     * (NOTE this isn't strictly as per the spec, since the spec disallows
     * numbers such as "0123" as nzNumbers (although it's ok as a "number".
     * I think the spec is a bit shonky.)
     */
    public long nzNumber(ImapRequestLineReader request) throws ProtocolException {
        long number = number(request);
        if (number == 0) {
            throw new ProtocolException("Zero value not permitted.");
        }
        return number;
    }

    private boolean isCHAR(char chr) {
        return chr >= 0x01 && chr <= 0x7f;
    }

    protected boolean isListWildcard(char chr) {
        return chr == '*' || chr == '%';
    }

    private boolean isQuotedSpecial(char chr) {
        return chr == '"' || chr == '\\';
    }

    /**
     * Checks if character is either CR or LF.
     *
     * @param chr the character
     * @return true, if either CR or LF.
     */
    public static boolean isCrOrLf(final char chr) {
        return '\r' == chr || '\n' == chr;
    }

    /**
     * Escapes the quoted-specials backslash and double-quote so a value can be
     * safely emitted inside an IMAP quoted string (RFC 3501).
     */
    static String escapeQuotedSpecials(String value) {
        return value.replace("\\", "\\\\").replace("\"", "\\\"");
    }

    /**
     * Consumes the request up to and including the eno-of-line.
     *
     * @param request The request
     * @throws ProtocolException If characters are encountered before the endLine.
     */
    public void endLine(ImapRequestLineReader request) throws ProtocolException {
        request.eol();
    }

    /**
     * Reads a "message set" argument, and parses into an IdSet.
     * Currently only supports a single range of values.
     */
    public IdRange[] parseIdRange(ImapRequestLineReader request)
            throws ProtocolException {
        CharacterValidator validator = new MessageSetCharValidator();
        String nextWord = consumeWord(request, validator);

        // IdRange.parseRange raises an unchecked IllegalArgumentException for a malformed
        // (e.g. "1:") or out of range (e.g. more digits than a long holds) message set.
        // That is not caught by CommandTemplate.process, so it would drop the connection
        // instead of failing the command; translate it into a ProtocolException so a
        // tagged BAD is returned, as the sibling number/literal parsers already do.
        try {
            int commaPos = nextWord.indexOf(',');
            if (commaPos == -1) {
                return new IdRange[]{IdRange.parseRange(nextWord)};
            }

            List<IdRange> rangeList = new ArrayList<>();
            int pos = 0;
            while (commaPos != -1) {
                String range = nextWord.substring(pos, commaPos);
                IdRange set = IdRange.parseRange(range);
                rangeList.add(set);

                pos = commaPos + 1;
                commaPos = nextWord.indexOf(',', pos);
            }
            String range = nextWord.substring(pos);
            rangeList.add(IdRange.parseRange(range));
            return rangeList.toArray(new IdRange[0]);
        } catch (IllegalArgumentException ex) {
            throw new ProtocolException("Invalid message set '" + nextWord + '\'', ex);
        }
    }

    /**
     * Provides the ability to ensure characters are part of a permitted set.
     */
    protected interface CharacterValidator {
        /**
         * Validates the supplied character.
         *
         * @param chr The character to validate.
         * @return <code>true</code> if chr is valid, <code>false</code> if not.
         */
        boolean isValid(char chr);
    }

    protected static class NoopCharValidator implements CharacterValidator {
        @Override
        public boolean isValid(char chr) {
            return true;
        }
    }

    protected class AtomCharValidator implements CharacterValidator {
        @Override
        public boolean isValid(char chr) {
            return isCHAR(chr) && !isAtomSpecial(chr);
        }
    }

    /**
     * Validates RFC 3501 §9 {@code ASTRING-CHAR = ATOM-CHAR / resp-specials} ({@code ']'}).
     */
    protected class AstringCharValidator extends AtomCharValidator {
        @Override
        public boolean isValid(char chr) {
            return chr == ']' || super.isValid(chr);
        }
    }

    protected static class DigitCharValidator implements CharacterValidator {
        @Override
        public boolean isValid(char chr) {
            return (chr >= '0' && chr <= '9') ||
                    chr == '*';
        }
    }

    protected boolean isAtomSpecial(final char next) {
        // RFC 3501:
        // atom-specials   = "(" / ")" / "{" / SP / CTL / list-wildcards /
        //                  quoted-specials / resp-specials
        // quoted-specials = DQUOTE / "\"
        // list-wildcards  = "%" / "*"
        // resp-specials   = "]"
        return next == '(' || next == ')' || next == '{'
            || next == ' '                    // SP
            || (next <= 0x1F || next == 0x7F) // CTL
            || isListWildcard(next)
            || isQuotedSpecial(next)
            || next == ']'                    // resp-specials
            ;
    }

    private class TagCharValidator extends AstringCharValidator {
        @Override
        public boolean isValid(char chr) {
            return chr != '+' && super.isValid(chr);
        }
    }

    private static class MessageSetCharValidator implements CharacterValidator {
        @Override
        public boolean isValid(char chr) {
            return Character.isDigit(chr) ||
                    chr == ':' ||
                    chr == '*' ||
                    chr == ',';
        }
    }

}
