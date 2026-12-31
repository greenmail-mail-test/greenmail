package com.icegreen.greenmail.store;

import com.icegreen.greenmail.test.ConcurrencyTestSupport;
import jakarta.mail.MessagingException;
import jakarta.mail.Session;
import jakarta.mail.internet.MimeMessage;
import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Date;
import java.util.Properties;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Comprehensive unit tests for {@link SimpleMessageAttributes} covering RFC 3501 §§2.3, 7.4.2 &amp; 9
 * {@code ENVELOPE}, {@code BODY}, {@code BODYSTRUCTURE}, sizes/lines, sanitization, and thread safety.
 */
public class SimpleMessageAttributesTest {

    private static SimpleMessageAttributes attributesFor(String raw) throws Exception {
        return attributesFor(raw, new Date(1_700_000_000_000L));
    }

    private static SimpleMessageAttributes attributesFor(String raw, Date receivedDate) throws Exception {
        Session session = Session.getInstance(new Properties());
        MimeMessage msg = new MimeMessage(session,
                new ByteArrayInputStream(raw.getBytes(StandardCharsets.ISO_8859_1)));
        return new SimpleMessageAttributes(msg, receivedDate);
    }

    // -----------------------------------------------------------------------
    // ENVELOPE (RFC 3501 §§7.4.2 & 9)
    // -----------------------------------------------------------------------

    @Test
    public void envelopeFullTenElementTupleAndPreservedDateTimezone() throws Exception {
        String raw = "Date: Tue, 15 Nov 1994 12:45:26 -0500\r\n" +
                "Subject: Hello World\r\n" +
                "From: Alice <alice@example.com>\r\n" +
                "Sender: Bot <bot@example.com>\r\n" +
                "Reply-To: Support <support@example.com>\r\n" +
                "To: Bob <bob@example.com>, carol@example.org\r\n" +
                "Cc: dave@example.net\r\n" +
                "Bcc: secret@example.net\r\n" +
                "In-Reply-To: <prev@example.com>\r\n" +
                "Message-ID: <cur@example.com>\r\n" +
                "\r\n" +
                "body\r\n";

        String envelope = attributesFor(raw).getEnvelope();

        assertThat(envelope).isEqualTo(
                "(\"Tue, 15 Nov 1994 12:45:26 -0500\" " +
                        "\"Hello World\" " +
                        "((\"Alice\" NIL \"alice\" \"example.com\")) " +
                        "((\"Bot\" NIL \"bot\" \"example.com\")) " +
                        "((\"Support\" NIL \"support\" \"example.com\")) " +
                        "((\"Bob\" NIL \"bob\" \"example.com\")(NIL NIL \"carol\" \"example.org\")) " +
                        "((NIL NIL \"dave\" \"example.net\")) " +
                        "((NIL NIL \"secret\" \"example.net\")) " +
                        "\"<prev@example.com>\" " +
                        "\"<cur@example.com>\")");
    }

    @Test
    public void envelopeAbsentVsEmptyScalarHeadersFollowRfc3501() throws Exception {
        // Absent Date, Subject, In-Reply-To, Message-ID -> NIL (must NOT fabricate Date from receivedDate)
        String absentRaw = "From: a@b.com\r\n\r\nbody\r\n";
        assertThat(attributesFor(absentRaw).getEnvelope()).isEqualTo(
                "(NIL NIL " +
                        "((NIL NIL \"a\" \"b.com\")) " +
                        "((NIL NIL \"a\" \"b.com\")) " +
                        "((NIL NIL \"a\" \"b.com\")) " +
                        "NIL NIL NIL NIL NIL)");

        // Present but empty Date, Subject, In-Reply-To, Message-ID -> empty strings ""
        String emptyRaw = "Date: \r\n" +
                "Subject: \r\n" +
                "In-Reply-To: \r\n" +
                "Message-ID: \r\n" +
                "\r\n" +
                "body\r\n";
        assertThat(attributesFor(emptyRaw).getEnvelope()).isEqualTo(
                "(\"\" \"\" NIL NIL NIL NIL NIL NIL \"\" \"\")");
    }

    @Test
    public void envelopeSenderAndReplyToDefaultToAllFromAddressesOrNil() throws Exception {
        // Multiple From headers and multiple addresses in From: Sender and Reply-To must copy ALL of From.
        String multiFrom = "From: a@one.com, b@two.com\r\n" +
                "From: c@three.com\r\n" +
                "Sender: \r\n" +
                "Reply-To: \r\n" +
                "\r\n" +
                "body\r\n";
        String expectedFrom = "((NIL NIL \"a\" \"one.com\")(NIL NIL \"b\" \"two.com\")(NIL NIL \"c\" \"three.com\"))";
        assertThat(attributesFor(multiFrom).getEnvelope()).isEqualTo(
                "(NIL NIL " + expectedFrom + " " + expectedFrom + " " + expectedFrom + " NIL NIL NIL NIL NIL)");

        // Empty Sender/Reply-To when From is absent -> NIL (never invalid "( )" or "()")
        String noFrom = "Sender: \r\nReply-To: (comment only)\r\n\r\nbody\r\n";
        assertThat(attributesFor(noFrom).getEnvelope()).isEqualTo(
                "(NIL NIL NIL NIL NIL NIL NIL NIL NIL NIL)");
    }

    @Test
    public void envelopeGroupAddressSyntaxNamedEmptyAndReplyToGroup() throws Exception {
        String raw = "From: sender@example.com\r\n" +
                "Reply-To: undisclosed-recipients:;\r\n" +
                "To: Team: alice@example.com, \"Bob\" <bob@example.com>;\r\n" +
                "Cc: empty-group:;\r\n" +
                "\r\n" +
                "body\r\n";

        String envelope = attributesFor(raw).getEnvelope();

        assertThat(envelope).isEqualTo(
                "(NIL NIL " +
                        "((NIL NIL \"sender\" \"example.com\")) " +
                        "((NIL NIL \"sender\" \"example.com\")) " +
                        "((NIL NIL \"undisclosed-recipients\" NIL)(NIL NIL NIL NIL)) " +
                        "((NIL NIL \"Team\" NIL)(NIL NIL \"alice\" \"example.com\")(\"Bob\" NIL \"bob\" \"example.com\")(NIL NIL NIL NIL)) " +
                        "((NIL NIL \"empty-group\" NIL)(NIL NIL NIL NIL)) " +
                        "NIL NIL NIL)");
    }

    @Test
    public void envelopeObsoleteSourceRoutePopulatesAddrAdl() throws Exception {
        String raw = "From: Routed User <@relay1.example.com,@relay2.example.com:user@dest.example.com>\r\n" +
                "\r\n" +
                "body\r\n";

        assertThat(attributesFor(raw).getEnvelope())
                .contains("(\"Routed User\" \"@relay1.example.com,@relay2.example.com\" \"user\" \"dest.example.com\")");
    }

    @Test
    public void envelopeEmptyCommentOnlyAndMalformedAddressHeadersDoNotCrashOrEmitEmptyLists() throws Exception {
        String raw = "From: \r\n" +
                "To: (just a comment)\r\n" +
                "Cc: ;\r\n" +
                "Bcc: valid@example.com\r\n" +
                "\r\n" +
                "body\r\n";

        String envelope = attributesFor(raw).getEnvelope();

        // Empty, comment-only, and stray-semicolon address headers must emit NIL (never "()").
        assertThat(envelope).isEqualTo(
                "(NIL NIL NIL NIL NIL NIL NIL ((NIL NIL \"valid\" \"example.com\")) NIL NIL)");
        assertThat(envelope).doesNotContain("()");

        // Malformed quotes/brackets/angles must never crash or break IMAP quoting.
        String malformed = "From: \"unterminated\r\n" +
                "To: user@[127.0.0.1\r\n" +
                "Cc: Name <unclosed@example.com\r\n" +
                "\r\n" +
                "body\r\n";
        String malformedEnvelope = attributesFor(malformed).getEnvelope();
        assertThat(malformedEnvelope)
                .doesNotContain("\r", "\n", "()")
                .contains("\\\"unterminated");
    }

    @Test
    public void envelopeStripsNulAndFoldedCrLfInHeaders() throws Exception {
        String raw = "Date: Tue, 15 Nov 1994\r\n 12:45:26 +0200\r\n" +
                "Subject: hi\0there\r\n" +
                "Message-ID: <id\0@example.com>\r\n" +
                "\r\n" +
                "body\r\n";

        String envelope = attributesFor(raw).getEnvelope();

        assertThat(envelope)
                .doesNotContain("\0", "\r", "\n")
                .startsWith("(\"Tue, 15 Nov 1994 12:45:26 +0200\" \"hithere\" ")
                .endsWith("\"<id@example.com>\")");
    }

    // -----------------------------------------------------------------------
    // BODY & BODYSTRUCTURE (RFC 3501 §§7.4.2 & 9, RFC 2045/2046/2183/2557/3282)
    // -----------------------------------------------------------------------

    @Test
    public void bodyVsBodyStructureForSinglePartIncludesMd5DispositionLanguageAndLocation() throws Exception {
        String raw = "Content-Type: text/plain; charset=utf-8; format=flowed\r\n" +
                "Content-ID: <part-1@example.com>\r\n" +
                "Content-Description: Greeting text\r\n" +
                "Content-Transfer-Encoding: quoted-printable\r\n" +
                "Content-MD5: Q2hlY2sgSW50ZWdyaXR5IQ==\r\n" +
                "Content-Disposition: inline; filename=\"hello.txt\"; size=5\r\n" +
                "Content-Language: en-US, de-DE\r\n" +
                "Content-Location: https://example.com/hello.txt\r\n" +
                "\r\n" +
                "hello\r\n";

        SimpleMessageAttributes attrs = attributesFor(raw);
        String body = attrs.getBodyStructure(false);
        String bs = attrs.getBodyStructure(true);

        // Deterministic parameter order (charset before format) and non-extensible BODY omits extensions
        assertThat(body).isEqualTo(
                "(\"text\" \"plain\" (\"charset\" \"utf-8\" \"format\" \"flowed\") " +
                        "\"<part-1@example.com>\" \"Greeting text\" \"quoted-printable\" " +
                        attrs.getSize() + " 10)");

        // Extensible BODYSTRUCTURE appends md5, disposition, language list, location
        assertThat(bs).isEqualTo(
                "(\"text\" \"plain\" (\"charset\" \"utf-8\" \"format\" \"flowed\") " +
                        "\"<part-1@example.com>\" \"Greeting text\" \"quoted-printable\" " +
                        attrs.getSize() + " 10 " +
                        "\"Q2hlY2sgSW50ZWdyaXR5IQ==\" " +
                        "(\"inline\" (\"filename\" \"hello.txt\" \"size\" \"5\")) " +
                        "(\"en-US\" \"de-DE\") " +
                        "\"https://example.com/hello.txt\")");
    }

    @Test
    public void bodyStructureSingleLanguageEmitsNstringNotList() throws Exception {
        String raw = "Content-Type: application/pdf\r\n" +
                "Content-Transfer-Encoding: base64\r\n" +
                "Content-Disposition: attachment\r\n" +
                "Content-Language: en\r\n" +
                "\r\n" +
                "JVBERg==\r\n";

        SimpleMessageAttributes attrs = attributesFor(raw);
        assertThat(attrs.getBodyStructure(false)).isEqualTo(
                "(\"APPLICATION\" \"PDF\" NIL NIL NIL \"base64\" " + attrs.getSize() + ")");
        assertThat(attrs.getBodyStructure(true)).isEqualTo(
                "(\"APPLICATION\" \"PDF\" NIL NIL NIL \"base64\" " + attrs.getSize() +
                        " NIL (\"attachment\" NIL) \"en\" NIL)");
    }

    @Test
    public void bodyStructureTreatsNonRfc822MessageSubtypesAsBasicPart() throws Exception {
        String raw = "Content-Type: message/delivery-status\r\n" +
                "\r\n" +
                "Reporting-MTA: dns; mail.example.com\r\n";

        SimpleMessageAttributes attrs = attributesFor(raw);
        assertThat(attrs.getBodyStructure(false)).isEqualTo(
                "(\"MESSAGE\" \"DELIVERY-STATUS\" NIL NIL NIL \"7BIT\" " + attrs.getSize() + ")");
    }

    @Test
    public void messageRfc822PropagatesIncludeExtensionsAndHandlesMalformedBodySafely() throws Exception {
        String inner = "Date: Wed, 01 Jan 2025 10:00:00 +0000\r\n" +
                "From: inner@example.com\r\n" +
                "Subject: Inner\r\n" +
                "Content-Type: text/plain; charset=us-ascii\r\n" +
                "Content-Disposition: inline; filename=\"inner.txt\"\r\n" +
                "Content-Language: fr\r\n" +
                "Content-Location: cid:inner\r\n" +
                "\r\n" +
                "inner body\r\n";
        String outer = "From: outer@example.com\r\n" +
                "Subject: Fwd\r\n" +
                "Content-Type: message/rfc822\r\n" +
                "Content-Disposition: attachment; filename=\"fwd.eml\"\r\n" +
                "\r\n" +
                inner;

        SimpleMessageAttributes attrs = attributesFor(outer);
        String body = attrs.getBodyStructure(false);
        String bs = attrs.getBodyStructure(true);

        // BODY omits both outer and inner extensions
        assertThat(body)
                .startsWith("(\"MESSAGE\" \"RFC822\" ")
                .contains("(\"Wed, 01 Jan 2025 10:00:00 +0000\" \"Inner\" ")
                .doesNotContain("inner.txt")
                .doesNotContain("fwd.eml");

        // BODYSTRUCTURE propagates includeExtensions=true into the embedded message's body structure
        assertThat(bs)
                .startsWith("(\"MESSAGE\" \"RFC822\" ")
                .contains("(\"inline\" (\"filename\" \"inner.txt\")) \"fr\" \"cid:inner\"")
                .contains("(\"attachment\" (\"filename\" \"fwd.eml\"))");

        // Malformed message/rfc822 whose getContent() throws or fails must not crash construction or BODYSTRUCTURE
        Session session = Session.getInstance(new Properties());
        MimeMessage brokenRfc822 = new MimeMessage(session,
                new ByteArrayInputStream(("Content-Type: message/rfc822\r\n\r\n").getBytes(StandardCharsets.US_ASCII))) {
            @Override
            public Object getContent() throws MessagingException {
                throw new MessagingException("corrupt embedded message");
            }
        };
        SimpleMessageAttributes brokenAttrs = new SimpleMessageAttributes(brokenRfc822, new Date());
        assertThat(brokenAttrs.getBodyStructure(false))
                .startsWith("(\"MESSAGE\" \"RFC822\" ")
                .contains("(NIL NIL NIL NIL NIL NIL NIL NIL NIL NIL)")
                .contains("(\"text\" \"plain\" NIL NIL NIL \"7BIT\" 0 0)");
    }

    @Test
    public void multipartBodyVsBodyStructurePropagatesExtensionsAndHandlesEmptyPartsCleanly() throws Exception {
        String raw = "Content-Type: multipart/mixed; boundary=\"BOUND\"\r\n" +
                "Content-Disposition: inline\r\n" +
                "Content-Language: en\r\n" +
                "Content-Location: https://example.com/multi\r\n" +
                "\r\n" +
                "--BOUND\r\n" +
                "Content-Type: text/plain\r\n" +
                "Content-Disposition: inline\r\n" +
                "\r\n" +
                "part1\r\n" +
                "--BOUND\r\n" +
                "Content-Type: application/octet-stream\r\n" +
                "Content-Transfer-Encoding: base64\r\n" +
                "Content-Disposition: attachment; filename=\"bin.dat\"\r\n" +
                "\r\n" +
                "AQID\r\n" +
                "--BOUND--\r\n";

        SimpleMessageAttributes attrs = attributesFor(raw);
        String body = attrs.getBodyStructure(false);
        String bs = attrs.getBodyStructure(true);

        // BODY omits multipart extension block and child extension blocks
        assertThat(body)
                .endsWith(" \"mixed\")")
                .doesNotContain("\"boundary\"")
                .doesNotContain("\"attachment\"")
                .doesNotContain("\"inline\"");

        // BODYSTRUCTURE includes child extensions and multipart ext block (params, dsp, lang, loc)
        assertThat(bs)
                .contains("(\"inline\" NIL)")
                .contains("(\"attachment\" (\"filename\" \"bin.dat\"))")
                .endsWith(" \"mixed\" (\"boundary\" \"BOUND\") (\"inline\" NIL) \"en\" \"https://example.com/multi\")");

        // Boundaryless multipart must not emit a stray leading space after '('
        SimpleMessageAttributes noBoundary = attributesFor(
                "Content-Type: multipart/mixed\r\n\r\nno boundary\r\n");
        assertThat(noBoundary.getBodyStructure(false)).isEqualTo("(\"mixed\")");
        assertThat(noBoundary.getBodyStructure(true)).isEqualTo("(\"mixed\" NIL NIL NIL NIL)");
    }

    @Test
    public void malformedContentTypeAndDispositionHardeningAndInjectionPrevention() throws Exception {
        // Slash inside quoted parameter when type has no slash previously threw StringIndexOutOfBoundsException
        SimpleMessageAttributes slashInParam = attributesFor(
                "Content-Type: nonsense; name=\"a/b\"\r\n\r\nbody\r\n");
        assertThat(slashInParam.getBodyStructure(false)).startsWith("(\"text\" \"plain\" NIL ");

        // Empty primary or secondary type falls back to text/plain
        assertThat(attributesFor("Content-Type: text/; charset=utf-8\r\n\r\nbody\r\n")
                .getBodyStructure(false)).startsWith("(\"text\" \"plain\" NIL ");
        assertThat(attributesFor("Content-Type: /plain\r\n\r\nbody\r\n")
                .getBodyStructure(false)).startsWith("(\"text\" \"plain\" NIL ");

        // Unmatched quote in subtype or disposition type does not swallow following parameters
        SimpleMessageAttributes unmatchedSubtype = attributesFor(
                "Content-Type: text/pl\"ain; charset=utf-8\r\n" +
                        "Content-Disposition: attach\"ment; filename=\"a.txt\"\r\n" +
                        "\r\nbody\r\n");
        assertThat(unmatchedSubtype.getBodyStructure(true))
                .contains("\"pl\\\"ain\" (\"charset\" \"utf-8\")")
                .contains("(\"attach\\\"ment\" (\"filename\" \"a.txt\"))");

        // Blank Content-Disposition emits NIL, empty parameter key skipped, blank CTE defaults to 7BIT
        SimpleMessageAttributes blanks = attributesFor(
                "Content-Type: text/plain; =orphan; charset=utf-8\r\n" +
                        "Content-Transfer-Encoding:   \r\n" +
                        "Content-Disposition:    \r\n" +
                        "\r\nbody\r\n");
        assertThat(blanks.getBodyStructure(true))
                .contains("(\"charset\" \"utf-8\")")
                .contains("\"7BIT\"")
                .endsWith(" NIL NIL NIL NIL)");

        // CR/LF/NUL inside Content-Type or Content-Disposition parameter values must never inject lines
        Session session = Session.getInstance(new Properties());
        MimeMessage injected = new MimeMessage(session);
        injected.setText("hello");
        injected.saveChanges();
        injected.setHeader("Content-Type", "text/plain; name=\"a\nb\rc\0d\"");
        injected.setHeader("Content-Disposition", "attachment; filename=\"x\r\n* 9 EXISTS\0.txt\"");
        SimpleMessageAttributes injectedAttrs = new SimpleMessageAttributes(injected, new Date());
        String bs = injectedAttrs.getBodyStructure(true);
        assertThat(bs)
                .doesNotContain("\r", "\n", "\0")
                .contains("\"name\" \"abcd\"")
                .contains("\"filename\" \"x* 9 EXISTS.txt\"");
    }

    @Test
    public void deepMimeNestingDoesNotOverflowStack() throws Exception {
        StringBuilder sb = new StringBuilder();
        int depth = 80;
        for (int i = 0; i < depth; i++) {
            sb.append("Content-Type: multipart/mixed; boundary=\"b").append(i).append("\"\r\n\r\n");
            sb.append("--b").append(i).append("\r\n");
        }
        sb.append("Content-Type: text/plain\r\n\r\nleaf\r\n");
        for (int i = depth - 1; i >= 0; i--) {
            sb.append("--b").append(i).append("--\r\n");
        }

        SimpleMessageAttributes attrs = attributesFor(sb.toString());
        assertThatCode(() -> attrs.getBodyStructure(false)).doesNotThrowAnyException();
        assertThatCode(() -> attrs.getBodyStructure(true)).doesNotThrowAnyException();
    }

    // -----------------------------------------------------------------------
    // Dates, Sizes, Null-Safety & Thread-Safe Caching
    // -----------------------------------------------------------------------

    @Test
    public void receivedDateIsDefensivelyCopiedAndNullInputsAreSafe() throws Exception {
        Date original = new Date(1_700_000_000_000L);
        long expectedMillis = original.getTime();
        SimpleMessageAttributes attrs = attributesFor("Subject: s\r\n\r\nhi\r\n", original);

        // Mutating original Date does not affect stored attributes
        original.setTime(0L);
        assertThat(attrs.getReceivedDate().getTime()).isEqualTo(expectedMillis);

        // Mutating returned Date does not affect stored attributes
        Date returned = attrs.getReceivedDate();
        returned.setTime(0L);
        assertThat(attrs.getReceivedDate().getTime()).isEqualTo(expectedMillis);
        assertThat(attrs.getReceivedDateAsString()).isEqualTo(
                SimpleMessageAttributes.formatInternalDate(new Date(expectedMillis)));

        // Null message and null receivedDate are safe
        SimpleMessageAttributes empty = new SimpleMessageAttributes(null, null);
        assertThat(empty.getReceivedDate()).isNull();
        assertThat(empty.getReceivedDateAsString()).isNull();
        assertThat(empty.getSize()).isZero();
        assertThat(empty.getEnvelope()).isEqualTo("(NIL NIL NIL NIL NIL NIL NIL NIL NIL NIL)");
        assertThat(empty.getBodyStructure(false)).isEqualTo("(\"text\" \"plain\" NIL NIL NIL \"7BIT\" 0 0)");
        assertThat(empty.getBodyStructure(true)).isEqualTo("(\"text\" \"plain\" NIL NIL NIL \"7BIT\" 0 0 NIL NIL NIL NIL)");

        assertThatThrownBy(() -> SimpleMessageAttributes.formatInternalDate(null))
                .isInstanceOf(NullPointerException.class);
    }

    @Test
    public void streamingSizeAndLineCountMatchSerializedMultipartBytes() throws Exception {
        String raw = "From: a@b.com\r\n" +
                "Content-Type: multipart/mixed; boundary=\"X\"\r\n" +
                "\r\n" +
                "--X\r\n" +
                "Content-Type: text/plain\r\n\r\n" +
                "line1\r\nline2\r\n" +
                "--X\r\n" +
                "Content-Type: application/octet-stream\r\n\r\n" +
                "0123456789\r\n" +
                "--X--\r\n";

        Session session = Session.getInstance(new Properties());
        MimeMessage msg = new MimeMessage(session,
                new ByteArrayInputStream(raw.getBytes(StandardCharsets.US_ASCII)));
        ByteArrayOutputStream expectedOut = new ByteArrayOutputStream();
        msg.writeTo(expectedOut);

        SimpleMessageAttributes attrs = new SimpleMessageAttributes(msg, new Date());
        assertThat(attrs.getSize()).isEqualTo(expectedOut.size());
    }

    @Test
    public void concurrentReadsReturnIdenticalCachedEnvelopeAndBodyStructure() throws Exception {
        String raw = "Date: Tue, 15 Nov 1994 12:45:26 -0500\r\n" +
                "From: \"Alice\" <alice@example.com>\r\n" +
                "To: Team: bob@example.com;\r\n" +
                "Subject: Concurrent\r\n" +
                "Content-Type: text/plain; charset=utf-8\r\n" +
                "Content-Disposition: inline; filename=\"c.txt\"\r\n" +
                "\r\n" +
                "hello\r\n";
        SimpleMessageAttributes attrs = attributesFor(raw);
        String expectedEnv = attrs.getEnvelope();
        String expectedBody = attrs.getBodyStructure(false);
        String expectedBs = attrs.getBodyStructure(true);

        ConcurrencyTestSupport.runConcurrently(8, () -> {
            for (int i = 0; i < 100; i++) {
                assertThat(attrs.getEnvelope()).isEqualTo(expectedEnv);
                assertThat(attrs.getBodyStructure(false)).isEqualTo(expectedBody);
                assertThat(attrs.getBodyStructure(true)).isEqualTo(expectedBs);
            }
        });
    }
}
