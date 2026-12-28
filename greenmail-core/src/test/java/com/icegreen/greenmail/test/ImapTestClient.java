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
 * Raw wire-protocol client for IMAP/IMAPS tests.
 */
public class ImapTestClient extends RawProtocolClient {

    public ImapTestClient(String host, int port, Charset charset) throws IOException {
        super(host, port, charset);
    }

    public ImapTestClient(Socket socket, Charset charset) throws IOException {
        super(socket, charset);
    }

    public static ImapTestClient connect(AbstractServer server) throws IOException {
        return connect(server.getBindTo(), server.getPort());
    }

    public static ImapTestClient connect(AbstractServer server, Charset charset) throws IOException {
        return connect(server.getBindTo(), server.getPort(), charset);
    }

    public static ImapTestClient connect(String host, int port) throws IOException {
        return connect(host, port, StandardCharsets.ISO_8859_1);
    }

    public static ImapTestClient connect(String host, int port, Charset charset) throws IOException {
        return new ImapTestClient(host, port, charset);
    }

    public static ImapTestClient connectSsl(AbstractServer server) throws IOException {
        return connectSsl(server.getBindTo(), server.getPort());
    }

    public static ImapTestClient connectSsl(String host, int port) throws IOException {
        return new ImapTestClient(createSslSocket(host, port), StandardCharsets.ISO_8859_1);
    }

    public String readGreeting() throws IOException {
        return readLine();
    }

    public List<String> command(String tag, String cmd) throws IOException {
        sendLine(tag + " " + cmd);
        return readUntilTag(tag);
    }

    public String lastLine(String tag, String cmd) throws IOException {
        List<String> lines = command(tag, cmd);
        assertThat(lines).as("response for tag %s", tag).isNotEmpty();
        return lines.get(lines.size() - 1);
    }

    public String lastLine(String tag) throws IOException {
        List<String> lines = readUntilTag(tag);
        assertThat(lines).as("response for tag %s", tag).isNotEmpty();
        return lines.get(lines.size() - 1);
    }

    public List<String> readUntilTag(String tag) throws IOException {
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

    public List<String> login(String tag, String user, String pass) throws IOException {
        return command(tag, "LOGIN " + user + " " + pass);
    }
}
