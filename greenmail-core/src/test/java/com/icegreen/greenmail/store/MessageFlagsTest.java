package com.icegreen.greenmail.store;

import jakarta.mail.Flags;
import jakarta.mail.Session;
import jakarta.mail.internet.MimeMessage;
import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.Date;
import java.util.Properties;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Unit tests for {@link MessageFlags} RFC 3501 §§2.3.2 & 9 formatting and keyword validation.
 */
public class MessageFlagsTest {

    @Test
    public void formatHandlesNullEmptyAllSystemFlagsAndUserWildcard() {
        assertThat(MessageFlags.format(null)).isEqualTo("()");
        assertThat(MessageFlags.format(new Flags())).isEqualTo("()");

        Flags all = MessageFlags.allFlags();
        assertThat(MessageFlags.format(all))
                .isEqualTo("(\\Answered \\Deleted \\Draft \\Flagged \\Recent \\Seen)");

        all.add(Flags.Flag.USER);
        assertThat(MessageFlags.format(all))
                .isEqualTo("(\\Answered \\Deleted \\Draft \\Flagged \\Recent \\Seen \\*)");

        // allFlags() returns an isolated mutable copy
        all.clearSystemFlags();
        assertThat(MessageFlags.allFlags().contains(Flags.Flag.SEEN)).isTrue();
        assertThat(MessageFlags.ALL_FLAGS.contains(Flags.Flag.SEEN)).isTrue();
    }

    @Test
    public void isValidKeywordEnforcesRfc3501AtomGrammar() {
        assertThat(MessageFlags.isValidKeyword("$Forwarded")).isTrue();
        assertThat(MessageFlags.isValidKeyword("custom_1")).isTrue();
        assertThat(MessageFlags.isValidKeyword("!#$&'+,-./09:;<=>?@AZ[^_`az|}~")).isTrue();

        for (String invalid : new String[]{
                null,
                "",
                " ",
                "has space",
                "tab\tchar",
                "cr\rchar",
                "lf\nchar",
                "nul\0char",
                "del\u007Fchar",
                "café",
                "(paren",
                "paren)",
                "brace{",
                "percent%",
                "star*",
                "quote\"char",
                "back\\slash",
                "\\Seen",
                "bracket]"
        }) {
            assertThat(MessageFlags.isValidKeyword(invalid))
                    .as("Expected invalid keyword: %s", invalid)
                    .isFalse();
        }
    }

    @Test
    public void formatSortsValidUserFlagsPreservesValidExtensionsAndFiltersUnsafeValues() {
        Flags flags = new Flags(Flags.Flag.SEEN);
        flags.add("zeta");
        flags.add("$Alpha");
        flags.add("Middle");
        flags.add("\\CustomExt");
        // Unsafe / malformed / duplicate system-flag strings added programmatically
        flags.add("");
        flags.add("bad space");
        flags.add("inject)\r\n* 1 EXPUNGE");
        flags.add("bad\0nul");
        flags.add("café");
        flags.add("\\");
        flags.add("\\*");
        flags.add("\\bad space");
        flags.add("\\Seen");
        flags.add("\\recent");

        assertThat(MessageFlags.format(flags))
                .isEqualTo("(\\Seen $Alpha Middle \\CustomExt zeta)");
    }

    @Test
    public void formatHandlesNullEntriesFromCustomFlagsSubclass() {
        Flags custom = new Flags(Flags.Flag.ANSWERED) {
            private static final long serialVersionUID = 1L;

            @Override
            public String[] getUserFlags() {
                return new String[]{null, "", "$Valid", "bad)flag"};
            }
        };

        assertThat(MessageFlags.format(custom)).isEqualTo("(\\Answered $Valid)");
    }

    @Test
    public void hierarchicalFolderDoesNotRecordInvalidProgrammaticUserFlags() throws Exception {
        InMemoryStore store = new InMemoryStore();
        MailFolder root = store.createMailbox(store.getMailbox("#mail"), "user", false);
        MailFolder inbox = store.createMailbox(root, "INBOX", true);

        MimeMessage mime = new MimeMessage(Session.getInstance(new Properties()),
                new ByteArrayInputStream("From: a@b.com\r\nSubject: s\r\n\r\nbody\r\n"
                        .getBytes(StandardCharsets.US_ASCII)));
        Flags flags = new Flags(Flags.Flag.SEEN);
        flags.add("$GoodKey");
        flags.add("bad)keyword\r\n* 1 EXPUNGE");
        flags.add("\\Seen");

        long uid = inbox.appendMessage(mime, flags, new Date());
        assertThat(uid).isEqualTo(1L);

        assertThat(inbox.getAvailableFlags().getUserFlags()).containsExactly("$GoodKey");
        assertThat(inbox.getPermanentFlags().getUserFlags()).containsExactly("$GoodKey");
        assertThat(MessageFlags.format(inbox.getAvailableFlags()))
                .isEqualTo("(\\Answered \\Deleted \\Draft \\Flagged \\Seen $GoodKey)");
    }
}
