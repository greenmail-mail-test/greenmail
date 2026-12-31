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
import java.time.DateTimeException;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.Month;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Date;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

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
     * Pattern for RFC 3501 §9 {@code date-time}:
     * {@code date-day-fixed "-" date-month "-" date-year SP time SP zone}.
     * <p>
     * Design decision: RFC 3501 §9 defines {@code date-day-fixed = (SP DIGIT) / 2DIGIT}
     * (e.g. {@code " 7-Feb-1994"} or {@code "07-Feb-1994"}). We intentionally also tolerate
     * an unpadded single-digit day ({@code "7-Feb-1994"}) for compatibility with lenient
     * IMAP clients and tests, while still strictly validating calendar dates, 4-digit years,
     * 24-hour times, timezone offsets, and rejecting trailing characters.
     */
    private static final Pattern DATE_TIME_PATTERN = Pattern.compile(
            "^( |\\d)?(\\d)-([A-Za-z]{3})-(\\d{4}) (\\d{2}):(\\d{2}):(\\d{2}) ([+-])(\\d{2})(\\d{2})$");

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
     * Reads a "date-time" argument from the request (RFC 3501 §9).
     * <p>
     * Accepts RFC 3501 {@code date-day-fixed} ({@code " 7-Feb-1994"} and {@code "07-Feb-1994"})
     * and, by design, also tolerates unpadded single-digit days ({@code "7-Feb-1994"}) while
     * strictly validating calendar validity, 4-digit year, 24-hour clock, timezone offset, and
     * full-string match without trailing characters.
     */
    public Date dateTime(ImapRequestLineReader request) throws ProtocolException {
        char next = request.nextWordChar();
        String dateString;
        if (next == '"') {
            dateString = consumeQuoted(request);
            validateQuotedOrLiteralDelimiter(request);
        } else {
            throw new ProtocolException("DateTime values must be quoted.");
        }

        Matcher matcher = DATE_TIME_PATTERN.matcher(dateString);
        if (!matcher.matches()) {
            throw new ProtocolException("Invalid date format <" + dateString
                    + ">, expected RFC 3501 date-time (e.g. \"18-Jul-2017 12:33:30 +0000\")");
        }

        String dayFirst = matcher.group(1);
        int day = (dayFirst == null || " ".equals(dayFirst))
                ? Integer.parseInt(matcher.group(2))
                : Integer.parseInt(dayFirst + matcher.group(2));
        Month month = parseDateMonth(matcher.group(3), dateString);
        int year = Integer.parseInt(matcher.group(4));
        int hour = Integer.parseInt(matcher.group(5));
        int minute = Integer.parseInt(matcher.group(6));
        int second = Integer.parseInt(matcher.group(7));
        boolean negativeOffset = "-".equals(matcher.group(8));
        int tzHours = Integer.parseInt(matcher.group(9));
        int tzMinutes = Integer.parseInt(matcher.group(10));

        if (tzMinutes > 59 || tzHours > 18 || (tzHours == 18 && tzMinutes > 0)) {
            throw new ProtocolException("Invalid timezone offset in date-time <" + dateString + '>');
        }

        try {
            LocalDate date = LocalDate.of(year, month, day);
            LocalTime time = LocalTime.of(hour, minute, second);
            int offsetSeconds = (tzHours * 60 + tzMinutes) * 60;
            ZoneOffset offset = ZoneOffset.ofTotalSeconds(negativeOffset ? -offsetSeconds : offsetSeconds);
            return Date.from(OffsetDateTime.of(date, time, offset).toInstant());
        } catch (DateTimeException e) {
            throw new ProtocolException("Invalid date-time value <" + dateString + '>', e);
        }
    }

    private static Month parseDateMonth(String monthText, String fullDateString) throws ProtocolException {
        switch (monthText.toLowerCase(Locale.ROOT)) {
            case "jan":
                return Month.JANUARY;
            case "feb":
                return Month.FEBRUARY;
            case "mar":
                return Month.MARCH;
            case "apr":
                return Month.APRIL;
            case "may":
                return Month.MAY;
            case "jun":
                return Month.JUNE;
            case "jul":
                return Month.JULY;
            case "aug":
                return Month.AUGUST;
            case "sep":
                return Month.SEPTEMBER;
            case "oct":
                return Month.OCTOBER;
            case "nov":
                return Month.NOVEMBER;
            case "dec":
                return Month.DECEMBER;
            default:
                throw new ProtocolException("Invalid month '" + monthText + "' in date-time <" + fullDateString + '>');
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
        while (next >= '0' && next <= '9') {
            if (atom.length() >= MAX_TOKEN_LENGTH) {
                throw new ProtocolException("Number exceeds maximum length of " + MAX_TOKEN_LENGTH + " characters");
            }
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
        LiteralHeader header = parseLiteralHeader(request, maxLiteralSize);
        return readLiteralPayload(request, header);
    }

    /**
     * Parsed header metadata of an RFC 3501 / RFC 2088 literal ({@code {n}} or {@code {n+}}).
     */
    static final class LiteralHeader {
        final int size;
        final boolean synchronizedLiteral;

        LiteralHeader(int size, boolean synchronizedLiteral) {
            this.size = size;
            this.synchronizedLiteral = synchronizedLiteral;
        }
    }

    /**
     * Parses and validates a literal header ({@code "{" number ["+"] "}" CRLF}) up to (but not
     * consuming) the terminating {@code '\n'}. Leaving {@code '\n'} unconsumed allows callers
     * such as {@code APPEND} to reject synchronizing literals before sending {@code "+ OK"} while
     * letting {@link com.icegreen.greenmail.imap.ImapRequestHandler} drain the single line cleanly.
     */
    LiteralHeader parseLiteralHeader(ImapRequestLineReader request, int maxLiteralSize)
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

        // Consume '}' and validate line terminator without consuming '\n' yet.
        consumeChar(request, '}');
        request.eol();

        return new LiteralHeader(size, synchronizedLiteral);
    }

    /**
     * Completes a literal parsed by {@link #parseLiteralHeader(ImapRequestLineReader, int)}:
     * consumes the header's {@code '\n'}, sends {@code "+ OK\r\n"} if synchronizing, and reads
     * the exact payload octets.
     */
    byte[] readLiteralPayload(ImapRequestLineReader request, LiteralHeader header)
            throws ProtocolException {
        consumeChar(request, '\n');
        if (header.synchronizedLiteral) {
            request.commandContinuationRequest();
        }
        return readLiteral(request, header.size);
    }

    /**
     * Consumes the header's {@code '\n'} and drains the payload of a non-synchronizing
     * {@code LITERAL+} in bounded chunks without retaining it in memory (RFC 2088).
     */
    void discardLiteralPayload(ImapRequestLineReader request, LiteralHeader header)
            throws ProtocolException {
        consumeChar(request, '\n');
        discardLiteral(request, header.size);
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

    private void discardLiteral(ImapRequestLineReader request, int size) throws ProtocolException {
        if (size <= 0) {
            return;
        }
        byte[] chunk = new byte[Math.min(size, LITERAL_CHUNK_SIZE)];
        int remaining = size;
        while (remaining > 0) {
            if (remaining < chunk.length) {
                chunk = new byte[remaining];
            }
            request.read(chunk);
            remaining -= chunk.length;
        }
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
     * Reads a "flag-list" argument from the request.
     * <pre>
     * flag-list       = "(" [flag *(SP flag)] ")"
     * </pre>
     */
    public Flags flagList(ImapRequestLineReader request) throws ProtocolException {
        Flags flags = new Flags();
        request.nextWordChar();
        consumeChar(request, '(');

        char next = request.nextChar();
        if (next == ')') {
            request.consume();
            validateFlagListDelimiter(request);
            return flags;
        }

        while (true) {
            if (isCrOrLf(next)) {
                throw new ProtocolException("Unterminated flag list");
            }
            if (next == ' ') {
                throw new ProtocolException("Unexpected space in flag list");
            }
            String flagToken = consumeFlagToken(request);
            setFlag(flagToken, flags);

            next = request.nextChar();
            if (next == ')') {
                request.consume();
                validateFlagListDelimiter(request);
                return flags;
            }
            if (next != ' ') {
                throw new ProtocolException("Expected space or ')' in flag list, found: '" + next + '\'');
            }
            request.consume();
            next = request.nextChar();
        }
    }

    private String consumeFlagToken(ImapRequestLineReader request) throws ProtocolException {
        StringBuilder token = new StringBuilder();
        char next = request.nextChar();
        while (!isWhitespace(next) && next != ')') {
            if (token.length() >= MAX_TOKEN_LENGTH) {
                throw new ProtocolException("Flag token exceeds maximum length of " + MAX_TOKEN_LENGTH + " characters");
            }
            token.append(next);
            request.consume();
            next = request.nextChar();
        }
        return token.toString();
    }

    private void validateFlagListDelimiter(ImapRequestLineReader request) throws ProtocolException {
        char next = request.nextChar();
        if (next != ' ' && next != '\r' && next != '\n') {
            throw new ProtocolException("Expected space or end-of-line after flag list, found: '" + next + '\'');
        }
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
            if (!isCHAR(chr) || isAtomSpecial(chr)) {
                throw new ProtocolException("Invalid flag keyword: '" + keyword + '\'');
            }
        }
        return keyword;
    }

    /**
     * Reads an argument of type "number" from the request (RFC 3501 §9:
     * {@code number = 1*DIGIT}, unsigned 32-bit integer {@code 0 <= n < 4,294,967,296}).
     */
    public long number(ImapRequestLineReader request) throws ProtocolException {
        String digits = consumeWord(request, new DigitCharValidator());
        return parseUnsigned32BitNumber(digits);
    }

    /**
     * Reads an argument of type "nz-number" from the request (RFC 3501 §9:
     * {@code nz-number = digit-nz *DIGIT}, non-zero unsigned 32-bit integer
     * {@code 0 < n < 4,294,967,296} with no leading zero).
     */
    public long nzNumber(ImapRequestLineReader request) throws ProtocolException {
        String digits = consumeWord(request, new DigitCharValidator());
        if (digits.isEmpty() || digits.charAt(0) == '0') {
            throw new ProtocolException("Invalid nz-number '" + digits + "': zero and leading zeros are not permitted.");
        }
        return parseUnsigned32BitNumber(digits);
    }

    protected static long parseUnsigned32BitNumber(String digits) throws ProtocolException {
        long parsed;
        try {
            parsed = Long.parseLong(digits);
        } catch (NumberFormatException ex) {
            throw new ProtocolException("Can not parse '" + digits + "' as number", ex);
        }
        if (parsed > IdRange.MAX_NZ_NUMBER) {
            throw new ProtocolException("Number '" + digits + "' is out of 32-bit range");
        }
        return parsed;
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
     * Reads a comma-separated RFC 3501 §9 {@code sequence-set} argument and parses it into
     * an array of {@link IdRange} instances.
     */
    public IdRange[] parseIdRange(ImapRequestLineReader request)
            throws ProtocolException {
        CharacterValidator validator = new MessageSetCharValidator();
        String nextWord = consumeWord(request, validator);

        // IdRange.parseRangeSequence raises an unchecked IllegalArgumentException for malformed
        // (e.g. "1:", "1,,2") or out-of-range (> 2^32 - 1) sequence sets; translate it into a
        // ProtocolException so a tagged BAD is returned instead of dropping the connection.
        try {
            return IdRange.parseRangeSequence(nextWord).toArray(new IdRange[0]);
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
            return chr >= '0' && chr <= '9';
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
            return (chr >= '0' && chr <= '9') ||
                    chr == ':' ||
                    chr == '*' ||
                    chr == ',';
        }
    }

}
