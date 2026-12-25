package com.icegreen.greenmail.pop3;

import com.icegreen.greenmail.imap.ImapHostManagerImpl;
import com.icegreen.greenmail.pop3.commands.ListCommand;
import com.icegreen.greenmail.pop3.commands.RetrCommand;
import com.icegreen.greenmail.pop3.commands.StatCommand;
import com.icegreen.greenmail.pop3.commands.TopCommand;
import com.icegreen.greenmail.pop3.commands.UidlCommand;
import com.icegreen.greenmail.store.InMemoryStore;
import com.icegreen.greenmail.store.StoredMessage;
import com.icegreen.greenmail.store.TestStoredMessage;
import com.icegreen.greenmail.user.UserManager;
import com.icegreen.greenmail.util.GreenMailUtil;
import jakarta.mail.Flags;
import jakarta.mail.MessagingException;
import jakarta.mail.internet.MimeMessage;
import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Verifies that POP3 multi-line commands (RETR, TOP, LIST, UIDL) never emit an
 * "-ERR" line after "+OK" has already been sent, preventing protocol desynchronization.
 */
public class Pop3MultiLineErrorResponseTest {

    @Test
    public void retrDoesNotEmitErrAfterOkWhenMarkingSeenFails() throws Exception {
        MimeMessage mime = GreenMailUtil.newMimeMessage("Subject: s\r\nFrom: f@localhost\r\n\r\nbody\r\n");
        StoredMessage failingFlagMsg = new TestStoredMessage(mime, new Date(), 1L) {
            @Override
            public void setFlag(Flags.Flag flag, boolean value) {
                throw new IllegalStateException("simulated flag failure");
            }
        };

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        new RetrCommand().execute(connectionWritingTo(out), stateWith(Collections.singletonList(failingFlagMsg)), "RETR 1");

        String wire = out.toString(StandardCharsets.ISO_8859_1);
        assertThat(wire).isEqualTo("+OK\r\nSubject: s\r\nFrom: f@localhost\r\n\r\nbody\r\n.\r\n");
        assertThat(wire).doesNotContain("-ERR");
    }

    @Test
    public void retrDoesNotMarkMessageSeenWhenWriteFails() throws Exception {
        String raw = "Subject: s\r\nFrom: f@localhost\r\n\r\nbody\r\n";

        // Fail at three different points: on "+OK", during body write, and on terminating ".".
        for (int failAfterBytes : new int[]{0, 10, 5 + raw.length()}) {
            MimeMessage mime = GreenMailUtil.newMimeMessage(raw);
            StoredMessage msg = new TestStoredMessage(mime, new Date(), 1L);
            OutputStream failingOut = new OutputStream() {
                private int written = 0;

                @Override
                public void write(int b) throws IOException {
                    if (written >= failAfterBytes) {
                        throw new IOException("Simulated write failure after " + written + " bytes");
                    }
                    written++;
                }
            };

            Pop3Connection conn = connectionWritingTo(failingOut);
            new RetrCommand().execute(conn, stateWith(Collections.singletonList(msg)), "RETR 1");

            assertThat(conn.checkError()).as("failAfterBytes=%d", failAfterBytes).isTrue();
            assertThat(msg.isSet(Flags.Flag.SEEN))
                .as("message must remain UNSEEN when RETR write fails (failAfterBytes=%d)", failAfterBytes)
                .isFalse();
        }

        // Baseline: successful RETR marks the message SEEN.
        MimeMessage mime = GreenMailUtil.newMimeMessage(raw);
        StoredMessage okMsg = new TestStoredMessage(mime, new Date(), 2L);
        ByteArrayOutputStream okOut = new ByteArrayOutputStream();
        Pop3Connection okConn = connectionWritingTo(okOut);
        new RetrCommand().execute(okConn, stateWith(Collections.singletonList(okMsg)), "RETR 1");

        assertThat(okConn.checkError()).isFalse();
        assertThat(okMsg.isSet(Flags.Flag.SEEN)).isTrue();
    }

    @Test
    public void retrEmitsOnlySingleLineErrWhenSerializationFails() throws Exception {
        StoredMessage failingWriteMsg = failingSerializationMessage(1L);

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        new RetrCommand().execute(connectionWritingTo(out), stateWith(Collections.singletonList(failingWriteMsg)), "RETR 1");

        String wire = out.toString(StandardCharsets.ISO_8859_1);
        assertThat(wire).isEqualTo("-ERR simulated serialization failure\r\n");
        assertThat(wire).doesNotContain("+OK");
    }

    @Test
    public void topEmitsOnlySingleLineErrWhenSerializationFails() throws Exception {
        StoredMessage failingWriteMsg = failingSerializationMessage(1L);

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        new TopCommand().execute(connectionWritingTo(out), stateWith(Collections.singletonList(failingWriteMsg)), "TOP 1 5");

        String wire = out.toString(StandardCharsets.ISO_8859_1);
        assertThat(wire).isEqualTo("-ERR simulated serialization failure\r\n");
        assertThat(wire).doesNotContain("+OK");
    }

    @Test
    public void listEmitsOnlySingleLineErrWhenSecondMessageSerializationFails() throws Exception {
        MimeMessage mime = GreenMailUtil.newMimeMessage("Subject: s\r\nFrom: f@localhost\r\n\r\nbody\r\n");
        StoredMessage okMsg = new TestStoredMessage(mime, new Date(), 1L);
        StoredMessage failingMsg = failingSerializationMessage(2L);

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        new ListCommand().execute(connectionWritingTo(out), stateWith(Arrays.asList(okMsg, failingMsg)), "LIST");

        String wire = out.toString(StandardCharsets.ISO_8859_1);
        assertThat(wire).isEqualTo("-ERR simulated serialization failure\r\n");
        assertThat(wire).doesNotContain("+OK");
    }

    @Test
    public void statEmitsOnlySingleLineErrWhenSerializationFails() throws Exception {
        StoredMessage failingMsg = failingSerializationMessage(1L);

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        new StatCommand().execute(connectionWritingTo(out), stateWith(Collections.singletonList(failingMsg)), "STAT");

        String wire = out.toString(StandardCharsets.ISO_8859_1);
        assertThat(wire).isEqualTo("-ERR simulated serialization failure\r\n");
        assertThat(wire).doesNotContain("+OK");
    }

    @Test
    public void uidlEmitsOnlySingleLineErrWhenSecondMessageUidFails() throws Exception {
        MimeMessage mime = GreenMailUtil.newMimeMessage("Subject: s\r\nFrom: f@localhost\r\n\r\nbody\r\n");
        StoredMessage okMsg = new TestStoredMessage(mime, new Date(), 1L);
        StoredMessage failingUidMsg = new TestStoredMessage(mime, new Date(), 2L) {
            private boolean firstCall = true;

            @Override
            public long getUid() {
                // First call is from state.isDeleted(msg); second call is UID formatting.
                if (firstCall) {
                    firstCall = false;
                    return 2L;
                }
                throw new IllegalStateException("simulated uid failure");
            }
        };

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        new UidlCommand().execute(connectionWritingTo(out), stateWith(Arrays.asList(okMsg, failingUidMsg)), "UIDL");

        String wire = out.toString(StandardCharsets.ISO_8859_1);
        assertThat(wire).isEqualTo("-ERR simulated uid failure\r\n");
        assertThat(wire).doesNotContain("+OK");
    }

    @Test
    public void errResponseSanitizesExceptionLineBreaksControlCharsAndCapsLengthAt512Octets() throws Exception {
        String longMaliciousMessage = "failure\r\n+OK forged\u0000\t\u007F\u0085" + "X".repeat(1000);
        StoredMessage failingMsg = failingSerializationMessage(1L, longMaliciousMessage);

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        new ListCommand().execute(connectionWritingTo(out), stateWith(Collections.singletonList(failingMsg)), "LIST");

        byte[] wireBytes = out.toByteArray();
        assertThat(wireBytes.length).isEqualTo(512);
        String wire = out.toString(StandardCharsets.ISO_8859_1);
        assertThat(wire).endsWith("\r\n");
        String line = wire.substring(0, wire.length() - 2);
        assertThat(line).startsWith("-ERR failure+OK forgedXXXX");
        assertThat(line).doesNotContain("\r", "\n", "\u0000", "\t");
        for (int i = 0; i < line.length(); i++) {
            char c = line.charAt(i);
            assertThat(c).isBetween((char) 0x20, (char) 0x7E);
        }
    }

    @Test
    public void formatErrResponseHandlesEmptyControlOnlyAndBoundaryInputs() {
        assertThat(Pop3Connection.formatErrResponse(null)).isEqualTo("-ERR");
        assertThat(Pop3Connection.formatErrResponse("")).isEqualTo("-ERR");
        assertThat(Pop3Connection.formatErrResponse("\r\n\u0000\t\u001B\u007F\u0085\u00E9")).isEqualTo("-ERR");

        String exactMax = "A".repeat(Pop3Connection.MAX_STATUS_LINE_LENGTH - 5);
        assertThat(Pop3Connection.formatErrResponse(exactMax)).isEqualTo("-ERR " + exactMax);
        assertThat(Pop3Connection.formatErrResponse(exactMax).length())
            .isEqualTo(Pop3Connection.MAX_STATUS_LINE_LENGTH);

        String strippedThenExact = "\r\n\u0000\t" + exactMax + "EXTRA";
        assertThat(Pop3Connection.formatErrResponse(strippedThenExact)).isEqualTo("-ERR " + exactMax);
    }

    @Test
    public void formatOkResponseAndPrintlnOkSanitizeAndCapAt512Octets() throws Exception {
        assertThat(Pop3Connection.formatOkResponse(null)).isEqualTo("+OK");
        assertThat(Pop3Connection.formatOkResponse("")).isEqualTo("+OK");
        assertThat(Pop3Connection.formatOkResponse("\r\n\u0000\t\u001B\u007F\u0085\u00E9")).isEqualTo("+OK");

        String exactMax = "B".repeat(Pop3Connection.MAX_STATUS_LINE_LENGTH - 4);
        assertThat(Pop3Connection.formatOkResponse(exactMax)).isEqualTo("+OK " + exactMax);
        assertThat(Pop3Connection.formatOkResponse(exactMax).length())
            .isEqualTo(Pop3Connection.MAX_STATUS_LINE_LENGTH);

        String strippedThenExact = "\r\n\u0000\t" + exactMax + "EXTRA";
        assertThat(Pop3Connection.formatOkResponse(strippedThenExact)).isEqualTo("+OK " + exactMax);

        ByteArrayOutputStream bareOut = new ByteArrayOutputStream();
        connectionWritingTo(bareOut).printlnOk();
        assertThat(bareOut.toString(StandardCharsets.ISO_8859_1)).isEqualTo("+OK\r\n");

        ByteArrayOutputStream cappedOut = new ByteArrayOutputStream();
        connectionWritingTo(cappedOut).printlnOk("ready\r\n-ERR forged\u0000\t" + "Z".repeat(1000));
        byte[] wireBytes = cappedOut.toByteArray();
        assertThat(wireBytes.length).isEqualTo(512);
        String wire = cappedOut.toString(StandardCharsets.ISO_8859_1);
        assertThat(wire).startsWith("+OK ready-ERR forgedZZZZ").endsWith("\r\n");
        String line = wire.substring(0, wire.length() - 2);
        assertThat(line).doesNotContain("\r", "\n", "\u0000", "\t");
    }

    @Test
    public void formatResponseLineAndPrintlnResponseLineSanitizeCapAndPreserveSaslContinuationSpace() throws Exception {
        assertThat(Pop3Connection.formatResponseLine(null)).isEqualTo("");
        assertThat(Pop3Connection.formatResponseLine("")).isEqualTo("");
        assertThat(Pop3Connection.formatResponseLine("\r\n\u0000\t\u001B\u007F\u0085\u00E9")).isEqualTo("");
        // RFC 5034 §4: empty SASL continuation challenge requires "+ " with trailing space
        assertThat(Pop3Connection.formatResponseLine("+ ")).isEqualTo("+ ");

        String exactMax = "C".repeat(Pop3Connection.MAX_STATUS_LINE_LENGTH);
        assertThat(Pop3Connection.formatResponseLine(exactMax)).isEqualTo(exactMax);
        assertThat(Pop3Connection.formatResponseLine("\r\n\u0000\t" + exactMax + "EXTRA")).isEqualTo(exactMax);

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        connectionWritingTo(out).printlnResponseLine("IMPLEMENTATION GreenMail\r\n\u0000\t" + "V".repeat(1000));
        byte[] wireBytes = out.toByteArray();
        assertThat(wireBytes.length).isEqualTo(512);
        String wire = out.toString(StandardCharsets.ISO_8859_1);
        assertThat(wire).startsWith("IMPLEMENTATION GreenMailVVVV").endsWith("\r\n");
        String line = wire.substring(0, wire.length() - 2);
        assertThat(line).doesNotContain("\r", "\n", "\u0000", "\t");
    }

    @Test
    public void topPreservesLongMessageLinesAndFoldedTabHeaders() throws Exception {
        String longBodyLine = "L".repeat(700);
        String raw = "Subject: folded\r\n\theader-value\r\nFrom: f@localhost\r\n\r\n" + longBodyLine + "\r\n";
        MimeMessage mime = GreenMailUtil.newMimeMessage(raw);
        StoredMessage msg = new TestStoredMessage(mime, new Date(), 1L);

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        new TopCommand().execute(connectionWritingTo(out), stateWith(Collections.singletonList(msg)), "TOP 1 1");

        String wire = out.toString(StandardCharsets.ISO_8859_1);
        assertThat(wire).isEqualTo("+OK\r\n" + raw + ".\r\n");
    }

    @Test
    public void topEmitsSeparatingBlankLineForHeaderOnlyMessageWithoutBlankLine() throws Exception {
        String headerOnly = "Subject: header-only\r\nFrom: f@localhost\r\n";
        StoredMessage msg = messageWithCustomMime(1L, rawWritingMessage(headerOnly));

        for (String cmd : new String[]{"TOP 1 0", "TOP 1 5"}) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            new TopCommand().execute(connectionWritingTo(out), stateWith(Collections.singletonList(msg)), cmd);

            String wire = out.toString(StandardCharsets.ISO_8859_1);
            assertThat(wire)
                .as("RFC 1939 §7 requires separating blank line for %s", cmd)
                .isEqualTo("+OK\r\n" + headerOnly + "\r\n.\r\n");
        }
    }

    @Test
    public void errResponsePreventsExceptionMessageFromForgingRespCode() throws Exception {
        StoredMessage bracketMsg = failingSerializationMessage(1L, "[FORGED-CODE] storage error");
        ByteArrayOutputStream out1 = new ByteArrayOutputStream();
        new ListCommand().execute(connectionWritingTo(out1), stateWith(Collections.singletonList(bracketMsg)), "LIST");
        assertThat(out1.toString(StandardCharsets.ISO_8859_1))
            .isEqualTo("-ERR Error: [FORGED-CODE] storage error\r\n")
            .doesNotStartWith("-ERR [");

        StoredMessage controlPrefixBracketMsg = failingSerializationMessage(2L, "\r\n [IN-USE] disguised");
        ByteArrayOutputStream out2 = new ByteArrayOutputStream();
        new RetrCommand().execute(connectionWritingTo(out2), stateWith(Collections.singletonList(controlPrefixBracketMsg)), "RETR 1");
        assertThat(out2.toString(StandardCharsets.ISO_8859_1))
            .isEqualTo("-ERR Error:  [IN-USE] disguised\r\n")
            .doesNotStartWith("-ERR [");
    }

    @Test
    public void topAbortsSerializationEarlyWithoutBufferingRemainingBody() throws Exception {
        AtomicInteger bodyLinesWritten = new AtomicInteger();
        MimeMessage base = GreenMailUtil.newMimeMessage("Subject: big\r\n\r\n");
        MimeMessage streamingMsg = new MimeMessage(base) {
            @Override
            public void writeTo(OutputStream os) throws IOException {
                os.write("Subject: big\r\nFrom: f@localhost\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1));
                for (int i = 1; i <= 1000; i++) {
                    bodyLinesWritten.incrementAndGet();
                    os.write((".line-" + i + "\r\n").getBytes(StandardCharsets.ISO_8859_1));
                }
            }
        };
        StoredMessage msg = messageWithCustomMime(1L, streamingMsg);

        // TOP 1 0 must stop at the separating blank line before writing any body line.
        bodyLinesWritten.set(0);
        ByteArrayOutputStream out0 = new ByteArrayOutputStream();
        new TopCommand().execute(connectionWritingTo(out0), stateWith(Collections.singletonList(msg)), "TOP 1 0");
        assertThat(out0.toString(StandardCharsets.ISO_8859_1))
            .isEqualTo("+OK\r\nSubject: big\r\nFrom: f@localhost\r\n\r\n.\r\n");
        assertThat(bodyLinesWritten.get()).isZero();

        // TOP 1 2 must stop after body line 2 without serializing lines 3..1000, while dot-stuffing.
        bodyLinesWritten.set(0);
        ByteArrayOutputStream out2 = new ByteArrayOutputStream();
        new TopCommand().execute(connectionWritingTo(out2), stateWith(Collections.singletonList(msg)), "TOP 1 2");
        assertThat(out2.toString(StandardCharsets.ISO_8859_1))
            .isEqualTo("+OK\r\nSubject: big\r\nFrom: f@localhost\r\n\r\n..line-1\r\n..line-2\r\n.\r\n");
        assertThat(bodyLinesWritten.get()).isEqualTo(2);

        // TOP with bare CR line endings stops before the next line's bytes.
        StoredMessage bareCrMsg = messageWithCustomMime(2L,
            rawWritingMessage("Subject: cr\r\r.first\rsecond\rthird"));
        ByteArrayOutputStream outCr = new ByteArrayOutputStream();
        new TopCommand().execute(connectionWritingTo(outCr), stateWith(Collections.singletonList(bareCrMsg)), "TOP 1 1");
        assertThat(outCr.toString(StandardCharsets.ISO_8859_1))
            .isEqualTo("+OK\r\nSubject: cr\r\n\r\n..first\r\n.\r\n");
    }

    @Test
    public void retrPreservesEightBitOctetsAndEmptyMessageViaRawWrite() throws Exception {
        // 8-bit octets (0x80-0xFF) + bare LF + bare CR + leading dot + no trailing EOL
        byte[] rawBytes = new byte[]{
            'S', 'u', 'b', 'j', 'e', 'c', 't', ':', ' ', '8', 'b', 'i', 't', '\r', '\n', '\r', '\n',
            '.', (byte) 0xE9, (byte) 0xFF, '\n', 'a', '\r', (byte) 0x80
        };
        MimeMessage base = GreenMailUtil.newMimeMessage("Subject: 8bit\r\n\r\n");
        MimeMessage rawMsg = new MimeMessage(base) {
            @Override
            public void writeTo(OutputStream os) throws IOException {
                os.write(rawBytes);
            }
        };

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        new RetrCommand().execute(connectionWritingTo(out), stateWith(Collections.singletonList(messageWithCustomMime(1L, rawMsg))), "RETR 1");
        byte[] expected = new byte[]{
            '+', 'O', 'K', '\r', '\n',
            'S', 'u', 'b', 'j', 'e', 'c', 't', ':', ' ', '8', 'b', 'i', 't', '\r', '\n', '\r', '\n',
            '.', '.', (byte) 0xE9, (byte) 0xFF, '\r', '\n', 'a', '\r', '\n', (byte) 0x80, '\r', '\n',
            '.', '\r', '\n'
        };
        assertThat(out.toByteArray()).isEqualTo(expected);

        // Empty 0-byte message emits "+OK\r\n.\r\n".
        ByteArrayOutputStream emptyOut = new ByteArrayOutputStream();
        new RetrCommand().execute(connectionWritingTo(emptyOut), stateWith(Collections.singletonList(messageWithCustomMime(2L, rawWritingMessage("")))), "RETR 1");
        assertThat(emptyOut.toString(StandardCharsets.ISO_8859_1)).isEqualTo("+OK\r\n.\r\n");
    }

    private static StoredMessage messageWithCustomMime(long uid, MimeMessage customMime) {
        MimeMessage placeholder = GreenMailUtil.newMimeMessage("Subject: placeholder\r\n\r\n");
        return new TestStoredMessage(placeholder, new Date(), uid) {
            @Override
            public MimeMessage getMimeMessage() {
                return customMime;
            }
        };
    }

    @Test
    public void pop3OctetSizeHandlesBoundaryLineEndingsAndCachesPerSession() throws Exception {
        // Boundary inputs written verbatim by a custom MimeMessage.writeTo(OutputStream)
        assertThat(Pop3State.computeMessageOctetSize(rawWritingMessage(""))).isEqualTo(0L);
        assertThat(Pop3State.computeMessageOctetSize(rawWritingMessage("\n"))).isEqualTo(2L);
        assertThat(Pop3State.computeMessageOctetSize(rawWritingMessage("\r"))).isEqualTo(2L);
        assertThat(Pop3State.computeMessageOctetSize(rawWritingMessage("\r\n"))).isEqualTo(2L);
        assertThat(Pop3State.computeMessageOctetSize(rawWritingMessage("\r\r"))).isEqualTo(4L);
        assertThat(Pop3State.computeMessageOctetSize(rawWritingMessage("\r\r\n"))).isEqualTo(4L);
        assertThat(Pop3State.computeMessageOctetSize(rawWritingMessage("\n\r"))).isEqualTo(4L);
        assertThat(Pop3State.computeMessageOctetSize(rawWritingMessage("."))).isEqualTo(3L);
        assertThat(Pop3State.computeMessageOctetSize(rawWritingMessage("..\n.a"))).isEqualTo(8L);

        // Caching: repeated getMessageSize calls within a session serialize only once.
        AtomicInteger writeCount = new AtomicInteger();
        MimeMessage valid = GreenMailUtil.newMimeMessage("Subject: s\r\nFrom: f@localhost\r\n\r\nbody");
        StoredMessage countingMsg = new TestStoredMessage(valid, new Date(), 1L) {
            @Override
            public MimeMessage getMimeMessage() {
                try {
                    return new MimeMessage(valid) {
                        @Override
                        public void writeTo(OutputStream os) throws IOException, MessagingException {
                            writeCount.incrementAndGet();
                            super.writeTo(os);
                        }
                    };
                } catch (MessagingException e) {
                    throw new IllegalStateException(e);
                }
            }
        };

        Pop3State state = stateWith(Collections.singletonList(countingMsg));
        long expected = "Subject: s\r\nFrom: f@localhost\r\n\r\nbody\r\n".length();
        assertThat(state.getMessageSize(countingMsg)).isEqualTo(expected);
        assertThat(state.getMessageSize(countingMsg)).isEqualTo(expected);
        assertThat(writeCount.get()).isEqualTo(1);
    }

    private static MimeMessage rawWritingMessage(String raw) throws MessagingException {
        MimeMessage base = GreenMailUtil.newMimeMessage("Subject: s\r\n\r\n");
        byte[] bytes = raw.getBytes(StandardCharsets.ISO_8859_1);
        return new MimeMessage(base) {
            @Override
            public void writeTo(OutputStream os) throws IOException {
                os.write(bytes);
            }
        };
    }

    private static StoredMessage failingSerializationMessage(long uid) {
        return failingSerializationMessage(uid, "simulated serialization failure");
    }

    private static StoredMessage failingSerializationMessage(long uid, String errorMessage) {
        MimeMessage valid = GreenMailUtil.newMimeMessage("Subject: s\r\nFrom: f@localhost\r\n\r\nbody\r\n");
        return new TestStoredMessage(valid, new Date(), uid) {
            @Override
            public MimeMessage getMimeMessage() {
                try {
                    return new MimeMessage(valid) {
                        @Override
                        public void writeTo(OutputStream os) throws MessagingException {
                            throw new MessagingException(errorMessage);
                        }
                    };
                } catch (MessagingException e) {
                    throw new IllegalStateException(e);
                }
            }
        };
    }

    private static Pop3State stateWith(List<StoredMessage> messages) {
        UserManager userManager = new UserManager(new ImapHostManagerImpl(new InMemoryStore()));
        return new Pop3State(userManager) {
            @Override
            public boolean isAuthenticated() {
                return true;
            }

            @Override
            public List<StoredMessage> getMessages() {
                return messages;
            }
        };
    }

    private static Pop3Connection connectionWritingTo(OutputStream out) throws IOException {
        Socket socket = new Socket() {
            @Override
            public InputStream getInputStream() {
                return new ByteArrayInputStream(new byte[0]);
            }

            @Override
            public OutputStream getOutputStream() {
                return out;
            }

            @Override
            public InetAddress getInetAddress() {
                return InetAddress.getLoopbackAddress();
            }
        };
        return new Pop3Connection(null, socket);
    }
}
