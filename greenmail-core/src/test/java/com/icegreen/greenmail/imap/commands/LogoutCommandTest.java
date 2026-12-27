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

import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.Socket;
import java.net.SocketException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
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
        try (Socket socket = connect();
             OutputStream out = socket.getOutputStream();
             BufferedReader in = reader(socket)) {
            assertThat(in.readLine()).startsWith("* OK");
            send(out, "a1 LOGOUT" + CRLF);
            assertThat(readAllLines(in)).containsExactly(EXPECTED_BYE, "a1 OK LOGOUT completed.");
        }

        // 2) AUTHENTICATED state (lowercase logout)
        try (Socket socket = connect();
             OutputStream out = socket.getOutputStream();
             BufferedReader in = reader(socket)) {
            assertThat(in.readLine()).startsWith("* OK");
            send(out, "a1 LOGIN foo@localhost pwd" + CRLF);
            assertThat(lastLine(in, "a1")).startsWith("a1 OK ");
            send(out, "a2 logout" + CRLF);
            assertThat(readAllLines(in)).containsExactly(EXPECTED_BYE, "a2 OK LOGOUT completed.");
        }

        // 3) SELECTED read-write state (mixed-case LoGoUt)
        try (Socket socket = connect();
             OutputStream out = socket.getOutputStream();
             BufferedReader in = reader(socket)) {
            assertThat(in.readLine()).startsWith("* OK");
            send(out, "a1 LOGIN foo@localhost pwd" + CRLF);
            assertThat(lastLine(in, "a1")).startsWith("a1 OK ");
            send(out, "a2 SELECT INBOX" + CRLF);
            assertThat(lastLine(in, "a2")).startsWith("a2 OK [READ-WRITE]");
            send(out, "a3 LoGoUt" + CRLF);
            assertThat(readAllLines(in)).containsExactly(EXPECTED_BYE, "a3 OK LOGOUT completed.");
        }

        // 4) SELECTED read-only (EXAMINE) state
        try (Socket socket = connect();
             OutputStream out = socket.getOutputStream();
             BufferedReader in = reader(socket)) {
            assertThat(in.readLine()).startsWith("* OK");
            send(out, "a1 LOGIN foo@localhost pwd" + CRLF);
            assertThat(lastLine(in, "a1")).startsWith("a1 OK ");
            send(out, "a2 EXAMINE INBOX" + CRLF);
            assertThat(lastLine(in, "a2")).startsWith("a2 OK [READ-ONLY]");
            send(out, "a3 LOGOUT" + CRLF);
            assertThat(readAllLines(in)).containsExactly(EXPECTED_BYE, "a3 OK LOGOUT completed.");
        }

        // 5) Bare LF line terminator tolerance
        try (Socket socket = connect();
             OutputStream out = socket.getOutputStream();
             BufferedReader in = reader(socket)) {
            assertThat(in.readLine()).startsWith("* OK");
            send(out, "a1 LOGOUT\n");
            assertThat(readAllLines(in)).containsExactly(EXPECTED_BYE, "a1 OK LOGOUT completed.");
        }
    }

    @Test
    public void logoutRejectsArgumentsMalformedLineEndingsAndUidLogoutWithoutClosingOrChangingState() throws Exception {
        greenMail.setUser("foo@localhost", "pwd");

        try (Socket socket = connect();
             OutputStream out = socket.getOutputStream();
             BufferedReader in = reader(socket)) {
            assertThat(in.readLine()).startsWith("* OK");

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
                send(out, tc[1]);
                List<String> lines = readUntilTag(in, tc[0]);
                assertThat(lines).as("single tagged BAD without BYE or continuation for %s", tc[0]).hasSize(1);
                assertThat(lines.get(0)).startsWith(tc[0] + " BAD ");
            }

            // Still in NON_AUTHENTICATED state and synchronized
            send(out, "c1 LOGIN foo@localhost pwd" + CRLF);
            assertThat(lastLine(in, "c1")).startsWith("c1 OK ");

            // AUTHENTICATED: malformed LOGOUT preserves AUTHENTICATED state
            send(out, "c2 LOGOUT unexpected" + CRLF);
            assertThat(readUntilTag(in, "c2")).hasSize(1).first().asString().startsWith("c2 BAD ");

            send(out, "c3 SELECT INBOX" + CRLF);
            assertThat(lastLine(in, "c3")).startsWith("c3 OK [READ-WRITE]");

            // SELECTED: malformed LOGOUT and UID LOGOUT preserve SELECTED state (RFC 3501 §6.4.8)
            send(out, "c4 LOGOUT unexpected" + CRLF);
            assertThat(readUntilTag(in, "c4")).hasSize(1).first().asString().startsWith("c4 BAD ");
            send(out, "c5 UID LOGOUT" + CRLF);
            assertThat(readUntilTag(in, "c5")).hasSize(1).first().asString().startsWith("c5 BAD ");

            // Selected mailbox is still active (CLOSE succeeds)
            send(out, "c6 CLOSE" + CRLF);
            assertThat(lastLine(in, "c6")).startsWith("c6 OK ");

            // Valid LOGOUT now closes cleanly
            send(out, "c7 LOGOUT" + CRLF);
            assertThat(readAllLines(in)).containsExactly(EXPECTED_BYE, "c7 OK LOGOUT completed.");
        }
    }

    @Test
    public void logoutPreservesDeletedAndRecentFlagsWithoutEmittingUnsolicitedUpdates() throws Exception {
        greenMail.setUser("foo@localhost", "pwd");
        GreenMailUtil.sendTextEmail("foo@localhost", "bar@localhost", "msg1", "body1",
            greenMail.getSmtp().getServerSetup());
        assertThat(greenMail.waitForIncomingEmail(5000, 1)).isTrue();

        // Session 1 selects INBOX, marks msg1 \Deleted, and logs out after msg2 arrives
        try (Socket socket = connect();
             OutputStream out = socket.getOutputStream();
             BufferedReader in = reader(socket)) {
            assertThat(in.readLine()).startsWith("* OK");
            send(out, "a1 LOGIN foo@localhost pwd" + CRLF);
            assertThat(lastLine(in, "a1")).startsWith("a1 OK ");
            send(out, "a2 SELECT INBOX" + CRLF);
            assertThat(readUntilTag(in, "a2")).contains("* 1 EXISTS", "* 1 RECENT");
            send(out, "a3 STORE 1 +FLAGS (\\Deleted)" + CRLF);
            assertThat(lastLine(in, "a3")).startsWith("a3 OK ");

            // Deliver msg2 while selected; session 1 has NOT been notified of msg2 yet
            GreenMailUtil.sendTextEmail("foo@localhost", "bar@localhost", "msg2", "body2",
                greenMail.getSmtp().getServerSetup());
            assertThat(greenMail.waitForIncomingEmail(5000, 2)).isTrue();

            // LOGOUT must NOT expunge msg1, must NOT clear msg2's \Recent, and emits only * BYE + tagged OK
            send(out, "a4 LOGOUT" + CRLF);
            assertThat(readAllLines(in)).containsExactly(EXPECTED_BYE, "a4 OK LOGOUT completed.");
        }

        // Session 2 examines INBOX, receives msg3, then logs out without clearing \Recent
        try (Socket socket = connect();
             OutputStream out = socket.getOutputStream();
             BufferedReader in = reader(socket)) {
            assertThat(in.readLine()).startsWith("* OK");
            send(out, "b1 LOGIN foo@localhost pwd" + CRLF);
            assertThat(lastLine(in, "b1")).startsWith("b1 OK ");
            send(out, "b2 EXAMINE INBOX" + CRLF);
            List<String> examine = readUntilTag(in, "b2");
            assertThat(examine).contains("* 2 EXISTS", "* 1 RECENT");
            assertThat(examine.get(examine.size() - 1)).startsWith("b2 OK [READ-ONLY]");

            GreenMailUtil.sendTextEmail("foo@localhost", "bar@localhost", "msg3", "body3",
                greenMail.getSmtp().getServerSetup());
            assertThat(greenMail.waitForIncomingEmail(5000, 3)).isTrue();

            send(out, "b3 LOGOUT" + CRLF);
            assertThat(readAllLines(in)).containsExactly(EXPECTED_BYE, "b3 OK LOGOUT completed.");
        }

        // Session 3 selects INBOX: msg1 still exists with \Deleted, and msg2 + msg3 are still \Recent
        try (Socket socket = connect();
             OutputStream out = socket.getOutputStream();
             BufferedReader in = reader(socket)) {
            assertThat(in.readLine()).startsWith("* OK");
            send(out, "c1 LOGIN foo@localhost pwd" + CRLF);
            assertThat(lastLine(in, "c1")).startsWith("c1 OK ");
            send(out, "c2 SELECT INBOX" + CRLF);
            List<String> select = readUntilTag(in, "c2");
            assertThat(select).contains("* 3 EXISTS", "* 2 RECENT");

            send(out, "c3 FETCH 1 (FLAGS)" + CRLF);
            List<String> fetch = readUntilTag(in, "c3");
            assertThat(fetch).anyMatch(line -> line.startsWith("* 1 FETCH (") && line.contains("\\Deleted"));

            send(out, "c4 LOGOUT" + CRLF);
            assertThat(readAllLines(in)).containsExactly(EXPECTED_BYE, "c4 OK LOGOUT completed.");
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
        try (Socket socket = connect();
             OutputStream wireOut = socket.getOutputStream();
             BufferedReader in = reader(socket)) {
            assertThat(in.readLine()).startsWith("* OK");
            send(wireOut, "a1 LOGOUT" + CRLF + "a2 NOOP" + CRLF);
            List<String> lines = readAllLinesAllowingReset(in);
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
                try (Socket s1 = connect();
                     OutputStream out1 = s1.getOutputStream();
                     BufferedReader in1 = reader(s1);
                     Socket s2 = connect();
                     OutputStream out2 = s2.getOutputStream();
                     BufferedReader in2 = reader(s2)) {
                    assertThat(in1.readLine()).startsWith("* OK");
                    assertThat(in2.readLine()).startsWith("* OK");

                    send(out1, "a1 LOGIN foo@localhost pwd" + CRLF);
                    assertThat(lastLine(in1, "a1")).startsWith("a1 OK ");
                    send(out1, "a2 CREATE " + folderName + CRLF);
                    assertThat(lastLine(in1, "a2")).startsWith("a2 OK ");
                    send(out1, "a3 SELECT " + folderName + CRLF);
                    assertThat(lastLine(in1, "a3")).startsWith("a3 OK ");

                    send(out2, "b1 LOGIN foo@localhost pwd" + CRLF);
                    assertThat(lastLine(in2, "b1")).startsWith("b1 OK ");

                    CountDownLatch start = new CountDownLatch(1);
                    Future<List<String>> logoutFuture = executor.submit(() -> {
                        start.await();
                        send(out1, "a4 LOGOUT" + CRLF);
                        return readAllLinesAllowingReset(in1);
                    });
                    Future<String> deleteFuture = executor.submit(() -> {
                        start.await();
                        send(out2, "b2 DELETE " + folderName + CRLF);
                        return lastLine(in2, "b2");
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

    private Socket connect() throws IOException {
        Socket socket = new Socket(greenMail.getImap().getBindTo(), greenMail.getImap().getPort());
        socket.setSoTimeout(5000);
        return socket;
    }

    private static BufferedReader reader(Socket socket) throws IOException {
        return new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.US_ASCII));
    }

    private static void send(OutputStream out, String data) throws IOException {
        out.write(data.getBytes(StandardCharsets.US_ASCII));
        out.flush();
    }

    private static List<String> readAllLines(BufferedReader in) throws IOException {
        List<String> lines = new ArrayList<>();
        String line;
        while ((line = in.readLine()) != null) {
            lines.add(line);
        }
        return lines;
    }

    private static List<String> readAllLinesAllowingReset(BufferedReader in) throws IOException {
        List<String> lines = new ArrayList<>();
        try {
            String line;
            while ((line = in.readLine()) != null) {
                lines.add(line);
            }
        } catch (SocketException ignored) {
            // Peer closed socket while unread pipelined/in-flight bytes remained in receive buffer
        }
        return lines;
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

    private static String lastLine(BufferedReader in, String tag) throws IOException {
        List<String> lines = readUntilTag(in, tag);
        assertThat(lines).isNotEmpty();
        return lines.get(lines.size() - 1);
    }
}
