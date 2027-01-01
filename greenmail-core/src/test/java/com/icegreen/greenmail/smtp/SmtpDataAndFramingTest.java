package com.icegreen.greenmail.smtp;

import com.icegreen.greenmail.junit.GreenMailRule;
import com.icegreen.greenmail.smtp.auth.AuthenticationState;
import com.icegreen.greenmail.smtp.auth.UsernameAuthentication;
import com.icegreen.greenmail.smtp.commands.AuthCommand;
import com.icegreen.greenmail.smtp.commands.DataCommand;
import com.icegreen.greenmail.smtp.commands.SmtpCommand;
import com.icegreen.greenmail.smtp.commands.SmtpCommandRegistry;
import com.icegreen.greenmail.test.SaslTestUtil;
import com.icegreen.greenmail.test.SingleConnectionServerHarness;
import com.icegreen.greenmail.test.SmtpTestClient;
import com.icegreen.greenmail.user.UserManager;
import com.icegreen.greenmail.util.ServerSetupTest;
import jakarta.mail.internet.MimeMessage;
import org.junit.Rule;
import org.junit.Test;

import java.io.InputStream;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

public class SmtpDataAndFramingTest {

    @Rule
    public final GreenMailRule greenMail = new GreenMailRule(ServerSetupTest.SMTP);

    @Test
    public void dataRejectedByCheckDataClearsTransactionAndPreservesSessionState() throws Exception {
        greenMail.getUserManager().createUser("authuser@localhost", "authlogin", "authpass");
        AtomicReference<AuthenticationState> capturedAuthState = new AtomicReference<>();
        greenMail.getUserManager().setMessageDeliveryHandler((msg, mailAddress) -> {
            capturedAuthState.set(msg.getAuthenticationState());
            return greenMail.getUserManager().getUser("authlogin");
        });

        AtomicInteger checkDataCalls = new AtomicInteger();
        SmtpManager rejectingManager = new SmtpManager(
            greenMail.getManagers().getImapHostManager(),
            greenMail.getUserManager()
        ) {
            @Override
            public String checkData(SmtpState state) {
                if (checkDataCalls.incrementAndGet() == 1) {
                    return "554 Rejected by policy";
                }
                return null;
            }
        };

        String authPlainPayload = SaslTestUtil.plain("", "authlogin", "authpass");

        SingleConnectionServerHarness.run(
            accepted -> new SmtpHandler(
                new SmtpCommandRegistry(),
                rejectingManager,
                accepted,
                greenMail.getSmtp().getServerSetup()
            ),
            (host, p) -> {
                try (SmtpTestClient client = SmtpTestClient.connect(host, p)) {
                    assertThat(client.readGreeting()).startsWith("220 ");

                    client.ehlo("policy.example");

                    assertThat(client.command("AUTH PLAIN " + authPlainPayload)).isEqualTo(AuthCommand.AUTH_SUCCEDED);

                    // First transaction is rejected during DATA by checkData().
                    assertThat(client.command("MAIL FROM:<sender@localhost>")).isEqualTo("250 OK");
                    assertThat(client.command("RCPT TO:<authuser@localhost>")).isEqualTo("250 OK");
                    assertThat(client.command("DATA")).startsWith("354 ");
                    assertThat(client.sendData("Subject: rejected\r\n\r\nbody")).isEqualTo("554 Rejected by policy");

                    // RFC 5321 §4.1.1.4: transaction buffers must be cleared after DATA completes,
                    // even when checkData() rejects the message.
                    assertThat(client.command("DATA")).isEqualTo("503 MAIL command required");
                    assertThat(client.command("RCPT TO:<authuser@localhost>")).isEqualTo("503 MAIL must come before RCPT");

                    // Session greeting and authentication state must remain intact for the next transaction.
                    assertThat(client.command("MAIL FROM:<sender@localhost>")).isEqualTo("250 OK");
                    assertThat(client.command("RCPT TO:<authuser@localhost>")).isEqualTo("250 OK");
                    assertThat(client.command("DATA")).startsWith("354 ");
                    assertThat(client.sendData("Subject: accepted\r\n\r\nbody")).isEqualTo("250 OK");

                    assertThat(client.quit()).startsWith("221 ");
                }
            }
        );

        assertThat(checkDataCalls.get()).isEqualTo(2);
        assertThat(capturedAuthState.get()).isInstanceOf(UsernameAuthentication.class);
        assertThat(((UsernameAuthentication) capturedAuthState.get()).getUsername()).isEqualTo("authlogin");
        MimeMessage[] messages = greenMail.getReceivedMessages();
        assertThat(messages).hasSize(1);
        assertThat(messages[0].getSubject()).isEqualTo("accepted");
        assertThat(messages[0].getHeader("Received")[0]).contains("(HELO policy.example)");
    }

    @Test
    public void commandLineFramingHandlesCrCrLfAndOversizedLines() throws Exception {
        try (SmtpTestClient client = SmtpTestClient.connect(greenMail.getSmtp())) {
            assertThat(client.readGreeting()).startsWith("220 ");

            // A command terminated with \r\r\n must end at the \r\n and not swallow the next command.
            client.sendRaw("NOOP\r\r\nNOOP\r\n");
            assertThat(client.readLine()).isEqualTo("500 Command not recognized");
            assertThat(client.readLine()).isEqualTo("250 Is that all?");

            // An oversized line well beyond LINE_LENGHT_LIMIT returns 500 and keeps session synced.
            client.sendRaw("NOOP " + "X".repeat(65536) + "\r\n");
            assertThat(client.readLine()).startsWith("500 Command too long.");

            assertThat(client.command("NOOP")).isEqualTo("250 Is that all?");
            assertThat(client.quit()).startsWith("221 ");
        }
    }

    @Test
    public void unterminatedCommandOnClientEofIsNotExecutedAndClosesCleanly() throws Exception {
        runDefaultHandler((host, p) -> {
            try (SmtpTestClient client = SmtpTestClient.connect(host, p)) {
                assertThat(client.readGreeting()).startsWith("220 ");

                // Send a command without CRLF (trailing CR only) and close the connection.
                client.sendRaw("NOOP\r");
                client.shutdownOutput();

                // Server must close without replying to the unterminated command.
                assertThat(client.readLine()).isNull();
            }
        });
    }

    @Test
    public void emptyDataPreservesTraceHeadersAndUnstuffsSingleLeadingDot() throws Exception {
        try (SmtpTestClient client = SmtpTestClient.connect(greenMail.getSmtp())) {
            assertThat(client.readGreeting()).startsWith("220 ");

            assertThat(client.command("HELO emptydata.example")).startsWith("250 ");

            // Empty DATA (immediate ".\r\n") must preserve Return-Path and Received headers intact.
            assertThat(client.command("MAIL FROM:<sender@localhost>")).isEqualTo("250 OK");
            assertThat(client.command("RCPT TO:<recipient@localhost>")).isEqualTo("250 OK");
            assertThat(client.command("DATA")).startsWith("354 ");
            assertThat(client.command(".")).isEqualTo("250 OK");

            // RFC 5321 §4.5.2: any leading period followed by other characters is deleted.
            assertThat(client.command("MAIL FROM:<sender@localhost>")).isEqualTo("250 OK");
            assertThat(client.command("RCPT TO:<recipient@localhost>")).isEqualTo("250 OK");
            assertThat(client.command("DATA")).startsWith("354 ");
            assertThat(client.sendData("Subject: dot-unstuff\r\n\r\n.single\r\n..double\r\n..")).isEqualTo("250 OK");

            assertThat(client.quit()).startsWith("221 ");
        }

        assertThat(greenMail.waitForIncomingEmail(2)).isTrue();
        MimeMessage[] messages = greenMail.getReceivedMessages();
        assertThat(messages).hasSize(2);
        assertThat(messages[0].getHeader("Return-Path")).containsExactly("<sender@localhost>");
        assertThat(messages[0].getHeader("Received")[0]).contains("(HELO emptydata.example)");
        assertThat(messages[1].getContent()).isEqualTo("single\r\n.double\r\n.");
    }

    @Test
    public void dataPrematureEofClosesCleanlyWithoutDeliveringMessage() throws Exception {
        runDefaultHandler((host, p) -> {
            try (SmtpTestClient client = SmtpTestClient.connect(host, p)) {
                assertThat(client.readGreeting()).startsWith("220 ");
                assertThat(client.command("HELO eof.example")).startsWith("250 ");
                assertThat(client.command("MAIL FROM:<sender@localhost>")).isEqualTo("250 OK");
                assertThat(client.command("RCPT TO:<recipient@localhost>")).isEqualTo("250 OK");
                assertThat(client.command("DATA")).startsWith("354 ");
                client.sendRaw("Subject: truncated\r\n\r\npartial body");
                // Disconnect without sending <CRLF>.<CRLF>.
            }
        });

        assertThat(greenMail.getReceivedMessages()).isEmpty();
    }

    @Test
    public void dataSocketTimeoutSends421AndClosesCleanly() throws Exception {
        SingleConnectionServerHarness.run(
            accepted -> {
                accepted.setSoTimeout(200);
                return new SmtpHandler(
                    new SmtpCommandRegistry(),
                    greenMail.getManagers().getSmtpManager(),
                    accepted,
                    greenMail.getSmtp().getServerSetup()
                );
            },
            (host, p) -> {
                try (SmtpTestClient client = SmtpTestClient.connect(host, p)) {
                    assertThat(client.readGreeting()).startsWith("220 ");
                    assertThat(client.command("HELO timeout.example")).startsWith("250 ");
                    assertThat(client.command("MAIL FROM:<sender@localhost>")).isEqualTo("250 OK");
                    assertThat(client.command("RCPT TO:<recipient@localhost>")).isEqualTo("250 OK");
                    assertThat(client.command("DATA")).startsWith("354 ");
                    client.sendRaw("Subject: stalled\r\n");

                    // Server must time out cleanly and reply 421.
                    assertThat(client.readLine()).startsWith("421 ");
                }
            }
        );

        assertThat(greenMail.getReceivedMessages()).isEmpty();
    }

    @Test
    public void dataExceedingMaxSizeReturns552AndKeepsSessionSynced() throws Exception {
        SingleConnectionServerHarness.run(
            accepted -> new SmtpHandler(
                new SmtpCommandRegistry(),
                greenMail.getManagers().getSmtpManager(),
                accepted,
                greenMail.getSmtp().getServerSetup()
            ) {
                @Override
                protected void sendGreetings() {
                    conn.setMaxDataSize(64);
                    super.sendGreetings();
                }
            },
            (host, p) -> {
                try (SmtpTestClient client = SmtpTestClient.connect(host, p)) {
                    assertThat(client.readGreeting()).startsWith("220 ");
                    assertThat(client.command("HELO sizelimit.example")).startsWith("250 ");

                    // Oversized message -> 552, transaction cleared, session remains synchronized.
                    assertThat(client.command("MAIL FROM:<sender@localhost>")).isEqualTo("250 OK");
                    assertThat(client.command("RCPT TO:<recipient@localhost>")).isEqualTo("250 OK");
                    assertThat(client.command("DATA")).startsWith("354 ");
                    assertThat(client.sendData("Subject: too big\r\n\r\n" + "B".repeat(200))).startsWith("552 ");

                    // Transaction must have been cleared.
                    assertThat(client.command("DATA")).isEqualTo("503 MAIL command required");

                    // Subsequent small message on the same session succeeds.
                    assertThat(client.command("MAIL FROM:<sender@localhost>")).isEqualTo("250 OK");
                    assertThat(client.command("RCPT TO:<recipient@localhost>")).isEqualTo("250 OK");
                    assertThat(client.command("DATA")).startsWith("354 ");
                    assertThat(client.sendData("Subject: ok\r\n\r\nsmall")).isEqualTo("250 OK");

                    assertThat(client.quit()).startsWith("221 ");
                }
            }
        );

        MimeMessage[] messages = greenMail.getReceivedMessages();
        assertThat(messages).hasSize(1);
        assertThat(messages[0].getSubject()).isEqualTo("ok");
        assertThat(messages[0].getContent()).isEqualTo("small");
    }

    @Test
    public void dataMimeParseFailureReplies451ClearsTransactionAndKeepsSessionSynced() throws Exception {
        AtomicInteger parseAttempts = new AtomicInteger();
        DataCommand failingOnceData = new DataCommand() {
            @Override
            protected MimeMessage parseMimeMessage(InputStream messageIs) {
                if (parseAttempts.incrementAndGet() == 1) {
                    throw new IllegalArgumentException("simulated MIME parse error");
                }
                return super.parseMimeMessage(messageIs);
            }
        };

        SmtpCommandRegistry customRegistry = new SmtpCommandRegistry() {
            @Override
            public SmtpCommand getCommand(String name) {
                if ("DATA".equals(name)) {
                    return failingOnceData;
                }
                return super.getCommand(name);
            }
        };

        SingleConnectionServerHarness.run(
            accepted -> new SmtpHandler(
                customRegistry,
                greenMail.getManagers().getSmtpManager(),
                accepted,
                greenMail.getSmtp().getServerSetup()
            ),
            (host, p) -> {
                try (SmtpTestClient client = SmtpTestClient.connect(host, p)) {
                    assertThat(client.readGreeting()).startsWith("220 ");
                    client.ehlo("parseerr.example");

                    // First DATA fails MIME parsing -> 451, transaction cleared, session remains open
                    assertThat(client.command("MAIL FROM:<sender@localhost>")).isEqualTo("250 OK");
                    assertThat(client.command("RCPT TO:<recipient@localhost>")).isEqualTo("250 OK");
                    assertThat(client.command("DATA")).startsWith("354 ");
                    assertThat(client.sendData("Subject: bad\r\n\r\nbody"))
                        .isEqualTo("451 Requested action aborted: local error in processing");

                    // Transaction must have been cleared
                    assertThat(client.command("DATA")).isEqualTo("503 MAIL command required");

                    // Subsequent transaction on the same connection succeeds
                    assertThat(client.command("MAIL FROM:<sender@localhost>")).isEqualTo("250 OK");
                    assertThat(client.command("RCPT TO:<recipient@localhost>")).isEqualTo("250 OK");
                    assertThat(client.command("DATA")).startsWith("354 ");
                    assertThat(client.sendData("Subject: recovered\r\n\r\nbody")).isEqualTo("250 OK");

                    assertThat(client.quit()).startsWith("221 ");
                }
            }
        );

        assertThat(parseAttempts.get()).isEqualTo(2);
        MimeMessage[] messages = greenMail.getReceivedMessages();
        assertThat(messages).hasSize(1);
        assertThat(messages[0].getSubject()).isEqualTo("recovered");
    }

    @Test
    public void handlerClosesCleanlyOnFailedStartTlsHandshakeAndAbruptReset() throws Exception {
        // 1. Failed STARTTLS handshake (non-TLS plaintext sent after 220 Ready to start TLS)
        runDefaultHandler((host, p) -> {
            try (SmtpTestClient client = SmtpTestClient.connect(host, p)) {
                assertThat(client.readGreeting()).startsWith("220 ");
                client.ehlo("badtls.example");
                assertThat(client.command("STARTTLS")).startsWith("220 ");
                // Send invalid non-TLS bytes to trigger SSLException on the server
                client.sendLine("NOT_A_TLS_CLIENT_HELLO");
            }
        });

        // 2. Abrupt TCP reset (SO_LINGER=0) while handler is waiting for commands
        runDefaultHandler((host, p) -> {
            try (SmtpTestClient client = SmtpTestClient.connect(host, p)) {
                assertThat(client.readGreeting()).startsWith("220 ");
                client.getSocket().setSoLinger(true, 0);
            }
        });
    }

    @Test
    public void unexpectedRuntimeExceptionInCommandReplies451AndKeepsSessionOpen() throws Exception {
        UserManager failingAuthUserManager = new UserManager(greenMail.getManagers().getImapHostManager()) {
            @Override
            public boolean test(String userId, String password) {
                throw new IllegalStateException("Failed to create user with userid=" + userId);
            }
        };
        SmtpManager customManager = new SmtpManager(
            greenMail.getManagers().getImapHostManager(),
            failingAuthUserManager
        );

        SingleConnectionServerHarness.run(
            accepted -> new SmtpHandler(
                new SmtpCommandRegistry(),
                customManager,
                accepted,
                greenMail.getSmtp().getServerSetup()
            ),
            (host, p) -> {
                try (SmtpTestClient client = SmtpTestClient.connect(host, p)) {
                    assertThat(client.readGreeting()).startsWith("220 ");

                    assertThat(client.ehlo("client.example")).isNotEmpty();

                    String plainToken = SaslTestUtil.plain("", "user", "secret");
                    assertThat(client.command("AUTH PLAIN " + plainToken))
                        .isEqualTo("451 Requested action aborted: local error in processing");

                    // Session must remain open and usable after the failed command.
                    assertThat(client.command("NOOP")).isEqualTo("250 Is that all?");

                    assertThat(client.command("MAIL FROM:<sender@localhost>")).isEqualTo("250 OK");
                    assertThat(client.command("RCPT TO:<recipient@localhost>")).isEqualTo("250 OK");
                    assertThat(client.command("DATA")).startsWith("354 ");
                    assertThat(client.sendData("Subject: after runtime error\r\n\r\nstill works")).isEqualTo("250 OK");

                    assertThat(client.quit()).startsWith("221 ");
                }
            }
        );

        MimeMessage[] messages = greenMail.getReceivedMessages();
        assertThat(messages).hasSize(1);
        assertThat(messages[0].getSubject()).isEqualTo("after runtime error");
    }

    @Test
    public void partialMultiRecipientDeliveryReplies250AndTotalFailureReplies451() throws Exception {
        greenMail.getUserManager().setMessageDeliveryHandler((msg, mailAddress) -> {
            if ("fail@localhost".equals(mailAddress.getEmail())) {
                throw new RuntimeException("simulated delivery failure");
            }
            return greenMail.getUserManager().getOrCreateUser(
                mailAddress.getEmail(), mailAddress.getEmail(), mailAddress.getEmail());
        });

        try (SmtpTestClient client = SmtpTestClient.connect(greenMail.getSmtp())) {
            assertThat(client.readGreeting()).startsWith("220 ");
            assertThat(client.command("HELO multi.example")).startsWith("250 ");

            // 1. Partial failure (2 of 3 succeed) -> 250 OK (no client retry/duplicates)
            assertThat(client.command("MAIL FROM:<sender@localhost>")).isEqualTo("250 OK");
            assertThat(client.command("RCPT TO:<first@localhost>")).isEqualTo("250 OK");
            assertThat(client.command("RCPT TO:<fail@localhost>")).isEqualTo("250 OK");
            assertThat(client.command("RCPT TO:<third@localhost>")).isEqualTo("250 OK");
            assertThat(client.command("DATA")).startsWith("354 ");
            assertThat(client.sendData("Subject: partial delivery\r\n\r\nbody")).isEqualTo("250 OK");

            // 2. Total failure (0 of 1 succeed) -> 451
            assertThat(client.command("MAIL FROM:<sender@localhost>")).isEqualTo("250 OK");
            assertThat(client.command("RCPT TO:<fail@localhost>")).isEqualTo("250 OK");
            assertThat(client.command("DATA")).startsWith("354 ");
            assertThat(client.sendData("Subject: total failure\r\n\r\nbody"))
                .isEqualTo("451 Requested action aborted: local error in processing");

            assertThat(client.quit()).startsWith("221 ");
        }

        // 2 delivered messages (first@localhost, third@localhost) + 1 RFC 3464 failure DSN to sender@localhost
        // (no DSN for the 451-rejected second transaction per RFC 3461 §5.2.1)
        MimeMessage[] received = greenMail.getReceivedMessages();
        assertThat(received).hasSize(3);
        assertThat(received[2].getContentType()).contains("multipart/report").contains("report-type=delivery-status");
        assertThat(received[2].getHeader("Return-Path")).containsExactly("<>");
    }

    private void runDefaultHandler(SingleConnectionServerHarness.ClientAction clientAction) throws Exception {
        SingleConnectionServerHarness.run(
            accepted -> new SmtpHandler(
                new SmtpCommandRegistry(),
                greenMail.getManagers().getSmtpManager(),
                accepted,
                greenMail.getSmtp().getServerSetup()
            ),
            clientAction
        );
    }
}
