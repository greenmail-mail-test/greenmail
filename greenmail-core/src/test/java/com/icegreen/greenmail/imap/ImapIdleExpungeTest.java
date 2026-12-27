package com.icegreen.greenmail.imap;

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
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

public class ImapIdleExpungeTest {
    private static final String CRLF = "\r\n";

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

        try (Socket idleSocket = new Socket(greenMail.getImap().getBindTo(), greenMail.getImap().getPort());
             OutputStream idleOut = idleSocket.getOutputStream();
             BufferedReader idleIn = new BufferedReader(
                 new InputStreamReader(idleSocket.getInputStream(), StandardCharsets.ISO_8859_1));
             Socket socket = new Socket(greenMail.getImap().getBindTo(), greenMail.getImap().getPort());
             OutputStream out = socket.getOutputStream();
             BufferedReader in = new BufferedReader(
                 new InputStreamReader(socket.getInputStream(), StandardCharsets.ISO_8859_1))) {
            idleIn.readLine(); // greeting
            send(idleOut, "a1 LOGIN foo@localhost pwd" + CRLF);
            assertThat(lastLine(idleIn, "a1")).startsWith("a1 OK");
            send(idleOut, "a2 SELECT INBOX" + CRLF);
            assertThat(lastLine(idleIn, "a2")).startsWith("a2 OK");
            send(idleOut, "a3 IDLE" + CRLF);
            assertThat(idleIn.readLine()).startsWith("+");

            if (newMessageWhileIdling) {
                sendMessage();
            }

            // Another session deletes the first message while the first session is idling
            in.readLine(); // greeting
            send(out, "b1 LOGIN foo@localhost pwd" + CRLF);
            assertThat(lastLine(in, "b1")).startsWith("b1 OK");
            send(out, "b2 SELECT INBOX" + CRLF);
            List<String> otherSelectResponses = readUntilTag(in, "b2");
            assertThat(otherSelectResponses).isNotEmpty();
            assertThat(otherSelectResponses.get(otherSelectResponses.size() - 1)).startsWith("b2 OK");
            send(out, "b3 STORE 1 +FLAGS (\\Deleted)" + CRLF);
            assertThat(lastLine(in, "b3")).startsWith("b3 OK");
            send(out, "b4 EXPUNGE" + CRLF);
            assertThat(lastLine(in, "b4")).startsWith("b4 OK");

            send(idleOut, "DONE" + CRLF);
            List<String> idleResponses = readUntilTag(idleIn, "a3");

            // Nothing is left over for the next command
            send(idleOut, "a4 NOOP" + CRLF);
            assertThat(readUntilTag(idleIn, "a4")).containsExactly("a4 OK NOOP completed.");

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
