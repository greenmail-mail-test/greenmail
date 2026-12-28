package com.icegreen.greenmail.test;

import com.icegreen.greenmail.server.AbstractServer;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.Socket;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Raw wire-protocol client for POP3/POP3S tests.
 */
public class Pop3TestClient extends RawProtocolClient {

    public Pop3TestClient(String host, int port, Charset charset) throws IOException {
        super(host, port, charset);
    }

    public Pop3TestClient(Socket socket, Charset charset) throws IOException {
        super(socket, charset);
    }

    public static Pop3TestClient connect(AbstractServer server) throws IOException {
        return connect(server.getBindTo(), server.getPort());
    }

    public static Pop3TestClient connect(AbstractServer server, Charset charset) throws IOException {
        return connect(server.getBindTo(), server.getPort(), charset);
    }

    public static Pop3TestClient connect(String host, int port) throws IOException {
        return connect(host, port, StandardCharsets.ISO_8859_1);
    }

    public static Pop3TestClient connect(String host, int port, Charset charset) throws IOException {
        return new Pop3TestClient(host, port, charset);
    }

    public static Pop3TestClient connectSsl(AbstractServer server) throws IOException {
        return connectSsl(server.getBindTo(), server.getPort());
    }

    public static Pop3TestClient connectSsl(String host, int port) throws IOException {
        return new Pop3TestClient(createSslSocket(host, port), StandardCharsets.ISO_8859_1);
    }

    public String readGreeting() throws IOException {
        return readLine();
    }

    public String command(String cmd) throws IOException {
        sendLine(cmd);
        return readLine();
    }

    /**
     * Reads a POP3 multi-line response body up to (and excluding) the terminating {@code "."} line.
     * Fails with {@link IOException} if EOF is reached before the terminator.
     */
    public List<String> readMultiLineResponse() throws IOException {
        List<String> lines = new ArrayList<>();
        String line;
        while ((line = readLine()) != null && !".".equals(line)) {
            lines.add(line);
        }
        if (!".".equals(line)) {
            throw new IOException("Unexpected EOF before '.' terminator");
        }
        return lines;
    }

    /**
     * Reads a raw byte-exact POP3 multi-line body including the terminating {@code ".\r\n"}.
     */
    public String readRawMultiLineBody() throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        int p4 = -1;
        int p3 = -1;
        int p2 = -1;
        int p1 = -1;
        int b;
        while ((b = in.read()) != -1) {
            buf.write(b);
            if (buf.size() == 3 && p2 == '.' && p1 == '\r' && b == '\n') {
                return buf.toString(charset);
            }
            if (buf.size() >= 5 && p4 == '\r' && p3 == '\n' && p2 == '.' && p1 == '\r' && b == '\n') {
                return buf.toString(charset);
            }
            p4 = p3;
            p3 = p2;
            p2 = p1;
            p1 = b;
        }
        throw new IOException("Unexpected EOF before CRLF.CRLF terminator");
    }

    public List<String> capa() throws IOException {
        assertThat(command("CAPA")).startsWith("+OK");
        return readMultiLineResponse();
    }

    public void login(String user, String pass) throws IOException {
        assertThat(command("USER " + user)).startsWith("+OK");
        assertThat(command("PASS " + pass)).startsWith("+OK");
    }

    public String quit() throws IOException {
        return command("QUIT");
    }
}
