package com.icegreen.greenmail.test;

import com.icegreen.greenmail.util.DummySSLSocketFactory;

import javax.net.ssl.SSLSocket;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * Unbuffered, timeout-safe raw TCP/TLS client for wire-level protocol tests.
 * <p>
 * Reading directly from {@link InputStream} without a {@link java.io.BufferedReader} avoids
 * lookahead buffering bugs during {@code STARTTLS}/{@code STLS} upgrades, always enforces
 * {@link #DEFAULT_TIMEOUT_MS}, and uses an explicit {@link Charset}.
 */
public class RawProtocolClient implements AutoCloseable {
    public static final int DEFAULT_TIMEOUT_MS = 5000;
    public static final String CRLF = "\r\n";

    protected Socket socket;
    protected InputStream in;
    protected OutputStream out;
    protected final Charset charset;

    public RawProtocolClient(String host, int port) throws IOException {
        this(host, port, StandardCharsets.ISO_8859_1);
    }

    public RawProtocolClient(String host, int port, Charset charset) throws IOException {
        this(new Socket(host, port), charset);
    }

    public RawProtocolClient(Socket socket) throws IOException {
        this(socket, StandardCharsets.ISO_8859_1);
    }

    public RawProtocolClient(Socket socket, Charset charset) throws IOException {
        this.socket = socket;
        this.charset = charset;
        try {
            this.socket.setSoTimeout(DEFAULT_TIMEOUT_MS);
            this.socket.setTcpNoDelay(true);
            this.in = socket.getInputStream();
            this.out = socket.getOutputStream();
        } catch (IOException | RuntimeException e) {
            try {
                socket.close();
            } catch (IOException suppressed) {
                e.addSuppressed(suppressed);
            }
            throw e;
        }
    }

    protected static Socket createSslSocket(String host, int port) throws IOException {
        return DummySSLSocketFactory.getDefault().createSocket(host, port);
    }

    public void sendLine(String line) throws IOException {
        sendRaw(line + CRLF);
    }

    public void sendRaw(String raw) throws IOException {
        sendBytes(raw.getBytes(charset));
    }

    public void sendBytes(byte[] bytes) throws IOException {
        out.write(bytes);
        out.flush();
    }

    /**
     * Reads a single LF-terminated line (stripping an optional preceding CR) directly from the
     * underlying stream without buffering ahead. Returns {@code null} on clean EOF with no bytes read.
     */
    public String readLine() throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        int prev = -1;
        int b;
        while ((b = in.read()) != -1) {
            if (b == '\n') {
                byte[] bytes = buf.toByteArray();
                int len = (prev == '\r' && bytes.length > 0) ? bytes.length - 1 : bytes.length;
                return new String(bytes, 0, len, charset);
            }
            buf.write(b);
            prev = b;
        }
        return buf.size() == 0 ? null : buf.toString(charset);
    }

    /**
     * Reads a strictly CRLF-terminated line without lookahead buffering, failing on EOF before CRLF.
     */
    public String readCrlfLine() throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        int prev = -1;
        int cur;
        while ((cur = in.read()) != -1) {
            if (prev == '\r' && cur == '\n') {
                byte[] bytes = buf.toByteArray();
                return new String(bytes, 0, bytes.length - 1, charset);
            }
            buf.write(cur);
            prev = cur;
        }
        throw new IOException("Unexpected EOF before CRLF");
    }

    public int readByte() throws IOException {
        return in.read();
    }

    public List<String> readAllLines() throws IOException {
        List<String> lines = new ArrayList<>();
        String line;
        while ((line = readLine()) != null) {
            lines.add(line);
        }
        return lines;
    }

    /**
     * Reads all remaining lines until EOF, tolerating connection resets or TLS close errors
     * while rethrowing {@link SocketTimeoutException} so hangs still fail tests.
     */
    public List<String> readAllLinesAllowingReset() throws IOException {
        List<String> lines = new ArrayList<>();
        try {
            String line;
            while ((line = readLine()) != null) {
                lines.add(line);
            }
        } catch (SocketTimeoutException e) {
            throw e;
        } catch (IOException ignored) {
            // Peer closed/reset socket or sent TLS alert while unread bytes remained
        }
        return lines;
    }

    public void upgradeToTls() throws IOException {
        int currentTimeout = socket.getSoTimeout();
        SSLSocket sslSocket = (SSLSocket) DummySSLSocketFactory.getDefault().createSocket(
            socket, socket.getInetAddress().getHostAddress(), socket.getPort(), true);
        sslSocket.setSoTimeout(currentTimeout > 0 ? currentTimeout : DEFAULT_TIMEOUT_MS);
        sslSocket.setTcpNoDelay(true);
        sslSocket.startHandshake();
        this.socket = sslSocket;
        this.in = sslSocket.getInputStream();
        this.out = sslSocket.getOutputStream();
    }

    public void setSoTimeout(int timeoutMs) throws SocketException {
        socket.setSoTimeout(timeoutMs);
    }

    public void shutdownOutput() throws IOException {
        socket.shutdownOutput();
    }

    public Socket getSocket() {
        return socket;
    }

    @Override
    public void close() throws IOException {
        socket.close();
    }
}
