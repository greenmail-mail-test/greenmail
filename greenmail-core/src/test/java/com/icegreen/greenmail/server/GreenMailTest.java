package com.icegreen.greenmail.server;

import com.icegreen.greenmail.junit.GreenMailRule;
import com.icegreen.greenmail.util.GreenMailUtil;
import com.icegreen.greenmail.util.MimeMessageHelper;
import com.icegreen.greenmail.util.ServerSetupTest;
import jakarta.mail.internet.MimeMessage;
import org.junit.Rule;
import org.junit.Test;

import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;


/**
 * Simple test case to reproduce GreenMail problem.
 *
 * @author smm
 */
public class GreenMailTest {
    @Rule
    public final GreenMailRule greenMail = new GreenMailRule(ServerSetupTest.SMTP_IMAP);

    @Test
    public void testWaitForIncomingEmailWithTimeout() {
        long startNanos = System.nanoTime();
        final long timeoutMs = 300L;
        boolean mailReceived = greenMail.waitForIncomingEmail(timeoutMs, 1);
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
        assertThat(mailReceived).isFalse();
        final long timePassedMax = timeoutMs * 5;
        final long timePassedMin = (long) (timeoutMs * 0.9f);
        assertThat(elapsedMs).isGreaterThanOrEqualTo(timePassedMin).isLessThan(timePassedMax);
    }

    @Test
    public void getReceivedMessagesForDomainLowerCaseRecipientAddress() {
        final String to = "to@localhost";
        GreenMailUtil.sendTextEmailTest(to, "from@localhost", "subject", "body");

        final MimeMessage[] receivedMessagesForDomain = greenMail.getReceivedMessagesForDomain(to);
        assertThat(receivedMessagesForDomain).hasSize(1);
    }

    @Test
    public void getReceivedMessagesForDomainWithUpperCaseRecipientAddress() {
        final String to = "someReceiver@localhost";
        GreenMailUtil.sendTextEmailTest(to, "from@localhost", "subject", "body");

        final MimeMessage[] receivedMessagesForDomain = greenMail.getReceivedMessagesForDomain(to);
        assertThat(receivedMessagesForDomain).hasSize(1);
    }

    @Test
    public void testFindReceivedMessages() {
        GreenMailUtil.sendTextEmailTest("foo@localhost", "from@localhost", "#1", "body");
        GreenMailUtil.sendTextEmailTest("foo@localhost", "from@localhost", "#2 match", "body"); // Should match
        GreenMailUtil.sendTextEmailTest("bar@localhost", "from@localhost", "#3 match", "body"); // Should match
        GreenMailUtil.sendTextEmailTest("bar@other-domain", "from@localhost", "#4 match", "body");

        // All messages received for emails ending with "localhost" and subject containing "match"
        final List<MimeMessage> messages1 = greenMail.findReceivedMessages(
            u -> u.getEmail().toLowerCase().endsWith("localhost"),
            m -> MimeMessageHelper.getSubject(m, "").contains("match")).collect(Collectors.toList());
        assertThat(messages1)
            .extracting(m -> MimeMessageHelper.getSubject(m, ""))
            .containsExactlyInAnyOrder("#2 match", "#3 match");

        // All messages received for any email and subject containing "match"
        final List<MimeMessage> messages2 = greenMail.findReceivedMessages(
            u -> true, // any user
            m -> MimeMessageHelper.getSubject(m, "").contains("match")).collect(Collectors.toList());
        assertThat(messages2)
            .extracting(m -> MimeMessageHelper.getSubject(m, ""))
            .containsExactlyInAnyOrder("#2 match", "#3 match", "#4 match");
    }

    @Test
    public void testIsRunning() {
        assertThat(greenMail.isRunning()).isTrue();
        greenMail.stop();
        assertThat(greenMail.isRunning()).isFalse();
        greenMail.start();
        assertThat(greenMail.isRunning()).isTrue();
    }
}

