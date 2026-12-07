package com.icegreen.greenmail.smtp;

import com.icegreen.greenmail.smtp.commands.SmtpCommandRegistry;
import com.icegreen.greenmail.util.ServerSetupTest;
import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

public class SmtpConnectionTest {

    @Test
    public void readLineHandlesCrCrLfWithoutMergingNextCommand() throws IOException {
        SmtpConnection conn = connectionFor("NOOP\r\r\nQUIT\r\nRSET\r\r\r\nNOOP\r\n");

        assertThat(conn.readLine()).isEqualTo("NOOP\r");
        assertThat(conn.readLine()).isEqualTo("QUIT");
        assertThat(conn.readLine()).isEqualTo("RSET\r\r");
        assertThat(conn.readLine()).isEqualTo("NOOP");
        assertThat(conn.readLine()).isNull();
    }

    @Test
    public void readLineReturnsNullOnEofWithoutCrLfIncludingTrailingCr() throws IOException {
        assertThat(connectionFor("").readLine()).isNull();
        assertThat(connectionFor("NOOP").readLine()).isNull();
        assertThat(connectionFor("NOOP\r").readLine()).isNull();
        assertThat(connectionFor("\r").readLine()).isNull();
    }

    @Test
    public void readLinePreservesBareCrAndBareLfWithinLine() throws IOException {
        SmtpConnection conn = connectionFor("HELO a\nb\r\nNOOP \rx\r\n");

        assertThat(conn.readLine()).isEqualTo("HELO a\nb");
        assertThat(conn.readLine()).isEqualTo("NOOP \rx");
        assertThat(conn.readLine()).isNull();
    }

    @Test
    public void readLineBoundsBufferedBytesAndResyncsAfterCrLf() throws IOException {
        String longPayload = "A".repeat(1000);
        SmtpConnection conn = connectionFor(longPayload + "\r\nNOOP\r\n" + longPayload + "\r\r\nQUIT\r\n");

        String first = conn.readLine(16);
        assertThat(first).hasSize(16).isEqualTo("A".repeat(16));
        assertThat(conn.readLine(16)).isEqualTo("NOOP");

        String third = conn.readLine(16);
        assertThat(third).hasSize(16).isEqualTo("A".repeat(16));
        assertThat(conn.readLine(16)).isEqualTo("QUIT");
    }

    @Test
    public void readDataPreservesInitialContentOnEmptyData() throws IOException {
        String prefix = "Return-Path: <a@b>\r\nReceived: from 127.0.0.1 (HELO localhost); now\r\n";
        SmtpConnection conn = connectionFor(".\r\nQUIT\r\n");

        try (InputStream is = conn.readData(prefix.getBytes(StandardCharsets.UTF_8))) {
            assertThat(is).isNotNull();
            assertThat(readUtf8(is)).isEqualTo(prefix);
        }
        assertThat(conn.readLine()).isEqualTo("QUIT");
    }

    @Test
    public void readDataHandlesEmptyInitialContentAndEmptyData() throws IOException {
        SmtpConnection conn = connectionFor(".\r\n");

        try (InputStream is = conn.readData(new byte[0])) {
            assertThat(is).isNotNull();
            assertThat(readUtf8(is)).isEmpty();
        }
    }

    @Test
    public void readDataUnstuffsLeadingDotsPerRfc5321Section452() throws IOException {
        String data =
            "..double-dot\r\n" +
            ".single-dot\r\n" +
            "..\r\n" +
            "...\r\n" +
            ".\rx\r\n" +
            ".\r\r\n" +
            "normal\r\n" +
            ".\r\n";
        SmtpConnection conn = connectionFor(data);

        try (InputStream is = conn.readData(new byte[0])) {
            assertThat(is).isNotNull();
            assertThat(readUtf8(is)).isEqualTo(
                ".double-dot\r\n" +
                "single-dot\r\n" +
                ".\r\n" +
                "..\r\n" +
                "\rx\r\n" +
                "\r\r\n" +
                "normal"
            );
        }
    }

    @Test
    public void readDataDoesNotTerminateOnBareLfAroundDot() throws IOException {
        String data = "line1\n.\nline2\r\n.\r\n";
        SmtpConnection conn = connectionFor(data);

        try (InputStream is = conn.readData(new byte[0])) {
            assertThat(is).isNotNull();
            assertThat(readUtf8(is)).isEqualTo("line1\n.\nline2");
        }
    }

    @Test
    public void readDataPreservesEightBitBytesAndCrCrLf() throws IOException {
        byte[] raw = new byte[]{
            (byte) 0x80, (byte) 0xFF, (byte) 0xC3, (byte) 0xA9,
            '\r', '\r', '\n',
            '.', '\r', '\n'
        };
        SmtpConnection conn = new SmtpConnection(new ByteArrayInputStream(raw), new ByteArrayOutputStream());

        try (InputStream is = conn.readData(new byte[0])) {
            assertThat(is).isNotNull();
            assertThat(is.readAllBytes()).containsExactly(
                (byte) 0x80, (byte) 0xFF, (byte) 0xC3, (byte) 0xA9, '\r'
            );
        }
    }

    @Test
    public void readDataReturnsNullOnPrematureEof() throws IOException {
        SmtpConnection conn = connectionFor("Subject: truncated\r\n\r\nno terminator");

        assertThat(conn.readData("H: v\r\n".getBytes(StandardCharsets.UTF_8))).isNull();
    }

    @Test
    public void dotLimitedInputStreamRejectsPrematureEofWithoutDumpingBody() {
        String secretBody = "TOP_SECRET_BODY_PAYLOAD";
        SmtpConnection conn = connectionFor("Subject: s\r\n\r\n" + secretBody);

        assertThatThrownBy(() -> conn.dotLimitedInputStream("H: v\r\n".getBytes(StandardCharsets.UTF_8)))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageNotContaining(secretBody);
    }

    @Test
    public void readDataPropagatesSocketTimeoutException() {
        InputStream timingOutStream = new InputStream() {
            private final byte[] prefix = "Subject: slow\r\n".getBytes(StandardCharsets.US_ASCII);
            private int idx = 0;

            @Override
            public int read() throws IOException {
                if (idx < prefix.length) {
                    return prefix[idx++];
                }
                throw new SocketTimeoutException("Read timed out");
            }
        };
        SmtpConnection conn = new SmtpConnection(timingOutStream, new ByteArrayOutputStream());

        assertThatThrownBy(() -> conn.readData(new byte[0]))
            .isInstanceOf(SocketTimeoutException.class);
    }

    @Test
    public void readDataRejectsOversizedPayloadAndDrainsUntilEndOfData() throws IOException {
        String payload = "0123456789\r\n" + "A".repeat(200) + "\r\n.\r\nNOOP\r\n";
        SmtpConnection conn = connectionFor(payload);
        conn.setMaxDataSize(32);

        assertThatThrownBy(() -> conn.readData("Header: 1\r\n".getBytes(StandardCharsets.UTF_8)))
            .isInstanceOf(SmtpConnection.DataSizeLimitExceededException.class);

        // Stream must remain synchronized on the command right after <CRLF>.<CRLF>.
        assertThat(conn.readLine()).isEqualTo("NOOP");
    }

    @Test
    public void sendWritesUtf8WithCrLf() {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        SmtpConnection conn = new SmtpConnection(new ByteArrayInputStream(new byte[0]), out);

        conn.send("550 Réjected — naïve");

        assertThat(new String(out.toByteArray(), StandardCharsets.UTF_8))
            .isEqualTo("550 Réjected — naïve\r\n");
    }

    @Test
    public void sendClosesHandlerOnWriteError() {
        AtomicBoolean closed = new AtomicBoolean();
        SmtpHandler handler = new SmtpHandler(new SmtpCommandRegistry(), null, new Socket(), ServerSetupTest.SMTP) {
            @Override
            public void close() {
                closed.set(true);
                super.close();
            }
        };
        OutputStream failingOut = new OutputStream() {
            @Override
            public void write(int b) throws IOException {
                throw new IOException("broken pipe");
            }
        };
        SmtpConnection conn = new SmtpConnection(handler, new ByteArrayInputStream(new byte[0]), failingOut);

        conn.send("250 OK");

        assertThat(closed.get()).isTrue();
        assertThat(handler.isQuitting()).isTrue();
    }

    private static SmtpConnection connectionFor(String input) {
        return new SmtpConnection(
            new ByteArrayInputStream(input.getBytes(StandardCharsets.UTF_8)),
            new ByteArrayOutputStream()
        );
    }

    private static String readUtf8(InputStream is) throws IOException {
        return new String(is.readAllBytes(), StandardCharsets.UTF_8);
    }
}
