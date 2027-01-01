package com.icegreen.greenmail.imap.commands;

import com.icegreen.greenmail.imap.ImapRequestLineReader;
import com.icegreen.greenmail.imap.ProtocolException;
import com.icegreen.greenmail.store.MessageFlags;
import jakarta.mail.Flags;
import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.nio.charset.StandardCharsets;
import java.util.Calendar;
import java.util.Date;
import java.util.GregorianCalendar;
import java.util.TimeZone;

import static com.icegreen.greenmail.imap.commands.ImapCommandTestSupport.readerOf;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

public class CommandParserTest {
    @Test
    public void isCrOrLfIdentifiesLineBreakCharacters() {
        assertThat(CommandParser.isCrOrLf('\n')).isTrue();
        assertThat(CommandParser.isCrOrLf('\r')).isTrue();
        assertThat(CommandParser.isCrOrLf('\t')).isFalse();
    }

    @Test
    public void consumeQuotedParsesRegularContent() throws ProtocolException {
        assertThat(consumeQuoted("\"hello world\"\r\n")).isEqualTo("hello world");
        assertThat(consumeQuoted("\"a\\\"b\"\r\n")).isEqualTo("a\"b");
    }

    @Test
    public void consumeQuotedRejectsEmbeddedCr() {
        assertThatThrownBy(() -> consumeQuoted("\"a\rb\"\r\n"))
            .isInstanceOf(ProtocolException.class);
    }

    @Test
    public void consumeQuotedRejectsEmbeddedLf() {
        assertThatThrownBy(() -> consumeQuoted("\"INBOX\r\n* 9 EXISTS\"\r\n"))
            .isInstanceOf(ProtocolException.class);
    }

    @Test
    public void consumeQuotedRejectsNulAndEnforcesMaxTokenLength() throws ProtocolException {
        assertThatThrownBy(() -> consumeQuoted("\"a\0b\"\r\n"))
            .isInstanceOf(ProtocolException.class);

        String maxLen = "a".repeat(CommandParser.MAX_TOKEN_LENGTH);
        assertThat(consumeQuoted('"' + maxLen + "\"\r\n")).hasSize(CommandParser.MAX_TOKEN_LENGTH);

        String overLen = "a".repeat(CommandParser.MAX_TOKEN_LENGTH + 1);
        assertThatThrownBy(() -> consumeQuoted('"' + overLen + "\"\r\n"))
            .isInstanceOf(ProtocolException.class);
    }

    @Test
    public void consumeWordAndAtomOnlyEnforceMaxTokenLength() throws ProtocolException {
        String maxLen = "a".repeat(CommandParser.MAX_TOKEN_LENGTH);
        assertThat(new CommandParser().atom(readerOf(maxLen + "\r\n"))).hasSize(CommandParser.MAX_TOKEN_LENGTH);

        String overLen = "a".repeat(CommandParser.MAX_TOKEN_LENGTH + 1);
        assertThatThrownBy(() -> new CommandParser().atom(readerOf(overLen + "\r\n")))
            .isInstanceOf(ProtocolException.class);
        assertThatThrownBy(() -> new CommandParser().atomOnly(readerOf(overLen + "\r\n")))
            .isInstanceOf(ProtocolException.class);
    }

    @Test
    public void astringAndTagAllowRightBracketWhileAtomRejectsIt() throws ProtocolException {
        CommandParser parser = new CommandParser();
        assertThat(parser.astring(readerOf("[Gmail]\r\n"))).isEqualTo("[Gmail]");
        assertThat(parser.tag(readerOf("a]1 NOOP\r\n"))).isEqualTo("a]1");
        assertThatThrownBy(() -> parser.atom(readerOf("[Gmail]\r\n")))
            .isInstanceOf(ProtocolException.class);
        assertThatThrownBy(() -> parser.tag(readerOf("a+1 NOOP\r\n")))
            .isInstanceOf(ProtocolException.class);
    }

    @Test
    public void stringAcceptsQuotedAndLiteralAndRejectsUnquotedWords() throws ProtocolException {
        CommandParser parser = new CommandParser();
        assertThat(parser.string(readerOf("\"hello\"\r\n"), StandardCharsets.UTF_8)).isEqualTo("hello");

        byte[] utf8 = "ä".getBytes(StandardCharsets.UTF_8);
        byte[] wire = ("{" + utf8.length + "+}\r\n").getBytes(StandardCharsets.US_ASCII);
        ByteArrayOutputStream combined = new ByteArrayOutputStream();
        combined.write(wire, 0, wire.length);
        combined.write(utf8, 0, utf8.length);
        combined.write('\r');
        combined.write('\n');
        ImapRequestLineReader utf8Reader = new ImapRequestLineReader(
            new ByteArrayInputStream(combined.toByteArray()), null);
        assertThat(parser.string(utf8Reader, StandardCharsets.UTF_8)).isEqualTo("ä");

        assertThatThrownBy(() -> parser.string(readerOf("unquoted\r\n"), StandardCharsets.UTF_8))
            .isInstanceOf(ProtocolException.class);
    }

    @Test
    public void tabCharacterIsRejectedInsteadOfReturningEmptyToken() {
        CommandParser parser = new CommandParser();
        assertThatThrownBy(() -> parser.tag(readerOf("a1\tNOOP\r\n")))
            .isInstanceOf(ProtocolException.class);
        assertThatThrownBy(() -> parser.atom(readerOf("foo\tbar\r\n")))
            .isInstanceOf(ProtocolException.class);
        assertThatThrownBy(() -> parser.astring(readerOf("foo\tbar\r\n")))
            .isInstanceOf(ProtocolException.class);
        assertThatThrownBy(() -> parser.astring(readerOf("\t\r\n")))
            .isInstanceOf(ProtocolException.class);
    }

    @Test
    public void quotedAndLiteralArgumentsRequireFollowingDelimiter() throws ProtocolException {
        CommandParser parser = new CommandParser();
        assertThat(parser.astring(readerOf("\"user\" pass\r\n"))).isEqualTo("user");
        assertThat(parser.astring(readerOf("\"user\")\r\n"))).isEqualTo("user");
        assertThat(parser.astring(readerOf("{4+}\r\nuser pass\r\n"))).isEqualTo("user");
        assertThat(parser.astring(readerOf("{4+}\r\nuser)\r\n"))).isEqualTo("user");

        assertThatThrownBy(() -> parser.astring(readerOf("\"user\"pass\r\n")))
            .isInstanceOf(ProtocolException.class);
        assertThatThrownBy(() -> parser.astring(readerOf("{4+}\r\nuserpass\r\n")))
            .isInstanceOf(ProtocolException.class);
        assertThatThrownBy(() -> parser.string(readerOf("\"a\"b\r\n"), StandardCharsets.US_ASCII))
            .isInstanceOf(ProtocolException.class);
        assertThatThrownBy(() -> parser.nstring(readerOf("\"a\"b\r\n")))
            .isInstanceOf(ProtocolException.class);
    }

    private static String consumeQuoted(String line) throws ProtocolException {
        return new CommandParser().consumeQuoted(readerOf(line));
    }

    @Test
    public void consumeLiteralParsesRegularContent() throws ProtocolException {
        assertThat(consumeLiteral("{5+}\r\nhello")).isEqualTo("hello");
        assertThat(consumeLiteral("{0+}\r\n")).isEmpty();
    }

    @Test
    public void consumeLiteralSendsContinuationRequestForSynchronizingLiterals() throws ProtocolException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ImapRequestLineReader reader = readerOf("{5}\r\nhello", out);
        assertThat(new CommandParser().consumeLiteral(reader)).isEqualTo("hello");
        assertThat(out.toString(StandardCharsets.US_ASCII)).isEqualTo("+ OK\r\n");

        ByteArrayOutputStream emptyOut = new ByteArrayOutputStream();
        ImapRequestLineReader emptyReader = readerOf("{0}\r\n", emptyOut);
        assertThat(new CommandParser().consumeLiteral(emptyReader)).isEmpty();
        assertThat(emptyOut.toString(StandardCharsets.US_ASCII)).isEqualTo("+ OK\r\n");
    }

    @Test
    public void consumeLiteralMalformedHeaderDoesNotConsumeFollowingLine() throws ProtocolException {
        for (String malformed : new String[]{
            "{5\r\n",
            "{bad}\r\n",
            "{+}\r\n",
            "{}\r\n",
            "{-1+}\r\n",
            "{1a+}\r\n",
            "{5+x}\r\n",
            "{5}extra\r\n",
            "{9999999999}\r\n",
            "{99999999999}\r\n"
        }) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            ImapRequestLineReader reader = readerOf(malformed + "NEXT\r\n", out);
            assertThatThrownBy(() -> new CommandParser().consumeLiteral(reader))
                .as("expected ProtocolException for %s", malformed.trim())
                .isInstanceOf(ProtocolException.class);
            assertThat(out.size()).as("no continuation request for malformed %s", malformed.trim()).isZero();
            reader.consumeLine();
            assertThat(reader.nextChar()).as("next line preserved after %s", malformed.trim()).isEqualTo('N');
        }
    }

    @Test
    public void consumeLiteralEnforcesSizeCapsForSynchronizingAndNonSynchronizingLiterals() {
        int overTokenCap = CommandParser.MAX_TOKEN_LENGTH + 1;
        ByteArrayOutputStream syncOut = new ByteArrayOutputStream();
        ImapRequestLineReader syncReader = readerOf("{" + overTokenCap + "}\r\n", syncOut);
        assertThatThrownBy(() -> new CommandParser().consumeLiteral(syncReader))
            .isInstanceOf(ProtocolException.class)
            .satisfies(ex -> assertThat(((ProtocolException) ex).isCloseConnection()).isFalse());
        assertThat(syncOut.size()).isZero();

        ImapRequestLineReader nonSyncReader = readerOf("{" + overTokenCap + "+}\r\n");
        assertThatThrownBy(() -> new CommandParser().consumeLiteral(nonSyncReader))
            .isInstanceOf(ProtocolException.class)
            .satisfies(ex -> assertThat(((ProtocolException) ex).isCloseConnection()).isTrue());

        int overLiteralCap = CommandParser.MAX_LITERAL_SIZE + 1;
        ByteArrayOutputStream syncBytesOut = new ByteArrayOutputStream();
        ImapRequestLineReader syncBytesReader = readerOf("{" + overLiteralCap + "}\r\n", syncBytesOut);
        assertThatThrownBy(() -> new CommandParser().consumeLiteralAsBytes(syncBytesReader))
            .isInstanceOf(ProtocolException.class)
            .satisfies(ex -> assertThat(((ProtocolException) ex).isCloseConnection()).isFalse());
        assertThat(syncBytesOut.size()).isZero();

        ImapRequestLineReader nonSyncBytesReader = readerOf("{" + overLiteralCap + "+}\r\n");
        assertThatThrownBy(() -> new CommandParser().consumeLiteralAsBytes(nonSyncBytesReader))
            .isInstanceOf(ProtocolException.class)
            .satisfies(ex -> assertThat(((ProtocolException) ex).isCloseConnection()).isTrue());
    }

    @Test
    public void consumeLiteralAsBytesTruncatedBelowCapDoesNotReserveUpfrontMemory() {
        long usedBefore = usedMemory();
        ImapRequestLineReader reader = readerOf("{5000000+}\r\n");
        assertThatThrownBy(() -> new CommandParser().consumeLiteralAsBytes(reader))
            .isInstanceOf(ProtocolException.class)
            .hasCauseInstanceOf(EOFException.class);
        assertThat(usedMemory() - usedBefore).isLessThan(10L * 1024 * 1024);
    }

    @Test
    public void consumeLiteralReadsPayloadLargerThanOneChunk() throws ProtocolException {
        StringBuilder payload = new StringBuilder();
        for (int i = 0; i < 20000; i++) {
            payload.append((char) ('a' + i % 26));
        }
        assertThat(consumeLiteral("{" + payload.length() + "+}\r\n" + payload))
            .isEqualTo(payload.toString());
    }

    /**
     * A literal carries 8-bit protocol data, so every announced octet must reach the value
     * as itself. Decoding with a multi byte charset maps octets that do not form a valid
     * sequence to the replacement character, which also makes distinct payloads equal.
     */
    @Test
    public void consumeLiteralKeepsEightBitOctets() throws ProtocolException {
        assertThat(consumeLiteral("{2+}\r\n\u00e4\u00fc")).isEqualTo("\u00e4\u00fc");
        assertThat(consumeLiteral("{1+}\r\n\u00e4")).isNotEqualTo(consumeLiteral("{1+}\r\n\u00fc"));
    }

    @Test
    public void consumeLiteralRejectsMissingOctetCount() {
        assertThatThrownBy(() -> consumeLiteral("{+}\r\n"))
            .isInstanceOf(ProtocolException.class);
    }

    @Test
    public void consumeLiteralRejectsNegativeOctetCount() {
        assertThatThrownBy(() -> consumeLiteral("{-1+}\r\n"))
            .isInstanceOf(ProtocolException.class);
    }

    @Test
    public void consumeLiteralRejectsNonNumericOctetCount() {
        assertThatThrownBy(() -> consumeLiteral("{1a+}\r\n"))
            .isInstanceOf(ProtocolException.class);
    }

    @Test
    public void consumeLiteralRejectsOutOfRangeOctetCount() {
        assertThatThrownBy(() -> consumeLiteral("{9999999999+}\r\n"))
            .isInstanceOf(ProtocolException.class);
    }

    /**
     * An announced octet count must not size a buffer on its own: the reader has to fail on the
     * truncated payload rather than reserve the announced amount of memory up front.
     */
    @Test
    public void consumeLiteralDoesNotReserveMemoryForAnAnnouncedPayload() {
        long usedBefore = usedMemory();
        assertThatThrownBy(() -> consumeLiteral("{1000000000+}\r\n"))
            .isInstanceOf(ProtocolException.class);
        assertThat(usedMemory() - usedBefore).isLessThan(100L * 1024 * 1024);
    }

    private static long usedMemory() {
        Runtime runtime = Runtime.getRuntime();
        return runtime.totalMemory() - runtime.freeMemory();
    }

    @Test
    public void consumeLongRejectsMissingNumber() {
        assertThatThrownBy(() -> consumeLong(">\r\n"))
            .isInstanceOf(ProtocolException.class);
    }

    @Test
    public void consumeLongRejectsOutOfRangeNumber() {
        assertThatThrownBy(() -> consumeLong("99999999999999999999\r\n"))
            .isInstanceOf(ProtocolException.class);
    }

    @Test
    public void parseIdRangeRejectsOutOfRangeNumber() {
        assertThatThrownBy(() -> parseIdRange("99999999999999999999\r\n"))
            .isInstanceOf(ProtocolException.class);
        assertThatThrownBy(() -> parseIdRange("4294967296\r\n"))
            .isInstanceOf(ProtocolException.class);
        assertThatThrownBy(() -> parseIdRange(Long.MAX_VALUE + "\r\n"))
            .isInstanceOf(ProtocolException.class);
    }

    @Test
    public void parseIdRangeRejectsZeroAndLeadingZero() {
        assertThatThrownBy(() -> parseIdRange("0\r\n"))
            .isInstanceOf(ProtocolException.class);
        assertThatThrownBy(() -> parseIdRange("01\r\n"))
            .isInstanceOf(ProtocolException.class);
    }

    @Test
    public void nstringAcceptsNilCaseInsensitively() throws ProtocolException {
        assertThat(nstring("NIL\r\n")).isNull();
        assertThat(nstring("nil\r\n")).isNull();
        assertThat(nstring("Nil\r\n")).isNull();
        assertThat(nstring("\"hello\"\r\n")).isEqualTo("hello");
        assertThatThrownBy(() -> nstring("other\r\n"))
            .isInstanceOf(ProtocolException.class);
    }

    private static String nstring(String line) throws ProtocolException {
        return new CommandParser().nstring(readerOf(line));
    }

    @Test
    public void parseIdRangeRejectsMalformedRange() {
        assertThatThrownBy(() -> parseIdRange("1:\r\n"))
            .isInstanceOf(ProtocolException.class);
    }

    @Test
    public void parseIdRangeRejectsEmptyRangeInList() {
        assertThatThrownBy(() -> parseIdRange("1,,2\r\n"))
            .isInstanceOf(ProtocolException.class);
        assertThatThrownBy(() -> parseIdRange(",1\r\n"))
            .isInstanceOf(ProtocolException.class);
        assertThatThrownBy(() -> parseIdRange("1,\r\n"))
            .isInstanceOf(ProtocolException.class);
        assertThatThrownBy(() -> parseIdRange("1:2:3\r\n"))
            .isInstanceOf(ProtocolException.class);
    }

    @Test
    public void parseIdRangeParsesRegularContent() throws ProtocolException {
        IdRange[] ranges = parseIdRange("1,5:3,*:4,4294967295:*\r\n");
        assertThat(ranges).containsExactly(
            new IdRange(1L),
            new IdRange(3L, 5L),
            new IdRange(4L, IdRange.VALUE_WILDCARD),
            new IdRange(IdRange.MAX_NZ_NUMBER, IdRange.VALUE_WILDCARD)
        );
    }

    @Test
    public void dateTimeParsesNoonHourInTwentyFourHourFormat() throws ProtocolException {
        // RFC 3501 date-time uses a 24-hour clock, so 12:33:30 must stay noon.
        // With the 12-hour hh field it was shifted to 00:33:30 (midnight), the #211 symptom.
        Date parsed = dateTime("\"18-Jul-2017 12:33:30 +0000\"\r\n");

        Calendar expected = new GregorianCalendar(TimeZone.getTimeZone("UTC"));
        expected.clear();
        expected.set(2017, Calendar.JULY, 18, 12, 33, 30);
        assertThat(parsed).isEqualTo(expected.getTime());
    }

    @Test
    public void dateTimeParsesSpacePaddedZeroPaddedUnpaddedDaysLeapDayAndNegativeZeroOffset() throws ProtocolException {
        Calendar expected = new GregorianCalendar(TimeZone.getTimeZone("UTC"));
        expected.clear();
        // 7-Feb-1994 21:52:25 -0800 == 8-Feb-1994 05:52:25 UTC
        expected.set(1994, Calendar.FEBRUARY, 8, 5, 52, 25);

        assertThat(dateTime("\" 7-Feb-1994 21:52:25 -0800\"\r\n")).isEqualTo(expected.getTime());
        assertThat(dateTime("\"07-Feb-1994 21:52:25 -0800\"\r\n")).isEqualTo(expected.getTime());
        assertThat(dateTime("\"7-Feb-1994 21:52:25 -0800\"\r\n")).isEqualTo(expected.getTime());
        assertThat(dateTime("\" 7-FEB-1994 21:52:25 -0800\"\r\n")).isEqualTo(expected.getTime());

        Calendar leap = new GregorianCalendar(TimeZone.getTimeZone("UTC"));
        leap.clear();
        leap.set(2020, Calendar.FEBRUARY, 29, 0, 0, 0);
        assertThat(dateTime("\"29-Feb-2020 00:00:00 -0000\"\r\n")).isEqualTo(leap.getTime());
    }

    @Test
    public void dateTimeRejectsInvalidCalendarDatesTimesOffsetsAndTrailingJunk() {
        for (String invalid : new String[]{
            "18-Jul-2017 12:33:30 +0000\r\n",
            "\"31-Feb-2017 12:00:00 +0000\"\r\n",
            "\"29-Feb-2019 12:00:00 +0000\"\r\n",
            "\"00-Jul-2017 12:00:00 +0000\"\r\n",
            "\" 0-Jul-2017 12:00:00 +0000\"\r\n",
            "\"  7-Feb-1994 21:52:25 -0800\"\r\n",
            "\"18-Foo-2017 12:00:00 +0000\"\r\n",
            "\"18-Jul-17 12:00:00 +0000\"\r\n",
            "\"18-Jul-2017 24:00:00 +0000\"\r\n",
            "\"18-Jul-2017 12:60:00 +0000\"\r\n",
            "\"18-Jul-2017 12:00:60 +0000\"\r\n",
            "\"18-Jul-2017 12:33:30 +0099\"\r\n",
            "\"18-Jul-2017 12:33:30 +9999\"\r\n",
            "\"18-Jul-2017 12:33:30 +1900\"\r\n",
            "\"18-Jul-2017 12:33:30 +0000 extra\"\r\n",
            "\"18-Jul-2017 12:33:30 +0000\"{5+}\r\n"
        }) {
            assertThatThrownBy(() -> dateTime(invalid))
                .as("expected ProtocolException for dateTime %s", invalid.trim())
                .isInstanceOf(ProtocolException.class);
        }
    }

    @Test
    public void numberAndNzNumberEnforceUnsigned32BitBoundsAndRejectStarAndLeadingZeros() throws ProtocolException {
        CommandParser parser = new CommandParser();
        assertThat(parser.number(readerOf("0\r\n"))).isEqualTo(0L);
        assertThat(parser.number(readerOf("01\r\n"))).isEqualTo(1L);
        assertThat(parser.number(readerOf("4294967295\r\n"))).isEqualTo(IdRange.MAX_NZ_NUMBER);

        for (String invalidNum : new String[]{"*", "4294967296", "99999999999999999999", "-1", "12a"}) {
            assertThatThrownBy(() -> parser.number(readerOf(invalidNum + "\r\n")))
                .as("expected ProtocolException for number '%s'", invalidNum)
                .isInstanceOf(ProtocolException.class);
        }

        assertThat(parser.nzNumber(readerOf("1\r\n"))).isEqualTo(1L);
        assertThat(parser.nzNumber(readerOf("4294967295\r\n"))).isEqualTo(IdRange.MAX_NZ_NUMBER);

        for (String invalidNz : new String[]{"0", "01", "0123", "*", "4294967296", "99999999999999999999"}) {
            assertThatThrownBy(() -> parser.nzNumber(readerOf(invalidNz + "\r\n")))
                .as("expected ProtocolException for nzNumber '%s'", invalidNz)
                .isInstanceOf(ProtocolException.class);
        }
    }

    @Test
    public void consumeLongEnforcesMaxTokenLength() {
        String tooManyDigits = "1".repeat(CommandParser.MAX_TOKEN_LENGTH + 1);
        assertThatThrownBy(() -> consumeLong(tooManyDigits + "\r\n"))
            .isInstanceOf(ProtocolException.class);
    }

    @Test
    public void isAtomSpecialIdentifiesRfc3501AtomSpecialsAndCtlChars() {
        CommandParser parser = new CommandParser();

        // Standard specials
        assertThat(parser.isAtomSpecial('(')).isTrue();
        assertThat(parser.isAtomSpecial(')')).isTrue();
        assertThat(parser.isAtomSpecial('{')).isTrue();
        assertThat(parser.isAtomSpecial(' ')).isTrue();
        assertThat(parser.isAtomSpecial('%')).isTrue();
        assertThat(parser.isAtomSpecial('*')).isTrue();
        assertThat(parser.isAtomSpecial('"')).isTrue();
        assertThat(parser.isAtomSpecial(']')).isTrue();
        assertThat(parser.isAtomSpecial('\\')).as("Backslash should be an atom special").isTrue();

        // CTL characters (0x00-0x1F and 0x7F)
        for (int i = 0; i <= 0x1F; i++) {
            assertThat(parser.isAtomSpecial((char) i))
                .as("CTL character 0x%02X should be an atom special", i)
                .isTrue();
        }
        assertThat(parser.isAtomSpecial((char) 0x7F))
            .as("CTL character 0x7F (DEL) should be an atom special")
            .isTrue();

        // Valid atom chars
        assertThat(parser.isAtomSpecial('A')).isFalse();
        assertThat(parser.isAtomSpecial('z')).isFalse();
        assertThat(parser.isAtomSpecial('0')).isFalse();
        assertThat(parser.isAtomSpecial('!')).isFalse();
    }

    @Test
    public void flagListAcceptsValidKeyword() throws ProtocolException {
        Flags flags = flagList("(\\Seen foobar)\r\n");
        assertThat(flags.contains(Flags.Flag.SEEN)).isTrue();
        assertThat(flags.getUserFlags()).containsExactly("foobar");
        // Echoed value stays inside the parenthesized flag list.
        assertThat(MessageFlags.format(flags)).doesNotContain("\"");
    }

    @Test
    public void flagListRejectsKeywordWithQuotedSpecial() {
        assertThatThrownBy(() -> flagList("(\\Seen ab\"cd)\r\n"))
            .isInstanceOf(ProtocolException.class);
    }

    @Test
    public void flagListRejectsKeywordWithBackslash() {
        assertThatThrownBy(() -> flagList("(a\\b)\r\n"))
            .isInstanceOf(ProtocolException.class);
    }

    @Test
    public void flagListRejectsKeywordWithListClose() {
        assertThatThrownBy(() -> flagList("(foo]bar)\r\n"))
            .isInstanceOf(ProtocolException.class);
    }

    @Test
    public void flagListRejectsReadOnlyRecentFlag() {
        assertThatThrownBy(() -> flagList("(\\Recent)\r\n"))
            .isInstanceOf(ProtocolException.class);
        assertThatThrownBy(() -> flagList("(\\Seen \\recent)\r\n"))
            .isInstanceOf(ProtocolException.class);
    }

    @Test
    public void flagListAcceptsEmptyAndMultiFlagLists() throws ProtocolException {
        Flags empty = flagList("()\r\n");
        assertThat(empty.getSystemFlags()).isEmpty();
        assertThat(empty.getUserFlags()).isEmpty();

        Flags multi = flagList("(\\Seen \\Flagged $Forwarded) {5+}\r\n");
        assertThat(multi.contains(Flags.Flag.SEEN)).isTrue();
        assertThat(multi.contains(Flags.Flag.FLAGGED)).isTrue();
        assertThat(multi.getUserFlags()).containsExactly("$Forwarded");
    }

    @Test
    public void flagListRejectsMalformedSyntaxAndUnknownSystemFlags() {
        for (String invalid : new String[]{
            "( \\Seen)\r\n",
            "(\\Seen )\r\n",
            "(\\Seen  \\Deleted)\r\n",
            "( )\r\n",
            "(\\Seen\r\n",
            "(\\Seen))\r\n",
            "(\\Seen)\"18-Jul-2017 12:33:30 +0000\"\r\n",
            "(\\*)\r\n",
            "(\\UnknownSystem)\r\n"
        }) {
            assertThatThrownBy(() -> flagList(invalid))
                .as("expected ProtocolException for flagList %s", invalid.trim())
                .isInstanceOf(ProtocolException.class);
        }
    }

    private static Flags flagList(String input) throws ProtocolException {
        return new CommandParser().flagList(readerOf(input));
    }

    private static Date dateTime(String line) throws ProtocolException {
        return new CommandParser().dateTime(readerOf(line));
    }

    private static IdRange[] parseIdRange(String line) throws ProtocolException {
        return new CommandParser().parseIdRange(readerOf(line));
    }

    private static String consumeLiteral(String line) throws ProtocolException {
        return new CommandParser().consumeLiteral(readerOf(line));
    }

    private static long consumeLong(String line) throws ProtocolException {
        return new CommandParser().consumeLong(readerOf(line));
    }
}
