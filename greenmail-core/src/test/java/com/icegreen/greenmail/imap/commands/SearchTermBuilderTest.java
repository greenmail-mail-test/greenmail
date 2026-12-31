package com.icegreen.greenmail.imap.commands;

import jakarta.mail.MessagingException;
import jakarta.mail.Session;
import jakarta.mail.internet.MimeMessage;
import jakarta.mail.search.SearchTerm;
import org.junit.Test;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.Date;
import java.util.List;
import java.util.TimeZone;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;


public class SearchTermBuilderTest {
    static class Data {
        String uidSeq;
        long[] uidMatching;
        long[] uidNotMatching;

        public Data(String uidSeq, long[] uidMatching, long[] uidNotMatching) {
            this.uidSeq = uidSeq;
            this.uidMatching = uidMatching;
            this.uidNotMatching = uidNotMatching;
        }
    }

    @Test
    public void testUidSearchTerm() {
        Data[] data = new Data[]{
                new Data("1", new long[]{1L}, new long[]{0L, 2L}),
                new Data("1:*", new long[]{1L, 2L}, new long[]{0L}),
                new Data("4:*", new long[]{5L, 10L}, new long[]{3L})
        };
        for (Data d : data) {
            List<IdRange> uidSet = IdRange.parseRangeSequence(d.uidSeq);
            SearchTermBuilder.UidSearchTerm term = new SearchTermBuilder.UidSearchTerm(uidSet);
            for (long uidMatch : d.uidMatching) {
                assertThat(term.match(uidMatch)).as("Expected match for uidseq=" + d.uidSeq + " and uid=" + uidMatch).isTrue();
            }
            for (long uidNoMatch : d.uidNotMatching) {
                assertThat(term.match(uidNoMatch)).as("Expected no match for uidseq=" + d.uidSeq + " and uid=" + uidNoMatch).isFalse();
            }
        }
    }

    @Test
    public void testSentDateUsesHeaderCalendarDate() throws MessagingException {
        // Initialize MimeMessage's shared date formatter before changing the default time zone.
        assertSentDate(null, false, false, false);
        TimeZone previous = TimeZone.getDefault();
        try {
            for (String zone : List.of("UTC", "America/Los_Angeles", "Asia/Ho_Chi_Minh")) {
                TimeZone.setDefault(TimeZone.getTimeZone(zone));
                checkSentDates();
            }
        } finally {
            TimeZone.setDefault(previous);
        }
    }

    private static void checkSentDates() throws MessagingException {
        String date = "Tue, 5 Jan 2010 00:30:00";
        for (String suffix : List.of(" EST", " UTC", " CET", " A", "", " +2000", "+0700",
                " EST (orig 12:00 -0800 PST)")) {
            assertSentDate(date + suffix, true, true, false);
        }
        assertSentDate("Mon, 4 Jan 2010 23:30:00 PST", false, false, true);
        assertSentDate("Tue, 5 Jan 2010 0:5:0 +0700", true, true, false);
        assertSentDate("5 JAN 10 00:30 +0700", true, true, false);
        assertSentDate("5 Jan 110 00:30 +0700", true, true, false);
        assertSentDate("Tue, 5 (a (b \\) c)) Jan 2010 00:30:00 +0700", true, true, false);
        assertSentDate("5 Jan 99 00:30 +0700", "5-Jan-1999", true, true, false);
        assertSentDate("Tue, 5 Jan 2010 00:30:00 +0700", true, true, false);
        assertSentDate("Mon, 4 Jan 2010 23:30:00 -0800", false, false, true);
        assertSentDate("Tue, 5 Jan 2010 00:30:00 GMT", true, true, false);
        assertSentDate("Tue, 5 Jan 2010 00:30:00 +0700 (ICT)", true, true, false);
        assertSentDate("Tue, 5 Jan 2010 00:30:00\r\n +0700", true, true, false);
        assertSentDate("Wed, 6 Jan 2010 00:30:00 +0700", false, true, false);
        assertSentDate(date + " +9999", false, false, false);
        assertSentDate(date + " +9900", false, false, false);
        assertSentDate(date + " +2400", false, false, false);
        assertSentDate(date + " +0760", false, false, false);
        assertSentDate(date + "abcde", false, false, false);
        assertSentDate("\"5 Jan 2010 00:30:00 +0700\"", false, false, false);
        assertSentDate("\"Tue\", 5 Jan 2010 00:30:00 +0700", false, false, false);
        assertSentDate("Tue, 5 Foo 2010 00:30:00 +0000", false, false, false);
        assertSentDate("Thu, 5 Jan 1899 00:30:00 +0000", false, false, false);
        assertSentDate("Wed, 31 Feb 2010 00:30:00 +0000", false, false, false);
        assertSentDate("Tue, 5 Jan 2010 24:30:00 +0000", false, false, false);
        assertSentDate("not a date", false, false, false);
        assertSentDate(date + " +0700 (unclosed", false, false, false);
    }

    @Test
    public void testParseHeaderDate() {
        assertThat(SearchTermBuilder.parseHeaderDate("Tue, 5 Jan 2010 00:30:00 +0700"))
            .isEqualTo(LocalDate.of(2010, 1, 5));
        assertThat(SearchTermBuilder.parseHeaderDate("5 Jan 49 00:30 +0000"))
            .isEqualTo(LocalDate.of(2049, 1, 5));
        assertThat(SearchTermBuilder.parseHeaderDate("5 Jan 50 00:30 +0000"))
            .isEqualTo(LocalDate.of(1950, 1, 5));
        assertThat(SearchTermBuilder.parseHeaderDate("5 Jan 000 00:30 +0000"))
            .isEqualTo(LocalDate.of(1900, 1, 5));
        assertThat(SearchTermBuilder.parseHeaderDate("5 Jan 100 00:30 +0000"))
            .isEqualTo(LocalDate.of(2000, 1, 5));
        assertThat(SearchTermBuilder.parseHeaderDate("5 Jan 110 00:30 +0000"))
            .isEqualTo(LocalDate.of(2010, 1, 5));
        assertThat(SearchTermBuilder.parseHeaderDate("Fri, 5 Jan 1900 00:30:00 +0000"))
            .isEqualTo(LocalDate.of(1900, 1, 5));
        assertThat(SearchTermBuilder.parseHeaderDate("Wed, 29 Feb 2012 23:59:60 +0000"))
            .isEqualTo(LocalDate.of(2012, 2, 29));

        for (String invalid : List.of(
            "",
            "   ",
            "Tue, 5 Jan 0000 00:30:00 +0000",
            "Thu, 5 Jan 1899 00:30:00 +0000",
            "Tue, 5 Jan 10000 00:30:00 +0000",
            "Tue, 5 Jan 2010 00:30:00 +2400",
            "Tue, 5 Jan 2010 00:30:00 +9900",
            "Tue, 5 Jan 2010 00:30:00 -9959",
            "Tue, 5 Jan 2010 00:30:00 +0760",
            "Tue, 5 Jan 2010 00:30:00abcde",
            "\"5 Jan 2010 00:30:00 +0700\"",
            "Tue, 5 Foo 2010 00:30:00 +0000",
            "Mon, 29 Feb 2010 00:30:00 +0000",
            "Wed, 31 Feb 2010 00:30:00 +0000"
        )) {
            assertThat(SearchTermBuilder.parseHeaderDate(invalid))
                .as("expected null for '%s'", invalid)
                .isNull();
        }
        assertThat(SearchTermBuilder.parseHeaderDate(null)).isNull();
    }

    @Test
    public void testSearchDateValidationIsStrict() {
        for (SearchKey key : List.of(SearchKey.SENTON, SearchKey.SENTSINCE, SearchKey.SENTBEFORE,
                SearchKey.ON, SearchKey.SINCE, SearchKey.BEFORE)) {
            assertThat(SearchTermBuilder.create(key).addParameter("5-Jan-2010").build()).isNotNull();
            assertThat(SearchTermBuilder.create(key).addParameter("05-JAN-2010").build()).isNotNull();
            assertThat(SearchTermBuilder.create(key).addParameter("29-Feb-2024").build()).isNotNull();

            for (String invalid : List.of("31-Feb-2010", "29-Feb-2010", "0-Jan-2010", "99-Jan-2010", "5-Jan-2010xyz")) {
                assertThatThrownBy(() -> SearchTermBuilder.create(key).addParameter(invalid).build())
                    .as("expected IllegalArgumentException for %s %s", key, invalid)
                    .isInstanceOf(IllegalArgumentException.class);
            }
        }
    }

    @Test
    public void testSentDateTermEquality() {
        SearchTerm on1 = SearchTermBuilder.create(SearchKey.SENTON).addParameter("5-Jan-2010").build();
        SearchTerm on2 = SearchTermBuilder.create(SearchKey.SENTON).addParameter("05-JAN-2010").build();
        SearchTerm since = SearchTermBuilder.create(SearchKey.SENTSINCE).addParameter("5-Jan-2010").build();
        SearchTerm otherDay = SearchTermBuilder.create(SearchKey.SENTON).addParameter("6-Jan-2010").build();

        assertThat(on1).isEqualTo(on2);
        assertThat(on1).hasSameHashCodeAs(on2);
        assertThat(on1).isNotEqualTo(since);
        assertThat(on1).isNotEqualTo(otherDay);
        assertThat(on1.toString()).contains("ON", "2010-01-05");
    }

    private static void assertSentDate(String header, boolean on, boolean since, boolean before)
            throws MessagingException {
        assertSentDate(header, "5-Jan-2010", on, since, before);
    }

    private static void assertSentDate(String header, String day, boolean on, boolean since, boolean before)
            throws MessagingException {
        MimeMessage message = new MimeMessage((Session) null);
        if (header != null) {
            message.setHeader("Date", header);
        }
        assertThat(SearchTermBuilder.create(SearchKey.SENTON).addParameter(day).build().match(message))
            .as("SENTON for %s in %s", header, ZoneId.systemDefault()).isEqualTo(on);
        assertThat(SearchTermBuilder.create(SearchKey.SENTSINCE).addParameter(day).build().match(message))
            .as("SENTSINCE for %s in %s", header, ZoneId.systemDefault()).isEqualTo(since);
        assertThat(SearchTermBuilder.create(SearchKey.SENTBEFORE).addParameter(day).build().match(message))
            .as("SENTBEFORE for %s in %s", header, ZoneId.systemDefault()).isEqualTo(before);
    }

    @Test
    public void testDaySearchTermOnMidnightDstSpringForward() {
        TimeZone previous = TimeZone.getDefault();
        ZoneId havana = ZoneId.of("America/Havana");
        TimeZone.setDefault(TimeZone.getTimeZone(havana));
        try {
            // In America/Havana, 2024-03-10 springs forward at midnight (00:00 -> 01:00).
            SearchTerm onTerm = SearchTermBuilder.create(SearchKey.ON).addParameter("10-Mar-2024").build();
            SearchTerm sentOnTerm = SearchTermBuilder.create(SearchKey.SENTON).addParameter("10-Mar-2024").build();

            Date prevDayEnd = Date.from(LocalDateTime.of(2024, 3, 9, 23, 59, 59).atZone(havana).toInstant());
            Date dstDayStart = Date.from(LocalDateTime.of(2024, 3, 10, 1, 0, 0).atZone(havana).toInstant());
            Date dstDayEnd = Date.from(LocalDateTime.of(2024, 3, 10, 23, 59, 59).atZone(havana).toInstant());
            Date nextDayMidnight = Date.from(LocalDateTime.of(2024, 3, 11, 0, 0, 0).atZone(havana).toInstant());
            Date nextDayEarly = Date.from(LocalDateTime.of(2024, 3, 11, 0, 30, 0).atZone(havana).toInstant());

            assertThat(onTerm.match(messageWithDates(prevDayEnd, dstDayStart))).isFalse();
            assertThat(onTerm.match(messageWithDates(dstDayStart, prevDayEnd))).isTrue();
            assertThat(onTerm.match(messageWithDates(dstDayEnd, prevDayEnd))).isTrue();
            assertThat(onTerm.match(messageWithDates(nextDayMidnight, dstDayStart))).isFalse();
            assertThat(onTerm.match(messageWithDates(nextDayEarly, dstDayStart))).isFalse();

            assertThat(sentOnTerm.match(messageWithDates(dstDayStart, prevDayEnd))).isFalse();
            assertThat(sentOnTerm.match(messageWithDates(prevDayEnd, dstDayStart))).isTrue();
            assertThat(sentOnTerm.match(messageWithDates(prevDayEnd, dstDayEnd))).isTrue();
            assertThat(sentOnTerm.match(messageWithDates(dstDayStart, nextDayMidnight))).isFalse();
            assertThat(sentOnTerm.match(messageWithDates(dstDayStart, nextDayEarly))).isFalse();
        } finally {
            TimeZone.setDefault(previous);
        }
    }

    @Test
    public void testAddressFieldTermMatchesFormattedAndEncodedHeaders() throws MessagingException {
        // Bare address: matches substrings and exact angle-bracketed addr-spec, not partial <addr> or wrong display name
        MimeMessage bare = messageWithHeader("From", "john@example.com");
        assertThat(addressTerm(SearchKey.FROM, "john@example.com").match(bare)).isTrue();
        assertThat(addressTerm(SearchKey.FROM, "JOHN").match(bare)).isTrue();
        assertThat(addressTerm(SearchKey.FROM, "example.com").match(bare)).isTrue();
        assertThat(addressTerm(SearchKey.FROM, "<john@example.com>").match(bare)).isTrue();
        assertThat(addressTerm(SearchKey.FROM, "").match(bare)).isTrue();
        assertThat(addressTerm(SearchKey.FROM, "<hn@example.com>").match(bare)).isFalse();
        assertThat(addressTerm(SearchKey.FROM, "<").match(bare)).isFalse();
        assertThat(addressTerm(SearchKey.FROM, "Alice <john@example.com>").match(bare)).isFalse();
        assertThat(addressTerm(SearchKey.FROM, "other@example.com").match(bare)).isFalse();

        // Angle-bracketed bare address
        MimeMessage angle = messageWithHeader("From", "<john@example.com>");
        assertThat(addressTerm(SearchKey.FROM, "<john@example.com>").match(angle)).isTrue();
        assertThat(addressTerm(SearchKey.FROM, "john@example.com").match(angle)).isTrue();

        // Quoted ASCII display name
        MimeMessage quotedName = messageWithHeader("From", "\"John Smith\" <john@example.com>");
        assertThat(addressTerm(SearchKey.FROM, "\"John Smith\" <john@example.com>").match(quotedName)).isTrue();
        assertThat(addressTerm(SearchKey.FROM, "\"John Smith\"").match(quotedName)).isTrue();
        assertThat(addressTerm(SearchKey.FROM, "John Smith <john@example.com>").match(quotedName)).isTrue();
        assertThat(addressTerm(SearchKey.FROM, "John Smith").match(quotedName)).isTrue();
        assertThat(addressTerm(SearchKey.FROM, "Alice <john@example.com>").match(quotedName)).isFalse();

        // Unquoted ASCII display name
        MimeMessage unquotedName = messageWithHeader("From", "John Smith <john@example.com>");
        assertThat(addressTerm(SearchKey.FROM, "\"John Smith\" <john@example.com>").match(unquotedName)).isTrue();
        assertThat(addressTerm(SearchKey.FROM, "John Smith <john@example.com>").match(unquotedName)).isTrue();
        assertThat(addressTerm(SearchKey.FROM, "\"John Smith\"").match(unquotedName)).isFalse();
        assertThat(addressTerm(SearchKey.FROM, "Alice <john@example.com>").match(unquotedName)).isFalse();

        // RFC 2047 encoded non-ASCII display names (including cross-charset/encoding and quoted encoded-words)
        MimeMessage utf8Encoded = messageWithHeader("From", "=?UTF-8?Q?M=C3=BCller?= <m@example.com>");
        MimeMessage latin1Encoded = messageWithHeader("From", "=?ISO-8859-1?Q?M=FCller?= <m@example.com>");
        MimeMessage quotedEncodedWithDot = messageWithHeader("From", "\"=?UTF-8?Q?Dr._M=C3=BCller?=\" <m@example.com>");
        for (MimeMessage msg : List.of(utf8Encoded, latin1Encoded)) {
            assertThat(addressTerm(SearchKey.FROM, "Müller").match(msg)).isTrue();
            assertThat(addressTerm(SearchKey.FROM, "MÜLLER").match(msg)).isTrue();
            assertThat(addressTerm(SearchKey.FROM, "Müller <m@example.com>").match(msg)).isTrue();
            assertThat(addressTerm(SearchKey.FROM, "=?UTF-8?Q?M=C3=BCller?= <m@example.com>").match(msg)).isTrue();
            assertThat(addressTerm(SearchKey.FROM, "=?UTF-8?B?TcO8bGxlcg==?= <m@example.com>").match(msg)).isTrue();
            assertThat(addressTerm(SearchKey.FROM, "Other <m@example.com>").match(msg)).isFalse();
        }
        assertThat(addressTerm(SearchKey.FROM, "Dr. Müller").match(quotedEncodedWithDot)).isTrue();
        assertThat(addressTerm(SearchKey.FROM, "Dr. Müller <m@example.com>").match(quotedEncodedWithDot)).isTrue();
        assertThat(addressTerm(SearchKey.FROM, "\"=?UTF-8?Q?Dr._M=C3=BCller?=\" <m@example.com>")
            .match(quotedEncodedWithDot)).isTrue();

        // Escaped quotes inside display name and folded headers
        MimeMessage escapedQuote = messageWithHeader("From", "\"O\\\"Brien, Pat\" <pat@example.com>");
        assertThat(addressTerm(SearchKey.FROM, "O\"Brien").match(escapedQuote)).isTrue();
        assertThat(addressTerm(SearchKey.FROM, "O\"Brien, Pat <pat@example.com>").match(escapedQuote)).isTrue();

        MimeMessage folded = messageWithHeader("From", "John\r\n Smith <john@example.com>");
        assertThat(addressTerm(SearchKey.FROM, "John Smith").match(folded)).isTrue();

        // Missing From header must not fall back to Sender header (RFC 3501 §6.4.4 / §7.4.2)
        MimeMessage senderOnly = messageWithHeader("Sender", "sender@example.com");
        assertThat(addressTerm(SearchKey.FROM, "sender@example.com").match(senderOnly)).isFalse();
        assertThat(addressTerm(SearchKey.FROM, "").match(senderOnly)).isFalse();

        // Malformed From header falls back to raw substring matching without throwing
        MimeMessage malformed = messageWithHeader("From", "\"Unclosed <bad@example.com>");
        assertThat(addressTerm(SearchKey.FROM, "bad@example.com").match(malformed)).isTrue();
        assertThat(addressTerm(SearchKey.FROM, "other@example.com").match(malformed)).isFalse();

        // Recipient headers match independently and TEXT reuses the same address matching
        MimeMessage recipients = new MimeMessage((Session) null);
        recipients.setHeader("To", "=?UTF-8?Q?M=C3=BCller?= <to@example.com>");
        recipients.setHeader("Cc", "<cc@example.com>");
        recipients.setHeader("Bcc", "\"Blind Copy\" <bcc@example.com>");
        assertThat(addressTerm(SearchKey.TO, "Müller <to@example.com>").match(recipients)).isTrue();
        assertThat(addressTerm(SearchKey.CC, "<cc@example.com>").match(recipients)).isTrue();
        assertThat(addressTerm(SearchKey.BCC, "\"Blind Copy\" <bcc@example.com>").match(recipients)).isTrue();
        assertThat(addressTerm(SearchKey.TO, "cc@example.com").match(recipients)).isFalse();
        assertThat(addressTerm(SearchKey.TEXT, "Müller <to@example.com>").match(recipients)).isTrue();
    }

    @Test
    public void testAddressFieldTermEquality() {
        SearchTerm from1 = addressTerm(SearchKey.FROM, "Smith");
        SearchTerm from2 = addressTerm(SearchKey.FROM, "smith");
        SearchTerm to = addressTerm(SearchKey.TO, "Smith");
        SearchTerm other = addressTerm(SearchKey.FROM, "Jones");

        assertThat(from1).isEqualTo(from2);
        assertThat(from1).hasSameHashCodeAs(from2);
        assertThat(from1).isNotEqualTo(to);
        assertThat(from1).isNotEqualTo(other);
        assertThat(from1.toString()).contains("From", "Smith");
    }

    @Test
    public void testKeywordDoesNotMatchSystemFlags() throws MessagingException {
        MimeMessage systemFlagsOnly = new MimeMessage((Session) null);
        systemFlagsOnly.setFlag(jakarta.mail.Flags.Flag.SEEN, true);
        systemFlagsOnly.setFlag(jakarta.mail.Flags.Flag.ANSWERED, true);
        systemFlagsOnly.setFlag(jakarta.mail.Flags.Flag.DELETED, true);
        systemFlagsOnly.setFlag(jakarta.mail.Flags.Flag.DRAFT, true);
        systemFlagsOnly.setFlag(jakarta.mail.Flags.Flag.FLAGGED, true);
        systemFlagsOnly.setFlag(jakarta.mail.Flags.Flag.RECENT, true);

        for (String name : List.of("SEEN", "ANSWERED", "DELETED", "DRAFT", "FLAGGED", "RECENT")) {
            assertThat(SearchTermBuilder.create(SearchKey.KEYWORD).addParameter(name).build().match(systemFlagsOnly))
                .as("KEYWORD %s must not match system flag", name).isFalse();
            assertThat(SearchTermBuilder.create(SearchKey.UNKEYWORD).addParameter(name).build().match(systemFlagsOnly))
                .as("UNKEYWORD %s must match when user keyword is absent", name).isTrue();
        }

        MimeMessage userKeywordSeen = new MimeMessage((Session) null);
        jakarta.mail.Flags userFlags = new jakarta.mail.Flags();
        userFlags.add("SEEN");
        userKeywordSeen.setFlags(userFlags, true);

        assertThat(SearchTermBuilder.create(SearchKey.KEYWORD).addParameter("SEEN").build().match(userKeywordSeen)).isTrue();
        assertThat(SearchTermBuilder.create(SearchKey.KEYWORD).addParameter("seen").build().match(userKeywordSeen)).isTrue();
        assertThat(SearchTermBuilder.create(SearchKey.UNKEYWORD).addParameter("SEEN").build().match(userKeywordSeen)).isFalse();
        assertThat(SearchTermBuilder.create(SearchKey.SEEN).build().match(userKeywordSeen)).isFalse();
    }

    @Test
    public void testHeaderFieldTermSupportsFoldingRfc2047AndEmptyPattern() throws MessagingException {
        MimeMessage msg = new MimeMessage((Session) null);
        msg.setHeader("X-Folded", "hello\r\n world");
        msg.setHeader("X-Encoded", "=?UTF-8?Q?M=C3=BCller?=");
        msg.setHeader("X-Empty", "");

        assertThat(headerTerm("X-Folded", "hello world").match(msg)).isTrue();
        assertThat(headerTerm("x-folded", "HELLO WORLD").match(msg)).isTrue();
        assertThat(headerTerm("X-Encoded", "Müller").match(msg)).isTrue();
        assertThat(headerTerm("X-Encoded", "MÜLLER").match(msg)).isTrue();
        assertThat(headerTerm("X-Encoded", "M=C3=BCller").match(msg)).isTrue();
        assertThat(headerTerm("X-Empty", "").match(msg)).isTrue();
        assertThat(headerTerm("X-Folded", "").match(msg)).isTrue();
        assertThat(headerTerm("X-Absent", "").match(msg)).isFalse();
        assertThat(headerTerm("X-Encoded", "other").match(msg)).isFalse();

        SearchTerm h1 = headerTerm("X-Id", "Ab");
        SearchTerm h2 = headerTerm("x-id", "ab");
        SearchTerm h3 = headerTerm("X-Other", "Ab");
        assertThat(h1).isEqualTo(h2).hasSameHashCodeAs(h2);
        assertThat(h1).isNotEqualTo(h3);
        assertThat(h1.toString()).contains("X-Id", "Ab");
    }

    @Test
    public void testTextSearchesAllHeadersAndBody() throws MessagingException {
        MimeMessage msg = new MimeMessage((Session) null);
        msg.setHeader("Message-ID", "<trace-99@example.com>");
        msg.setHeader("X-Custom-Trace", "alpha\r\n =?UTF-8?Q?M=C3=BCller?=");
        msg.setHeader("Reply-To", "reply@example.com");
        msg.setText("plain body text");

        assertThat(addressTerm(SearchKey.TEXT, "trace-99@example.com").match(msg)).isTrue();
        assertThat(addressTerm(SearchKey.TEXT, "X-Custom-Trace").match(msg)).isTrue();
        assertThat(addressTerm(SearchKey.TEXT, "alpha Müller").match(msg)).isTrue();
        assertThat(addressTerm(SearchKey.TEXT, "MÜLLER").match(msg)).isTrue();
        assertThat(addressTerm(SearchKey.TEXT, "reply@example.com").match(msg)).isTrue();
        assertThat(addressTerm(SearchKey.TEXT, "plain body").match(msg)).isTrue();
        assertThat(addressTerm(SearchKey.TEXT, "not-anywhere").match(msg)).isFalse();
    }

    @Test
    public void testUnsigned32BitSizeTermsAndOperatorKeys() {
        MimeMessage msg = new MimeMessage((Session) null) {
            @Override
            public int getSize() {
                return 100;
            }
        };

        assertThat(SearchTermBuilder.create(SearchKey.LARGER).addParameter("0").build().match(msg)).isTrue();
        assertThat(SearchTermBuilder.create(SearchKey.LARGER).addParameter("99").build().match(msg)).isTrue();
        assertThat(SearchTermBuilder.create(SearchKey.LARGER).addParameter("100").build().match(msg)).isFalse();
        assertThat(SearchTermBuilder.create(SearchKey.LARGER).addParameter("2147483648").build().match(msg)).isFalse();
        assertThat(SearchTermBuilder.create(SearchKey.LARGER).addParameter("4294967295").build().match(msg)).isFalse();

        assertThat(SearchTermBuilder.create(SearchKey.SMALLER).addParameter("0").build().match(msg)).isFalse();
        assertThat(SearchTermBuilder.create(SearchKey.SMALLER).addParameter("100").build().match(msg)).isFalse();
        assertThat(SearchTermBuilder.create(SearchKey.SMALLER).addParameter("101").build().match(msg)).isTrue();
        assertThat(SearchTermBuilder.create(SearchKey.SMALLER).addParameter("2147483648").build().match(msg)).isTrue();
        assertThat(SearchTermBuilder.create(SearchKey.SMALLER).addParameter("4294967295").build().match(msg)).isTrue();

        assertThatThrownBy(() -> SearchTermBuilder.create(SearchKey.LARGER).addParameter("-1").build())
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> SearchTermBuilder.create(SearchKey.SMALLER).addParameter("4294967296").build())
            .isInstanceOf(IllegalArgumentException.class);

        assertThat(SearchKey.NOT.isOperator()).isTrue();
        assertThat(SearchKey.OR.isOperator()).isTrue();
        assertThatThrownBy(() -> SearchTermBuilder.create(SearchKey.NOT))
            .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> SearchTermBuilder.create(SearchKey.OR))
            .isInstanceOf(IllegalStateException.class);
    }

    private static SearchTerm headerTerm(String name, String pattern) {
        return SearchTermBuilder.create(SearchKey.HEADER).addParameter(name).addParameter(pattern).build();
    }

    private static SearchTerm addressTerm(SearchKey key, String pattern) {
        return SearchTermBuilder.create(key).addParameter(pattern).build();
    }

    private static MimeMessage messageWithHeader(String name, String value) throws MessagingException {
        MimeMessage message = new MimeMessage((Session) null);
        message.setHeader(name, value);
        return message;
    }

    private static MimeMessage messageWithDates(Date receivedDate, Date sentDate) {
        return new MimeMessage((Session) null) {
            @Override
            public Date getReceivedDate() {
                return receivedDate;
            }

            @Override
            public Date getSentDate() {
                return sentDate;
            }
        };
    }
}
