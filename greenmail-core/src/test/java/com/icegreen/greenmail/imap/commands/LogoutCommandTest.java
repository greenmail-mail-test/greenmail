package com.icegreen.greenmail.imap.commands;

import com.icegreen.greenmail.imap.ImapHandler;
import com.icegreen.greenmail.imap.ImapHostManager;
import com.icegreen.greenmail.imap.ImapHostManagerImpl;
import com.icegreen.greenmail.imap.ImapRequestHandler;
import com.icegreen.greenmail.imap.ImapRequestLineReader;
import com.icegreen.greenmail.imap.ImapResponse;
import com.icegreen.greenmail.imap.ImapSessionImpl;
import com.icegreen.greenmail.imap.ImapSessionState;
import com.icegreen.greenmail.junit.GreenMailRule;
import com.icegreen.greenmail.store.InMemoryStore;
import com.icegreen.greenmail.store.MailFolder;
import com.icegreen.greenmail.test.ImapTestClient;
import com.icegreen.greenmail.user.GreenMailUser;
import com.icegreen.greenmail.user.UserManager;
import com.icegreen.greenmail.util.GreenMailUtil;
import com.icegreen.greenmail.util.ServerSetupTest;
import jakarta.mail.Flags;
import jakarta.mail.Folder;
import org.eclipse.angus.mail.imap.IMAPFolder;
import org.eclipse.angus.mail.imap.IMAPStore;
import org.junit.Rule;
import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Protocol tests for IMAP LOGOUT command (RFC 3501 §§3.4, 6.1.3, 6.4.2, 7.1.5, 9).
 */
public class LogoutCommandTest {
    private static final String CRLF = "\r\n";
    private static final String EXPECTED_BYE = "* BYE IMAP4rev1 Server logging out";

    @Rule
    public final GreenMailRule greenMail = new GreenMailRule(ServerSetupTest.SMTP_IMAP);

    @Test
    public void logoutSucceedsAcrossAllValidStatesAndClosesConnection() throws Exception {
        greenMail.setUser("foo@localhost", "pwd");

        // 1) NON_AUTHENTICATED state (uppercase LOGOUT)
        try (ImapTestClient client = ImapTestClient.connect(greenMail.getImap())) {
            assertThat(client.readGreeting()).startsWith("* OK");
            client.sendLine("a1 LOGOUT");
            assertThat(client.readAllLines()).containsExactly(EXPECTED_BYE, "a1 OK LOGOUT completed.");
        }

        // 2) AUTHENTICATED state (lowercase logout)
        try (ImapTestClient client = ImapTestClient.connect(greenMail.getImap())) {
            assertThat(client.readGreeting()).startsWith("* OK");
            assertThat(client.lastLine("a1", "LOGIN foo@localhost pwd")).startsWith("a1 OK ");
            client.sendLine("a2 logout");
            assertThat(client.readAllLines()).containsExactly(EXPECTED_BYE, "a2 OK LOGOUT completed.");
        }

        // 3) SELECTED read-write state (mixed-case LoGoUt)
        try (ImapTestClient client = ImapTestClient.connect(greenMail.getImap())) {
            assertThat(client.readGreeting()).startsWith("* OK");
            assertThat(client.lastLine("a1", "LOGIN foo@localhost pwd")).startsWith("a1 OK ");
            assertThat(client.lastLine("a2", "SELECT INBOX")).startsWith("a2 OK [READ-WRITE]");
            client.sendLine("a3 LoGoUt");
            assertThat(client.readAllLines()).containsExactly(EXPECTED_BYE, "a3 OK LOGOUT completed.");
        }

        // 4) SELECTED read-only (EXAMINE) state
        try (ImapTestClient client = ImapTestClient.connect(greenMail.getImap())) {
            assertThat(client.readGreeting()).startsWith("* OK");
            assertThat(client.lastLine("a1", "LOGIN foo@localhost pwd")).startsWith("a1 OK ");
            assertThat(client.lastLine("a2", "EXAMINE INBOX")).startsWith("a2 OK [READ-ONLY]");
            client.sendLine("a3 LOGOUT");
            assertThat(client.readAllLines()).containsExactly(EXPECTED_BYE, "a3 OK LOGOUT completed.");
        }

        // 5) Bare LF line terminator tolerance
        try (ImapTestClient client = ImapTestClient.connect(greenMail.getImap())) {
            assertThat(client.readGreeting()).startsWith("* OK");
            client.sendRaw("a1 LOGOUT\n");
            assertThat(client.readAllLines()).containsExactly(EXPECTED_BYE, "a1 OK LOGOUT completed.");
        }
    }

    @Test
    public void logoutRejectsArgumentsMalformedLineEndingsAndUidLogoutWithoutClosingOrChangingState() throws Exception {
        greenMail.setUser("foo@localhost", "pwd");

        try (ImapTestClient client = ImapTestClient.connect(greenMail.getImap())) {
            assertThat(client.readGreeting()).startsWith("* OK");

            // NON_AUTHENTICATED: invalid LOGOUT requests return tagged BAD without * BYE or closing
            String[][] badRequests = {
                {"b1", "b1 LOGOUT extra" + CRLF},
                {"b2", "b2 LOGOUT 1 2" + CRLF},
                {"b3", "b3 LOGOUT " + CRLF},
                {"b4", "b4 LOGOUT\t" + CRLF},
                {"b5", "b5 LOGOUT\rextra\n"},
                // Literal argument must fail immediately without "+ OK" continuation or * BYE
                {"b6", "b6 LOGOUT {5}" + CRLF}
            };
            for (String[] tc : badRequests) {
                client.sendRaw(tc[1]);
                List<String> lines = client.readUntilTag(tc[0]);
                assertThat(lines).as("single tagged BAD without BYE or continuation for %s", tc[0]).hasSize(1);
                assertThat(lines.get(0)).startsWith(tc[0] + " BAD ");
            }

            // Still in NON_AUTHENTICATED state and synchronized
            assertThat(client.lastLine("c1", "LOGIN foo@localhost pwd")).startsWith("c1 OK ");

            // AUTHENTICATED: malformed LOGOUT preserves AUTHENTICATED state
            assertThat(client.command("c2", "LOGOUT unexpected")).hasSize(1).first().asString().startsWith("c2 BAD ");

            assertThat(client.lastLine("c3", "SELECT INBOX")).startsWith("c3 OK [READ-WRITE]");

            // SELECTED: malformed LOGOUT and UID LOGOUT preserve SELECTED state (RFC 3501 §6.4.8)
            assertThat(client.command("c4", "LOGOUT unexpected")).hasSize(1).first().asString().startsWith("c4 BAD ");
            assertThat(client.command("c5", "UID LOGOUT")).hasSize(1).first().asString().startsWith("c5 BAD ");

            // Selected mailbox is still active (CLOSE succeeds)
            assertThat(client.lastLine("c6", "CLOSE")).startsWith("c6 OK ");

            // Valid LOGOUT now closes cleanly
            client.sendLine("c7 LOGOUT");
            assertThat(client.readAllLines()).containsExactly(EXPECTED_BYE, "c7 OK LOGOUT completed.");
        }
    }

    @Test
    public void logoutPreservesDeletedAndRecentFlagsWithoutEmittingUnsolicitedUpdates() throws Exception {
        greenMail.setUser("foo@localhost", "pwd");
        GreenMailUtil.sendTextEmail("foo@localhost", "bar@localhost", "msg1", "body1",
            greenMail.getSmtp().getServerSetup());
        assertThat(greenMail.waitForIncomingEmail(5000, 1)).isTrue();

        // Session 1 selects INBOX, marks msg1 \Deleted, and logs out after msg2 arrives
        try (ImapTestClient client = ImapTestClient.connect(greenMail.getImap())) {
            assertThat(client.readGreeting()).startsWith("* OK");
            assertThat(client.lastLine("a1", "LOGIN foo@localhost pwd")).startsWith("a1 OK ");
            assertThat(client.command("a2", "SELECT INBOX")).contains("* 1 EXISTS", "* 1 RECENT");
            assertThat(client.lastLine("a3", "STORE 1 +FLAGS (\\Deleted)")).startsWith("a3 OK ");

            // Deliver msg2 while selected; session 1 has NOT been notified of msg2 yet
            GreenMailUtil.sendTextEmail("foo@localhost", "bar@localhost", "msg2", "body2",
                greenMail.getSmtp().getServerSetup());
            assertThat(greenMail.waitForIncomingEmail(5000, 2)).isTrue();

            // LOGOUT must NOT expunge msg1, must NOT clear msg2's \Recent, and emits only * BYE + tagged OK
            client.sendLine("a4 LOGOUT");
            assertThat(client.readAllLines()).containsExactly(EXPECTED_BYE, "a4 OK LOGOUT completed.");
        }

        // Session 2 examines INBOX, receives msg3, then logs out without clearing \Recent
        try (ImapTestClient client = ImapTestClient.connect(greenMail.getImap())) {
            assertThat(client.readGreeting()).startsWith("* OK");
            assertThat(client.lastLine("b1", "LOGIN foo@localhost pwd")).startsWith("b1 OK ");
            List<String> examine = client.command("b2", "EXAMINE INBOX");
            assertThat(examine).contains("* 2 EXISTS", "* 1 RECENT");
            assertThat(examine.get(examine.size() - 1)).startsWith("b2 OK [READ-ONLY]");

            GreenMailUtil.sendTextEmail("foo@localhost", "bar@localhost", "msg3", "body3",
                greenMail.getSmtp().getServerSetup());
            assertThat(greenMail.waitForIncomingEmail(5000, 3)).isTrue();

            client.sendLine("b3 LOGOUT");
            assertThat(client.readAllLines()).containsExactly(EXPECTED_BYE, "b3 OK LOGOUT completed.");
        }

        // Session 3 selects INBOX: msg1 still exists with \Deleted, and msg2 + msg3 are still \Recent
        try (ImapTestClient client = ImapTestClient.connect(greenMail.getImap())) {
            assertThat(client.readGreeting()).startsWith("* OK");
            assertThat(client.lastLine("c1", "LOGIN foo@localhost pwd")).startsWith("c1 OK ");
            List<String> select = client.command("c2", "SELECT INBOX");
            assertThat(select).contains("* 3 EXISTS", "* 2 RECENT");

            List<String> fetch = client.command("c3", "FETCH 1 (FLAGS)");
            assertThat(fetch).anyMatch(line -> line.startsWith("* 1 FETCH (") && line.contains("\\Deleted"));

            client.sendLine("c4 LOGOUT");
            assertThat(client.readAllLines()).containsExactly(EXPECTED_BYE, "c4 OK LOGOUT completed.");
        }
    }

    @Test
    public void logoutStopsProcessingPipelinedCommandsAndRejectsSubsequentCommandsInLogoutState() throws Exception {
        // 1) Unit-level verification of pipelined input after LOGOUT
        ImapRequestHandler requestHandler = new ImapRequestHandler();
        ImapSessionImpl session = new ImapSessionImpl(null, null, null, "127.0.0.1");
        ByteArrayInputStream pipelined = new ByteArrayInputStream(
            ("a1 LOGOUT" + CRLF + "a2 NOOP" + CRLF).getBytes(StandardCharsets.US_ASCII));
        ByteArrayOutputStream out = new ByteArrayOutputStream();

        boolean keepOpen = requestHandler.handleRequest(pipelined, out, session);
        assertThat(keepOpen).isFalse();
        assertThat(session.getState()).isEqualTo(ImapSessionState.LOGOUT);
        assertThat(out.toString(StandardCharsets.US_ASCII))
            .isEqualTo(EXPECTED_BYE + CRLF + "a1 OK LOGOUT completed." + CRLF);

        // If invoked again while already in LOGOUT state, LOGOUT itself is rejected as invalid in state
        ByteArrayOutputStream secondOut = new ByteArrayOutputStream();
        requestHandler.handleRequest(
            new ByteArrayInputStream(("a3 LOGOUT" + CRLF).getBytes(StandardCharsets.US_ASCII)),
            secondOut,
            session);
        assertThat(secondOut.toString(StandardCharsets.US_ASCII))
            .isEqualTo("a3 BAD Command LOGOUT not valid in this state" + CRLF);

        // 2) Wire-level verification: pipelined NOOP after LOGOUT produces no response for a2
        try (ImapTestClient client = ImapTestClient.connect(greenMail.getImap())) {
            assertThat(client.readGreeting()).startsWith("* OK");
            client.sendRaw("a1 LOGOUT" + CRLF + "a2 NOOP" + CRLF);
            List<String> lines = client.readAllLinesAllowingReset();
            assertThat(lines).containsExactly(EXPECTED_BYE, "a1 OK LOGOUT completed.");
        }
    }

    @Test
    public void logoutCoordinatesWithForceConnectionCloseWithoutDuplicateBye() throws Exception {
        ImapHostManager host = new ImapHostManagerImpl(new InMemoryStore());
        UserManager users = new UserManager(host);
        GreenMailUser user = users.createUser("foo@localhost", "foo@localhost", "pwd");
        MailFolder inbox = host.getInbox(user);

        // Case 1: LOGOUT runs first; subsequent forceConnectionClose does not emit a second * BYE
        AtomicInteger forceCloseInvocations = new AtomicInteger();
        ImapHandler handler1 = new ImapHandler(users, host, new Socket(), ServerSetupTest.IMAP) {
            @Override
            public void forceConnectionClose(String message) {
                forceCloseInvocations.incrementAndGet();
                super.forceConnectionClose(message);
            }
        };
        ImapSessionImpl session1 = new ImapSessionImpl(host, users, handler1, "127.0.0.1");
        session1.setAuthenticated(user);
        session1.setSelected(inbox, false);

        ByteArrayOutputStream out1 = new ByteArrayOutputStream();
        ImapResponse response1 = new ImapResponse(out1);
        response1.setTag("a1");
        new LogoutCommand().process(
            new ImapRequestLineReader(new ByteArrayInputStream(CRLF.getBytes(StandardCharsets.US_ASCII)), out1),
            response1,
            session1);

        assertThat(session1.getState()).isEqualTo(ImapSessionState.LOGOUT);
        assertThat(session1.getUser()).isNull();
        assertThat(session1.getSelected()).isNull();
        assertThat(handler1.isQuitting()).isTrue();
        assertThat(out1.toString(StandardCharsets.US_ASCII))
            .isEqualTo(EXPECTED_BYE + CRLF + "a1 OK LOGOUT completed." + CRLF);

        // Listener was detached on LOGOUT so signaling deletion must not trigger forceConnectionClose
        inbox.signalDeletion();
        assertThat(forceCloseInvocations.get()).isZero();

        // Case 2: forceConnectionClose already ran; LOGOUT must not emit a duplicate * BYE or OK
        ImapHandler handler2 = new ImapHandler(users, host, new Socket(), ServerSetupTest.IMAP);
        ImapSessionImpl session2 = new ImapSessionImpl(host, users, handler2, "127.0.0.1");
        handler2.forceConnectionClose("Mailbox work has been deleted");

        ByteArrayOutputStream out2 = new ByteArrayOutputStream();
        ImapResponse response2 = new ImapResponse(out2);
        response2.setTag("a2");
        new LogoutCommand().process(
            new ImapRequestLineReader(new ByteArrayInputStream(CRLF.getBytes(StandardCharsets.US_ASCII)), out2),
            response2,
            session2);

        assertThat(session2.getState()).isEqualTo(ImapSessionState.LOGOUT);
        assertThat(out2.toString(StandardCharsets.US_ASCII)).isEmpty();

        // Case 3: forceConnectionClose already ran via closeConnection(byeMessage);
        // ImapRequestHandler must stop without emitting a spurious tagged BAD after * BYE
        ImapHandler handler3 = new ImapHandler(users, host, new Socket(), ServerSetupTest.IMAP);
        ImapSessionImpl session3 = new ImapSessionImpl(host, users, handler3, "127.0.0.1");
        session3.setAuthenticated(user);
        session3.setSelected(inbox, false);
        session3.closeConnection("Mailbox work has been deleted");

        ByteArrayOutputStream out3 = new ByteArrayOutputStream();
        boolean keepOpen = new ImapRequestHandler().handleRequest(
            new ByteArrayInputStream(("a3 LOGOUT" + CRLF).getBytes(StandardCharsets.US_ASCII)),
            out3,
            session3);

        assertThat(keepOpen).isFalse();
        assertThat(session3.getState()).isEqualTo(ImapSessionState.LOGOUT);
        assertThat(out3.toString(StandardCharsets.US_ASCII)).isEmpty();
    }

    @Test
    public void concurrentLogoutAndMailboxDeletionNeverEmitsDuplicateByeOrByeAfterOk() throws Exception {
        greenMail.setUser("foo@localhost", "pwd");
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            for (int i = 0; i < 15; i++) {
                String folderName = "race" + i;
                try (ImapTestClient client1 = ImapTestClient.connect(greenMail.getImap());
                     ImapTestClient client2 = ImapTestClient.connect(greenMail.getImap())) {
                    assertThat(client1.readGreeting()).startsWith("* OK");
                    assertThat(client2.readGreeting()).startsWith("* OK");

                    assertThat(client1.lastLine("a1", "LOGIN foo@localhost pwd")).startsWith("a1 OK ");
                    assertThat(client1.lastLine("a2", "CREATE " + folderName)).startsWith("a2 OK ");
                    assertThat(client1.lastLine("a3", "SELECT " + folderName)).startsWith("a3 OK ");

                    assertThat(client2.lastLine("b1", "LOGIN foo@localhost pwd")).startsWith("b1 OK ");

                    CountDownLatch start = new CountDownLatch(1);
                    Future<List<String>> logoutFuture = executor.submit(() -> {
                        start.await();
                        client1.sendLine("a4 LOGOUT");
                        return client1.readAllLinesAllowingReset();
                    });
                    Future<String> deleteFuture = executor.submit(() -> {
                        start.await();
                        return client2.lastLine("b2", "DELETE " + folderName);
                    });

                    start.countDown();
                    List<String> logoutLines = logoutFuture.get(5, TimeUnit.SECONDS);
                    String deleteResult = deleteFuture.get(5, TimeUnit.SECONDS);
                    assertThat(deleteResult).startsWith("b2 OK ");

                    // Either LOGOUT won (* BYE logging out + a4 OK) OR DELETE won (* BYE deleted),
                    // never two * BYE lines and never * BYE after a4 OK.
                    long byeCount = logoutLines.stream().filter(line -> line.startsWith("* BYE ")).count();
                    assertThat(byeCount).as("iteration %d lines: %s", i, logoutLines).isLessThanOrEqualTo(1);
                    if (logoutLines.contains("a4 OK LOGOUT completed.")) {
                        assertThat(logoutLines).containsExactly(EXPECTED_BYE, "a4 OK LOGOUT completed.");
                    } else if (!logoutLines.isEmpty()) {
                        assertThat(logoutLines).containsExactly("* BYE Mailbox " + folderName + " has been deleted");
                    }
                }
            }
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    public void jakartaMailStoreCloseLogsOutWithoutExpungingDeletedMessages() throws Exception {
        greenMail.setUser("foo@localhost", "pwd");
        GreenMailUtil.sendTextEmail("foo@localhost", "bar@localhost", "keep", "body",
            greenMail.getSmtp().getServerSetup());
        assertThat(greenMail.waitForIncomingEmail(5000, 1)).isTrue();

        try (IMAPStore store = greenMail.getImap().createStore()) {
            store.connect("foo@localhost", "pwd");
            IMAPFolder inbox = (IMAPFolder) store.getFolder("INBOX");
            inbox.open(Folder.READ_WRITE);
            inbox.getMessage(1).setFlag(Flags.Flag.DELETED, true);
            // Close the store directly (issues LOGOUT without expunging)
        }

        try (IMAPStore store = greenMail.getImap().createStore()) {
            store.connect("foo@localhost", "pwd");
            IMAPFolder inbox = (IMAPFolder) store.getFolder("INBOX");
            inbox.open(Folder.READ_ONLY);
            assertThat(inbox.getMessageCount()).isEqualTo(1);
            assertThat(inbox.getMessage(1).isSet(Flags.Flag.DELETED)).isTrue();
            inbox.close(false);
        }
    }

    @Test
    public void logoutValidForStatesAndHandlesNullSessionDependencies() {
        LogoutCommand logout = new LogoutCommand();
        assertThat(logout.validForState(ImapSessionState.NON_AUTHENTICATED)).isTrue();
        assertThat(logout.validForState(ImapSessionState.AUTHENTICATED)).isTrue();
        assertThat(logout.validForState(ImapSessionState.SELECTED)).isTrue();
        assertThat(logout.validForState(ImapSessionState.LOGOUT)).isFalse();

        ImapSessionImpl session = new ImapSessionImpl(null, null, null, "127.0.0.1");
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ImapRequestLineReader request = new ImapRequestLineReader(
            new ByteArrayInputStream(CRLF.getBytes(StandardCharsets.US_ASCII)), out);
        ImapResponse response = new ImapResponse(out);
        response.setTag("a1");

        logout.process(request, response, session);

        assertThat(session.getState()).isEqualTo(ImapSessionState.LOGOUT);
        assertThat(out.toString(StandardCharsets.US_ASCII))
            .isEqualTo(EXPECTED_BYE + CRLF + "a1 OK LOGOUT completed." + CRLF);
    }
}
