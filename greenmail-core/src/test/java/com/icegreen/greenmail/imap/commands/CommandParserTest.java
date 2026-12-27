package com.icegreen.greenmail.imap.commands;

import com.icegreen.greenmail.imap.ImapRequestLineReader;
import com.icegreen.greenmail.imap.ProtocolException;
import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.nio.charset.StandardCharsets;
import java.util.Calendar;
import java.util.Date;
import java.util.GregorianCalendar;
import java.util.TimeZone;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

public class CommandParserTest {
    @Test
    public void test() {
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

    private static String consumeQuoted(String line) throws ProtocolException {
        ByteArrayInputStream in = new ByteArrayInputStream(line.getBytes(StandardCharsets.ISO_8859_1));
        return new CommandParser().consumeQuoted(new ImapRequestLineReader(in, null));
    }

    @Test
    public void consumeLiteralParsesRegularContent() throws ProtocolException {
        assertThat(consumeLiteral("{5+}\r\nhello")).isEqualTo("hello");
        assertThat(consumeLiteral("{0+}\r\n")).isEmpty();
    }

    @Test
    public void consumeLiteralSendsContinuationRequestForSynchronizingLiterals() throws ProtocolException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ImapRequestLineReader reader = new ImapRequestLineReader(
            new ByteArrayInputStream("{5}\r\nhello".getBytes(StandardCharsets.ISO_8859_1)), out);
        assertThat(new CommandParser().consumeLiteral(reader)).isEqualTo("hello");
        assertThat(out.toString(StandardCharsets.US_ASCII)).isEqualTo("+ OK\r\n");

        ByteArrayOutputStream emptyOut = new ByteArrayOutputStream();
        ImapRequestLineReader emptyReader = new ImapRequestLineReader(
            new ByteArrayInputStream("{0}\r\n".getBytes(StandardCharsets.ISO_8859_1)), emptyOut);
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
            ImapRequestLineReader reader = new ImapRequestLineReader(
                new ByteArrayInputStream((malformed + "NEXT\r\n").getBytes(StandardCharsets.ISO_8859_1)), out);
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
        ImapRequestLineReader syncReader = new ImapRequestLineReader(
            new ByteArrayInputStream(("{" + overTokenCap + "}\r\n").getBytes(StandardCharsets.ISO_8859_1)), syncOut);
        assertThatThrownBy(() -> new CommandParser().consumeLiteral(syncReader))
            .isInstanceOf(ProtocolException.class)
            .satisfies(ex -> assertThat(((ProtocolException) ex).isCloseConnection()).isFalse());
        assertThat(syncOut.size()).isZero();

        ImapRequestLineReader nonSyncReader = new ImapRequestLineReader(
            new ByteArrayInputStream(("{" + overTokenCap + "+}\r\n").getBytes(StandardCharsets.ISO_8859_1)), null);
        assertThatThrownBy(() -> new CommandParser().consumeLiteral(nonSyncReader))
            .isInstanceOf(ProtocolException.class)
            .satisfies(ex -> assertThat(((ProtocolException) ex).isCloseConnection()).isTrue());

        int overLiteralCap = CommandParser.MAX_LITERAL_SIZE + 1;
        ByteArrayOutputStream syncBytesOut = new ByteArrayOutputStream();
        ImapRequestLineReader syncBytesReader = new ImapRequestLineReader(
            new ByteArrayInputStream(("{" + overLiteralCap + "}\r\n").getBytes(StandardCharsets.ISO_8859_1)),
            syncBytesOut);
        assertThatThrownBy(() -> new CommandParser().consumeLiteralAsBytes(syncBytesReader))
            .isInstanceOf(ProtocolException.class)
            .satisfies(ex -> assertThat(((ProtocolException) ex).isCloseConnection()).isFalse());
        assertThat(syncBytesOut.size()).isZero();

        ImapRequestLineReader nonSyncBytesReader = new ImapRequestLineReader(
            new ByteArrayInputStream(("{" + overLiteralCap + "+}\r\n").getBytes(StandardCharsets.ISO_8859_1)), null);
        assertThatThrownBy(() -> new CommandParser().consumeLiteralAsBytes(nonSyncBytesReader))
            .isInstanceOf(ProtocolException.class)
            .satisfies(ex -> assertThat(((ProtocolException) ex).isCloseConnection()).isTrue());
    }

    @Test
    public void consumeLiteralAsBytesTruncatedBelowCapDoesNotReserveUpfrontMemory() {
        long usedBefore = usedMemory();
        ImapRequestLineReader reader = new ImapRequestLineReader(
            new ByteArrayInputStream("{5000000+}\r\n".getBytes(StandardCharsets.ISO_8859_1)), null);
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
        ByteArrayInputStream in = new ByteArrayInputStream(line.getBytes(StandardCharsets.ISO_8859_1));
        return new CommandParser().nstring(new ImapRequestLineReader(in, null));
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
    }

    @Test
    public void parseIdRangeParsesRegularContent() throws ProtocolException {
        IdRange[] ranges = parseIdRange("1,3:5\r\n");
        assertThat(ranges).hasSize(2);
        assertThat(ranges[0].getLowVal()).isEqualTo(1L);
        assertThat(ranges[1].getLowVal()).isEqualTo(3L);
        assertThat(ranges[1].getHighVal()).isEqualTo(5L);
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

    private static Date dateTime(String line) throws ProtocolException {
        ByteArrayInputStream in = new ByteArrayInputStream(line.getBytes(StandardCharsets.ISO_8859_1));
        return new CommandParser().dateTime(new ImapRequestLineReader(in, null));
    }

    private static IdRange[] parseIdRange(String line) throws ProtocolException {
        ByteArrayInputStream in = new ByteArrayInputStream(line.getBytes(StandardCharsets.ISO_8859_1));
        return new CommandParser().parseIdRange(new ImapRequestLineReader(in, null));
    }

    private static String consumeLiteral(String line) throws ProtocolException {
        ByteArrayInputStream in = new ByteArrayInputStream(line.getBytes(StandardCharsets.ISO_8859_1));
        return new CommandParser().consumeLiteral(new ImapRequestLineReader(in, null));
    }

    private static long consumeLong(String line) throws ProtocolException {
        ByteArrayInputStream in = new ByteArrayInputStream(line.getBytes(StandardCharsets.ISO_8859_1));
        return new CommandParser().consumeLong(new ImapRequestLineReader(in, null));
    }
}
