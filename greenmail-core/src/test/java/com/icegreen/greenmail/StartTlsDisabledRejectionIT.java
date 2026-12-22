package com.icegreen.greenmail;

import com.icegreen.greenmail.util.GreenMail;
import com.icegreen.greenmail.util.ServerSetup;
import com.icegreen.greenmail.util.ServerSetupTest;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;

public class StartTlsDisabledRejectionIT {
    private GreenMail greenMail;

    @Before
    public void setup() {
        ServerSetup smtp = ServerSetupTest.SMTP.startTlsEnabled(false).dynamicPort();
        ServerSetup pop3 = ServerSetupTest.POP3.startTlsEnabled(false).dynamicPort();
        ServerSetup imap = ServerSetupTest.IMAP.startTlsEnabled(false).dynamicPort();
        greenMail = new GreenMail(new ServerSetup[]{smtp, pop3, imap});
        greenMail.start();
    }

    @After
    public void tearDown() {
        greenMail.stop();
    }

    @Test
    public void smtpRejectsStartTlsWhenDisabled() throws Exception {
        try (ProtocolSession session = new ProtocolSession(greenMail.getSmtp().getPort())) {
            assertThat(session.readLine()).startsWith("220");
            session.send("STARTTLS");

            assertThat(session.readLine()).startsWith("454");
        }
    }

    @Test
    public void imapRejectsStartTlsWhenDisabled() throws Exception {
        try (ProtocolSession session = new ProtocolSession(greenMail.getImap().getPort())) {
            assertThat(session.readLine()).startsWith("* OK");
            session.send("A1 STARTTLS");

            assertThat(session.readLine()).startsWith("A1 BAD");
        }
    }

    @Test
    public void pop3RejectsStlsWhenDisabled() throws Exception {
        try (ProtocolSession session = new ProtocolSession(greenMail.getPop3().getPort())) {
            assertThat(session.readLine()).startsWith("+OK");
            session.send("STLS");

            assertThat(session.readLine()).startsWith("-ERR");
        }
    }

    private static class ProtocolSession implements AutoCloseable {
        private final Socket socket;
        private final OutputStream out;
        private final BufferedReader in;

        ProtocolSession(int port) throws IOException {
            socket = new Socket("127.0.0.1", port);
            socket.setSoTimeout(2000);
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

        @Override
        public void close() throws IOException {
            socket.close();
        }
    }
}