package com.icegreen.greenmail;

import com.icegreen.greenmail.test.ImapTestClient;
import com.icegreen.greenmail.test.Pop3TestClient;
import com.icegreen.greenmail.test.SmtpTestClient;
import com.icegreen.greenmail.util.GreenMail;
import com.icegreen.greenmail.util.ServerSetupTest;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.util.Locale;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Protocol commands are case-insensitive, and some clients send them in lower case
 * (for example, Python's smtplib sends "mail FROM:" and "rcpt TO:").
 * <p>
 * In the Turkish locale, "i".toUpperCase() is the dotted capital I (U+0130), so commands
 * like "mail", "quit", "list" or "login" must not be upper-cased using the default locale.
 */
public class LocaleIndependentCommandTest {
    private Locale defaultLocale;
    private GreenMail greenMail;

    @Before
    public void setup() {
        defaultLocale = Locale.getDefault();
        Locale.setDefault(Locale.forLanguageTag("tr-TR"));

        greenMail = new GreenMail(ServerSetupTest.SMTP_POP3_IMAP);
        greenMail.start();
        greenMail.setUser("to@localhost", "to", "secret");
    }

    @After
    public void tearDown() {
        try {
            greenMail.stop();
        } finally {
            Locale.setDefault(defaultLocale);
        }
    }

    @Test
    public void smtpLowerCaseCommands() throws Exception {
        try (SmtpTestClient client = SmtpTestClient.connect(greenMail.getSmtp())) {
            assertThat(client.readGreeting()).startsWith("220");

            assertThat(client.command("helo localhost")).startsWith("250");
            assertThat(client.command("mail FROM:<from@localhost>")).startsWith("250");
            assertThat(client.command("rcpt TO:<to@localhost>")).startsWith("250");
            assertThat(client.command("data")).startsWith("354");
            assertThat(client.sendData("Subject: test\r\n\r\nbody")).startsWith("250");
            assertThat(client.command("quit")).startsWith("221");
        }

        assertThat(greenMail.waitForIncomingEmail(1)).isTrue();
    }

    @Test
    public void pop3LowerCaseCommands() throws Exception {
        try (Pop3TestClient client = Pop3TestClient.connect(greenMail.getPop3())) {
            assertThat(client.readGreeting()).startsWith("+OK");

            assertThat(client.command("user to")).startsWith("+OK");
            assertThat(client.command("pass secret")).startsWith("+OK");

            assertThat(client.command("list")).startsWith("+OK");
            assertThat(client.readMultiLineResponse()).isEmpty();

            assertThat(client.command("quit")).startsWith("+OK");
        }
    }

    @Test
    public void imapLowerCaseCommands() throws Exception {
        try (ImapTestClient client = ImapTestClient.connect(greenMail.getImap())) {
            assertThat(client.readGreeting()).startsWith("* OK");

            assertThat(client.lastLine("a1", "login to secret")).startsWith("a1 OK");
            assertThat(client.lastLine("a2", "list \"\" \"*\"")).startsWith("a2 OK");
            assertThat(client.lastLine("a3", "logout")).startsWith("a3 OK");
        }
    }
}
