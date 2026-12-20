package com.icegreen.greenmail.smtp;

import com.icegreen.greenmail.util.DummySSLSocketFactory;
import com.icegreen.greenmail.util.GreenMail;
import com.icegreen.greenmail.util.ServerSetup;
import com.icegreen.greenmail.util.ServerSetupTest;
import jakarta.mail.Message;
import jakarta.mail.Session;
import jakarta.mail.Transport;
import jakarta.mail.internet.InternetAddress;
import jakarta.mail.internet.MimeMessage;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.security.Security;
import java.util.Properties;

import static org.assertj.core.api.Assertions.assertThat;

public class DummySSLSocketFactoryTest {
    private GreenMail mailServer;
    private String oldSocketFactoryProvider;

    @Before
    public void setup() {
        oldSocketFactoryProvider = Security.getProperty("ssl.SocketFactory.provider");
        Security.setProperty("ssl.SocketFactory.provider", DummySSLSocketFactory.class.getName());
        mailServer = new GreenMail(new ServerSetup[]{ServerSetupTest.SMTP, ServerSetupTest.SMTPS});
        mailServer.start();
        mailServer.setUser("user@localhost", "user", "pass");
    }

    @After
    public void tearDown() {
        if (mailServer != null) {
            mailServer.stop();
        }
        if (oldSocketFactoryProvider == null) {
            Security.setProperty("ssl.SocketFactory.provider", "");
        } else {
            Security.setProperty("ssl.SocketFactory.provider", oldSocketFactoryProvider);
        }
    }

    @Test
    public void sendsOverSmtpsWithDummySocketFactoryViaSecurityProperty() throws Exception {
        Properties props = new Properties();
        props.setProperty("mail.smtps.ssl.enable", "true");
        props.setProperty("mail.smtps.auth", "true");
        Session session = Session.getInstance(props);
        MimeMessage msg = new MimeMessage(session);
        msg.setFrom(new InternetAddress("from@localhost"));
        msg.setRecipient(Message.RecipientType.TO, new InternetAddress("user@localhost"));
        msg.setSubject("test");
        msg.setText("hello");
        try (Transport transport = session.getTransport("smtps")) {
            transport.connect("127.0.0.1", ServerSetupTest.SMTPS.getPort(), "user", "pass");
            transport.sendMessage(msg, msg.getAllRecipients());
        }
        assertThat(mailServer.getReceivedMessages()).hasSize(1);
    }
}
