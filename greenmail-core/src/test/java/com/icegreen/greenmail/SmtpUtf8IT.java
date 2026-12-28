package com.icegreen.greenmail;

import com.icegreen.greenmail.test.SmtpTestClient;
import com.icegreen.greenmail.util.GreenMail;
import com.icegreen.greenmail.util.ServerSetupTest;
import jakarta.mail.Message;
import jakarta.mail.MessagingException;
import jakarta.mail.Session;
import jakarta.mail.Transport;
import jakarta.mail.internet.InternetAddress;
import jakarta.mail.internet.MimeMessage;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.nio.charset.StandardCharsets;
import java.util.Properties;

import static org.assertj.core.api.Assertions.assertThat;

public class SmtpUtf8IT {
    private GreenMail greenMail;

    @Before
    public void setup() {
        greenMail = new GreenMail(ServerSetupTest.SMTP);
        greenMail.start();
    }

    @After
    public void tearDown() {
        greenMail.stop();
    }

    @Test
    public void testSmtpUtf8() throws Exception {
        try (SmtpTestClient client = SmtpTestClient.connect(greenMail.getSmtp(), StandardCharsets.UTF_8)) {
            assertThat(client.readGreeting()).startsWith("220");
            assertThat(client.ehlo("localhost")).anyMatch(line -> line.contains("250 SMTPUTF8"));

            String utf8Email = "tést@localhost";
            assertThat(client.command("MAIL FROM:<" + utf8Email + "> SMTPUTF8")).startsWith("250 OK");
            assertThat(client.command("RCPT TO:<" + utf8Email + ">")).startsWith("250 OK");
            assertThat(client.command("DATA")).startsWith("354");

            assertThat(client.sendData(
                "Subject: UTF-8 test\r\n"
                    + "From: <" + utf8Email + ">\r\n"
                    + "Content-Type: text/plain; charset=utf-8\r\n"
                    + "\r\n"
                    + "Content with UTF-8: tést"
            )).startsWith("250 OK");

            client.quit();
        }

        assertThat(greenMail.waitForIncomingEmail(1)).isTrue();
        MimeMessage[] messages = greenMail.getReceivedMessages();
        assertThat(messages).hasSize(1);
        MimeMessage msg = messages[0];
        assertThat(msg.getFrom()[0].toString()).contains("tést@localhost");
        assertThat(msg.getContent().toString()).contains("Content with UTF-8: tést");
    }

    @Test
    public void testSmtpUtf8ViaJavaMail() throws MessagingException {
        Properties props = new Properties();
        props.setProperty("mail.smtp.host", ServerSetupTest.SMTP.getBindAddress());
        props.setProperty("mail.smtp.port", String.valueOf(ServerSetupTest.SMTP.getPort()));
        props.setProperty("mail.mime.allowutf8", "true");
        props.setProperty("mail.smtp.smtputf8", "true");

        Session session = Session.getInstance(props);
        MimeMessage message = new MimeMessage(session);
        message.setFrom(new InternetAddress("fóó@localhost"));
        message.addRecipient(Message.RecipientType.TO, new InternetAddress("bár@localhost"));
        message.setSubject("SMTPUTF8 test");
        message.setText("Content with UTF-8: tést");

        Transport.send(message);

        assertThat(greenMail.waitForIncomingEmail(1)).isTrue();
        MimeMessage[] messages = greenMail.getReceivedMessages();
        assertThat(messages).hasSize(1);
        MimeMessage msg = messages[0];
        assertThat(msg.getFrom()[0].toString()).contains("fóó@localhost");
    }
}
