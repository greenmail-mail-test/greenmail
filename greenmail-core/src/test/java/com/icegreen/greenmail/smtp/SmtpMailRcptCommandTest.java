package com.icegreen.greenmail.smtp;

import com.icegreen.greenmail.junit.GreenMailRule;
import com.icegreen.greenmail.mail.MailAddress;
import com.icegreen.greenmail.smtp.commands.SmtpCommandRegistry;
import com.icegreen.greenmail.test.SmtpTestClient;
import com.icegreen.greenmail.util.GreenMail;
import com.icegreen.greenmail.util.ServerSetupTest;
import jakarta.mail.MessagingException;
import jakarta.mail.Session;
import jakarta.mail.internet.MimeMessage;
import org.eclipse.angus.mail.smtp.SMTPTransport;
import org.junit.Rule;
import org.junit.Test;
import org.junit.experimental.runners.Enclosed;
import org.junit.runner.RunWith;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static com.icegreen.greenmail.smtp.SmtpTestSupport.runHandler;
import static org.assertj.core.api.Assertions.assertThat;

@RunWith(Enclosed.class)
public class SmtpMailRcptCommandTest {

    public static class DefaultServer {
        @Rule
        public final GreenMailRule greenMail = new GreenMailRule(ServerSetupTest.SMTP);

        @Test
        public void mailSenderEmpty() throws MessagingException {
            Session smtpSession = greenMail.getSmtp().createSession();
            try (SMTPTransport smtpTransport = (SMTPTransport) smtpSession.getTransport()) {
                smtpTransport.connect();
                assertThat(smtpTransport.isConnected()).isTrue();
                smtpTransport.issueCommand("MAIL FROM: <>", -1);
                assertThat(smtpTransport.getLastServerResponse()).isEqualToNormalizingWhitespace("250 OK");
            }
        }

        @Test
        public void mailSenderAUTHSuffix() throws MessagingException {
            Session smtpSession = greenMail.getSmtp().createSession();
            try (SMTPTransport smtpTransport = (SMTPTransport) smtpSession.getTransport()) {
                smtpTransport.connect();
                assertThat(smtpTransport.isConnected()).isTrue();
                smtpTransport.issueCommand("MAIL FROM: <test.test@test.net> AUTH <>", -1);
                assertThat(smtpTransport.getLastServerResponse()).isEqualToNormalizingWhitespace("250 OK");
            }
        }

        @Test
        public void rcptToWithParameter() throws MessagingException {
            Session smtpSession = greenMail.getSmtp().createSession();
            try (SMTPTransport smtpTransport = (SMTPTransport) smtpSession.getTransport()) {
                smtpTransport.connect();
                assertThat(smtpTransport.isConnected()).isTrue();
                smtpTransport.issueCommand("MAIL FROM: <test.test@test.net>", -1);
                smtpTransport.issueCommand("RCPT TO: <test@localhost> NOTIFY=SUCCESS,FAILURE", -1);
                assertThat(smtpTransport.getLastServerResponse()).isEqualToNormalizingWhitespace("250 OK");
            }
        }

        @Test
        public void nullReversePathTransactionDeliversWithEmptyReturnPath() throws Exception {
            try (SmtpTestClient client = SmtpTestClient.connect(greenMail.getSmtp())) {
                assertThat(client.readGreeting()).startsWith("220 ");

                client.ehlo("bounce.example");

                assertThat(client.sendMessage("", "recipient@localhost",
                    "Subject: bounce\r\n\r\nDelivery Status Notification")).isEqualTo("250 OK");

                client.quit();
            }

            assertThat(greenMail.waitForIncomingEmail(1)).isTrue();
            MimeMessage[] messages = greenMail.getReceivedMessages();
            assertThat(messages).hasSize(1);
            assertThat(messages[0].getHeader("Return-Path")).containsExactly("<>");
            assertThat(messages[0].getHeader("Received")[0]).contains("(HELO bounce.example)");
            assertThat(messages[0].getSubject()).isEqualTo("bounce");
        }

        @Test
        public void dataRsetAndQuitRejectParametersWithoutMutatingState() throws Exception {
            try (SmtpTestClient client = SmtpTestClient.connect(greenMail.getSmtp())) {
                assertThat(client.readGreeting()).startsWith("220 ");

                client.ehlo("client.example");

                assertThat(client.command("MAIL FROM:<sender@localhost>")).isEqualTo("250 OK");
                assertThat(client.command("RCPT TO:<recipient@localhost>")).isEqualTo("250 OK");

                // RFC 5321 §§4.1.1.4, 4.1.1.5, 4.1.1.10: DATA, RSET, and QUIT take no parameters.
                assertThat(client.command("RSET extra")).isEqualTo("501 Syntax error (no parameters allowed)");
                assertThat(client.command("RSET ")).isEqualTo("501 Syntax error (no parameters allowed)");

                assertThat(client.command("DATA extra")).isEqualTo("501 Syntax error (no parameters allowed)");
                assertThat(client.command("DATA ")).isEqualTo("501 Syntax error (no parameters allowed)");

                assertThat(client.command("QUIT extra")).isEqualTo("501 Syntax error (no parameters allowed)");
                assertThat(client.command("QUIT ")).isEqualTo("501 Syntax error (no parameters allowed)");

                // None of the rejected commands should have cleared the active transaction or closed the connection.
                assertThat(client.command("DATA")).startsWith("354 ");
                assertThat(client.sendData("Subject: still intact\r\n\r\nbody")).isEqualTo("250 OK");

                assertThat(client.command("RSET")).isEqualTo("250 OK");
                assertThat(client.quit()).startsWith("221 ");
            }

            assertThat(greenMail.waitForIncomingEmail(1)).isTrue();
            MimeMessage[] messages = greenMail.getReceivedMessages();
            assertThat(messages).hasSize(1);
            assertThat(messages[0].getSubject()).isEqualTo("still intact");
        }

        @Test
        public void nestedMailRejectedWithoutDisruptingActiveTransaction() throws Exception {
            try (SmtpTestClient client = SmtpTestClient.connect(greenMail.getSmtp())) {
                assertThat(client.readGreeting()).startsWith("220 ");
                client.ehlo("client.example");

                // Start a transaction with MAIL FROM
                assertThat(client.command("MAIL FROM:<first@localhost>")).isEqualTo("250 OK");

                // RFC 5321 §4.1.4: nested MAIL during an active transaction must return 503
                assertThat(client.command("MAIL FROM:<second@localhost>")).isEqualTo("503 Nested MAIL command");

                // Original transaction remains intact through RCPT and another nested MAIL attempt
                assertThat(client.command("RCPT TO:<recipient@localhost>")).isEqualTo("250 OK");
                assertThat(client.command("MAIL FROM:<>")).isEqualTo("503 Nested MAIL command");

                assertThat(client.command("DATA")).startsWith("354 ");
                assertThat(client.sendData("Subject: first tx\r\n\r\nbody")).isEqualTo("250 OK");

                // After DATA completes, a new transaction (including null reverse-path) is allowed,
                // and a nested MAIL after MAIL FROM:<> is also rejected until RSET clears it.
                assertThat(client.command("MAIL FROM:<>")).isEqualTo("250 OK");
                assertThat(client.command("MAIL FROM:<second@localhost>")).isEqualTo("503 Nested MAIL command");

                assertThat(client.command("RSET")).isEqualTo("250 OK");
                assertThat(client.sendMessage("second@localhost", "recipient@localhost",
                    "Subject: second tx\r\n\r\nbody 2")).isEqualTo("250 OK");

                assertThat(client.quit()).startsWith("221 ");
            }

            assertThat(greenMail.waitForIncomingEmail(2)).isTrue();
            MimeMessage[] messages = greenMail.getReceivedMessages();
            assertThat(messages).hasSize(2);
            assertThat(messages[0].getHeader("Return-Path")).containsExactly("<first@localhost>");
            assertThat(messages[0].getSubject()).isEqualTo("first tx");
            assertThat(messages[1].getHeader("Return-Path")).containsExactly("<second@localhost>");
            assertThat(messages[1].getSubject()).isEqualTo("second tx");
        }

        @Test
        public void rcptRejectsEmptyAndBlankForwardPath() throws Exception {
            try (SmtpTestClient client = SmtpTestClient.connect(greenMail.getSmtp())) {
                assertThat(client.readGreeting()).startsWith("220 ");
                client.ehlo("client.example");

                assertThat(client.command("MAIL FROM:<sender@localhost>")).isEqualTo("250 OK");

                // RFC 5321 §4.1.1.3: empty/blank forward-path is not valid in RCPT TO
                assertThat(client.command("RCPT TO:<>")).startsWith("501 ");
                assertThat(client.command("RCPT TO:<   >")).startsWith("501 ");

                // No recipient was added, so DATA must still fail with 503
                assertThat(client.command("DATA")).isEqualTo("503 RCPT command(s) required");

                // Valid recipient still succeeds in the same transaction
                assertThat(client.command("RCPT TO:<recipient@localhost>")).isEqualTo("250 OK");
                assertThat(client.command("DATA")).startsWith("354 ");
                assertThat(client.sendData("Subject: valid rcpt\r\n\r\nbody")).isEqualTo("250 OK");

                assertThat(client.quit()).startsWith("221 ");
            }

            assertThat(greenMail.waitForIncomingEmail(1)).isTrue();
            MimeMessage[] messages = greenMail.getReceivedMessages();
            assertThat(messages).hasSize(1);
            assertThat(messages[0].getSubject()).isEqualTo("valid rcpt");
        }

        @Test
        public void vrfyRequiresArgument() throws Exception {
            try (SmtpTestClient client = SmtpTestClient.connect(greenMail.getSmtp())) {
                assertThat(client.readGreeting()).startsWith("220 ");

                // RFC 5321 §4.1.1.6: VRFY requires SP String
                assertThat(client.command("VRFY")).isEqualTo("501 Syntax: VRFY address");
                assertThat(client.command("VRFY ")).isEqualTo("501 Syntax: VRFY address");
                assertThat(client.command("VRFY   ")).isEqualTo("501 Syntax: VRFY address");

                assertThat(client.command("VRFY user@localhost")).startsWith("252 ");
                assertThat(client.command("vrfy postmaster")).startsWith("252 ");

                assertThat(client.quit()).startsWith("221 ");
            }
        }

        @Test
        public void mailAndRcptValidateParametersAndQuotedPaths() throws Exception {
            try (SmtpTestClient client = SmtpTestClient.connect(greenMail.getSmtp())) {
                assertThat(client.readGreeting()).startsWith("220 ");
                client.ehlo("client.example");

                // Missing space before parameters, trailing space, whitespace-only path -> 501
                assertThat(client.command("MAIL FROM:<sender@localhost>GARBAGE")).startsWith("501 ");
                assertThat(client.command("MAIL FROM:<sender@localhost> ")).startsWith("501 ");
                assertThat(client.command("MAIL FROM:<   >")).startsWith("501 ");

                // Invalid/duplicate parameter values -> 501; unrecognized ESMTP parameters -> 555
                assertThat(client.command("MAIL FROM:<sender@localhost> BODY=INVALID")).startsWith("501 ");
                assertThat(client.command("MAIL FROM:<sender@localhost> SMTPUTF8=yes")).startsWith("501 ");
                assertThat(client.command("MAIL FROM:<sender@localhost> BODY=7BIT BODY=8BITMIME")).startsWith("501 ");
                assertThat(client.command("MAIL FROM:<sender@localhost> FOOBAR=123")).startsWith("555 ");
                assertThat(client.command("MAIL FROM:<sender@localhost> NOTSMTPUTF8")).startsWith("555 ");

                // Valid MAIL with quoted '>' in local-part and valid ESMTP parameters -> 250
                assertThat(client.command("MAIL FROM:<\"a>b\"@localhost> BODY=8BITMIME SMTPUTF8 AUTH=<>")).isEqualTo("250 OK");

                // RCPT missing space before params, trailing space, invalid/unsupported params
                assertThat(client.command("RCPT TO:<rcpt@localhost>GARBAGE")).startsWith("501 ");
                assertThat(client.command("RCPT TO:<rcpt@localhost> ")).startsWith("501 ");
                assertThat(client.command("RCPT TO:<rcpt@localhost> NOTIFY")).startsWith("501 ");
                assertThat(client.command("RCPT TO:<rcpt@localhost> FOOBAR=123")).startsWith("555 ");

                // Valid RCPT with quoted '>' in local-part and DSN parameters -> 250
                assertThat(client.command("RCPT TO:<\"c>d\"@localhost> NOTIFY=NEVER ORCPT=rfc822;c@localhost")).isEqualTo("250 OK");

                assertThat(client.command("DATA")).startsWith("354 ");
                assertThat(client.sendData("Subject: quoted path\r\n\r\nbody")).isEqualTo("250 OK");

                assertThat(client.quit()).startsWith("221 ");
            }

            assertThat(greenMail.waitForIncomingEmail(1)).isTrue();
            MimeMessage[] messages = greenMail.getReceivedMessages();
            assertThat(messages).hasSize(1);
            assertThat(messages[0].getHeader("Return-Path")).containsExactly("<\"a>b\"@localhost>");
            assertThat(messages[0].getSubject()).isEqualTo("quoted path");
        }

        @Test
        public void nullReversePathInvokesCheckSenderAndAuthValueDoesNotSetSmtpUtf8() throws Exception {
            AtomicInteger checkSenderCalls = new AtomicInteger();
            List<Boolean> smtpUtf8Flags = new ArrayList<>();
            greenMail.getUserManager().setMessageDeliveryHandler((msg, mailAddress) -> {
                smtpUtf8Flags.add(msg.isSmtpUtf8());
                return greenMail.getUserManager().getOrCreateUser(
                    mailAddress.getEmail(), mailAddress.getEmail(), mailAddress.getEmail());
            });

            SmtpManager checkingManager = new SmtpManager(
                greenMail.getManagers().getImapHostManager(),
                greenMail.getUserManager()
            ) {
                @Override
                public String checkSender(SmtpState state, MailAddress sender) {
                    int call = checkSenderCalls.incrementAndGet();
                    if (call == 1 && sender == null) {
                        return "550 Null sender not allowed";
                    }
                    return null;
                }
            };

            runHandler(new SmtpCommandRegistry(), checkingManager, greenMail.getSmtp().getServerSetup(), (host, p) -> {
                try (SmtpTestClient client = SmtpTestClient.connect(host, p)) {
                    assertThat(client.readGreeting()).startsWith("220 ");
                    client.ehlo("check.example");

                    // First MAIL FROM:<> must invoke checkSender(state, null) and be rejected
                    assertThat(client.command("MAIL FROM:<>")).isEqualTo("550 Null sender not allowed");

                    // AUTH=SMTPUTF8 must NOT falsely set smtpUtf8=true
                    assertThat(client.command("MAIL FROM:<sender@localhost> AUTH=SMTPUTF8")).isEqualTo("250 OK");
                    assertThat(client.command("RCPT TO:<recipient@localhost>")).isEqualTo("250 OK");
                    assertThat(client.command("DATA")).startsWith("354 ");
                    assertThat(client.sendData("Subject: auth param\r\n\r\nbody")).isEqualTo("250 OK");

                    // Standalone SMTPUTF8 parameter sets smtpUtf8=true
                    assertThat(client.command("MAIL FROM:<sender@localhost> SMTPUTF8")).isEqualTo("250 OK");
                    assertThat(client.command("RCPT TO:<recipient@localhost>")).isEqualTo("250 OK");
                    assertThat(client.command("DATA")).startsWith("354 ");
                    assertThat(client.sendData("Subject: utf8 param\r\n\r\nbody")).isEqualTo("250 OK");

                    assertThat(client.quit()).startsWith("221 ");
                }
            });

            assertThat(checkSenderCalls.get()).isEqualTo(3);
            assertThat(smtpUtf8Flags).containsExactly(false, true);
        }

        @Test
        public void mailEsmtpParametersRejectedAfterHeloAndAcceptedAfterEhlo() throws Exception {
            try (SmtpTestClient client = SmtpTestClient.connect(greenMail.getSmtp())) {
                assertThat(client.readGreeting()).startsWith("220 ");

                // Plain HELO does not negotiate ESMTP extensions
                assertThat(client.command("HELO plain.example")).startsWith("250 ");

                assertThat(client.command("MAIL FROM:<sender@localhost> BODY=8BITMIME")).startsWith("555 5.5.4 ");
                assertThat(client.command("MAIL FROM:<sender@localhost> SMTPUTF8")).startsWith("555 5.5.4 ");
                assertThat(client.command("MAIL FROM:<sender@localhost> SIZE=10")).startsWith("555 5.5.4 ");
                assertThat(client.command("MAIL FROM:<sender@localhost> AUTH=<>")).startsWith("555 5.5.4 ");
                assertThat(client.command("MAIL FROM:<sender@localhost> AUTH <>")).startsWith("555 5.5.4 ");

                // Upgrading to EHLO enables ESMTP MAIL parameters
                client.ehlo("esmtp.example");
                assertThat(client.command("MAIL FROM:<sender@localhost> BODY=8BITMIME SMTPUTF8 SIZE=10 AUTH=<>"))
                    .isEqualTo("250 OK");

                assertThat(client.quit()).startsWith("221 ");
            }
        }
    }

    public static class CustomServer {
        @Test
        public void sizeExtensionAdvertisesConfiguredLimitAndEnforcesMailAndDataLimits() throws Exception {
            GreenMail limitedServer = new GreenMail(ServerSetupTest.SMTP.dynamicPort().maxDataSize(128));
            limitedServer.start();
            try (SmtpTestClient client = SmtpTestClient.connect(limitedServer.getSmtp())) {
                assertThat(client.readGreeting()).startsWith("220 ");

                List<String> ehloLines = client.ehlo("size.example");
                assertThat(ehloLines).contains("250-SIZE 128");

                // Invalid SIZE syntax
                assertThat(client.command("MAIL FROM:<sender@localhost> SIZE")).startsWith("501 ");
                assertThat(client.command("MAIL FROM:<sender@localhost> SIZE=abc")).startsWith("501 ");
                assertThat(client.command("MAIL FROM:<sender@localhost> SIZE=-5")).startsWith("501 ");
                assertThat(client.command("MAIL FROM:<sender@localhost> SIZE=123456789012345678901")).startsWith("501 ");

                // Declared SIZE exceeding configured limit (including 20-digit value overflowing long)
                assertThat(client.command("MAIL FROM:<sender@localhost> SIZE=129")).startsWith("552 5.3.4 ");
                assertThat(client.command("MAIL FROM:<sender@localhost> SIZE=99999999999999999999")).startsWith("552 5.3.4 ");

                // Declared SIZE within limit, but actual DATA exceeds configured 128-byte limit
                assertThat(client.command("MAIL FROM:<sender@localhost> SIZE=128")).isEqualTo("250 OK");
                assertThat(client.command("RCPT TO:<rcpt@localhost>")).isEqualTo("250 OK");
                assertThat(client.command("DATA")).startsWith("354 ");
                assertThat(client.sendData("Subject: too big\r\n\r\n" + "A".repeat(200))).startsWith("552 5.3.4 ");

                // Declared SIZE and actual DATA both within configured limit
                assertThat(client.command("MAIL FROM:<sender@localhost> SIZE=30")).isEqualTo("250 OK");
                assertThat(client.command("RCPT TO:<rcpt@localhost>")).isEqualTo("250 OK");
                assertThat(client.command("DATA")).startsWith("354 ");
                assertThat(client.sendData("Subject: fits\r\n\r\nok")).isEqualTo("250 OK");

                assertThat(client.quit()).startsWith("221 ");

                MimeMessage[] messages = limitedServer.getReceivedMessages();
                assertThat(messages).hasSize(1);
                assertThat(messages[0].getSubject()).isEqualTo("fits");
            } finally {
                limitedServer.stop();
            }
        }

        @Test
        public void sizeParameterRejectedWhenMaxDataSizeIsZeroAndSizeNotAdvertised() throws Exception {
            GreenMail zeroLimitServer = new GreenMail(ServerSetupTest.SMTP.dynamicPort().maxDataSize(0));
            zeroLimitServer.start();
            try (SmtpTestClient client = SmtpTestClient.connect(zeroLimitServer.getSmtp())) {
                assertThat(client.readGreeting()).startsWith("220 ");

                List<String> ehloLines = client.ehlo("nosize.example");
                assertThat(ehloLines).noneMatch(line -> line.contains("SIZE"));

                // SIZE is not advertised when maxDataSize == 0, so MAIL SIZE parameter must be rejected with 555
                assertThat(client.command("MAIL FROM:<sender@localhost> SIZE=0")).startsWith("555 5.5.4 ");
                assertThat(client.command("MAIL FROM:<sender@localhost> SIZE=10")).startsWith("555 5.5.4 ");

                // MAIL without SIZE parameter is still accepted
                assertThat(client.command("MAIL FROM:<sender@localhost>")).isEqualTo("250 OK");

                assertThat(client.quit()).startsWith("221 ");
            } finally {
                zeroLimitServer.stop();
            }
        }
    }
}
