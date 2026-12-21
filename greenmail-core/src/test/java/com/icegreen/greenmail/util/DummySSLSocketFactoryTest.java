package com.icegreen.greenmail.util;

import com.icegreen.greenmail.junit.GreenMailRule;
import jakarta.mail.Message;
import jakarta.mail.Session;
import jakarta.mail.Transport;
import jakarta.mail.internet.InternetAddress;
import jakarta.mail.internet.MimeMessage;
import org.junit.Rule;
import org.junit.Test;

import static org.assertj.core.api.Assertions.assertThat;

public class DummySSLSocketFactoryTest {
    @Rule
    public final GreenMailRule greenMail = new GreenMailRule(ServerSetupTest.SMTPS);

    @Test
    public void sendsOverSmtpsWithDummySocketFactory() throws Exception {
        Session session = greenMail.getSmtps().createSession();
        MimeMessage msg = new MimeMessage(session);
        msg.setFrom(new InternetAddress("from@localhost"));
        msg.setRecipient(Message.RecipientType.TO, new InternetAddress("user@localhost"));
        msg.setSubject("test");
        msg.setText("hello");
        session.setDebug(true);
        try (Transport transport = session.getTransport("smtps")) {
            session.getTransport().send(msg);
        }
        assertThat(greenMail.getReceivedMessages()).hasSize(1);
    }
}
