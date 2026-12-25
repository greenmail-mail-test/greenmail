package com.icegreen.greenmail.pop3;

import com.icegreen.greenmail.imap.ImapHostManagerImpl;
import com.icegreen.greenmail.pop3.commands.Pop3Command;
import com.icegreen.greenmail.pop3.commands.Pop3CommandRegistry;
import com.icegreen.greenmail.store.FolderException;
import com.icegreen.greenmail.store.InMemoryStore;
import com.icegreen.greenmail.store.MailFolder;
import com.icegreen.greenmail.user.GreenMailUser;
import com.icegreen.greenmail.user.UserManager;
import com.icegreen.greenmail.util.GreenMailUtil;
import com.icegreen.greenmail.util.ServerSetupTest;
import jakarta.mail.Flags;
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

    @Test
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

    @Test
    public void bareCrDoesNotSplitCommandsOrTriggerSmuggledQuit() throws Exception {
        ImapHostManagerImpl hostManager = new ImapHostManagerImpl(new InMemoryStore());
        UserManager userManager = new UserManager(hostManager);
        GreenMailUser user = userManager.createUser("user@localhost", "user", "pwd");
        MailFolder inbox = hostManager.getInbox(user);
        inbox.store(GreenMailUtil.newMimeMessage("Subject: s\r\nFrom: f@localhost\r\n\r\nbody\r\n"));

        // 1) "PASS pwd\rQUIT\r\n" must be parsed as a single PASS command (invalid password),
        //    never split into "PASS pwd" + "QUIT".
        // 2) After valid login and DELE 1, "QUIT\r\r\n" and "NOOP\rSTAT\r\n" must be rejected as
        //    single unrecognized commands without closing or expunging.
        byte[] input = (
            "USER user\r\n"
            + "PASS pwd\rQUIT\r\n"
            + "STAT\r\n"
            + "USER user\r\n"
            + "PASS pwd\r\n"
            + "DELE 1\r\n"
            + "QUIT\r\r\n"
            + "NOOP\rSTAT\r\n"
            + "RSET\r\n"
            + "QUIT\r\n"
        ).getBytes(StandardCharsets.ISO_8859_1);

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        Socket socket = socketWithStreams(new ByteArrayInputStream(input), out);
        Pop3Handler handler = new Pop3Handler(new Pop3CommandRegistry(), userManager, socket, ServerSetupTest.POP3);
        handler.run();

        String[] lines = out.toString(StandardCharsets.ISO_8859_1).split("\r\n");
        assertThat(lines).hasSize(11);
        assertThat(lines[0]).startsWith("+OK POP3 GreenMail Server v");
        assertThat(lines[1]).isEqualTo("+OK"); // USER user
        assertThat(lines[2]).startsWith("-ERR Authentication failed:"); // PASS pwd\rQUIT
        assertThat(lines[3]).isEqualTo("-ERR Command 'STAT' not valid for this state"); // still AUTHORIZATION
        assertThat(lines[4]).isEqualTo("+OK"); // USER user
        assertThat(lines[5]).isEqualTo("+OK"); // PASS pwd
        assertThat(lines[6]).startsWith("+OK"); // DELE 1
        assertThat(lines[7]).isEqualTo("-ERR Invalid command syntax"); // QUIT\r (valid command name with bare CR)
        assertThat(lines[8]).startsWith("-ERR Command 'NOOPSTAT' not recognized"); // NOOP\rSTAT
        assertThat(lines[9]).startsWith("+OK"); // RSET (session still alive)
        assertThat(lines[10]).startsWith("+OK"); // QUIT
        assertThat(inbox.getMessages()).hasSize(1);
    }

    @Test
    public void readLinePreservesBareCrAndEnforcesMaxLength() throws Exception {
        byte[] input = (
            "abc\r\n"
            + "def\n"
            + "a\rb\r\n"
            + "a\r\r\n"
            + "12345\r\n"
            + "12345\rX\r\n"
            + "12345\r\r\n"
            + "QUIT\r"
        ).getBytes(StandardCharsets.ISO_8859_1);

        Pop3Connection conn = new Pop3Connection(null, socketWithStreams(new ByteArrayInputStream(input), new ByteArrayOutputStream()));
        assertThat(conn.readLine(5)).isEqualTo("abc");
        assertThat(conn.readLine(5)).isEqualTo("def");
        assertThat(conn.readLine(5)).isEqualTo("a\rb");
        assertThat(conn.readLine(5)).isEqualTo("a\r");
        assertThat(conn.readLine(5)).isEqualTo("12345");
        assertThat(conn.readLine(5)).hasSize(6); // exceeds maxLength=5
        assertThat(conn.readLine(5)).hasSize(6); // exceeds maxLength=5
        assertThat(conn.readLine(5)).isNull(); // EOF after bare CR without LF
    }

    @Test
    public void writeErrorClosesHandlerReleasesLockAndSkipsSubsequentCommands() throws Exception {
        ImapHostManagerImpl hostManager = new ImapHostManagerImpl(new InMemoryStore());
        UserManager userManager = new UserManager(hostManager);
        GreenMailUser user = userManager.createUser("user@localhost", "user", "pwd");
        MailFolder inbox = hostManager.getInbox(user);
        inbox.store(GreenMailUtil.newMimeMessage("Subject: s\r\nFrom: f@localhost\r\n\r\nbody\r\n"));

        // Allow greeting + USER +OK + PASS +OK + RETR +OK, then fail on message body write.
        // Subsequent DELE 1 and QUIT must never execute once the write error closes the handler.
        byte[] input = "USER user\r\nPASS pwd\r\nRETR 1\r\nDELE 1\r\nQUIT\r\n"
            .getBytes(StandardCharsets.ISO_8859_1);
        OutputStream failingOut = new OutputStream() {
            private int lineCount = 0;

            @Override
            public void write(int b) throws IOException {
                if (lineCount >= 4) {
                    throw new IOException("Broken pipe");
                }
                if (b == '\n') {
                    lineCount++;
                }
            }
        };

        Socket socket = socketWithStreams(new ByteArrayInputStream(input), failingOut);
        Pop3Handler handler = new Pop3Handler(new Pop3CommandRegistry(), userManager, socket, ServerSetupTest.POP3);
        assertThatCode(handler::run).doesNotThrowAnyException();

        assertThat(handler.isQuitting()).isTrue();
        // RETR write failed, so message must remain UNSEEN and DELE/QUIT must not have executed.
        assertThat(inbox.getMessages()).hasSize(1);
        assertThat(inbox.getMessages().get(0).isSet(Flags.Flag.SEEN)).isFalse();

        // Maildrop lock must have been released.
        Pop3State nextSession = new Pop3State(userManager);
        nextSession.setUser(user);
        nextSession.authenticate("pwd");
        assertThat(nextSession.isAuthenticated()).isTrue();
        nextSession.releaseLock();
    }

    @Test
    public void unterminatedStreamBeyondDrainLimitSendsErrClosesAndReleasesLock() throws Exception {
        UserManager userManager = new UserManager(new ImapHostManagerImpl(new InMemoryStore()));
        GreenMailUser user = userManager.createUser("user@localhost", "user", "pwd");

        byte[] prefix = "USER user\r\nPASS pwd\r\n".getBytes(StandardCharsets.ISO_8859_1);
        InputStream infiniteNonLf = new InputStream() {
            private int pos = 0;

            @Override
            public int read() {
                if (pos < prefix.length) {
                    return prefix[pos++] & 0xFF;
                }
                return 'A';
            }
        };
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        Socket socket = socketWithStreams(infiniteNonLf, out);
        Pop3Handler handler = new Pop3Handler(new Pop3CommandRegistry(), userManager, socket, ServerSetupTest.POP3);

        assertThatCode(handler::run).doesNotThrowAnyException();
        assertThat(handler.isQuitting()).isTrue();

        String[] lines = out.toString(StandardCharsets.ISO_8859_1).split("\r\n");
        assertThat(lines).hasSize(4);
        assertThat(lines[0]).startsWith("+OK POP3 GreenMail Server v");
        assertThat(lines[1]).isEqualTo("+OK");
        assertThat(lines[2]).isEqualTo("+OK");
        assertThat(lines[3]).isEqualTo("-ERR Command line too long");

        // Maildrop lock must have been released.
        Pop3State nextSession = new Pop3State(userManager);
        nextSession.setUser(user);
        nextSession.authenticate("pwd");
        assertThat(nextSession.isAuthenticated()).isTrue();
        nextSession.releaseLock();
    }

    @Test
    public void controlCharsInRecognizedCommandNameReportInvalidCommandSyntax() throws Exception {
        UserManager userManager = new UserManager(new ImapHostManagerImpl(new InMemoryStore()));
        byte[] input = "STAT\t\r\nNOOP\u0000\r\nFOO\tBAR\r\nQUIT\r\n".getBytes(StandardCharsets.ISO_8859_1);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        Socket socket = socketWithStreams(new ByteArrayInputStream(input), out);
        Pop3Handler handler = new Pop3Handler(new Pop3CommandRegistry(), userManager, socket, ServerSetupTest.POP3);
        handler.run();

        String[] lines = out.toString(StandardCharsets.ISO_8859_1).split("\r\n");
        assertThat(lines).hasSize(5);
        assertThat(lines[0]).startsWith("+OK POP3 GreenMail Server v");
        assertThat(lines[1]).isEqualTo("-ERR Invalid command syntax");
        assertThat(lines[2]).isEqualTo("-ERR Invalid command syntax");
        assertThat(lines[3]).isEqualTo("-ERR Command 'FOOBAR' not recognized");
        assertThat(lines[4]).startsWith("+OK");
    }

    @Test
    public void unexpectedRuntimeExceptionExitsCleanlyAndReleasesLock() throws Exception {
        UserManager userManager = new UserManager(new ImapHostManagerImpl(new InMemoryStore()));
        GreenMailUser user = userManager.createUser("user@localhost", "user", "pwd");

        Pop3CommandRegistry failingRegistry = new Pop3CommandRegistry() {
            @Override
            public Pop3Command getCommand(String name) {
                if ("NOOP".equals(name)) {
                    return new Pop3Command() {
                        @Override
                        public boolean isValidForState(Pop3State state) {
                            return true;
                        }

                        @Override
                        public void execute(Pop3Connection conn, Pop3State state, String cmd) {
                            throw new RuntimeException("unexpected boom");
                        }
                    };
                }
                return super.getCommand(name);
            }
        };

        byte[] input = "USER user\r\nPASS pwd\r\nNOOP\r\n".getBytes(StandardCharsets.ISO_8859_1);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        Socket socket = socketWithStreams(new ByteArrayInputStream(input), out);
        Pop3Handler handler = new Pop3Handler(failingRegistry, userManager, socket, ServerSetupTest.POP3);

        assertThatCode(handler::run).doesNotThrowAnyException();
        assertThat(handler.isQuitting()).isTrue();

        Pop3State nextSession = new Pop3State(userManager);
        nextSession.setUser(user);
        nextSession.authenticate("pwd");
        assertThat(nextSession.isAuthenticated()).isTrue();
        nextSession.releaseLock();
    }

    @Test
    @SuppressWarnings("deprecation")
    public void deprecatedConnectionCloseDelegatesToHandlerLifecycle() throws Exception {
        UserManager userManager = new UserManager(new ImapHostManagerImpl(new InMemoryStore()));
        Socket socket = socketWithStreams(new ByteArrayInputStream(new byte[0]), new ByteArrayOutputStream());
        Pop3Handler handler = new Pop3Handler(new Pop3CommandRegistry(), userManager, socket, ServerSetupTest.POP3);
        Pop3Connection conn = new Pop3Connection(handler, socket);

        assertThat(handler.isQuitting()).isFalse();
        conn.close();
        assertThat(handler.isQuitting()).isTrue();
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
