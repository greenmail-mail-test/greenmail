/*
 * Copyright (c) 2014 Wael Chatila / Icegreen Technologies. All Rights Reserved.
 * This software is released under the Apache license 2.0
 */
package com.icegreen.greenmail.smtp;

import com.icegreen.greenmail.junit.GreenMailRule;
import com.icegreen.greenmail.smtp.commands.AuthCommand;
import com.icegreen.greenmail.user.GreenMailUser;
import com.icegreen.greenmail.util.GreenMailUtil;
import com.icegreen.greenmail.util.ServerSetup;
import com.icegreen.greenmail.util.ServerSetupTest;
import jakarta.mail.*;
import jakarta.mail.internet.InternetAddress;
import jakarta.mail.internet.MimeMessage;
import jakarta.mail.internet.MimeMessage.RecipientType;
import jakarta.mail.internet.MimeMultipart;
import org.assertj.core.api.Assertions;
import org.eclipse.angus.mail.smtp.SMTPTransport;
import org.junit.Rule;
import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.SocketException;
import java.util.Properties;

import static com.icegreen.greenmail.util.GreenMailUtil.createTextEmail;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * @author Wael Chatila
 * @since Jan 28, 2006
 */
public class SmtpServerTest {
    @Rule
    public final GreenMailRule greenMail = new GreenMailRule(new ServerSetup[]{ServerSetupTest.SMTP});

    @Test
    public void testSmtpServerBasic() throws MessagingException, IOException {
        GreenMailUtil.sendTextEmailTest("to@localhost", "from@localhost", "subject", "body");
        MimeMessage[] emails = greenMail.getReceivedMessages();
        assertThat(emails).hasSize(1);
        assertThat(emails[0].getSubject()).isEqualTo("subject");
        assertThat(emails[0].getContent()).isEqualTo("body");
    }

    @Test
    public void testSmtpServerTimeout() {
        assertThat(greenMail.getReceivedMessages()).isEmpty();
        long t0 = System.currentTimeMillis();
        assertThat(greenMail.waitForIncomingEmail(500, 1)).isFalse();
        assertThat(System.currentTimeMillis() - t0 > 500).isTrue();
        MimeMessage[] emails = greenMail.getReceivedMessages();
        assertThat(emails).isEmpty();
    }

    @Test
    public void testSmtpServerReceiveWithSetup() throws Throwable {
        assertThat(greenMail.getReceivedMessages()).isEmpty();

        String subject = GreenMailUtil.random();
        String body = GreenMailUtil.random();
        GreenMailUtil.sendTextEmailTest("test@localhost", "from@localhost", subject, body);
        assertThat(greenMail.waitForIncomingEmail(1500, 1)).isTrue();
        MimeMessage[] emails = greenMail.getReceivedMessages();
        assertThat(emails).hasSize(1);
        assertThat(emails[0].getSubject()).isEqualTo(subject);
        assertThat(emails[0].getContent()).isEqualTo(body);
    }


    @Test
    public void testSmtpServerReceiveInThread() throws Throwable {
        assertThat(greenMail.getReceivedMessages()).isEmpty();

        Thread sendThread = new Thread(() -> {
            try {
                Thread.sleep(700);
                GreenMailUtil.sendTextEmailTest("test@localhost", "from@localhost", "abc", "def");
            } catch (Throwable e) {
                throw new RuntimeException(e);
            }
        });
        sendThread.start();
        assertThat(greenMail.waitForIncomingEmail(3000, 1)).isTrue();
        MimeMessage[] emails = greenMail.getReceivedMessages();
        assertThat(emails).hasSize(1);
        sendThread.join(10000);
    }

    @Test
    public void testSmtpServerReceiveMultipart() throws Exception {
        assertThat(greenMail.getReceivedMessages()).isEmpty();

        String subject = GreenMailUtil.random();
        String body = GreenMailUtil.random();
        GreenMailUtil.sendAttachmentEmail("test@localhost", "from@localhost", subject, body,
            new byte[]{0, 1, 2}, "image/gif", "testimage_filename", "testimage_description", ServerSetupTest.SMTP);
        assertThat(greenMail.waitForIncomingEmail(1500, 1)).isTrue();
        Message[] emails = greenMail.getReceivedMessages();
        assertThat(emails).hasSize(1);
        assertThat(emails[0].getSubject()).isEqualTo(subject);

        Object o = emails[0].getContent();
        assertThat(o).isInstanceOf(MimeMultipart.class);
        MimeMultipart mp = (MimeMultipart) o;
        assertThat(mp.getCount()).isEqualTo(2);
        BodyPart bp;
        bp = mp.getBodyPart(0);
        assertThat(bp.getContent()).isEqualTo(body);

        bp = mp.getBodyPart(1);
        assertThat(GreenMailUtil.getBody(bp)).isEqualTo("AAEC");

        ByteArrayOutputStream bout = new ByteArrayOutputStream();
        GreenMailUtil.copyStream(bp.getInputStream(), bout);
        byte[] gif = bout.toByteArray();
        for (int i = 0; i < gif.length; i++) {
            assertThat((int)gif[i]).isEqualTo(i); // AssertEquals used to convert both the arguments to Long /
        }
    }

    @Test
    public void testSmtpServerLeadingPeriods() throws MessagingException, IOException {
        String body = ". body with leading period";
        GreenMailUtil.sendTextEmailTest("to@localhost", "from@localhost", "subject", body);
        MimeMessage[] emails = greenMail.getReceivedMessages();
        assertThat(emails).hasSize(1);
        assertThat(emails[0].getSubject()).isEqualTo("subject");
        assertThat(emails[0].getContent()).isEqualTo(body);
    }

    @Test
    public void testSendAndWaitForIncomingMailsInBcc() throws Throwable {
        String subject = GreenMailUtil.random();
        String body = GreenMailUtil.random();
        final MimeMessage message = createTextEmail("test@localhost", "from@localhost", subject, body,
            greenMail.getSmtp().getServerSetup());
        message.addRecipients(Message.RecipientType.BCC, "bcc1@localhost,bcc2@localhost");

        assertThat(greenMail.getReceivedMessages()).isEmpty();

        GreenMailUtil.sendMimeMessage(message);

        assertThat(greenMail.waitForIncomingEmail(1500, 3)).isTrue();

        MimeMessage[] emails = greenMail.getReceivedMessages();
        assertThat(emails).hasSize(3);
    }

    @Test
    public void testSendWithReusedConnection() throws Throwable {
        String subject = GreenMailUtil.random();
        String body = GreenMailUtil.random();
        final MimeMessage message = createTextEmail("test@localhost", "from@localhost", subject, body,
                greenMail.getSmtp().getServerSetup());

        assertThat(greenMail.getReceivedMessages()).isEmpty();

        greenMail.getSmtp().setClientSocketTimeout(2000);
        try (Transport transport = message.getSession().getTransport()) {
            transport.connect();
            transport.sendMessage(message, message.getAllRecipients());
            Thread.sleep(4000);
            try {
                transport.sendMessage(message, message.getAllRecipients());
                Assertions.fail("should have thrown");
            } catch (org.eclipse.angus.mail.smtp.SMTPSendFailedException e) { // Graceful server-side-close with 421
                assertThat(e).hasNoCause();
            } catch (MessagingException e) {
                assertThat(e).hasCauseExactlyInstanceOf(SocketException.class);
            }

            // Re-send
            transport.connect();
            transport.sendMessage(message, message.getAllRecipients());
        }

        assertThat(greenMail.waitForIncomingEmail(1000, 2)).isTrue();

        MimeMessage[] emails = greenMail.getReceivedMessages();
        assertThat(emails).hasSize(2);
    }

    @Test
    public void testAuth() throws Throwable {
        assertThat(greenMail.getReceivedMessages()).isEmpty();

        String subject = GreenMailUtil.random();
        String body = GreenMailUtil.random();
        final MimeMessage message = GreenMailUtil.createTextEmail("test@localhost", "from@localhost",
                subject, body, greenMail.getSmtp().getServerSetup());
        Transport.send(message);
        assertThatThrownBy(() -> Transport.send(message, "foo", "bar"))
            .isInstanceOf(AuthenticationFailedException.class)
            .hasMessageContaining(AuthCommand.AUTH_CREDENTIALS_INVALID);
        greenMail.setUser("foo", "bar");
        Transport.send(message, "foo", "bar");

        assertThat(greenMail.waitForIncomingEmail(1500, 2)).isTrue();
        MimeMessage[] emails = greenMail.getReceivedMessages();
        assertThat(emails).hasSize(2);
        for (MimeMessage receivedMsg : emails) {
            assertThat(receivedMsg.getSubject()).isEqualTo(subject);
            assertThat(receivedMsg.getContent()).isEqualTo(body);
        }
    }

    @Test
    public void testXauth2() throws Throwable {
        // Example based on https://developers.google.com/gmail/imap/xoauth2-protocol#initial_client_response_4
        Session session = greenMail.getSmtp().createSession();
        try (final SMTPTransport smtpTransport = (SMTPTransport) session.getTransport()) {
            smtpTransport.connect();
            assertThat(smtpTransport.getExtensionParameter("AUTH")).contains("XOAUTH2");

            // Unauthenticated response: XOAUTH2 sends 334 JSON error challenge, then 535 after client empty line
            smtpTransport.issueCommand(
                "AUTH XOAUTH2 dXNlcj1zb21ldXNlckBleGFtcGxlLmNvbQFhdXRoPUJlY" +
                    "XJlciB5YTI5LnZGOWRmdDRxbVRjMk52YjNSbGNrQmhkSFJoZG1semRHRXVZMjl0Q2cBAQ==",
                334);
            assertThat(smtpTransport.getLastServerResponse()).startsWith("334 ");
            smtpTransport.issueCommand(
                "",
                // https://datatracker.ietf.org/doc/html/rfc4954#section-6: 535
                535);
            assertThat(smtpTransport.getLastServerResponse()).startsWith("535 5.7.8  Authentication credentials invalid");

            // Authenticated response
            greenMail.setUser("someuser@example.com",
                "ya29.vF9dft4qmTc2Nvb3RlckBhdHRhdmlzdGEuY29tCg");
            smtpTransport.issueCommand(
                "AUTH XOAUTH2 dXNlcj1zb21ldXNlckBleGFtcGxlLmNvbQFhdXRoPUJlY" +
                    "XJlciB5YTI5LnZGOWRmdDRxbVRjMk52YjNSbGNrQmhkSFJoZG1semRHRXVZMjl0Q2cBAQ==",
                // https://datatracker.ietf.org/doc/html/rfc4954#section-6: 235
                235);
            assertThat(smtpTransport.getLastServerResponse()).startsWith("235 2.7.0  Authentication Succeeded");
        }
    }

    @Test
    public void testSmtpServerReceiveWithAUTHSuffix() throws Throwable {
        assertThat(greenMail.getReceivedMessages()).isEmpty();

        String subject = GreenMailUtil.random();

        Properties mailProps = new Properties();
        mailProps.setProperty("mail.smtp.from", "<test@localhost> AUTH <somethingidontknow>");
        Session session = GreenMailUtil.getSession(ServerSetupTest.SMTP, mailProps);

        MimeMessage message = new MimeMessage(session);
        message.setContent("body1", "text/plain");
        message.setFrom("from@localhost");
        message.setRecipients(RecipientType.TO, InternetAddress.parse("to@localhost"));
        message.setSubject(subject);

        GreenMailUtil.sendMimeMessage(message);

        assertThat(greenMail.waitForIncomingEmail(1500, 1)).isTrue();
        MimeMessage[] emails = greenMail.getReceivedMessages();
        assertThat(emails).hasSize(1);
        assertThat(emails[0].getSubject()).isEqualTo(subject);
    }

    @Test
    public void testSendAndReCreateUser() throws MessagingException {
        GreenMailUser user = greenMail.setUser("foo@localhost", "pwd");
        GreenMailUtil.sendTextEmail(user.getEmail(), user.getEmail(), "Test subject",
            "Test message", greenMail.getSmtp().getServerSetup());

        greenMail.getUserManager().deleteUser(user);
        assertThat(greenMail.getReceivedMessages()).isEmpty();
        user = greenMail.setUser("foo@localhost", "pwd");

        GreenMailUtil.sendTextEmail(user.getEmail(), user.getEmail(), "Test subject: 2nd msg",
            "Test message", greenMail.getSmtp().getServerSetup());
        assertThat(greenMail.getReceivedMessages()).hasSize(1);
        assertThat(greenMail.getReceivedMessages()[0].getSubject()).isEqualTo("Test subject: 2nd msg");
    }

    @Test
    public void testFirstLineDotUnstuffing() throws IOException {
        int port = greenMail.getSmtp().getPort();
        try (java.net.Socket socket = new java.net.Socket("localhost", port);
             java.io.BufferedReader reader = new java.io.BufferedReader(new java.io.InputStreamReader(socket.getInputStream()));
             java.io.OutputStream os = socket.getOutputStream()) {

            assertThat(reader.readLine()).startsWith("220");
            os.write("HELO localhost\r\n".getBytes());
            os.flush();
            assertThat(reader.readLine()).startsWith("250");
            os.write("MAIL FROM:<from@localhost>\r\n".getBytes());
            os.flush();
            assertThat(reader.readLine()).startsWith("250");
            os.write("RCPT TO:<to@localhost>\r\n".getBytes());
            os.flush();
            assertThat(reader.readLine()).startsWith("250");
            os.write("DATA\r\n".getBytes());
            os.flush();
            assertThat(reader.readLine()).startsWith("354");

            // Sending dot-stuffed line at the very beginning of DATA body
            os.write("\r\n".getBytes()); // Blank line to separate headers from body
            os.write("..first line with two dots\r\n".getBytes());
            os.write(".\r\n".getBytes());
            os.flush();
            assertThat(reader.readLine()).startsWith("250");

            assertThat(greenMail.waitForIncomingEmail(1500, 1)).isTrue();
            MimeMessage[] emails = greenMail.getReceivedMessages();
            assertThat(emails).hasSize(1);
            String content = GreenMailUtil.getBody(emails[0]);
            // The body should be unstuffed
            assertThat(content).isEqualTo(".first line with two dots");
        }
    }

    @Test
    public void testBodyDotUnstuffing() throws IOException {
        int port = greenMail.getSmtp().getPort();
        try (java.net.Socket socket = new java.net.Socket("localhost", port);
             java.io.BufferedReader reader = new java.io.BufferedReader(new java.io.InputStreamReader(socket.getInputStream()));
             java.io.OutputStream os = socket.getOutputStream()) {

            assertThat(reader.readLine()).startsWith("220");
            os.write("HELO localhost\r\n".getBytes());
            os.flush();
            assertThat(reader.readLine()).startsWith("250");
            os.write("MAIL FROM:<from@localhost>\r\n".getBytes());
            os.flush();
            assertThat(reader.readLine()).startsWith("250");
            os.write("RCPT TO:<to@localhost>\r\n".getBytes());
            os.flush();
            assertThat(reader.readLine()).startsWith("250");
            os.write("DATA\r\n".getBytes());
            os.flush();
            assertThat(reader.readLine()).startsWith("354");

            os.write("Subject: test\r\n".getBytes());
            os.write("\r\n".getBytes());
            os.write("..stuffed dot in body\r\n".getBytes());
            os.write(".\r\n".getBytes());
            os.flush();
            assertThat(reader.readLine()).startsWith("250");

            assertThat(greenMail.waitForIncomingEmail(1500, 1)).isTrue();
            MimeMessage[] emails = greenMail.getReceivedMessages();
            assertThat(emails).hasSize(1);
            String content = GreenMailUtil.getBody(emails[0]);
            assertThat(content).isEqualTo(".stuffed dot in body");
        }
    }

    @Test
    public void testSendToRecipientsDifferingOnlyInCase() {
        GreenMailUtil.sendTextEmailTest("to@localhost, TO@LOCALHOST", "from@localhost", "subject", "body");

        assertThat(greenMail.getReceivedMessages()).hasSize(1);
    }

    @Test
    public void testSendToCcRecipientDifferingOnlyInCase() throws MessagingException {
        final MimeMessage message = createTextEmail("to@localhost", "from@localhost", "subject", "body",
            greenMail.getSmtp().getServerSetup());
        message.addRecipients(Message.RecipientType.CC, "TO@LOCALHOST");

        GreenMailUtil.sendMimeMessage(message);

        assertThat(greenMail.getReceivedMessages()).hasSize(1);
    }

    @Test
    public void testSendToBccRecipientDifferingOnlyInCase() throws MessagingException {
        final MimeMessage message = createTextEmail("to@localhost", "from@localhost", "subject", "body",
            greenMail.getSmtp().getServerSetup());
        message.addRecipients(Message.RecipientType.BCC, "TO@LOCALHOST");

        GreenMailUtil.sendMimeMessage(message);

        assertThat(greenMail.getReceivedMessages()).hasSize(1);
    }
}
