package com.icegreen.greenmail.pop3;

import com.icegreen.greenmail.imap.ImapHostManagerImpl;
import com.icegreen.greenmail.pop3.commands.Pop3CommandRegistry;
import com.icegreen.greenmail.store.InMemoryStore;
import com.icegreen.greenmail.user.UserManager;
import com.icegreen.greenmail.util.ServerSetupTest;
import org.junit.Test;

import javax.net.ssl.SSLException;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.Socket;
import java.net.SocketException;
import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

/**
 * Unit tests for {@link Pop3Handler} transport error handling.
 */
public class Pop3HandlerTest {

    @Test
    public void abruptSocketResetExitsCleanlyAndReleasesLock() throws Exception {
        UserManager userManager = new UserManager(new ImapHostManagerImpl(new InMemoryStore()));
        userManager.createUser("user@localhost", "user", "pwd");

        byte[] authInput = "USER user\r\nPASS pwd\r\n".getBytes(StandardCharsets.ISO_8859_1);
        Socket socket = socketThatThrowsAfterInput(authInput, new SocketException("Connection reset"));
        Pop3Handler handler = new Pop3Handler(new Pop3CommandRegistry(), userManager, socket, ServerSetupTest.POP3);

        assertThatCode(handler::run).doesNotThrowAnyException();

        // Maildrop lock must have been released on SocketException.
        Pop3State nextSession = new Pop3State(userManager);
        nextSession.setUser(userManager.getUser("user"));
        nextSession.authenticate("pwd");
        assertThat(nextSession.isAuthenticated()).isTrue();
        nextSession.releaseLock();
    }

    @Test
    public void sslHandshakeOrTransportFailureExitsCleanlyAndReleasesLock() throws Exception {
        UserManager userManager = new UserManager(new ImapHostManagerImpl(new InMemoryStore()));
        userManager.createUser("user@localhost", "user", "pwd");

        byte[] authInput = "USER user\r\nPASS pwd\r\n".getBytes(StandardCharsets.ISO_8859_1);
        Socket socket = socketThatThrowsAfterInput(authInput, new SSLException("Unsupported or unrecognized SSL message"));
        Pop3Handler handler = new Pop3Handler(new Pop3CommandRegistry(), userManager, socket, ServerSetupTest.POP3S);

        assertThatCode(handler::run).doesNotThrowAnyException();

        // Maildrop lock must have been released on SSLException.
        Pop3State nextSession = new Pop3State(userManager);
        nextSession.setUser(userManager.getUser("user"));
        nextSession.authenticate("pwd");
        assertThat(nextSession.isAuthenticated()).isTrue();
        nextSession.releaseLock();
    }

    @Test
    public void genericIoExceptionExitsCleanlyAndReleasesLock() throws Exception {
        UserManager userManager = new UserManager(new ImapHostManagerImpl(new InMemoryStore()));
        userManager.createUser("user@localhost", "user", "pwd");

        byte[] authInput = "USER user\r\nPASS pwd\r\n".getBytes(StandardCharsets.ISO_8859_1);
        Socket socket = socketThatThrowsAfterInput(authInput, new EOFException("Unexpected EOF"));
        Pop3Handler handler = new Pop3Handler(new Pop3CommandRegistry(), userManager, socket, ServerSetupTest.POP3);

        assertThatCode(handler::run).doesNotThrowAnyException();

        // Maildrop lock must have been released on IOException.
        Pop3State nextSession = new Pop3State(userManager);
        nextSession.setUser(userManager.getUser("user"));
        nextSession.authenticate("pwd");
        assertThat(nextSession.isAuthenticated()).isTrue();
        nextSession.releaseLock();
    }

    private static Socket socketThatThrowsAfterInput(byte[] initialBytes, IOException failure) {
        return new Socket() {
            private final ByteArrayOutputStream out = new ByteArrayOutputStream();
            private final InputStream in = new InputStream() {
                private int pos = 0;

                @Override
                public int read() throws IOException {
                    if (pos < initialBytes.length) {
                        return initialBytes[pos++] & 0xFF;
                    }
                    throw failure;
                }
            };

            @Override
            public InputStream getInputStream() {
                return in;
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
    }
}
