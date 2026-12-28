package com.icegreen.greenmail.smtp;

import com.icegreen.greenmail.junit.GreenMailRule;
import com.icegreen.greenmail.smtp.auth.AuthenticationState;
import com.icegreen.greenmail.smtp.auth.OAuthBearerAuthenticationState;
import com.icegreen.greenmail.smtp.auth.UsernameAuthentication;
import com.icegreen.greenmail.smtp.commands.AuthCommand;
import com.icegreen.greenmail.smtp.commands.SmtpCommandRegistry;
import com.icegreen.greenmail.test.SaslTestUtil;
import com.icegreen.greenmail.test.SmtpTestClient;
import com.icegreen.greenmail.user.UserException;
import com.icegreen.greenmail.util.GreenMail;
import com.icegreen.greenmail.util.ServerSetupTest;
import org.eclipse.angus.mail.smtp.SMTPTransport;
import jakarta.mail.MessagingException;
import jakarta.mail.Session;
import jakarta.mail.URLName;
import jakarta.mail.internet.MailDateFormat;
import jakarta.mail.internet.MimeMessage;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;


public class SMTPCommandTest {

    @Rule
    public final GreenMailRule greenMail = new GreenMailRule(ServerSetupTest.SMTP);

    private int port;
    private String hostAddress;
    private URLName smtpURL;

    @Before
    public void setUp() {
        hostAddress = greenMail.getSmtp().getBindTo();
        port = greenMail.getSmtp().getPort();
        smtpURL = new URLName(hostAddress);
    }

    @Test
    public void mailSenderEmpty() throws IOException, MessagingException {
        Session smtpSession = greenMail.getSmtp().createSession();

        try (SMTPTransport smtpTransport = new SMTPTransport(smtpSession, smtpURL)) {
            Socket smtpSocket = new Socket(hostAddress, port); // Closed by transport
            smtpTransport.connect(smtpSocket);
            assertThat(smtpTransport.isConnected()).isTrue();
            smtpTransport.issueCommand("MAIL FROM: <>", -1);
            assertThat(smtpTransport.getLastServerResponse()).isEqualToNormalizingWhitespace("250 OK");
        }
    }

    @Test
    public void authPlain() throws IOException, MessagingException, UserException {
        {
            Session smtpSession = greenMail.getSmtp().createSession();
            try (SMTPTransport smtpTransport = new SMTPTransport(smtpSession, smtpURL)) {
                Socket smtpSocket = new Socket(hostAddress, port); // Closed by transport
                smtpTransport.connect(smtpSocket);
                assertThat(smtpTransport.isConnected()).isTrue();

                // Should fail, as user does not exist
                smtpTransport.issueCommand("AUTH PLAIN dGVzdAB0ZXN0AHRlc3RwYXNz" /* test / test / testpass */, -1);
                assertThat(smtpTransport.getLastServerResponse()).isEqualToNormalizingWhitespace(AuthCommand.AUTH_CREDENTIALS_INVALID);

                // Try again but create user
                greenMail.getUserManager().createUser("test@localhost", "test", "testpass");
                smtpTransport.issueCommand("AUTH PLAIN dGVzdAB0ZXN0AHRlc3RwYXNz" /* test / test / testpass */, -1);
                assertThat(smtpTransport.getLastServerResponse()).isEqualToNormalizingWhitespace(AuthCommand.AUTH_SUCCEDED);
            }
        }

        // With continuation
        {
            Session smtpSession = greenMail.getSmtp().createSession();
            try (SMTPTransport smtpTransport = new SMTPTransport(smtpSession, smtpURL)) {
                Socket smtpSocket = new Socket(hostAddress, port); // Closed by transport
                smtpTransport.connect(smtpSocket);
                assertThat(smtpTransport.isConnected()).isTrue();

                smtpTransport.issueCommand("AUTH PLAIN", -1);
                assertThat(smtpTransport.getLastServerResponse()).startsWith(AuthCommand.SMTP_SERVER_CONTINUATION);
                smtpTransport.issueCommand("dGVzdAB0ZXN0AHRlc3RwYXNz" /* test / test / testpass */, -1);
                assertThat(smtpTransport.getLastServerResponse()).isEqualToNormalizingWhitespace(AuthCommand.AUTH_SUCCEDED);
            }
        }
    }

    @Test
    public void authLogin() throws IOException, MessagingException, UserException {
        Session smtpSession = greenMail.getSmtp().createSession();
        try (SMTPTransport smtpTransport = new SMTPTransport(smtpSession, smtpURL)) {
            Socket smtpSocket = new Socket(hostAddress, port); // Closed by transport
            smtpTransport.connect(smtpSocket);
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
    public void authRejectsMalformedSaslResponseWithoutClosingConnection() throws IOException, MessagingException {
        Session smtpSession = greenMail.getSmtp().createSession();
        try (SMTPTransport smtpTransport = new SMTPTransport(smtpSession, smtpURL)) {
            Socket smtpSocket = new Socket(hostAddress, port); // Closed by transport
            smtpTransport.connect(smtpSocket);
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
    public void mailSenderAUTHSuffix() throws IOException, MessagingException {
        Session smtpSession = greenMail.getSmtp().createSession();

        try (SMTPTransport smtpTransport = new SMTPTransport(smtpSession, smtpURL)) {
            Socket smtpSocket = new Socket(hostAddress, port); // Closed by transport
            smtpTransport.connect(smtpSocket);
            assertThat(smtpTransport.isConnected()).isTrue();
            smtpTransport.issueCommand("MAIL FROM: <test.test@test.net> AUTH <>", -1);
            assertThat(smtpTransport.getLastServerResponse()).isEqualToNormalizingWhitespace("250 OK");
        }
    }


    @Test
    public void rcptToWithParameter() throws IOException, MessagingException {
        Session smtpSession = greenMail.getSmtp().createSession();

        try (SMTPTransport smtpTransport = new SMTPTransport(smtpSession, smtpURL)) {
            Socket smtpSocket = new Socket(hostAddress, port); // Closed by transport
            smtpTransport.connect(smtpSocket);
            assertThat(smtpTransport.isConnected()).isTrue();
            smtpTransport.issueCommand("MAIL FROM: <test.test@test.net>", -1);
            smtpTransport.issueCommand("RCPT TO: <test@localhost> NOTIFY=SUCCESS,FAILURE", -1);
            assertThat(smtpTransport.getLastServerResponse()).isEqualToNormalizingWhitespace("250 OK");
        }
    }

    @Test
    public void heloReturnsSingleLineAndTrimsHostname() throws Exception {
        try (SmtpTestClient client = SmtpTestClient.connect(greenMail.getSmtp())) {
            assertThat(client.readGreeting()).startsWith("220 ");

            assertThat(client.command("HELO client.example")).startsWith("250 ");
            assertThat(client.command("NOOP")).isEqualTo("250 Is that all?");
            assertThat(client.command("helo   trimmed.example  ")).startsWith("250 ");

            assertThat(client.command("MAIL FROM:<sender@localhost>")).isEqualTo("250 OK");
            assertThat(client.command("RCPT TO:<recipient@localhost>")).isEqualTo("250 OK");
            assertThat(client.command("DATA")).startsWith("354 ");
            assertThat(client.sendData("Subject: helo trim\r\n\r\nbody")).isEqualTo("250 OK");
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
        AtomicReference<AuthenticationState> capturedAuthState = new AtomicReference<>();
        greenMail.getUserManager().setMessageDeliveryHandler((msg, mailAddress) -> {
            capturedAuthState.set(msg.getAuthenticationState());
            return greenMail.getUserManager().getUser("authlogin");
        });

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

            assertThat(client.command("MAIL FROM:<sender@localhost>")).isEqualTo("250 OK");
            assertThat(client.command("RCPT TO:<authuser@localhost>")).isEqualTo("250 OK");
            assertThat(client.command("DATA")).startsWith("354 ");
            assertThat(client.sendData("Subject: after repeat ehlo\r\n\r\nbody")).isEqualTo("250 OK");
            client.quit();
        }

        assertThat(greenMail.waitForIncomingEmail(1)).isTrue();
        assertThat(capturedAuthState.get()).isInstanceOf(UsernameAuthentication.class);
        assertThat(((UsernameAuthentication) capturedAuthState.get()).getUsername()).isEqualTo("authlogin");
        MimeMessage[] messages = greenMail.getReceivedMessages();
        assertThat(messages).hasSize(1);
        assertThat(messages[0].getHeader("Received")[0]).contains("(HELO second.example)");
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
    public void nullReversePathTransactionDeliversWithEmptyReturnPath() throws Exception {
        try (SmtpTestClient client = SmtpTestClient.connect(greenMail.getSmtp())) {
            assertThat(client.readGreeting()).startsWith("220 ");

            client.ehlo("bounce.example");

            assertThat(client.command("MAIL FROM:<>")).isEqualTo("250 OK");
            assertThat(client.command("RCPT TO:<recipient@localhost>")).isEqualTo("250 OK");
            assertThat(client.command("DATA")).startsWith("354 ");
            assertThat(client.sendData("Subject: bounce\r\n\r\nDelivery Status Notification")).isEqualTo("250 OK");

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
            assertThat(client.command("MAIL FROM:<sender@localhost>")).isEqualTo("250 OK");
            assertThat(client.command("RCPT TO:<authuser@localhost>")).isEqualTo("250 OK");
            assertThat(client.command("DATA")).startsWith("354 ");
            assertThat(client.sendData("Subject: after ehlo\r\n\r\nbody")).isEqualTo("250 OK");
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
            assertThat(client.command("MAIL FROM:<sender@localhost>")).isEqualTo("250 OK");
            assertThat(client.command("RCPT TO:<authuser@localhost>")).isEqualTo("250 OK");
            assertThat(client.command("DATA")).startsWith("354 ");
            assertThat(client.sendData("Subject: after starttls ehlo\r\n\r\nbody")).isEqualTo("250 OK");
            client.quit();
        }

        assertThat(greenMail.waitForIncomingEmail(1)).isTrue();
        MimeMessage[] messages = greenMail.getReceivedMessages();
        assertThat(messages).hasSize(1);
        assertThat(messages[0].getHeader("Received")[0]).contains("(HELO tls.example)");
    }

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
        AtomicReference<Throwable> handlerError = new AtomicReference<>();

        try (ServerSocket serverSocket = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            Thread handlerThread = new Thread(() -> {
                try (Socket accepted = serverSocket.accept()) {
                    SmtpHandler handler = new SmtpHandler(
                        new SmtpCommandRegistry(),
                        rejectingManager,
                        accepted,
                        greenMail.getSmtp().getServerSetup()
                    );
                    handler.run();
                } catch (Throwable t) {
                    handlerError.set(t);
                }
            });
            handlerThread.setDaemon(true);
            handlerThread.start();

            try (SmtpTestClient client = SmtpTestClient.connect(
                InetAddress.getLoopbackAddress().getHostAddress(), serverSocket.getLocalPort())) {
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

            handlerThread.join(5000);
            assertThat(handlerThread.isAlive()).isFalse();
        }

        assertThat(handlerError.get()).isNull();
        assertThat(checkDataCalls.get()).isEqualTo(2);
        assertThat(capturedAuthState.get()).isInstanceOf(UsernameAuthentication.class);
        assertThat(((UsernameAuthentication) capturedAuthState.get()).getUsername()).isEqualTo("authlogin");
        MimeMessage[] messages = greenMail.getReceivedMessages();
        assertThat(messages).hasSize(1);
        assertThat(messages[0].getSubject()).isEqualTo("accepted");
        assertThat(messages[0].getHeader("Received")[0]).contains("(HELO policy.example)");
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
        AtomicReference<Throwable> handlerError = new AtomicReference<>();

        try (ServerSocket serverSocket = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            Thread handlerThread = new Thread(() -> {
                try (Socket accepted = serverSocket.accept()) {
                    SmtpHandler handler = new SmtpHandler(
                        new SmtpCommandRegistry(),
                        greenMail.getManagers().getSmtpManager(),
                        accepted,
                        greenMail.getSmtp().getServerSetup()
                    );
                    handler.run();
                } catch (Throwable t) {
                    handlerError.set(t);
                }
            });
            handlerThread.setDaemon(true);
            handlerThread.start();

            try (SmtpTestClient client = SmtpTestClient.connect(
                InetAddress.getLoopbackAddress().getHostAddress(), serverSocket.getLocalPort())) {
                assertThat(client.readGreeting()).startsWith("220 ");

                client.ehlo("client.example");

                assertThat(client.command(authCommand)).isEqualTo(expectedFirstChallenge);

                if (optionalFirstResponse != null) {
                    assertThat(client.command(optionalFirstResponse)).isEqualTo("334 UGFzc3dvcmQ6");
                }
                // Close client socket without sending continuation response (EOF).
            }

            handlerThread.join(5000);
            assertThat(handlerThread.isAlive()).isFalse();
        }

        assertThat(handlerError.get()).isNull();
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
        AtomicReference<Throwable> handlerError = new AtomicReference<>();

        try (ServerSocket serverSocket = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            Thread handlerThread = new Thread(() -> {
                try (Socket accepted = serverSocket.accept()) {
                    SmtpHandler handler = new SmtpHandler(
                        new SmtpCommandRegistry(),
                        greenMail.getManagers().getSmtpManager(),
                        accepted,
                        greenMail.getSmtp().getServerSetup()
                    );
                    handler.run();
                } catch (Throwable t) {
                    handlerError.set(t);
                }
            });
            handlerThread.setDaemon(true);
            handlerThread.start();

            try (SmtpTestClient client = SmtpTestClient.connect(
                InetAddress.getLoopbackAddress().getHostAddress(), serverSocket.getLocalPort())) {
                assertThat(client.readGreeting()).startsWith("220 ");

                // Send a command without CRLF (trailing CR only) and close the connection.
                client.sendRaw("NOOP\r");
                client.shutdownOutput();

                // Server must close without replying to the unterminated command.
                assertThat(client.readLine()).isNull();
            }

            handlerThread.join(5000);
            assertThat(handlerThread.isAlive()).isFalse();
        }

        assertThat(handlerError.get()).isNull();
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
        AtomicReference<Throwable> handlerError = new AtomicReference<>();

        try (ServerSocket serverSocket = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            Thread handlerThread = new Thread(() -> {
                try (Socket accepted = serverSocket.accept()) {
                    SmtpHandler handler = new SmtpHandler(
                        new SmtpCommandRegistry(),
                        greenMail.getManagers().getSmtpManager(),
                        accepted,
                        greenMail.getSmtp().getServerSetup()
                    );
                    handler.run();
                } catch (Throwable t) {
                    handlerError.set(t);
                }
            });
            handlerThread.setDaemon(true);
            handlerThread.start();

            try (SmtpTestClient client = SmtpTestClient.connect(
                InetAddress.getLoopbackAddress().getHostAddress(), serverSocket.getLocalPort())) {
                assertThat(client.readGreeting()).startsWith("220 ");
                assertThat(client.command("HELO eof.example")).startsWith("250 ");
                assertThat(client.command("MAIL FROM:<sender@localhost>")).isEqualTo("250 OK");
                assertThat(client.command("RCPT TO:<recipient@localhost>")).isEqualTo("250 OK");
                assertThat(client.command("DATA")).startsWith("354 ");
                client.sendRaw("Subject: truncated\r\n\r\npartial body");
                // Disconnect without sending <CRLF>.<CRLF>.
            }

            handlerThread.join(5000);
            assertThat(handlerThread.isAlive()).isFalse();
        }

        assertThat(handlerError.get()).isNull();
        assertThat(greenMail.getReceivedMessages()).isEmpty();
    }

    @Test
    public void dataSocketTimeoutSends421AndClosesCleanly() throws Exception {
        AtomicReference<Throwable> handlerError = new AtomicReference<>();

        try (ServerSocket serverSocket = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            Thread handlerThread = new Thread(() -> {
                try (Socket accepted = serverSocket.accept()) {
                    accepted.setSoTimeout(200);
                    SmtpHandler handler = new SmtpHandler(
                        new SmtpCommandRegistry(),
                        greenMail.getManagers().getSmtpManager(),
                        accepted,
                        greenMail.getSmtp().getServerSetup()
                    );
                    handler.run();
                } catch (Throwable t) {
                    handlerError.set(t);
                }
            });
            handlerThread.setDaemon(true);
            handlerThread.start();

            try (SmtpTestClient client = SmtpTestClient.connect(
                InetAddress.getLoopbackAddress().getHostAddress(), serverSocket.getLocalPort())) {
                assertThat(client.readGreeting()).startsWith("220 ");
                assertThat(client.command("HELO timeout.example")).startsWith("250 ");
                assertThat(client.command("MAIL FROM:<sender@localhost>")).isEqualTo("250 OK");
                assertThat(client.command("RCPT TO:<recipient@localhost>")).isEqualTo("250 OK");
                assertThat(client.command("DATA")).startsWith("354 ");
                client.sendRaw("Subject: stalled\r\n");

                // Server must time out cleanly and reply 421.
                assertThat(client.readLine()).startsWith("421 ");
            }

            handlerThread.join(5000);
            assertThat(handlerThread.isAlive()).isFalse();
        }

        assertThat(handlerError.get()).isNull();
        assertThat(greenMail.getReceivedMessages()).isEmpty();
    }

    @Test
    public void dataExceedingMaxSizeReturns552AndKeepsSessionSynced() throws Exception {
        AtomicReference<Throwable> handlerError = new AtomicReference<>();

        try (ServerSocket serverSocket = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            Thread handlerThread = new Thread(() -> {
                try (Socket accepted = serverSocket.accept()) {
                    SmtpHandler handler = new SmtpHandler(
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
                    };
                    handler.run();
                } catch (Throwable t) {
                    handlerError.set(t);
                }
            });
            handlerThread.setDaemon(true);
            handlerThread.start();

            try (SmtpTestClient client = SmtpTestClient.connect(
                InetAddress.getLoopbackAddress().getHostAddress(), serverSocket.getLocalPort())) {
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

            handlerThread.join(5000);
            assertThat(handlerThread.isAlive()).isFalse();
        }

        assertThat(handlerError.get()).isNull();
        MimeMessage[] messages = greenMail.getReceivedMessages();
        assertThat(messages).hasSize(1);
        assertThat(messages[0].getSubject()).isEqualTo("ok");
        assertThat(messages[0].getContent()).isEqualTo("small");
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
            assertThat(client.command("MAIL FROM:<second@localhost>")).isEqualTo("250 OK");
            assertThat(client.command("RCPT TO:<recipient@localhost>")).isEqualTo("250 OK");
            assertThat(client.command("DATA")).startsWith("354 ");
            assertThat(client.sendData("Subject: second tx\r\n\r\nbody 2")).isEqualTo("250 OK");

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
            public String checkSender(SmtpState state, com.icegreen.greenmail.mail.MailAddress sender) {
                int call = checkSenderCalls.incrementAndGet();
                if (call == 1 && sender == null) {
                    return "550 Null sender not allowed";
                }
                return null;
            }
        };

        AtomicReference<Throwable> handlerError = new AtomicReference<>();
        try (ServerSocket serverSocket = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            Thread handlerThread = new Thread(() -> {
                try (Socket accepted = serverSocket.accept()) {
                    SmtpHandler handler = new SmtpHandler(
                        new SmtpCommandRegistry(),
                        checkingManager,
                        accepted,
                        greenMail.getSmtp().getServerSetup()
                    );
                    handler.run();
                } catch (Throwable t) {
                    handlerError.set(t);
                }
            });
            handlerThread.setDaemon(true);
            handlerThread.start();

            try (SmtpTestClient client = SmtpTestClient.connect(
                InetAddress.getLoopbackAddress().getHostAddress(), serverSocket.getLocalPort())) {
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

            handlerThread.join(5000);
            assertThat(handlerThread.isAlive()).isFalse();
        }

        assertThat(handlerError.get()).isNull();
        assertThat(checkSenderCalls.get()).isEqualTo(3);
        assertThat(smtpUtf8Flags).containsExactly(false, true);
    }

    @Test
    public void dataMimeParseFailureReplies451ClearsTransactionAndKeepsSessionSynced() throws Exception {
        AtomicInteger parseAttempts = new AtomicInteger();
        com.icegreen.greenmail.smtp.commands.DataCommand failingOnceData =
            new com.icegreen.greenmail.smtp.commands.DataCommand() {
                @Override
                protected MimeMessage parseMimeMessage(java.io.InputStream messageIs) {
                    if (parseAttempts.incrementAndGet() == 1) {
                        throw new IllegalArgumentException("simulated MIME parse error");
                    }
                    return super.parseMimeMessage(messageIs);
                }
            };

        SmtpCommandRegistry customRegistry = new SmtpCommandRegistry() {
            @Override
            public com.icegreen.greenmail.smtp.commands.SmtpCommand getCommand(String name) {
                if ("DATA".equals(name)) {
                    return failingOnceData;
                }
                return super.getCommand(name);
            }
        };

        AtomicReference<Throwable> handlerError = new AtomicReference<>();
        try (ServerSocket serverSocket = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            Thread handlerThread = new Thread(() -> {
                try (Socket accepted = serverSocket.accept()) {
                    SmtpHandler handler = new SmtpHandler(
                        customRegistry,
                        greenMail.getManagers().getSmtpManager(),
                        accepted,
                        greenMail.getSmtp().getServerSetup()
                    );
                    handler.run();
                } catch (Throwable t) {
                    handlerError.set(t);
                }
            });
            handlerThread.setDaemon(true);
            handlerThread.start();

            try (SmtpTestClient client = SmtpTestClient.connect(
                InetAddress.getLoopbackAddress().getHostAddress(), serverSocket.getLocalPort())) {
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

            handlerThread.join(5000);
            assertThat(handlerThread.isAlive()).isFalse();
        }

        assertThat(handlerError.get()).isNull();
        assertThat(parseAttempts.get()).isEqualTo(2);
        MimeMessage[] messages = greenMail.getReceivedMessages();
        assertThat(messages).hasSize(1);
        assertThat(messages[0].getSubject()).isEqualTo("recovered");
    }

    @Test
    public void handlerClosesCleanlyOnFailedStartTlsHandshakeAndAbruptReset() throws Exception {
        // 1. Failed STARTTLS handshake (non-TLS plaintext sent after 220 Ready to start TLS)
        AtomicReference<Throwable> tlsHandlerError = new AtomicReference<>();
        try (ServerSocket serverSocket = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            Thread handlerThread = new Thread(() -> {
                try (Socket accepted = serverSocket.accept()) {
                    SmtpHandler handler = new SmtpHandler(
                        new SmtpCommandRegistry(),
                        greenMail.getManagers().getSmtpManager(),
                        accepted,
                        greenMail.getSmtp().getServerSetup()
                    );
                    handler.run();
                } catch (Throwable t) {
                    tlsHandlerError.set(t);
                }
            });
            handlerThread.setDaemon(true);
            handlerThread.start();

            try (SmtpTestClient client = SmtpTestClient.connect(
                InetAddress.getLoopbackAddress().getHostAddress(), serverSocket.getLocalPort())) {
                assertThat(client.readGreeting()).startsWith("220 ");
                client.ehlo("badtls.example");
                assertThat(client.command("STARTTLS")).startsWith("220 ");
                // Send invalid non-TLS bytes to trigger SSLException on the server
                client.sendLine("NOT_A_TLS_CLIENT_HELLO");
            }

            handlerThread.join(5000);
            assertThat(handlerThread.isAlive()).isFalse();
        }
        assertThat(tlsHandlerError.get()).isNull();

        // 2. Abrupt TCP reset (SO_LINGER=0) while handler is waiting for commands
        AtomicReference<Throwable> resetHandlerError = new AtomicReference<>();
        try (ServerSocket serverSocket = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            Thread handlerThread = new Thread(() -> {
                try (Socket accepted = serverSocket.accept()) {
                    SmtpHandler handler = new SmtpHandler(
                        new SmtpCommandRegistry(),
                        greenMail.getManagers().getSmtpManager(),
                        accepted,
                        greenMail.getSmtp().getServerSetup()
                    );
                    handler.run();
                } catch (Throwable t) {
                    resetHandlerError.set(t);
                }
            });
            handlerThread.setDaemon(true);
            handlerThread.start();

            try (SmtpTestClient client = SmtpTestClient.connect(
                InetAddress.getLoopbackAddress().getHostAddress(), serverSocket.getLocalPort())) {
                assertThat(client.readGreeting()).startsWith("220 ");
                client.getSocket().setSoLinger(true, 0);
            }

            handlerThread.join(5000);
            assertThat(handlerThread.isAlive()).isFalse();
        }
        assertThat(resetHandlerError.get()).isNull();
    }

    @Test
    public void testGreetingAndReceivedHeaderUseRfcCompliantFormat() throws Exception {
        String expectedServerLiteral = "[" + hostAddress + "]";
        try (SmtpTestClient client = SmtpTestClient.connect(greenMail.getSmtp())) {
            String greeting = client.readGreeting();
            assertThat(greeting)
                .startsWith("220 " + expectedServerLiteral + " GreenMail SMTP Service ")
                .doesNotContain("220 /");

            assertThat(client.command("HELO trace.example")).isEqualTo("250 " + expectedServerLiteral);

            List<String> ehloLines = client.ehlo("trace.example");
            assertThat(ehloLines.get(0)).isEqualTo("250-" + expectedServerLiteral);

            assertThat(client.command("MAIL FROM:<sender@localhost>")).isEqualTo("250 OK");
            assertThat(client.command("RCPT TO:<rcpt@localhost>")).isEqualTo("250 OK");
            assertThat(client.command("DATA")).startsWith("354 ");
            assertThat(client.sendData("Subject: trace header test\r\n\r\nbody")).isEqualTo("250 OK");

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

    @Test
    public void unexpectedRuntimeExceptionInCommandReplies451AndKeepsSessionOpen() throws Exception {
        com.icegreen.greenmail.user.UserManager failingAuthUserManager =
            new com.icegreen.greenmail.user.UserManager(greenMail.getManagers().getImapHostManager()) {
                @Override
                public boolean test(String userId, String password) {
                    throw new IllegalStateException("Failed to create user with userid=" + userId);
                }
            };
        SmtpManager customManager = new SmtpManager(
            greenMail.getManagers().getImapHostManager(),
            failingAuthUserManager
        );

        AtomicReference<Throwable> handlerError = new AtomicReference<>();
        try (ServerSocket serverSocket = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            Thread handlerThread = new Thread(() -> {
                try (Socket accepted = serverSocket.accept()) {
                    SmtpHandler handler = new SmtpHandler(
                        new SmtpCommandRegistry(),
                        customManager,
                        accepted,
                        greenMail.getSmtp().getServerSetup()
                    );
                    handler.run();
                } catch (Throwable t) {
                    handlerError.set(t);
                }
            });
            handlerThread.setDaemon(true);
            handlerThread.start();

            try (SmtpTestClient client = SmtpTestClient.connect(
                InetAddress.getLoopbackAddress().getHostAddress(), serverSocket.getLocalPort())) {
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

            handlerThread.join(5000);
            assertThat(handlerThread.isAlive()).isFalse();
        }

        assertThat(handlerError.get()).isNull();
        MimeMessage[] messages = greenMail.getReceivedMessages();
        assertThat(messages).hasSize(1);
        assertThat(messages[0].getSubject()).isEqualTo("after runtime error");
    }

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
}
