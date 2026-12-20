package com.icegreen.greenmail.pop3;

import com.icegreen.greenmail.imap.ImapHostManagerImpl;
import com.icegreen.greenmail.pop3.commands.Pop3CommandRegistry;
import com.icegreen.greenmail.store.FolderException;
import com.icegreen.greenmail.store.InMemoryStore;
import com.icegreen.greenmail.user.GreenMailUser;
import com.icegreen.greenmail.user.UserManager;
import com.icegreen.greenmail.util.ServerSetupTest;
import org.junit.Test;

import javax.net.ssl.SSLException;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.Socket;
import java.net.SocketException;
import java.nio.charset.StandardCharsets;
import java.util.Base64;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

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

    public void missingInboxFailsAuthenticationWithErrInsteadOfReplyingOk() throws Exception {
        ImapHostManagerImpl hostManager = new ImapHostManagerImpl(new InMemoryStore());
        UserManager userManager = new UserManager(hostManager);
        GreenMailUser user = userManager.createUser("user@localhost", "user", "pwd");
        hostManager.deletePrivateMailAccount(user);

        // Direct Pop3State contract: missing inbox throws FolderException and stays unauthenticated.
        Pop3State state = new Pop3State(userManager);
        state.setUser(user);
        assertThatThrownBy(() -> state.authenticate("pwd"))
            .isInstanceOf(FolderException.class)
            .hasMessageContaining("No inbox found");
        assertThat(state.isAuthenticated()).isFalse();

        // Wire contract: both PASS and AUTH PLAIN must reply -ERR (never +OK) when inbox is missing.
        String plain = Base64.getEncoder().encodeToString("\u0000user\u0000pwd".getBytes(StandardCharsets.UTF_8));
        byte[] input = ("USER user\r\nPASS pwd\r\nAUTH PLAIN " + plain + "\r\nSTAT\r\nQUIT\r\n")
            .getBytes(StandardCharsets.ISO_8859_1);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        Socket socket = socketWithStreams(new ByteArrayInputStream(input), out);
        Pop3Handler handler = new Pop3Handler(new Pop3CommandRegistry(), userManager, socket, ServerSetupTest.POP3);
        handler.run();

        String[] lines = out.toString(StandardCharsets.ISO_8859_1).split("\r\n");
        assertThat(lines).hasSize(6);
        assertThat(lines[0]).startsWith("+OK POP3 GreenMail Server v");
        assertThat(lines[1]).isEqualTo("+OK"); // USER
        assertThat(lines[2]).startsWith("-ERR Authentication failed:"); // PASS
        assertThat(lines[3]).startsWith("-ERR Authentication failed, internal error:"); // AUTH PLAIN
        assertThat(lines[4]).isEqualTo("-ERR Command 'STAT' not valid for this state");
        assertThat(lines[5]).startsWith("+OK"); // QUIT
    }

    private static Socket socketWithStreams(InputStream in, OutputStream out) {
        return new Socket() {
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
