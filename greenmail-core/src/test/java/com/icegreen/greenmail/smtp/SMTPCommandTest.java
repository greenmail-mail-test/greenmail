package com.icegreen.greenmail.smtp;

import com.icegreen.greenmail.junit.GreenMailRule;
import com.icegreen.greenmail.smtp.auth.AuthenticationState;
import com.icegreen.greenmail.smtp.auth.OAuthBearerAuthenticationState;
import com.icegreen.greenmail.smtp.auth.UsernameAuthentication;
import com.icegreen.greenmail.smtp.commands.AuthCommand;
import com.icegreen.greenmail.smtp.commands.SmtpCommandRegistry;
import com.icegreen.greenmail.user.UserException;
import com.icegreen.greenmail.util.DummySSLSocketFactory;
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

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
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
            smtpTransport.issueCommand(Base64.getEncoder().encodeToString("test".getBytes(StandardCharsets.US_ASCII)), -1);
            assertThat(smtpTransport.getLastServerResponse()).isEqualToNormalizingWhitespace("334 UGFzc3dvcmQ6" /* Password: */);
            smtpTransport.issueCommand(Base64.getEncoder().encodeToString("testpass".getBytes(StandardCharsets.US_ASCII)), -1);
            assertThat(smtpTransport.getLastServerResponse()).isEqualToNormalizingWhitespace(AuthCommand.AUTH_CREDENTIALS_INVALID);

            // Try again but create user
            greenMail.getUserManager().createUser("test@localhost", "test", "testpass");
            smtpTransport.issueCommand("AUTH LOGIN", 334);
            assertThat(smtpTransport.getLastServerResponse()).isEqualToNormalizingWhitespace("334 VXNlcm5hbWU6" /* Username: */);
            smtpTransport.issueCommand(Base64.getEncoder().encodeToString("test".getBytes(StandardCharsets.US_ASCII)), -1);
            assertThat(smtpTransport.getLastServerResponse()).isEqualToNormalizingWhitespace("334 UGFzc3dvcmQ6" /* Password: */);
            smtpTransport.issueCommand(Base64.getEncoder().encodeToString("testpass".getBytes(StandardCharsets.US_ASCII)), -1);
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
            smtpTransport.issueCommand("AUTH PLAIN " + Base64.getEncoder().encodeToString(
                "\u0000crlf\r\nuser\u0000pwd".getBytes(StandardCharsets.UTF_8)), -1);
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
            smtpTransport.issueCommand("AUTH XOAUTH2 " + Base64.getEncoder().encodeToString(
                "user=x".getBytes(StandardCharsets.UTF_8)), 334);
            assertThat(smtpTransport.getLastServerResponse()).isEqualToNormalizingWhitespace(AuthCommand.XOAUTH2_ERROR_CHALLENGE);
            smtpTransport.issueCommand("", -1);
            assertThat(smtpTransport.getLastServerResponse()).isEqualToNormalizingWhitespace(AuthCommand.AUTH_CREDENTIALS_INVALID);
            smtpTransport.issueCommand("NOOP", -1);
            assertThat(smtpTransport.getLastServerResponse()).isEqualToNormalizingWhitespace("250 Is that all?");

            // Undecodable base64 in XOAUTH2: 501 5.5.2 (RFC 4954 §4) without error challenge.
            smtpTransport.issueCommand("AUTH XOAUTH2 !!!not-base64!!!", -1);
            assertThat(smtpTransport.getLastServerResponse()).isEqualToNormalizingWhitespace(AuthCommand.AUTH_SYNTAX_ERROR);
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
            smtpTransport.issueCommand(Base64.getEncoder().encodeToString("test".getBytes(StandardCharsets.US_ASCII)), -1);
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
        try (Socket socket = new Socket(hostAddress, port);
             OutputStream out = socket.getOutputStream();
             BufferedReader in = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8))) {
            assertThat(in.readLine()).startsWith("220 ");

            sendLine(out, "HELO client.example");
            assertThat(in.readLine()).startsWith("250 ");

            sendLine(out, "NOOP");
            assertThat(in.readLine()).isEqualTo("250 Is that all?");

            sendLine(out, "helo   trimmed.example  ");
            assertThat(in.readLine()).startsWith("250 ");

            sendLine(out, "MAIL FROM:<sender@localhost>");
            assertThat(in.readLine()).isEqualTo("250 OK");
            sendLine(out, "RCPT TO:<recipient@localhost>");
            assertThat(in.readLine()).isEqualTo("250 OK");
            sendLine(out, "DATA");
            assertThat(in.readLine()).startsWith("354 ");
            sendLine(out, "Subject: helo trim\r\n\r\nbody\r\n.");
            assertThat(in.readLine()).isEqualTo("250 OK");
            sendLine(out, "QUIT");
        }

        assertThat(greenMail.waitForIncomingEmail(1)).isTrue();
        MimeMessage[] messages = greenMail.getReceivedMessages();
        assertThat(messages).hasSize(1);
        assertThat(messages[0].getHeader("Received")[0]).contains("(HELO trimmed.example)");
    }

    @Test
    public void ehloAdvertisesCapabilities() throws IOException {
        try (Socket socket = new Socket(hostAddress, port);
             OutputStream out = socket.getOutputStream();
             BufferedReader in = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8))) {
            assertThat(in.readLine()).startsWith("220 ");

            sendLine(out, "ehlo client.example");
            List<String> lines = readMultiLineResponse(in);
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

            sendLine(out, "QUIT");
        }
    }

    @Test
    public void ehloOmitsStartTlsWhenDisabled() throws IOException {
        GreenMail noStartTlsServer = new GreenMail(ServerSetupTest.SMTP.dynamicPort().startTlsEnabled(false));
        noStartTlsServer.start();
        try (Socket socket = new Socket(noStartTlsServer.getSmtp().getBindTo(), noStartTlsServer.getSmtp().getPort());
             OutputStream out = socket.getOutputStream();
             BufferedReader in = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8))) {
            assertThat(in.readLine()).startsWith("220 ");

            sendLine(out, "EHLO client.example");
            List<String> lines = readMultiLineResponse(in);
            assertThat(lines.subList(1, lines.size())).containsExactly(
                "250-AUTH " + AuthCommand.SUPPORTED_AUTH_MECHANISM,
                "250-SIZE " + SmtpConnection.DEFAULT_MAX_DATA_SIZE,
                "250-8BITMIME",
                "250-DSN",
                "250 SMTPUTF8"
            );

            sendLine(out, "QUIT");
        } finally {
            noStartTlsServer.stop();
        }
    }

    @Test
    public void ehloOmitsStartTlsWhenAlreadySecure() throws IOException {
        GreenMail smtpsServer = new GreenMail(ServerSetupTest.SMTPS.dynamicPort());
        smtpsServer.start();
        try (Socket socket = DummySSLSocketFactory.getDefault().createSocket(
                smtpsServer.getSmtps().getBindTo(), smtpsServer.getSmtps().getPort());
             OutputStream out = socket.getOutputStream();
             BufferedReader in = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8))) {
            assertThat(in.readLine()).startsWith("220 ");

            sendLine(out, "EHLO client.example");
            List<String> lines = readMultiLineResponse(in);
            assertThat(lines.subList(1, lines.size())).containsExactly(
                "250-AUTH " + AuthCommand.SUPPORTED_AUTH_MECHANISM,
                "250-SIZE " + SmtpConnection.DEFAULT_MAX_DATA_SIZE,
                "250-8BITMIME",
                "250-DSN",
                "250 SMTPUTF8"
            );

            sendLine(out, "QUIT");
        } finally {
            smtpsServer.stop();
        }
    }

    @Test
    public void heloAndEhloRejectMissingOrBlankDomainWithoutResettingState() throws Exception {
        try (Socket socket = new Socket(hostAddress, port);
             OutputStream out = socket.getOutputStream();
             BufferedReader in = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8))) {
            assertThat(in.readLine()).startsWith("220 ");

            sendLine(out, "HELO valid.example");
            assertThat(in.readLine()).startsWith("250 ");

            sendLine(out, "MAIL FROM:<sender@localhost>");
            assertThat(in.readLine()).isEqualTo("250 OK");
            sendLine(out, "RCPT TO:<recipient@localhost>");
            assertThat(in.readLine()).isEqualTo("250 OK");

            sendLine(out, "HELO");
            assertThat(in.readLine()).isEqualTo("501 Syntax: HELO hostname");
            sendLine(out, "HELO   ");
            assertThat(in.readLine()).isEqualTo("501 Syntax: HELO hostname");
            sendLine(out, "EHLO");
            assertThat(in.readLine()).isEqualTo("501 Syntax: EHLO hostname");
            sendLine(out, "EHLO   ");
            assertThat(in.readLine()).isEqualTo("501 Syntax: EHLO hostname");

            // Invalid HELO/EHLO must not clear the active transaction or heloName.
            sendLine(out, "DATA");
            assertThat(in.readLine()).startsWith("354 ");
            sendLine(out, "Subject: still valid\r\n\r\nbody\r\n.");
            assertThat(in.readLine()).isEqualTo("250 OK");
            sendLine(out, "QUIT");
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

        String authPlainPayload = Base64.getEncoder().encodeToString(
            "\u0000authlogin\u0000authpass".getBytes(StandardCharsets.UTF_8));

        try (Socket socket = new Socket(hostAddress, port);
             OutputStream out = socket.getOutputStream();
             BufferedReader in = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8))) {
            assertThat(in.readLine()).startsWith("220 ");

            sendLine(out, "EHLO first.example");
            readMultiLineResponse(in);

            sendLine(out, "AUTH PLAIN " + authPlainPayload);
            assertThat(in.readLine()).isEqualTo(AuthCommand.AUTH_SUCCEDED);

            sendLine(out, "MAIL FROM:<sender@localhost>");
            assertThat(in.readLine()).isEqualTo("250 OK");
            sendLine(out, "RCPT TO:<authuser@localhost>");
            assertThat(in.readLine()).isEqualTo("250 OK");

            // Re-issuing EHLO resets the in-progress mail transaction like RSET,
            // while preserving SASL authentication state.
            sendLine(out, "EHLO second.example");
            readMultiLineResponse(in);

            sendLine(out, "DATA");
            assertThat(in.readLine()).isEqualTo("503 MAIL command required");

            sendLine(out, "AUTH PLAIN " + authPlainPayload);
            assertThat(in.readLine()).isEqualTo(AuthCommand.AUTH_ALREADY_AUTHENTICATED);

            sendLine(out, "MAIL FROM:<sender@localhost>");
            assertThat(in.readLine()).isEqualTo("250 OK");
            sendLine(out, "RCPT TO:<authuser@localhost>");
            assertThat(in.readLine()).isEqualTo("250 OK");
            sendLine(out, "DATA");
            assertThat(in.readLine()).startsWith("354 ");
            sendLine(out, "Subject: after repeat ehlo\r\n\r\nbody\r\n.");
            assertThat(in.readLine()).isEqualTo("250 OK");
            sendLine(out, "QUIT");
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

        String authPlainPayload = Base64.getEncoder().encodeToString(
            "\u0000authlogin\u0000authpass".getBytes(StandardCharsets.UTF_8));

        try (Socket socket = new Socket(hostAddress, port);
             OutputStream out = socket.getOutputStream();
             BufferedReader in = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8))) {
            assertThat(in.readLine()).startsWith("220 ");

            sendLine(out, "EHLO client.example");
            readMultiLineResponse(in);

            sendLine(out, "AUTH PLAIN " + authPlainPayload);
            assertThat(in.readLine()).isEqualTo(AuthCommand.AUTH_SUCCEDED);

            // RSET must clear only the mail transaction, not the session authentication state.
            sendLine(out, "RSET");
            assertThat(in.readLine()).isEqualTo("250 OK");

            // First message after RSET.
            sendLine(out, "MAIL FROM:<sender@localhost>");
            assertThat(in.readLine()).isEqualTo("250 OK");
            sendLine(out, "RCPT TO:<authuser@localhost>");
            assertThat(in.readLine()).isEqualTo("250 OK");
            sendLine(out, "DATA");
            assertThat(in.readLine()).startsWith("354 ");
            sendLine(out, "Subject: first\r\n\r\nbody 1\r\n.");
            assertThat(in.readLine()).isEqualTo("250 OK");

            // Second message on the same connection after DATA completes.
            sendLine(out, "MAIL FROM:<sender@localhost>");
            assertThat(in.readLine()).isEqualTo("250 OK");
            sendLine(out, "RCPT TO:<authuser@localhost>");
            assertThat(in.readLine()).isEqualTo("250 OK");
            sendLine(out, "DATA");
            assertThat(in.readLine()).startsWith("354 ");
            sendLine(out, "Subject: second\r\n\r\nbody 2\r\n.");
            assertThat(in.readLine()).isEqualTo("250 OK");

            sendLine(out, "AUTH PLAIN " + authPlainPayload);
            assertThat(in.readLine()).isEqualTo(AuthCommand.AUTH_ALREADY_AUTHENTICATED);

            sendLine(out, "QUIT");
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

        String badPlain = Base64.getEncoder().encodeToString(
            "\u0000authlogin\u0000wrongpass".getBytes(StandardCharsets.UTF_8));
        String badXoauth2 = Base64.getEncoder().encodeToString(
            "user=authlogin\u0001auth=Bearer wrongtoken\u0001\u0001".getBytes(StandardCharsets.UTF_8));
        String goodPlain = Base64.getEncoder().encodeToString(
            "\u0000authlogin\u0000authpass".getBytes(StandardCharsets.UTF_8));

        try (Socket socket = new Socket(hostAddress, port);
             OutputStream out = socket.getOutputStream();
             BufferedReader in = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8))) {
            assertThat(in.readLine()).startsWith("220 ");

            sendLine(out, "EHLO client.example");
            readMultiLineResponse(in);

            // Failed PLAIN
            sendLine(out, "AUTH PLAIN " + badPlain);
            assertThat(in.readLine()).isEqualTo(AuthCommand.AUTH_CREDENTIALS_INVALID);

            // Failed LOGIN
            sendLine(out, "AUTH LOGIN");
            assertThat(in.readLine()).isEqualTo("334 VXNlcm5hbWU6");
            sendLine(out, Base64.getEncoder().encodeToString("authlogin".getBytes(StandardCharsets.UTF_8)));
            assertThat(in.readLine()).isEqualTo("334 UGFzc3dvcmQ6");
            sendLine(out, Base64.getEncoder().encodeToString("wrongpass".getBytes(StandardCharsets.UTF_8)));
            assertThat(in.readLine()).isEqualTo(AuthCommand.AUTH_CREDENTIALS_INVALID);

            // Failed XOAUTH2 (334 JSON error challenge -> empty line -> 535)
            sendLine(out, "AUTH XOAUTH2 " + badXoauth2);
            assertThat(in.readLine()).isEqualTo(AuthCommand.XOAUTH2_ERROR_CHALLENGE);
            sendLine(out, "");
            assertThat(in.readLine()).isEqualTo(AuthCommand.AUTH_CREDENTIALS_INVALID);

            // Sending without succeeding AUTH must deliver with null AuthenticationState.
            sendLine(out, "MAIL FROM:<sender@localhost>");
            assertThat(in.readLine()).isEqualTo("250 OK");
            sendLine(out, "RCPT TO:<authuser@localhost>");
            assertThat(in.readLine()).isEqualTo("250 OK");
            sendLine(out, "DATA");
            assertThat(in.readLine()).startsWith("354 ");
            sendLine(out, "Subject: unauthenticated\r\n\r\nbody\r\n.");
            assertThat(in.readLine()).isEqualTo("250 OK");

            // Subsequent valid AUTH succeeds and attaches AuthenticationState.
            sendLine(out, "AUTH PLAIN " + goodPlain);
            assertThat(in.readLine()).isEqualTo(AuthCommand.AUTH_SUCCEDED);

            sendLine(out, "MAIL FROM:<sender@localhost>");
            assertThat(in.readLine()).isEqualTo("250 OK");
            sendLine(out, "RCPT TO:<authuser@localhost>");
            assertThat(in.readLine()).isEqualTo("250 OK");
            sendLine(out, "DATA");
            assertThat(in.readLine()).startsWith("354 ");
            sendLine(out, "Subject: authenticated\r\n\r\nbody\r\n.");
            assertThat(in.readLine()).isEqualTo("250 OK");

            sendLine(out, "QUIT");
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

        String user1Plain = Base64.getEncoder().encodeToString(
            "\u0000user1\u0000pass1".getBytes(StandardCharsets.UTF_8));
        String user2Plain = Base64.getEncoder().encodeToString(
            "\u0000user2\u0000pass2".getBytes(StandardCharsets.UTF_8));

        try (Socket plainSocket = new Socket(hostAddress, port)) {
            OutputStream plainOut = plainSocket.getOutputStream();
            BufferedReader plainIn = new BufferedReader(
                new InputStreamReader(plainSocket.getInputStream(), StandardCharsets.UTF_8));
            assertThat(plainIn.readLine()).startsWith("220 ");

            sendLine(plainOut, "EHLO client.example");
            readMultiLineResponse(plainIn);

            sendLine(plainOut, "AUTH PLAIN " + user1Plain);
            assertThat(plainIn.readLine()).isEqualTo(AuthCommand.AUTH_SUCCEDED);

            sendLine(plainOut, "STARTTLS");
            assertThat(plainIn.readLine()).startsWith("220 ");

            try (Socket tlsSocket = DummySSLSocketFactory.getDefault().createSocket(
                    plainSocket, hostAddress, port, true);
                 OutputStream tlsOut = tlsSocket.getOutputStream();
                 BufferedReader tlsIn = new BufferedReader(
                     new InputStreamReader(tlsSocket.getInputStream(), StandardCharsets.UTF_8))) {
                sendLine(tlsOut, "EHLO tls.example");
                readMultiLineResponse(tlsIn);

                // Message sent over TLS before re-authenticating must have null AuthenticationState.
                sendLine(tlsOut, "MAIL FROM:<sender@localhost>");
                assertThat(tlsIn.readLine()).isEqualTo("250 OK");
                sendLine(tlsOut, "RCPT TO:<user1@localhost>");
                assertThat(tlsIn.readLine()).isEqualTo("250 OK");
                sendLine(tlsOut, "DATA");
                assertThat(tlsIn.readLine()).startsWith("354 ");
                sendLine(tlsOut, "Subject: post-starttls unauth\r\n\r\nbody\r\n.");
                assertThat(tlsIn.readLine()).isEqualTo("250 OK");

                // Re-authenticating over TLS must succeed and replace the authentication state.
                sendLine(tlsOut, "AUTH PLAIN " + user2Plain);
                assertThat(tlsIn.readLine()).isEqualTo(AuthCommand.AUTH_SUCCEDED);

                sendLine(tlsOut, "MAIL FROM:<sender@localhost>");
                assertThat(tlsIn.readLine()).isEqualTo("250 OK");
                sendLine(tlsOut, "RCPT TO:<user1@localhost>");
                assertThat(tlsIn.readLine()).isEqualTo("250 OK");
                sendLine(tlsOut, "DATA");
                assertThat(tlsIn.readLine()).startsWith("354 ");
                sendLine(tlsOut, "Subject: post-starttls auth\r\n\r\nbody\r\n.");
                assertThat(tlsIn.readLine()).isEqualTo("250 OK");

                sendLine(tlsOut, "QUIT");
            }
        }

        assertThat(greenMail.waitForIncomingEmail(2)).isTrue();
        assertThat(capturedAuthStates).hasSize(2);
        assertThat(capturedAuthStates.get(0)).isNull();
        assertThat(capturedAuthStates.get(1)).isInstanceOf(UsernameAuthentication.class);
        assertThat(((UsernameAuthentication) capturedAuthStates.get(1)).getUsername()).isEqualTo("user2");
    }

    @Test
    public void nullReversePathTransactionDeliversWithEmptyReturnPath() throws Exception {
        try (Socket socket = new Socket(hostAddress, port);
             OutputStream out = socket.getOutputStream();
             BufferedReader in = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8))) {
            assertThat(in.readLine()).startsWith("220 ");

            sendLine(out, "EHLO bounce.example");
            readMultiLineResponse(in);

            sendLine(out, "MAIL FROM:<>");
            assertThat(in.readLine()).isEqualTo("250 OK");

            sendLine(out, "RCPT TO:<recipient@localhost>");
            assertThat(in.readLine()).isEqualTo("250 OK");

            sendLine(out, "DATA");
            assertThat(in.readLine()).startsWith("354 ");
            sendLine(out, "Subject: bounce\r\n\r\nDelivery Status Notification\r\n.");
            assertThat(in.readLine()).isEqualTo("250 OK");

            sendLine(out, "QUIT");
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
        String authPlainPayload = Base64.getEncoder().encodeToString(
            "\u0000authlogin\u0000authpass".getBytes(StandardCharsets.UTF_8));

        try (Socket socket = new Socket(hostAddress, port);
             OutputStream out = socket.getOutputStream();
             BufferedReader in = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8))) {
            assertThat(in.readLine()).startsWith("220 ");

            sendLine(out, "EHLO client.example");
            readMultiLineResponse(in);

            sendLine(out, "MAIL FROM:<sender@localhost>");
            assertThat(in.readLine()).isEqualTo("250 OK");

            // RFC 4954 §4: AUTH is not permitted during a mail transaction.
            sendLine(out, "AUTH PLAIN " + authPlainPayload);
            assertThat(in.readLine()).startsWith("503 ");

            // Rejected AUTH must not disrupt the active mail transaction.
            sendLine(out, "RCPT TO:<authuser@localhost>");
            assertThat(in.readLine()).isEqualTo("250 OK");
            sendLine(out, "DATA");
            assertThat(in.readLine()).startsWith("354 ");
            sendLine(out, "Subject: after rejected auth\r\n\r\nbody\r\n.");
            assertThat(in.readLine()).isEqualTo("250 OK");

            // Once the transaction finishes, AUTH is permitted again.
            sendLine(out, "AUTH PLAIN " + authPlainPayload);
            assertThat(in.readLine()).isEqualTo(AuthCommand.AUTH_SUCCEDED);

            sendLine(out, "QUIT");
        }

        assertThat(greenMail.waitForIncomingEmail(1)).isTrue();
        assertThat(greenMail.getReceivedMessages()).hasSize(1);
    }

    @Test
    public void mailAndAuthRejectedBeforeHelo() throws Exception {
        greenMail.getUserManager().createUser("authuser@localhost", "authlogin", "authpass");
        String authPlainPayload = Base64.getEncoder().encodeToString(
            "\u0000authlogin\u0000authpass".getBytes(StandardCharsets.UTF_8));

        try (Socket socket = new Socket(hostAddress, port);
             OutputStream out = socket.getOutputStream();
             BufferedReader in = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8))) {
            assertThat(in.readLine()).startsWith("220 ");

            // MAIL and AUTH must be rejected with 503 prior to HELO/EHLO (RFC 5321 §4.1.4).
            sendLine(out, "MAIL FROM:<sender@localhost>");
            assertThat(in.readLine()).isEqualTo("503 Send HELO/EHLO first");
            sendLine(out, "AUTH PLAIN " + authPlainPayload);
            assertThat(in.readLine()).isEqualTo("503 Send HELO/EHLO first");

            // Non-transaction commands remain valid before HELO/EHLO.
            sendLine(out, "NOOP");
            assertThat(in.readLine()).isEqualTo("250 Is that all?");
            sendLine(out, "RSET");
            assertThat(in.readLine()).isEqualTo("250 OK");
            sendLine(out, "VRFY authuser@localhost");
            assertThat(in.readLine()).startsWith("252 ");

            // After EHLO, both AUTH and MAIL succeed.
            sendLine(out, "EHLO client.example");
            readMultiLineResponse(in);

            sendLine(out, "AUTH PLAIN " + authPlainPayload);
            assertThat(in.readLine()).isEqualTo(AuthCommand.AUTH_SUCCEDED);
            sendLine(out, "MAIL FROM:<sender@localhost>");
            assertThat(in.readLine()).isEqualTo("250 OK");
            sendLine(out, "RCPT TO:<authuser@localhost>");
            assertThat(in.readLine()).isEqualTo("250 OK");
            sendLine(out, "DATA");
            assertThat(in.readLine()).startsWith("354 ");
            sendLine(out, "Subject: after ehlo\r\n\r\nbody\r\n.");
            assertThat(in.readLine()).isEqualTo("250 OK");
            sendLine(out, "QUIT");
        }

        assertThat(greenMail.waitForIncomingEmail(1)).isTrue();
        MimeMessage[] messages = greenMail.getReceivedMessages();
        assertThat(messages).hasSize(1);
        assertThat(messages[0].getHeader("Received")[0]).contains("(HELO client.example)");
    }

    @Test
    public void mailAndAuthRejectedAfterStartTlsUntilReEhlo() throws Exception {
        greenMail.getUserManager().createUser("authuser@localhost", "authlogin", "authpass");
        String authPlainPayload = Base64.getEncoder().encodeToString(
            "\u0000authlogin\u0000authpass".getBytes(StandardCharsets.UTF_8));

        try (Socket plainSocket = new Socket(hostAddress, port)) {
            OutputStream plainOut = plainSocket.getOutputStream();
            BufferedReader plainIn = new BufferedReader(
                new InputStreamReader(plainSocket.getInputStream(), StandardCharsets.UTF_8));
            assertThat(plainIn.readLine()).startsWith("220 ");

            sendLine(plainOut, "EHLO plain.example");
            readMultiLineResponse(plainIn);

            sendLine(plainOut, "STARTTLS");
            assertThat(plainIn.readLine()).startsWith("220 ");

            try (Socket tlsSocket = DummySSLSocketFactory.getDefault().createSocket(
                    plainSocket, hostAddress, port, true);
                 OutputStream tlsOut = tlsSocket.getOutputStream();
                 BufferedReader tlsIn = new BufferedReader(
                     new InputStreamReader(tlsSocket.getInputStream(), StandardCharsets.UTF_8))) {
                // RFC 3207 §4.2: STARTTLS resets session state; MAIL and AUTH require a new EHLO/HELO.
                sendLine(tlsOut, "MAIL FROM:<sender@localhost>");
                assertThat(tlsIn.readLine()).isEqualTo("503 Send HELO/EHLO first");
                sendLine(tlsOut, "AUTH PLAIN " + authPlainPayload);
                assertThat(tlsIn.readLine()).isEqualTo("503 Send HELO/EHLO first");

                sendLine(tlsOut, "EHLO tls.example");
                readMultiLineResponse(tlsIn);

                sendLine(tlsOut, "AUTH PLAIN " + authPlainPayload);
                assertThat(tlsIn.readLine()).isEqualTo(AuthCommand.AUTH_SUCCEDED);
                sendLine(tlsOut, "MAIL FROM:<sender@localhost>");
                assertThat(tlsIn.readLine()).isEqualTo("250 OK");
                sendLine(tlsOut, "RCPT TO:<authuser@localhost>");
                assertThat(tlsIn.readLine()).isEqualTo("250 OK");
                sendLine(tlsOut, "DATA");
                assertThat(tlsIn.readLine()).startsWith("354 ");
                sendLine(tlsOut, "Subject: after starttls ehlo\r\n\r\nbody\r\n.");
                assertThat(tlsIn.readLine()).isEqualTo("250 OK");
                sendLine(tlsOut, "QUIT");
            }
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

        String authPlainPayload = Base64.getEncoder().encodeToString(
            "\u0000authlogin\u0000authpass".getBytes(StandardCharsets.UTF_8));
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

            try (Socket socket = new Socket(InetAddress.getLoopbackAddress(), serverSocket.getLocalPort());
                 OutputStream out = socket.getOutputStream();
                 BufferedReader in = new BufferedReader(
                     new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8))) {
                assertThat(in.readLine()).startsWith("220 ");

                sendLine(out, "EHLO policy.example");
                readMultiLineResponse(in);

                sendLine(out, "AUTH PLAIN " + authPlainPayload);
                assertThat(in.readLine()).isEqualTo(AuthCommand.AUTH_SUCCEDED);

                // First transaction is rejected during DATA by checkData().
                sendLine(out, "MAIL FROM:<sender@localhost>");
                assertThat(in.readLine()).isEqualTo("250 OK");
                sendLine(out, "RCPT TO:<authuser@localhost>");
                assertThat(in.readLine()).isEqualTo("250 OK");
                sendLine(out, "DATA");
                assertThat(in.readLine()).startsWith("354 ");
                sendLine(out, "Subject: rejected\r\n\r\nbody\r\n.");
                assertThat(in.readLine()).isEqualTo("554 Rejected by policy");

                // RFC 5321 §4.1.1.4: transaction buffers must be cleared after DATA completes,
                // even when checkData() rejects the message.
                sendLine(out, "DATA");
                assertThat(in.readLine()).isEqualTo("503 MAIL command required");
                sendLine(out, "RCPT TO:<authuser@localhost>");
                assertThat(in.readLine()).isEqualTo("503 MAIL must come before RCPT");

                // Session greeting and authentication state must remain intact for the next transaction.
                sendLine(out, "MAIL FROM:<sender@localhost>");
                assertThat(in.readLine()).isEqualTo("250 OK");
                sendLine(out, "RCPT TO:<authuser@localhost>");
                assertThat(in.readLine()).isEqualTo("250 OK");
                sendLine(out, "DATA");
                assertThat(in.readLine()).startsWith("354 ");
                sendLine(out, "Subject: accepted\r\n\r\nbody\r\n.");
                assertThat(in.readLine()).isEqualTo("250 OK");

                sendLine(out, "QUIT");
                assertThat(in.readLine()).startsWith("221 ");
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
        String goodPlain = Base64.getEncoder().encodeToString(
            "\u0000authlogin\u0000authpass".getBytes(StandardCharsets.UTF_8));

        try (Socket socket = new Socket(hostAddress, port);
             OutputStream out = socket.getOutputStream();
             BufferedReader in = new BufferedReader(
                 new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8))) {
            assertThat(in.readLine()).startsWith("220 ");

            sendLine(out, "EHLO client.example");
            readMultiLineResponse(in);

            // Cancel AUTH PLAIN continuation with "*"
            sendLine(out, "AUTH PLAIN");
            assertThat(in.readLine()).isEqualTo(AuthCommand.SMTP_SERVER_CONTINUATION);
            sendLine(out, "*");
            assertThat(in.readLine()).isEqualTo(AuthCommand.AUTH_CANCELED);
            sendLine(out, "NOOP");
            assertThat(in.readLine()).isEqualTo("250 Is that all?");

            // Cancel AUTH LOGIN at username prompt with "*" (must NOT emit password prompt)
            sendLine(out, "AUTH LOGIN");
            assertThat(in.readLine()).isEqualTo("334 VXNlcm5hbWU6");
            sendLine(out, "*");
            assertThat(in.readLine()).isEqualTo(AuthCommand.AUTH_CANCELED);
            sendLine(out, "NOOP");
            assertThat(in.readLine()).isEqualTo("250 Is that all?");

            // Cancel AUTH LOGIN at password prompt with "*"
            sendLine(out, "AUTH LOGIN");
            assertThat(in.readLine()).isEqualTo("334 VXNlcm5hbWU6");
            sendLine(out, Base64.getEncoder().encodeToString("authlogin".getBytes(StandardCharsets.UTF_8)));
            assertThat(in.readLine()).isEqualTo("334 UGFzc3dvcmQ6");
            sendLine(out, "*");
            assertThat(in.readLine()).isEqualTo(AuthCommand.AUTH_CANCELED);
            sendLine(out, "NOOP");
            assertThat(in.readLine()).isEqualTo("250 Is that all?");

            // Session remains unauthenticated and subsequent valid AUTH succeeds
            sendLine(out, "AUTH PLAIN " + goodPlain);
            assertThat(in.readLine()).isEqualTo(AuthCommand.AUTH_SUCCEDED);
            sendLine(out, "QUIT");
            assertThat(in.readLine()).startsWith("221 ");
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
            Base64.getEncoder().encodeToString("authlogin".getBytes(StandardCharsets.UTF_8))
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

            try (Socket socket = new Socket(InetAddress.getLoopbackAddress(), serverSocket.getLocalPort());
                 OutputStream out = socket.getOutputStream();
                 BufferedReader in = new BufferedReader(
                     new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8))) {
                assertThat(in.readLine()).startsWith("220 ");

                sendLine(out, "EHLO client.example");
                readMultiLineResponse(in);

                sendLine(out, authCommand);
                assertThat(in.readLine()).isEqualTo(expectedFirstChallenge);

                if (optionalFirstResponse != null) {
                    sendLine(out, optionalFirstResponse);
                    assertThat(in.readLine()).isEqualTo("334 UGFzc3dvcmQ6");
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
        try (Socket plainSocket = new Socket(hostAddress, port)) {
            OutputStream plainOut = plainSocket.getOutputStream();
            BufferedReader plainIn = new BufferedReader(
                new InputStreamReader(plainSocket.getInputStream(), StandardCharsets.UTF_8));
            assertThat(plainIn.readLine()).startsWith("220 ");

            sendLine(plainOut, "EHLO client.example");
            readMultiLineResponse(plainIn);

            // RFC 3207 §4: STARTTLS takes no parameters.
            sendLine(plainOut, "STARTTLS extra");
            assertThat(plainIn.readLine()).isEqualTo("501 Syntax error (no parameters allowed)");
            sendLine(plainOut, "STARTTLS ");
            assertThat(plainIn.readLine()).isEqualTo("501 Syntax error (no parameters allowed)");

            // Rejected STARTTLS must not clear greeting state; MAIL proceeds normally.
            sendLine(plainOut, "MAIL FROM:<sender@localhost>");
            assertThat(plainIn.readLine()).isEqualTo("250 OK");

            // STARTTLS is rejected during an active mail transaction without disrupting it.
            sendLine(plainOut, "STARTTLS");
            assertThat(plainIn.readLine()).isEqualTo("503 STARTTLS not permitted during mail transaction");

            sendLine(plainOut, "RCPT TO:<recipient@localhost>");
            assertThat(plainIn.readLine()).isEqualTo("250 OK");
            sendLine(plainOut, "DATA");
            assertThat(plainIn.readLine()).startsWith("354 ");
            sendLine(plainOut, "Subject: before starttls\r\n\r\nbody\r\n.");
            assertThat(plainIn.readLine()).isEqualTo("250 OK");

            // Once the transaction ends, bare STARTTLS succeeds and upgrades to TLS.
            sendLine(plainOut, "STARTTLS");
            assertThat(plainIn.readLine()).startsWith("220 ");

            try (Socket tlsSocket = DummySSLSocketFactory.getDefault().createSocket(
                    plainSocket, hostAddress, port, true);
                 OutputStream tlsOut = tlsSocket.getOutputStream();
                 BufferedReader tlsIn = new BufferedReader(
                     new InputStreamReader(tlsSocket.getInputStream(), StandardCharsets.UTF_8))) {
                sendLine(tlsOut, "EHLO tls.example");
                readMultiLineResponse(tlsIn);
                sendLine(tlsOut, "QUIT");
                assertThat(tlsIn.readLine()).startsWith("221 ");
            }
        }

        assertThat(greenMail.waitForIncomingEmail(1)).isTrue();
        MimeMessage[] messages = greenMail.getReceivedMessages();
        assertThat(messages).hasSize(1);
        assertThat(messages[0].getSubject()).isEqualTo("before starttls");
    }

    @Test
    public void dataRsetAndQuitRejectParametersWithoutMutatingState() throws Exception {
        try (Socket socket = new Socket(hostAddress, port);
             OutputStream out = socket.getOutputStream();
             BufferedReader in = new BufferedReader(
                 new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8))) {
            assertThat(in.readLine()).startsWith("220 ");

            sendLine(out, "EHLO client.example");
            readMultiLineResponse(in);

            sendLine(out, "MAIL FROM:<sender@localhost>");
            assertThat(in.readLine()).isEqualTo("250 OK");
            sendLine(out, "RCPT TO:<recipient@localhost>");
            assertThat(in.readLine()).isEqualTo("250 OK");

            // RFC 5321 §§4.1.1.4, 4.1.1.5, 4.1.1.10: DATA, RSET, and QUIT take no parameters.
            sendLine(out, "RSET extra");
            assertThat(in.readLine()).isEqualTo("501 Syntax error (no parameters allowed)");
            sendLine(out, "RSET ");
            assertThat(in.readLine()).isEqualTo("501 Syntax error (no parameters allowed)");

            sendLine(out, "DATA extra");
            assertThat(in.readLine()).isEqualTo("501 Syntax error (no parameters allowed)");
            sendLine(out, "DATA ");
            assertThat(in.readLine()).isEqualTo("501 Syntax error (no parameters allowed)");

            sendLine(out, "QUIT extra");
            assertThat(in.readLine()).isEqualTo("501 Syntax error (no parameters allowed)");
            sendLine(out, "QUIT ");
            assertThat(in.readLine()).isEqualTo("501 Syntax error (no parameters allowed)");

            // None of the rejected commands should have cleared the active transaction or closed the connection.
            sendLine(out, "DATA");
            assertThat(in.readLine()).startsWith("354 ");
            sendLine(out, "Subject: still intact\r\n\r\nbody\r\n.");
            assertThat(in.readLine()).isEqualTo("250 OK");

            sendLine(out, "RSET");
            assertThat(in.readLine()).isEqualTo("250 OK");

            sendLine(out, "QUIT");
            assertThat(in.readLine()).startsWith("221 ");
        }

        assertThat(greenMail.waitForIncomingEmail(1)).isTrue();
        MimeMessage[] messages = greenMail.getReceivedMessages();
        assertThat(messages).hasSize(1);
        assertThat(messages[0].getSubject()).isEqualTo("still intact");
    }

    @Test
    public void commandLineFramingHandlesCrCrLfAndOversizedLines() throws Exception {
        try (Socket socket = new Socket(hostAddress, port);
             OutputStream out = socket.getOutputStream();
             BufferedReader in = new BufferedReader(
                 new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8))) {
            assertThat(in.readLine()).startsWith("220 ");

            // A command terminated with \r\r\n must end at the \r\n and not swallow the next command.
            out.write("NOOP\r\r\nNOOP\r\n".getBytes(StandardCharsets.UTF_8));
            out.flush();
            assertThat(in.readLine()).isEqualTo("500 Command not recognized");
            assertThat(in.readLine()).isEqualTo("250 Is that all?");

            // An oversized line well beyond LINE_LENGHT_LIMIT returns 500 and keeps session synced.
            String hugeLine = "NOOP " + "X".repeat(65536) + "\r\n";
            out.write(hugeLine.getBytes(StandardCharsets.UTF_8));
            out.flush();
            assertThat(in.readLine()).startsWith("500 Command too long.");

            sendLine(out, "NOOP");
            assertThat(in.readLine()).isEqualTo("250 Is that all?");
            sendLine(out, "QUIT");
            assertThat(in.readLine()).startsWith("221 ");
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

            try (Socket socket = new Socket(InetAddress.getLoopbackAddress(), serverSocket.getLocalPort());
                 OutputStream out = socket.getOutputStream();
                 BufferedReader in = new BufferedReader(
                     new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8))) {
                assertThat(in.readLine()).startsWith("220 ");

                // Send a command without CRLF (trailing CR only) and close the connection.
                out.write("NOOP\r".getBytes(StandardCharsets.UTF_8));
                out.flush();
                socket.shutdownOutput();

                // Server must close without replying to the unterminated command.
                assertThat(in.readLine()).isNull();
            }

            handlerThread.join(5000);
            assertThat(handlerThread.isAlive()).isFalse();
        }

        assertThat(handlerError.get()).isNull();
    }

    @Test
    public void emptyDataPreservesTraceHeadersAndUnstuffsSingleLeadingDot() throws Exception {
        try (Socket socket = new Socket(hostAddress, port);
             OutputStream out = socket.getOutputStream();
             BufferedReader in = new BufferedReader(
                 new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8))) {
            assertThat(in.readLine()).startsWith("220 ");

            sendLine(out, "HELO emptydata.example");
            assertThat(in.readLine()).startsWith("250 ");

            // Empty DATA (immediate ".\r\n") must preserve Return-Path and Received headers intact.
            sendLine(out, "MAIL FROM:<sender@localhost>");
            assertThat(in.readLine()).isEqualTo("250 OK");
            sendLine(out, "RCPT TO:<recipient@localhost>");
            assertThat(in.readLine()).isEqualTo("250 OK");

            sendLine(out, "DATA");
            assertThat(in.readLine()).startsWith("354 ");
            sendLine(out, ".");
            assertThat(in.readLine()).isEqualTo("250 OK");

            // RFC 5321 §4.5.2: any leading period followed by other characters is deleted.
            sendLine(out, "MAIL FROM:<sender@localhost>");
            assertThat(in.readLine()).isEqualTo("250 OK");
            sendLine(out, "RCPT TO:<recipient@localhost>");
            assertThat(in.readLine()).isEqualTo("250 OK");
            sendLine(out, "DATA");
            assertThat(in.readLine()).startsWith("354 ");
            sendLine(out, "Subject: dot-unstuff\r\n\r\n.single\r\n..double\r\n..\r\n.");
            assertThat(in.readLine()).isEqualTo("250 OK");

            sendLine(out, "QUIT");
            assertThat(in.readLine()).startsWith("221 ");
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

            try (Socket socket = new Socket(InetAddress.getLoopbackAddress(), serverSocket.getLocalPort());
                 OutputStream out = socket.getOutputStream();
                 BufferedReader in = new BufferedReader(
                     new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8))) {
                assertThat(in.readLine()).startsWith("220 ");
                sendLine(out, "HELO eof.example");
                assertThat(in.readLine()).startsWith("250 ");
                sendLine(out, "MAIL FROM:<sender@localhost>");
                assertThat(in.readLine()).isEqualTo("250 OK");
                sendLine(out, "RCPT TO:<recipient@localhost>");
                assertThat(in.readLine()).isEqualTo("250 OK");
                sendLine(out, "DATA");
                assertThat(in.readLine()).startsWith("354 ");
                out.write("Subject: truncated\r\n\r\npartial body".getBytes(StandardCharsets.UTF_8));
                out.flush();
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

            try (Socket socket = new Socket(InetAddress.getLoopbackAddress(), serverSocket.getLocalPort());
                 OutputStream out = socket.getOutputStream();
                 BufferedReader in = new BufferedReader(
                     new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8))) {
                assertThat(in.readLine()).startsWith("220 ");
                sendLine(out, "HELO timeout.example");
                assertThat(in.readLine()).startsWith("250 ");
                sendLine(out, "MAIL FROM:<sender@localhost>");
                assertThat(in.readLine()).isEqualTo("250 OK");
                sendLine(out, "RCPT TO:<recipient@localhost>");
                assertThat(in.readLine()).isEqualTo("250 OK");
                sendLine(out, "DATA");
                assertThat(in.readLine()).startsWith("354 ");
                out.write("Subject: stalled\r\n".getBytes(StandardCharsets.UTF_8));
                out.flush();

                // Server must time out cleanly and reply 421.
                assertThat(in.readLine()).startsWith("421 ");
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

            try (Socket socket = new Socket(InetAddress.getLoopbackAddress(), serverSocket.getLocalPort());
                 OutputStream out = socket.getOutputStream();
                 BufferedReader in = new BufferedReader(
                     new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8))) {
                assertThat(in.readLine()).startsWith("220 ");
                sendLine(out, "HELO sizelimit.example");
                assertThat(in.readLine()).startsWith("250 ");

                // Oversized message -> 552, transaction cleared, session remains synchronized.
                sendLine(out, "MAIL FROM:<sender@localhost>");
                assertThat(in.readLine()).isEqualTo("250 OK");
                sendLine(out, "RCPT TO:<recipient@localhost>");
                assertThat(in.readLine()).isEqualTo("250 OK");
                sendLine(out, "DATA");
                assertThat(in.readLine()).startsWith("354 ");
                sendLine(out, "Subject: too big\r\n\r\n" + "B".repeat(200) + "\r\n.");
                assertThat(in.readLine()).startsWith("552 ");

                // Transaction must have been cleared.
                sendLine(out, "DATA");
                assertThat(in.readLine()).isEqualTo("503 MAIL command required");

                // Subsequent small message on the same session succeeds.
                sendLine(out, "MAIL FROM:<sender@localhost>");
                assertThat(in.readLine()).isEqualTo("250 OK");
                sendLine(out, "RCPT TO:<recipient@localhost>");
                assertThat(in.readLine()).isEqualTo("250 OK");
                sendLine(out, "DATA");
                assertThat(in.readLine()).startsWith("354 ");
                sendLine(out, "Subject: ok\r\n\r\nsmall\r\n.");
                assertThat(in.readLine()).isEqualTo("250 OK");

                sendLine(out, "QUIT");
                assertThat(in.readLine()).startsWith("221 ");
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
        try (Socket socket = new Socket(hostAddress, port);
             OutputStream out = socket.getOutputStream();
             BufferedReader in = new BufferedReader(
                 new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8))) {
            assertThat(in.readLine()).startsWith("220 ");

            sendLine(out, "EHLO client.example");
            readMultiLineResponse(in);

            // Missing mechanism -> 501 (RFC 4954 §4)
            sendLine(out, "AUTH");
            String missingMechReply = in.readLine();
            assertThat(missingMechReply).startsWith(AuthCommand.AUTH_SYNTAX_ERROR);
            sendLine(out, "NOOP");
            assertThat(in.readLine()).isEqualTo("250 Is that all?");

            // Unsupported mechanism carrying bare LF/CR -> 504 (RFC 4954 §4) without forging a second line
            sendLine(out, "AUTH UNKNOWN\n235-Forged");
            String unsupportedMechReply = in.readLine();
            assertThat(unsupportedMechReply)
                .startsWith(AuthCommand.AUTH_UNRECOGNIZED_MECHANISM)
                .doesNotContain("UNKNOWN")
                .doesNotContain("Forged");
            sendLine(out, "NOOP");
            assertThat(in.readLine()).isEqualTo("250 Is that all?");

            // AUTH PLAIN with trailing extra tokens -> 501 (must not silently ignore trailing args)
            String goodPlain = Base64.getEncoder().encodeToString(
                "\u0000user\u0000pass".getBytes(StandardCharsets.UTF_8));
            sendLine(out, "AUTH PLAIN " + goodPlain + " extra");
            assertThat(in.readLine()).startsWith(AuthCommand.AUTH_SYNTAX_ERROR);
            sendLine(out, "NOOP");
            assertThat(in.readLine()).isEqualTo("250 Is that all?");

            // Malformed AUTH LOGIN must not echo supplied credentials or inject reply lines
            sendLine(out, "AUTH LOGIN secretUser secretPass\n235 2.7.0 Forged");
            String loginReply = in.readLine();
            assertThat(loginReply)
                .startsWith(AuthCommand.AUTH_SYNTAX_ERROR)
                .doesNotContain("secretUser")
                .doesNotContain("secretPass")
                .doesNotContain("Forged");
            sendLine(out, "NOOP");
            assertThat(in.readLine()).isEqualTo("250 Is that all?");

            // Malformed AUTH XOAUTH2 must not echo supplied token or inject reply lines
            sendLine(out, "AUTH XOAUTH2 secretBearerToken extra\n235 2.7.0 Forged");
            String xoauthReply = in.readLine();
            assertThat(xoauthReply)
                .startsWith(AuthCommand.AUTH_SYNTAX_ERROR)
                .doesNotContain("secretBearerToken")
                .doesNotContain("Forged");
            sendLine(out, "NOOP");
            assertThat(in.readLine()).isEqualTo("250 Is that all?");

            sendLine(out, "QUIT");
            assertThat(in.readLine()).startsWith("221 ");
        }
    }

    @Test
    public void authLoginSupportsInitialResponseAndXoauth2SupportsContinuation() throws Exception {
        greenMail.getUserManager().createUser("authuser@localhost", "authlogin", "authpass");

        String userB64 = Base64.getEncoder().encodeToString("authlogin".getBytes(StandardCharsets.UTF_8));
        String passB64 = Base64.getEncoder().encodeToString("authpass".getBytes(StandardCharsets.UTF_8));
        String xoauthB64 = Base64.getEncoder().encodeToString(
            "user=authlogin\u0001auth=Bearer authpass\u0001\u0001".getBytes(StandardCharsets.UTF_8));

        // AUTH LOGIN with initial-response carrying base64 username (RFC 4954 §4)
        try (Socket socket = new Socket(hostAddress, port);
             OutputStream out = socket.getOutputStream();
             BufferedReader in = new BufferedReader(
                 new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8))) {
            assertThat(in.readLine()).startsWith("220 ");
            sendLine(out, "EHLO client.example");
            readMultiLineResponse(in);

            // Cancel at password prompt after initial-response
            sendLine(out, "AUTH LOGIN " + userB64);
            assertThat(in.readLine()).isEqualTo("334 UGFzc3dvcmQ6");
            sendLine(out, "*");
            assertThat(in.readLine()).isEqualTo(AuthCommand.AUTH_CANCELED);

            // Succeed with initial-response
            sendLine(out, "AUTH LOGIN " + userB64);
            assertThat(in.readLine()).isEqualTo("334 UGFzc3dvcmQ6");
            sendLine(out, passB64);
            assertThat(in.readLine()).isEqualTo(AuthCommand.AUTH_SUCCEDED);

            sendLine(out, "QUIT");
            assertThat(in.readLine()).startsWith("221 ");
        }

        // AUTH XOAUTH2 without initial-response (continuation via 334)
        try (Socket socket = new Socket(hostAddress, port);
             OutputStream out = socket.getOutputStream();
             BufferedReader in = new BufferedReader(
                 new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8))) {
            assertThat(in.readLine()).startsWith("220 ");
            sendLine(out, "EHLO client.example");
            readMultiLineResponse(in);

            // Cancel continuation with "*"
            sendLine(out, "AUTH XOAUTH2");
            assertThat(in.readLine()).isEqualTo(AuthCommand.SMTP_SERVER_CONTINUATION);
            sendLine(out, "*");
            assertThat(in.readLine()).isEqualTo(AuthCommand.AUTH_CANCELED);

            // Succeed via continuation
            sendLine(out, "AUTH XOAUTH2");
            assertThat(in.readLine()).isEqualTo(AuthCommand.SMTP_SERVER_CONTINUATION);
            sendLine(out, xoauthB64);
            assertThat(in.readLine()).isEqualTo(AuthCommand.AUTH_SUCCEDED);

            sendLine(out, "QUIT");
            assertThat(in.readLine()).startsWith("221 ");
        }
    }

    @Test
    public void authContinuationEnforcesLineLengthLimit() throws Exception {
        String oversized = "A".repeat(SmtpHandler.LINE_LENGHT_LIMIT + 100);

        try (Socket socket = new Socket(hostAddress, port);
             OutputStream out = socket.getOutputStream();
             BufferedReader in = new BufferedReader(
                 new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8))) {
            assertThat(in.readLine()).startsWith("220 ");
            sendLine(out, "EHLO client.example");
            readMultiLineResponse(in);

            // Oversized AUTH PLAIN continuation
            sendLine(out, "AUTH PLAIN");
            assertThat(in.readLine()).isEqualTo(AuthCommand.SMTP_SERVER_CONTINUATION);
            sendLine(out, oversized);
            assertThat(in.readLine()).isEqualTo(AuthCommand.AUTH_EXCHANGE_LINE_TOO_LONG);
            sendLine(out, "NOOP");
            assertThat(in.readLine()).isEqualTo("250 Is that all?");

            // Oversized AUTH LOGIN continuation
            sendLine(out, "AUTH LOGIN");
            assertThat(in.readLine()).isEqualTo("334 VXNlcm5hbWU6");
            sendLine(out, oversized);
            assertThat(in.readLine()).isEqualTo(AuthCommand.AUTH_EXCHANGE_LINE_TOO_LONG);
            sendLine(out, "NOOP");
            assertThat(in.readLine()).isEqualTo("250 Is that all?");

            // Oversized AUTH XOAUTH2 continuation
            sendLine(out, "AUTH XOAUTH2");
            assertThat(in.readLine()).isEqualTo(AuthCommand.SMTP_SERVER_CONTINUATION);
            sendLine(out, oversized);
            assertThat(in.readLine()).isEqualTo(AuthCommand.AUTH_EXCHANGE_LINE_TOO_LONG);
            sendLine(out, "NOOP");
            assertThat(in.readLine()).isEqualTo("250 Is that all?");

            sendLine(out, "QUIT");
            assertThat(in.readLine()).startsWith("221 ");
        }
    }

    @Test
    public void authPlainValidatesAuthzidAndSupportsEmptyPassword() throws Exception {
        greenMail.getUserManager().createUser("authuser@localhost", "authlogin", "authpass");
        greenMail.getUserManager().createUser("nopass@localhost", "nopass", "");

        String mismatchedAuthzid = Base64.getEncoder().encodeToString(
            "someoneelse@localhost\u0000authlogin\u0000authpass".getBytes(StandardCharsets.UTF_8));
        String emailAuthzid = Base64.getEncoder().encodeToString(
            "authuser@localhost\u0000authlogin\u0000authpass".getBytes(StandardCharsets.UTF_8));
        String emptyPass = Base64.getEncoder().encodeToString(
            "\u0000nopass\u0000".getBytes(StandardCharsets.UTF_8));

        try (Socket socket = new Socket(hostAddress, port);
             OutputStream out = socket.getOutputStream();
             BufferedReader in = new BufferedReader(
                 new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8))) {
            assertThat(in.readLine()).startsWith("220 ");
            sendLine(out, "EHLO client.example");
            readMultiLineResponse(in);

            // Impersonating another user via authzid must fail with 535 (RFC 4616 §2)
            sendLine(out, "AUTH PLAIN " + mismatchedAuthzid);
            assertThat(in.readLine()).isEqualTo(AuthCommand.AUTH_CREDENTIALS_INVALID);

            // Matching authzid (user's email for their login) succeeds
            sendLine(out, "AUTH PLAIN " + emailAuthzid);
            assertThat(in.readLine()).isEqualTo(AuthCommand.AUTH_SUCCEDED);

            sendLine(out, "QUIT");
            assertThat(in.readLine()).startsWith("221 ");
        }

        // Empty password in AUTH PLAIN succeeds for user with empty password
        try (Socket socket = new Socket(hostAddress, port);
             OutputStream out = socket.getOutputStream();
             BufferedReader in = new BufferedReader(
                 new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8))) {
            assertThat(in.readLine()).startsWith("220 ");
            sendLine(out, "EHLO client.example");
            readMultiLineResponse(in);

            sendLine(out, "AUTH PLAIN " + emptyPass);
            assertThat(in.readLine()).isEqualTo(AuthCommand.AUTH_SUCCEDED);

            sendLine(out, "QUIT");
            assertThat(in.readLine()).startsWith("221 ");
        }
    }

    @Test
    public void authRejectsTrailingSpacesAndInvalidLoginCredentials() throws Exception {
        greenMail.getUserManager().setAuthRequired(false);

        String goodPlain = Base64.getEncoder().encodeToString(
            "\u0000user\u0000pass".getBytes(StandardCharsets.UTF_8));
        String userB64 = Base64.getEncoder().encodeToString("user".getBytes(StandardCharsets.UTF_8));
        String passB64 = Base64.getEncoder().encodeToString("pass".getBytes(StandardCharsets.UTF_8));
        String crlfUserB64 = Base64.getEncoder().encodeToString("bad\r\nuser".getBytes(StandardCharsets.UTF_8));
        String crlfPassB64 = Base64.getEncoder().encodeToString("bad\npass".getBytes(StandardCharsets.UTF_8));
        String xoauthB64 = Base64.getEncoder().encodeToString(
            "user=user\u0001auth=Bearer tok\u0001\u0001".getBytes(StandardCharsets.UTF_8));

        try (Socket socket = new Socket(hostAddress, port);
             OutputStream out = socket.getOutputStream();
             BufferedReader in = new BufferedReader(
                 new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8))) {
            assertThat(in.readLine()).startsWith("220 ");
            sendLine(out, "EHLO client.example");
            readMultiLineResponse(in);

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
                sendLine(out, invalidShapeCmd);
                assertThat(in.readLine()).startsWith(AuthCommand.AUTH_SYNTAX_ERROR);
            }

            // AUTH LOGIN with empty username ("=" initial-response) must fail even with authRequired=false
            sendLine(out, "AUTH LOGIN =");
            assertThat(in.readLine()).isEqualTo("334 UGFzc3dvcmQ6");
            sendLine(out, passB64);
            assertThat(in.readLine()).isEqualTo(AuthCommand.AUTH_CREDENTIALS_INVALID);

            // Whitespace-only usernames must fail across all mechanisms even with authRequired=false
            String blankPlain = Base64.getEncoder().encodeToString(
                "\u0000   \u0000pass".getBytes(StandardCharsets.UTF_8));
            String blankUserB64 = Base64.getEncoder().encodeToString("   ".getBytes(StandardCharsets.UTF_8));
            String blankXoauth = Base64.getEncoder().encodeToString(
                "user=   \u0001auth=Bearer tok\u0001\u0001".getBytes(StandardCharsets.UTF_8));
            String blankOAuthBearer = Base64.getEncoder().encodeToString(
                "n,a=   ,\u0001auth=Bearer tok\u0001\u0001".getBytes(StandardCharsets.UTF_8));

            sendLine(out, "AUTH PLAIN " + blankPlain);
            assertThat(in.readLine()).isEqualTo(AuthCommand.AUTH_CREDENTIALS_INVALID);

            sendLine(out, "AUTH LOGIN " + blankUserB64);
            assertThat(in.readLine()).isEqualTo("334 UGFzc3dvcmQ6");
            sendLine(out, passB64);
            assertThat(in.readLine()).isEqualTo(AuthCommand.AUTH_CREDENTIALS_INVALID);

            sendLine(out, "AUTH XOAUTH2 " + blankXoauth);
            assertThat(in.readLine()).isEqualTo(AuthCommand.XOAUTH2_ERROR_CHALLENGE);
            sendLine(out, "");
            assertThat(in.readLine()).isEqualTo(AuthCommand.AUTH_CREDENTIALS_INVALID);

            sendLine(out, "AUTH OAUTHBEARER " + blankOAuthBearer);
            assertThat(in.readLine()).isEqualTo(AuthCommand.OAUTHBEARER_ERROR_CHALLENGE);
            sendLine(out, "AQ==");
            assertThat(in.readLine()).isEqualTo(AuthCommand.AUTH_CREDENTIALS_INVALID);

            // AUTH LOGIN with CR/LF in decoded username or password must fail with 535
            sendLine(out, "AUTH LOGIN " + crlfUserB64);
            assertThat(in.readLine()).isEqualTo("334 UGFzc3dvcmQ6");
            sendLine(out, passB64);
            assertThat(in.readLine()).isEqualTo(AuthCommand.AUTH_CREDENTIALS_INVALID);

            sendLine(out, "AUTH LOGIN " + userB64);
            assertThat(in.readLine()).isEqualTo("334 UGFzc3dvcmQ6");
            sendLine(out, crlfPassB64);
            assertThat(in.readLine()).isEqualTo(AuthCommand.AUTH_CREDENTIALS_INVALID);

            // None of the rejected attempts should have auto-created a user
            assertThat(greenMail.getUserManager().listUser()).isEmpty();

            sendLine(out, "QUIT");
            assertThat(in.readLine()).startsWith("221 ");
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

        String validPayload = Base64.getEncoder().encodeToString(
            "n,a=oauth@localhost,\u0001host=localhost\u0001port=3025\u0001auth=Bearer valid-token\u0001\u0001"
                .getBytes(StandardCharsets.UTF_8));
        String wrongTokenPayload = Base64.getEncoder().encodeToString(
            "n,a=oauth@localhost,\u0001auth=Bearer wrong-token\u0001\u0001"
                .getBytes(StandardCharsets.UTF_8));
        String noAuthzidPayload = Base64.getEncoder().encodeToString(
            "n,,\u0001auth=Bearer valid-token\u0001\u0001"
                .getBytes(StandardCharsets.UTF_8));
        String dummyDiscovery = Base64.getEncoder().encodeToString("\u0001".getBytes(StandardCharsets.UTF_8)); // AQ==

        try (Socket socket = new Socket(hostAddress, port);
             OutputStream out = socket.getOutputStream();
             BufferedReader in = new BufferedReader(
                 new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8))) {
            assertThat(in.readLine()).startsWith("220 ");
            sendLine(out, "EHLO client.example");
            List<String> ehloLines = readMultiLineResponse(in);
            assertThat(ehloLines).anyMatch(line -> line.contains("AUTH ") && line.contains("OAUTHBEARER"));

            // Invalid base64 -> immediate 501 5.5.2 (RFC 4954 §4)
            sendLine(out, "AUTH OAUTHBEARER !!!not-base64!!!");
            assertThat(in.readLine()).isEqualTo(AuthCommand.AUTH_SYNTAX_ERROR);

            // Failed OAUTHBEARER (wrong token): 334 <base64-json> -> client AQ== -> 535 (RFC 7628 §3.2.2–3.2.3)
            sendLine(out, "AUTH OAUTHBEARER " + wrongTokenPayload);
            String challenge = in.readLine();
            assertThat(challenge).isEqualTo(AuthCommand.OAUTHBEARER_ERROR_CHALLENGE);
            String decodedJson = new String(
                Base64.getDecoder().decode(challenge.substring("334 ".length())), StandardCharsets.UTF_8);
            assertThat(decodedJson).contains("\"status\":\"invalid_token\"");
            sendLine(out, dummyDiscovery);
            assertThat(in.readLine()).isEqualTo(AuthCommand.AUTH_CREDENTIALS_INVALID);

            // Discovery dummy initial response (AQ==) -> 334 JSON error challenge -> AQ== -> 535
            sendLine(out, "AUTH OAUTHBEARER " + dummyDiscovery);
            assertThat(in.readLine()).isEqualTo(AuthCommand.OAUTHBEARER_ERROR_CHALLENGE);
            sendLine(out, dummyDiscovery);
            assertThat(in.readLine()).isEqualTo(AuthCommand.AUTH_CREDENTIALS_INVALID);

            // Missing authzid (n,,) -> 334 JSON error challenge -> "*" cancel -> 501
            sendLine(out, "AUTH OAUTHBEARER " + noAuthzidPayload);
            assertThat(in.readLine()).isEqualTo(AuthCommand.OAUTHBEARER_ERROR_CHALLENGE);
            sendLine(out, "*");
            assertThat(in.readLine()).isEqualTo(AuthCommand.AUTH_CANCELED);

            // Invalid base64 in error acknowledgement -> 501 5.5.2
            sendLine(out, "AUTH OAUTHBEARER " + wrongTokenPayload);
            assertThat(in.readLine()).isEqualTo(AuthCommand.OAUTHBEARER_ERROR_CHALLENGE);
            sendLine(out, "!!!bad-ack!!!");
            assertThat(in.readLine()).isEqualTo(AuthCommand.AUTH_SYNTAX_ERROR);

            // XOAUTH2 cancel during error challenge -> 501
            String badXoauth2 = Base64.getEncoder().encodeToString(
                "user=oauth@localhost\u0001auth=Bearer wrong\u0001\u0001".getBytes(StandardCharsets.UTF_8));
            sendLine(out, "AUTH XOAUTH2 " + badXoauth2);
            String xoauthChallenge = in.readLine();
            assertThat(xoauthChallenge).isEqualTo(AuthCommand.XOAUTH2_ERROR_CHALLENGE);
            String xoauthJson = new String(
                Base64.getDecoder().decode(xoauthChallenge.substring("334 ".length())), StandardCharsets.UTF_8);
            assertThat(xoauthJson).contains("\"status\":\"400\"");
            sendLine(out, "*");
            assertThat(in.readLine()).isEqualTo(AuthCommand.AUTH_CANCELED);

            // Continuation cancel with "*"
            sendLine(out, "AUTH OAUTHBEARER");
            assertThat(in.readLine()).isEqualTo(AuthCommand.SMTP_SERVER_CONTINUATION);
            sendLine(out, "*");
            assertThat(in.readLine()).isEqualTo(AuthCommand.AUTH_CANCELED);

            // Successful OAUTHBEARER via continuation and verify AuthenticationState
            sendLine(out, "AUTH OAUTHBEARER");
            assertThat(in.readLine()).isEqualTo(AuthCommand.SMTP_SERVER_CONTINUATION);
            sendLine(out, validPayload);
            assertThat(in.readLine()).isEqualTo(AuthCommand.AUTH_SUCCEDED);

            sendLine(out, "MAIL FROM:<sender@localhost>");
            assertThat(in.readLine()).isEqualTo("250 OK");
            sendLine(out, "RCPT TO:<oauth@localhost>");
            assertThat(in.readLine()).isEqualTo("250 OK");
            sendLine(out, "DATA");
            assertThat(in.readLine()).startsWith("354 ");
            sendLine(out, "Subject: oauthbearer\r\n\r\nbody\r\n.");
            assertThat(in.readLine()).isEqualTo("250 OK");

            sendLine(out, "QUIT");
            assertThat(in.readLine()).startsWith("221 ");
        }

        // Also verify inline initial-response succeeds on a fresh connection
        try (Socket socket = new Socket(hostAddress, port);
             OutputStream out = socket.getOutputStream();
             BufferedReader in = new BufferedReader(
                 new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8))) {
            assertThat(in.readLine()).startsWith("220 ");
            sendLine(out, "EHLO client.example");
            readMultiLineResponse(in);

            sendLine(out, "AUTH OAUTHBEARER " + validPayload);
            assertThat(in.readLine()).isEqualTo(AuthCommand.AUTH_SUCCEDED);

            sendLine(out, "QUIT");
            assertThat(in.readLine()).startsWith("221 ");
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
        try (Socket socket = new Socket(hostAddress, port);
             OutputStream out = socket.getOutputStream();
             BufferedReader in = new BufferedReader(
                 new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8))) {
            assertThat(in.readLine()).startsWith("220 ");
            sendLine(out, "EHLO client.example");
            readMultiLineResponse(in);

            // Start a transaction with MAIL FROM
            sendLine(out, "MAIL FROM:<first@localhost>");
            assertThat(in.readLine()).isEqualTo("250 OK");

            // RFC 5321 §4.1.4: nested MAIL during an active transaction must return 503
            sendLine(out, "MAIL FROM:<second@localhost>");
            assertThat(in.readLine()).isEqualTo("503 Nested MAIL command");

            // Original transaction remains intact through RCPT and another nested MAIL attempt
            sendLine(out, "RCPT TO:<recipient@localhost>");
            assertThat(in.readLine()).isEqualTo("250 OK");
            sendLine(out, "MAIL FROM:<>");
            assertThat(in.readLine()).isEqualTo("503 Nested MAIL command");

            sendLine(out, "DATA");
            assertThat(in.readLine()).startsWith("354 ");
            sendLine(out, "Subject: first tx\r\n\r\nbody\r\n.");
            assertThat(in.readLine()).isEqualTo("250 OK");

            // After DATA completes, a new transaction (including null reverse-path) is allowed,
            // and a nested MAIL after MAIL FROM:<> is also rejected until RSET clears it.
            sendLine(out, "MAIL FROM:<>");
            assertThat(in.readLine()).isEqualTo("250 OK");
            sendLine(out, "MAIL FROM:<second@localhost>");
            assertThat(in.readLine()).isEqualTo("503 Nested MAIL command");

            sendLine(out, "RSET");
            assertThat(in.readLine()).isEqualTo("250 OK");
            sendLine(out, "MAIL FROM:<second@localhost>");
            assertThat(in.readLine()).isEqualTo("250 OK");
            sendLine(out, "RCPT TO:<recipient@localhost>");
            assertThat(in.readLine()).isEqualTo("250 OK");
            sendLine(out, "DATA");
            assertThat(in.readLine()).startsWith("354 ");
            sendLine(out, "Subject: second tx\r\n\r\nbody 2\r\n.");
            assertThat(in.readLine()).isEqualTo("250 OK");

            sendLine(out, "QUIT");
            assertThat(in.readLine()).startsWith("221 ");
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
        try (Socket socket = new Socket(hostAddress, port);
             OutputStream out = socket.getOutputStream();
             BufferedReader in = new BufferedReader(
                 new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8))) {
            assertThat(in.readLine()).startsWith("220 ");
            sendLine(out, "EHLO client.example");
            readMultiLineResponse(in);

            sendLine(out, "MAIL FROM:<sender@localhost>");
            assertThat(in.readLine()).isEqualTo("250 OK");

            // RFC 5321 §4.1.1.3: empty/blank forward-path is not valid in RCPT TO
            sendLine(out, "RCPT TO:<>");
            assertThat(in.readLine()).startsWith("501 ");
            sendLine(out, "RCPT TO:<   >");
            assertThat(in.readLine()).startsWith("501 ");

            // No recipient was added, so DATA must still fail with 503
            sendLine(out, "DATA");
            assertThat(in.readLine()).isEqualTo("503 RCPT command(s) required");

            // Valid recipient still succeeds in the same transaction
            sendLine(out, "RCPT TO:<recipient@localhost>");
            assertThat(in.readLine()).isEqualTo("250 OK");
            sendLine(out, "DATA");
            assertThat(in.readLine()).startsWith("354 ");
            sendLine(out, "Subject: valid rcpt\r\n\r\nbody\r\n.");
            assertThat(in.readLine()).isEqualTo("250 OK");

            sendLine(out, "QUIT");
            assertThat(in.readLine()).startsWith("221 ");
        }

        assertThat(greenMail.waitForIncomingEmail(1)).isTrue();
        MimeMessage[] messages = greenMail.getReceivedMessages();
        assertThat(messages).hasSize(1);
        assertThat(messages[0].getSubject()).isEqualTo("valid rcpt");
    }

    @Test
    public void vrfyRequiresArgument() throws Exception {
        try (Socket socket = new Socket(hostAddress, port);
             OutputStream out = socket.getOutputStream();
             BufferedReader in = new BufferedReader(
                 new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8))) {
            assertThat(in.readLine()).startsWith("220 ");

            // RFC 5321 §4.1.1.6: VRFY requires SP String
            sendLine(out, "VRFY");
            assertThat(in.readLine()).isEqualTo("501 Syntax: VRFY address");
            sendLine(out, "VRFY ");
            assertThat(in.readLine()).isEqualTo("501 Syntax: VRFY address");
            sendLine(out, "VRFY   ");
            assertThat(in.readLine()).isEqualTo("501 Syntax: VRFY address");

            sendLine(out, "VRFY user@localhost");
            assertThat(in.readLine()).startsWith("252 ");
            sendLine(out, "vrfy postmaster");
            assertThat(in.readLine()).startsWith("252 ");

            sendLine(out, "QUIT");
            assertThat(in.readLine()).startsWith("221 ");
        }
    }

    @Test
    public void mailAndRcptValidateParametersAndQuotedPaths() throws Exception {
        try (Socket socket = new Socket(hostAddress, port);
             OutputStream out = socket.getOutputStream();
             BufferedReader in = new BufferedReader(
                 new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8))) {
            assertThat(in.readLine()).startsWith("220 ");
            sendLine(out, "EHLO client.example");
            readMultiLineResponse(in);

            // Missing space before parameters, trailing space, whitespace-only path -> 501
            sendLine(out, "MAIL FROM:<sender@localhost>GARBAGE");
            assertThat(in.readLine()).startsWith("501 ");
            sendLine(out, "MAIL FROM:<sender@localhost> ");
            assertThat(in.readLine()).startsWith("501 ");
            sendLine(out, "MAIL FROM:<   >");
            assertThat(in.readLine()).startsWith("501 ");

            // Invalid/duplicate parameter values -> 501; unrecognized ESMTP parameters -> 555
            sendLine(out, "MAIL FROM:<sender@localhost> BODY=INVALID");
            assertThat(in.readLine()).startsWith("501 ");
            sendLine(out, "MAIL FROM:<sender@localhost> SMTPUTF8=yes");
            assertThat(in.readLine()).startsWith("501 ");
            sendLine(out, "MAIL FROM:<sender@localhost> BODY=7BIT BODY=8BITMIME");
            assertThat(in.readLine()).startsWith("501 ");
            sendLine(out, "MAIL FROM:<sender@localhost> FOOBAR=123");
            assertThat(in.readLine()).startsWith("555 ");
            sendLine(out, "MAIL FROM:<sender@localhost> NOTSMTPUTF8");
            assertThat(in.readLine()).startsWith("555 ");

            // Valid MAIL with quoted '>' in local-part and valid ESMTP parameters -> 250
            sendLine(out, "MAIL FROM:<\"a>b\"@localhost> BODY=8BITMIME SMTPUTF8 AUTH=<>");
            assertThat(in.readLine()).isEqualTo("250 OK");

            // RCPT missing space before params, trailing space, invalid/unsupported params
            sendLine(out, "RCPT TO:<rcpt@localhost>GARBAGE");
            assertThat(in.readLine()).startsWith("501 ");
            sendLine(out, "RCPT TO:<rcpt@localhost> ");
            assertThat(in.readLine()).startsWith("501 ");
            sendLine(out, "RCPT TO:<rcpt@localhost> NOTIFY");
            assertThat(in.readLine()).startsWith("501 ");
            sendLine(out, "RCPT TO:<rcpt@localhost> FOOBAR=123");
            assertThat(in.readLine()).startsWith("555 ");

            // Valid RCPT with quoted '>' in local-part and DSN parameters -> 250
            sendLine(out, "RCPT TO:<\"c>d\"@localhost> NOTIFY=NEVER ORCPT=rfc822;c@localhost");
            assertThat(in.readLine()).isEqualTo("250 OK");

            sendLine(out, "DATA");
            assertThat(in.readLine()).startsWith("354 ");
            sendLine(out, "Subject: quoted path\r\n\r\nbody\r\n.");
            assertThat(in.readLine()).isEqualTo("250 OK");

            sendLine(out, "QUIT");
            assertThat(in.readLine()).startsWith("221 ");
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

            try (Socket socket = new Socket(InetAddress.getLoopbackAddress(), serverSocket.getLocalPort());
                 OutputStream out = socket.getOutputStream();
                 BufferedReader in = new BufferedReader(
                     new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8))) {
                assertThat(in.readLine()).startsWith("220 ");
                sendLine(out, "EHLO check.example");
                readMultiLineResponse(in);

                // First MAIL FROM:<> must invoke checkSender(state, null) and be rejected
                sendLine(out, "MAIL FROM:<>");
                assertThat(in.readLine()).isEqualTo("550 Null sender not allowed");

                // AUTH=SMTPUTF8 must NOT falsely set smtpUtf8=true
                sendLine(out, "MAIL FROM:<sender@localhost> AUTH=SMTPUTF8");
                assertThat(in.readLine()).isEqualTo("250 OK");
                sendLine(out, "RCPT TO:<recipient@localhost>");
                assertThat(in.readLine()).isEqualTo("250 OK");
                sendLine(out, "DATA");
                assertThat(in.readLine()).startsWith("354 ");
                sendLine(out, "Subject: auth param\r\n\r\nbody\r\n.");
                assertThat(in.readLine()).isEqualTo("250 OK");

                // Standalone SMTPUTF8 parameter sets smtpUtf8=true
                sendLine(out, "MAIL FROM:<sender@localhost> SMTPUTF8");
                assertThat(in.readLine()).isEqualTo("250 OK");
                sendLine(out, "RCPT TO:<recipient@localhost>");
                assertThat(in.readLine()).isEqualTo("250 OK");
                sendLine(out, "DATA");
                assertThat(in.readLine()).startsWith("354 ");
                sendLine(out, "Subject: utf8 param\r\n\r\nbody\r\n.");
                assertThat(in.readLine()).isEqualTo("250 OK");

                sendLine(out, "QUIT");
                assertThat(in.readLine()).startsWith("221 ");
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

            try (Socket socket = new Socket(InetAddress.getLoopbackAddress(), serverSocket.getLocalPort());
                 OutputStream out = socket.getOutputStream();
                 BufferedReader in = new BufferedReader(
                     new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8))) {
                assertThat(in.readLine()).startsWith("220 ");
                sendLine(out, "EHLO parseerr.example");
                readMultiLineResponse(in);

                // First DATA fails MIME parsing -> 451, transaction cleared, session remains open
                sendLine(out, "MAIL FROM:<sender@localhost>");
                assertThat(in.readLine()).isEqualTo("250 OK");
                sendLine(out, "RCPT TO:<recipient@localhost>");
                assertThat(in.readLine()).isEqualTo("250 OK");
                sendLine(out, "DATA");
                assertThat(in.readLine()).startsWith("354 ");
                sendLine(out, "Subject: bad\r\n\r\nbody\r\n.");
                assertThat(in.readLine()).isEqualTo("451 Requested action aborted: local error in processing");

                // Transaction must have been cleared
                sendLine(out, "DATA");
                assertThat(in.readLine()).isEqualTo("503 MAIL command required");

                // Subsequent transaction on the same connection succeeds
                sendLine(out, "MAIL FROM:<sender@localhost>");
                assertThat(in.readLine()).isEqualTo("250 OK");
                sendLine(out, "RCPT TO:<recipient@localhost>");
                assertThat(in.readLine()).isEqualTo("250 OK");
                sendLine(out, "DATA");
                assertThat(in.readLine()).startsWith("354 ");
                sendLine(out, "Subject: recovered\r\n\r\nbody\r\n.");
                assertThat(in.readLine()).isEqualTo("250 OK");

                sendLine(out, "QUIT");
                assertThat(in.readLine()).startsWith("221 ");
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

            try (Socket socket = new Socket(InetAddress.getLoopbackAddress(), serverSocket.getLocalPort());
                 OutputStream out = socket.getOutputStream();
                 BufferedReader in = new BufferedReader(
                     new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8))) {
                assertThat(in.readLine()).startsWith("220 ");
                sendLine(out, "EHLO badtls.example");
                readMultiLineResponse(in);
                sendLine(out, "STARTTLS");
                assertThat(in.readLine()).startsWith("220 ");
                // Send invalid non-TLS bytes to trigger SSLException on the server
                sendLine(out, "NOT_A_TLS_CLIENT_HELLO");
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

            try (Socket socket = new Socket(InetAddress.getLoopbackAddress(), serverSocket.getLocalPort());
                 BufferedReader in = new BufferedReader(
                     new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8))) {
                assertThat(in.readLine()).startsWith("220 ");
                socket.setSoLinger(true, 0);
            }

            handlerThread.join(5000);
            assertThat(handlerThread.isAlive()).isFalse();
        }
        assertThat(resetHandlerError.get()).isNull();
    }

    @Test
    public void testGreetingAndReceivedHeaderUseRfcCompliantFormat() throws Exception {
        String expectedServerLiteral = "[" + hostAddress + "]";
        try (Socket socket = new Socket(hostAddress, port);
             OutputStream out = socket.getOutputStream();
             BufferedReader in = new BufferedReader(
                 new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8))) {
            String greeting = in.readLine();
            assertThat(greeting)
                .startsWith("220 " + expectedServerLiteral + " GreenMail SMTP Service ")
                .doesNotContain("220 /");

            sendLine(out, "HELO trace.example");
            assertThat(in.readLine()).isEqualTo("250 " + expectedServerLiteral);

            sendLine(out, "EHLO trace.example");
            List<String> ehloLines = readMultiLineResponse(in);
            assertThat(ehloLines.get(0)).isEqualTo("250-" + expectedServerLiteral);

            sendLine(out, "MAIL FROM:<sender@localhost>");
            assertThat(in.readLine()).isEqualTo("250 OK");
            sendLine(out, "RCPT TO:<rcpt@localhost>");
            assertThat(in.readLine()).isEqualTo("250 OK");
            sendLine(out, "DATA");
            assertThat(in.readLine()).startsWith("354 ");
            sendLine(out, "Subject: trace header test");
            sendLine(out, "");
            sendLine(out, "body");
            sendLine(out, ".");
            assertThat(in.readLine()).isEqualTo("250 OK");

            sendLine(out, "QUIT");
            assertThat(in.readLine())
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

            try (Socket socket = new Socket(InetAddress.getLoopbackAddress(), serverSocket.getLocalPort());
                 OutputStream out = socket.getOutputStream();
                 BufferedReader in = new BufferedReader(
                     new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8))) {
                assertThat(in.readLine()).startsWith("220 ");

                sendLine(out, "EHLO client.example");
                assertThat(readMultiLineResponse(in)).isNotEmpty();

                String plainToken = Base64.getEncoder().encodeToString("\0user\0secret".getBytes(StandardCharsets.UTF_8));
                sendLine(out, "AUTH PLAIN " + plainToken);
                assertThat(in.readLine()).isEqualTo("451 Requested action aborted: local error in processing");

                // Session must remain open and usable after the failed command.
                sendLine(out, "NOOP");
                assertThat(in.readLine()).isEqualTo("250 Is that all?");

                sendLine(out, "MAIL FROM:<sender@localhost>");
                assertThat(in.readLine()).isEqualTo("250 OK");
                sendLine(out, "RCPT TO:<recipient@localhost>");
                assertThat(in.readLine()).isEqualTo("250 OK");
                sendLine(out, "DATA");
                assertThat(in.readLine()).startsWith("354 ");
                sendLine(out, "Subject: after runtime error");
                sendLine(out, "");
                sendLine(out, "still works");
                sendLine(out, ".");
                assertThat(in.readLine()).isEqualTo("250 OK");

                sendLine(out, "QUIT");
                assertThat(in.readLine()).startsWith("221 ");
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
        try (Socket socket = new Socket(limitedServer.getSmtp().getBindTo(), limitedServer.getSmtp().getPort());
             OutputStream out = socket.getOutputStream();
             BufferedReader in = new BufferedReader(
                 new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8))) {
            assertThat(in.readLine()).startsWith("220 ");

            sendLine(out, "EHLO size.example");
            List<String> ehloLines = readMultiLineResponse(in);
            assertThat(ehloLines).contains("250-SIZE 128");

            // Invalid SIZE syntax
            sendLine(out, "MAIL FROM:<sender@localhost> SIZE");
            assertThat(in.readLine()).startsWith("501 ");
            sendLine(out, "MAIL FROM:<sender@localhost> SIZE=abc");
            assertThat(in.readLine()).startsWith("501 ");
            sendLine(out, "MAIL FROM:<sender@localhost> SIZE=-5");
            assertThat(in.readLine()).startsWith("501 ");
            sendLine(out, "MAIL FROM:<sender@localhost> SIZE=123456789012345678901");
            assertThat(in.readLine()).startsWith("501 ");

            // Declared SIZE exceeding configured limit (including 20-digit value overflowing long)
            sendLine(out, "MAIL FROM:<sender@localhost> SIZE=129");
            assertThat(in.readLine()).startsWith("552 5.3.4 ");
            sendLine(out, "MAIL FROM:<sender@localhost> SIZE=99999999999999999999");
            assertThat(in.readLine()).startsWith("552 5.3.4 ");

            // Declared SIZE within limit, but actual DATA exceeds configured 128-byte limit
            sendLine(out, "MAIL FROM:<sender@localhost> SIZE=128");
            assertThat(in.readLine()).isEqualTo("250 OK");
            sendLine(out, "RCPT TO:<rcpt@localhost>");
            assertThat(in.readLine()).isEqualTo("250 OK");
            sendLine(out, "DATA");
            assertThat(in.readLine()).startsWith("354 ");
            sendLine(out, "Subject: too big");
            sendLine(out, "");
            sendLine(out, "A".repeat(200));
            sendLine(out, ".");
            assertThat(in.readLine()).startsWith("552 5.3.4 ");

            // Declared SIZE and actual DATA both within configured limit
            sendLine(out, "MAIL FROM:<sender@localhost> SIZE=30");
            assertThat(in.readLine()).isEqualTo("250 OK");
            sendLine(out, "RCPT TO:<rcpt@localhost>");
            assertThat(in.readLine()).isEqualTo("250 OK");
            sendLine(out, "DATA");
            assertThat(in.readLine()).startsWith("354 ");
            sendLine(out, "Subject: fits");
            sendLine(out, "");
            sendLine(out, "ok");
            sendLine(out, ".");
            assertThat(in.readLine()).isEqualTo("250 OK");

            sendLine(out, "QUIT");
            assertThat(in.readLine()).startsWith("221 ");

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
        try (Socket socket = new Socket(zeroLimitServer.getSmtp().getBindTo(), zeroLimitServer.getSmtp().getPort());
             OutputStream out = socket.getOutputStream();
             BufferedReader in = new BufferedReader(
                 new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8))) {
            assertThat(in.readLine()).startsWith("220 ");

            sendLine(out, "EHLO nosize.example");
            List<String> ehloLines = readMultiLineResponse(in);
            assertThat(ehloLines).noneMatch(line -> line.contains("SIZE"));

            // SIZE is not advertised when maxDataSize == 0, so MAIL SIZE parameter must be rejected with 555
            sendLine(out, "MAIL FROM:<sender@localhost> SIZE=0");
            assertThat(in.readLine()).startsWith("555 5.5.4 ");
            sendLine(out, "MAIL FROM:<sender@localhost> SIZE=10");
            assertThat(in.readLine()).startsWith("555 5.5.4 ");

            // MAIL without SIZE parameter is still accepted
            sendLine(out, "MAIL FROM:<sender@localhost>");
            assertThat(in.readLine()).isEqualTo("250 OK");

            sendLine(out, "QUIT");
            assertThat(in.readLine()).startsWith("221 ");
        } finally {
            zeroLimitServer.stop();
        }
    }

    @Test
    public void mailEsmtpParametersRejectedAfterHeloAndAcceptedAfterEhlo() throws Exception {
        try (Socket socket = new Socket(hostAddress, port);
             OutputStream out = socket.getOutputStream();
             BufferedReader in = new BufferedReader(
                 new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8))) {
            assertThat(in.readLine()).startsWith("220 ");

            // Plain HELO does not negotiate ESMTP extensions
            sendLine(out, "HELO plain.example");
            assertThat(in.readLine()).startsWith("250 ");

            sendLine(out, "MAIL FROM:<sender@localhost> BODY=8BITMIME");
            assertThat(in.readLine()).startsWith("555 5.5.4 ");
            sendLine(out, "MAIL FROM:<sender@localhost> SMTPUTF8");
            assertThat(in.readLine()).startsWith("555 5.5.4 ");
            sendLine(out, "MAIL FROM:<sender@localhost> SIZE=10");
            assertThat(in.readLine()).startsWith("555 5.5.4 ");
            sendLine(out, "MAIL FROM:<sender@localhost> AUTH=<>");
            assertThat(in.readLine()).startsWith("555 5.5.4 ");
            sendLine(out, "MAIL FROM:<sender@localhost> AUTH <>");
            assertThat(in.readLine()).startsWith("555 5.5.4 ");

            // Upgrading to EHLO enables ESMTP MAIL parameters
            sendLine(out, "EHLO esmtp.example");
            readMultiLineResponse(in);
            sendLine(out, "MAIL FROM:<sender@localhost> BODY=8BITMIME SMTPUTF8 SIZE=10 AUTH=<>");
            assertThat(in.readLine()).isEqualTo("250 OK");

            sendLine(out, "QUIT");
            assertThat(in.readLine()).startsWith("221 ");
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

        try (Socket socket = new Socket(hostAddress, port);
             OutputStream out = socket.getOutputStream();
             BufferedReader in = new BufferedReader(
                 new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8))) {
            assertThat(in.readLine()).startsWith("220 ");
            sendLine(out, "HELO multi.example");
            assertThat(in.readLine()).startsWith("250 ");

            // 1. Partial failure (2 of 3 succeed) -> 250 OK (no client retry/duplicates)
            sendLine(out, "MAIL FROM:<sender@localhost>");
            assertThat(in.readLine()).isEqualTo("250 OK");
            sendLine(out, "RCPT TO:<first@localhost>");
            assertThat(in.readLine()).isEqualTo("250 OK");
            sendLine(out, "RCPT TO:<fail@localhost>");
            assertThat(in.readLine()).isEqualTo("250 OK");
            sendLine(out, "RCPT TO:<third@localhost>");
            assertThat(in.readLine()).isEqualTo("250 OK");
            sendLine(out, "DATA");
            assertThat(in.readLine()).startsWith("354 ");
            sendLine(out, "Subject: partial delivery");
            sendLine(out, "");
            sendLine(out, "body");
            sendLine(out, ".");
            assertThat(in.readLine()).isEqualTo("250 OK");

            // 2. Total failure (0 of 1 succeed) -> 451
            sendLine(out, "MAIL FROM:<sender@localhost>");
            assertThat(in.readLine()).isEqualTo("250 OK");
            sendLine(out, "RCPT TO:<fail@localhost>");
            assertThat(in.readLine()).isEqualTo("250 OK");
            sendLine(out, "DATA");
            assertThat(in.readLine()).startsWith("354 ");
            sendLine(out, "Subject: total failure");
            sendLine(out, "");
            sendLine(out, "body");
            sendLine(out, ".");
            assertThat(in.readLine()).isEqualTo("451 Requested action aborted: local error in processing");

            sendLine(out, "QUIT");
            assertThat(in.readLine()).startsWith("221 ");
        }

        // 2 delivered messages (first@localhost, third@localhost) + 1 RFC 3464 failure DSN to sender@localhost
        // (no DSN for the 451-rejected second transaction per RFC 3461 §5.2.1)
        MimeMessage[] received = greenMail.getReceivedMessages();
        assertThat(received).hasSize(3);
        assertThat(received[2].getContentType()).contains("multipart/report").contains("report-type=delivery-status");
        assertThat(received[2].getHeader("Return-Path")).containsExactly("<>");
    }

    private static void sendLine(OutputStream out, String line) throws IOException {
        out.write((line + "\r\n").getBytes(StandardCharsets.UTF_8));
        out.flush();
    }

    private static List<String> readMultiLineResponse(BufferedReader in) throws IOException {
        List<String> lines = new ArrayList<>();
        String line;
        while ((line = in.readLine()) != null) {
            lines.add(line);
            if (line.length() >= 4 && line.charAt(3) == ' ') {
                break;
            }
        }
        return lines;
    }
}
