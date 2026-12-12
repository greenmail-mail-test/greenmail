package com.icegreen.greenmail.smtp;

import com.icegreen.greenmail.junit.GreenMailRule;
import com.icegreen.greenmail.util.GreenMailUtil;
import com.icegreen.greenmail.util.ServerSetupTest;
import jakarta.mail.BodyPart;
import jakarta.mail.Message;
import jakarta.mail.Multipart;
import jakarta.mail.Session;
import jakarta.mail.Transport;
import jakarta.mail.internet.InternetAddress;
import jakarta.mail.internet.MimeMessage;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;

import static org.assertj.core.api.Assertions.assertThat;

public class SmtpDsnTest {

    @Rule
    public final GreenMailRule greenMail = new GreenMailRule(ServerSetupTest.SMTP);

    private String hostAddress;
    private int port;

    @Before
    public void setUp() {
        hostAddress = greenMail.getSmtp().getBindTo();
        port = greenMail.getSmtp().getPort();
    }

    @Test
    public void mailAndRcptValidateRfc3461DsnParameters() throws Exception {
        try (Socket socket = new Socket(hostAddress, port);
             OutputStream out = socket.getOutputStream();
             BufferedReader in = new BufferedReader(
                 new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8))) {
            assertThat(in.readLine()).startsWith("220 ");
            sendLine(out, "EHLO dsn.example");
            assertThat(readMultiLineResponse(in)).contains("250-DSN");

            // Invalid MAIL RET / ENVID -> 501
            sendLine(out, "MAIL FROM:<sender@localhost> RET");
            assertThat(in.readLine()).startsWith("501 5.5.4 ");
            sendLine(out, "MAIL FROM:<sender@localhost> RET=INVALID");
            assertThat(in.readLine()).startsWith("501 5.5.4 ");
            sendLine(out, "MAIL FROM:<sender@localhost> ENVID");
            assertThat(in.readLine()).startsWith("501 5.5.4 ");
            sendLine(out, "MAIL FROM:<sender@localhost> ENVID=bad+2g");
            assertThat(in.readLine()).startsWith("501 5.5.4 ");
            sendLine(out, "MAIL FROM:<sender@localhost> ENVID=" + "x".repeat(101));
            assertThat(in.readLine()).startsWith("501 5.5.4 ");

            // Valid MAIL RET + ENVID -> 250
            sendLine(out, "MAIL FROM:<sender@localhost> RET=HDRS ENVID=env+2B1");
            assertThat(in.readLine()).isEqualTo("250 OK");

            // Invalid RCPT NOTIFY / ORCPT -> 501
            sendLine(out, "RCPT TO:<rcpt@localhost> NOTIFY=NEVER,FAILURE");
            assertThat(in.readLine()).startsWith("501 5.5.4 ");
            sendLine(out, "RCPT TO:<rcpt@localhost> NOTIFY=FAILURE,FAILURE");
            assertThat(in.readLine()).startsWith("501 5.5.4 ");
            sendLine(out, "RCPT TO:<rcpt@localhost> NOTIFY=UNKNOWN");
            assertThat(in.readLine()).startsWith("501 5.5.4 ");
            sendLine(out, "RCPT TO:<rcpt@localhost> NOTIFY=FAILURE,");
            assertThat(in.readLine()).startsWith("501 5.5.4 ");
            sendLine(out, "RCPT TO:<rcpt@localhost> ORCPT=no-semicolon");
            assertThat(in.readLine()).startsWith("501 5.5.4 ");
            sendLine(out, "RCPT TO:<rcpt@localhost> ORCPT=;user@localhost");
            assertThat(in.readLine()).startsWith("501 5.5.4 ");
            sendLine(out, "RCPT TO:<rcpt@localhost> ORCPT=rfc822;");
            assertThat(in.readLine()).startsWith("501 5.5.4 ");
            sendLine(out, "RCPT TO:<rcpt@localhost> ORCPT=rfc822;bad+zz");
            assertThat(in.readLine()).startsWith("501 5.5.4 ");

            // Valid RCPT NOTIFY + ORCPT -> 250
            sendLine(out, "RCPT TO:<rcpt@localhost> NOTIFY=NEVER ORCPT=rfc822;orig+2Btag@localhost");
            assertThat(in.readLine()).isEqualTo("250 OK");

            sendLine(out, "QUIT");
            assertThat(in.readLine()).startsWith("221 ");
        }
    }

    @Test
    public void dsnParametersRejectedAfterHeloAndAcceptedAfterEhlo() throws Exception {
        try (Socket socket = new Socket(hostAddress, port);
             OutputStream out = socket.getOutputStream();
             BufferedReader in = new BufferedReader(
                 new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8))) {
            assertThat(in.readLine()).startsWith("220 ");

            // Plain HELO does not negotiate DSN
            sendLine(out, "HELO plain.example");
            assertThat(in.readLine()).startsWith("250 ");

            sendLine(out, "MAIL FROM:<sender@localhost> RET=FULL");
            assertThat(in.readLine()).startsWith("555 5.5.4 ");
            sendLine(out, "MAIL FROM:<sender@localhost> ENVID=env-1");
            assertThat(in.readLine()).startsWith("555 5.5.4 ");

            sendLine(out, "MAIL FROM:<sender@localhost>");
            assertThat(in.readLine()).isEqualTo("250 OK");
            sendLine(out, "RCPT TO:<rcpt@localhost> NOTIFY=SUCCESS");
            assertThat(in.readLine()).startsWith("555 5.5.4 ");
            sendLine(out, "RCPT TO:<rcpt@localhost> ORCPT=rfc822;rcpt@localhost");
            assertThat(in.readLine()).startsWith("555 5.5.4 ");

            // Upgrading to EHLO enables DSN parameters
            sendLine(out, "EHLO esmtp.example");
            assertThat(readMultiLineResponse(in)).contains("250-DSN");
            sendLine(out, "MAIL FROM:<sender@localhost> RET=HDRS ENVID=env-2");
            assertThat(in.readLine()).isEqualTo("250 OK");
            sendLine(out, "RCPT TO:<rcpt@localhost> NOTIFY=NEVER ORCPT=rfc822;rcpt@localhost");
            assertThat(in.readLine()).isEqualTo("250 OK");

            // Downgrading back to HELO disables DSN parameters again
            sendLine(out, "HELO downgrade.example");
            assertThat(in.readLine()).startsWith("250 ");
            sendLine(out, "MAIL FROM:<sender@localhost> RET=FULL");
            assertThat(in.readLine()).startsWith("555 5.5.4 ");
            sendLine(out, "MAIL FROM:<sender@localhost>");
            assertThat(in.readLine()).isEqualTo("250 OK");
            sendLine(out, "RCPT TO:<rcpt@localhost> NOTIFY=NEVER");
            assertThat(in.readLine()).startsWith("555 5.5.4 ");

            sendLine(out, "QUIT");
            assertThat(in.readLine()).startsWith("221 ");
        }
    }

    @Test
    public void notifySuccessWithRetFullGeneratesRfc3464DsnWithFullMessage() throws Exception {
        try (Socket socket = new Socket(hostAddress, port);
             OutputStream out = socket.getOutputStream();
             BufferedReader in = new BufferedReader(
                 new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8))) {
            assertThat(in.readLine()).startsWith("220 ");
            sendLine(out, "EHLO dsn.example");
            readMultiLineResponse(in);

            sendLine(out, "MAIL FROM:<sender@localhost> RET=FULL ENVID=env-full-42");
            assertThat(in.readLine()).isEqualTo("250 OK");
            sendLine(out, "RCPT TO:<rcpt@localhost> NOTIFY=SUCCESS ORCPT=rfc822;orig@localhost");
            assertThat(in.readLine()).isEqualTo("250 OK");
            sendLine(out, "DATA");
            assertThat(in.readLine()).startsWith("354 ");
            sendLine(out, "Subject: Full DSN Test");
            sendLine(out, "");
            sendLine(out, "Secret full body payload");
            sendLine(out, ".");
            assertThat(in.readLine()).isEqualTo("250 OK");
            sendLine(out, "QUIT");
            assertThat(in.readLine()).startsWith("221 ");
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
        try (Socket socket = new Socket(hostAddress, port);
             OutputStream out = socket.getOutputStream();
             BufferedReader in = new BufferedReader(
                 new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8))) {
            assertThat(in.readLine()).startsWith("220 ");
            sendLine(out, "EHLO dsn.example");
            readMultiLineResponse(in);

            sendLine(out, "MAIL FROM:<sender@localhost> RET=HDRS ENVID=env-hdrs-99");
            assertThat(in.readLine()).isEqualTo("250 OK");
            sendLine(out, "RCPT TO:<rcpt@localhost> NOTIFY=SUCCESS");
            assertThat(in.readLine()).isEqualTo("250 OK");
            sendLine(out, "DATA");
            assertThat(in.readLine()).startsWith("354 ");
            sendLine(out, "Subject: Headers Only DSN Test");
            sendLine(out, "");
            sendLine(out, "Body that must not appear in HDRS DSN");
            sendLine(out, ".");
            assertThat(in.readLine()).isEqualTo("250 OK");
            sendLine(out, "QUIT");
            assertThat(in.readLine()).startsWith("221 ");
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

        try (Socket socket = new Socket(hostAddress, port);
             OutputStream out = socket.getOutputStream();
             BufferedReader in = new BufferedReader(
                 new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8))) {
            assertThat(in.readLine()).startsWith("220 ");
            sendLine(out, "EHLO dsn.example");
            readMultiLineResponse(in);

            // 1. NOTIFY=NEVER on failing recipient suppresses failure DSN
            sendLine(out, "MAIL FROM:<sender@localhost>");
            assertThat(in.readLine()).isEqualTo("250 OK");
            sendLine(out, "RCPT TO:<ok@localhost>");
            assertThat(in.readLine()).isEqualTo("250 OK");
            sendLine(out, "RCPT TO:<fail@localhost> NOTIFY=NEVER");
            assertThat(in.readLine()).isEqualTo("250 OK");
            sendLine(out, "DATA");
            assertThat(in.readLine()).startsWith("354 ");
            sendLine(out, "Subject: no failure dsn");
            sendLine(out, "");
            sendLine(out, "body");
            sendLine(out, ".");
            assertThat(in.readLine()).isEqualTo("250 OK");

            // 2. Null reverse-path (<>) with NOTIFY=SUCCESS must not generate DSN (RFC 3461 §6.1)
            sendLine(out, "MAIL FROM:<>");
            assertThat(in.readLine()).isEqualTo("250 OK");
            sendLine(out, "RCPT TO:<ok@localhost> NOTIFY=SUCCESS");
            assertThat(in.readLine()).isEqualTo("250 OK");
            sendLine(out, "DATA");
            assertThat(in.readLine()).startsWith("354 ");
            sendLine(out, "Subject: null return path");
            sendLine(out, "");
            sendLine(out, "body");
            sendLine(out, ".");
            assertThat(in.readLine()).isEqualTo("250 OK");

            sendLine(out, "QUIT");
            assertThat(in.readLine()).startsWith("221 ");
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
                for (jakarta.mail.Address addr : msg.getRecipients(Message.RecipientType.TO)) {
                    if (addr.toString().contains(recipientEmail)) {
                        return msg;
                    }
                }
            }
        }
        return null;
    }

    private static void sendLine(OutputStream out, String line) throws IOException {
        out.write((line + "\r\n").getBytes(StandardCharsets.UTF_8));
        out.flush();
    }

    private static List<String> readMultiLineResponse(BufferedReader in) throws IOException {
        List<String> lines = new ArrayList<>();
        String line;
        while ((line = in.readLine()) != null) {
            lines.add(line);
            if (line.length() >= 4 && line.charAt(3) == ' ') {
                break;
            }
        }
        return lines;
    }
}
