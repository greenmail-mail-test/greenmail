package com.icegreen.greenmail.store;

import org.junit.Test;

import java.nio.charset.StandardCharsets;

import static com.icegreen.greenmail.store.SimpleMessageAttributesTestSupport.attributes;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Edge-case tests for {@link SimpleMessageAttributes#getEnvelope()} covering
 * personal-name/local-part escaping, RFC 2047 CRLF line-injection sanitization,
 * and {@code In-Reply-To} quoting.
 */
public class SimpleMessageAttributesEnvelopeTest {

    @Test
    public void envelopeEscapesPersonalName() throws Exception {
        String raw = "Subject: hi\r\n"
                + "From: \"foo\\\"bar\" <a@b.com>\r\n"
                + "\r\n"
                + "body\r\n";
        String envelope = attributes(raw, StandardCharsets.ISO_8859_1).getEnvelope();

        // The sender-controlled personal name must not break the IMAP quoted string.
        assertThat(envelope).contains("foo\\\"bar");
        assertThat(envelope).doesNotContain("\"foo\"bar\"");
    }

    @Test
    public void envelopeDropsCrLfFromDecodedPersonalName() throws Exception {
        // The personal name is an RFC 2047 encoded-word that decodes to bytes containing CRLF.
        // getPersonal() returns "A\r\n* 9 EXISTS\r\n"; encodeWord leaves it unchanged (ASCII).
        String raw = "Subject: hi\r\n"
                + "From: =?UTF-8?Q?A=0D=0A=2A_9_EXISTS=0D=0A?= <a@b.com>\r\n"
                + "\r\n"
                + "body\r\n";
        String envelope = attributes(raw, StandardCharsets.ISO_8859_1).getEnvelope();

        // A decoded personal name must not be able to forge a response line in the FETCH stream.
        assertThat(envelope).doesNotContain("\r").doesNotContain("\n");
        assertThat(envelope).contains("A* 9 EXISTS");
    }

    @Test
    public void testAddressWithQuotes() throws Exception {
        // RFC 5322 allows quotes in local part if it's a quoted-string
        String raw = "From: \"personal\" <\"foo\\\"bar\"@host.com>\r\n"
                + "Subject: test\r\n"
                + "\r\n"
                + "body\r\n";
        String envelope = attributes(raw, StandardCharsets.US_ASCII).getEnvelope();
        // The address part of ENVELOPE for From:
        // (personal-name NIL mailbox-name host-name)
        // Expected mailbox-name: "foo\"bar"
        assertThat(envelope).contains("\"foo\\\"bar\" \"host.com\"");
    }

    @Test
    public void testAddressWithBackslash() throws Exception {
        String raw = "From: <foo\\\\bar@host.com>\r\n"
                + "Subject: test\r\n"
                + "\r\n"
                + "body\r\n";
        String envelope = attributes(raw, StandardCharsets.US_ASCII).getEnvelope();
        // Expected mailbox-name: "foo\\bar"
        assertThat(envelope).contains("\"foo\\\\\\\\bar\" \"host.com\"");
    }

    @Test
    public void testInReplyToQuotingAndEscaping() throws Exception {
        String raw = "From: a@b.com\r\n"
                + "Subject: test\r\n"
                + "In-Reply-To: <some-id@host.com> (my comment)\r\n"
                + "\r\n"
                + "body\r\n";
        String envelope = attributes(raw, StandardCharsets.US_ASCII).getEnvelope();
        // Envelope structure: (date subject from sender reply-to to cc bcc in-reply-to message-id)
        assertThat(envelope).contains("\"<some-id@host.com> (my comment)\"");
    }

    @Test
    public void testInReplyToWithQuotes() throws Exception {
        String raw = "From: a@b.com\r\n"
                + "Subject: test\r\n"
                + "In-Reply-To: \"quoted string\" <id@host.com>\r\n"
                + "\r\n"
                + "body\r\n";
        String envelope = attributes(raw, StandardCharsets.US_ASCII).getEnvelope();
        assertThat(envelope).contains("\"\\\"quoted string\\\" <id@host.com>\"");
    }
}
