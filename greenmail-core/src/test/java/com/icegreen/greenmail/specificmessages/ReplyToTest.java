package com.icegreen.greenmail.specificmessages;

import com.icegreen.greenmail.junit.GreenMailRule;
import com.icegreen.greenmail.test.MailTestSupport;
import com.icegreen.greenmail.test.MailTestSupport.MultiRecipientFixture;
import com.icegreen.greenmail.util.ServerSetupTest;
import jakarta.mail.MessagingException;
import jakarta.mail.internet.InternetAddress;
import jakarta.mail.internet.MimeMessage;
import org.junit.Rule;
import org.junit.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Tests if ReplyTo addresses of received messages are set correctly.
 */
public class ReplyToTest {
    @Rule
    public GreenMailRule greenMail = new GreenMailRule(ServerSetupTest.SMTP_POP3_IMAP);

    private static final InternetAddress[] REPLY_TO_ADDRESSES = new InternetAddress[]{
        MailTestSupport.internetAddress("reply-to@localhost", "Reply-To")
    };

    @Test
    public void testReplyToFromAddress() throws MessagingException {
        MultiRecipientFixture fixture = MailTestSupport.defaultMultiRecipientFixture();
        fixture.createUsers(greenMail);

        MimeMessage msg = fixture.createMessage(greenMail.getSmtp().createSession());
        fixture.sendAndWait(greenMail, msg);

        fixture.forEachRecipientOnPop3AndImap(greenMail, message ->
            assertThat(MailTestSupport.toInternetAddresses(message.getReplyTo()))
                .containsExactly(fixture.fromAddress()));
    }

    @Test
    public void testReplyToSpecificAddress() throws MessagingException {
        MultiRecipientFixture fixture = MailTestSupport.defaultMultiRecipientFixture();
        fixture.createUsers(greenMail);

        MimeMessage msg = fixture.createMessage(greenMail.getSmtp().createSession());
        msg.setReplyTo(REPLY_TO_ADDRESSES);
        fixture.sendAndWait(greenMail, msg);

        fixture.forEachRecipientOnPop3AndImap(greenMail, message ->
            assertThat(MailTestSupport.toInternetAddresses(message.getReplyTo()))
                .isEqualTo(REPLY_TO_ADDRESSES));
    }
}
