package com.icegreen.greenmail.imap.commands;

import com.icegreen.greenmail.junit.GreenMailRule;
import com.icegreen.greenmail.test.ImapTestClient;
import com.icegreen.greenmail.util.GreenMailUtil;
import com.icegreen.greenmail.util.ServerSetupTest;
import org.junit.Rule;
import org.junit.Test;

import java.net.SocketTimeoutException;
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
        try (ImapTestClient client = ImapTestClient.connect(greenMail.getImap())) {
            assertThat(client.readGreeting()).startsWith("* OK");

            List<String> lines = client.command("a1", "CAPABILITY");
            assertThat(lines).anyMatch(line -> line.startsWith("* CAPABILITY ") && line.contains(" IDLE"));
            assertThat(lines.get(lines.size() - 1)).startsWith("a1 OK");
        }
    }

    @Test
    public void idleAcceptedInAuthenticatedStateBeforeSelectAndAfterClose() throws Exception {
        greenMail.setUser("foo@localhost", "pwd");

        try (ImapTestClient client = ImapTestClient.connect(greenMail.getImap())) {
            assertThat(client.readGreeting()).startsWith("* OK");

            // IDLE is not valid before authentication (RFC 3501 §7.1.3 -> tagged BAD)
            assertThat(client.lastLine("a0", "IDLE")).startsWith("a0 BAD");

            // Authenticate -> AUTHENTICATED state
            assertThat(client.lastLine("a1", "LOGIN foo@localhost pwd")).startsWith("a1 OK");

            // IDLE must be accepted in AUTHENTICATED state (RFC 2177 §4 command_auth)
            client.sendLine("a2 IDLE");
            assertThat(client.readLine()).isEqualTo("+ idling");
            client.sendLine("DONE");
            assertThat(client.readUntilTag("a2")).containsExactly("a2 OK IDLE completed.");

            // Session remains usable after IDLE in AUTHENTICATED state
            assertThat(client.command("a3", "NOOP")).containsExactly("a3 OK NOOP completed.");

            // Select and then CLOSE back to AUTHENTICATED state
            assertThat(client.lastLine("a4", "SELECT INBOX")).startsWith("a4 OK");
            assertThat(client.lastLine("a5", "CLOSE")).startsWith("a5 OK");

            // IDLE remains accepted after returning to AUTHENTICATED state
            client.sendLine("a6 IDLE");
            assertThat(client.readLine()).isEqualTo("+ idling");
            client.sendLine("DONE");
            assertThat(client.readUntilTag("a6")).containsExactly("a6 OK IDLE completed.");

            assertThat(client.lastLine("a7", "LOGOUT")).startsWith("a7 OK");
        }
    }

    @Test
    public void idleRejectsUnexpectedArgumentsWithTaggedBad() throws Exception {
        greenMail.setUser("foo@localhost", "pwd");

        try (ImapTestClient client = ImapTestClient.connect(greenMail.getImap())) {
            assertThat(client.readGreeting()).startsWith("* OK");

            assertThat(client.lastLine("a1", "LOGIN foo@localhost pwd")).startsWith("a1 OK");
            assertThat(client.lastLine("a2", "IDLE unexpected")).startsWith("a2 BAD");
            assertThat(client.command("a3", "NOOP")).containsExactly("a3 OK NOOP completed.");
        }
    }

    @Test
    public void idleAcceptsCaseInsensitiveDone() throws Exception {
        greenMail.setUser("foo@localhost", "pwd");

        try (ImapTestClient client = ImapTestClient.connect(greenMail.getImap())) {
            assertThat(client.readGreeting()).startsWith("* OK");
            assertThat(client.lastLine("a1", "LOGIN foo@localhost pwd")).startsWith("a1 OK");

            client.sendLine("a2 IDLE");
            assertThat(client.readLine()).isEqualTo("+ idling");
            client.sendLine("done");
            assertThat(client.readUntilTag("a2")).containsExactly("a2 OK IDLE completed.");

            client.sendLine("a3 idle");
            assertThat(client.readLine()).isEqualTo("+ idling");
            client.sendLine("DoNe");
            assertThat(client.readUntilTag("a3")).containsExactly("a3 OK IDLE completed.");

            assertThat(client.command("a4", "NOOP")).containsExactly("a4 OK NOOP completed.");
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

        try (ImapTestClient client = ImapTestClient.connect(greenMail.getImap())) {
            assertThat(client.readGreeting()).startsWith("* OK");
            assertThat(client.lastLine("a0", "LOGIN foo@localhost pwd")).startsWith("a0 OK");

            int tagIndex = 1;
            for (String badLine : invalidContinuations) {
                String idleTag = "i" + tagIndex;
                String noopTag = "n" + tagIndex;
                tagIndex++;

                client.sendLine(idleTag + " IDLE");
                assertThat(client.readLine()).isEqualTo("+ idling");
                client.sendRaw(badLine);
                assertThat(client.lastLine(idleTag)).startsWith(idleTag + " BAD");

                // Session must stay synchronized after invalid continuation
                assertThat(client.command(noopTag, "NOOP")).containsExactly(noopTag + " OK NOOP completed.");
            }
        }
    }

    @Test
    public void idleWaitsForCompleteDoneLineBeforeSendingOk() throws Exception {
        greenMail.setUser("foo@localhost", "pwd");

        try (ImapTestClient client = ImapTestClient.connect(greenMail.getImap())) {
            assertThat(client.readGreeting()).startsWith("* OK");
            assertThat(client.lastLine("a1", "LOGIN foo@localhost pwd")).startsWith("a1 OK");

            client.sendLine("a2 IDLE");
            assertThat(client.readLine()).isEqualTo("+ idling");

            // Send only the first byte of DONE and verify server does not reply prematurely
            client.sendRaw("D");
            client.setSoTimeout(200);
            assertThatThrownBy(client::readLine).isInstanceOf(SocketTimeoutException.class);

            // Finish sending DONE CRLF and verify clean completion
            client.setSoTimeout(5000);
            client.sendRaw("ONE" + CRLF);
            assertThat(client.readUntilTag("a2")).containsExactly("a2 OK IDLE completed.");

            assertThat(client.command("a3", "NOOP")).containsExactly("a3 OK NOOP completed.");
        }
    }

    @Test
    public void idlePushesNewMessageOnceWithoutDuplicateExistsOnDone() throws Exception {
        greenMail.setUser("foo@localhost", "pwd");

        try (ImapTestClient client = ImapTestClient.connect(greenMail.getImap())) {
            assertThat(client.readGreeting()).startsWith("* OK");
            assertThat(client.lastLine("a1", "LOGIN foo@localhost pwd")).startsWith("a1 OK");
            assertThat(client.lastLine("a2", "SELECT INBOX")).startsWith("a2 OK");

            client.sendLine("a3 IDLE");
            assertThat(client.readLine()).isEqualTo("+ idling");

            GreenMailUtil.sendTextEmail("foo@localhost", "bar@localhost", "Idle Subject", "Idle Body",
                greenMail.getSmtp().getServerSetup());

            // Must receive EXISTS and RECENT in real time while still idling
            assertThat(client.readLine()).isEqualTo("* 1 EXISTS");
            assertThat(client.readLine()).isEqualTo("* 1 RECENT");

            // DONE must NOT emit a duplicate EXISTS or RECENT
            client.sendLine("DONE");
            assertThat(client.readUntilTag("a3")).containsExactly("a3 OK IDLE completed.");

            assertThat(client.command("a4", "NOOP")).containsExactly("a4 OK NOOP completed.");
        }
    }

    @Test
    public void idleUnderExaminePreservesRecentFlag() throws Exception {
        greenMail.setUser("foo@localhost", "pwd");

        try (ImapTestClient examineClient = ImapTestClient.connect(greenMail.getImap())) {
            assertThat(examineClient.readGreeting()).startsWith("* OK");
            assertThat(examineClient.lastLine("a1", "LOGIN foo@localhost pwd")).startsWith("a1 OK");
            assertThat(examineClient.lastLine("a2", "EXAMINE INBOX")).startsWith("a2 OK [READ-ONLY]");

            examineClient.sendLine("a3 IDLE");
            assertThat(examineClient.readLine()).isEqualTo("+ idling");

            GreenMailUtil.sendTextEmail("foo@localhost", "bar@localhost", "Examine Subject", "Examine Body",
                greenMail.getSmtp().getServerSetup());

            assertThat(examineClient.readLine()).isEqualTo("* 1 EXISTS");
            assertThat(examineClient.readLine()).isEqualTo("* 1 RECENT");

            examineClient.sendLine("DONE");
            assertThat(examineClient.readUntilTag("a3")).containsExactly("a3 OK IDLE completed.");
        }

        // Another session selecting INBOX read-write must still see the message as \Recent
        try (ImapTestClient selectClient = ImapTestClient.connect(greenMail.getImap())) {
            assertThat(selectClient.readGreeting()).startsWith("* OK");
            assertThat(selectClient.lastLine("b1", "LOGIN foo@localhost pwd")).startsWith("b1 OK");
            List<String> selectLines = selectClient.command("b2", "SELECT INBOX");
            assertThat(selectLines).contains("* 1 EXISTS", "* 1 RECENT");
        }
    }

    @Test
    public void idlePushesFlagUpdatesInRealTimeWithoutDuplicateOnDone() throws Exception {
        greenMail.setUser("foo@localhost", "pwd");
        GreenMailUtil.sendTextEmail("foo@localhost", "bar@localhost", "Flag Subject", "Flag Body",
            greenMail.getSmtp().getServerSetup());
        greenMail.waitForIncomingEmail(1);

        try (ImapTestClient idleClient = ImapTestClient.connect(greenMail.getImap());
             ImapTestClient otherClient = ImapTestClient.connect(greenMail.getImap())) {
            assertThat(idleClient.readGreeting()).startsWith("* OK");
            assertThat(idleClient.lastLine("a1", "LOGIN foo@localhost pwd")).startsWith("a1 OK");
            assertThat(idleClient.lastLine("a2", "SELECT INBOX")).startsWith("a2 OK");
            idleClient.sendLine("a3 IDLE");
            assertThat(idleClient.readLine()).isEqualTo("+ idling");

            assertThat(otherClient.readGreeting()).startsWith("* OK");
            assertThat(otherClient.lastLine("b1", "LOGIN foo@localhost pwd")).startsWith("b1 OK");
            assertThat(otherClient.lastLine("b2", "SELECT INBOX")).startsWith("b2 OK");
            assertThat(otherClient.lastLine("b3", "STORE 1 +FLAGS (\\Flagged \\Seen)")).startsWith("b3 OK");

            // Must receive flag update before DONE is sent
            assertThat(idleClient.readLine()).isEqualTo("* 1 FETCH (FLAGS (\\Flagged \\Seen))");

            idleClient.sendLine("DONE");
            assertThat(idleClient.readUntilTag("a3")).containsExactly("a3 OK IDLE completed.");
        }
    }

    @Test
    public void idleHandlesClientDisconnectCleanly() throws Exception {
        greenMail.setUser("foo@localhost", "pwd");

        // Disconnect immediately while idling
        try (ImapTestClient client = ImapTestClient.connect(greenMail.getImap())) {
            assertThat(client.readGreeting()).startsWith("* OK");
            assertThat(client.lastLine("a1", "LOGIN foo@localhost pwd")).startsWith("a1 OK");
            assertThat(client.lastLine("a2", "SELECT INBOX")).startsWith("a2 OK");
            client.sendLine("a3 IDLE");
            assertThat(client.readLine()).isEqualTo("+ idling");
        }

        // Disconnect after sending a partial continuation line
        try (ImapTestClient client = ImapTestClient.connect(greenMail.getImap())) {
            assertThat(client.readGreeting()).startsWith("* OK");
            assertThat(client.lastLine("a1", "LOGIN foo@localhost pwd")).startsWith("a1 OK");
            assertThat(client.lastLine("a2", "SELECT INBOX")).startsWith("a2 OK");
            client.sendLine("a3 IDLE");
            assertThat(client.readLine()).isEqualTo("+ idling");
            client.sendRaw("DO");
        }

        // Delivering mail afterwards must not stall or fail on stale listeners
        GreenMailUtil.sendTextEmail("foo@localhost", "bar@localhost", "After EOF", "Body",
            greenMail.getSmtp().getServerSetup());
        greenMail.waitForIncomingEmail(1);

        try (ImapTestClient client = ImapTestClient.connect(greenMail.getImap())) {
            assertThat(client.readGreeting()).startsWith("* OK");
            assertThat(client.lastLine("a1", "LOGIN foo@localhost pwd")).startsWith("a1 OK");
            assertThat(client.command("a2", "SELECT INBOX")).contains("* 1 EXISTS");
        }
    }

    @Test
    public void idleClosesCleanlyWhenSelectedMailboxDeleted() throws Exception {
        greenMail.setUser("foo@localhost", "pwd");

        try (ImapTestClient idleClient = ImapTestClient.connect(greenMail.getImap());
             ImapTestClient otherClient = ImapTestClient.connect(greenMail.getImap())) {
            assertThat(idleClient.readGreeting()).startsWith("* OK");
            assertThat(idleClient.lastLine("a1", "LOGIN foo@localhost pwd")).startsWith("a1 OK");
            assertThat(idleClient.lastLine("a2", "CREATE work")).startsWith("a2 OK");
            assertThat(idleClient.lastLine("a3", "SELECT work")).startsWith("a3 OK");
            idleClient.sendLine("a4 IDLE");
            assertThat(idleClient.readLine()).isEqualTo("+ idling");

            assertThat(otherClient.readGreeting()).startsWith("* OK");
            assertThat(otherClient.lastLine("b1", "LOGIN foo@localhost pwd")).startsWith("b1 OK");
            assertThat(otherClient.lastLine("b2", "DELETE work")).startsWith("b2 OK");

            assertThat(idleClient.readLine()).startsWith("* BYE ");
            assertThat(idleClient.readLine()).isNull();
        }
    }

    @Test
    public void concurrentDoneAndDeliveriesProduceValidFraming() throws Exception {
        greenMail.setUser("foo@localhost", "pwd");
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try (ImapTestClient client = ImapTestClient.connect(greenMail.getImap())) {
            assertThat(client.readGreeting()).startsWith("* OK");
            assertThat(client.lastLine("a0", "LOGIN foo@localhost pwd")).startsWith("a0 OK");
            assertThat(client.lastLine("a1", "SELECT INBOX")).startsWith("a1 OK");

            for (int i = 1; i <= 15; i++) {
                String idleTag = "i" + i;
                String noopTag = "n" + i;
                client.sendLine(idleTag + " IDLE");
                assertThat(client.readLine()).isEqualTo("+ idling");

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
                client.sendLine("DONE");
                List<String> idleLines = client.readUntilTag(idleTag);
                assertThat(idleLines.get(idleLines.size() - 1)).isEqualTo(idleTag + " OK IDLE completed.");
                for (int j = 0; j < idleLines.size() - 1; j++) {
                    assertThat(idleLines.get(j)).matches("\\* \\d+ (EXISTS|RECENT)");
                }

                delivery.get(5, TimeUnit.SECONDS);

                // Subsequent NOOP must remain properly framed
                List<String> noopLines = client.command(noopTag, "NOOP");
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
}
