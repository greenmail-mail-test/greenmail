package com.icegreen.greenmail;

import com.icegreen.greenmail.junit.GreenMailRule;
import com.icegreen.greenmail.test.ImapTestClient;
import com.icegreen.greenmail.test.Pop3TestClient;
import com.icegreen.greenmail.test.SmtpTestClient;
import com.icegreen.greenmail.util.ServerSetup;
import com.icegreen.greenmail.util.ServerSetupTest;
import org.junit.Rule;
import org.junit.Test;

import static org.assertj.core.api.Assertions.assertThat;

public class StartTlsDisabledRejectionIT {
    @Rule
    public final GreenMailRule greenMail = new GreenMailRule(new ServerSetup[]{
        ServerSetupTest.SMTP.startTlsEnabled(false).dynamicPort(),
        ServerSetupTest.POP3.startTlsEnabled(false).dynamicPort(),
        ServerSetupTest.IMAP.startTlsEnabled(false).dynamicPort()
    });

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
