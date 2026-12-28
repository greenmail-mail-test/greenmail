package com.icegreen.greenmail;

import com.icegreen.greenmail.test.ImapTestClient;
import com.icegreen.greenmail.test.Pop3TestClient;
import com.icegreen.greenmail.test.SmtpTestClient;
import com.icegreen.greenmail.util.GreenMail;
import com.icegreen.greenmail.util.ServerSetup;
import com.icegreen.greenmail.util.ServerSetupTest;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import static org.assertj.core.api.Assertions.assertThat;

public class StartTlsDisabledRejectionIT {
    private GreenMail greenMail;

    @Before
    public void setup() {
        ServerSetup smtp = ServerSetupTest.SMTP.startTlsEnabled(false).dynamicPort();
        ServerSetup pop3 = ServerSetupTest.POP3.startTlsEnabled(false).dynamicPort();
        ServerSetup imap = ServerSetupTest.IMAP.startTlsEnabled(false).dynamicPort();
        greenMail = new GreenMail(new ServerSetup[]{smtp, pop3, imap});
        greenMail.start();
    }

    @After
    public void tearDown() {
        greenMail.stop();
    }

    @Test
    public void smtpRejectsStartTlsWhenDisabled() throws Exception {
        try (SmtpTestClient client = SmtpTestClient.connect(greenMail.getSmtp())) {
            assertThat(client.readGreeting()).startsWith("220");
            assertThat(client.command("STARTTLS")).startsWith("454");
        }
    }

    @Test
    public void imapRejectsStartTlsWhenDisabled() throws Exception {
        try (ImapTestClient client = ImapTestClient.connect(greenMail.getImap())) {
            assertThat(client.readGreeting()).startsWith("* OK");
            assertThat(client.lastLine("A1", "STARTTLS")).startsWith("A1 BAD");
        }
    }

    @Test
    public void pop3RejectsStlsWhenDisabled() throws Exception {
        try (Pop3TestClient client = Pop3TestClient.connect(greenMail.getPop3())) {
            assertThat(client.readGreeting()).startsWith("+OK");
            assertThat(client.command("STLS")).startsWith("-ERR");
        }
    }
}
