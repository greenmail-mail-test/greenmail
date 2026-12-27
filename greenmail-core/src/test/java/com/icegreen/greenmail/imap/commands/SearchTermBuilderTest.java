package com.icegreen.greenmail.imap.commands;

import jakarta.mail.Session;
import jakarta.mail.internet.MimeMessage;
import jakarta.mail.search.SearchTerm;
import org.junit.Test;

import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.Date;
import java.util.List;
import java.util.TimeZone;

import static org.assertj.core.api.Assertions.assertThat;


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
