package com.icegreen.greenmail;

import com.icegreen.greenmail.configuration.GreenMailConfiguration;
import com.icegreen.greenmail.junit.GreenMailRule;
import com.icegreen.greenmail.test.MailTestSupport;
import com.icegreen.greenmail.test.MailTestSupport.AttachmentSpec;
import com.icegreen.greenmail.util.GreenMail;
import com.icegreen.greenmail.util.GreenMailUtil;
import com.icegreen.greenmail.util.ServerSetupTest;
import jakarta.mail.Message;
import jakarta.mail.MessagingException;
import jakarta.mail.Multipart;
import jakarta.mail.Part;
import jakarta.mail.Transport;
import jakarta.mail.internet.InternetAddress;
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
    private static final String MULTIPART_WITH_ATTACHMENT =
        "MIME-Version: 1.0\r\n" +
            "Content-Type: multipart/mixed; boundary=\"b1\"\r\n" +
            "\r\n" +
            "--b1\r\n" +
            "Content-Type: text/plain\r\n" +
            "\r\n" +
            "body text\r\n" +
            "--b1\r\n" +
            "Content-Type: application/octet-stream\r\n" +
            "Content-Disposition: attachment; filename=\"file.bin\"\r\n" +
            "\r\n" +
            "data\r\n" +
            "--b1--\r\n";
    private static final String SINGLE_PART_ATTACHMENT =
        "MIME-Version: 1.0\r\n" +
            "Content-Type: application/octet-stream\r\n" +
            "Content-Disposition: attachment; filename=\"file.bin\"\r\n" +
            "\r\n" +
            "data\r\n";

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
    public void messageIdIsPreservedForAllRecipients() throws MessagingException, IOException {
        String messageId = "<sent-by-client@example.com>";
        sendUnchanged("To: " + TO + ", to2@example.com\r\n" +
            "Message-ID: " + messageId + "\r\n" +
            MULTIPART_WITH_ATTACHMENT);

        MimeMessage[] received = greenMail.getReceivedMessages();
        assertThat(received).hasSize(2);
        for (MimeMessage message : received) {
            assertThat(((Multipart) message.getContent()).getCount()).isEqualTo(1);
            assertThat(message.getMessageID()).isEqualTo(messageId);
        }
    }

    @Test
    public void messageIdOfSinglePartAttachmentIsPreserved() throws MessagingException, IOException {
        String messageId = "<sent-by-client@example.com>";
        sendUnchanged("To: " + TO + "\r\n" +
            "Message-ID: " + messageId + "\r\n" +
            SINGLE_PART_ATTACHMENT);

        MimeMessage[] received = greenMail.getReceivedMessages();
        assertThat(received).hasSize(1);
        assertThat(received[0].getDisposition()).isNull();
        assertThat(received[0].getContent()).isEqualTo("");
        assertThat(received[0].getMessageID()).isEqualTo(messageId);
    }

    @Test
    public void missingMessageIdIsNotAdded() throws MessagingException, IOException {
        sendUnchanged("To: " + TO + "\r\n" + MULTIPART_WITH_ATTACHMENT);
        sendUnchanged("To: " + TO + "\r\n" + SINGLE_PART_ATTACHMENT);

        MimeMessage[] received = greenMail.getReceivedMessages();
        assertThat(received).hasSize(2);
        assertThat(((Multipart) received[0].getContent()).getCount()).isEqualTo(1);
        assertThat(received[0].getMessageID()).isNull();
        assertThat(received[1].getContent()).isEqualTo("");
        assertThat(received[1].getMessageID()).isNull();
    }

    /**
     * Unlike Transport.send(), sendMessage() leaves the Message-ID as it is.
     */
    private void sendUnchanged(String messageWithoutFrom) throws MessagingException {
        MimeMessage message = GreenMailUtil.newMimeMessage("From: " + FROM + "\r\n" + messageWithoutFrom);
        try (var transport = greenMail.getSmtp().createSession().getTransport("smtp")) {
            transport.connect();
            transport.sendMessage(message, message.getAllRecipients());
        }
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
    public void messageWithOnlyAttachmentsInNestedMultipartPrunesEmptyNestedPart()
        throws MessagingException, IOException {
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
        assertThat(multipart.getCount()).isEqualTo(1);
        assertThat(multipart.getBodyPart(0).getContentType()).startsWith("text/plain");
        assertThat(multipart.getBodyPart(0).getContent()).isEqualTo("body text");
    }

    @Test
    public void messageWithOnlyNestedAttachmentsIsAccepted() throws MessagingException, IOException {
        MimeMultipart innerAttachments = new MimeMultipart();
        innerAttachments.addBodyPart(newAttachment());
        MimeBodyPart nested = new MimeBodyPart();
        nested.setContent(innerAttachments);

        GreenMailUtil.sendMessageBody(TO, FROM, "only nested attachment", new MimeMultipart(nested), null,
            greenMail.getSmtp().getServerSetup());

        MimeMessage[] received = greenMail.getReceivedMessages();
        assertThat(received).hasSize(1);
        assertThat(received[0].getSubject()).isEqualTo("only nested attachment");
        assertThatOnlyEmptyTextRemains((Multipart) received[0].getContent());
    }

    @Test
    public void nestedMultipartWithTextAndAttachmentPreservesText() throws MessagingException, IOException {
        MimeBodyPart outerText = new MimeBodyPart();
        outerText.setText("outer text");
        MimeBodyPart innerText = new MimeBodyPart();
        innerText.setText("inner text");
        MimeMultipart nestedMultipart = new MimeMultipart(innerText, newAttachment());
        MimeBodyPart nested = new MimeBodyPart();
        nested.setContent(nestedMultipart);

        GreenMailUtil.sendMessageBody(TO, FROM, "nested mixed", new MimeMultipart(outerText, nested), null,
            greenMail.getSmtp().getServerSetup());

        MimeMessage[] received = greenMail.getReceivedMessages();
        assertThat(received).hasSize(1);
        Multipart outer = (Multipart) received[0].getContent();
        assertThat(outer.getCount()).isEqualTo(2);
        assertThat(outer.getBodyPart(0).getContent()).isEqualTo("outer text");
        Multipart inner = (Multipart) outer.getBodyPart(1).getContent();
        assertThat(inner.getCount()).isEqualTo(1);
        assertThat(inner.getBodyPart(0).getContentType()).startsWith("text/plain");
        assertThat(inner.getBodyPart(0).getContent()).isEqualTo("inner text");
    }

    @Test
    public void singlePartAttachmentMessageIsDiscarded() throws MessagingException, IOException {
        MimeMessage message = new MimeMessage(greenMail.getSmtp().createSession());
        message.setFrom(new InternetAddress(FROM));
        message.setRecipient(Message.RecipientType.TO, new InternetAddress(TO));
        message.setSubject("single part attachment");
        message.setContent("pdf-bytes", "application/octet-stream");
        message.setDisposition(Part.ATTACHMENT);
        message.setFileName("report.pdf");
        Transport.send(message);

        MimeMessage[] received = greenMail.getReceivedMessages();
        assertThat(received).hasSize(1);
        MimeMessage stored = received[0];
        assertThat(stored.getSubject()).isEqualTo("single part attachment");
        assertThat(stored.getContentType()).startsWith("text/plain");
        assertThat(stored.getDisposition()).isNull();
        assertThat(stored.getFileName()).isNull();
        assertThat(stored.getContent()).isEqualTo("");
    }

    @Test
    public void multipartWithoutAttachmentsIsUnaffected() throws MessagingException, IOException {
        MimeBodyPart plain = new MimeBodyPart();
        plain.setText("plain body");
        MimeBodyPart html = new MimeBodyPart();
        html.setContent("<p>html body</p>", "text/html; charset=us-ascii");
        MimeMultipart alternative = new MimeMultipart("alternative", plain, html);

        GreenMailUtil.sendMessageBody(TO, FROM, "alternative", alternative, null,
            greenMail.getSmtp().getServerSetup());

        MimeMessage[] received = greenMail.getReceivedMessages();
        assertThat(received).hasSize(1);
        Multipart multipart = (Multipart) received[0].getContent();
        assertThat(multipart.getCount()).isEqualTo(2);
        assertThat(multipart.getBodyPart(0).getContent()).isEqualTo("plain body");
        assertThat(multipart.getBodyPart(1).getContent()).isEqualTo("<p>html body</p>");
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
