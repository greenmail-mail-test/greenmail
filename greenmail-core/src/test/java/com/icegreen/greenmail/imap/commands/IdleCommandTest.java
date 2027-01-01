package com.icegreen.greenmail.imap.commands;

import com.icegreen.greenmail.imap.ImapHostManager;
import com.icegreen.greenmail.imap.ImapHostManagerImpl;
import com.icegreen.greenmail.imap.ImapRequestLineReader;
import com.icegreen.greenmail.imap.ImapResponse;
import com.icegreen.greenmail.imap.ImapSessionFolder;
import com.icegreen.greenmail.imap.ImapSessionImpl;
import com.icegreen.greenmail.imap.ImapSessionState;
import com.icegreen.greenmail.junit.GreenMailRule;
import com.icegreen.greenmail.store.FolderListener;
import com.icegreen.greenmail.store.InMemoryStore;
import com.icegreen.greenmail.store.MailFolder;
import com.icegreen.greenmail.test.ImapTestClient;
import com.icegreen.greenmail.test.TestStreams;
import com.icegreen.greenmail.user.GreenMailUser;
import com.icegreen.greenmail.user.UserManager;
import com.icegreen.greenmail.util.GreenMail;
import com.icegreen.greenmail.util.GreenMailUtil;
import com.icegreen.greenmail.util.ServerSetup;
import com.icegreen.greenmail.util.ServerSetupTest;
import jakarta.mail.Folder;
import jakarta.mail.Store;
import jakarta.mail.event.MessageCountAdapter;
import jakarta.mail.event.MessageCountEvent;
import org.eclipse.angus.mail.imap.IMAPFolder;
import org.junit.Rule;
import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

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

    @Test
    public void idleStateMatrixAndUidIdleRejection() throws Exception {
        IdleCommand command = new IdleCommand();
        ImapCommandTestSupport.assertValidStates(command,
            ImapSessionState.AUTHENTICATED, ImapSessionState.SELECTED);
        assertThat(command.validForState(null)).isFalse();
        assertThat(command).isNotInstanceOf(UidEnabledCommand.class);

        greenMail.setUser("foo@localhost", "pwd");
        try (ImapTestClient client = ImapTestClient.connect(greenMail.getImap())) {
            assertThat(client.readGreeting()).startsWith("* OK");
            assertThat(client.lastLine("a1", "LOGIN foo@localhost pwd")).startsWith("a1 OK");
            assertThat(client.lastLine("a2", "SELECT INBOX")).startsWith("a2 OK");

            // UID IDLE is not a valid UID subcommand (RFC 3501 §6.4.8)
            List<String> uidIdleLines = client.command("a3", "UID IDLE");
            assertThat(uidIdleLines).noneMatch(line -> line.startsWith("+"));
            assertThat(uidIdleLines.get(uidIdleLines.size() - 1)).startsWith("a3 BAD");

            // Selected state remains intact
            assertThat(client.command("a4", "NOOP")).containsExactly("a4 OK NOOP completed.");
        }
    }

    @Test
    public void idleRejectsMalformedCommandLinesWithoutContinuation() throws Exception {
        greenMail.setUser("foo@localhost", "pwd");
        String[] malformed = {
            "IDLE " + CRLF,
            "IDLE\t" + CRLF,
            "IDLE\rX\n",
            "IDLE {3}" + CRLF
        };

        try (ImapTestClient client = ImapTestClient.connect(greenMail.getImap())) {
            assertThat(client.readGreeting()).startsWith("* OK");
            assertThat(client.lastLine("a0", "LOGIN foo@localhost pwd")).startsWith("a0 OK");

            int index = 1;
            for (String rawCmd : malformed) {
                String tag = "m" + index;
                String noopTag = "n" + index;
                index++;

                client.sendRaw(tag + " " + rawCmd);
                List<String> lines = client.readUntilTag(tag);
                assertThat(lines).noneMatch(line -> line.startsWith("+"));
                assertThat(lines.get(lines.size() - 1)).startsWith(tag + " BAD");
                assertThat(client.command(noopTag, "NOOP")).containsExactly(noopTag + " OK NOOP completed.");
            }
        }
    }

    @Test
    public void idleRejectsAdditionalInvalidContinuationVariantsAndControlChars() throws Exception {
        greenMail.setUser("foo@localhost", "pwd");
        String[] invalidContinuations = {
            " DONE" + CRLF,
            "\tDONE" + CRLF,
            "DONE\t" + CRLF,
            "DONE\0" + CRLF,
            "DONE\r\r\n",
            "DONE\r\0\n"
        };

        try (ImapTestClient client = ImapTestClient.connect(greenMail.getImap())) {
            assertThat(client.readGreeting()).startsWith("* OK");
            assertThat(client.lastLine("a0", "LOGIN foo@localhost pwd")).startsWith("a0 OK");

            int idx = 1;
            for (String bad : invalidContinuations) {
                String idleTag = "c" + idx;
                String noopTag = "n" + idx;
                idx++;

                client.sendLine(idleTag + " IDLE");
                assertThat(client.readLine()).isEqualTo("+ idling");
                client.sendRaw(bad);
                String responseLine = client.lastLine(idleTag);
                assertThat(responseLine).startsWith(idleTag + " BAD");
                if ("DONE\r\r\n".equals(bad)) {
                    assertThat(responseLine).contains("0x0d");
                } else if ("DONE\r\0\n".equals(bad)) {
                    assertThat(responseLine).contains("0x00");
                }
                assertThat(client.command(noopTag, "NOOP")).containsExactly(noopTag + " OK NOOP completed.");
            }
        }
    }

    @Test
    public void idleClosesConnectionWithByeOnUnboundedContinuationFlood() throws Exception {
        greenMail.setUser("foo@localhost", "pwd");
        // Exceeds IdleCommand.MAX_DONE_LINE_LENGTH (1024) + ImapRequestHandler.MAX_DRAIN_LINE_LENGTH (65536)
        String flood = "D".repeat(70_000);

        try (ImapTestClient client = ImapTestClient.connect(greenMail.getImap())) {
            assertThat(client.readGreeting()).startsWith("* OK");
            assertThat(client.lastLine("a1", "LOGIN foo@localhost pwd")).startsWith("a1 OK");

            client.sendLine("a2 IDLE");
            assertThat(client.readLine()).isEqualTo("+ idling");

            client.sendRaw(flood);
            assertThat(client.readLine()).startsWith("a2 BAD");
            assertThat(client.readLine()).isEqualTo("* BYE Command line too long");
            assertThat(client.readLine()).isNull();
        }
    }

    @Test
    public void idleSupportsPipelinedDoneAndBareLfLineEndings() throws Exception {
        greenMail.setUser("foo@localhost", "pwd");

        try (ImapTestClient client = ImapTestClient.connect(greenMail.getImap())) {
            assertThat(client.readGreeting()).startsWith("* OK");
            assertThat(client.lastLine("a1", "LOGIN foo@localhost pwd")).startsWith("a1 OK");
            assertThat(client.lastLine("a2", "SELECT INBOX")).startsWith("a2 OK");

            // Pipelined IDLE + DONE + NOOP in a single write
            client.sendRaw("a3 IDLE" + CRLF + "DONE" + CRLF + "a4 NOOP" + CRLF);
            assertThat(client.readLine()).isEqualTo("+ idling");
            assertThat(client.readUntilTag("a3")).containsExactly("a3 OK IDLE completed.");
            assertThat(client.readUntilTag("a4")).containsExactly("a4 OK NOOP completed.");

            // Bare LF tolerance matching ImapRequestLineReader.eol()
            client.sendRaw("a5 IDLE\nDONE\na6 NOOP\n");
            assertThat(client.readLine()).isEqualTo("+ idling");
            assertThat(client.readUntilTag("a5")).containsExactly("a5 OK IDLE completed.");
            assertThat(client.readUntilTag("a6")).containsExactly("a6 OK NOOP completed.");
        }
    }

    @Test
    public void idleEmitsContinuationBeforeFlushingPreExistingQueuedUpdates() throws Exception {
        greenMail.setUser("foo@localhost", "pwd");

        try (ImapTestClient idleClient = ImapTestClient.connect(greenMail.getImap());
             ImapTestClient otherClient = ImapTestClient.connect(greenMail.getImap())) {
            assertThat(idleClient.readGreeting()).startsWith("* OK");
            assertThat(idleClient.lastLine("a1", "LOGIN foo@localhost pwd")).startsWith("a1 OK");
            assertThat(idleClient.lastLine("a2", "SELECT INBOX")).startsWith("a2 OK");

            // Deliver two messages BEFORE IDLE is sent
            GreenMailUtil.sendTextEmail("foo@localhost", "bar@localhost", "Queued 1", "Body 1",
                greenMail.getSmtp().getServerSetup());
            GreenMailUtil.sendTextEmail("foo@localhost", "bar@localhost", "Queued 2", "Body 2",
                greenMail.getSmtp().getServerSetup());
            assertThat(greenMail.waitForIncomingEmail(2)).isTrue();

            // RFC 2177 §3: '+ idling' must be emitted first, then queued EXISTS/RECENT during IDLE
            idleClient.sendLine("a3 IDLE");
            assertThat(idleClient.readLine()).isEqualTo("+ idling");
            assertThat(idleClient.readLine()).isEqualTo("* 2 EXISTS");
            assertThat(idleClient.readLine()).isEqualTo("* 2 RECENT");

            idleClient.sendLine("DONE");
            assertThat(idleClient.readUntilTag("a3")).containsExactly("a3 OK IDLE completed.");

            // Expunge message 1 from another session and issue FETCH (which suppresses EXPUNGE per RFC 3501 §7.4.1)
            assertThat(otherClient.readGreeting()).startsWith("* OK");
            assertThat(otherClient.lastLine("b1", "LOGIN foo@localhost pwd")).startsWith("b1 OK");
            assertThat(otherClient.lastLine("b2", "SELECT INBOX")).startsWith("b2 OK");
            assertThat(otherClient.lastLine("b3", "STORE 1 +FLAGS (\\Deleted)")).startsWith("b3 OK");
            assertThat(otherClient.lastLine("b4", "EXPUNGE")).startsWith("b4 OK");

            List<String> fetchLines = idleClient.command("a4", "FETCH 2 FLAGS");
            assertThat(fetchLines).noneMatch(line -> line.contains("EXPUNGE"));
            assertThat(fetchLines.get(fetchLines.size() - 1)).startsWith("a4 OK");

            // Deferred EXPUNGE must be pushed AFTER '+ idling'
            idleClient.sendLine("a5 IDLE");
            assertThat(idleClient.readLine()).isEqualTo("+ idling");
            assertThat(idleClient.readLine()).isEqualTo("* 1 EXPUNGE");

            idleClient.sendLine("DONE");
            assertThat(idleClient.readUntilTag("a5")).containsExactly("a5 OK IDLE completed.");
        }
    }

    @Test
    public void idlePushesAppendUidStoreKeywordsMoveAndRenameInboxUpdates() throws Exception {
        greenMail.setUser("foo@localhost", "pwd");

        try (ImapTestClient idleClient = ImapTestClient.connect(greenMail.getImap());
             ImapTestClient otherClient = ImapTestClient.connect(greenMail.getImap())) {
            assertThat(idleClient.readGreeting()).startsWith("* OK");
            assertThat(idleClient.lastLine("a1", "LOGIN foo@localhost pwd")).startsWith("a1 OK");
            assertThat(idleClient.lastLine("a2", "CREATE Archive")).startsWith("a2 OK");
            assertThat(idleClient.lastLine("a3", "SELECT INBOX")).startsWith("a3 OK");

            idleClient.sendLine("a4 IDLE");
            assertThat(idleClient.readLine()).isEqualTo("+ idling");

            assertThat(otherClient.readGreeting()).startsWith("* OK");
            assertThat(otherClient.lastLine("b1", "LOGIN foo@localhost pwd")).startsWith("b1 OK");
            assertThat(otherClient.lastLine("b2", "SELECT INBOX")).startsWith("b2 OK");

            // 1) APPEND triggers real-time EXISTS + RECENT (per RFC 3501 §2.3.2, exactly one
            // of the two read-write sessions selecting INBOX claims \Recent)
            String rawMsg = "Subject: Appended\r\n\r\nHello\r\n";
            otherClient.sendRaw("b3 APPEND INBOX {" + rawMsg.length() + "+}" + CRLF + rawMsg + CRLF);
            List<String> append1Lines = otherClient.readUntilTag("b3");
            assertThat(append1Lines.get(append1Lines.size() - 1)).startsWith("b3 OK");
            assertThat(idleClient.readLine()).isEqualTo("* 1 EXISTS");
            assertThat(idleClient.readLine()).isEqualTo(
                append1Lines.contains("* 1 RECENT") ? "* 0 RECENT" : "* 1 RECENT");

            // 2) UID STORE with custom keyword triggers real-time FETCH including UID
            assertThat(otherClient.lastLine("b4", "UID STORE 1 +FLAGS (\\Flagged $Important)")).startsWith("b4 OK");
            assertThat(idleClient.readLine()).isEqualTo("* 1 FETCH (FLAGS (\\Flagged $Important) UID 1)");

            // 3) MOVE out of INBOX triggers real-time EXPUNGE
            assertThat(otherClient.lastLine("b5", "MOVE 1 Archive")).startsWith("b5 OK");
            assertThat(idleClient.readLine()).isEqualTo("* 1 EXPUNGE");

            // 4) APPEND another message and RENAME INBOX -> triggers real-time EXISTS/RECENT then EXPUNGE
            otherClient.sendRaw("b6 APPEND INBOX {" + rawMsg.length() + "+}" + CRLF + rawMsg + CRLF);
            List<String> append2Lines = otherClient.readUntilTag("b6");
            assertThat(append2Lines.get(append2Lines.size() - 1)).startsWith("b6 OK");
            assertThat(idleClient.readLine()).isEqualTo("* 1 EXISTS");
            assertThat(idleClient.readLine()).isEqualTo(
                append2Lines.contains("* 1 RECENT") ? "* 0 RECENT" : "* 1 RECENT");

            assertThat(otherClient.lastLine("b7", "RENAME INBOX OldInbox")).startsWith("b7 OK");
            assertThat(idleClient.readLine()).isEqualTo("* 1 EXPUNGE");

            idleClient.sendLine("DONE");
            assertThat(idleClient.readUntilTag("a4")).containsExactly("a4 OK IDLE completed.");
        }
    }

    @Test
    public void idleUnaffectedByOtherMailboxDeleteAndClosesOnNoselectDowngrade() throws Exception {
        greenMail.setUser("foo@localhost", "pwd");

        try (ImapTestClient idleClient = ImapTestClient.connect(greenMail.getImap());
             ImapTestClient otherClient = ImapTestClient.connect(greenMail.getImap())) {
            assertThat(idleClient.readGreeting()).startsWith("* OK");
            assertThat(idleClient.lastLine("a1", "LOGIN foo@localhost pwd")).startsWith("a1 OK");
            assertThat(idleClient.lastLine("a2", "CREATE work")).startsWith("a2 OK");
            assertThat(idleClient.lastLine("a3", "CREATE work.sub")).startsWith("a3 OK");
            assertThat(idleClient.lastLine("a4", "CREATE other")).startsWith("a4 OK");
            assertThat(idleClient.lastLine("a5", "SELECT work")).startsWith("a5 OK");

            idleClient.sendLine("a6 IDLE");
            assertThat(idleClient.readLine()).isEqualTo("+ idling");

            assertThat(otherClient.readGreeting()).startsWith("* OK");
            assertThat(otherClient.lastLine("b1", "LOGIN foo@localhost pwd")).startsWith("b1 OK");

            // Deleting an unrelated mailbox must NOT affect the idling session
            assertThat(otherClient.lastLine("b2", "DELETE other")).startsWith("b2 OK");
            idleClient.sendLine("DONE");
            assertThat(idleClient.readUntilTag("a6")).containsExactly("a6 OK IDLE completed.");

            // Re-enter IDLE and delete 'work' (which has child 'work.sub', downgrading 'work' to \Noselect)
            idleClient.sendLine("a7 IDLE");
            assertThat(idleClient.readLine()).isEqualTo("+ idling");
            assertThat(otherClient.lastLine("b3", "DELETE work")).startsWith("b3 OK");

            assertThat(idleClient.readLine()).startsWith("* BYE ");
            assertThat(idleClient.readLine()).isNull();
        }
    }

    @Test
    public void idleToleratesSocketTimeoutsWithoutAutologout() throws Exception {
        ServerSetup imapSetup = ServerSetupTest.IMAP.dynamicPort();
        ServerSetup smtpSetup = ServerSetupTest.SMTP.dynamicPort();
        GreenMail shortTimeoutServer = new GreenMail(new ServerSetup[]{smtpSetup, imapSetup});
        shortTimeoutServer.getImap().setClientSocketTimeout(150);
        shortTimeoutServer.start();
        try {
            shortTimeoutServer.setUser("foo@localhost", "pwd");
            try (ImapTestClient client = ImapTestClient.connect(shortTimeoutServer.getImap())) {
                assertThat(client.readGreeting()).startsWith("* OK");
                assertThat(client.lastLine("a1", "LOGIN foo@localhost pwd")).startsWith("a1 OK");
                assertThat(client.lastLine("a2", "SELECT INBOX")).startsWith("a2 OK");

                client.sendLine("a3 IDLE");
                assertThat(client.readLine()).isEqualTo("+ idling");

                // Remain silent across multiple 150ms SO_TIMEOUT cycles without sending DONE
                client.setSoTimeout(450);
                assertThatThrownBy(client::readLine).isInstanceOf(SocketTimeoutException.class);
                client.setSoTimeout(5000);

                // Connection is still alive and pushes new deliveries
                GreenMailUtil.sendTextEmail("foo@localhost", "bar@localhost", "After Timeout", "Body",
                    shortTimeoutServer.getSmtp().getServerSetup());
                assertThat(client.readLine()).isEqualTo("* 1 EXISTS");
                assertThat(client.readLine()).isEqualTo("* 1 RECENT");

                client.sendLine("DONE");
                assertThat(client.readUntilTag("a3")).containsExactly("a3 OK IDLE completed.");
            }
        } finally {
            shortTimeoutServer.stop();
        }
    }

    @Test
    public void idleDetachesListenerCleanlyOnConcurrentDeselectWithoutHandlerOrNpe() throws Exception {
        ImapHostManager host = new ImapHostManagerImpl(new InMemoryStore());
        UserManager users = new UserManager(host);
        GreenMailUser user = users.createUser("u@localhost", "u", "pwd");
        MailFolder realBox = host.createMailbox(user, "work");

        CountDownLatch idleListenerRegistered = new CountDownLatch(1);
        CountDownLatch idleListenerRemoved = new CountDownLatch(1);
        AtomicInteger addedListeners = new AtomicInteger();
        AtomicInteger removedListeners = new AtomicInteger();
        MailFolder trackingFolder = trackingListenerFolder(realBox, listener -> {
            if (addedListeners.incrementAndGet() == 2) {
                idleListenerRegistered.countDown();
            }
        }, listener -> {
            if (removedListeners.incrementAndGet() == 2) {
                idleListenerRemoved.countDown();
            }
        });

        ImapSessionImpl session = new ImapSessionImpl(host, users, null, "127.0.0.1");
        session.setAuthenticated(user);
        session.setSelected(trackingFolder, false);

        ExecutorService executor = Executors.newSingleThreadExecutor();
        try (PipedOutputStream pipeOut = new PipedOutputStream();
             PipedInputStream pipeIn = new PipedInputStream(pipeOut)) {
            pipeOut.write(CRLF.getBytes(StandardCharsets.ISO_8859_1));
            pipeOut.flush();

            ByteArrayOutputStream out = new ByteArrayOutputStream();
            ImapRequestLineReader reader = new ImapRequestLineReader(pipeIn, out);
            ImapResponse response = new ImapResponse(out);
            response.setTag("a1");

            Future<?> idleTask = executor.submit(() -> new IdleCommand().process(reader, response, session));
            assertThat(idleListenerRegistered.await(5, TimeUnit.SECONDS)).isTrue();

            // Simulate concurrent deselect + logout (as occurs during DELETE / forceConnectionClose)
            session.closeConnection("Mailbox deleted");
            pipeOut.close();

            // Must exit cleanly with NO NullPointerException and detach IdleNotifier from backing folder
            idleTask.get(5, TimeUnit.SECONDS);
            assertThat(idleListenerRemoved.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(session.getState()).isEqualTo(ImapSessionState.LOGOUT);
            assertThat(out.toString(StandardCharsets.ISO_8859_1)).isEqualTo("+ idling" + CRLF);
        } finally {
            executor.shutdownNow();
            executor.awaitTermination(5, TimeUnit.SECONDS);
        }
    }

    @Test
    public void idleClosesSessionImmediatelyWhenContinuationWriteFails() throws Exception {
        ImapHostManager host = new ImapHostManagerImpl(new InMemoryStore());
        UserManager users = new UserManager(host);
        GreenMailUser user = users.createUser("u@localhost", "u", "pwd");
        ImapSessionImpl session = new ImapSessionImpl(host, users, null, "127.0.0.1");
        session.setAuthenticated(user);
        session.setSelected(host.getInbox(user), false);

        ImapRequestLineReader reader = ImapCommandTestSupport.readerOf(CRLF);
        ImapResponse failingResponse = new ImapResponse(
            TestStreams.failingOutputStream(new IOException("Broken pipe")));
        failingResponse.setTag("a1");

        new IdleCommand().process(reader, failingResponse, session);
        assertThat(session.getState()).isEqualTo(ImapSessionState.LOGOUT);
        assertThat(session.getSelected()).isNull();
    }

    @Test
    public void jakartaMailImapFolderIdleReceivesPreQueuedAndLiveMessages() throws Exception {
        greenMail.setUser("foo@localhost", "pwd");

        // Pre-queue a message right after opening INBOX and before calling IMAPFolder.idle(true)
        try (Store store = greenMail.getImap().createStore()) {
            store.connect("foo@localhost", "pwd");
            try (Folder folder = store.getFolder("INBOX")) {
                folder.open(Folder.READ_WRITE);
                IMAPFolder imapFolder = (IMAPFolder) folder;
                CountDownLatch addedLatch = new CountDownLatch(1);
                imapFolder.addMessageCountListener(new MessageCountAdapter() {
                    @Override
                    public void messagesAdded(MessageCountEvent e) {
                        addedLatch.countDown();
                    }
                });

                GreenMailUtil.sendTextEmail("foo@localhost", "bar@localhost", "PreQueued", "Body",
                    greenMail.getSmtp().getServerSetup());
                assertThat(greenMail.waitForIncomingEmail(1)).isTrue();

                // Because '+ idling' is sent before flushing queued updates, idle(true) wakes immediately
                imapFolder.idle(true);
                assertThat(addedLatch.await(5, TimeUnit.SECONDS)).isTrue();
                assertThat(folder.getMessageCount()).isEqualTo(1);
            }
        }
    }

    /**
     * An EXPUNGE response renumbers the messages on the client, so an expunge by another
     * session must reach an idling session exactly once, and after the flag update which
     * still refers to the expunged message.
     */
    @Test
    public void idleReportsExpungeOfOtherSessionOnlyOnce() throws Exception {
        assertThat(idleWhileOtherSessionExpunges(false).idleResponses).containsExactly(
            "* 1 FETCH (FLAGS (\\Deleted))",
            "* 1 EXPUNGE",
            "a3 OK IDLE completed.");
    }

    /**
     * A new message followed by an expunge while idling must report EXISTS, RECENT,
     * flag update, and EXPUNGE once each without a duplicate or stale EXISTS on DONE.
     * Per RFC 3501 §2.3.2, when another read-write session concurrently selects the same
     * mailbox, exactly one of the two sessions receives {@code * 1 RECENT} and the other
     * receives {@code * 0 RECENT}.
     */
    @Test
    public void idleReportsExpungeOnlyOnceAfterNewMessage() throws Exception {
        IdleExpungeResult result = idleWhileOtherSessionExpunges(true);
        boolean otherSessionClaimedRecent = result.otherSelectResponses.contains("* 1 RECENT");
        assertThat(result.otherSelectResponses)
            .contains(otherSessionClaimedRecent ? "* 1 RECENT" : "* 0 RECENT");
        String expectedIdleRecent = otherSessionClaimedRecent ? "* 0 RECENT" : "* 1 RECENT";

        assertThat(result.idleResponses).containsExactly(
            "* 4 EXISTS",
            expectedIdleRecent,
            "* 1 FETCH (FLAGS (\\Deleted))",
            "* 1 EXPUNGE",
            "a3 OK IDLE completed.");
    }

    private IdleExpungeResult idleWhileOtherSessionExpunges(boolean newMessageWhileIdling) throws IOException {
        greenMail.setUser("foo@localhost", "pwd");
        for (int i = 0; i < 3; i++) {
            sendTestMessage();
        }
        assertThat(greenMail.waitForIncomingEmail(3)).isTrue();

        try (ImapTestClient idleClient = ImapTestClient.connect(greenMail.getImap());
             ImapTestClient client = ImapTestClient.connect(greenMail.getImap())) {
            idleClient.readGreeting();
            assertThat(idleClient.lastLine("a1", "LOGIN foo@localhost pwd")).startsWith("a1 OK");
            assertThat(idleClient.lastLine("a2", "SELECT INBOX")).startsWith("a2 OK");
            idleClient.sendLine("a3 IDLE");
            assertThat(idleClient.readLine()).startsWith("+");

            if (newMessageWhileIdling) {
                sendTestMessage();
            }

            // Another session deletes the first message while the first session is idling
            client.readGreeting();
            assertThat(client.lastLine("b1", "LOGIN foo@localhost pwd")).startsWith("b1 OK");
            List<String> otherSelectResponses = client.command("b2", "SELECT INBOX");
            assertThat(otherSelectResponses).isNotEmpty();
            assertThat(otherSelectResponses.get(otherSelectResponses.size() - 1)).startsWith("b2 OK");
            assertThat(client.lastLine("b3", "STORE 1 +FLAGS (\\Deleted)")).startsWith("b3 OK");
            assertThat(client.lastLine("b4", "EXPUNGE")).startsWith("b4 OK");

            idleClient.sendLine("DONE");
            List<String> idleResponses = idleClient.readUntilTag("a3");

            // Nothing is left over for the next command
            assertThat(idleClient.command("a4", "NOOP")).containsExactly("a4 OK NOOP completed.");

            return new IdleExpungeResult(idleResponses, otherSelectResponses);
        }
    }

    private void sendTestMessage() {
        GreenMailUtil.sendTextEmail("foo@localhost", "bar@localhost", "Test subject", "Test message",
            greenMail.getSmtp().getServerSetup());
    }

    private static final class IdleExpungeResult {
        private final List<String> idleResponses;
        private final List<String> otherSelectResponses;

        private IdleExpungeResult(List<String> idleResponses, List<String> otherSelectResponses) {
            this.idleResponses = idleResponses;
            this.otherSelectResponses = otherSelectResponses;
        }
    }

    private static MailFolder trackingListenerFolder(MailFolder delegate,
                                                     java.util.function.Consumer<FolderListener> onAdd,
                                                     java.util.function.Consumer<FolderListener> onRemove) {
        return (MailFolder) java.lang.reflect.Proxy.newProxyInstance(
            MailFolder.class.getClassLoader(),
            new Class<?>[]{MailFolder.class},
            (proxy, method, args) -> {
                try {
                    Object result = method.invoke(delegate, args);
                    if ("addListener".equals(method.getName()) && args != null && args.length == 1) {
                        onAdd.accept((FolderListener) args[0]);
                    } else if ("removeListener".equals(method.getName()) && args != null && args.length == 1) {
                        onRemove.accept((FolderListener) args[0]);
                    }
                    return result;
                } catch (java.lang.reflect.InvocationTargetException e) {
                    throw e.getCause();
                }
            });
    }
}
