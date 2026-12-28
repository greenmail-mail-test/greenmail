package com.icegreen.greenmail;

import com.icegreen.greenmail.configuration.GreenMailConfiguration;
import com.icegreen.greenmail.junit.GreenMailRule;
import com.icegreen.greenmail.test.MailTestSupport;
import com.icegreen.greenmail.util.GreenMailUtil;
import com.icegreen.greenmail.util.ServerSetupTest;
import jakarta.mail.internet.MimeMessage;
import org.junit.Rule;
import org.junit.Test;

import static org.assertj.core.api.Assertions.assertThat;

public class AuthenticationDisabledTest {
    @Rule
    public final GreenMailRule greenMail = new GreenMailRule(ServerSetupTest.SMTP_IMAP)
        .withConfiguration(GreenMailConfiguration.aConfig().withDisabledAuthentication());

    @Test
    public void testSendMailAndReceiveWithAuthDisabled() throws Exception {
        final String to = "to@localhost";
        final String subject = "subject";
        final String body = "body";
        GreenMailUtil.sendTextEmail(to, "from@localhost", subject, body, greenMail.getSmtp().getServerSetup());
        MimeMessage[] emails = greenMail.getReceivedMessages();
        assertThat(emails).hasSize(1);
        assertThat(emails[0].getSubject()).isEqualTo(subject);
        assertThat(emails[0].getContent()).isEqualTo(body);

        assertThat(greenMail.waitForIncomingEmail(5000, 1)).isTrue();

        MailTestSupport.withSingleRetrievedMessage(greenMail.getImap(), to, message -> {
            assertThat(message.getSubject()).isEqualTo(subject);
            assertThat(message.getContent()).isEqualTo(body);
        });
    }

    @Test
    public void testReceiveWithAuthDisabled() {
        final String to = "to@localhost";

        MailTestSupport.withRetrievedMessages(greenMail.getImap(), to,
            messages -> assertThat(messages).isEmpty());
    }

    @Test
    public void testReceiveWithAuthDisabledAndProvisionedUser() {
        final String to = "to@localhost";
        greenMail.setUser(to, to, "secret");

        MailTestSupport.withRetrievedMessages(greenMail.getImap(), to,
            messages -> assertThat(messages).isEmpty());
    }
}
