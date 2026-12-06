package com.icegreen.greenmail.smtp;

import com.icegreen.greenmail.junit.GreenMailRule;
import com.icegreen.greenmail.smtp.auth.AuthenticationState;
import com.icegreen.greenmail.smtp.auth.UsernameAuthentication;
import com.icegreen.greenmail.smtp.commands.AuthCommand;
import com.icegreen.greenmail.user.UserException;
import com.icegreen.greenmail.util.DummySSLSocketFactory;
import com.icegreen.greenmail.util.GreenMail;
import com.icegreen.greenmail.util.ServerSetupTest;
import org.eclipse.angus.mail.smtp.SMTPTransport;
import jakarta.mail.MessagingException;
import jakarta.mail.Session;
import jakarta.mail.URLName;
import jakarta.mail.internet.MimeMessage;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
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
            smtpTransport.issueCommand("AUTH LOGIN ", 334);
            assertThat(smtpTransport.getLastServerResponse()).isEqualToNormalizingWhitespace("334 VXNlcm5hbWU6" /* Username: */);
            smtpTransport.issueCommand(Base64.getEncoder().encodeToString("test".getBytes(StandardCharsets.US_ASCII)), -1);
            assertThat(smtpTransport.getLastServerResponse()).isEqualToNormalizingWhitespace("334 UGFzc3dvcmQ6" /* Password: */);
            smtpTransport.issueCommand(Base64.getEncoder().encodeToString("testpass".getBytes(StandardCharsets.US_ASCII)), -1);
            assertThat(smtpTransport.getLastServerResponse()).isEqualToNormalizingWhitespace(AuthCommand.AUTH_CREDENTIALS_INVALID);

            // Try again but create user
            greenMail.getUserManager().createUser("test@localhost", "test", "testpass");
            smtpTransport.issueCommand("AUTH LOGIN ", 334);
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

            // Undecodable base64: answer 535 and keep the connection open.
            smtpTransport.issueCommand("AUTH PLAIN !!!not-base64!!!", -1);
            assertThat(smtpTransport.getLastServerResponse()).isEqualToNormalizingWhitespace(AuthCommand.AUTH_CREDENTIALS_INVALID);
            smtpTransport.issueCommand("NOOP", -1);
            assertThat(smtpTransport.getLastServerResponse()).isEqualToNormalizingWhitespace("250 Is that all?");

            // A decoded PLAIN message carrying CR/LF is rejected by the SASL parser; same reply.
            smtpTransport.issueCommand("AUTH PLAIN " + Base64.getEncoder().encodeToString(
                "\u0000crlf\r\nuser\u0000pwd".getBytes(StandardCharsets.UTF_8)), -1);
            assertThat(smtpTransport.getLastServerResponse()).isEqualToNormalizingWhitespace(AuthCommand.AUTH_CREDENTIALS_INVALID);
            smtpTransport.issueCommand("NOOP", -1);
            assertThat(smtpTransport.getLastServerResponse()).isEqualToNormalizingWhitespace("250 Is that all?");

            // XOAUTH2 initial response without the required parts: same reply.
            smtpTransport.issueCommand("AUTH XOAUTH2 " + Base64.getEncoder().encodeToString(
                "user=x".getBytes(StandardCharsets.UTF_8)), -1);
            assertThat(smtpTransport.getLastServerResponse()).isEqualToNormalizingWhitespace(AuthCommand.AUTH_CREDENTIALS_INVALID);
            smtpTransport.issueCommand("NOOP", -1);
            assertThat(smtpTransport.getLastServerResponse()).isEqualToNormalizingWhitespace("250 Is that all?");

            // LOGIN exchange with an undecodable base64 user name/password: same reply.
            smtpTransport.issueCommand("AUTH LOGIN", 334);
            assertThat(smtpTransport.getLastServerResponse()).isEqualToNormalizingWhitespace("334 VXNlcm5hbWU6" /* Username: */);
            smtpTransport.issueCommand("!!!baduser!!!", -1);
            assertThat(smtpTransport.getLastServerResponse()).isEqualToNormalizingWhitespace("334 UGFzc3dvcmQ6" /* Password: */);
            smtpTransport.issueCommand("!!!badpass!!!", -1);
            assertThat(smtpTransport.getLastServerResponse()).isEqualToNormalizingWhitespace(AuthCommand.AUTH_CREDENTIALS_INVALID);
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
            assertThat(lines).hasSize(5);
            assertThat(lines.get(0)).startsWith("250-");
            assertThat(lines.subList(1, lines.size())).containsExactly(
                "250-STARTTLS",
                "250-AUTH " + AuthCommand.SUPPORTED_AUTH_MECHANISM,
                "250-8BITMIME",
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
                "250-8BITMIME",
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
                "250-8BITMIME",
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
