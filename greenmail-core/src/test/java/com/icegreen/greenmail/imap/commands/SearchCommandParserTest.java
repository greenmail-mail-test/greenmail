package com.icegreen.greenmail.imap.commands;

import com.icegreen.greenmail.imap.ProtocolException;
import jakarta.mail.Flags;
import jakarta.mail.search.*;
import org.junit.Test;

import java.util.Locale;

import static com.icegreen.greenmail.imap.commands.ImapCommandTestSupport.readerOf;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

public class SearchCommandParserTest {
    @Test
    public void testHeader() throws ProtocolException {
        SearchTerm expectedTerm = new AndTerm(
            new AndTerm(new SearchTerm[]{
                SearchTermBuilder.create(SearchKey.HEADER)
                    .addParameter("Message-ID")
                    .addParameter("<1627010197.0.1593681191102@[192.168.242.10]>")
                    .build(),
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
                SearchTermBuilder.create(SearchKey.TO).addParameter("to@localhost").build(),
                SearchTermBuilder.create(SearchKey.FROM).addParameter("from@localhost").build()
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
                SearchTermBuilder.create(SearchKey.HEADER).addParameter("X-Id").addParameter("Ab").build(),
                new FlagTerm(new Flags(Flags.Flag.SEEN), true)
            )
        });

        SearchTerm searchTerm = parse("not keyword aBc Or header X-Id Ab seen");

        assertThat(searchTerm).isEqualTo(expectedTerm);

        // FlagTerm/HeaderFieldTerm equals() is case-insensitive, so assert preserved case explicitly.
        AndTerm andTerm = (AndTerm) searchTerm;
        FlagTerm keywordTerm = (FlagTerm) ((NotTerm) andTerm.getTerms()[0]).getTerm();
        SearchTermBuilder.HeaderFieldTerm headerTerm =
            (SearchTermBuilder.HeaderFieldTerm) ((OrTerm) andTerm.getTerms()[1]).getTerms()[0];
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
        assertThat(parse("(FROM smith)")).isEqualTo(
            SearchTermBuilder.create(SearchKey.FROM).addParameter("smith").build());
        assertThat(parse("(HEADER Message-ID <abc@def>)")).isEqualTo(
            SearchTermBuilder.create(SearchKey.HEADER).addParameter("Message-ID").addParameter("<abc@def>").build());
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

            SortTerm sortTerm = new SortCommandParser().sortTerm(
                readerOf("(arrival reverse size) utf-8 since 01-Jan-2010\r\n"));
            assertThat(sortTerm.getSortCriteria()).containsExactly(SortKey.ARRIVAL, SortKey.REVERSE, SortKey.SIZE);
        } finally {
            Locale.setDefault(previous);
        }
    }

    @Test
    public void testRejectsMalformedTypedSearchArguments() {
        for (String invalid : new String[]{
            "",
            "   ",
            "ALL ",
            "(ALL) ",
            "()",
            "( )",
            "(ALL",
            "((ALL)",
            "ALL )",
            "(ALL))",
            "ALL ) SEEN",
            "(NOT)",
            "(OR)",
            "(OR SEEN)",
            "(SEEN OR FLAGGED)",
            "(SEEN)(FLAGGED)",
            "(SEEN)ALL",
            "( SEEN)",
            "(SEEN )",
            "NOT(SEEN)",
            "OR(SEEN)(FLAGGED)",
            "UID \"1:*\"",
            "UID {3}\r\n1:*",
            "UID ,*",
            "UID 1,,*",
            "UID 1:*,",
            "UID 1:",
            "UID 4294967296",
            "UID 99999999999999999999",
            "KEYWORD *",
            "KEYWORD foo*",
            "KEYWORD \\Seen",
            "KEYWORD \"foo\"",
            "KEYWORD {3}\r\nfoo",
            "KEYWORD foo]",
            "UNKEYWORD foo*",
            "KEYWORD foo(SEEN)",
            "LARGER abc",
            "LARGER -5",
            "LARGER 4294967296",
            "SMALLER 99999999999999999999",
            "SINCE 31-Feb-2010",
            "ON 29-Feb-2010",
            "SINCE {11}\r\n01-Jan-2010",
            "SINCE 01-Jan-2010(SEEN)",
            "(SUBJECT )",
            "SUBJECT foo\"bar",
            "SUBJECT foo\\bar",
            "SUBJECT foo(bar",
            "SUBJECT foo{1}",
            "SUBJECT foo*bar",
            "SUBJECT foo%bar",
            "SUBJECT foo\tbar",
            "1(SEEN)",
            "1:*(SEEN)",
            "SEEN(UNSEEN)",
            "BOGUS",
            "SENTDATE 01-Jan-2010",
            "SEQUENCE_SET 1:*",
            "sequence_set 1:*",
            "CHARSET",
            "CHARSET   ",
            "CHARSET UTF-8",
            "CHARSET NO-SUCH-CHARSET",
            "CHARSET (UTF-8) ALL",
            "CHARSET UTF-8(ALL)",
            "CHARSET \"UTF-8\") ALL",
            "SEEN CHARSET UTF-8 ALL",
            "(CHARSET UTF-8 ALL)",
            "CHARSET UTF-8 CHARSET US-ASCII ALL"
        }) {
            assertThatThrownBy(() -> parse(invalid))
                .as("expected ProtocolException for '%s'", invalid)
                .isInstanceOf(ProtocolException.class);
        }
    }

    @Test
    public void testOperatorPrecedenceAndUnsigned32BitSizes() throws ProtocolException {
        SearchTerm seen = new FlagTerm(new Flags(Flags.Flag.SEEN), true);
        SearchTerm flagged = new FlagTerm(new Flags(Flags.Flag.FLAGGED), true);
        SearchTerm deleted = new FlagTerm(new Flags(Flags.Flag.DELETED), true);

        assertThat(parse("NOT NOT SEEN")).isEqualTo(new NotTerm(new NotTerm(seen)));
        assertThat(parse("OR NOT SEEN FLAGGED")).isEqualTo(new OrTerm(new NotTerm(seen), flagged));
        assertThat(parse("OR FLAGGED NOT SEEN")).isEqualTo(new OrTerm(flagged, new NotTerm(seen)));
        assertThat(parse("OR SEEN FLAGGED DELETED"))
            .isEqualTo(new AndTerm(new OrTerm(seen, flagged), deleted));
        assertThat(parse("NOT SEEN FLAGGED"))
            .isEqualTo(new AndTerm(new NotTerm(seen), flagged));

        assertThat(parse("LARGER 0")).isEqualTo(new SizeTerm(ComparisonTerm.GT, 0));
        assertThat(parse("SMALLER 2147483647")).isEqualTo(new SizeTerm(ComparisonTerm.LT, Integer.MAX_VALUE));
        assertThat(parse("LARGER 2147483648")).isNotNull();
        assertThat(parse("SMALLER 4294967295")).isNotNull();
    }

    @Test
    public void testNestingDepthLimit() throws ProtocolException {
        int maxDepth = SearchCommandParser.MAX_NESTING_DEPTH;
        // (ALL) has depth 2 (outer group = 1, ALL = 2); maxDepth - 1 nested parens around ALL hits maxDepth
        String atLimit = "(".repeat(maxDepth - 1) + "ALL" + ")".repeat(maxDepth - 1);
        assertThat(parse(atLimit)).isEqualTo(SearchTermBuilder.ALL_SEARCH_TERM);

        String overLimitParens = "(".repeat(maxDepth) + "ALL" + ")".repeat(maxDepth);
        assertThatThrownBy(() -> parse(overLimitParens))
            .isInstanceOf(ProtocolException.class)
            .hasMessageContaining("maximum depth");

        String overLimitNot = "NOT ".repeat(maxDepth + 1) + "ALL";
        assertThatThrownBy(() -> parse(overLimitNot))
            .isInstanceOf(ProtocolException.class)
            .hasMessageContaining("maximum depth");
    }

    @Test
    public void testCharsetVariantsAndIllegalCharsetName() throws ProtocolException {
        assertThat(parse("CHARSET UTF-8 ALL")).isEqualTo(SearchTermBuilder.ALL_SEARCH_TERM);
        assertThat(parse("charset \"utf-8\" all")).isEqualTo(SearchTermBuilder.ALL_SEARCH_TERM);
        assertThat(parse("CHARSET {5+}\r\nUTF-8 ALL")).isEqualTo(SearchTermBuilder.ALL_SEARCH_TERM);

        for (String unsupported : new String[]{
            "CHARSET NO-SUCH-CHARSET ALL",
            "CHARSET \"\" ALL",
            "CHARSET \"bad/charset\" ALL",
            "CHARSET NO-SUCH-CHARSET SUBJECT {5+}\r\nhello"
        }) {
            assertThatThrownBy(() -> parse(unsupported))
                .as("expected UnsupportedCharsetException for '%s'", unsupported)
                .isInstanceOf(java.nio.charset.UnsupportedCharsetException.class);
        }
    }

    private SearchTerm parse(String line) throws ProtocolException {
        String terminated = line.endsWith("\n") ? line : (line + '\n');
        return new SearchCommandParser().searchTerm(readerOf(terminated));
    }
}
