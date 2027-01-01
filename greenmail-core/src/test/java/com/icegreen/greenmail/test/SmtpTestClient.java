package com.icegreen.greenmail.test;

import com.icegreen.greenmail.server.AbstractServer;

import java.io.IOException;
import java.net.Socket;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Raw wire-protocol client for SMTP/SMTPS tests.
 */
public class SmtpTestClient extends RawProtocolClient {

    public SmtpTestClient(String host, int port, Charset charset) throws IOException {
        super(host, port, charset);
    }

    public SmtpTestClient(Socket socket, Charset charset) throws IOException {
        super(socket, charset);
    }

    public static SmtpTestClient connect(AbstractServer server) throws IOException {
        return connect(server.getBindTo(), server.getPort());
    }

    public static SmtpTestClient connect(AbstractServer server, Charset charset) throws IOException {
        return connect(server.getBindTo(), server.getPort(), charset);
    }

    public static SmtpTestClient connect(String host, int port) throws IOException {
        return connect(host, port, StandardCharsets.ISO_8859_1);
    }

    public static SmtpTestClient connect(String host, int port, Charset charset) throws IOException {
        return new SmtpTestClient(host, port, charset);
    }

    public static SmtpTestClient connectSsl(AbstractServer server) throws IOException {
        return connectSsl(server.getBindTo(), server.getPort());
    }

    public static SmtpTestClient connectSsl(String host, int port) throws IOException {
        return new SmtpTestClient(createSslSocket(host, port), StandardCharsets.ISO_8859_1);
    }

    public String readGreeting() throws IOException {
        return readLine();
    }

    public String command(String cmd) throws IOException {
        sendLine(cmd);
        return readLine();
    }

    public List<String> ehlo(String domain) throws IOException {
        sendLine("EHLO " + domain);
        return readMultiLineResponse();
    }

    public List<String> readMultiLineResponse() throws IOException {
        List<String> lines = new ArrayList<>();
        String line;
        while ((line = readLine()) != null) {
            lines.add(line);
            if (line.length() >= 4 && line.charAt(3) == ' ') {
                break;
            }
        }
        return lines;
    }

    public String sendData(String rawData) throws IOException {
        sendRaw(rawData);
        if (!rawData.endsWith(CRLF)) {
            sendRaw(CRLF);
        }
        sendLine(".");
        return readLine();
    }

    /**
     * Executes a standard {@code MAIL FROM} / {@code RCPT TO} / {@code DATA} transaction,
     * asserting {@code 250 OK} for envelope commands and {@code 354} for {@code DATA}, and
     * returns the server response line to the message terminator.
     */
    public String sendMessage(String from, String to, String rawData) throws IOException {
        assertThat(command("MAIL FROM:<" + from + ">")).isEqualTo("250 OK");
        assertThat(command("RCPT TO:<" + to + ">")).isEqualTo("250 OK");
        assertThat(command("DATA")).startsWith("354 ");
        return sendData(rawData);
    }

    public String quit() throws IOException {
        return command("QUIT");
    }
}
