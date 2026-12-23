package com.icegreen.greenmail.imap.commands;

import com.icegreen.greenmail.junit.GreenMailRule;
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

/**
 * Protocol tests for IMAP IDLE command state validity (RFC 2177 §§3-4).
 */
public class IdleCommandTest {
    private static final String CRLF = "\r\n";

    @Rule
    public final GreenMailRule greenMail = new GreenMailRule(ServerSetupTest.IMAP);

    @Test
    public void idleAcceptedInAuthenticatedStateBeforeSelectAndAfterClose() throws Exception {
        greenMail.setUser("foo@localhost", "pwd");

        try (Socket socket = new Socket(greenMail.getImap().getBindTo(), greenMail.getImap().getPort());
             OutputStream out = socket.getOutputStream();
             BufferedReader in = new BufferedReader(
                 new InputStreamReader(socket.getInputStream(), StandardCharsets.ISO_8859_1))) {
            assertThat(in.readLine()).startsWith("* OK");

            // IDLE is not valid before authentication
            send(out, "a0 IDLE" + CRLF);
            assertThat(lastLine(in, "a0")).startsWith("a0 NO");

            // Authenticate -> AUTHENTICATED state
            send(out, "a1 LOGIN foo@localhost pwd" + CRLF);
            assertThat(lastLine(in, "a1")).startsWith("a1 OK");

            // IDLE must be accepted in AUTHENTICATED state (RFC 2177 §4 command_auth)
            send(out, "a2 IDLE" + CRLF);
            assertThat(in.readLine()).startsWith("+");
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
            assertThat(in.readLine()).startsWith("+");
            send(out, "DONE" + CRLF);
            assertThat(readUntilTag(in, "a6")).containsExactly("a6 OK IDLE completed.");

            send(out, "a7 LOGOUT" + CRLF);
            assertThat(lastLine(in, "a7")).startsWith("a7 OK");
        }
    }

    @Test
    public void idleRejectsUnexpectedArgumentsWithTaggedBad() throws Exception {
        greenMail.setUser("foo@localhost", "pwd");

        try (Socket socket = new Socket(greenMail.getImap().getBindTo(), greenMail.getImap().getPort());
             OutputStream out = socket.getOutputStream();
             BufferedReader in = new BufferedReader(
                 new InputStreamReader(socket.getInputStream(), StandardCharsets.ISO_8859_1))) {
            assertThat(in.readLine()).startsWith("* OK");

            send(out, "a1 LOGIN foo@localhost pwd" + CRLF);
            assertThat(lastLine(in, "a1")).startsWith("a1 OK");

            send(out, "a2 IDLE unexpected" + CRLF);
            assertThat(lastLine(in, "a2")).startsWith("a2 BAD");

            send(out, "a3 NOOP" + CRLF);
            assertThat(readUntilTag(in, "a3")).containsExactly("a3 OK NOOP completed.");
        }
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
