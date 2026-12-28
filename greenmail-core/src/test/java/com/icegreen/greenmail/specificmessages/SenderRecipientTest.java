package com.icegreen.greenmail.specificmessages;

import com.icegreen.greenmail.junit.GreenMailRule;
import com.icegreen.greenmail.test.MailTestSupport;
import com.icegreen.greenmail.test.MailTestSupport.MultiRecipientFixture;
import com.icegreen.greenmail.util.GreenMailUtil;
import com.icegreen.greenmail.util.ServerSetupTest;
import jakarta.mail.Folder;
import jakarta.mail.Message;
import jakarta.mail.MessagingException;
import jakarta.mail.internet.InternetAddress;
import jakarta.mail.internet.MimeMessage;
import org.eclipse.angus.mail.imap.IMAPFolder;
import org.eclipse.angus.mail.imap.IMAPStore;
import org.junit.Rule;
import org.junit.Test;

import java.io.IOException;
import java.util.Properties;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Tests if senders and recipients of received messages are set correctly
 * and if messages are received by the correct receivers.
 */
public class SenderRecipientTest {
    @Rule
    public GreenMailRule greenMail = new GreenMailRule(ServerSetupTest.SMTP_POP3_IMAP);

    @Test
    public void testSendersAndRecipients() throws MessagingException {
        MultiRecipientFixture fixture = MailTestSupport.defaultMultiRecipientFixture();
        fixture.createUsers(greenMail);

        MimeMessage msg = fixture.createMessage(greenMail.getSmtp().createSession());
        fixture.sendAndWait(greenMail, msg);

        fixture.forEachRecipientOnPop3AndImap(greenMail, message -> {
            assertThat(MailTestSupport.toInternetAddresses(message.getRecipients(Message.RecipientType.TO)))
                .isEqualTo(fixture.toAddresses());
            assertThat(MailTestSupport.toInternetAddresses(message.getRecipients(Message.RecipientType.CC)))
                .isEqualTo(fixture.ccAddresses());
            // BCC addresses are not contained in the message since other receivers are not allowed to know the list of
            // BCC recipients
            assertThat(MailTestSupport.toInternetAddresses(message.getRecipients(Message.RecipientType.BCC)))
                .isNull();
        });
    }

    @Test
    public void testSendWithoutSubject() throws MessagingException, IOException {
        GreenMailUtil.sendTextEmail("to@localhost", "from@localhost",
            null, "some subject less body", greenMail.getSmtp().getServerSetup());
        assertThat(greenMail.getReceivedMessages()[0].getContent()).isEqualTo("some subject less body");
    }

    @Test
    public void testSendAndReceiveWithQuotedAddress() throws MessagingException, IOException {
        // See https://en.wikipedia.org/wiki/Email_address#Local-part
        String[] toList = {
            "\"John..Doe\"@localhost",
            "abc.'defghi'.xyz@localhost",
            "abc.\"defghi\".xyz@localhost", // Requires strict=false
            "\"abcdefghixyz\"@localhost",
            "\"Foo Bar\"admin@localhost"   // Requires strict=false
        };
        Properties properties = new Properties();
        properties.setProperty("mail.mime.address.strict", "false");

        for (int i = 0; i < toList.length; i++) {
            String to = toList[i];
            greenMail.setUser(to, "pwd");
            InternetAddress[] toAddress = InternetAddress.parse(to, false);
            String from = to; // Same from and to address for testing correct escaping of both

            final String subject = "testSendAndReceiveWithQuotedAddress";
            final String content = "some body";
            GreenMailUtil.sendTextEmail(to, from,
                subject, content, greenMail.getSmtp().getServerSetup());

            assertThat(greenMail.waitForIncomingEmail(5000, i + 1)).isTrue();

            try (final IMAPStore store = (IMAPStore) greenMail.getImap().createSession(properties).getStore()) {
                store.connect(to, "pwd");
                try (IMAPFolder folder = (IMAPFolder) store.getFolder("INBOX")) {
                    folder.open(Folder.READ_ONLY);
                    Message[] msgs = folder.getMessages();
                    assertThat(msgs).isNotNull().hasSize(1);
                    final Message msg = msgs[0];
                    assertThat(addressEquals(((InternetAddress) msg.getRecipients(Message.RecipientType.TO)[0]), toAddress[0])).isTrue();
                    assertThat(addressEquals(((InternetAddress) msg.getFrom()[0]), toAddress[0])).isTrue();
                    assertThat(msg.getSubject()).isEqualTo(subject);
                    assertThat(msg.getContent()).hasToString(content);
                }
            } catch (MessagingException e) {
                throw new IllegalStateException("Can not fetch message for recipient <" + to + ">", e);
            }
        }
    }

    private boolean addressEquals(InternetAddress a1, InternetAddress a2) {
        String addr1 = a1.getAddress().replace("\"", "");
        String addr2 = a2.getAddress().replace("\"", "");
        return addr1.equals(addr2);
    }
}
