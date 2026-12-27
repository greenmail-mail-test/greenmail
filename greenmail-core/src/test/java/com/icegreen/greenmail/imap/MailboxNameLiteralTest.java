package com.icegreen.greenmail.imap;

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

public class MailboxNameLiteralTest {
    private static final String CRLF = "\r\n";

    @Rule
    public final GreenMailRule greenMail = new GreenMailRule(ServerSetupTest.SMTP_IMAP);

    /**
     * A mailbox name is an astring, so the quoted and the literal form of the same octets
     * must address the same mailbox, and two different payloads must stay different names.
     */
    @Test
    public void quotedAndLiteralMailboxNameOfSameOctetsAddressSameMailbox() throws Exception {
        greenMail.setUser("foo@localhost", "pwd");
        try (Socket socket = new Socket(greenMail.getImap().getBindTo(), greenMail.getImap().getPort());
             OutputStream out = socket.getOutputStream();
             BufferedReader in = new BufferedReader(
                 new InputStreamReader(socket.getInputStream(), StandardCharsets.ISO_8859_1))) {
            in.readLine(); // greeting
            send(out, "a1 LOGIN foo@localhost pwd" + CRLF);
            assertThat(lastLine(in, "a1")).startsWith("a1 OK");

            send(out, "a2 CREATE \"ä\"" + CRLF);
            assertThat(lastLine(in, "a2")).startsWith("a2 OK");

            // Same single octet, now sent as a literal
            send(out, "a3 CREATE {1+}" + CRLF + "ä" + CRLF);
            assertThat(lastLine(in, "a3")).startsWith("a3 NO");

            // A different octet is a different mailbox
            send(out, "a4 CREATE {1+}" + CRLF + "ü" + CRLF);
            assertThat(lastLine(in, "a4")).startsWith("a4 OK");

            send(out, "a5 LIST \"\" \"*\"" + CRLF);
            List<String> listed = readUntilTag(in, "a5");
            // Modified UTF-7 of U+00E4 and U+00FC
            assertThat(listed).filteredOn(l -> l.startsWith("* LIST"))
                .anySatisfy(l -> assertThat(l).endsWith("\"&AOQ-\""))
                .anySatisfy(l -> assertThat(l).endsWith("\"&APw-\""))
                .hasSize(3); // INBOX and the two created mailboxes
        }
    }

    @Test
    public void synchronizingLiteralsSendContinuationAndWorkAcrossMultipleArguments() throws Exception {
        greenMail.setUser("foo@localhost", "pwd");
        try (Socket socket = new Socket(greenMail.getImap().getBindTo(), greenMail.getImap().getPort());
             OutputStream out = socket.getOutputStream();
             BufferedReader in = new BufferedReader(
                 new InputStreamReader(socket.getInputStream(), StandardCharsets.ISO_8859_1))) {
            socket.setSoTimeout(5000);
            assertThat(in.readLine()).startsWith("* OK");

            // Synchronizing literals for both LOGIN arguments
            send(out, "a1 LOGIN {13}" + CRLF);
            assertThat(in.readLine()).isEqualTo("+ OK");
            send(out, "foo@localhost {3}" + CRLF);
            assertThat(in.readLine()).isEqualTo("+ OK");
            send(out, "pwd" + CRLF);
            assertThat(lastLine(in, "a1")).startsWith("a1 OK");

            // Empty synchronizing literal {0} followed by another argument
            send(out, "a2 LIST {0}" + CRLF);
            assertThat(in.readLine()).isEqualTo("+ OK");
            send(out, " \"*\"" + CRLF);
            List<String> listLines = readUntilTag(in, "a2");
            assertThat(listLines).anyMatch(l -> l.startsWith("* LIST") && l.endsWith("\"INBOX\""));
            assertThat(listLines.get(listLines.size() - 1)).startsWith("a2 OK");
        }
    }

    @Test
    public void malformedAndOversizedSynchronizingLiteralsKeepSessionSynchronized() throws Exception {
        greenMail.setUser("foo@localhost", "pwd");
        try (Socket socket = new Socket(greenMail.getImap().getBindTo(), greenMail.getImap().getPort());
             OutputStream out = socket.getOutputStream();
             BufferedReader in = new BufferedReader(
                 new InputStreamReader(socket.getInputStream(), StandardCharsets.ISO_8859_1))) {
            socket.setSoTimeout(5000);
            assertThat(in.readLine()).startsWith("* OK");

            send(out, "a1 LOGIN foo@localhost pwd" + CRLF);
            assertThat(lastLine(in, "a1")).startsWith("a1 OK");

            // Each malformed or oversized synchronizing literal must return tagged BAD
            // without sending "+ OK" and without swallowing the following NOOP command.
            String[][] cases = {
                {"b1", "b1 SELECT {5" + CRLF},
                {"b2", "b2 SELECT {bad}" + CRLF},
                {"b3", "b3 SELECT {+}" + CRLF},
                {"b4", "b4 SELECT {-1+}" + CRLF},
                {"b5", "b5 SELECT {9999999999}" + CRLF},
                {"b6", "b6 SELECT {70000}" + CRLF}
            };
            int n = 1;
            for (String[] tc : cases) {
                send(out, tc[1]);
                List<String> errLines = readUntilTag(in, tc[0]);
                assertThat(errLines).as("no continuation prompt for %s", tc[0])
                    .noneMatch(l -> l.startsWith("+"));
                assertThat(errLines.get(errLines.size() - 1))
                    .as("expected tagged BAD for %s", tc[0])
                    .startsWith(tc[0] + " BAD ");

                String noopTag = "n" + n++;
                send(out, noopTag + " NOOP" + CRLF);
                assertThat(readUntilTag(in, noopTag))
                    .as("session stays synchronized after %s", tc[0])
                    .containsExactly(noopTag + " OK NOOP completed.");
            }
        }
    }

    @Test
    public void oversizedNonSynchronizingLiteralClosesConnectionWithBye() throws Exception {
        greenMail.setUser("foo@localhost", "pwd");
        try (Socket socket = new Socket(greenMail.getImap().getBindTo(), greenMail.getImap().getPort());
             OutputStream out = socket.getOutputStream();
             BufferedReader in = new BufferedReader(
                 new InputStreamReader(socket.getInputStream(), StandardCharsets.ISO_8859_1))) {
            socket.setSoTimeout(5000);
            assertThat(in.readLine()).startsWith("* OK");

            send(out, "a1 LOGIN foo@localhost pwd" + CRLF);
            assertThat(lastLine(in, "a1")).startsWith("a1 OK");

            // RFC 2088 §4: client does not wait for '+' on LITERAL+, so rejecting an oversized
            // literal closes the connection with * BYE instead of parsing payload as commands.
            send(out, "a2 SELECT {70000+}" + CRLF + "payload-that-must-not-run-as-command" + CRLF);
            assertThat(in.readLine()).startsWith("a2 BAD ");
            assertThat(in.readLine()).startsWith("* BYE ");
            assertThat(in.readLine()).isNull();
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
