package com.icegreen.greenmail.smtp;

import com.icegreen.greenmail.junit.GreenMailRule;
import com.icegreen.greenmail.util.GreenMailUtil;
import com.icegreen.greenmail.util.ServerSetupTest;
import jakarta.mail.Session;
import jakarta.mail.Transport;
import jakarta.mail.internet.MimeMessage;
import org.junit.Rule;
import org.junit.Test;

import java.util.Properties;

import static org.assertj.core.api.Assertions.assertThat;

public class SmtpStartTlsIT {
    @Rule
    public final GreenMailRule greenMail = new GreenMailRule(ServerSetupTest.SMTP);

    @Test
    public void testStartTls() throws Exception {
        greenMail.setUser("foo@localhost", "foo@localhost", "password");

        Properties props = greenMail.getSmtp().getServerSetup().configureJavaMailSessionProperties(null, false);
        props.setProperty("mail.smtp.host", "127.0.0.1");
        props.setProperty("mail.smtp.starttls.enable", "true");
        props.setProperty("mail.smtp.starttls.required", "true");
        props.setProperty("mail.smtp.ssl.trust", "*");
        props.remove("mail.smtp.socketFactory.class"); // Ensure we use standard socket factory for STARTTLS

        Session session = Session.getInstance(props);
        MimeMessage msg = GreenMailUtil.createTextEmail("foo@localhost", "bar@localhost", "test subject", "test body", greenMail.getSmtp().getServerSetup());

        try (Transport transport = session.getTransport("smtp")) {
            transport.connect("foo@localhost", "password");
            transport.sendMessage(msg, msg.getAllRecipients());
        }

        assertThat(greenMail.waitForIncomingEmail(1)).isTrue();
        MimeMessage[] receivedMessages = greenMail.getReceivedMessages();
        assertThat(receivedMessages).hasSize(1);
        assertThat(receivedMessages[0].getSubject()).isEqualTo("test subject");
    }
}
