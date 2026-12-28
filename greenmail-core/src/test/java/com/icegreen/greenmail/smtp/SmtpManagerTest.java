package com.icegreen.greenmail.smtp;

import com.icegreen.greenmail.junit.GreenMailRule;
import com.icegreen.greenmail.mail.MailAddress;
import com.icegreen.greenmail.util.GreenMailUtil;
import com.icegreen.greenmail.util.ServerSetupTest;
import jakarta.mail.Message;
import jakarta.mail.internet.MimeMessage;
import org.junit.Rule;
import org.junit.Test;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

public class SmtpManagerTest {

    @Rule
    public final GreenMailRule greenMail = new GreenMailRule(ServerSetupTest.SMTP);

    @Test
    public void sendCountsDownLatchOncePerRecipientAndRemovesCompletedLatches() {
        SmtpManager smtpManager = greenMail.getManagers().getSmtpManager();

        CountDownLatch latch = smtpManager.createAndAddNewWaitObject(3);
        assertThat(latch.getCount()).isEqualTo(3);
        assertThat(smtpManager.notifyList).hasSize(1);

        SmtpState state = new SmtpState();
        state.getMessage().setMimeMessage(GreenMailUtil.newMimeMessage("Subject: multi\r\n\r\nbody"));
        state.getMessage().addRecipient(new MailAddress("a@localhost"));
        state.getMessage().addRecipient(new MailAddress("b@localhost"));
        state.getMessage().addRecipient(new MailAddress("c@localhost"));

        smtpManager.send(state);

        assertThat(latch.getCount()).isZero();
        assertThat(smtpManager.notifyList).isEmpty();
        assertThat(greenMail.getReceivedMessages()).hasSize(3);
    }

    @Test
    public void waitForIncomingEmailRemovesTimedOutLatches() {
        SmtpManager smtpManager = greenMail.getManagers().getSmtpManager();

        for (int i = 0; i < 5; i++) {
            assertThat(greenMail.waitForIncomingEmail(10, 2)).isFalse();
        }

        assertThat(smtpManager.notifyList).isEmpty();
    }

    @Test
    public void waitForIncomingEmailReturnsPromptlyForAsyncMultiRecipientMessage() throws Exception {
        SmtpManager smtpManager = greenMail.getManagers().getSmtpManager();
        MimeMessage message = GreenMailUtil.createTextEmail(
            "to@localhost", "from@localhost", "async multi", "body",
            greenMail.getSmtp().getServerSetup());
        message.addRecipients(Message.RecipientType.CC, "cc@localhost");
        message.addRecipients(Message.RecipientType.BCC, "bcc@localhost");

        CountDownLatch senderReady = new CountDownLatch(1);
        AtomicReference<Throwable> sendError = new AtomicReference<>();
        Thread sender = new Thread(() -> {
            try {
                if (!senderReady.await(5, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("Timed out waiting for senderReady latch");
                }
                Thread.sleep(100);
                GreenMailUtil.sendMimeMessage(message);
            } catch (Throwable t) {
                sendError.set(t);
            }
        });
        sender.setDaemon(true);
        sender.start();

        long startNanos = System.nanoTime();
        senderReady.countDown();
        boolean arrived = greenMail.waitForIncomingEmail(5000, 3);
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);

        sender.join(5000);
        assertThat(sender.isAlive()).isFalse();
        assertThat(sendError.get()).isNull();
        assertThat(arrived).isTrue();
        assertThat(elapsedMs).isLessThan(4000L);
        assertThat(greenMail.getReceivedMessages()).hasSize(3);
        assertThat(smtpManager.notifyList).isEmpty();
    }

    @Test
    public void partialDeliveryFailureDeliversRemainingRecipientsAndNotifiesWaiters() {
        SmtpManager smtpManager = greenMail.getManagers().getSmtpManager();
        AtomicInteger attempts = new AtomicInteger();
        greenMail.getUserManager().setMessageDeliveryHandler((msg, mailAddress) -> {
            if (attempts.incrementAndGet() == 2) {
                throw new RuntimeException("simulated delivery failure on second recipient");
            }
            return greenMail.getUserManager().getOrCreateUser(
                mailAddress.getEmail(), mailAddress.getEmail(), mailAddress.getEmail());
        });

        CountDownLatch latch = smtpManager.createAndAddNewWaitObject(2);
        assertThat(smtpManager.notifyList).hasSize(1);

        SmtpState state = new SmtpState();
        state.getMessage().setMimeMessage(GreenMailUtil.newMimeMessage("Subject: partial\r\n\r\nbody"));
        state.getMessage().addRecipient(new MailAddress("first@localhost"));
        state.getMessage().addRecipient(new MailAddress("second@localhost"));
        state.getMessage().addRecipient(new MailAddress("third@localhost"));

        smtpManager.send(state);

        assertThat(attempts.get()).isEqualTo(3);
        assertThat(latch.getCount()).isZero();
        assertThat(smtpManager.notifyList).isEmpty();
        assertThat(greenMail.getReceivedMessages()).hasSize(2);
    }

    @Test
    public void allRecipientsDeliveryFailureThrowsAndDoesNotNotifyWaiters() {
        SmtpManager smtpManager = greenMail.getManagers().getSmtpManager();
        greenMail.getUserManager().setMessageDeliveryHandler((msg, mailAddress) -> {
            throw new RuntimeException("simulated delivery failure for " + mailAddress.getEmail());
        });

        CountDownLatch latch = smtpManager.createAndAddNewWaitObject(1);
        assertThat(smtpManager.notifyList).hasSize(1);

        SmtpState state = new SmtpState();
        state.getMessage().setMimeMessage(GreenMailUtil.newMimeMessage("Subject: allfail\r\n\r\nbody"));
        state.getMessage().addRecipient(new MailAddress("first@localhost"));
        state.getMessage().addRecipient(new MailAddress("second@localhost"));

        assertThatThrownBy(() -> smtpManager.send(state))
            .isInstanceOf(IllegalStateException.class)
            .satisfies(ex -> assertThat(ex.getSuppressed()).hasSize(1));

        assertThat(latch.getCount()).isEqualTo(1);
        assertThat(greenMail.getReceivedMessages()).isEmpty();
    }
}
