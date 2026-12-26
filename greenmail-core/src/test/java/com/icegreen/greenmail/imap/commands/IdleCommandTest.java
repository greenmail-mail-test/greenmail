package com.icegreen.greenmail.imap.commands;

import com.icegreen.greenmail.junit.GreenMailRule;
import com.icegreen.greenmail.util.GreenMailUtil;
import com.icegreen.greenmail.util.ServerSetupTest;
import org.junit.Rule;
import org.junit.Test;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Protocol tests for IMAP IDLE command (RFC 2177).
 */
public class IdleCommandTest {
    private static final String CRLF = "\r\n";

    @Rule
    public final GreenMailRule greenMail = new GreenMailRule(ServerSetupTest.SMTP_IMAP);

    @Test
    public void capabilityAdvertisesIdle() throws Exception {
        try (Socket socket = connect();
             OutputStream out = socket.getOutputStream();
             BufferedReader in = reader(socket)) {
            assertThat(in.readLine()).startsWith("* OK");

            send(out, "a1 CAPABILITY" + CRLF);
            List<String> lines = readUntilTag(in, "a1");
            assertThat(lines).anyMatch(line -> line.startsWith("* CAPABILITY ") && line.contains(" IDLE"));
            assertThat(lines.get(lines.size() - 1)).startsWith("a1 OK");
        }
    }

    @Test
    public void idleAcceptedInAuthenticatedStateBeforeSelectAndAfterClose() throws Exception {
        greenMail.setUser("foo@localhost", "pwd");

        try (Socket socket = connect();
             OutputStream out = socket.getOutputStream();
             BufferedReader in = reader(socket)) {
            assertThat(in.readLine()).startsWith("* OK");

            // IDLE is not valid before authentication (RFC 3501 §7.1.3 -> tagged BAD)
            send(out, "a0 IDLE" + CRLF);
            assertThat(lastLine(in, "a0")).startsWith("a0 BAD");

            // Authenticate -> AUTHENTICATED state
            send(out, "a1 LOGIN foo@localhost pwd" + CRLF);
            assertThat(lastLine(in, "a1")).startsWith("a1 OK");

            // IDLE must be accepted in AUTHENTICATED state (RFC 2177 §4 command_auth)
            send(out, "a2 IDLE" + CRLF);
            assertThat(in.readLine()).isEqualTo("+ idling");
            send(out, "DONE" + CRLF);
            assertThat(readUntilTag(in, "a2")).containsExactly("a2 OK IDLE completed.");

            // Session remains usable after IDLE in AUTHENTICATED state
            send(out, "a3 NOOP" + CRLF);
            assertThat(readUntilTag(in, "a3")).containsExactly("a3 OK NOOP completed.");

            // Select and then CLOSE back to AUTHENTICATED state
            send(out, "a4 SELECT INBOX" + CRLF);
            assertThat(lastLine(in, "a4")).startsWith("a4 OK");
            send(out, "a5 CLOSE" + CRLF);
            assertThat(lastLine(in, "a5")).startsWith("a5 OK");

            // IDLE remains accepted after returning to AUTHENTICATED state
            send(out, "a6 IDLE" + CRLF);
            assertThat(in.readLine()).isEqualTo("+ idling");
            send(out, "DONE" + CRLF);
            assertThat(readUntilTag(in, "a6")).containsExactly("a6 OK IDLE completed.");

            send(out, "a7 LOGOUT" + CRLF);
            assertThat(lastLine(in, "a7")).startsWith("a7 OK");
        }
    }

    @Test
    public void idleRejectsUnexpectedArgumentsWithTaggedBad() throws Exception {
        greenMail.setUser("foo@localhost", "pwd");

        try (Socket socket = connect();
             OutputStream out = socket.getOutputStream();
             BufferedReader in = reader(socket)) {
            assertThat(in.readLine()).startsWith("* OK");

            send(out, "a1 LOGIN foo@localhost pwd" + CRLF);
            assertThat(lastLine(in, "a1")).startsWith("a1 OK");

            send(out, "a2 IDLE unexpected" + CRLF);
            assertThat(lastLine(in, "a2")).startsWith("a2 BAD");

            send(out, "a3 NOOP" + CRLF);
            assertThat(readUntilTag(in, "a3")).containsExactly("a3 OK NOOP completed.");
        }
    }

    @Test
    public void idleAcceptsCaseInsensitiveDone() throws Exception {
        greenMail.setUser("foo@localhost", "pwd");

        try (Socket socket = connect();
             OutputStream out = socket.getOutputStream();
             BufferedReader in = reader(socket)) {
            assertThat(in.readLine()).startsWith("* OK");
            send(out, "a1 LOGIN foo@localhost pwd" + CRLF);
            assertThat(lastLine(in, "a1")).startsWith("a1 OK");

            send(out, "a2 IDLE" + CRLF);
            assertThat(in.readLine()).isEqualTo("+ idling");
            send(out, "done" + CRLF);
            assertThat(readUntilTag(in, "a2")).containsExactly("a2 OK IDLE completed.");

            send(out, "a3 idle" + CRLF);
            assertThat(in.readLine()).isEqualTo("+ idling");
            send(out, "DoNe" + CRLF);
            assertThat(readUntilTag(in, "a3")).containsExactly("a3 OK IDLE completed.");

            send(out, "a4 NOOP" + CRLF);
            assertThat(readUntilTag(in, "a4")).containsExactly("a4 OK NOOP completed.");
        }
    }

    @Test
    public void idleRejectsInvalidContinuationLinesWithTaggedBadAndRecovers() throws Exception {
        greenMail.setUser("foo@localhost", "pwd");
        String overlong = "D".repeat(IdleCommand.MAX_DONE_LINE_LENGTH + 50);
        String[] invalidContinuations = {
            "FOOBAR" + CRLF,
            CRLF,
            "DONE extra" + CRLF,
            "DONE " + CRLF,
            "x1 NOOP" + CRLF,
            "DONE\rX\n",
            overlong + CRLF
        };

        try (Socket socket = connect();
             OutputStream out = socket.getOutputStream();
             BufferedReader in = reader(socket)) {
            assertThat(in.readLine()).startsWith("* OK");
            send(out, "a0 LOGIN foo@localhost pwd" + CRLF);
            assertThat(lastLine(in, "a0")).startsWith("a0 OK");

            int tagIndex = 1;
            for (String badLine : invalidContinuations) {
                String idleTag = "i" + tagIndex;
                String noopTag = "n" + tagIndex;
                tagIndex++;

                send(out, idleTag + " IDLE" + CRLF);
                assertThat(in.readLine()).isEqualTo("+ idling");
                send(out, badLine);
                assertThat(lastLine(in, idleTag)).startsWith(idleTag + " BAD");

                // Session must stay synchronized after invalid continuation
                send(out, noopTag + " NOOP" + CRLF);
                assertThat(readUntilTag(in, noopTag)).containsExactly(noopTag + " OK NOOP completed.");
            }
        }
    }

    @Test
    public void idleWaitsForCompleteDoneLineBeforeSendingOk() throws Exception {
        greenMail.setUser("foo@localhost", "pwd");

        try (Socket socket = connect();
             OutputStream out = socket.getOutputStream();
             BufferedReader in = reader(socket)) {
            assertThat(in.readLine()).startsWith("* OK");
            send(out, "a1 LOGIN foo@localhost pwd" + CRLF);
            assertThat(lastLine(in, "a1")).startsWith("a1 OK");

            send(out, "a2 IDLE" + CRLF);
            assertThat(in.readLine()).isEqualTo("+ idling");

            // Send only the first byte of DONE and verify server does not reply prematurely
            send(out, "D");
            socket.setSoTimeout(200);
            assertThatThrownBy(in::readLine).isInstanceOf(SocketTimeoutException.class);

            // Finish sending DONE CRLF and verify clean completion
            socket.setSoTimeout(5000);
            send(out, "ONE" + CRLF);
            assertThat(readUntilTag(in, "a2")).containsExactly("a2 OK IDLE completed.");

            send(out, "a3 NOOP" + CRLF);
            assertThat(readUntilTag(in, "a3")).containsExactly("a3 OK NOOP completed.");
        }
    }

    @Test
    public void idlePushesNewMessageOnceWithoutDuplicateExistsOnDone() throws Exception {
        greenMail.setUser("foo@localhost", "pwd");

        try (Socket socket = connect();
             OutputStream out = socket.getOutputStream();
             BufferedReader in = reader(socket)) {
            socket.setSoTimeout(5000);
            assertThat(in.readLine()).startsWith("* OK");
            send(out, "a1 LOGIN foo@localhost pwd" + CRLF);
            assertThat(lastLine(in, "a1")).startsWith("a1 OK");
            send(out, "a2 SELECT INBOX" + CRLF);
            assertThat(lastLine(in, "a2")).startsWith("a2 OK");

            send(out, "a3 IDLE" + CRLF);
            assertThat(in.readLine()).isEqualTo("+ idling");

            GreenMailUtil.sendTextEmail("foo@localhost", "bar@localhost", "Idle Subject", "Idle Body",
                greenMail.getSmtp().getServerSetup());

            // Must receive EXISTS and RECENT in real time while still idling
            assertThat(in.readLine()).isEqualTo("* 1 EXISTS");
            assertThat(in.readLine()).isEqualTo("* 1 RECENT");

            // DONE must NOT emit a duplicate EXISTS or RECENT
            send(out, "DONE" + CRLF);
            assertThat(readUntilTag(in, "a3")).containsExactly("a3 OK IDLE completed.");

            send(out, "a4 NOOP" + CRLF);
            assertThat(readUntilTag(in, "a4")).containsExactly("a4 OK NOOP completed.");
        }
    }

    @Test
    public void idleUnderExaminePreservesRecentFlag() throws Exception {
        greenMail.setUser("foo@localhost", "pwd");

        try (Socket examineSocket = connect();
             OutputStream examineOut = examineSocket.getOutputStream();
             BufferedReader examineIn = reader(examineSocket)) {
            examineSocket.setSoTimeout(5000);
            assertThat(examineIn.readLine()).startsWith("* OK");
            send(examineOut, "a1 LOGIN foo@localhost pwd" + CRLF);
            assertThat(lastLine(examineIn, "a1")).startsWith("a1 OK");
            send(examineOut, "a2 EXAMINE INBOX" + CRLF);
            assertThat(lastLine(examineIn, "a2")).startsWith("a2 OK [READ-ONLY]");

            send(examineOut, "a3 IDLE" + CRLF);
            assertThat(examineIn.readLine()).isEqualTo("+ idling");

            GreenMailUtil.sendTextEmail("foo@localhost", "bar@localhost", "Examine Subject", "Examine Body",
                greenMail.getSmtp().getServerSetup());

            assertThat(examineIn.readLine()).isEqualTo("* 1 EXISTS");
            assertThat(examineIn.readLine()).isEqualTo("* 1 RECENT");

            send(examineOut, "DONE" + CRLF);
            assertThat(readUntilTag(examineIn, "a3")).containsExactly("a3 OK IDLE completed.");
        }

        // Another session selecting INBOX read-write must still see the message as \Recent
        try (Socket selectSocket = connect();
             OutputStream selectOut = selectSocket.getOutputStream();
             BufferedReader selectIn = reader(selectSocket)) {
            selectSocket.setSoTimeout(5000);
            assertThat(selectIn.readLine()).startsWith("* OK");
            send(selectOut, "b1 LOGIN foo@localhost pwd" + CRLF);
            assertThat(lastLine(selectIn, "b1")).startsWith("b1 OK");
            send(selectOut, "b2 SELECT INBOX" + CRLF);
            List<String> selectLines = readUntilTag(selectIn, "b2");
            assertThat(selectLines).contains("* 1 EXISTS", "* 1 RECENT");
        }
    }

    @Test
    public void idlePushesFlagUpdatesInRealTimeWithoutDuplicateOnDone() throws Exception {
        greenMail.setUser("foo@localhost", "pwd");
        GreenMailUtil.sendTextEmail("foo@localhost", "bar@localhost", "Flag Subject", "Flag Body",
            greenMail.getSmtp().getServerSetup());
        greenMail.waitForIncomingEmail(1);

        try (Socket idleSocket = connect();
             OutputStream idleOut = idleSocket.getOutputStream();
             BufferedReader idleIn = reader(idleSocket);
             Socket otherSocket = connect();
             OutputStream otherOut = otherSocket.getOutputStream();
             BufferedReader otherIn = reader(otherSocket)) {
            idleSocket.setSoTimeout(5000);
            otherSocket.setSoTimeout(5000);

            assertThat(idleIn.readLine()).startsWith("* OK");
            send(idleOut, "a1 LOGIN foo@localhost pwd" + CRLF);
            assertThat(lastLine(idleIn, "a1")).startsWith("a1 OK");
            send(idleOut, "a2 SELECT INBOX" + CRLF);
            assertThat(lastLine(idleIn, "a2")).startsWith("a2 OK");
            send(idleOut, "a3 IDLE" + CRLF);
            assertThat(idleIn.readLine()).isEqualTo("+ idling");

            assertThat(otherIn.readLine()).startsWith("* OK");
            send(otherOut, "b1 LOGIN foo@localhost pwd" + CRLF);
            assertThat(lastLine(otherIn, "b1")).startsWith("b1 OK");
            send(otherOut, "b2 SELECT INBOX" + CRLF);
            assertThat(lastLine(otherIn, "b2")).startsWith("b2 OK");
            send(otherOut, "b3 STORE 1 +FLAGS (\\Flagged \\Seen)" + CRLF);
            assertThat(lastLine(otherIn, "b3")).startsWith("b3 OK");

            // Must receive flag update before DONE is sent
            assertThat(idleIn.readLine()).isEqualTo("* 1 FETCH (FLAGS (\\Flagged \\Seen))");

            send(idleOut, "DONE" + CRLF);
            assertThat(readUntilTag(idleIn, "a3")).containsExactly("a3 OK IDLE completed.");
        }
    }

    @Test
    public void idleHandlesClientDisconnectCleanly() throws Exception {
        greenMail.setUser("foo@localhost", "pwd");

        // Disconnect immediately while idling
        try (Socket socket = connect();
             OutputStream out = socket.getOutputStream();
             BufferedReader in = reader(socket)) {
            assertThat(in.readLine()).startsWith("* OK");
            send(out, "a1 LOGIN foo@localhost pwd" + CRLF);
            assertThat(lastLine(in, "a1")).startsWith("a1 OK");
            send(out, "a2 SELECT INBOX" + CRLF);
            assertThat(lastLine(in, "a2")).startsWith("a2 OK");
            send(out, "a3 IDLE" + CRLF);
            assertThat(in.readLine()).isEqualTo("+ idling");
        }

        // Disconnect after sending a partial continuation line
        try (Socket socket = connect();
             OutputStream out = socket.getOutputStream();
             BufferedReader in = reader(socket)) {
            assertThat(in.readLine()).startsWith("* OK");
            send(out, "a1 LOGIN foo@localhost pwd" + CRLF);
            assertThat(lastLine(in, "a1")).startsWith("a1 OK");
            send(out, "a2 SELECT INBOX" + CRLF);
            assertThat(lastLine(in, "a2")).startsWith("a2 OK");
            send(out, "a3 IDLE" + CRLF);
            assertThat(in.readLine()).isEqualTo("+ idling");
            send(out, "DO");
        }

        // Delivering mail afterwards must not stall or fail on stale listeners
        GreenMailUtil.sendTextEmail("foo@localhost", "bar@localhost", "After EOF", "Body",
            greenMail.getSmtp().getServerSetup());
        greenMail.waitForIncomingEmail(1);

        try (Socket socket = connect();
             OutputStream out = socket.getOutputStream();
             BufferedReader in = reader(socket)) {
            assertThat(in.readLine()).startsWith("* OK");
            send(out, "a1 LOGIN foo@localhost pwd" + CRLF);
            assertThat(lastLine(in, "a1")).startsWith("a1 OK");
            send(out, "a2 SELECT INBOX" + CRLF);
            assertThat(readUntilTag(in, "a2")).contains("* 1 EXISTS");
        }
    }

    @Test
    public void idleClosesCleanlyWhenSelectedMailboxDeleted() throws Exception {
        greenMail.setUser("foo@localhost", "pwd");

        try (Socket idleSocket = connect();
             OutputStream idleOut = idleSocket.getOutputStream();
             BufferedReader idleIn = reader(idleSocket);
             Socket otherSocket = connect();
             OutputStream otherOut = otherSocket.getOutputStream();
             BufferedReader otherIn = reader(otherSocket)) {
            idleSocket.setSoTimeout(5000);
            otherSocket.setSoTimeout(5000);

            assertThat(idleIn.readLine()).startsWith("* OK");
            send(idleOut, "a1 LOGIN foo@localhost pwd" + CRLF);
            assertThat(lastLine(idleIn, "a1")).startsWith("a1 OK");
            send(idleOut, "a2 CREATE work" + CRLF);
            assertThat(lastLine(idleIn, "a2")).startsWith("a2 OK");
            send(idleOut, "a3 SELECT work" + CRLF);
            assertThat(lastLine(idleIn, "a3")).startsWith("a3 OK");
            send(idleOut, "a4 IDLE" + CRLF);
            assertThat(idleIn.readLine()).isEqualTo("+ idling");

            assertThat(otherIn.readLine()).startsWith("* OK");
            send(otherOut, "b1 LOGIN foo@localhost pwd" + CRLF);
            assertThat(lastLine(otherIn, "b1")).startsWith("b1 OK");
            send(otherOut, "b2 DELETE work" + CRLF);
            assertThat(lastLine(otherIn, "b2")).startsWith("b2 OK");

            assertThat(idleIn.readLine()).startsWith("* BYE ");
            assertThat(idleIn.readLine()).isNull();
        }
    }

    @Test
    public void concurrentDoneAndDeliveriesProduceValidFraming() throws Exception {
        greenMail.setUser("foo@localhost", "pwd");
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try (Socket socket = connect();
             OutputStream out = socket.getOutputStream();
             BufferedReader in = reader(socket)) {
            socket.setSoTimeout(5000);
            assertThat(in.readLine()).startsWith("* OK");
            send(out, "a0 LOGIN foo@localhost pwd" + CRLF);
            assertThat(lastLine(in, "a0")).startsWith("a0 OK");
            send(out, "a1 SELECT INBOX" + CRLF);
            assertThat(lastLine(in, "a1")).startsWith("a1 OK");

            for (int i = 1; i <= 15; i++) {
                String idleTag = "i" + i;
                String noopTag = "n" + i;
                send(out, idleTag + " IDLE" + CRLF);
                assertThat(in.readLine()).isEqualTo("+ idling");

                CountDownLatch start = new CountDownLatch(1);
                int msgNum = i;
                Future<?> delivery = executor.submit(() -> {
                    try {
                        start.await(5, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                    GreenMailUtil.sendTextEmail("foo@localhost", "bar@localhost",
                        "Msg " + msgNum, "Body " + msgNum, greenMail.getSmtp().getServerSetup());
                });

                start.countDown();
                send(out, "DONE" + CRLF);
                List<String> idleLines = readUntilTag(in, idleTag);
                assertThat(idleLines.get(idleLines.size() - 1)).isEqualTo(idleTag + " OK IDLE completed.");
                for (int j = 0; j < idleLines.size() - 1; j++) {
                    assertThat(idleLines.get(j)).matches("\\* \\d+ (EXISTS|RECENT)");
                }

                delivery.get(5, TimeUnit.SECONDS);

                // Subsequent NOOP must remain properly framed
                send(out, noopTag + " NOOP" + CRLF);
                List<String> noopLines = readUntilTag(in, noopTag);
                assertThat(noopLines.get(noopLines.size() - 1)).isEqualTo(noopTag + " OK NOOP completed.");
                for (int j = 0; j < noopLines.size() - 1; j++) {
                    assertThat(noopLines.get(j)).matches("\\* \\d+ (EXISTS|RECENT)");
                }
            }
        } finally {
            executor.shutdownNow();
            executor.awaitTermination(5, TimeUnit.SECONDS);
        }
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
