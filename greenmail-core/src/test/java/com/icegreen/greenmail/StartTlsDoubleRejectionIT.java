package com.icegreen.greenmail;

import com.icegreen.greenmail.test.ImapTestClient;
import com.icegreen.greenmail.test.Pop3TestClient;
import com.icegreen.greenmail.test.SmtpTestClient;
import com.icegreen.greenmail.util.GreenMail;
import com.icegreen.greenmail.util.ServerSetupTest;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Verifies that issuing STARTTLS twice on the same connection is rejected,
 * as the TLS layer should already be active after the first upgrade.
 */
public class StartTlsDoubleRejectionIT {
    private GreenMail greenMail;

    @Before
    public void setup() {
        greenMail = new GreenMail(ServerSetupTest.SMTP_POP3_IMAP);
        greenMail.getSmtp().getServerSetup().setStartTlsEnabled(true);
        greenMail.getImap().getServerSetup().setStartTlsEnabled(true);
        greenMail.getPop3().getServerSetup().setStartTlsEnabled(true);
        greenMail.start();
        greenMail.setUser("user@localhost", "user", "secret");
    }

    @After
    public void tearDown() {
        greenMail.stop();
    }

    @Test
    public void smtpRejectsDoubleStartTls() throws Exception {
        try (SmtpTestClient client = SmtpTestClient.connect(greenMail.getSmtp())) {
            // Read server greeting
            assertThat(client.readGreeting()).startsWith("220");

            // Send EHLO
            List<String> ehlo = client.ehlo("localhost");
            assertThat(ehlo).isNotEmpty().allSatisfy(line -> assertThat(line).startsWith("250"));

            // Send STARTTLS
            assertThat(client.command("STARTTLS")).startsWith("220");

            // Upgrade to TLS
            client.upgradeToTls();

            // Send STARTTLS again — should be rejected since TLS is already active
            String response = client.command("STARTTLS");
            assertThat(response).startsWith("554");
            assertThat(response).contains("TLS already active");
        }
    }

    @Test
    public void imapRejectsDoubleStartTls() throws Exception {
        try (ImapTestClient client = ImapTestClient.connect(greenMail.getImap())) {
            // Read server greeting
            assertThat(client.readGreeting()).startsWith("* OK");

            // Send STARTTLS
            assertThat(client.lastLine("A1", "STARTTLS")).startsWith("A1 OK");

            // Upgrade to TLS
            client.upgradeToTls();

            // Send STARTTLS again — should be rejected since TLS is already active
            String response = client.lastLine("A2", "STARTTLS");
            assertThat(response).startsWith("A2 BAD");
            assertThat(response).contains("TLS already active");
        }
    }

    @Test
    public void pop3RejectsDoubleStls() throws Exception {
        try (Pop3TestClient client = Pop3TestClient.connect(greenMail.getPop3())) {
            // Read server greeting
            assertThat(client.readGreeting()).startsWith("+OK");

            // Send STLS
            assertThat(client.command("STLS")).startsWith("+OK");

            // Upgrade to TLS
            client.upgradeToTls();

            // Send STLS again — should be rejected since TLS is already active
            String response = client.command("STLS");
            assertThat(response).contains("-ERR");
            assertThat(response).contains("TLS already active");
        }
    }
}
