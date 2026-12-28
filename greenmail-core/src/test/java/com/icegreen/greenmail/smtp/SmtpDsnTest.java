package com.icegreen.greenmail.smtp;

import com.icegreen.greenmail.junit.GreenMailRule;
import com.icegreen.greenmail.test.SmtpTestClient;
import com.icegreen.greenmail.util.GreenMailUtil;
import com.icegreen.greenmail.util.ServerSetupTest;
import jakarta.mail.Address;
import jakarta.mail.BodyPart;
import jakarta.mail.Message;
import jakarta.mail.Multipart;
import jakarta.mail.Session;
import jakarta.mail.Transport;
import jakarta.mail.internet.InternetAddress;
import jakarta.mail.internet.MimeMessage;
import org.junit.Rule;
import org.junit.Test;

import java.util.Properties;

import static org.assertj.core.api.Assertions.assertThat;

public class SmtpDsnTest {

    @Rule
    public final GreenMailRule greenMail = new GreenMailRule(ServerSetupTest.SMTP);

    @Test
    public void mailAndRcptValidateRfc3461DsnParameters() throws Exception {
        try (SmtpTestClient client = SmtpTestClient.connect(greenMail.getSmtp())) {
            assertThat(client.readGreeting()).startsWith("220 ");
            assertThat(client.ehlo("dsn.example")).contains("250-DSN");

            // Invalid MAIL RET / ENVID -> 501
            assertThat(client.command("MAIL FROM:<sender@localhost> RET")).startsWith("501 5.5.4 ");
            assertThat(client.command("MAIL FROM:<sender@localhost> RET=INVALID")).startsWith("501 5.5.4 ");
            assertThat(client.command("MAIL FROM:<sender@localhost> ENVID")).startsWith("501 5.5.4 ");
            assertThat(client.command("MAIL FROM:<sender@localhost> ENVID=bad+2g")).startsWith("501 5.5.4 ");
            assertThat(client.command("MAIL FROM:<sender@localhost> ENVID=" + "x".repeat(101))).startsWith("501 5.5.4 ");

            // Valid MAIL RET + ENVID -> 250
            assertThat(client.command("MAIL FROM:<sender@localhost> RET=HDRS ENVID=env+2B1")).isEqualTo("250 OK");

            // Invalid RCPT NOTIFY / ORCPT -> 501
            assertThat(client.command("RCPT TO:<rcpt@localhost> NOTIFY=NEVER,FAILURE")).startsWith("501 5.5.4 ");
            assertThat(client.command("RCPT TO:<rcpt@localhost> NOTIFY=FAILURE,FAILURE")).startsWith("501 5.5.4 ");
            assertThat(client.command("RCPT TO:<rcpt@localhost> NOTIFY=UNKNOWN")).startsWith("501 5.5.4 ");
            assertThat(client.command("RCPT TO:<rcpt@localhost> NOTIFY=FAILURE,")).startsWith("501 5.5.4 ");
            assertThat(client.command("RCPT TO:<rcpt@localhost> ORCPT=no-semicolon")).startsWith("501 5.5.4 ");
            assertThat(client.command("RCPT TO:<rcpt@localhost> ORCPT=;user@localhost")).startsWith("501 5.5.4 ");
            assertThat(client.command("RCPT TO:<rcpt@localhost> ORCPT=rfc822;")).startsWith("501 5.5.4 ");
            assertThat(client.command("RCPT TO:<rcpt@localhost> ORCPT=rfc822;bad+zz")).startsWith("501 5.5.4 ");

            // Valid RCPT NOTIFY + ORCPT -> 250
            assertThat(client.command("RCPT TO:<rcpt@localhost> NOTIFY=NEVER ORCPT=rfc822;orig+2Btag@localhost")).isEqualTo("250 OK");

            assertThat(client.quit()).startsWith("221 ");
        }
    }

    @Test
    public void dsnParametersRejectedAfterHeloAndAcceptedAfterEhlo() throws Exception {
        try (SmtpTestClient client = SmtpTestClient.connect(greenMail.getSmtp())) {
            assertThat(client.readGreeting()).startsWith("220 ");

            // Plain HELO does not negotiate DSN
            assertThat(client.command("HELO plain.example")).startsWith("250 ");

            assertThat(client.command("MAIL FROM:<sender@localhost> RET=FULL")).startsWith("555 5.5.4 ");
            assertThat(client.command("MAIL FROM:<sender@localhost> ENVID=env-1")).startsWith("555 5.5.4 ");

            assertThat(client.command("MAIL FROM:<sender@localhost>")).isEqualTo("250 OK");
            assertThat(client.command("RCPT TO:<rcpt@localhost> NOTIFY=SUCCESS")).startsWith("555 5.5.4 ");
            assertThat(client.command("RCPT TO:<rcpt@localhost> ORCPT=rfc822;rcpt@localhost")).startsWith("555 5.5.4 ");

            // Upgrading to EHLO enables DSN parameters
            assertThat(client.ehlo("esmtp.example")).contains("250-DSN");
            assertThat(client.command("MAIL FROM:<sender@localhost> RET=HDRS ENVID=env-2")).isEqualTo("250 OK");
            assertThat(client.command("RCPT TO:<rcpt@localhost> NOTIFY=NEVER ORCPT=rfc822;rcpt@localhost")).isEqualTo("250 OK");

            // Downgrading back to HELO disables DSN parameters again
            assertThat(client.command("HELO downgrade.example")).startsWith("250 ");
            assertThat(client.command("MAIL FROM:<sender@localhost> RET=FULL")).startsWith("555 5.5.4 ");
            assertThat(client.command("MAIL FROM:<sender@localhost>")).isEqualTo("250 OK");
            assertThat(client.command("RCPT TO:<rcpt@localhost> NOTIFY=NEVER")).startsWith("555 5.5.4 ");

            assertThat(client.quit()).startsWith("221 ");
        }
    }

    @Test
    public void notifySuccessWithRetFullGeneratesRfc3464DsnWithFullMessage() throws Exception {
        try (SmtpTestClient client = SmtpTestClient.connect(greenMail.getSmtp())) {
            assertThat(client.readGreeting()).startsWith("220 ");
            client.ehlo("dsn.example");

            assertThat(client.command("MAIL FROM:<sender@localhost> RET=FULL ENVID=env-full-42")).isEqualTo("250 OK");
            assertThat(client.command("RCPT TO:<rcpt@localhost> NOTIFY=SUCCESS ORCPT=rfc822;orig@localhost")).isEqualTo("250 OK");
            assertThat(client.command("DATA")).startsWith("354 ");
            assertThat(client.sendData("Subject: Full DSN Test\r\n\r\nSecret full body payload")).isEqualTo("250 OK");
            assertThat(client.quit()).startsWith("221 ");
        }

        assertThat(greenMail.waitForIncomingEmail(2)).isTrue();
        MimeMessage[] messages = greenMail.getReceivedMessages();
        assertThat(messages).hasSize(2);

        MimeMessage dsn = findMessageByRecipient(messages, "sender@localhost");
        assertThat(dsn).isNotNull();
        assertThat(dsn.getHeader("Return-Path")).containsExactly("<>");
        assertThat(dsn.getHeader("Auto-Submitted")).containsExactly("auto-replied");
        assertThat(dsn.getContentType()).contains("multipart/report").contains("report-type=delivery-status");

        Multipart multipart = (Multipart) dsn.getContent();
        assertThat(multipart.getCount()).isEqualTo(3);

        BodyPart humanPart = multipart.getBodyPart(0);
        assertThat(humanPart.getContentType()).startsWith("text/plain");
        assertThat(GreenMailUtil.getBody(humanPart)).contains("rcpt@localhost").contains("delivered");

        BodyPart statusPart = multipart.getBodyPart(1);
        assertThat(statusPart.getContentType()).startsWith("message/delivery-status");
        String statusText = GreenMailUtil.getBody(statusPart);
        assertThat(statusText)
            .contains("Original-Envelope-Id: env-full-42")
            .contains("Reporting-MTA: dns; localhost")
            .contains("Original-Recipient: rfc822;orig@localhost")
            .contains("Final-Recipient: rfc822; rcpt@localhost")
            .contains("Action: delivered")
            .contains("Status: 2.0.0");

        BodyPart returnedPart = multipart.getBodyPart(2);
        assertThat(returnedPart.getContentType()).startsWith("message/rfc822");
        assertThat(GreenMailUtil.getBody(returnedPart))
            .contains("Subject: Full DSN Test")
            .contains("Secret full body payload");
    }

    @Test
    public void notifySuccessWithRetHdrsReturnsOnlyOriginalHeaders() throws Exception {
        try (SmtpTestClient client = SmtpTestClient.connect(greenMail.getSmtp())) {
            assertThat(client.readGreeting()).startsWith("220 ");
            client.ehlo("dsn.example");

            assertThat(client.command("MAIL FROM:<sender@localhost> RET=HDRS ENVID=env-hdrs-99")).isEqualTo("250 OK");
            assertThat(client.command("RCPT TO:<rcpt@localhost> NOTIFY=SUCCESS")).isEqualTo("250 OK");
            assertThat(client.command("DATA")).startsWith("354 ");
            assertThat(client.sendData("Subject: Headers Only DSN Test\r\n\r\nBody that must not appear in HDRS DSN")).isEqualTo("250 OK");
            assertThat(client.quit()).startsWith("221 ");
        }

        assertThat(greenMail.waitForIncomingEmail(2)).isTrue();
        MimeMessage dsn = findMessageByRecipient(greenMail.getReceivedMessages(), "sender@localhost");
        assertThat(dsn).isNotNull();

        Multipart multipart = (Multipart) dsn.getContent();
        assertThat(multipart.getCount()).isEqualTo(3);

        BodyPart returnedPart = multipart.getBodyPart(2);
        assertThat(returnedPart.getContentType()).startsWith("text/rfc822-headers");
        String returnedHeaders = GreenMailUtil.getBody(returnedPart);
        assertThat(returnedHeaders)
            .contains("Subject: Headers Only DSN Test")
            .doesNotContain("Body that must not appear in HDRS DSN");
    }

    @Test
    public void notifyNeverSuppressesFailureDsnAndNullReversePathNeverGeneratesDsn() throws Exception {
        greenMail.getUserManager().setMessageDeliveryHandler((msg, mailAddress) -> {
            if ("fail@localhost".equals(mailAddress.getEmail())) {
                throw new RuntimeException("mailbox unavailable");
            }
            return greenMail.getUserManager().getOrCreateUser(
                mailAddress.getEmail(), mailAddress.getEmail(), mailAddress.getEmail());
        });

        try (SmtpTestClient client = SmtpTestClient.connect(greenMail.getSmtp())) {
            assertThat(client.readGreeting()).startsWith("220 ");
            client.ehlo("dsn.example");

            // 1. NOTIFY=NEVER on failing recipient suppresses failure DSN
            assertThat(client.command("MAIL FROM:<sender@localhost>")).isEqualTo("250 OK");
            assertThat(client.command("RCPT TO:<ok@localhost>")).isEqualTo("250 OK");
            assertThat(client.command("RCPT TO:<fail@localhost> NOTIFY=NEVER")).isEqualTo("250 OK");
            assertThat(client.command("DATA")).startsWith("354 ");
            assertThat(client.sendData("Subject: no failure dsn\r\n\r\nbody")).isEqualTo("250 OK");

            // 2. Null reverse-path (<>) with NOTIFY=SUCCESS must not generate DSN (RFC 3461 §6.1)
            assertThat(client.command("MAIL FROM:<>")).isEqualTo("250 OK");
            assertThat(client.command("RCPT TO:<ok@localhost> NOTIFY=SUCCESS")).isEqualTo("250 OK");
            assertThat(client.command("DATA")).startsWith("354 ");
            assertThat(client.sendData("Subject: null return path\r\n\r\nbody")).isEqualTo("250 OK");

            assertThat(client.quit()).startsWith("221 ");
        }

        // Only the 2 messages delivered to ok@localhost; no DSN messages generated
        assertThat(greenMail.getReceivedMessages()).hasSize(2);
    }

    @Test
    public void jakartaMailClientNegotiatesDsnExtensionAndReceivesSuccessDsn() throws Exception {
        Properties props = greenMail.getSmtp().getServerSetup().configureJavaMailSessionProperties(null, false);
        props.setProperty("mail.smtp.dsn.notify", "SUCCESS");
        props.setProperty("mail.smtp.dsn.ret", "HDRS");

        Session session = Session.getInstance(props);
        MimeMessage message = new MimeMessage(session);
        message.setFrom(new InternetAddress("client@localhost"));
        message.setRecipient(Message.RecipientType.TO, new InternetAddress("dest@localhost"));
        message.setSubject("Jakarta Mail DSN");
        message.setText("Hello via Jakarta Mail DSN");

        Transport.send(message);

        assertThat(greenMail.waitForIncomingEmail(2)).isTrue();
        MimeMessage[] messages = greenMail.getReceivedMessages();
        assertThat(messages).hasSize(2);

        MimeMessage dsn = findMessageByRecipient(messages, "client@localhost");
        assertThat(dsn).isNotNull();
        assertThat(dsn.getContentType()).contains("multipart/report").contains("report-type=delivery-status");
        Multipart multipart = (Multipart) dsn.getContent();
        assertThat(GreenMailUtil.getBody(multipart.getBodyPart(1)))
            .contains("Final-Recipient: rfc822; dest@localhost")
            .contains("Action: delivered")
            .contains("Status: 2.0.0");
        assertThat(multipart.getBodyPart(2).getContentType()).startsWith("text/rfc822-headers");
    }

    private static MimeMessage findMessageByRecipient(MimeMessage[] messages, String recipientEmail) throws Exception {
        for (MimeMessage msg : messages) {
            if (msg.getRecipients(Message.RecipientType.TO) != null) {
                for (Address addr : msg.getRecipients(Message.RecipientType.TO)) {
                    if (addr.toString().contains(recipientEmail)) {
                        return msg;
                    }
                }
            }
        }
        return null;
    }
}
