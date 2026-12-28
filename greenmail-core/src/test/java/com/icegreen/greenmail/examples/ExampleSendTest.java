package com.icegreen.greenmail.examples;

import com.icegreen.greenmail.junit.GreenMailRule;
import com.icegreen.greenmail.util.GreenMail;
import com.icegreen.greenmail.util.GreenMailUtil;
import com.icegreen.greenmail.util.ServerSetupTest;
import jakarta.mail.MessagingException;
import org.junit.Rule;
import org.junit.Test;

import java.io.IOException;

import static org.assertj.core.api.Assertions.assertThat;

public class ExampleSendTest {
    @Rule
    public final GreenMailRule greenMail = new GreenMailRule(ServerSetupTest.SMTP);

    @Test
    public void testSend() throws MessagingException, IOException {
        GreenMailUtil.sendTextEmailTest("to@localhost", "from@localhost",
            "some subject", "some body"); // --- Place your sending code here instead
        assertThat(greenMail.getReceivedMessages()[0].getContent()).isEqualTo("some body");
    }

    @Test
    public void testSendWithAvailablePortDetection() throws MessagingException, IOException {
        GreenMail greenMailWithDynamicPort = new GreenMail(ServerSetupTest.SMTP.dynamicPort()); // Port would collide with ExampleSendTest.greenMail
        greenMailWithDynamicPort.start();
        try { // Be nice and always close started instance
            GreenMailUtil.sendTextEmail(
                "to@localhost", "from@localhost", "some subject", "Sent using available port detection",
                greenMailWithDynamicPort.getSmtp().getServerSetup()); // Important: Pass dynamic port setup here
            assertThat(greenMailWithDynamicPort.getReceivedMessages()[0].getContent())
                .isEqualTo("Sent using available port detection");
            assertThat(greenMail.getSmtp().getPort())
                .as("Unexpected default test port")
                .isEqualTo(ServerSetupTest.SMTP.getPort());
            assertThat(greenMailWithDynamicPort.getSmtp().getPort())
                .as("Dynamic port must differ")
                .isNotEqualTo(ServerSetupTest.SMTP.getPort());
        } finally {
            greenMailWithDynamicPort.stop();
        }
    }
}
