package com.icegreen.greenmail.imap.commands;

import com.icegreen.greenmail.imap.ImapHandler;
import com.icegreen.greenmail.imap.ImapRequestLineReader;
import com.icegreen.greenmail.imap.ImapResponse;
import com.icegreen.greenmail.imap.ImapSessionImpl;
import com.icegreen.greenmail.junit.GreenMailRule;
import com.icegreen.greenmail.util.DummySSLSocketFactory;
import com.icegreen.greenmail.util.ServerSetup;
import com.icegreen.greenmail.util.ServerSetupTest;
import org.junit.Rule;
import org.junit.Test;

import javax.net.ssl.SSLSocket;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;

public class StartTlsCommandTest {
    private static final String CRLF = "\r\n";

    @Rule
    public final GreenMailRule greenMail = new GreenMailRule(new ServerSetup[]{
        ServerSetupTest.IMAP.dynamicPort(),
        ServerSetupTest.IMAPS.dynamicPort()
    });

    @Test
    public void capabilityAdvertisesStartTlsOnlyInPlaintextNonAuthenticatedState() throws IOException {
        greenMail.setUser("foo@localhost", "pwd");
        try (RawImapClient client = new RawImapClient(
                greenMail.getImap().getBindTo(), greenMail.getImap().getPort())) {
            assertThat(client.readLine()).startsWith("* OK");

            List<String> preAuthCaps = client.command("a1", "CAPABILITY");
            assertThat(preAuthCaps).anyMatch(line -> line.startsWith("* CAPABILITY ") && line.contains(" STARTTLS"));
            assertThat(preAuthCaps.get(preAuthCaps.size() - 1)).startsWith("a1 OK ");

            List<String> login = client.command("a2", "LOGIN foo@localhost pwd");
            assertThat(login.get(login.size() - 1)).startsWith("a2 OK ");

            // RFC 3501 §6.2.1: STARTTLS is not valid in AUTHENTICATED state, so omit from CAPABILITY
            List<String> authCaps = client.command("a3", "CAPABILITY");
            assertThat(authCaps).anyMatch(line -> line.startsWith("* CAPABILITY ") && !line.contains("STARTTLS"));
            assertThat(authCaps.get(authCaps.size() - 1)).startsWith("a3 OK ");

            List<String> select = client.command("a4", "SELECT INBOX");
            assertThat(select.get(select.size() - 1)).startsWith("a4 OK ");

            // Still omitted in SELECTED state
            List<String> selectedCaps = client.command("a5", "CAPABILITY");
            assertThat(selectedCaps).anyMatch(line -> line.startsWith("* CAPABILITY ") && !line.contains("STARTTLS"));
            assertThat(selectedCaps.get(selectedCaps.size() - 1)).startsWith("a5 OK ");
        }
    }

    @Test
    public void capabilityOmitsStartTlsWhenDisabledAndStartTlsReturnsTaggedBad() throws IOException {
        greenMail.getImap().getServerSetup().setStartTlsEnabled(false);
        try (RawImapClient client = new RawImapClient(
                greenMail.getImap().getBindTo(), greenMail.getImap().getPort())) {
            assertThat(client.readLine()).startsWith("* OK");

            List<String> caps = client.command("a1", "CAPABILITY");
            assertThat(caps).anyMatch(line -> line.startsWith("* CAPABILITY ") && !line.contains("STARTTLS"));
            assertThat(caps.get(caps.size() - 1)).startsWith("a1 OK ");

            List<String> startTls = client.command("a2", "STARTTLS");
            assertThat(startTls).containsExactly("a2 BAD STARTTLS not available");

            // Connection must remain synchronized after tagged BAD
            List<String> noop = client.command("a3", "NOOP");
            assertThat(noop.get(noop.size() - 1)).startsWith("a3 OK ");
        }
    }

    @Test
    public void startTlsRejectsArgumentsWithTaggedBad() throws IOException {
        try (RawImapClient client = new RawImapClient(
                greenMail.getImap().getBindTo(), greenMail.getImap().getPort())) {
            assertThat(client.readLine()).startsWith("* OK");

            List<String> bad = client.command("a1", "STARTTLS unexpected");
            assertThat(bad).hasSize(1);
            assertThat(bad.get(0)).startsWith("a1 BAD ");

            List<String> noop = client.command("a2", "NOOP");
            assertThat(noop.get(noop.size() - 1)).startsWith("a2 OK ");
        }
    }

    @Test
    public void startTlsRejectedInAuthenticatedAndSelectedStatesPreservingSession() throws IOException {
        greenMail.setUser("foo@localhost", "pwd");
        try (RawImapClient client = new RawImapClient(
                greenMail.getImap().getBindTo(), greenMail.getImap().getPort())) {
            assertThat(client.readLine()).startsWith("* OK");

            List<String> login = client.command("a1", "LOGIN foo@localhost pwd");
            assertThat(login.get(login.size() - 1)).startsWith("a1 OK ");

            // Rejected in AUTHENTICATED state without dropping auth state (RFC 3501 §7.1.3 -> tagged BAD)
            List<String> authStartTls = client.command("a2", "STARTTLS");
            assertThat(authStartTls).hasSize(1);
            assertThat(authStartTls.get(0)).startsWith("a2 BAD ");

            // Session must still be authenticated
            List<String> select = client.command("a3", "SELECT INBOX");
            assertThat(select.get(select.size() - 1)).startsWith("a3 OK ");

            // Rejected in SELECTED state without deselecting mailbox (RFC 3501 §7.1.3 -> tagged BAD)
            List<String> selectedStartTls = client.command("a4", "STARTTLS");
            assertThat(selectedStartTls).hasSize(1);
            assertThat(selectedStartTls.get(0)).startsWith("a4 BAD ");

            // Mailbox must still be selected (CLOSE is only valid in SELECTED state)
            List<String> close = client.command("a5", "CLOSE");
            assertThat(close.get(close.size() - 1)).startsWith("a5 OK ");
        }
    }

    @Test
    public void startTlsUpgradesConnectionOmitsCapabilityAndRejectsSecondStartTlsWithTaggedBad() throws IOException {
        greenMail.setUser("foo@localhost", "pwd");
        try (RawImapClient client = new RawImapClient(
                greenMail.getImap().getBindTo(), greenMail.getImap().getPort())) {
            assertThat(client.readLine()).startsWith("* OK");

            // Case-insensitive command name
            List<String> startTls = client.command("a1", "starttls");
            assertThat(startTls).containsExactly("a1 OK BEGIN STARTTLS");

            client.upgradeToTls();

            // Post-TLS CAPABILITY must not advertise STARTTLS
            List<String> caps = client.command("a2", "CAPABILITY");
            assertThat(caps).anyMatch(line -> line.startsWith("* CAPABILITY ") && !line.contains("STARTTLS"));
            assertThat(caps.get(caps.size() - 1)).startsWith("a2 OK ");

            // Second STARTTLS must return tagged BAD, not untagged * BAD
            List<String> secondStartTls = client.command("a3", "STARTTLS");
            assertThat(secondStartTls).containsExactly("a3 BAD TLS already active");

            // Session remains usable in NON_AUTHENTICATED state over TLS
            List<String> login = client.command("a4", "LOGIN foo@localhost pwd");
            assertThat(login.get(login.size() - 1)).startsWith("a4 OK ");

            List<String> select = client.command("a5", "SELECT INBOX");
            assertThat(select.get(select.size() - 1)).startsWith("a5 OK ");
        }
    }

    @Test
    public void startTlsRejectedOnImplicitTlsImaps() throws IOException {
        Socket sslSocket = DummySSLSocketFactory.getDefault().createSocket(
            greenMail.getImaps().getBindTo(), greenMail.getImaps().getPort());
        try (RawImapClient client = new RawImapClient(sslSocket)) {
            assertThat(client.readLine()).startsWith("* OK");

            List<String> caps = client.command("a1", "CAPABILITY");
            assertThat(caps).anyMatch(line -> line.startsWith("* CAPABILITY ") && !line.contains("STARTTLS"));
            assertThat(caps.get(caps.size() - 1)).startsWith("a1 OK ");

            List<String> startTls = client.command("a2", "STARTTLS");
            assertThat(startTls).containsExactly("a2 BAD TLS already active");

            List<String> noop = client.command("a3", "NOOP");
            assertThat(noop.get(noop.size() - 1)).startsWith("a3 OK ");
        }
    }

    @Test
    public void upgradeFailureAfterOkClosesConnectionWithoutSecondTaggedResponse() {
        AtomicBoolean closed = new AtomicBoolean(false);
        ImapHandler failingHandler = new ImapHandler(null, null, new Socket(), ServerSetupTest.IMAP) {
            @Override
            public void upgradeConnectionToSsl() throws IOException {
                throw new IOException("Simulated TLS upgrade failure");
            }

            @Override
            public void close() {
                closed.set(true);
                super.close();
            }
        };
        ImapSessionImpl session = new ImapSessionImpl(null, null, failingHandler, "127.0.0.1");
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ImapRequestLineReader request = new ImapRequestLineReader(
            new ByteArrayInputStream(CRLF.getBytes(StandardCharsets.US_ASCII)), out);
        ImapResponse response = new ImapResponse(out);
        response.setTag("A1");

        new StartTlsCommand().process(request, response, session);

        assertThat(out.toString(StandardCharsets.US_ASCII)).isEqualTo("A1 OK BEGIN STARTTLS" + CRLF);
        assertThat(closed).isTrue();
    }

    private static final class RawImapClient implements AutoCloseable {
        private Socket socket;
        private InputStream in;
        private OutputStream out;

        RawImapClient(String host, int port) throws IOException {
            this(new Socket(host, port));
        }

        RawImapClient(Socket socket) throws IOException {
            this.socket = socket;
            this.socket.setSoTimeout(5000);
            this.socket.setTcpNoDelay(true);
            this.in = socket.getInputStream();
            this.out = socket.getOutputStream();
        }

        void upgradeToTls() throws IOException {
            SSLSocket sslSocket = (SSLSocket) DummySSLSocketFactory.getDefault().createSocket(
                socket, socket.getInetAddress().getHostAddress(), socket.getPort(), true);
            sslSocket.setSoTimeout(5000);
            sslSocket.startHandshake();
            this.socket = sslSocket;
            this.in = sslSocket.getInputStream();
            this.out = sslSocket.getOutputStream();
        }

        List<String> command(String tag, String cmd) throws IOException {
            out.write((tag + " " + cmd + CRLF).getBytes(StandardCharsets.US_ASCII));
            out.flush();
            List<String> lines = new ArrayList<>();
            String line;
            while ((line = readLine()) != null) {
                lines.add(line);
                if (line.startsWith(tag + " ")) {
                    break;
                }
            }
            return lines;
        }

        /**
         * Reads a single CRLF-delimited line directly from the underlying stream without
         * buffering ahead, so upgrading to TLS never loses bytes into a reader buffer.
         */
        String readLine() throws IOException {
            ByteArrayOutputStream buf = new ByteArrayOutputStream();
            int prev = -1;
            int b;
            while ((b = in.read()) != -1) {
                if (b == '\n') {
                    byte[] bytes = buf.toByteArray();
                    int len = (prev == '\r' && bytes.length > 0) ? bytes.length - 1 : bytes.length;
                    return new String(bytes, 0, len, StandardCharsets.US_ASCII);
                }
                buf.write(b);
                prev = b;
            }
            return buf.size() == 0 ? null : buf.toString(StandardCharsets.US_ASCII);
        }

        @Override
        public void close() throws IOException {
            socket.close();
        }
    }
}
