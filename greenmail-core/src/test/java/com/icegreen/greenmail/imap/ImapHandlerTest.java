package com.icegreen.greenmail.imap;

import com.icegreen.greenmail.imap.commands.ImapCommand;
import com.icegreen.greenmail.imap.commands.ImapCommandFactory;
import com.icegreen.greenmail.junit.GreenMailRule;
import com.icegreen.greenmail.store.InMemoryStore;
import com.icegreen.greenmail.store.MailFolder;
import com.icegreen.greenmail.test.ImapTestClient;
import com.icegreen.greenmail.user.GreenMailUser;
import com.icegreen.greenmail.user.UserManager;
import com.icegreen.greenmail.util.GreenMailUtil;
import com.icegreen.greenmail.util.ServerSetupTest;
import org.junit.Rule;
import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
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
        try (ImapTestClient client = ImapTestClient.connect(greenMail.getImap())) {
            assertThat(client.readGreeting()).startsWith("* OK IMAP4rev1 ");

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
                client.sendRaw(badLine);
                assertThat(client.readLine()).as("expected untagged BAD for '%s'", badLine.trim())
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
                client.sendRaw(tc[1]);
                assertThat(client.lastLine(tc[0])).as("expected tagged BAD for %s", tc[0])
                    .startsWith(tc[0] + " BAD ");
            }

            // Session must remain synchronized after all syntax errors
            assertThat(client.command("c1", "NOOP")).containsExactly("c1 OK NOOP completed.");
        }
    }

    @Test
    public void astringTagAndListMailboxAllowRightBracketAndRejectGluedOrTabArguments() throws Exception {
        greenMail.setUser("foo@localhost", "p]wd");

        try (ImapTestClient client = ImapTestClient.connect(greenMail.getImap())) {
            assertThat(client.readGreeting()).startsWith("* OK ");

            // RFC 3501 §9: ']' (resp-specials) is valid in tag, astring, and list-mailbox
            assertThat(client.command("a]1", "NOOP")).containsExactly("a]1 OK NOOP completed.");

            // Glued quoted/literal arguments without SP must be rejected with tagged BAD
            assertThat(client.lastLine("a2", "LOGIN \"foo@localhost\"p]wd")).startsWith("a2 BAD ");
            client.sendRaw("a3 LOGIN {13+}" + CRLF + "foo@localhostp]wd" + CRLF);
            assertThat(client.lastLine("a3")).startsWith("a3 BAD ");

            // Unquoted astring password with ']' must succeed
            assertThat(client.lastLine("a4", "LOGIN foo@localhost p]wd")).startsWith("a4 OK ");

            // Unquoted mailbox name and LIST pattern with ']' (e.g. [Gmail])
            assertThat(client.lastLine("a5", "CREATE [Gmail]")).startsWith("a5 OK ");
            assertThat(client.lastLine("a6", "CREATE [Gmail].Sent")).startsWith("a6 OK ");
            List<String> listLines = client.command("a7", "LIST \"\" [Gmail].*");
            assertThat(listLines).anyMatch(l -> l.startsWith("* LIST") && l.endsWith("\"[Gmail].Sent\""));
            assertThat(listLines.get(listLines.size() - 1)).startsWith("a7 OK ");

            // TAB inside argument must return tagged BAD without desyncing session
            assertThat(client.lastLine("a8", "SELECT foo\tbar")).startsWith("a8 BAD ");
            assertThat(client.command("a9", "NOOP")).containsExactly("a9 OK NOOP completed.");

            // APPEND with RFC 3501 space-padded single-digit date-time succeeds; invalid date-time returns BAD
            client.sendRaw("a10 APPEND INBOX (\\Seen) \" 7-Feb-1994 21:52:25 -0800\" {5+}" + CRLF + "hello" + CRLF);
            assertThat(client.lastLine("a10")).startsWith("a10 OK ");
            assertThat(client.lastLine("a11", "APPEND INBOX \"31-Feb-2017 12:00:00 +0000\" {5}")).startsWith("a11 BAD ");
            assertThat(client.command("a12", "NOOP")).containsExactly("a12 OK NOOP completed.");
        }
    }

    @Test
    public void wrongStateCommandsReturnTaggedBadWithoutCorruptingSessionState() throws Exception {
        greenMail.setUser("foo@localhost", "pwd");

        try (ImapTestClient client = ImapTestClient.connect(greenMail.getImap())) {
            assertThat(client.readGreeting()).startsWith("* OK ");

            // NON_AUTHENTICATED: authenticated & selected commands must return tagged BAD
            assertThat(client.lastLine("a1", "SELECT INBOX")).startsWith("a1 BAD ");
            assertThat(client.lastLine("a2", "LIST \"\" \"*\"")).startsWith("a2 BAD ");
            assertThat(client.lastLine("a3", "FETCH 1 FLAGS")).startsWith("a3 BAD ");

            // Transition to AUTHENTICATED
            assertThat(client.lastLine("a4", "LOGIN foo@localhost pwd")).startsWith("a4 OK ");

            // AUTHENTICATED: non-auth and selected-only commands must return tagged BAD
            assertThat(client.lastLine("a5", "LOGIN foo@localhost pwd")).startsWith("a5 BAD ");
            assertThat(client.lastLine("a6", "AUTHENTICATE XOAUTH2")).startsWith("a6 BAD ");
            assertThat(client.lastLine("a7", "CHECK")).startsWith("a7 BAD ");
            assertThat(client.lastLine("a8", "CLOSE")).startsWith("a8 BAD ");
            assertThat(client.lastLine("a9", "FETCH 1 FLAGS")).startsWith("a9 BAD ");

            // Transition to SELECTED (confirms auth state was preserved)
            assertThat(client.lastLine("a10", "SELECT INBOX")).startsWith("a10 OK ");

            // SELECTED: non-auth commands must return tagged BAD without deselecting mailbox
            assertThat(client.lastLine("a11", "LOGIN foo@localhost pwd")).startsWith("a11 BAD ");

            // Selected mailbox must still be active
            assertThat(client.lastLine("a12", "CLOSE")).startsWith("a12 OK ");
        }
    }

    @Test
    public void logoutDoesNotExpungeDeletedMessagesAndDetachesSelectedFolder() throws Exception {
        greenMail.setUser("foo@localhost", "pwd");
        GreenMailUtil.sendTextEmail("foo@localhost", "bar@localhost", "Keep me", "Body",
            greenMail.getSmtp().getServerSetup());
        greenMail.waitForIncomingEmail(1);

        try (ImapTestClient client = ImapTestClient.connect(greenMail.getImap())) {
            assertThat(client.readGreeting()).startsWith("* OK ");
            assertThat(client.lastLine("a1", "LOGIN foo@localhost pwd")).startsWith("a1 OK ");
            assertThat(client.lastLine("a2", "SELECT INBOX")).startsWith("a2 OK ");
            assertThat(client.lastLine("a3", "STORE 1 +FLAGS (\\Deleted)")).startsWith("a3 OK ");

            // RFC 3501 §§6.1.3, 6.4.2: LOGOUT sends * BYE then tagged OK and does NOT expunge \Deleted
            List<String> logoutLines = client.command("a4", "LOGOUT");
            assertThat(logoutLines).hasSize(2);
            assertThat(logoutLines.get(0)).startsWith("* BYE ");
            assertThat(logoutLines.get(1)).startsWith("a4 OK ");
            assertThat(client.readLine()).isNull();
        }

        // Verify the \Deleted message is still present on a new session
        try (ImapTestClient client = ImapTestClient.connect(greenMail.getImap())) {
            assertThat(client.readGreeting()).startsWith("* OK ");
            assertThat(client.lastLine("b1", "LOGIN foo@localhost pwd")).startsWith("b1 OK ");
            assertThat(client.command("b2", "SELECT INBOX")).contains("* 1 EXISTS");
        }
    }

    @Test
    public void deletingSelectedMailboxSendsSingleByeWithoutConcurrentModification() throws Exception {
        greenMail.setUser("foo@localhost", "pwd");

        try (ImapTestClient selectedClient = ImapTestClient.connect(greenMail.getImap());
             ImapTestClient otherClient = ImapTestClient.connect(greenMail.getImap())) {
            assertThat(selectedClient.readGreeting()).startsWith("* OK ");
            assertThat(selectedClient.lastLine("a1", "LOGIN foo@localhost pwd")).startsWith("a1 OK ");
            assertThat(selectedClient.lastLine("a2", "CREATE work")).startsWith("a2 OK ");
            assertThat(selectedClient.lastLine("a3", "SELECT work")).startsWith("a3 OK ");

            assertThat(otherClient.readGreeting()).startsWith("* OK ");
            assertThat(otherClient.lastLine("b1", "LOGIN foo@localhost pwd")).startsWith("b1 OK ");
            assertThat(otherClient.lastLine("b2", "DELETE work")).startsWith("b2 OK ");

            assertThat(selectedClient.readLine()).startsWith("* BYE Mailbox work has been deleted");
            assertThat(selectedClient.readLine()).isNull();
        }
    }

    @Test
    public void oversizedUnterminatedErrorLineClosesConnectionWithBye() throws Exception {
        try (ImapTestClient client = ImapTestClient.connect(greenMail.getImap())) {
            assertThat(client.readGreeting()).startsWith("* OK ");

            StringBuilder oversized = new StringBuilder(ImapRequestHandler.MAX_DRAIN_LINE_LENGTH + 128);
            oversized.append("a1 UNKNOWN ");
            for (int i = 0; i < ImapRequestHandler.MAX_DRAIN_LINE_LENGTH + 64; i++) {
                oversized.append('x');
            }
            client.sendRaw(oversized.toString());

            assertThat(client.readLine()).startsWith("a1 BAD ");
            assertThat(client.readLine()).startsWith("* BYE Command line too long");
            assertThat(client.readLine()).isNull();
        }
    }

    @Test
    public void truncatedCommandEofAndSocketTimeoutCloseCleanlyWithBye() throws Exception {
        // 1) Abrupt EOF mid-line must not leak or leave server unhealthy
        for (String truncated : new String[]{"a1", "a1 NOOP", "a1 LOGIN foo"}) {
            try (ImapTestClient client = ImapTestClient.connect(greenMail.getImap())) {
                assertThat(client.readGreeting()).startsWith("* OK ");
                client.sendRaw(truncated);
                client.shutdownOutput();
                client.readAllLines();
            }
        }

        // 2) Autologout timeout between commands sends * BYE and closes (RFC 3501 §§5.4, 7.1.5)
        greenMail.getImap().setClientSocketTimeout(150);
        try (ImapTestClient client = ImapTestClient.connect(greenMail.getImap())) {
            assertThat(client.readGreeting()).startsWith("* OK ");
            assertThat(client.readLine()).startsWith("* BYE Autologout");
            assertThat(client.readLine()).isNull();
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
}
