package com.icegreen.greenmail.store;

import org.junit.Test;

import java.nio.charset.StandardCharsets;

import static com.icegreen.greenmail.store.SimpleMessageAttributesTestSupport.attributes;
import static com.icegreen.greenmail.store.SimpleMessageAttributesTestSupport.bodyStructure;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

/**
 * Edge-case tests for {@link SimpleMessageAttributes#getBodyStructure(boolean)} covering
 * parameter quoting/semicolons, type/subtype/description/disposition escaping, malformed
 * Content-Type headers, repeated Content-Disposition, boundaryless multiparts, and embedded
 * {@code message/rfc822} parts missing a Date header.
 */
public class SimpleMessageAttributesBodyStructureTest {

    // -----------------------------------------------------------------------
    // Parameter quoting & semicolons
    // -----------------------------------------------------------------------

    @Test
    public void dispositionParameterTrailingBackslashIsEscaped() throws Exception {
        String bs = bodyStructure("From: a@b.com\r\n"
                + "Content-Type: text/plain\r\n"
                + "Content-Disposition: attachment; filename=\"evil\\\"\r\n"
                + "\r\nbody\r\n", true);
        assertThat(bs).contains("\"filename\" \"evil\\\\\"");
    }

    @Test
    public void contentTypeParameterQuoteIsEscaped() throws Exception {
        String bs = bodyStructure("From: a@b.com\r\n"
                + "Content-Type: text/plain; name=\"ev\\\"il\"\r\n"
                + "\r\nbody\r\n", true);
        assertThat(bs).contains("\"name\" \"ev\\\\\\\"il\"");
    }

    @Test
    public void plainParameterIsUnchanged() throws Exception {
        String bs = bodyStructure("From: a@b.com\r\n"
                + "Content-Type: text/plain; charset=\"utf-8\"\r\n"
                + "\r\nbody\r\n", true);
        assertThat(bs).contains("\"charset\" \"utf-8\"");
    }

    @Test
    public void semicolonInsideQuotedFilenameKeepsSingleParameter() throws Exception {
        String bs = bodyStructure("From: a@b.com\r\n"
                + "Content-Type: text/plain\r\n"
                + "Content-Disposition: attachment; filename=\"Invoice; final.pdf\"\r\n"
                + "\r\nbody\r\n", true);
        assertThat(bs).contains("\"filename\" \"Invoice; final.pdf\"");
    }

    @Test
    public void semicolonInsideQuotedContentTypeParameterKeepsSingleParameter() throws Exception {
        String bs = bodyStructure("From: a@b.com\r\n"
                + "Content-Type: text/plain; name=\"a;b\"\r\n"
                + "\r\nbody\r\n", true);
        assertThat(bs).contains("\"name\" \"a;b\"");
    }

    @Test
    public void parameterWithoutValueIsIgnored() throws Exception {
        String bs = bodyStructure("From: a@b.com\r\n"
                + "Content-Type: text/plain; charset=us-ascii; broken\r\n"
                + "\r\nbody\r\n", true);
        assertThat(bs).contains("\"charset\" \"us-ascii\"");
    }

    // -----------------------------------------------------------------------
    // Type, subtype, Content-Disposition & Content-Description escaping
    // -----------------------------------------------------------------------

    @Test
    public void escapesQuoteInTextSubtype() throws Exception {
        String raw = "From: a@b.com\r\nTo: c@d.com\r\nSubject: x\r\n"
                + "Content-Type: text/pl\"ain\r\n\r\nbody\r\n";
        assertThat(bodyStructure(raw, true))
                .contains("\"pl\\\"ain\"")
                .doesNotContain("\"pl\"ain\"");
    }

    @Test
    public void escapesQuoteInTypeAndSubtype() throws Exception {
        String raw = "From: a@b.com\r\nTo: c@d.com\r\nSubject: x\r\n"
                + "Content-Type: appli\"cation/oct\"et\r\n\r\nbody\r\n";
        assertThat(bodyStructure(raw, true))
                .contains("\"APPLI\\\"CATION\"")
                .contains("\"OCT\\\"ET\"");
    }

    @Test
    public void bodyStructureEscapesDispositionType() throws Exception {
        String raw = "Content-Type: application/octet-stream\r\n"
                + "Content-Disposition: attachment\"injected\r\n"
                + "Content-Transfer-Encoding: base64\r\n"
                + "\r\n"
                + "AAEC\r\n";
        // The sender-controlled disposition type must not break the IMAP quoted string.
        assertThat(attributes(raw, StandardCharsets.ISO_8859_1).getBodyStructure(true))
                .contains("attachment\\\"injected");
    }

    @Test
    public void textPartBodyStructureEscapesContentDescription() throws Exception {
        String raw = "From: a@b.com\r\n"
                + "Subject: x\r\n"
                + "Content-Type: text/plain\r\n"
                + "Content-Description: he\"llo\\world\r\n"
                + "\r\n"
                + "body\r\n";
        assertThat(attributes(raw, StandardCharsets.US_ASCII).getBodyStructure(false))
                .contains("\"he\\\"llo\\\\world\"");
    }

    @Test
    public void nonTextPartBodyStructureEscapesContentDescription() throws Exception {
        String raw = "From: a@b.com\r\n"
                + "Subject: x\r\n"
                + "Content-Type: application/octet-stream\r\n"
                + "Content-Description: ev\"il\r\n"
                + "\r\n"
                + "body\r\n";
        assertThat(attributes(raw, StandardCharsets.US_ASCII).getBodyStructure(false))
                .contains("\"ev\\\"il\"");
    }

    // -----------------------------------------------------------------------
    // Malformed Content-Type, repeated Content-Disposition & boundaryless multipart
    // -----------------------------------------------------------------------

    @Test
    public void contentTypeWithoutSlashDoesNotFailStoring() throws Exception {
        // Content-Type header carries no subtype ("no '/'"). Parsing must not throw.
        String bs = bodyStructure("From: a@b.com\r\n"
                + "Content-Type: nonsense\r\n"
                + "\r\nbody\r\n", true);
        assertThat(bs).startsWith("(\"text\" \"plain\"");
    }

    @Test
    public void emptyContentTypeDoesNotFailStoring() throws Exception {
        String bs = bodyStructure("From: a@b.com\r\n"
                + "Content-Type: \r\n"
                + "\r\nbody\r\n", true);
        assertThat(bs).startsWith("(\"text\" \"plain\"");
    }

    @Test
    public void contentTypeWithoutSlashButWithParametersDoesNotFailStoring() throws Exception {
        String bs = bodyStructure("From: a@b.com\r\n"
                + "Content-Type: weird; charset=us-ascii\r\n"
                + "\r\nbody\r\n", true);
        assertThat(bs).startsWith("(\"text\" \"plain\"");
    }

    @Test
    public void repeatedContentDispositionDoesNotFailStoring() throws Exception {
        // Two Content-Disposition headers made Header.create throw IllegalArgumentException
        // during construction, crashing message store and FETCH BODYSTRUCTURE.
        String bs = bodyStructure("From: a@b.com\r\n"
                + "Content-Type: text/plain\r\n"
                + "Content-Disposition: attachment; filename=\"a.txt\"\r\n"
                + "Content-Disposition: inline\r\n"
                + "\r\nbody\r\n", true);
        // First occurrence is used for the disposition extension field.
        assertThat(bs).startsWith("(\"text\" \"plain\"");
        assertThat(bs).contains("(\"attachment\" (\"filename\" \"a.txt\"))");
    }

    @Test
    public void singleContentDispositionIsUnchanged() throws Exception {
        String bs = bodyStructure("From: a@b.com\r\n"
                + "Content-Type: text/plain\r\n"
                + "Content-Disposition: inline\r\n"
                + "\r\nbody\r\n", true);
        assertThat(bs).contains("\"inline\"");
    }

    @Test
    public void multipartWithoutBoundaryFetchesBodyStructure() throws Exception {
        // A sender declares multipart/* but the body can not be split into parts (no boundary).
        // The message stores fine but leaves the parts array unset, so BODYSTRUCTURE must not
        // dereference it and fail the whole FETCH.
        SimpleMessageAttributes attrs = attributes("From: a@b.com\r\n"
                + "Content-Type: multipart/mixed\r\n"
                + "\r\nnot really multipart\r\n");
        assertThatCode(() -> attrs.getBodyStructure(true)).doesNotThrowAnyException();
        assertThat(attrs.getBodyStructure(true)).contains("\"mixed\"");
    }

    @Test
    public void multipartAlternativeWithoutBoundaryFetchesBodyStructure() throws Exception {
        SimpleMessageAttributes attrs = attributes("From: a@b.com\r\n"
                + "Content-Type: multipart/alternative\r\n"
                + "\r\nbody\r\n");
        assertThatCode(() -> attrs.getBodyStructure(false)).doesNotThrowAnyException();
        assertThat(attrs.getBodyStructure(false)).contains("\"alternative\"");
    }

    // -----------------------------------------------------------------------
    // Embedded message/rfc822 missing inner Date
    // -----------------------------------------------------------------------

    @Test
    public void rfc822PartWithoutInnerDateFetchesBodyStructure() throws Exception {
        // The inner message has no Date header, so the embedded part carries no envelope date.
        // BODYSTRUCTURE embeds that part's ENVELOPE and must not fail on the missing date.
        String inner = "From: inner@x.com\r\nSubject: hi\r\n\r\nbody\r\n";
        String bs = bodyStructure("From: a@b.com\r\n"
                + "Subject: fwd\r\n"
                + "Content-Type: message/rfc822\r\n"
                + "\r\n" + inner, false);
        assertThat(bs).startsWith("(\"MESSAGE\" \"RFC822\"");
    }

    @Test
    public void rfc822PartWithoutInnerDateEmitsNilEnvelopeDate() throws Exception {
        String inner = "From: inner@x.com\r\nSubject: hi\r\n\r\nbody\r\n";
        String bs = bodyStructure("From: a@b.com\r\n"
                + "Subject: fwd\r\n"
                + "Content-Type: message/rfc822\r\n"
                + "\r\n" + inner, false);
        // The embedded ENVELOPE begins with a NIL date instead of a quoted empty string.
        assertThat(bs).contains("(NIL \"hi\"");
    }

    @Test
    public void rfc822AttachmentInMultipartFetchesBodyStructure() throws Exception {
        // Common case: a forwarded mail attached as message/rfc822 whose inner message has no Date.
        String inner = "From: inner@x.com\r\nSubject: hi\r\n\r\nbody\r\n";
        String bs = bodyStructure("From: a@b.com\r\n"
                + "Content-Type: multipart/mixed; boundary=\"B\"\r\n"
                + "\r\n"
                + "--B\r\nContent-Type: text/plain\r\n\r\nsee attached\r\n"
                + "--B\r\nContent-Type: message/rfc822\r\n\r\n" + inner
                + "--B--\r\n", false);
        assertThat(bs).contains("\"MESSAGE\" \"RFC822\"");
    }
}
