package com.icegreen.greenmail.imap.commands;

import com.icegreen.greenmail.imap.ImapRequestLineReader;
import com.icegreen.greenmail.imap.ProtocolException;
import jakarta.mail.Flags;
import jakarta.mail.Message;
import jakarta.mail.search.*;
import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.Locale;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

public class SearchCommandParserTest {
    @Test
    public void testHeader() throws ProtocolException {
        SearchTerm expectedTerm = new AndTerm(
            new AndTerm(new SearchTerm[]{
                new HeaderTerm("Message-ID", "<1627010197.0.1593681191102@[192.168.242.10]>"),
                new FlagTerm(new Flags(Flags.Flag.SEEN), true)
            }),
            SearchTermBuilder.create(SearchKey.ALL).build()
        );

        SearchTerm searchTerm = parse("(HEADER Message-ID <1627010197.0.1593681191102@[192.168.242.10]> SEEN) ALL");

        assertThat(searchTerm).isEqualTo(expectedTerm);
    }

    @Test
    public void testSmallerParseCommand() throws ProtocolException {
        SearchTerm expectedTerm = new SizeTerm(ComparisonTerm.LT, 5);
        SearchTerm searchTerm = parse("SMALLER 5");

        assertThat(searchTerm).isEqualTo(expectedTerm);
    }

    @Test
    public void testLargerParseCommand() throws ProtocolException {
        SearchTerm expectedTerm = new SizeTerm(ComparisonTerm.GT, 5);
        SearchTerm searchTerm = parse("LARGER 5");

        assertThat(searchTerm).isEqualTo(expectedTerm);
    }

    @Test
    public void testSmallerAndLargerParseCommand() throws ProtocolException {
        SearchTerm expectedTerm = new AndTerm(new SizeTerm(ComparisonTerm.LT, 5), new SizeTerm(ComparisonTerm.GT, 3));
        SearchTerm searchTerm = parse("SMALLER 5 LARGER 3");

        assertThat(searchTerm).isEqualTo(expectedTerm);
    }

    @Test
    public void testAndSubjectOrToFrom() throws ProtocolException {
        SearchTerm expectedTerm = new AndTerm(new SearchTerm[]{
            new SubjectTerm("Greenmail"),
            new OrTerm(
                new RecipientStringTerm(Message.RecipientType.TO, "to@localhost"),
                new FromStringTerm("from@localhost")
            ),
            SearchTermBuilder.create(SearchKey.ALL).build()});

        // SUBJECT Greenmail (OR TO from@localhost FROM from@localhost) ALL
        SearchTerm searchTerm = parse("SUBJECT Greenmail OR TO to@localhost FROM from@localhost ALL");

        assertThat(searchTerm).isEqualTo(expectedTerm);
    }

    @Test
    public void testNotKeyword() throws ProtocolException {
        Flags flags = new Flags();
        flags.add("ABC");
        SearchTerm expectedTerm = new NotTerm(new FlagTerm(flags, true));
        SearchTerm searchTerm = parse("NOT (KEYWORD ABC)");

        assertThat(searchTerm).isEqualTo(expectedTerm);
    }

    @Test
    public void testSearchKeysIgnoreCaseButArgumentsKeepIt() throws ProtocolException {
        Flags flags = new Flags();
        flags.add("aBc");
        SearchTerm expectedTerm = new AndTerm(new SearchTerm[]{
            new NotTerm(new FlagTerm(flags, true)),
            new OrTerm(
                new HeaderTerm("X-Id", "Ab"),
                new FlagTerm(new Flags(Flags.Flag.SEEN), true)
            )
        });

        SearchTerm searchTerm = parse("not keyword aBc Or header X-Id Ab seen");

        assertThat(searchTerm).isEqualTo(expectedTerm);

        // Jakarta Mail's FlagTerm/HeaderTerm equals() is case-insensitive, so assert preserved case explicitly.
        AndTerm andTerm = (AndTerm) searchTerm;
        FlagTerm keywordTerm = (FlagTerm) ((NotTerm) andTerm.getTerms()[0]).getTerm();
        HeaderTerm headerTerm = (HeaderTerm) ((OrTerm) andTerm.getTerms()[1]).getTerms()[0];
        assertThat(keywordTerm.getFlags().getUserFlags()).containsExactly("aBc");
        assertThat(headerTerm.getHeaderName()).isEqualTo("X-Id");
        assertThat(headerTerm.getPattern()).isEqualTo("Ab");
    }

    @Test
    public void testSimpleOr() throws ProtocolException {
        SearchTerm expectedTerm = new OrTerm(
            new FlagTerm(new Flags(Flags.Flag.DRAFT), true),
            new FlagTerm(new Flags(Flags.Flag.SEEN), true)
        );
        SearchTerm searchTerm = parse("OR (DRAFT) (SEEN)");

        assertThat(searchTerm).isEqualTo(expectedTerm);
    }

    @Test
    public void testIssue591simple() throws ProtocolException {
        SearchTerm expectedTerm = new OrTerm(
            new NotTerm(new FlagTerm(new Flags(Flags.Flag.SEEN), true)),
            new FlagTerm(new Flags(Flags.Flag.SEEN), true)
        );
        SearchTerm searchTerm = parse("OR (NOT (SEEN)) (SEEN)");

        assertThat(searchTerm).isEqualTo(expectedTerm);
    }

    @Test
    public void testIssue591complex() throws ProtocolException {
        SearchTerm expectedTerm = new OrTerm(
            new NotTerm(new FlagTerm(new Flags(Flags.Flag.SEEN), true)),
            new OrTerm(
                new FlagTerm(new Flags("foo"), true),
                new FlagTerm(new Flags("bar"), true)
            )
        );
        SearchTerm searchTerm = parse("OR (NOT (SEEN)) (OR (KEYWORD foo) (KEYWORD bar))");

        assertThat(searchTerm).isEqualTo(expectedTerm);
    }

    @Test
    public void testParenthesizedTypedSearchKeys() throws ProtocolException {
        SearchTermBuilder.UidSearchTerm uid1 = (SearchTermBuilder.UidSearchTerm) parse("(UID 1)");
        assertThat(uid1.match(1)).isTrue();
        assertThat(uid1.match(2)).isFalse();

        SearchTermBuilder.UidSearchTerm uidWildcard = (SearchTermBuilder.UidSearchTerm) parse("(UID *)");
        assertThat(uidWildcard.match(IdRange.VALUE_WILDCARD)).isTrue();
        assertThat(uidWildcard.match(1)).isFalse();

        SearchTermBuilder.UidSearchTerm uidRange = (SearchTermBuilder.UidSearchTerm) parse("(UID 1:*)");
        assertThat(uidRange.match(1)).isTrue();
        assertThat(uidRange.match(IdRange.VALUE_WILDCARD)).isTrue();

        assertThat(parse("(LARGER 5)")).isEqualTo(new SizeTerm(ComparisonTerm.GT, 5));
        assertThat(parse("(SMALLER 100)")).isEqualTo(new SizeTerm(ComparisonTerm.LT, 100));
        assertThat(parse("(SUBJECT foo)")).isEqualTo(new SubjectTerm("foo"));
        assertThat(parse("(SUBJECT \"a)b\")")).isEqualTo(new SubjectTerm("a)b"));
        assertThat(parse("(FROM smith)")).isEqualTo(new FromStringTerm("smith"));
        assertThat(parse("(HEADER Message-ID <abc@def>)")).isEqualTo(new HeaderTerm("Message-ID", "<abc@def>"));
        assertThat(parse("(SINCE 01-Jan-2010)")).isInstanceOf(ReceivedDateTerm.class);
        assertThat(parse("(SINCE \"01-Jan-2010\")")).isInstanceOf(ReceivedDateTerm.class);

        // Wildcard sequence sets, including immediately before ')'
        SearchTermBuilder.MessageNumberSearchTerm wildcardOnly =
            (SearchTermBuilder.MessageNumberSearchTerm) parse("*");
        assertThat(wildcardOnly.match(IdRange.VALUE_WILDCARD)).isTrue();
        SearchTermBuilder.MessageNumberSearchTerm oneToWildcard =
            (SearchTermBuilder.MessageNumberSearchTerm) parse("1:*");
        assertThat(oneToWildcard.match(1)).isTrue();
        assertThat(oneToWildcard.match(IdRange.VALUE_WILDCARD)).isTrue();
        SearchTermBuilder.MessageNumberSearchTerm parenOneToWildcard =
            (SearchTermBuilder.MessageNumberSearchTerm) parse("(1:*)");
        assertThat(parenOneToWildcard.match(1)).isTrue();
        assertThat(parenOneToWildcard.match(IdRange.VALUE_WILDCARD)).isTrue();
    }

    @Test
    public void testCaseInsensitiveKeysInTurkishLocale() throws ProtocolException {
        Locale previous = Locale.getDefault();
        Locale.setDefault(Locale.forLanguageTag("tr-TR"));
        try {
            assertThat(parse("since 01-Jan-2010 sentsince 01-Jan-2010 uid 1")).isInstanceOf(AndTerm.class);
            assertThat(SearchTermBuilder.create("since").addParameter("01-Jan-2010").build())
                .isInstanceOf(ReceivedDateTerm.class);

            ByteArrayInputStream sortIn = new ByteArrayInputStream(
                "(arrival reverse size) utf-8 since 01-Jan-2010\r\n".getBytes(StandardCharsets.ISO_8859_1));
            SortTerm sortTerm = new SortCommandParser().sortTerm(new ImapRequestLineReader(sortIn, null));
            assertThat(sortTerm.getSortCriteria()).containsExactly(SortKey.ARRIVAL, SortKey.REVERSE, SortKey.SIZE);
        } finally {
            Locale.setDefault(previous);
        }
    }

    @Test
    public void testRejectsMalformedTypedSearchArguments() {
        for (String invalid : new String[]{
            "UID \"1:*\"",
            "UID ,*",
            "UID 1,,*",
            "UID 1:*,",
            "UID 1:",
            "UID 4294967296",
            "UID 99999999999999999999",
            "KEYWORD *",
            "KEYWORD foo*",
            "UNKEYWORD foo*",
            "KEYWORD foo(SEEN)",
            "LARGER abc",
            "LARGER -5",
            "(SUBJECT )",
            "1(SEEN)",
            "1:*(SEEN)",
            "SEEN(UNSEEN)",
            "SEQUENCE_SET 1:*",
            "sequence_set 1:*",
            "SEEN CHARSET UTF-8 ALL",
            "(CHARSET UTF-8 ALL)",
            "CHARSET UTF-8 CHARSET US-ASCII ALL"
        }) {
            assertThatThrownBy(() -> parse(invalid))
                .as("expected ProtocolException for '%s'", invalid)
                .isInstanceOf(ProtocolException.class);
        }
    }

    private SearchTerm parse(String line) throws ProtocolException {
        final byte[] bytes = (line.endsWith("\n") ? line : (line + '\n')).getBytes(StandardCharsets.ISO_8859_1);
        ByteArrayInputStream ins = new ByteArrayInputStream(bytes);
        return new SearchCommandParser().searchTerm(new ImapRequestLineReader(ins, null));
    }
}
