package com.icegreen.greenmail.smtp;

import com.icegreen.greenmail.test.SmtpTestClient;
import com.icegreen.greenmail.util.GreenMail;
import com.icegreen.greenmail.util.ServerSetupTest;
import jakarta.mail.internet.MimeMessage;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The DATA command prepends a {@code Return-Path}/{@code Received} trace header built from the
 * client-supplied HELO/EHLO argument and the MAIL FROM return path. Neither value may contain
 * CR or LF; if it does, the trace header is split and the sender can inject additional header
 * lines into the stored message that a recipient later retrieves.
 */
public class SmtpReceivedHeaderInjectionTest {
    private GreenMail greenMail;

    @Before
    public void setup() {
        greenMail = new GreenMail(ServerSetupTest.SMTP);
        greenMail.start();
    }

    @After
    public void tearDown() {
        greenMail.stop();
    }

    @Test
    public void heloArgumentCanNotInjectHeaderViaBareLineFeed() throws Exception {
        try (SmtpTestClient client = SmtpTestClient.connect(greenMail.getSmtp())) {
            assertThat(client.readGreeting()).startsWith("220");

            // A bare LF inside the HELO argument is not a CRLF, so the command reader keeps
            // reading until the real CRLF; the argument carries the embedded line break.
            assertThat(client.command("HELO injected\nX-Injected: bar")).startsWith("250");
            assertThat(client.command("MAIL FROM:<sender@localhost>")).startsWith("250");
            assertThat(client.command("RCPT TO:<to@localhost>")).startsWith("250");
            assertThat(client.command("DATA")).startsWith("354");
            assertThat(client.sendData("Subject: hi\r\n\r\nbody")).startsWith("250");
            client.quit();
        }

        assertThat(greenMail.waitForIncomingEmail(1)).isTrue();
        MimeMessage[] messages = greenMail.getReceivedMessages();
        assertThat(messages).hasSize(1);
        assertThat(messages[0].getHeader("X-Injected")).isNull();
    }

    @Test
    public void mailFromReturnPathCanNotInjectHeaderViaEncodedWord() throws Exception {
        // decodeText() decodes the RFC 2047 encoded-word, turning the address into
        // "a\r\nX-Injected2: bar" before it is written into the Return-Path header.
        String encodedWord = "=?utf-8?B?YQ0KWC1JbmplY3RlZDI6IGJhcg==?=";

        try (SmtpTestClient client = SmtpTestClient.connect(greenMail.getSmtp())) {
            assertThat(client.readGreeting()).startsWith("220");
            assertThat(client.command("HELO localhost")).startsWith("250");
            assertThat(client.command("MAIL FROM:<" + encodedWord + ">")).startsWith("250");
            assertThat(client.command("RCPT TO:<to@localhost>")).startsWith("250");
            assertThat(client.command("DATA")).startsWith("354");
            assertThat(client.sendData("Subject: hi\r\n\r\nbody")).startsWith("250");
            client.quit();
        }

        assertThat(greenMail.waitForIncomingEmail(1)).isTrue();
        MimeMessage[] messages = greenMail.getReceivedMessages();
        assertThat(messages).hasSize(1);
        assertThat(messages[0].getHeader("X-Injected2")).isNull();
    }
}
