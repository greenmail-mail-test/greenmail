package com.icegreen.greenmail.smtp;

import com.icegreen.greenmail.junit.GreenMailRule;
import com.icegreen.greenmail.test.MailTestSupport;
import com.icegreen.greenmail.util.GreenMailUtil;
import com.icegreen.greenmail.util.ServerSetupTest;
import jakarta.mail.Session;
import jakarta.mail.Transport;
import jakarta.mail.internet.MimeMessage;
import org.junit.Rule;
import org.junit.Test;

import static org.assertj.core.api.Assertions.assertThat;

public class SmtpStartTlsIT {
    @Rule
    public final GreenMailRule greenMail = new GreenMailRule(ServerSetupTest.SMTP);

    @Test
    public void testStartTls() throws Exception {
        greenMail.setUser("foo@localhost", "foo@localhost", "password");

        Session session = MailTestSupport.createStartTlsSession(greenMail.getSmtp());
        MimeMessage msg = GreenMailUtil.createTextEmail("foo@localhost", "bar@localhost",
            "test subject", "test body", greenMail.getSmtp().getServerSetup());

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
