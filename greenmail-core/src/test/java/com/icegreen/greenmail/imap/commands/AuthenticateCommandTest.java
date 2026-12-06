package com.icegreen.greenmail.imap.commands;

import com.icegreen.greenmail.junit.GreenMailRule;
import com.icegreen.greenmail.util.ServerSetupTest;
import org.junit.Rule;
import org.junit.Test;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

public class AuthenticateCommandTest {
    private static final String CRLF = "\r\n";

    @Rule
    public final GreenMailRule greenMail = new GreenMailRule(ServerSetupTest.IMAP);

    @Test
    public void malformedXoauth2InitialResponseReturnsNoAndKeepsConnection() throws IOException {
        greenMail.setUser("foo@localhost", "pwd");
        String host = greenMail.getImap().getBindTo();
        int port = greenMail.getImap().getPort();
        try (Socket socket = new Socket(host, port);
             PrintStream out = new PrintStream(socket.getOutputStream());
             BufferedReader in = new BufferedReader(new InputStreamReader(socket.getInputStream()))) {
            in.readLine(); // Greeting

            // base64("user=x"): a decoded XOAUTH2 message without the ^A separator, so
            // SaslXoauth2Message.parse rejects it. The server must answer with a tagged
            // NO instead of closing the connection.
            out.print("a1 AUTHENTICATE XOAUTH2 " + Base64.getEncoder().encodeToString(
                "user=x".getBytes(StandardCharsets.UTF_8)) + CRLF);
            List<String> authLines = readUntilTag(in, "a1");
            assertThat(authLines).anyMatch(line ->
                line.startsWith("a1 NO ") && line.contains("Invalid XOAUTH2 authentication string"));

            // The connection must survive the failed attempt so the client can fall back to LOGIN.
            out.print("a2 LOGIN foo@localhost pwd" + CRLF);
            List<String> loginLines = readUntilTag(in, "a2");
            assertThat(loginLines).anyMatch(line -> line.startsWith("a2 OK "));
        }
    }

    @Test
    public void xoauth2SupportsContinuationAndCancel() throws IOException {
        greenMail.setUser("foo@localhost", "pwd");
        String host = greenMail.getImap().getBindTo();
        int port = greenMail.getImap().getPort();
        String validPayload = Base64.getEncoder().encodeToString(
            "user=foo@localhost\u0001auth=Bearer pwd\u0001\u0001".getBytes(StandardCharsets.UTF_8));

        try (Socket socket = new Socket(host, port);
             PrintStream out = new PrintStream(socket.getOutputStream());
             BufferedReader in = new BufferedReader(new InputStreamReader(socket.getInputStream()))) {
            in.readLine(); // Greeting

            // Bare AUTHENTICATE XOAUTH2 -> "+ " continuation -> "*" cancel -> tagged BAD (RFC 3501 §6.2.2)
            out.print("a1 AUTHENTICATE XOAUTH2" + CRLF);
            assertThat(in.readLine()).isEqualTo("+ ");
            out.print("*" + CRLF);
            List<String> cancelLines = readUntilTag(in, "a1");
            assertThat(cancelLines).anyMatch(line -> line.startsWith("a1 BAD "));

            // Bare AUTHENTICATE XOAUTH2 -> "+ " continuation -> valid base64 -> tagged OK
            out.print("a2 AUTHENTICATE XOAUTH2" + CRLF);
            assertThat(in.readLine()).isEqualTo("+ ");
            out.print(validPayload + CRLF);
            List<String> okLines = readUntilTag(in, "a2");
            assertThat(okLines).anyMatch(line -> line.startsWith("a2 OK "));
        }
    }

    @Test
    public void xoauth2EqualsInitialResponseFailsImmediatelyWithoutContinuation() throws IOException {
        greenMail.setUser("foo@localhost", "pwd");
        String host = greenMail.getImap().getBindTo();
        int port = greenMail.getImap().getPort();

        try (Socket socket = new Socket(host, port);
             PrintStream out = new PrintStream(socket.getOutputStream());
             BufferedReader in = new BufferedReader(new InputStreamReader(socket.getInputStream()))) {
            in.readLine(); // Greeting

            // RFC 4959 §3: "=" is an empty initial-response, must NOT emit "+ " or wait for another line
            out.print("a1 AUTHENTICATE XOAUTH2 =" + CRLF);
            List<String> authLines = readUntilTag(in, "a1");
            assertThat(authLines).noneMatch(line -> line.startsWith("+ "));
            assertThat(authLines).anyMatch(line -> line.startsWith("a1 NO "));

            // Session remains synchronized for subsequent LOGIN
            out.print("a2 LOGIN foo@localhost pwd" + CRLF);
            List<String> loginLines = readUntilTag(in, "a2");
            assertThat(loginLines).anyMatch(line -> line.startsWith("a2 OK "));
        }
    }

    @Test
    public void unsupportedMechanismDoesNotEchoMechanismAndAcceptsInitialResponse() throws IOException {
        greenMail.setUser("foo@localhost", "pwd");
        String host = greenMail.getImap().getBindTo();
        int port = greenMail.getImap().getPort();

        try (Socket socket = new Socket(host, port);
             PrintStream out = new PrintStream(socket.getOutputStream());
             BufferedReader in = new BufferedReader(new InputStreamReader(socket.getInputStream()))) {
            in.readLine(); // Greeting

            // Unsupported mechanism with SASL-IR initial-response returns tagged NO without echoing input
            out.print("a1 AUTHENTICATE CRAM-MD5 dGVzdA==" + CRLF);
            List<String> lines = readUntilTag(in, "a1");
            assertThat(lines).anyMatch(line ->
                line.startsWith("a1 NO ") && !line.contains("CRAM-MD5"));

            // Session remains synchronized
            out.print("a2 LOGIN foo@localhost pwd" + CRLF);
            List<String> loginLines = readUntilTag(in, "a2");
            assertThat(loginLines).anyMatch(line -> line.startsWith("a2 OK "));
        }
    }

    @Test
    public void xoauth2ContinuationRejectsOversizedLineAndKeepsSessionSynced() throws IOException {
        greenMail.setUser("foo@localhost", "pwd");
        String host = greenMail.getImap().getBindTo();
        int port = greenMail.getImap().getPort();
        String oversized = "A".repeat(20000);

        try (Socket socket = new Socket(host, port);
             PrintStream out = new PrintStream(socket.getOutputStream());
             BufferedReader in = new BufferedReader(new InputStreamReader(socket.getInputStream()))) {
            in.readLine(); // Greeting

            out.print("a1 AUTHENTICATE XOAUTH2" + CRLF);
            assertThat(in.readLine()).isEqualTo("+ ");
            out.print(oversized + CRLF);
            List<String> lines = readUntilTag(in, "a1");
            assertThat(lines).anyMatch(line -> line.startsWith("a1 BAD "));

            // Session must stay synchronized for subsequent LOGIN
            out.print("a2 LOGIN foo@localhost pwd" + CRLF);
            List<String> loginLines = readUntilTag(in, "a2");
            assertThat(loginLines).anyMatch(line -> line.startsWith("a2 OK "));
        }
    }

    private static List<String> readUntilTag(BufferedReader in, String tag) throws IOException {
        List<String> lines = new ArrayList<>();
        String line;
        while ((line = in.readLine()) != null) {
            lines.add(line);
            if (line.startsWith(tag + " ")) {
                break;
            }
        }
        return lines;
    }
}
