package com.icegreen.greenmail.smtp;

import com.icegreen.greenmail.junit.GreenMailRule;
import com.icegreen.greenmail.smtp.auth.AuthenticationState;
import com.icegreen.greenmail.smtp.auth.OAuthBearerAuthenticationState;
import com.icegreen.greenmail.smtp.auth.UsernameAuthentication;
import com.icegreen.greenmail.smtp.commands.AuthCommand;
import com.icegreen.greenmail.smtp.commands.SmtpCommandRegistry;
import com.icegreen.greenmail.test.SaslTestUtil;
import com.icegreen.greenmail.test.SingleConnectionServerHarness;
import com.icegreen.greenmail.test.SmtpTestClient;
import com.icegreen.greenmail.user.UserException;
import com.icegreen.greenmail.util.ServerSetupTest;
import jakarta.mail.MessagingException;
import jakarta.mail.Session;
import org.eclipse.angus.mail.smtp.SMTPTransport;
import org.junit.Rule;
import org.junit.Test;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

public class SmtpAuthCommandTest {

    @Rule
    public final GreenMailRule greenMail = new GreenMailRule(ServerSetupTest.SMTP);

    @Test
    public void authPlain() throws MessagingException, UserException {
        Session smtpSession = greenMail.getSmtp().createSession();
        try (SMTPTransport smtpTransport = (SMTPTransport) smtpSession.getTransport()) {
            smtpTransport.connect();
            assertThat(smtpTransport.isConnected()).isTrue();

            // Should fail, as user does not exist
            smtpTransport.issueCommand("AUTH PLAIN dGVzdAB0ZXN0AHRlc3RwYXNz" /* test / test / testpass */, -1);
            assertThat(smtpTransport.getLastServerResponse()).isEqualToNormalizingWhitespace(AuthCommand.AUTH_CREDENTIALS_INVALID);

            // Try again but create user
            greenMail.getUserManager().createUser("test@localhost", "test", "testpass");
            smtpTransport.issueCommand("AUTH PLAIN dGVzdAB0ZXN0AHRlc3RwYXNz" /* test / test / testpass */, -1);
            assertThat(smtpTransport.getLastServerResponse()).isEqualToNormalizingWhitespace(AuthCommand.AUTH_SUCCEDED);
        }

        // With continuation
        try (SMTPTransport smtpTransport = (SMTPTransport) smtpSession.getTransport()) {
            smtpTransport.connect();
            assertThat(smtpTransport.isConnected()).isTrue();

            smtpTransport.issueCommand("AUTH PLAIN", -1);
            assertThat(smtpTransport.getLastServerResponse()).startsWith(AuthCommand.SMTP_SERVER_CONTINUATION);
            smtpTransport.issueCommand("dGVzdAB0ZXN0AHRlc3RwYXNz" /* test / test / testpass */, -1);
            assertThat(smtpTransport.getLastServerResponse()).isEqualToNormalizingWhitespace(AuthCommand.AUTH_SUCCEDED);
        }
    }

    @Test
    public void authLogin() throws MessagingException, UserException {
        Session smtpSession = greenMail.getSmtp().createSession();
        try (SMTPTransport smtpTransport = (SMTPTransport) smtpSession.getTransport()) {
            smtpTransport.connect();
            assertThat(smtpTransport.isConnected()).isTrue();

            // Should fail, as user does not exist
            smtpTransport.issueCommand("AUTH LOGIN", 334);
            assertThat(smtpTransport.getLastServerResponse()).isEqualToNormalizingWhitespace("334 VXNlcm5hbWU6" /* Username: */);
            smtpTransport.issueCommand(SaslTestUtil.base64("test"), -1);
            assertThat(smtpTransport.getLastServerResponse()).isEqualToNormalizingWhitespace("334 UGFzc3dvcmQ6" /* Password: */);
            smtpTransport.issueCommand(SaslTestUtil.base64("testpass"), -1);
            assertThat(smtpTransport.getLastServerResponse()).isEqualToNormalizingWhitespace(AuthCommand.AUTH_CREDENTIALS_INVALID);

            // Try again but create user
            greenMail.getUserManager().createUser("test@localhost", "test", "testpass");
            smtpTransport.issueCommand("AUTH LOGIN", 334);
            assertThat(smtpTransport.getLastServerResponse()).isEqualToNormalizingWhitespace("334 VXNlcm5hbWU6" /* Username: */);
            smtpTransport.issueCommand(SaslTestUtil.base64("test"), -1);
            assertThat(smtpTransport.getLastServerResponse()).isEqualToNormalizingWhitespace("334 UGFzc3dvcmQ6" /* Password: */);
            smtpTransport.issueCommand(SaslTestUtil.base64("testpass"), -1);
            assertThat(smtpTransport.getLastServerResponse()).isEqualToNormalizingWhitespace(AuthCommand.AUTH_SUCCEDED);
        }
    }

    @Test
    public void authRejectsMalformedSaslResponseWithoutClosingConnection() throws MessagingException {
        Session smtpSession = greenMail.getSmtp().createSession();
        try (SMTPTransport smtpTransport = (SMTPTransport) smtpSession.getTransport()) {
            smtpTransport.connect();
            assertThat(smtpTransport.isConnected()).isTrue();

            // Undecodable base64: answer 501 5.5.2 (RFC 4954 §4) and keep the connection open.
            smtpTransport.issueCommand("AUTH PLAIN !!!not-base64!!!", -1);
            assertThat(smtpTransport.getLastServerResponse()).isEqualToNormalizingWhitespace(AuthCommand.AUTH_SYNTAX_ERROR);
            smtpTransport.issueCommand("NOOP", -1);
            assertThat(smtpTransport.getLastServerResponse()).isEqualToNormalizingWhitespace("250 Is that all?");

            // A decoded PLAIN message carrying CR/LF is rejected by the SASL parser with 535.
            smtpTransport.issueCommand("AUTH PLAIN " + SaslTestUtil.plain("", "crlf\r\nuser", "pwd"), -1);
            assertThat(smtpTransport.getLastServerResponse()).isEqualToNormalizingWhitespace(AuthCommand.AUTH_CREDENTIALS_INVALID);
            smtpTransport.issueCommand("NOOP", -1);
            assertThat(smtpTransport.getLastServerResponse()).isEqualToNormalizingWhitespace("250 Is that all?");

            // Undecodable base64 in XOAUTH2: answer 501 5.5.2 and keep the connection open.
            smtpTransport.issueCommand("AUTH XOAUTH2 !!!not-base64!!!", -1);
            assertThat(smtpTransport.getLastServerResponse()).isEqualToNormalizingWhitespace(AuthCommand.AUTH_SYNTAX_ERROR);
            smtpTransport.issueCommand("NOOP", -1);
            assertThat(smtpTransport.getLastServerResponse()).isEqualToNormalizingWhitespace("250 Is that all?");

            // XOAUTH2 initial response without the required parts: 334 JSON error challenge,
            // then client empty line -> 535, keeping the connection open.
            smtpTransport.issueCommand("AUTH XOAUTH2 " + SaslTestUtil.base64("user=x"), 334);
            assertThat(smtpTransport.getLastServerResponse()).isEqualToNormalizingWhitespace(AuthCommand.XOAUTH2_ERROR_CHALLENGE);
            smtpTransport.issueCommand("", -1);
            assertThat(smtpTransport.getLastServerResponse()).isEqualToNormalizingWhitespace(AuthCommand.AUTH_CREDENTIALS_INVALID);
            smtpTransport.issueCommand("NOOP", -1);
            assertThat(smtpTransport.getLastServerResponse()).isEqualToNormalizingWhitespace("250 Is that all?");

            // LOGIN exchange with an undecodable base64 user name/password: same reply.
            smtpTransport.issueCommand("AUTH LOGIN", 334);
            assertThat(smtpTransport.getLastServerResponse()).isEqualToNormalizingWhitespace("334 VXNlcm5hbWU6" /* Username: */);
            smtpTransport.issueCommand("!!!baduser!!!", -1);
            assertThat(smtpTransport.getLastServerResponse()).isEqualToNormalizingWhitespace(AuthCommand.AUTH_SYNTAX_ERROR);
            smtpTransport.issueCommand("NOOP", -1);
            assertThat(smtpTransport.getLastServerResponse()).isEqualToNormalizingWhitespace("250 Is that all?");

            smtpTransport.issueCommand("AUTH LOGIN", 334);
            assertThat(smtpTransport.getLastServerResponse()).isEqualToNormalizingWhitespace("334 VXNlcm5hbWU6" /* Username: */);
            smtpTransport.issueCommand(SaslTestUtil.base64("test"), -1);
            assertThat(smtpTransport.getLastServerResponse()).isEqualToNormalizingWhitespace("334 UGFzc3dvcmQ6" /* Password: */);
            smtpTransport.issueCommand("!!!badpass!!!", -1);
            assertThat(smtpTransport.getLastServerResponse()).isEqualToNormalizingWhitespace(AuthCommand.AUTH_SYNTAX_ERROR);
            smtpTransport.issueCommand("NOOP", -1);
            assertThat(smtpTransport.getLastServerResponse()).isEqualToNormalizingWhitespace("250 Is that all?");

            // Undecodable AUTH LOGIN initial username: answer 501 before prompting for a password.
            smtpTransport.issueCommand("AUTH LOGIN !!!not-base64!!!", -1);
            assertThat(smtpTransport.getLastServerResponse()).isEqualToNormalizingWhitespace(AuthCommand.AUTH_SYNTAX_ERROR);
            smtpTransport.issueCommand("NOOP", -1);
            assertThat(smtpTransport.getLastServerResponse()).isEqualToNormalizingWhitespace("250 Is that all?");
        }
    }

    @Test
    public void authenticationStatePersistsAcrossRsetAndMultipleTransactions() throws Exception {
        greenMail.getUserManager().createUser("authuser@localhost", "authlogin", "authpass");
        List<AuthenticationState> capturedAuthStates = new ArrayList<>();
        greenMail.getUserManager().setMessageDeliveryHandler((msg, mailAddress) -> {
            capturedAuthStates.add(msg.getAuthenticationState());
            return greenMail.getUserManager().getUser("authlogin");
        });

        String authPlainPayload = SaslTestUtil.plain("", "authlogin", "authpass");

        try (SmtpTestClient client = SmtpTestClient.connect(greenMail.getSmtp())) {
            assertThat(client.readGreeting()).startsWith("220 ");

            client.ehlo("client.example");

            assertThat(client.command("AUTH PLAIN " + authPlainPayload)).isEqualTo(AuthCommand.AUTH_SUCCEDED);

            // RSET must clear only the mail transaction, not the session authentication state.
            assertThat(client.command("RSET")).isEqualTo("250 OK");

            // First message after RSET.
            assertThat(client.command("MAIL FROM:<sender@localhost>")).isEqualTo("250 OK");
            assertThat(client.command("RCPT TO:<authuser@localhost>")).isEqualTo("250 OK");
            assertThat(client.command("DATA")).startsWith("354 ");
            assertThat(client.sendData("Subject: first\r\n\r\nbody 1")).isEqualTo("250 OK");

            // Second message on the same connection after DATA completes.
            assertThat(client.command("MAIL FROM:<sender@localhost>")).isEqualTo("250 OK");
            assertThat(client.command("RCPT TO:<authuser@localhost>")).isEqualTo("250 OK");
            assertThat(client.command("DATA")).startsWith("354 ");
            assertThat(client.sendData("Subject: second\r\n\r\nbody 2")).isEqualTo("250 OK");

            assertThat(client.command("AUTH PLAIN " + authPlainPayload)).isEqualTo(AuthCommand.AUTH_ALREADY_AUTHENTICATED);

            client.quit();
        }

        assertThat(greenMail.waitForIncomingEmail(2)).isTrue();
        assertThat(capturedAuthStates).hasSize(2);
        for (AuthenticationState authState : capturedAuthStates) {
            assertThat(authState).isInstanceOf(UsernameAuthentication.class);
            assertThat(((UsernameAuthentication) authState).getUsername()).isEqualTo("authlogin");
        }
    }

    @Test
    public void failedAuthDoesNotLeakAuthenticationState() throws Exception {
        greenMail.getUserManager().createUser("authuser@localhost", "authlogin", "authpass");
        List<AuthenticationState> capturedAuthStates = new ArrayList<>();
        greenMail.getUserManager().setMessageDeliveryHandler((msg, mailAddress) -> {
            capturedAuthStates.add(msg.getAuthenticationState());
            return greenMail.getUserManager().getUser("authlogin");
        });

        String badPlain = SaslTestUtil.plain("", "authlogin", "wrongpass");
        String badXoauth2 = SaslTestUtil.xoauth2("authlogin", "wrongtoken");
        String goodPlain = SaslTestUtil.plain("", "authlogin", "authpass");

        try (SmtpTestClient client = SmtpTestClient.connect(greenMail.getSmtp())) {
            assertThat(client.readGreeting()).startsWith("220 ");

            client.ehlo("client.example");

            // Failed PLAIN
            assertThat(client.command("AUTH PLAIN " + badPlain)).isEqualTo(AuthCommand.AUTH_CREDENTIALS_INVALID);

            // Failed LOGIN
            assertThat(client.command("AUTH LOGIN")).isEqualTo("334 VXNlcm5hbWU6");
            assertThat(client.command(SaslTestUtil.base64("authlogin"))).isEqualTo("334 UGFzc3dvcmQ6");
            assertThat(client.command(SaslTestUtil.base64("wrongpass"))).isEqualTo(AuthCommand.AUTH_CREDENTIALS_INVALID);

            // Failed XOAUTH2 (334 JSON error challenge -> empty line -> 535)
            assertThat(client.command("AUTH XOAUTH2 " + badXoauth2)).isEqualTo(AuthCommand.XOAUTH2_ERROR_CHALLENGE);
            assertThat(client.command("")).isEqualTo(AuthCommand.AUTH_CREDENTIALS_INVALID);

            // Sending without succeeding AUTH must deliver with null AuthenticationState.
            assertThat(client.command("MAIL FROM:<sender@localhost>")).isEqualTo("250 OK");
            assertThat(client.command("RCPT TO:<authuser@localhost>")).isEqualTo("250 OK");
            assertThat(client.command("DATA")).startsWith("354 ");
            assertThat(client.sendData("Subject: unauthenticated\r\n\r\nbody")).isEqualTo("250 OK");

            // Subsequent valid AUTH succeeds and attaches AuthenticationState.
            assertThat(client.command("AUTH PLAIN " + goodPlain)).isEqualTo(AuthCommand.AUTH_SUCCEDED);

            assertThat(client.command("MAIL FROM:<sender@localhost>")).isEqualTo("250 OK");
            assertThat(client.command("RCPT TO:<authuser@localhost>")).isEqualTo("250 OK");
            assertThat(client.command("DATA")).startsWith("354 ");
            assertThat(client.sendData("Subject: authenticated\r\n\r\nbody")).isEqualTo("250 OK");

            client.quit();
        }

        assertThat(greenMail.waitForIncomingEmail(2)).isTrue();
        assertThat(capturedAuthStates).hasSize(2);
        assertThat(capturedAuthStates.get(0)).isNull();
        assertThat(capturedAuthStates.get(1)).isInstanceOf(UsernameAuthentication.class);
        assertThat(((UsernameAuthentication) capturedAuthStates.get(1)).getUsername()).isEqualTo("authlogin");
    }

    @Test
    public void startTlsClearsAuthenticationState() throws Exception {
        greenMail.getUserManager().createUser("user1@localhost", "user1", "pass1");
        greenMail.getUserManager().createUser("user2@localhost", "user2", "pass2");
        List<AuthenticationState> capturedAuthStates = new ArrayList<>();
        greenMail.getUserManager().setMessageDeliveryHandler((msg, mailAddress) -> {
            capturedAuthStates.add(msg.getAuthenticationState());
            return greenMail.getUserManager().getUser("user1");
        });

        String user1Plain = SaslTestUtil.plain("", "user1", "pass1");
        String user2Plain = SaslTestUtil.plain("", "user2", "pass2");

        try (SmtpTestClient client = SmtpTestClient.connect(greenMail.getSmtp())) {
            assertThat(client.readGreeting()).startsWith("220 ");

            client.ehlo("client.example");

            assertThat(client.command("AUTH PLAIN " + user1Plain)).isEqualTo(AuthCommand.AUTH_SUCCEDED);

            assertThat(client.command("STARTTLS")).startsWith("220 ");
            client.upgradeToTls();

            client.ehlo("tls.example");

            // Message sent over TLS before re-authenticating must have null AuthenticationState.
            assertThat(client.command("MAIL FROM:<sender@localhost>")).isEqualTo("250 OK");
            assertThat(client.command("RCPT TO:<user1@localhost>")).isEqualTo("250 OK");
            assertThat(client.command("DATA")).startsWith("354 ");
            assertThat(client.sendData("Subject: post-starttls unauth\r\n\r\nbody")).isEqualTo("250 OK");

            // Re-authenticating over TLS must succeed and replace the authentication state.
            assertThat(client.command("AUTH PLAIN " + user2Plain)).isEqualTo(AuthCommand.AUTH_SUCCEDED);

            assertThat(client.command("MAIL FROM:<sender@localhost>")).isEqualTo("250 OK");
            assertThat(client.command("RCPT TO:<user1@localhost>")).isEqualTo("250 OK");
            assertThat(client.command("DATA")).startsWith("354 ");
            assertThat(client.sendData("Subject: post-starttls auth\r\n\r\nbody")).isEqualTo("250 OK");

            client.quit();
        }

        assertThat(greenMail.waitForIncomingEmail(2)).isTrue();
        assertThat(capturedAuthStates).hasSize(2);
        assertThat(capturedAuthStates.get(0)).isNull();
        assertThat(capturedAuthStates.get(1)).isInstanceOf(UsernameAuthentication.class);
        assertThat(((UsernameAuthentication) capturedAuthStates.get(1)).getUsername()).isEqualTo("user2");
    }

    @Test
    public void authRejectedDuringMailTransaction() throws Exception {
        greenMail.getUserManager().createUser("authuser@localhost", "authlogin", "authpass");
        String authPlainPayload = SaslTestUtil.plain("", "authlogin", "authpass");

        try (SmtpTestClient client = SmtpTestClient.connect(greenMail.getSmtp())) {
            assertThat(client.readGreeting()).startsWith("220 ");

            client.ehlo("client.example");

            assertThat(client.command("MAIL FROM:<sender@localhost>")).isEqualTo("250 OK");

            // RFC 4954 §4: AUTH is not permitted during a mail transaction.
            assertThat(client.command("AUTH PLAIN " + authPlainPayload)).startsWith("503 ");

            // Rejected AUTH must not disrupt the active mail transaction.
            assertThat(client.command("RCPT TO:<authuser@localhost>")).isEqualTo("250 OK");
            assertThat(client.command("DATA")).startsWith("354 ");
            assertThat(client.sendData("Subject: after rejected auth\r\n\r\nbody")).isEqualTo("250 OK");

            // Once the transaction finishes, AUTH is permitted again.
            assertThat(client.command("AUTH PLAIN " + authPlainPayload)).isEqualTo(AuthCommand.AUTH_SUCCEDED);

            client.quit();
        }

        assertThat(greenMail.waitForIncomingEmail(1)).isTrue();
        assertThat(greenMail.getReceivedMessages()).hasSize(1);
    }

    @Test
    public void authContinuationCanceledWithAsteriskReturns501AndKeepsSessionSynced() throws Exception {
        greenMail.getUserManager().createUser("authuser@localhost", "authlogin", "authpass");
        String goodPlain = SaslTestUtil.plain("", "authlogin", "authpass");

        try (SmtpTestClient client = SmtpTestClient.connect(greenMail.getSmtp())) {
            assertThat(client.readGreeting()).startsWith("220 ");

            client.ehlo("client.example");

            // Cancel AUTH PLAIN continuation with "*"
            assertThat(client.command("AUTH PLAIN")).isEqualTo(AuthCommand.SMTP_SERVER_CONTINUATION);
            assertThat(client.command("*")).isEqualTo(AuthCommand.AUTH_CANCELED);
            assertThat(client.command("NOOP")).isEqualTo("250 Is that all?");

            // Cancel AUTH LOGIN at username prompt with "*" (must NOT emit password prompt)
            assertThat(client.command("AUTH LOGIN")).isEqualTo("334 VXNlcm5hbWU6");
            assertThat(client.command("*")).isEqualTo(AuthCommand.AUTH_CANCELED);
            assertThat(client.command("NOOP")).isEqualTo("250 Is that all?");

            // Cancel AUTH LOGIN at password prompt with "*"
            assertThat(client.command("AUTH LOGIN")).isEqualTo("334 VXNlcm5hbWU6");
            assertThat(client.command(SaslTestUtil.base64("authlogin"))).isEqualTo("334 UGFzc3dvcmQ6");
            assertThat(client.command("*")).isEqualTo(AuthCommand.AUTH_CANCELED);
            assertThat(client.command("NOOP")).isEqualTo("250 Is that all?");

            // Session remains unauthenticated and subsequent valid AUTH succeeds
            assertThat(client.command("AUTH PLAIN " + goodPlain)).isEqualTo(AuthCommand.AUTH_SUCCEDED);
            assertThat(client.quit()).startsWith("221 ");
        }
    }

    @Test
    public void authContinuationHandlesClientEofCleanly() throws Exception {
        // Test EOF during AUTH PLAIN continuation, AUTH LOGIN username prompt, and AUTH LOGIN password prompt.
        assertAuthContinuationEofClosesCleanly(
            "AUTH PLAIN",
            AuthCommand.SMTP_SERVER_CONTINUATION,
            null
        );
        assertAuthContinuationEofClosesCleanly(
            "AUTH LOGIN",
            "334 VXNlcm5hbWU6",
            null
        );
        assertAuthContinuationEofClosesCleanly(
            "AUTH LOGIN",
            "334 VXNlcm5hbWU6",
            SaslTestUtil.base64("authlogin")
        );
    }

    private void assertAuthContinuationEofClosesCleanly(String authCommand,
                                                        String expectedFirstChallenge,
                                                        String optionalFirstResponse) throws Exception {
        SingleConnectionServerHarness.run(
            accepted -> new SmtpHandler(
                new SmtpCommandRegistry(),
                greenMail.getManagers().getSmtpManager(),
                accepted,
                greenMail.getSmtp().getServerSetup()
            ),
            (host, p) -> {
                try (SmtpTestClient client = SmtpTestClient.connect(host, p)) {
                    assertThat(client.readGreeting()).startsWith("220 ");

                    client.ehlo("client.example");

                    assertThat(client.command(authCommand)).isEqualTo(expectedFirstChallenge);

                    if (optionalFirstResponse != null) {
                        assertThat(client.command(optionalFirstResponse)).isEqualTo("334 UGFzc3dvcmQ6");
                    }
                    // Close client socket without sending continuation response (EOF).
                }
            }
        );
    }

    @Test
    public void authSyntaxErrorsDoNotEchoClientInputOrInjectResponseLines() throws Exception {
        try (SmtpTestClient client = SmtpTestClient.connect(greenMail.getSmtp())) {
            assertThat(client.readGreeting()).startsWith("220 ");

            client.ehlo("client.example");

            // Missing mechanism -> 501 (RFC 4954 §4)
            String missingMechReply = client.command("AUTH");
            assertThat(missingMechReply).startsWith(AuthCommand.AUTH_SYNTAX_ERROR);
            assertThat(client.command("NOOP")).isEqualTo("250 Is that all?");

            // Unsupported mechanism carrying bare LF/CR -> 504 (RFC 4954 §4) without forging a second line
            String unsupportedMechReply = client.command("AUTH UNKNOWN\n235-Forged");
            assertThat(unsupportedMechReply)
                .startsWith(AuthCommand.AUTH_UNRECOGNIZED_MECHANISM)
                .doesNotContain("UNKNOWN")
                .doesNotContain("Forged");
            assertThat(client.command("NOOP")).isEqualTo("250 Is that all?");

            // AUTH PLAIN with trailing extra tokens -> 501 (must not silently ignore trailing args)
            String goodPlain = SaslTestUtil.plain("", "user", "pass");
            assertThat(client.command("AUTH PLAIN " + goodPlain + " extra")).startsWith(AuthCommand.AUTH_SYNTAX_ERROR);
            assertThat(client.command("NOOP")).isEqualTo("250 Is that all?");

            // Malformed AUTH LOGIN must not echo supplied credentials or inject reply lines
            String loginReply = client.command("AUTH LOGIN secretUser secretPass\n235 2.7.0 Forged");
            assertThat(loginReply)
                .startsWith(AuthCommand.AUTH_SYNTAX_ERROR)
                .doesNotContain("secretUser")
                .doesNotContain("secretPass")
                .doesNotContain("Forged");
            assertThat(client.command("NOOP")).isEqualTo("250 Is that all?");

            // Malformed AUTH XOAUTH2 must not echo supplied token or inject reply lines
            String xoauthReply = client.command("AUTH XOAUTH2 secretBearerToken extra\n235 2.7.0 Forged");
            assertThat(xoauthReply)
                .startsWith(AuthCommand.AUTH_SYNTAX_ERROR)
                .doesNotContain("secretBearerToken")
                .doesNotContain("Forged");
            assertThat(client.command("NOOP")).isEqualTo("250 Is that all?");

            assertThat(client.quit()).startsWith("221 ");
        }
    }

    @Test
    public void authLoginSupportsInitialResponseAndXoauth2SupportsContinuation() throws Exception {
        greenMail.getUserManager().createUser("authuser@localhost", "authlogin", "authpass");

        String userB64 = SaslTestUtil.base64("authlogin");
        String passB64 = SaslTestUtil.base64("authpass");
        String xoauthB64 = SaslTestUtil.xoauth2("authlogin", "authpass");

        // AUTH LOGIN with initial-response carrying base64 username (RFC 4954 §4)
        try (SmtpTestClient client = SmtpTestClient.connect(greenMail.getSmtp())) {
            assertThat(client.readGreeting()).startsWith("220 ");
            client.ehlo("client.example");

            // Cancel at password prompt after initial-response
            assertThat(client.command("AUTH LOGIN " + userB64)).isEqualTo("334 UGFzc3dvcmQ6");
            assertThat(client.command("*")).isEqualTo(AuthCommand.AUTH_CANCELED);

            // Succeed with initial-response
            assertThat(client.command("AUTH LOGIN " + userB64)).isEqualTo("334 UGFzc3dvcmQ6");
            assertThat(client.command(passB64)).isEqualTo(AuthCommand.AUTH_SUCCEDED);

            assertThat(client.quit()).startsWith("221 ");
        }

        // AUTH XOAUTH2 without initial-response (continuation via 334)
        try (SmtpTestClient client = SmtpTestClient.connect(greenMail.getSmtp())) {
            assertThat(client.readGreeting()).startsWith("220 ");
            client.ehlo("client.example");

            // Cancel continuation with "*"
            assertThat(client.command("AUTH XOAUTH2")).isEqualTo(AuthCommand.SMTP_SERVER_CONTINUATION);
            assertThat(client.command("*")).isEqualTo(AuthCommand.AUTH_CANCELED);

            // Succeed via continuation
            assertThat(client.command("AUTH XOAUTH2")).isEqualTo(AuthCommand.SMTP_SERVER_CONTINUATION);
            assertThat(client.command(xoauthB64)).isEqualTo(AuthCommand.AUTH_SUCCEDED);

            assertThat(client.quit()).startsWith("221 ");
        }
    }

    @Test
    public void authContinuationEnforcesLineLengthLimit() throws Exception {
        String oversized = "A".repeat(SmtpHandler.LINE_LENGHT_LIMIT + 100);

        try (SmtpTestClient client = SmtpTestClient.connect(greenMail.getSmtp())) {
            assertThat(client.readGreeting()).startsWith("220 ");
            client.ehlo("client.example");

            // Oversized AUTH PLAIN continuation
            assertThat(client.command("AUTH PLAIN")).isEqualTo(AuthCommand.SMTP_SERVER_CONTINUATION);
            assertThat(client.command(oversized)).isEqualTo(AuthCommand.AUTH_EXCHANGE_LINE_TOO_LONG);
            assertThat(client.command("NOOP")).isEqualTo("250 Is that all?");

            // Oversized AUTH LOGIN continuation
            assertThat(client.command("AUTH LOGIN")).isEqualTo("334 VXNlcm5hbWU6");
            assertThat(client.command(oversized)).isEqualTo(AuthCommand.AUTH_EXCHANGE_LINE_TOO_LONG);
            assertThat(client.command("NOOP")).isEqualTo("250 Is that all?");

            // Oversized AUTH XOAUTH2 continuation
            assertThat(client.command("AUTH XOAUTH2")).isEqualTo(AuthCommand.SMTP_SERVER_CONTINUATION);
            assertThat(client.command(oversized)).isEqualTo(AuthCommand.AUTH_EXCHANGE_LINE_TOO_LONG);
            assertThat(client.command("NOOP")).isEqualTo("250 Is that all?");

            assertThat(client.quit()).startsWith("221 ");
        }
    }

    @Test
    public void authPlainValidatesAuthzidAndSupportsEmptyPassword() throws Exception {
        greenMail.getUserManager().createUser("authuser@localhost", "authlogin", "authpass");
        greenMail.getUserManager().createUser("nopass@localhost", "nopass", "");

        String mismatchedAuthzid = SaslTestUtil.plain("someoneelse@localhost", "authlogin", "authpass");
        String emailAuthzid = SaslTestUtil.plain("authuser@localhost", "authlogin", "authpass");
        String emptyPass = SaslTestUtil.plain("", "nopass", "");

        try (SmtpTestClient client = SmtpTestClient.connect(greenMail.getSmtp())) {
            assertThat(client.readGreeting()).startsWith("220 ");
            client.ehlo("client.example");

            // Impersonating another user via authzid must fail with 535 (RFC 4616 §2)
            assertThat(client.command("AUTH PLAIN " + mismatchedAuthzid)).isEqualTo(AuthCommand.AUTH_CREDENTIALS_INVALID);

            // Matching authzid (user's email for their login) succeeds
            assertThat(client.command("AUTH PLAIN " + emailAuthzid)).isEqualTo(AuthCommand.AUTH_SUCCEDED);

            assertThat(client.quit()).startsWith("221 ");
        }

        // Empty password in AUTH PLAIN succeeds for user with empty password
        try (SmtpTestClient client = SmtpTestClient.connect(greenMail.getSmtp())) {
            assertThat(client.readGreeting()).startsWith("220 ");
            client.ehlo("client.example");

            assertThat(client.command("AUTH PLAIN " + emptyPass)).isEqualTo(AuthCommand.AUTH_SUCCEDED);

            assertThat(client.quit()).startsWith("221 ");
        }
    }

    @Test
    public void authRejectsTrailingSpacesAndInvalidLoginCredentials() throws Exception {
        greenMail.getUserManager().setAuthRequired(false);

        String goodPlain = SaslTestUtil.plain("", "user", "pass");
        String userB64 = SaslTestUtil.base64("user");
        String passB64 = SaslTestUtil.base64("pass");
        String crlfUserB64 = SaslTestUtil.base64("bad\r\nuser");
        String crlfPassB64 = SaslTestUtil.base64("bad\npass");
        String xoauthB64 = SaslTestUtil.xoauth2("user", "tok");

        try (SmtpTestClient client = SmtpTestClient.connect(greenMail.getSmtp())) {
            assertThat(client.readGreeting()).startsWith("220 ");
            client.ehlo("client.example");

            // Trailing spaces or extra arguments (even with unknown mechanism) must be rejected with 501 (RFC 4954 §4)
            for (String invalidShapeCmd : new String[]{
                "AUTH ",
                "AUTH PLAIN ",
                "AUTH LOGIN ",
                "AUTH XOAUTH2 ",
                "AUTH UNKNOWN ",
                "AUTH UNKNOWN extra1 extra2",
                "AUTH OAUTHBEARER ",
                "AUTH PLAIN " + goodPlain + " ",
                "AUTH LOGIN " + userB64 + " ",
                "AUTH XOAUTH2 " + xoauthB64 + " ",
                "AUTH OAUTHBEARER " + xoauthB64 + " "
            }) {
                assertThat(client.command(invalidShapeCmd)).startsWith(AuthCommand.AUTH_SYNTAX_ERROR);
            }

            // AUTH LOGIN with empty username ("=" initial-response) must fail even with authRequired=false
            assertThat(client.command("AUTH LOGIN =")).isEqualTo("334 UGFzc3dvcmQ6");
            assertThat(client.command(passB64)).isEqualTo(AuthCommand.AUTH_CREDENTIALS_INVALID);

            // Whitespace-only usernames must fail across all mechanisms even with authRequired=false
            String blankPlain = SaslTestUtil.plain("", "   ", "pass");
            String blankUserB64 = SaslTestUtil.base64("   ");
            String blankXoauth = SaslTestUtil.xoauth2("   ", "tok");
            String blankOAuthBearer = SaslTestUtil.oauthBearer("   ", "tok");

            assertThat(client.command("AUTH PLAIN " + blankPlain)).isEqualTo(AuthCommand.AUTH_CREDENTIALS_INVALID);

            assertThat(client.command("AUTH LOGIN " + blankUserB64)).isEqualTo("334 UGFzc3dvcmQ6");
            assertThat(client.command(passB64)).isEqualTo(AuthCommand.AUTH_CREDENTIALS_INVALID);

            assertThat(client.command("AUTH XOAUTH2 " + blankXoauth)).isEqualTo(AuthCommand.XOAUTH2_ERROR_CHALLENGE);
            assertThat(client.command("")).isEqualTo(AuthCommand.AUTH_CREDENTIALS_INVALID);

            assertThat(client.command("AUTH OAUTHBEARER " + blankOAuthBearer)).isEqualTo(AuthCommand.OAUTHBEARER_ERROR_CHALLENGE);
            assertThat(client.command("AQ==")).isEqualTo(AuthCommand.AUTH_CREDENTIALS_INVALID);

            // AUTH LOGIN with CR/LF in decoded username or password must fail with 535
            assertThat(client.command("AUTH LOGIN " + crlfUserB64)).isEqualTo("334 UGFzc3dvcmQ6");
            assertThat(client.command(passB64)).isEqualTo(AuthCommand.AUTH_CREDENTIALS_INVALID);

            assertThat(client.command("AUTH LOGIN " + userB64)).isEqualTo("334 UGFzc3dvcmQ6");
            assertThat(client.command(crlfPassB64)).isEqualTo(AuthCommand.AUTH_CREDENTIALS_INVALID);

            // None of the rejected attempts should have auto-created a user
            assertThat(greenMail.getUserManager().listUser()).isEmpty();

            assertThat(client.quit()).startsWith("221 ");
        }
    }

    @Test
    public void authOAuthBearerSuccessAndRfc7628ErrorChallengeFlow() throws Exception {
        greenMail.getUserManager().createUser("oauth@localhost", "oauth@localhost", "valid-token");
        AtomicReference<AuthenticationState> capturedAuthState = new AtomicReference<>();
        greenMail.getUserManager().setMessageDeliveryHandler((msg, mailAddress) -> {
            capturedAuthState.set(msg.getAuthenticationState());
            return greenMail.getUserManager().getUser("oauth@localhost");
        });

        String validPayload = SaslTestUtil.oauthBearer("oauth@localhost", "localhost", 3025, "valid-token");
        String wrongTokenPayload = SaslTestUtil.oauthBearer("oauth@localhost", "wrong-token");
        String noAuthzidPayload = SaslTestUtil.base64("n,,\u0001auth=Bearer valid-token\u0001\u0001");
        String dummyDiscovery = SaslTestUtil.base64("\u0001"); // AQ==

        try (SmtpTestClient client = SmtpTestClient.connect(greenMail.getSmtp())) {
            assertThat(client.readGreeting()).startsWith("220 ");
            List<String> ehloLines = client.ehlo("client.example");
            assertThat(ehloLines).anyMatch(line -> line.contains("AUTH ") && line.contains("OAUTHBEARER"));

            // Invalid base64 -> immediate 501 5.5.2 (RFC 4954 §4)
            assertThat(client.command("AUTH OAUTHBEARER !!!not-base64!!!")).isEqualTo(AuthCommand.AUTH_SYNTAX_ERROR);

            // Failed OAUTHBEARER (wrong token): 334 <base64-json> -> client AQ== -> 535 (RFC 7628 §3.2.2–3.2.3)
            String challenge = client.command("AUTH OAUTHBEARER " + wrongTokenPayload);
            assertThat(challenge).isEqualTo(AuthCommand.OAUTHBEARER_ERROR_CHALLENGE);
            String decodedJson = new String(
                Base64.getDecoder().decode(challenge.substring("334 ".length())), StandardCharsets.UTF_8);
            assertThat(decodedJson).contains("\"status\":\"invalid_token\"");
            assertThat(client.command(dummyDiscovery)).isEqualTo(AuthCommand.AUTH_CREDENTIALS_INVALID);

            // Discovery dummy initial response (AQ==) -> 334 JSON error challenge -> AQ== -> 535
            assertThat(client.command("AUTH OAUTHBEARER " + dummyDiscovery)).isEqualTo(AuthCommand.OAUTHBEARER_ERROR_CHALLENGE);
            assertThat(client.command(dummyDiscovery)).isEqualTo(AuthCommand.AUTH_CREDENTIALS_INVALID);

            // Missing authzid (n,,) -> 334 JSON error challenge -> "*" cancel -> 501
            assertThat(client.command("AUTH OAUTHBEARER " + noAuthzidPayload)).isEqualTo(AuthCommand.OAUTHBEARER_ERROR_CHALLENGE);
            assertThat(client.command("*")).isEqualTo(AuthCommand.AUTH_CANCELED);

            // Invalid base64 in error acknowledgement -> 501 5.5.2
            assertThat(client.command("AUTH OAUTHBEARER " + wrongTokenPayload)).isEqualTo(AuthCommand.OAUTHBEARER_ERROR_CHALLENGE);
            assertThat(client.command("!!!bad-ack!!!")).isEqualTo(AuthCommand.AUTH_SYNTAX_ERROR);

            // XOAUTH2 cancel during error challenge -> 501
            String badXoauth2 = SaslTestUtil.xoauth2("oauth@localhost", "wrong");
            String xoauthChallenge = client.command("AUTH XOAUTH2 " + badXoauth2);
            assertThat(xoauthChallenge).isEqualTo(AuthCommand.XOAUTH2_ERROR_CHALLENGE);
            String xoauthJson = new String(
                Base64.getDecoder().decode(xoauthChallenge.substring("334 ".length())), StandardCharsets.UTF_8);
            assertThat(xoauthJson).contains("\"status\":\"400\"");
            assertThat(client.command("*")).isEqualTo(AuthCommand.AUTH_CANCELED);

            // Continuation cancel with "*"
            assertThat(client.command("AUTH OAUTHBEARER")).isEqualTo(AuthCommand.SMTP_SERVER_CONTINUATION);
            assertThat(client.command("*")).isEqualTo(AuthCommand.AUTH_CANCELED);

            // Successful OAUTHBEARER via continuation and verify AuthenticationState
            assertThat(client.command("AUTH OAUTHBEARER")).isEqualTo(AuthCommand.SMTP_SERVER_CONTINUATION);
            assertThat(client.command(validPayload)).isEqualTo(AuthCommand.AUTH_SUCCEDED);

            assertThat(client.command("MAIL FROM:<sender@localhost>")).isEqualTo("250 OK");
            assertThat(client.command("RCPT TO:<oauth@localhost>")).isEqualTo("250 OK");
            assertThat(client.command("DATA")).startsWith("354 ");
            assertThat(client.sendData("Subject: oauthbearer\r\n\r\nbody")).isEqualTo("250 OK");

            assertThat(client.quit()).startsWith("221 ");
        }

        // Also verify inline initial-response succeeds on a fresh connection
        try (SmtpTestClient client = SmtpTestClient.connect(greenMail.getSmtp())) {
            assertThat(client.readGreeting()).startsWith("220 ");
            client.ehlo("client.example");

            assertThat(client.command("AUTH OAUTHBEARER " + validPayload)).isEqualTo(AuthCommand.AUTH_SUCCEDED);

            assertThat(client.quit()).startsWith("221 ");
        }

        assertThat(greenMail.waitForIncomingEmail(1)).isTrue();
        assertThat(capturedAuthState.get()).isInstanceOf(OAuthBearerAuthenticationState.class);
        OAuthBearerAuthenticationState oauthState = (OAuthBearerAuthenticationState) capturedAuthState.get();
        assertThat(oauthState.getType()).isEqualTo("OAUTHBEARER");
        assertThat(oauthState.getUsername()).isEqualTo("oauth@localhost");
        assertThat(oauthState.getAccessToken()).isEqualTo("valid-token");
        assertThat(oauthState.getHost()).isEqualTo("localhost");
        assertThat(oauthState.getPort()).isEqualTo(3025);
    }
}
