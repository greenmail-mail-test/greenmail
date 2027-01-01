package com.icegreen.greenmail.smtp;

import com.icegreen.greenmail.junit.GreenMailRule;
import com.icegreen.greenmail.smtp.auth.AuthenticationState;
import com.icegreen.greenmail.smtp.auth.UsernameAuthentication;
import com.icegreen.greenmail.smtp.commands.AuthCommand;
import com.icegreen.greenmail.test.SaslTestUtil;
import com.icegreen.greenmail.test.SmtpTestClient;
import com.icegreen.greenmail.util.GreenMail;
import com.icegreen.greenmail.util.ServerSetupTest;
import jakarta.mail.internet.MailDateFormat;
import jakarta.mail.internet.MimeMessage;
import org.junit.Rule;
import org.junit.Test;
import org.junit.experimental.runners.Enclosed;
import org.junit.runner.RunWith;

import java.io.IOException;
import java.time.format.DateTimeFormatter;
import java.util.List;

import static com.icegreen.greenmail.smtp.SmtpTestSupport.captureAuthStates;
import static org.assertj.core.api.Assertions.assertThat;

@RunWith(Enclosed.class)
public class SmtpHeloEhloCommandTest {

    public static class DefaultServer {
        @Rule
        public final GreenMailRule greenMail = new GreenMailRule(ServerSetupTest.SMTP);

        @Test
        public void heloReturnsSingleLineAndTrimsHostname() throws Exception {
            try (SmtpTestClient client = SmtpTestClient.connect(greenMail.getSmtp())) {
                assertThat(client.readGreeting()).startsWith("220 ");

                assertThat(client.command("HELO client.example")).startsWith("250 ");
                assertThat(client.command("NOOP")).isEqualTo("250 Is that all?");
                assertThat(client.command("helo   trimmed.example  ")).startsWith("250 ");

                assertThat(client.sendMessage("sender@localhost", "recipient@localhost",
                    "Subject: helo trim\r\n\r\nbody")).isEqualTo("250 OK");
                client.quit();
            }

            assertThat(greenMail.waitForIncomingEmail(1)).isTrue();
            MimeMessage[] messages = greenMail.getReceivedMessages();
            assertThat(messages).hasSize(1);
            assertThat(messages[0].getHeader("Received")[0]).contains("(HELO trimmed.example)");
        }

        @Test
        public void ehloAdvertisesCapabilities() throws IOException {
            try (SmtpTestClient client = SmtpTestClient.connect(greenMail.getSmtp())) {
                assertThat(client.readGreeting()).startsWith("220 ");

                client.sendLine("ehlo client.example");
                List<String> lines = client.readMultiLineResponse();
                assertThat(lines).hasSize(7);
                assertThat(lines.get(0)).startsWith("250-");
                assertThat(lines.subList(1, lines.size())).containsExactly(
                    "250-STARTTLS",
                    "250-AUTH " + AuthCommand.SUPPORTED_AUTH_MECHANISM,
                    "250-SIZE " + SmtpConnection.DEFAULT_MAX_DATA_SIZE,
                    "250-8BITMIME",
                    "250-DSN",
                    "250 SMTPUTF8"
                );

                client.quit();
            }
        }

        @Test
        public void heloAndEhloRejectMissingOrBlankDomainWithoutResettingState() throws Exception {
            try (SmtpTestClient client = SmtpTestClient.connect(greenMail.getSmtp())) {
                assertThat(client.readGreeting()).startsWith("220 ");

                assertThat(client.command("HELO valid.example")).startsWith("250 ");

                assertThat(client.command("MAIL FROM:<sender@localhost>")).isEqualTo("250 OK");
                assertThat(client.command("RCPT TO:<recipient@localhost>")).isEqualTo("250 OK");

                assertThat(client.command("HELO")).isEqualTo("501 Syntax: HELO hostname");
                assertThat(client.command("HELO   ")).isEqualTo("501 Syntax: HELO hostname");
                assertThat(client.command("EHLO")).isEqualTo("501 Syntax: EHLO hostname");
                assertThat(client.command("EHLO   ")).isEqualTo("501 Syntax: EHLO hostname");

                // Invalid HELO/EHLO must not clear the active transaction or heloName.
                assertThat(client.command("DATA")).startsWith("354 ");
                assertThat(client.sendData("Subject: still valid\r\n\r\nbody")).isEqualTo("250 OK");
                client.quit();
            }

            assertThat(greenMail.waitForIncomingEmail(1)).isTrue();
            MimeMessage[] messages = greenMail.getReceivedMessages();
            assertThat(messages).hasSize(1);
            assertThat(messages[0].getHeader("Received")[0]).contains("(HELO valid.example)");
        }

        @Test
        public void repeatEhloResetsTransactionAndPreservesAuthenticationState() throws Exception {
            greenMail.getUserManager().createUser("authuser@localhost", "authlogin", "authpass");
            List<AuthenticationState> capturedAuthStates = captureAuthStates(greenMail, "authlogin");

            String authPlainPayload = SaslTestUtil.plain("", "authlogin", "authpass");

            try (SmtpTestClient client = SmtpTestClient.connect(greenMail.getSmtp())) {
                assertThat(client.readGreeting()).startsWith("220 ");

                client.ehlo("first.example");

                assertThat(client.command("AUTH PLAIN " + authPlainPayload)).isEqualTo(AuthCommand.AUTH_SUCCEDED);

                assertThat(client.command("MAIL FROM:<sender@localhost>")).isEqualTo("250 OK");
                assertThat(client.command("RCPT TO:<authuser@localhost>")).isEqualTo("250 OK");

                // Re-issuing EHLO resets the in-progress mail transaction like RSET,
                // while preserving SASL authentication state.
                client.ehlo("second.example");

                assertThat(client.command("DATA")).isEqualTo("503 MAIL command required");
                assertThat(client.command("AUTH PLAIN " + authPlainPayload)).isEqualTo(AuthCommand.AUTH_ALREADY_AUTHENTICATED);

                assertThat(client.sendMessage("sender@localhost", "authuser@localhost",
                    "Subject: after repeat ehlo\r\n\r\nbody")).isEqualTo("250 OK");
                client.quit();
            }

            assertThat(greenMail.waitForIncomingEmail(1)).isTrue();
            assertThat(capturedAuthStates).hasSize(1);
            assertThat(capturedAuthStates.get(0)).isInstanceOf(UsernameAuthentication.class);
            assertThat(((UsernameAuthentication) capturedAuthStates.get(0)).getUsername()).isEqualTo("authlogin");
            MimeMessage[] messages = greenMail.getReceivedMessages();
            assertThat(messages).hasSize(1);
            assertThat(messages[0].getHeader("Received")[0]).contains("(HELO second.example)");
        }

        @Test
        public void mailAndAuthRejectedBeforeHelo() throws Exception {
            greenMail.getUserManager().createUser("authuser@localhost", "authlogin", "authpass");
            String authPlainPayload = SaslTestUtil.plain("", "authlogin", "authpass");

            try (SmtpTestClient client = SmtpTestClient.connect(greenMail.getSmtp())) {
                assertThat(client.readGreeting()).startsWith("220 ");

                // MAIL and AUTH must be rejected with 503 prior to HELO/EHLO (RFC 5321 §4.1.4).
                assertThat(client.command("MAIL FROM:<sender@localhost>")).isEqualTo("503 Send HELO/EHLO first");
                assertThat(client.command("AUTH PLAIN " + authPlainPayload)).isEqualTo("503 Send HELO/EHLO first");

                // Non-transaction commands remain valid before HELO/EHLO.
                assertThat(client.command("NOOP")).isEqualTo("250 Is that all?");
                assertThat(client.command("RSET")).isEqualTo("250 OK");
                assertThat(client.command("VRFY authuser@localhost")).startsWith("252 ");

                // After EHLO, both AUTH and MAIL succeed.
                client.ehlo("client.example");

                assertThat(client.command("AUTH PLAIN " + authPlainPayload)).isEqualTo(AuthCommand.AUTH_SUCCEDED);
                assertThat(client.sendMessage("sender@localhost", "authuser@localhost",
                    "Subject: after ehlo\r\n\r\nbody")).isEqualTo("250 OK");
                client.quit();
            }

            assertThat(greenMail.waitForIncomingEmail(1)).isTrue();
            MimeMessage[] messages = greenMail.getReceivedMessages();
            assertThat(messages).hasSize(1);
            assertThat(messages[0].getHeader("Received")[0]).contains("(HELO client.example)");
        }

        @Test
        public void mailAndAuthRejectedAfterStartTlsUntilReEhlo() throws Exception {
            greenMail.getUserManager().createUser("authuser@localhost", "authlogin", "authpass");
            String authPlainPayload = SaslTestUtil.plain("", "authlogin", "authpass");

            try (SmtpTestClient client = SmtpTestClient.connect(greenMail.getSmtp())) {
                assertThat(client.readGreeting()).startsWith("220 ");

                client.ehlo("plain.example");

                assertThat(client.command("STARTTLS")).startsWith("220 ");
                client.upgradeToTls();

                // RFC 3207 §4.2: STARTTLS resets session state; MAIL and AUTH require a new EHLO/HELO.
                assertThat(client.command("MAIL FROM:<sender@localhost>")).isEqualTo("503 Send HELO/EHLO first");
                assertThat(client.command("AUTH PLAIN " + authPlainPayload)).isEqualTo("503 Send HELO/EHLO first");

                client.ehlo("tls.example");

                assertThat(client.command("AUTH PLAIN " + authPlainPayload)).isEqualTo(AuthCommand.AUTH_SUCCEDED);
                assertThat(client.sendMessage("sender@localhost", "authuser@localhost",
                    "Subject: after starttls ehlo\r\n\r\nbody")).isEqualTo("250 OK");
                client.quit();
            }

            assertThat(greenMail.waitForIncomingEmail(1)).isTrue();
            MimeMessage[] messages = greenMail.getReceivedMessages();
            assertThat(messages).hasSize(1);
            assertThat(messages[0].getHeader("Received")[0]).contains("(HELO tls.example)");
        }

        @Test
        public void startTlsRejectsParametersAndActiveMailTransaction() throws Exception {
            try (SmtpTestClient client = SmtpTestClient.connect(greenMail.getSmtp())) {
                assertThat(client.readGreeting()).startsWith("220 ");

                client.ehlo("client.example");

                // RFC 3207 §4: STARTTLS takes no parameters.
                assertThat(client.command("STARTTLS extra")).isEqualTo("501 Syntax error (no parameters allowed)");
                assertThat(client.command("STARTTLS ")).isEqualTo("501 Syntax error (no parameters allowed)");

                // Rejected STARTTLS must not clear greeting state; MAIL proceeds normally.
                assertThat(client.command("MAIL FROM:<sender@localhost>")).isEqualTo("250 OK");

                // STARTTLS is rejected during an active mail transaction without disrupting it.
                assertThat(client.command("STARTTLS")).isEqualTo("503 STARTTLS not permitted during mail transaction");

                assertThat(client.command("RCPT TO:<recipient@localhost>")).isEqualTo("250 OK");
                assertThat(client.command("DATA")).startsWith("354 ");
                assertThat(client.sendData("Subject: before starttls\r\n\r\nbody")).isEqualTo("250 OK");

                // Once the transaction ends, bare STARTTLS succeeds and upgrades to TLS.
                assertThat(client.command("STARTTLS")).startsWith("220 ");
                client.upgradeToTls();

                client.ehlo("tls.example");
                assertThat(client.quit()).startsWith("221 ");
            }

            assertThat(greenMail.waitForIncomingEmail(1)).isTrue();
            MimeMessage[] messages = greenMail.getReceivedMessages();
            assertThat(messages).hasSize(1);
            assertThat(messages[0].getSubject()).isEqualTo("before starttls");
        }

        @Test
        public void testGreetingAndReceivedHeaderUseRfcCompliantFormat() throws Exception {
            String hostAddress = greenMail.getSmtp().getBindTo();
            String expectedServerLiteral = "[" + hostAddress + "]";
            try (SmtpTestClient client = SmtpTestClient.connect(greenMail.getSmtp())) {
                String greeting = client.readGreeting();
                assertThat(greeting)
                    .startsWith("220 " + expectedServerLiteral + " GreenMail SMTP Service ")
                    .doesNotContain("220 /");

                assertThat(client.command("HELO trace.example")).isEqualTo("250 " + expectedServerLiteral);

                List<String> ehloLines = client.ehlo("trace.example");
                assertThat(ehloLines.get(0)).isEqualTo("250-" + expectedServerLiteral);

                assertThat(client.sendMessage("sender@localhost", "rcpt@localhost",
                    "Subject: trace header test\r\n\r\nbody")).isEqualTo("250 OK");

                assertThat(client.quit())
                    .isEqualTo("221 " + expectedServerLiteral + " Service closing transmission channel");
            }

            MimeMessage[] messages = greenMail.getReceivedMessages();
            assertThat(messages).hasSize(1);
            String[] receivedHeaders = messages[0].getHeader("Received");
            assertThat(receivedHeaders).hasSize(1);
            String received = receivedHeaders[0];
            String expectedPrefix = "from [" + hostAddress + "] (HELO trace.example) by " + expectedServerLiteral + "; ";
            assertThat(received).startsWith(expectedPrefix);

            String datePart = received.substring(expectedPrefix.length());
            assertThat(new MailDateFormat().parse(datePart)).isNotNull();
            assertThat(DateTimeFormatter.RFC_1123_DATE_TIME.parse(datePart)).isNotNull();
        }
    }

    public static class CustomServer {
        @Test
        public void ehloOmitsStartTlsWhenDisabled() throws IOException {
            GreenMail noStartTlsServer = new GreenMail(ServerSetupTest.SMTP.dynamicPort().startTlsEnabled(false));
            noStartTlsServer.start();
            try (SmtpTestClient client = SmtpTestClient.connect(noStartTlsServer.getSmtp())) {
                assertThat(client.readGreeting()).startsWith("220 ");

                List<String> lines = client.ehlo("client.example");
                assertThat(lines.subList(1, lines.size())).containsExactly(
                    "250-AUTH " + AuthCommand.SUPPORTED_AUTH_MECHANISM,
                    "250-SIZE " + SmtpConnection.DEFAULT_MAX_DATA_SIZE,
                    "250-8BITMIME",
                    "250-DSN",
                    "250 SMTPUTF8"
                );

                client.quit();
            } finally {
                noStartTlsServer.stop();
            }
        }

        @Test
        public void ehloOmitsStartTlsWhenAlreadySecure() throws IOException {
            GreenMail smtpsServer = new GreenMail(ServerSetupTest.SMTPS.dynamicPort());
            smtpsServer.start();
            try (SmtpTestClient client = SmtpTestClient.connectSsl(smtpsServer.getSmtps())) {
                assertThat(client.readGreeting()).startsWith("220 ");

                List<String> lines = client.ehlo("client.example");
                assertThat(lines.subList(1, lines.size())).containsExactly(
                    "250-AUTH " + AuthCommand.SUPPORTED_AUTH_MECHANISM,
                    "250-SIZE " + SmtpConnection.DEFAULT_MAX_DATA_SIZE,
                    "250-8BITMIME",
                    "250-DSN",
                    "250 SMTPUTF8"
                );

                client.quit();
            } finally {
                smtpsServer.stop();
            }
        }
    }
}
