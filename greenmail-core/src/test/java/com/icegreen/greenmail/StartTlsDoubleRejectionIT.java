package com.icegreen.greenmail;

import com.icegreen.greenmail.util.DummySSLSocketFactory;
import com.icegreen.greenmail.util.GreenMail;
import com.icegreen.greenmail.util.ServerSetup;
import com.icegreen.greenmail.util.ServerSetupTest;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Verifies that issuing STARTTLS twice on the same connection is rejected,
 * as the TLS layer should already be active after the first upgrade.
 */
public class StartTlsDoubleRejectionIT {
    private GreenMail greenMail;

    @Before
    public void setup() {
        greenMail = new GreenMail(ServerSetupTest.SMTP_POP3_IMAP);
        greenMail.getSmtp().getServerSetup().setStartTlsEnabled(true);
        greenMail.getImap().getServerSetup().setStartTlsEnabled(true);
        greenMail.getPop3().getServerSetup().setStartTlsEnabled(true);
        greenMail.start();
        greenMail.setUser("user@localhost", "user", "secret");
    }

    @After
    public void tearDown() {
        greenMail.stop();
    }

    @Test
    public void smtpRejectsDoubleStartTls() throws Exception {
        try (SslSession session = new SslSession(greenMail.getSmtp().getServerSetup())) {
            // Read server greeting
            assertThat(session.readLine()).startsWith("220");

            // Send EHLO
            session.send("EHLO localhost");
            String line;
            do {
                line = session.readLine();
                assertThat(line).startsWith("250");
            } while (line.startsWith("250-"));

            // Send STARTTLS
            session.send("STARTTLS");
            assertThat(session.readLine()).startsWith("220");

            // Upgrade to SSL
            session.upgradeToSsl();

            // Send STARTTLS again — should be rejected since TLS is already active
            session.send("STARTTLS");
            String response = session.readLine();
            assertThat(response).startsWith("554");
            assertThat(response).contains("TLS already active");
        }
    }

    @Test
    public void imapRejectsDoubleStartTls() throws Exception {
        try (SslSession session = new SslSession(ServerSetupTest.IMAP)) {
            // Read server greeting
            assertThat(session.readLine()).startsWith("* OK");

            // Send STARTTLS
            session.send("A1 STARTTLS");
            assertThat(session.readLine()).startsWith("A1 OK");

            // Upgrade to SSL
            session.upgradeToSsl();

            // Send STARTTLS again — should be rejected since TLS is already active
            session.send("A2 STARTTLS");
            String response = session.readLine();
            assertThat(response).startsWith("A2 BAD");
            assertThat(response).contains("TLS already active");
        }
    }

    @Test
    public void pop3RejectsDoubleStls() throws Exception {
        try (SslSession session = new SslSession(ServerSetupTest.POP3)) {
            // Read server greeting
            assertThat(session.readLine()).startsWith("+OK");

            // Send STLS
            session.send("STLS");
            assertThat(session.readLine()).startsWith("+OK");

            // Upgrade to SSL
            session.upgradeToSsl();

            // Send STLS again — should be rejected since TLS is already active
            session.send("STLS");
            String response = session.readLine();
            assertThat(response).contains("-ERR");
            assertThat(response).contains("TLS already active");
        }
    }

    /**
     * A line-based socket client that supports upgrading to SSL/TLS mid-session.
     * Uses DummySSLSocketFactory to match the server's SSL configuration.
     */
    private static class SslSession implements AutoCloseable {
        private Socket socket;
        private OutputStream out;
        private BufferedReader in;

        SslSession(ServerSetup setup) throws IOException {
            socket = new Socket(setup.getBindAddress(), setup.getPort());
            socket.setTcpNoDelay(true);
            out = socket.getOutputStream();
            in = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
        }

        void send(String line) throws IOException {
            out.write((line + "\r\n").getBytes(StandardCharsets.UTF_8));
            out.flush();
        }

        String readLine() throws IOException {
            return in.readLine();
        }

        void upgradeToSsl() throws IOException {
            // Drain any remaining bytes from the plain socket before upgrading to SSL.
            // BufferedReader.readLine() may leave trailing bytes (e.g., '\n' from '\r\n')
            // in the socket buffer. If these bytes remain when the SSL handshake starts,
            // the SSL layer will interpret them as invalid SSL records, causing
            // "Unsupported or unrecognized SSL message".
            socket.setSoTimeout(100);
            try {
                int b;
                while ((b = socket.getInputStream().read()) != -1) {
                    // Discard remaining bytes
                }
            } catch (java.net.SocketTimeoutException e) {
                // Expected — no more data available
            } finally {
                socket.setSoTimeout(0);
            }

            SSLSocketFactory factory = DummySSLSocketFactory.getDefault();
            SSLSocket sslSocket = (SSLSocket) factory.createSocket(
                socket,
                socket.getInetAddress().getHostAddress(),
                socket.getPort(),
                true
            );
            sslSocket.startHandshake();
            socket = sslSocket;
            out = sslSocket.getOutputStream();
            in = new BufferedReader(new InputStreamReader(sslSocket.getInputStream(), StandardCharsets.UTF_8));
        }

        @Override
        public void close() throws IOException {
            socket.close();
        }
    }
}
