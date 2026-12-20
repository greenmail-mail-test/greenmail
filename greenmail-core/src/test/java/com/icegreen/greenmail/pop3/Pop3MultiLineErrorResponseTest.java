package com.icegreen.greenmail.pop3;

import com.icegreen.greenmail.imap.ImapHostManagerImpl;
import com.icegreen.greenmail.pop3.commands.ListCommand;
import com.icegreen.greenmail.pop3.commands.RetrCommand;
import com.icegreen.greenmail.pop3.commands.TopCommand;
import com.icegreen.greenmail.pop3.commands.UidlCommand;
import com.icegreen.greenmail.store.InMemoryStore;
import com.icegreen.greenmail.store.MailMessageAttributes;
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
    public void listEmitsOnlySingleLineErrWhenSecondMessageAttributesFail() throws Exception {
        MimeMessage mime = GreenMailUtil.newMimeMessage("Subject: s\r\nFrom: f@localhost\r\n\r\nbody\r\n");
        StoredMessage okMsg = new TestStoredMessage(mime, new Date(), 1L);
        StoredMessage failingAttrsMsg = new TestStoredMessage(mime, new Date(), 2L) {
            @Override
            public MailMessageAttributes getAttributes() {
                throw new IllegalStateException("simulated attributes failure");
            }
        };

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        new ListCommand().execute(connectionWritingTo(out), stateWith(Arrays.asList(okMsg, failingAttrsMsg)), "LIST");

        String wire = out.toString(StandardCharsets.ISO_8859_1);
        assertThat(wire).isEqualTo("-ERR simulated attributes failure\r\n");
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

    private static StoredMessage failingSerializationMessage(long uid) {
        MimeMessage valid = GreenMailUtil.newMimeMessage("Subject: s\r\nFrom: f@localhost\r\n\r\nbody\r\n");
        return new TestStoredMessage(valid, new Date(), uid) {
            @Override
            public MimeMessage getMimeMessage() {
                try {
                    return new MimeMessage(valid) {
                        @Override
                        public void writeTo(OutputStream os) throws MessagingException {
                            throw new MessagingException("simulated serialization failure");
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

    private static Pop3Connection connectionWritingTo(ByteArrayOutputStream out) throws IOException {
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
