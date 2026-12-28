package com.icegreen.greenmail.imap.commands;

import com.icegreen.greenmail.imap.ImapRequestLineReader;
import com.icegreen.greenmail.imap.ImapResponse;
import com.icegreen.greenmail.imap.ImapSessionImpl;
import com.icegreen.greenmail.imap.ImapSessionState;
import com.icegreen.greenmail.junit.GreenMailRule;
import com.icegreen.greenmail.test.ImapTestClient;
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
import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Protocol tests for IMAP NOOP command (RFC 3501 §§5.2, 5.4, 6.1.2, 6.3.2, 7.4.1, 9).
 */
public class NoopCommandTest {
    private static final String CRLF = "\r\n";

    @Rule
    public final GreenMailRule greenMail = new GreenMailRule(ServerSetupTest.SMTP_IMAP);

    @Test
    public void noopSucceedsAcrossAllValidStatesWithoutChangingStateOrLeakingUpdates() throws Exception {
        greenMail.setUser("foo@localhost", "pwd");

        try (ImapTestClient client = ImapTestClient.connect(greenMail.getImap())) {
            assertThat(client.readGreeting()).startsWith("* OK");

            // NON_AUTHENTICATED state: case-insensitive NOOP, no untagged output, state unchanged
            assertThat(client.command("a1", "NOOP")).containsExactly("a1 OK NOOP completed.");
            assertThat(client.command("a2", "noop")).containsExactly("a2 OK NOOP completed.");
            // Confirm still in NON_AUTHENTICATED (SELECT must be rejected as BAD)
            assertThat(client.lastLine("a3", "SELECT INBOX")).startsWith("a3 BAD ");

            // Authenticate -> AUTHENTICATED state
            assertThat(client.lastLine("a4", "LOGIN foo@localhost pwd")).startsWith("a4 OK ");

            // Deliver a message while in AUTHENTICATED state (no mailbox selected):
            // NOOP must NOT emit EXISTS/RECENT/FETCH/EXPUNGE when no mailbox is selected.
            GreenMailUtil.sendTextEmail("foo@localhost", "bar@localhost", "msg1", "body1",
                greenMail.getSmtp().getServerSetup());
            assertThat(greenMail.waitForIncomingEmail(5000, 1)).isTrue();

            assertThat(client.command("a5", "NoOp")).containsExactly("a5 OK NOOP completed.");
            // Confirm still in AUTHENTICATED (CLOSE is only valid in SELECTED state)
            assertThat(client.lastLine("a6", "CLOSE")).startsWith("a6 BAD ");

            // Select INBOX -> SELECTED state
            assertThat(client.lastLine("a7", "SELECT INBOX")).startsWith("a7 OK [READ-WRITE]");

            // SELECTED state with no pending updates: only tagged OK
            assertThat(client.command("a8", "NOOP")).containsExactly("a8 OK NOOP completed.");

            // Confirm state remains SELECTED (CLOSE succeeds)
            assertThat(client.lastLine("a9", "CLOSE")).startsWith("a9 OK ");

            // Back in AUTHENTICATED state after CLOSE: NOOP still succeeds cleanly
            assertThat(client.command("a10", "NOOP")).containsExactly("a10 OK NOOP completed.");
        }
    }

    @Test
    public void noopRejectsUnexpectedArgumentsMalformedLineEndingsAndUidNoopWithoutDesync() throws Exception {
        greenMail.setUser("foo@localhost", "pwd");

        try (ImapTestClient client = ImapTestClient.connect(greenMail.getImap())) {
            assertThat(client.readGreeting()).startsWith("* OK");

            String[][] badRequests = {
                {"b1", "b1 NOOP extra" + CRLF},
                {"b2", "b2 NOOP 1 2" + CRLF},
                {"b3", "b3 NOOP " + CRLF},
                {"b4", "b4 NOOP\t" + CRLF},
                {"b5", "b5 NOOP\rextra\n"},
                // Literal syntax as an argument must fail immediately without sending "+ OK" continuation
                {"b6", "b6 NOOP {5}" + CRLF}
            };
            for (String[] tc : badRequests) {
                client.sendRaw(tc[1]);
                List<String> lines = client.readUntilTag(tc[0]);
                assertThat(lines).as("single tagged BAD without continuation for %s", tc[0]).hasSize(1);
                assertThat(lines.get(0)).startsWith(tc[0] + " BAD ");
            }

            // Bare LF tolerance and synchronization check
            client.sendRaw("c1 NOOP\n");
            assertThat(client.readUntilTag("c1")).containsExactly("c1 OK NOOP completed.");

            // UID NOOP is not a valid UID subcommand (RFC 3501 §6.4.8)
            assertThat(client.lastLine("c2", "LOGIN foo@localhost pwd")).startsWith("c2 OK ");
            assertThat(client.lastLine("c3", "SELECT INBOX")).startsWith("c3 OK ");
            assertThat(client.command("c4", "UID NOOP")).hasSize(1).first().asString().startsWith("c4 BAD ");

            // Connection remains synchronized
            assertThat(client.command("c5", "NOOP")).containsExactly("c5 OK NOOP completed.");
        }
    }

    @Test
    public void noopDeliversCombinedExistsRecentFlagAndExpungeUpdatesInSelectedState() throws Exception {
        greenMail.setUser("foo@localhost", "pwd");
        GreenMailUtil.sendTextEmail("foo@localhost", "bar@localhost", "msg1", "body1",
            greenMail.getSmtp().getServerSetup());
        GreenMailUtil.sendTextEmail("foo@localhost", "bar@localhost", "msg2", "body2",
            greenMail.getSmtp().getServerSetup());
        assertThat(greenMail.waitForIncomingEmail(5000, 2)).isTrue();

        try (ImapTestClient client1 = ImapTestClient.connect(greenMail.getImap());
             ImapTestClient client2 = ImapTestClient.connect(greenMail.getImap())) {
            assertThat(client1.readGreeting()).startsWith("* OK");
            assertThat(client2.readGreeting()).startsWith("* OK");

            // Session 1 selects INBOX (2 messages: UID 1, UID 2)
            assertThat(client1.lastLine("a1", "LOGIN foo@localhost pwd")).startsWith("a1 OK ");
            assertThat(client1.command("a2", "SELECT INBOX")).contains("* 2 EXISTS");

            // Session 2 selects INBOX, flags msg2 (\Flagged), expunges msg1, and delivers msg3
            assertThat(client2.lastLine("b1", "LOGIN foo@localhost pwd")).startsWith("b1 OK ");
            assertThat(client2.lastLine("b2", "SELECT INBOX")).startsWith("b2 OK ");
            assertThat(client2.lastLine("b3", "STORE 2 +FLAGS (\\Flagged)")).startsWith("b3 OK ");
            assertThat(client2.lastLine("b4", "STORE 1 +FLAGS (\\Deleted)")).startsWith("b4 OK ");
            assertThat(client2.lastLine("b5", "EXPUNGE")).startsWith("b5 OK ");
            GreenMailUtil.sendTextEmail("foo@localhost", "bar@localhost", "msg3", "body3",
                greenMail.getSmtp().getServerSetup());
            // msg1 was expunged, leaving msg2 + msg3 = 2 stored messages
            assertThat(greenMail.waitForIncomingEmail(5000, 2)).isTrue();

            // Malformed NOOP must NOT flush pending unsolicited updates
            List<String> bad = client1.command("a3", "NOOP unexpected");
            assertThat(bad).hasSize(1);
            assertThat(bad.get(0)).startsWith("a3 BAD ");

            // FETCH suppresses EXPUNGE (RFC 3501 §7.4.1) while delivering EXISTS/RECENT/FETCH updates
            List<String> fetchLines = client1.command("a4", "FETCH 2 (UID)");
            assertThat(fetchLines).contains("* 3 EXISTS", "* 1 RECENT");
            assertThat(fetchLines).anyMatch(l -> l.startsWith("* 2 FETCH (") && l.contains("\\Flagged"));
            assertThat(fetchLines).noneMatch(l -> l.endsWith(" EXPUNGE"));

            // NOOP now delivers the deferred EXPUNGE without duplicating EXISTS/RECENT
            List<String> noopLines = client1.command("a5", "NOOP");
            assertThat(noopLines).containsExactly("* 1 EXPUNGE", "a5 OK NOOP completed.");

            // Immediate follow-up NOOP emits no stale updates
            assertThat(client1.command("a6", "NOOP")).containsExactly("a6 OK NOOP completed.");

            // Verify post-expunge numbering: msg2 (UID 2) is now MSN 1 and msg3 (UID 3) is MSN 2
            List<String> postFetch = client1.command("a7", "FETCH 1:2 (UID FLAGS)");
            assertThat(postFetch).anyMatch(l -> l.startsWith("* 1 FETCH (") && l.contains("UID 2") && l.contains("\\Flagged"));
            assertThat(postFetch).anyMatch(l -> l.startsWith("* 2 FETCH (") && l.contains("UID 3"));
        }
    }

    @Test
    public void noopDeliversAllUpdateTypesInSingleCommandWithConsistentMsns() throws Exception {
        greenMail.setUser("foo@localhost", "pwd");
        GreenMailUtil.sendTextEmail("foo@localhost", "bar@localhost", "msg1", "body1",
            greenMail.getSmtp().getServerSetup());
        GreenMailUtil.sendTextEmail("foo@localhost", "bar@localhost", "msg2", "body2",
            greenMail.getSmtp().getServerSetup());
        assertThat(greenMail.waitForIncomingEmail(5000, 2)).isTrue();

        try (ImapTestClient client1 = ImapTestClient.connect(greenMail.getImap());
             ImapTestClient client2 = ImapTestClient.connect(greenMail.getImap())) {
            assertThat(client1.readGreeting()).startsWith("* OK");
            assertThat(client2.readGreeting()).startsWith("* OK");

            assertThat(client1.lastLine("a1", "LOGIN foo@localhost pwd")).startsWith("a1 OK ");
            assertThat(client1.command("a2", "SELECT INBOX")).contains("* 2 EXISTS");

            assertThat(client2.lastLine("b1", "LOGIN foo@localhost pwd")).startsWith("b1 OK ");
            assertThat(client2.lastLine("b2", "SELECT INBOX")).startsWith("b2 OK ");
            // Expunge msg1, flag msg2 (now folder MSN 1, client MSN 2 for client1), and deliver msg3
            assertThat(client2.lastLine("b3", "STORE 1 +FLAGS (\\Deleted)")).startsWith("b3 OK ");
            assertThat(client2.lastLine("b4", "EXPUNGE")).startsWith("b4 OK ");
            assertThat(client2.lastLine("b5", "STORE 1 +FLAGS (\\Answered)")).startsWith("b5 OK ");
            GreenMailUtil.sendTextEmail("foo@localhost", "bar@localhost", "msg3", "body3",
                greenMail.getSmtp().getServerSetup());
            // msg1 was expunged, leaving msg2 + msg3 = 2 stored messages
            assertThat(greenMail.waitForIncomingEmail(5000, 2)).isTrue();

            // Single NOOP delivers pre-expunge EXISTS (3), RECENT (1), pre-expunge FETCH on MSN 2,
            // and EXPUNGE on MSN 1, leaving client with 2 messages (UID 2 at MSN 1, UID 3 at MSN 2).
            List<String> noopLines = client1.command("a3", "NOOP");
            assertThat(noopLines).containsSubsequence(
                "* 3 EXISTS",
                "* 1 RECENT",
                "* 2 FETCH (FLAGS (\\Answered))",
                "* 1 EXPUNGE",
                "a3 OK NOOP completed.");
        }
    }

    @Test
    public void noopInExamineDeliversUpdatesWhilePreservingRecentFlag() throws Exception {
        greenMail.setUser("foo@localhost", "pwd");

        try (ImapTestClient client = ImapTestClient.connect(greenMail.getImap())) {
            assertThat(client.readGreeting()).startsWith("* OK");

            assertThat(client.lastLine("a1", "LOGIN foo@localhost pwd")).startsWith("a1 OK ");
            assertThat(client.lastLine("a2", "EXAMINE INBOX")).startsWith("a2 OK [READ-ONLY]");

            GreenMailUtil.sendTextEmail("foo@localhost", "bar@localhost", "recent1", "body1",
                greenMail.getSmtp().getServerSetup());
            assertThat(greenMail.waitForIncomingEmail(5000, 1)).isTrue();

            // NOOP in EXAMINE reports 1 EXISTS and 1 RECENT without clearing \Recent (RFC 3501 §6.3.2)
            assertThat(client.command("a3", "NOOP")).containsExactly(
                "* 1 EXISTS",
                "* 1 RECENT",
                "a3 OK NOOP completed.");

            // Deliver second message -> both messages are still \Recent
            GreenMailUtil.sendTextEmail("foo@localhost", "bar@localhost", "recent2", "body2",
                greenMail.getSmtp().getServerSetup());
            assertThat(greenMail.waitForIncomingEmail(5000, 2)).isTrue();

            assertThat(client.command("a4", "NOOP")).containsExactly(
                "* 2 EXISTS",
                "* 2 RECENT",
                "a4 OK NOOP completed.");

            // Subsequent read-write SELECT still observes 2 RECENT
            List<String> select = client.command("a5", "SELECT INBOX");
            assertThat(select).contains("* 2 RECENT");
            assertThat(select.get(select.size() - 1)).startsWith("a5 OK [READ-WRITE]");
        }
    }

    @Test
    public void noopResetsInactivityAutologoutTimer() throws Exception {
        // RFC 3501 §§5.4, 6.1.2: periodic NOOP keeps connection alive past the autologout timeout
        greenMail.getImap().setClientSocketTimeout(400);
        try (ImapTestClient client = ImapTestClient.connect(greenMail.getImap())) {
            assertThat(client.readGreeting()).startsWith("* OK");

            // 5 NOOPs spaced 120ms apart (~600ms total > 400ms timeout) must all succeed
            for (int i = 1; i <= 5; i++) {
                Thread.sleep(120);
                String tag = "k" + i;
                assertThat(client.command(tag, "NOOP")).containsExactly(tag + " OK NOOP completed.");
            }

            // Once client stops sending commands, server autologout fires with * BYE
            assertThat(client.readLine()).startsWith("* BYE Autologout");
            assertThat(client.readLine()).isNull();
        } finally {
            greenMail.getImap().setClientSocketTimeout(30_000);
        }
    }

    @Test
    public void jakartaMailClientNoopPollsAndSeesMailboxUpdates() throws Exception {
        greenMail.setUser("foo@localhost", "pwd");
        GreenMailUtil.sendTextEmail("foo@localhost", "bar@localhost", "msg1", "body1",
            greenMail.getSmtp().getServerSetup());
        assertThat(greenMail.waitForIncomingEmail(5000, 1)).isTrue();

        try (IMAPStore store1 = greenMail.getImap().createStore();
             IMAPStore store2 = greenMail.getImap().createStore()) {
            store1.connect("foo@localhost", "pwd");
            // IMAPStore.isConnected() sends NOOP in AUTHENTICATED state
            assertThat(store1.isConnected()).isTrue();

            IMAPFolder inbox1 = (IMAPFolder) store1.getFolder("INBOX");
            inbox1.open(Folder.READ_WRITE);
            assertThat(inbox1.getMessageCount()).isEqualTo(1);

            store2.connect("foo@localhost", "pwd");
            IMAPFolder inbox2 = (IMAPFolder) store2.getFolder("INBOX");
            inbox2.open(Folder.READ_WRITE);
            inbox2.getMessage(1).setFlag(Flags.Flag.FLAGGED, true);
            GreenMailUtil.sendTextEmail("foo@localhost", "bar@localhost", "msg2", "body2",
                greenMail.getSmtp().getServerSetup());
            assertThat(greenMail.waitForIncomingEmail(5000, 2)).isTrue();

            // Explicit protocol NOOP via Angus Mail picks up EXISTS, RECENT, and flag updates
            inbox1.doCommand(protocol -> {
                protocol.noop();
                return null;
            });
            assertThat(inbox1.getMessageCount()).isEqualTo(2);
            assertThat(inbox1.getMessage(1).isSet(Flags.Flag.FLAGGED)).isTrue();

            inbox2.close(false);
            inbox1.close(false);
        }
    }

    @Test
    public void noopValidForStatesAndHandlesNullSessionDependencies() {
        NoopCommand noop = new NoopCommand();
        assertThat(noop.validForState(ImapSessionState.NON_AUTHENTICATED)).isTrue();
        assertThat(noop.validForState(ImapSessionState.AUTHENTICATED)).isTrue();
        assertThat(noop.validForState(ImapSessionState.SELECTED)).isTrue();
        assertThat(noop.validForState(ImapSessionState.LOGOUT)).isFalse();

        ImapSessionImpl session = new ImapSessionImpl(null, null, null, "127.0.0.1");
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ImapRequestLineReader request = new ImapRequestLineReader(
            new ByteArrayInputStream(CRLF.getBytes(StandardCharsets.US_ASCII)), out);
        ImapResponse response = new ImapResponse(out);
        response.setTag("a1");

        noop.process(request, response, session);

        assertThat(out.toString(StandardCharsets.US_ASCII)).isEqualTo("a1 OK NOOP completed." + CRLF);
    }
}
