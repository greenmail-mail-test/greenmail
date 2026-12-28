package com.icegreen.greenmail.imap;

import com.icegreen.greenmail.junit.GreenMailRule;
import com.icegreen.greenmail.test.ImapTestClient;
import com.icegreen.greenmail.util.GreenMailUtil;
import com.icegreen.greenmail.util.ServerSetupTest;
import org.junit.Rule;
import org.junit.Test;

import java.io.IOException;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

public class ImapIdleExpungeTest {
    @Rule
    public final GreenMailRule greenMail = new GreenMailRule(ServerSetupTest.SMTP_IMAP);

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
            sendMessage();
        }
        greenMail.waitForIncomingEmail(3);

        try (ImapTestClient idleClient = ImapTestClient.connect(greenMail.getImap());
             ImapTestClient client = ImapTestClient.connect(greenMail.getImap())) {
            idleClient.readGreeting();
            assertThat(idleClient.lastLine("a1", "LOGIN foo@localhost pwd")).startsWith("a1 OK");
            assertThat(idleClient.lastLine("a2", "SELECT INBOX")).startsWith("a2 OK");
            idleClient.sendLine("a3 IDLE");
            assertThat(idleClient.readLine()).startsWith("+");

            if (newMessageWhileIdling) {
                sendMessage();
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

    private static final class IdleExpungeResult {
        private final List<String> idleResponses;
        private final List<String> otherSelectResponses;

        private IdleExpungeResult(List<String> idleResponses, List<String> otherSelectResponses) {
            this.idleResponses = idleResponses;
            this.otherSelectResponses = otherSelectResponses;
        }
    }

    private void sendMessage() {
        GreenMailUtil.sendTextEmail("foo@localhost", "bar@localhost", "Test subject", "Test message",
            greenMail.getSmtp().getServerSetup());
    }
}
