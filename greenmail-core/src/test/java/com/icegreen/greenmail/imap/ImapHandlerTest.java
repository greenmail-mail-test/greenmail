package com.icegreen.greenmail.imap;

import com.icegreen.greenmail.imap.commands.ImapCommand;
import com.icegreen.greenmail.imap.commands.ImapCommandFactory;
import com.icegreen.greenmail.junit.GreenMailRule;
import com.icegreen.greenmail.store.InMemoryStore;
import com.icegreen.greenmail.store.MailFolder;
import com.icegreen.greenmail.user.GreenMailUser;
import com.icegreen.greenmail.user.UserManager;
import com.icegreen.greenmail.util.GreenMailUtil;
import com.icegreen.greenmail.util.ServerSetupTest;
import org.junit.Rule;
import org.junit.Test;

import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Tests for IMAP connection lifecycle, dispatch, state enforcement, and error recovery
 * (RFC 3501 §§2.2, 3, 5.4, 7.1).
 */
public class ImapHandlerTest {
    private static final String CRLF = "\r\n";

    @Rule
    public final GreenMailRule greenMail = new GreenMailRule(ServerSetupTest.SMTP_IMAP);

    @Test
    public void forceConnectionCloseWhenResponseNullDoesNotThrow() {
        ImapHostManager imapHostManager = new ImapHostManagerImpl(new InMemoryStore());
        UserManager userManager = new UserManager(imapHostManager);
        ImapHandler handler = new ImapHandler(userManager, imapHostManager, new Socket(), ServerSetupTest.IMAP);

        // Regression for GH-902: response is still null before run() starts (or after close() cleared it)
        handler.forceConnectionClose("Mailbox INBOX has been deleted");
    }

    @Test
    public void forceConnectionCloseAfterCloseDoesNotThrow() {
        ImapHostManager imapHostManager = new ImapHostManagerImpl(new InMemoryStore());
        UserManager userManager = new UserManager(imapHostManager);
        ImapHandler handler = new ImapHandler(userManager, imapHostManager, new Socket(), ServerSetupTest.IMAP);

        handler.close();
        handler.forceConnectionClose("Mailbox INBOX has been deleted");
    }

    @Test
    public void commandFactoryRejectsNullAndAllCommandsInvalidInLogoutState() {
        ImapCommandFactory factory = new ImapCommandFactory();
        assertThat(factory.getCommand(null)).isNull();
        assertThat(factory.getCommand("NO_SUCH_COMMAND")).isNull();

        for (String name : new String[]{
            "CAPABILITY", "NOOP", "LOGOUT",
            "LOGIN", "AUTHENTICATE", "STARTTLS",
            "SELECT", "EXAMINE", "LIST", "IDLE",
            "CHECK", "CLOSE", "FETCH", "STORE", "UID"
        }) {
            ImapCommand cmd = factory.getCommand(name);
            assertThat(cmd).as("command %s", name).isNotNull();
            assertThat(cmd.validForState(ImapSessionState.LOGOUT))
                .as("%s must not be valid in LOGOUT state", name)
                .isFalse();
        }
    }

    @Test
    public void closeConnectionTransitionsToLogoutAndDetachesFolderListener() throws Exception {
        ImapHostManager imapHostManager = new ImapHostManagerImpl(new InMemoryStore());
        UserManager userManager = new UserManager(imapHostManager);
        GreenMailUser user = userManager.createUser("foo@localhost", "foo@localhost", "pwd");
        MailFolder inbox = imapHostManager.getInbox(user);

        AtomicInteger forceCloseCalls = new AtomicInteger();
        ImapHandler handler = new ImapHandler(userManager, imapHostManager, new Socket(), ServerSetupTest.IMAP) {
            @Override
            public void forceConnectionClose(String message) {
                forceCloseCalls.incrementAndGet();
                super.forceConnectionClose(message);
            }
        };

        ImapSessionImpl session = new ImapSessionImpl(imapHostManager, userManager, handler, "127.0.0.1");
        session.setAuthenticated(user);
        session.setSelected(inbox, false);
        assertThat(session.getState()).isEqualTo(ImapSessionState.SELECTED);

        session.closeConnection();
        assertThat(session.getState()).isEqualTo(ImapSessionState.LOGOUT);
        assertThat(session.getSelected()).isNull();

        // Deleting/signaling the mailbox must no longer notify the closed session
        inbox.signalDeletion();
        assertThat(forceCloseCalls.get()).isZero();
    }

    @Test
    public void requestFramingRejectsMalformedTagsCommandsAndLeadingWhitespace() throws Exception {
        try (Socket socket = connect();
             OutputStream out = socket.getOutputStream();
             BufferedReader in = reader(socket)) {
            socket.setSoTimeout(5000);
            assertThat(in.readLine()).startsWith("* OK IMAP4rev1 ");

            // Untagged BAD for missing/invalid tags or leading whitespace (RFC 3501 §9)
            for (String badLine : new String[]{
                CRLF,
                "   " + CRLF,
                " a1 NOOP" + CRLF,
                "\ta1 NOOP" + CRLF,
                "b3\tNOOP" + CRLF,
                "+ NOOP" + CRLF,
                "a1+ NOOP" + CRLF,
                "* NOOP" + CRLF
            }) {
                send(out, badLine);
                assertThat(in.readLine()).as("expected untagged BAD for '%s'", badLine.trim())
                    .startsWith("* BAD ");
            }

            // Tagged BAD for valid tag with missing/invalid/unknown command or extra arguments
            String[][] taggedBadCases = {
                {"b1", "b1" + CRLF},
                {"b2", "b2 " + CRLF},
                {"b3", "b3 NOOP\targ" + CRLF},
                {"b4", "b4 (NOOP)" + CRLF},
                {"b5", "b5 UNKNOWNCMD arg1 arg2" + CRLF},
                {"b6", "b6 NOOP unexpected" + CRLF},
                {"b7", "b7 NOOP " + CRLF},
                {"b8", "b8 CAPABILITY   " + CRLF}
            };
            for (String[] tc : taggedBadCases) {
                send(out, tc[1]);
                assertThat(lastLine(in, tc[0])).as("expected tagged BAD for %s", tc[0])
                    .startsWith(tc[0] + " BAD ");
            }

            // Session must remain synchronized after all syntax errors
            send(out, "c1 NOOP" + CRLF);
            assertThat(readUntilTag(in, "c1")).containsExactly("c1 OK NOOP completed.");
        }
    }

    @Test
    public void astringTagAndListMailboxAllowRightBracketAndRejectGluedOrTabArguments() throws Exception {
        greenMail.setUser("foo@localhost", "p]wd");

        try (Socket socket = connect();
             OutputStream out = socket.getOutputStream();
             BufferedReader in = reader(socket)) {
            socket.setSoTimeout(5000);
            assertThat(in.readLine()).startsWith("* OK ");

            // RFC 3501 §9: ']' (resp-specials) is valid in tag, astring, and list-mailbox
            send(out, "a]1 NOOP" + CRLF);
            assertThat(readUntilTag(in, "a]1")).containsExactly("a]1 OK NOOP completed.");

            // Glued quoted/literal arguments without SP must be rejected with tagged BAD
            send(out, "a2 LOGIN \"foo@localhost\"p]wd" + CRLF);
            assertThat(lastLine(in, "a2")).startsWith("a2 BAD ");
            send(out, "a3 LOGIN {13+}" + CRLF + "foo@localhostp]wd" + CRLF);
            assertThat(lastLine(in, "a3")).startsWith("a3 BAD ");

            // Unquoted astring password with ']' must succeed
            send(out, "a4 LOGIN foo@localhost p]wd" + CRLF);
            assertThat(lastLine(in, "a4")).startsWith("a4 OK ");

            // Unquoted mailbox name and LIST pattern with ']' (e.g. [Gmail])
            send(out, "a5 CREATE [Gmail]" + CRLF);
            assertThat(lastLine(in, "a5")).startsWith("a5 OK ");
            send(out, "a6 CREATE [Gmail].Sent" + CRLF);
            assertThat(lastLine(in, "a6")).startsWith("a6 OK ");
            send(out, "a7 LIST \"\" [Gmail].*" + CRLF);
            List<String> listLines = readUntilTag(in, "a7");
            assertThat(listLines).anyMatch(l -> l.startsWith("* LIST") && l.endsWith("\"[Gmail].Sent\""));
            assertThat(listLines.get(listLines.size() - 1)).startsWith("a7 OK ");

            // TAB inside argument must return tagged BAD without desyncing session
            send(out, "a8 SELECT foo\tbar" + CRLF);
            assertThat(lastLine(in, "a8")).startsWith("a8 BAD ");
            send(out, "a9 NOOP" + CRLF);
            assertThat(readUntilTag(in, "a9")).containsExactly("a9 OK NOOP completed.");

            // APPEND with RFC 3501 space-padded single-digit date-time succeeds; invalid date-time returns BAD
            send(out, "a10 APPEND INBOX (\\Seen) \" 7-Feb-1994 21:52:25 -0800\" {5+}" + CRLF + "hello" + CRLF);
            assertThat(lastLine(in, "a10")).startsWith("a10 OK ");
            send(out, "a11 APPEND INBOX \"31-Feb-2017 12:00:00 +0000\" {5}" + CRLF);
            assertThat(lastLine(in, "a11")).startsWith("a11 BAD ");
            send(out, "a12 NOOP" + CRLF);
            assertThat(readUntilTag(in, "a12")).containsExactly("a12 OK NOOP completed.");
        }
    }

    @Test
    public void wrongStateCommandsReturnTaggedBadWithoutCorruptingSessionState() throws Exception {
        greenMail.setUser("foo@localhost", "pwd");

        try (Socket socket = connect();
             OutputStream out = socket.getOutputStream();
             BufferedReader in = reader(socket)) {
            socket.setSoTimeout(5000);
            assertThat(in.readLine()).startsWith("* OK ");

            // NON_AUTHENTICATED: authenticated & selected commands must return tagged BAD
            send(out, "a1 SELECT INBOX" + CRLF);
            assertThat(lastLine(in, "a1")).startsWith("a1 BAD ");
            send(out, "a2 LIST \"\" \"*\"" + CRLF);
            assertThat(lastLine(in, "a2")).startsWith("a2 BAD ");
            send(out, "a3 FETCH 1 FLAGS" + CRLF);
            assertThat(lastLine(in, "a3")).startsWith("a3 BAD ");

            // Transition to AUTHENTICATED
            send(out, "a4 LOGIN foo@localhost pwd" + CRLF);
            assertThat(lastLine(in, "a4")).startsWith("a4 OK ");

            // AUTHENTICATED: non-auth and selected-only commands must return tagged BAD
            send(out, "a5 LOGIN foo@localhost pwd" + CRLF);
            assertThat(lastLine(in, "a5")).startsWith("a5 BAD ");
            send(out, "a6 AUTHENTICATE XOAUTH2" + CRLF);
            assertThat(lastLine(in, "a6")).startsWith("a6 BAD ");
            send(out, "a7 CHECK" + CRLF);
            assertThat(lastLine(in, "a7")).startsWith("a7 BAD ");
            send(out, "a8 CLOSE" + CRLF);
            assertThat(lastLine(in, "a8")).startsWith("a8 BAD ");
            send(out, "a9 FETCH 1 FLAGS" + CRLF);
            assertThat(lastLine(in, "a9")).startsWith("a9 BAD ");

            // Transition to SELECTED (confirms auth state was preserved)
            send(out, "a10 SELECT INBOX" + CRLF);
            assertThat(lastLine(in, "a10")).startsWith("a10 OK ");

            // SELECTED: non-auth commands must return tagged BAD without deselecting mailbox
            send(out, "a11 LOGIN foo@localhost pwd" + CRLF);
            assertThat(lastLine(in, "a11")).startsWith("a11 BAD ");

            // Selected mailbox must still be active
            send(out, "a12 CLOSE" + CRLF);
            assertThat(lastLine(in, "a12")).startsWith("a12 OK ");
        }
    }

    @Test
    public void logoutDoesNotExpungeDeletedMessagesAndDetachesSelectedFolder() throws Exception {
        greenMail.setUser("foo@localhost", "pwd");
        GreenMailUtil.sendTextEmail("foo@localhost", "bar@localhost", "Keep me", "Body",
            greenMail.getSmtp().getServerSetup());
        greenMail.waitForIncomingEmail(1);

        try (Socket socket = connect();
             OutputStream out = socket.getOutputStream();
             BufferedReader in = reader(socket)) {
            socket.setSoTimeout(5000);
            assertThat(in.readLine()).startsWith("* OK ");
            send(out, "a1 LOGIN foo@localhost pwd" + CRLF);
            assertThat(lastLine(in, "a1")).startsWith("a1 OK ");
            send(out, "a2 SELECT INBOX" + CRLF);
            assertThat(lastLine(in, "a2")).startsWith("a2 OK ");
            send(out, "a3 STORE 1 +FLAGS (\\Deleted)" + CRLF);
            assertThat(lastLine(in, "a3")).startsWith("a3 OK ");

            // RFC 3501 §§6.1.3, 6.4.2: LOGOUT sends * BYE then tagged OK and does NOT expunge \Deleted
            send(out, "a4 LOGOUT" + CRLF);
            List<String> logoutLines = readUntilTag(in, "a4");
            assertThat(logoutLines).hasSize(2);
            assertThat(logoutLines.get(0)).startsWith("* BYE ");
            assertThat(logoutLines.get(1)).startsWith("a4 OK ");
            assertThat(in.readLine()).isNull();
        }

        // Verify the \Deleted message is still present on a new session
        try (Socket socket = connect();
             OutputStream out = socket.getOutputStream();
             BufferedReader in = reader(socket)) {
            socket.setSoTimeout(5000);
            assertThat(in.readLine()).startsWith("* OK ");
            send(out, "b1 LOGIN foo@localhost pwd" + CRLF);
            assertThat(lastLine(in, "b1")).startsWith("b1 OK ");
            send(out, "b2 SELECT INBOX" + CRLF);
            assertThat(readUntilTag(in, "b2")).contains("* 1 EXISTS");
        }
    }

    @Test
    public void deletingSelectedMailboxSendsSingleByeWithoutConcurrentModification() throws Exception {
        greenMail.setUser("foo@localhost", "pwd");

        try (Socket selectedSocket = connect();
             OutputStream selectedOut = selectedSocket.getOutputStream();
             BufferedReader selectedIn = reader(selectedSocket);
             Socket otherSocket = connect();
             OutputStream otherOut = otherSocket.getOutputStream();
             BufferedReader otherIn = reader(otherSocket)) {
            selectedSocket.setSoTimeout(5000);
            otherSocket.setSoTimeout(5000);

            assertThat(selectedIn.readLine()).startsWith("* OK ");
            send(selectedOut, "a1 LOGIN foo@localhost pwd" + CRLF);
            assertThat(lastLine(selectedIn, "a1")).startsWith("a1 OK ");
            send(selectedOut, "a2 CREATE work" + CRLF);
            assertThat(lastLine(selectedIn, "a2")).startsWith("a2 OK ");
            send(selectedOut, "a3 SELECT work" + CRLF);
            assertThat(lastLine(selectedIn, "a3")).startsWith("a3 OK ");

            assertThat(otherIn.readLine()).startsWith("* OK ");
            send(otherOut, "b1 LOGIN foo@localhost pwd" + CRLF);
            assertThat(lastLine(otherIn, "b1")).startsWith("b1 OK ");
            send(otherOut, "b2 DELETE work" + CRLF);
            assertThat(lastLine(otherIn, "b2")).startsWith("b2 OK ");

            assertThat(selectedIn.readLine()).startsWith("* BYE Mailbox work has been deleted");
            assertThat(selectedIn.readLine()).isNull();
        }
    }

    @Test
    public void oversizedUnterminatedErrorLineClosesConnectionWithBye() throws Exception {
        try (Socket socket = connect();
             OutputStream out = socket.getOutputStream();
             BufferedReader in = reader(socket)) {
            socket.setSoTimeout(5000);
            assertThat(in.readLine()).startsWith("* OK ");

            StringBuilder oversized = new StringBuilder(ImapRequestHandler.MAX_DRAIN_LINE_LENGTH + 128);
            oversized.append("a1 UNKNOWN ");
            for (int i = 0; i < ImapRequestHandler.MAX_DRAIN_LINE_LENGTH + 64; i++) {
                oversized.append('x');
            }
            send(out, oversized.toString());

            assertThat(in.readLine()).startsWith("a1 BAD ");
            assertThat(in.readLine()).startsWith("* BYE Command line too long");
            assertThat(in.readLine()).isNull();
        }
    }

    @Test
    public void truncatedCommandEofAndSocketTimeoutCloseCleanlyWithBye() throws Exception {
        // 1) Abrupt EOF mid-line must not leak or leave server unhealthy
        for (String truncated : new String[]{"a1", "a1 NOOP", "a1 LOGIN foo"}) {
            try (Socket socket = connect();
                 OutputStream out = socket.getOutputStream();
                 BufferedReader in = reader(socket)) {
                socket.setSoTimeout(5000);
                assertThat(in.readLine()).startsWith("* OK ");
                send(out, truncated);
                socket.shutdownOutput();
                while (in.readLine() != null) {
                    // drain any response until clean close
                }
            }
        }

        // 2) Autologout timeout between commands sends * BYE and closes (RFC 3501 §§5.4, 7.1.5)
        greenMail.getImap().setClientSocketTimeout(150);
        try (Socket socket = connect();
             BufferedReader in = reader(socket)) {
            socket.setSoTimeout(5000);
            assertThat(in.readLine()).startsWith("* OK ");
            assertThat(in.readLine()).startsWith("* BYE Autologout");
            assertThat(in.readLine()).isNull();
        } finally {
            greenMail.getImap().setClientSocketTimeout(30_000);
        }

        // 3) SocketTimeoutException mid-command sends * BYE instead of tagged BAD
        ImapRequestHandler requestHandler = new ImapRequestHandler();
        ImapSessionImpl session = new ImapSessionImpl(null, null, null, "127.0.0.1");
        InputStream timingOutInput = new InputStream() {
            private final byte[] prefix = "a1 LOGIN foo ".getBytes(StandardCharsets.US_ASCII);
            private int idx = 0;

            @Override
            public int read() throws IOException {
                if (idx < prefix.length) {
                    return prefix[idx++];
                }
                throw new SocketTimeoutException("Simulated mid-command timeout");
            }
        };
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        boolean keepOpen = requestHandler.handleRequest(timingOutInput, out, session);
        assertThat(keepOpen).isFalse();
        assertThat(out.toString(StandardCharsets.US_ASCII))
            .isEqualTo("* BYE Autologout; idle for too long" + CRLF);

        // 4) consumeLine() EOF returns false cleanly instead of throwing ProtocolException
        ByteArrayOutputStream eofOut = new ByteArrayOutputStream();
        boolean keepOpenAfterEof = requestHandler.handleRequest(
            new ByteArrayInputStream("a1 UNKNOWN arg".getBytes(StandardCharsets.US_ASCII)),
            eofOut,
            new ImapSessionImpl(null, null, null, "127.0.0.1"));
        assertThat(keepOpenAfterEof).isFalse();
        assertThat(eofOut.toString(StandardCharsets.US_ASCII)).startsWith("a1 BAD ");
    }

    private Socket connect() throws IOException {
        return new Socket(greenMail.getImap().getBindTo(), greenMail.getImap().getPort());
    }

    private static BufferedReader reader(Socket socket) throws IOException {
        return new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.ISO_8859_1));
    }

    private static void send(OutputStream out, String command) throws IOException {
        out.write(command.getBytes(StandardCharsets.ISO_8859_1));
        out.flush();
    }

    private static String lastLine(BufferedReader in, String tag) throws IOException {
        List<String> lines = readUntilTag(in, tag);
        return lines.get(lines.size() - 1);
    }

    private static List<String> readUntilTag(BufferedReader in, String tag) throws IOException {
        List<String> lines = new ArrayList<>();
        String line;
        while ((line = in.readLine()) != null) {
            lines.add(line);
            if (line.startsWith(tag + " ")) {
                break;
            }
        }
        return lines;
    }
}
