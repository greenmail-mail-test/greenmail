package com.icegreen.greenmail;

import com.icegreen.greenmail.configuration.GreenMailConfiguration;
import com.icegreen.greenmail.junit.GreenMailRule;
import com.icegreen.greenmail.test.MailTestSupport;
import com.icegreen.greenmail.test.MailTestSupport.AttachmentSpec;
import com.icegreen.greenmail.util.GreenMail;
import com.icegreen.greenmail.util.GreenMailUtil;
import com.icegreen.greenmail.util.ServerSetupTest;
import jakarta.mail.MessagingException;
import jakarta.mail.Multipart;
import jakarta.mail.Part;
import jakarta.mail.internet.MimeBodyPart;
import jakarta.mail.internet.MimeMessage;
import jakarta.mail.internet.MimeMultipart;
import org.junit.Rule;
import org.junit.Test;

import java.io.IOException;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Verifies that the discard-attachments option strips attachment MIME parts
 * before storing a message, while preserving text body parts (and leaving
 * attachments intact when disabled).
 */
public class DiscardAttachmentsTest {

    private static final String TO = "to@example.com";
    private static final String FROM = "from@example.com";

    @Rule
    public final GreenMailRule greenMail = new GreenMailRule(ServerSetupTest.SMTP)
        .withConfiguration(new GreenMailConfiguration().withDiscardAttachments());

    @Test
    public void attachmentIsDiscarded() throws MessagingException, IOException {
        MailTestSupport.sendMultipartMessageWithAttachments(
            greenMail.getSmtp().createSession(), FROM, TO, "test with attachment", "body text",
            AttachmentSpec.of("attachment.txt", "application/octet-stream", "attachment content"));

        MimeMessage[] received = greenMail.getReceivedMessages();
        assertThat(received).hasSize(1);

        MimeMessage stored = received[0];
        assertThat(stored.getContent()).isInstanceOf(Multipart.class);

        Multipart multipart = (Multipart) stored.getContent();
        // Only the text body part should remain; the attachment part must be gone
        assertThat(multipart.getCount()).isEqualTo(1);
        assertThat(multipart.getBodyPart(0).getContentType()).startsWith("text/plain");
        assertThat(multipart.getBodyPart(0).getContent()).isEqualTo("body text");
    }

    @Test
    public void bodyTextIsPreserved() throws MessagingException, IOException {
        MailTestSupport.sendMultipartMessageWithAttachments(
            greenMail.getSmtp().createSession(), FROM, TO, "test with attachment", "hello world",
            AttachmentSpec.of("report.pdf", "application/octet-stream", "PDF bytes"));

        MimeMessage stored = greenMail.getReceivedMessages()[0];
        Multipart multipart = (Multipart) stored.getContent();
        assertThat(multipart.getBodyPart(0).getContent()).isEqualTo("hello world");
    }

    @Test
    public void plainTextMessageWithoutAttachmentIsUnaffected() throws MessagingException, IOException {
        GreenMailUtil.sendTextEmail(TO, FROM, "subject", "plain body", greenMail.getSmtp().getServerSetup());

        MimeMessage[] received = greenMail.getReceivedMessages();
        assertThat(received).hasSize(1);
        // Plain text messages have no Multipart content; content must pass through unchanged
        assertThat(received[0].getContent().toString().trim()).isEqualTo("plain body");
    }

    @Test
    public void multipleAttachmentsAreAllDiscarded() throws MessagingException, IOException {
        MailTestSupport.sendMultipartMessageWithAttachments(
            greenMail.getSmtp().createSession(), FROM, TO, "multi-attachment", "body",
            AttachmentSpec.of("file1.bin", "application/octet-stream", "data1"),
            AttachmentSpec.of("file2.pdf", "application/pdf", "data2"));

        MimeMessage stored = greenMail.getReceivedMessages()[0];
        Multipart multipart = (Multipart) stored.getContent();
        assertThat(multipart.getCount()).isEqualTo(1);
        assertThat(multipart.getBodyPart(0).getContent()).isEqualTo("body");
    }

    @Test
    public void messageWithOnlyAnAttachmentIsAccepted() throws MessagingException, IOException {
        MimeMultipart onlyAttachment = new MimeMultipart();
        onlyAttachment.addBodyPart(newAttachment());

        GreenMailUtil.sendMessageBody(TO, FROM, "only attachment", onlyAttachment, null,
            greenMail.getSmtp().getServerSetup());

        MimeMessage[] received = greenMail.getReceivedMessages();
        assertThat(received).hasSize(1);
        assertThat(received[0].getSubject()).isEqualTo("only attachment");
        assertThatOnlyEmptyTextRemains((Multipart) received[0].getContent());
    }

    @Test
    public void messageWithOnlyAttachmentsInNestedMultipartIsAccepted() throws MessagingException, IOException {
        MimeBodyPart text = new MimeBodyPart();
        text.setText("body text");
        MimeMultipart onlyAttachment = new MimeMultipart();
        onlyAttachment.addBodyPart(newAttachment());
        MimeBodyPart nested = new MimeBodyPart();
        nested.setContent(onlyAttachment);

        GreenMailUtil.sendMessageBody(TO, FROM, "nested attachment", new MimeMultipart(text, nested), null,
            greenMail.getSmtp().getServerSetup());

        MimeMessage[] received = greenMail.getReceivedMessages();
        assertThat(received).hasSize(1);
        Multipart multipart = (Multipart) received[0].getContent();
        assertThat(multipart.getCount()).isEqualTo(2);
        assertThat(multipart.getBodyPart(0).getContent()).isEqualTo("body text");
        assertThatOnlyEmptyTextRemains((Multipart) multipart.getBodyPart(1).getContent());
    }

    private static MimeBodyPart newAttachment() throws MessagingException {
        MimeBodyPart attachment = new MimeBodyPart();
        attachment.setContent("data", "application/octet-stream");
        attachment.setDisposition(Part.ATTACHMENT);
        attachment.setFileName("file.bin");
        return attachment;
    }

    private static void assertThatOnlyEmptyTextRemains(Multipart multipart) throws MessagingException, IOException {
        assertThat(multipart.getCount()).isEqualTo(1);
        assertThat(multipart.getBodyPart(0).getContentType()).startsWith("text/plain");
        assertThat(multipart.getBodyPart(0).getContent()).isEqualTo("");
    }

    @Test
    public void withoutOptionAttachmentIsStored() throws MessagingException, IOException {
        GreenMail plain = new GreenMail(ServerSetupTest.SMTP.dynamicPort());
        try {
            plain.start();
            MailTestSupport.sendMultipartMessageWithAttachments(
                plain.getSmtp().createSession(), FROM, TO, "no-discard", "body",
                AttachmentSpec.of("file.bin", "application/octet-stream", "data"));

            MimeMessage stored = plain.getReceivedMessages()[0];
            Multipart multipart = (Multipart) stored.getContent();
            assertThat(multipart.getCount()).isEqualTo(2);
        } finally {
            plain.stop();
        }
    }
}
