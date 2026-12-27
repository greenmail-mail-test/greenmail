package com.icegreen.greenmail.imap.commands;

import com.icegreen.greenmail.imap.ImapRequestLineReader;
import com.icegreen.greenmail.imap.ProtocolException;
import com.icegreen.greenmail.store.MessageFlags;
import jakarta.mail.Flags;
import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

public class FlagKeywordValidationTest {

    private Flags flagList(String input) throws ProtocolException {
        ImapRequestLineReader reader = new ImapRequestLineReader(
                new ByteArrayInputStream(input.getBytes(StandardCharsets.US_ASCII)),
                new ByteArrayOutputStream());
        return new CommandParser().flagList(reader);
    }

    @Test
    public void acceptsValidKeyword() throws ProtocolException {
        Flags flags = flagList("(\\Seen foobar)\r\n");
        assertThat(flags.contains(Flags.Flag.SEEN)).isTrue();
        assertThat(flags.getUserFlags()).containsExactly("foobar");
        // Echoed value stays inside the parenthesized flag list.
        assertThat(MessageFlags.format(flags)).doesNotContain("\"");
    }

    @Test
    public void rejectsKeywordWithQuotedSpecial() {
        assertThatThrownBy(() -> flagList("(\\Seen ab\"cd)\r\n"))
                .isInstanceOf(ProtocolException.class);
    }

    @Test
    public void rejectsKeywordWithBackslash() {
        assertThatThrownBy(() -> flagList("(a\\b)\r\n"))
                .isInstanceOf(ProtocolException.class);
    }

    @Test
    public void rejectsKeywordWithListClose() {
        assertThatThrownBy(() -> flagList("(foo]bar)\r\n"))
                .isInstanceOf(ProtocolException.class);
    }

    @Test
    public void rejectsReadOnlyRecentFlag() {
        assertThatThrownBy(() -> flagList("(\\Recent)\r\n"))
                .isInstanceOf(ProtocolException.class);
        assertThatThrownBy(() -> flagList("(\\Seen \\recent)\r\n"))
                .isInstanceOf(ProtocolException.class);
    }

    @Test
    public void acceptsEmptyAndMultiFlagLists() throws ProtocolException {
        Flags empty = flagList("()\r\n");
        assertThat(empty.getSystemFlags()).isEmpty();
        assertThat(empty.getUserFlags()).isEmpty();

        Flags multi = flagList("(\\Seen \\Flagged $Forwarded) {5+}\r\n");
        assertThat(multi.contains(Flags.Flag.SEEN)).isTrue();
        assertThat(multi.contains(Flags.Flag.FLAGGED)).isTrue();
        assertThat(multi.getUserFlags()).containsExactly("$Forwarded");
    }

    @Test
    public void rejectsMalformedFlagListSyntaxAndUnknownSystemFlags() {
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
}
