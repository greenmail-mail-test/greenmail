package com.icegreen.greenmail.imap.commands;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import org.junit.Test;

import static com.icegreen.greenmail.imap.commands.IdRange.VALUE_WILDCARD;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * See <a href="https://www.rfc-editor.org/rfc/rfc3501#page-53">rfc3501#page-53</a> regarding sequence-set
 */
public class IdRangeTest {
    @Test
    public void testParseRangeSequence() {
        String sequenceSetText = "1";
        assertThat(IdRange.SEQUENCE.matcher(sequenceSetText).matches()).isTrue();
        List<IdRange> sequenceSet = IdRange.parseRangeSequence(sequenceSetText);
        assertThat(sequenceSet).hasSize(1);
        assertThat(sequenceSet.get(0)).isEqualTo(new IdRange(1));

        sequenceSetText = "*";
        assertThat(IdRange.SEQUENCE.matcher(sequenceSetText).matches()).isTrue();
        sequenceSet = IdRange.parseRangeSequence(sequenceSetText);
        assertThat(sequenceSet).hasSize(1);
        assertThat(sequenceSet.get(0)).isEqualTo(new IdRange(VALUE_WILDCARD));

        sequenceSetText = "5:2"; // Order does not matter
        assertThat(IdRange.SEQUENCE.matcher(sequenceSetText).matches()).isTrue();
        sequenceSet = IdRange.parseRangeSequence(sequenceSetText);
        assertThat(sequenceSet).hasSize(1);
        assertThat(sequenceSet.get(0)).isEqualTo(new IdRange(2, 5));

        sequenceSetText = "1,3";
        assertThat(IdRange.SEQUENCE.matcher(sequenceSetText).matches()).isTrue();
        sequenceSet = IdRange.parseRangeSequence(sequenceSetText);
        assertThat(sequenceSet).hasSize(2);
        assertThat(sequenceSet.get(0)).isEqualTo(new IdRange(1));
        assertThat(sequenceSet.get(1)).isEqualTo(new IdRange(3));

        sequenceSetText = "*:4,8";
        assertThat(IdRange.SEQUENCE.matcher(sequenceSetText).matches()).isTrue();
        sequenceSet = IdRange.parseRangeSequence(sequenceSetText);
        assertThat(sequenceSet).hasSize(2);
        assertThat(sequenceSet.get(0)).isEqualTo(new IdRange(4, VALUE_WILDCARD));
        assertThat(sequenceSet.get(1)).isEqualTo(new IdRange(8));

        sequenceSetText ="1,4:*";
        assertThat(IdRange.SEQUENCE.matcher(sequenceSetText).matches()).isTrue();
        sequenceSet = IdRange.parseRangeSequence(sequenceSetText);
        assertThat(sequenceSet).hasSize(2);
        assertThat(sequenceSet.get(0)).isEqualTo(new IdRange(1));
        assertThat(sequenceSet.get(1)).isEqualTo(new IdRange(4, VALUE_WILDCARD));

        sequenceSetText ="1,2:4,8";
        assertThat(IdRange.SEQUENCE.matcher(sequenceSetText).matches()).isTrue();
        sequenceSet = IdRange.parseRangeSequence(sequenceSetText);
        assertThat(sequenceSet).hasSize(3);
        assertThat(sequenceSet.get(0)).isEqualTo(new IdRange(1));
        assertThat(sequenceSet.get(1)).isEqualTo(new IdRange(2, 4));
        assertThat(sequenceSet.get(2)).isEqualTo(new IdRange(8));

        // Max unsigned 32-bit nz-number (RFC 3501 §9)
        sequenceSetText = "4294967295";
        assertThat(IdRange.SEQUENCE.matcher(sequenceSetText).matches()).isTrue();
        assertThat(IdRange.parseRange(sequenceSetText)).isEqualTo(new IdRange(IdRange.MAX_NZ_NUMBER));

        for (String validBoundary : new String[]{
            "999999999",
            "1000000000",
            "3999999999",
            "4000000000",
            "4294967294",
            "4294967295",
            "*:*",
            "4294967295:*",
            "*:4294967295",
            "1,4294967295:2"
        }) {
            assertThat(IdRange.SEQUENCE.matcher(validBoundary).matches())
                .as("expected SEQUENCE to match '%s'", validBoundary)
                .isTrue();
            assertThat(IdRange.parseRangeSequence(validBoundary)).isNotEmpty();
        }
    }

    @Test
    public void testRejectsInvalidNzNumbers() {
        for (String invalid : new String[]{
            "",
            ",",
            ",1",
            "1,",
            "1,,2",
            "0",
            "0:5",
            "01",
            "1:",
            ":2",
            "1:2:3",
            "4294967296",
            "4294967300",
            "5000000000",
            "9999999999",
            "99999999999",
            "1:4294967296",
            Long.toString(Long.MAX_VALUE),
            "\u0661"
        }) {
            assertThat(IdRange.SEQUENCE.matcher(invalid).matches())
                .as("expected SEQUENCE not to match '%s'", invalid)
                .isFalse();
            assertThatThrownBy(() -> IdRange.parseRangeSequence(invalid))
                .as("expected IllegalArgumentException from parseRangeSequence('%s')", invalid)
                .isInstanceOf(IllegalArgumentException.class);
        }

        assertThatThrownBy(() -> IdRange.parseRangeSequence(null))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> IdRange.parseRange(null))
            .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    public void testConstructorNormalizesInvertedBounds() {
        IdRange range = new IdRange(5, 2);
        assertThat(range).isEqualTo(new IdRange(2, 5));
        assertThat(range.getLowVal()).isEqualTo(2L);
        assertThat(range.getHighVal()).isEqualTo(5L);
        assertThat(range.includes(3L)).isTrue();
    }

    @Test
    public void testFormattingRendersWildcardAsAsterisk() {
        assertThat(IdRange.parseRange("*").toString()).isEqualTo("*");
        assertThat(IdRange.parseRange("*:*").toString()).isEqualTo("*");
        assertThat(IdRange.parseRange("1:*").toString()).isEqualTo("1:*");
        assertThat(IdRange.parseRange("*:4").toString()).isEqualTo("4:*");
        assertThat(IdRange.idRangesToString(new IdRange[]{
            IdRange.parseRange("1"),
            IdRange.parseRange("4:*")
        })).isEqualTo("1,4:*");
    }

    @Test
    public void testUidsToRangeStringCoalescesWithoutDuplicatingFirstUid() {
        assertThat(IdRange.uidsToRangeString(Collections.emptyList())).isEmpty();
        assertThat(IdRange.uidsToRangeString(Collections.singletonList(9L))).isEqualTo("9");
        assertThat(IdRange.uidsToRangeString(Arrays.asList(9L, 10L))).isEqualTo("9:10");
        assertThat(IdRange.uidsToRangeString(Arrays.asList(1L, 2L, 3L, 5L, 7L, 8L))).isEqualTo("1:3,5,7:8");
        assertThat(IdRange.uidsToRangeString(Arrays.asList(5L, 1L, 2L, 2L))).isEqualTo("1:2,5");
    }
}
