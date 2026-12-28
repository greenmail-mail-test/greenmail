package com.icegreen.greenmail.examples;

import com.icegreen.greenmail.junit.GreenMailRule;
import com.icegreen.greenmail.util.ServerSetupTest;
import org.eclipse.angus.mail.imap.IMAPStore;
import org.junit.Rule;
import org.junit.Test;

import jakarta.mail.*;
import jakarta.mail.internet.InternetAddress;
import jakarta.mail.internet.MimeMessage;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Example using plain JavaMail for sending / receiving mails via GreenMail server.
 */
public class ExampleJavaMailTest {
    @Rule
    public final GreenMailRule greenMail = new GreenMailRule(ServerSetupTest.SMTP_IMAP);

    @Test
    public void testSendAndReceive() throws MessagingException {
        Session smtpSession = greenMail.getSmtp().createSession();

        Message msg = new MimeMessage(smtpSession);
        msg.setFrom(new InternetAddress("foo@example.com"));
        msg.addRecipient(Message.RecipientType.TO,
                new InternetAddress("bar@example.com"));
        msg.setSubject("Email sent to GreenMail via plain JavaMail");
        msg.setText("Fetch me via IMAP");
        Transport.send(msg);

        // Create user, as connect verifies pwd
        greenMail.setUser("bar@example.com", "bar@example.com", "secret-pwd");

        // Alternative 1: Create session and store or ...
        Session imapSession = greenMail.getImap().createSession();
        try (Store store = imapSession.getStore("imap")) {
            store.connect("bar@example.com", "secret-pwd");
            try (Folder inbox = store.getFolder("INBOX")) {
                inbox.open(Folder.READ_ONLY);
                Message msgReceived = inbox.getMessage(1);
                assertThat(msgReceived.getSubject()).isEqualTo(msg.getSubject());
            }
        }

        // Alternative 2: ... let GreenMail create and configure a store:
        try (IMAPStore imapStore = greenMail.getImap().createStore()) {
            imapStore.connect("bar@example.com", "secret-pwd");
            try (Folder inbox = imapStore.getFolder("INBOX")) {
                inbox.open(Folder.READ_ONLY);
                Message msgReceived = inbox.getMessage(1);
                assertThat(msgReceived.getSubject()).isEqualTo(msg.getSubject());
            }
        }

        // Alternative 3: ... directly fetch sent message using GreenMail API
        assertThat(greenMail.getReceivedMessagesForDomain("bar@example.com")).hasSize(1);
        Message msgReceived = greenMail.getReceivedMessagesForDomain("bar@example.com")[0];
        assertThat(msgReceived.getSubject()).isEqualTo(msg.getSubject());
    }
}
