package com.icegreen.greenmail.imap;

import com.icegreen.greenmail.junit.GreenMailRule;
import com.icegreen.greenmail.test.ImapTestClient;
import com.icegreen.greenmail.util.ServerSetupTest;
import org.junit.Rule;
import org.junit.Test;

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
        try (ImapTestClient client = ImapTestClient.connect(greenMail.getImap())) {
            client.readGreeting();
            assertThat(client.lastLine("a1", "LOGIN foo@localhost pwd")).startsWith("a1 OK");

            assertThat(client.lastLine("a2", "CREATE \"ä\"")).startsWith("a2 OK");

            // Same single octet, now sent as a literal
            client.sendRaw("a3 CREATE {1+}" + CRLF + "ä" + CRLF);
            assertThat(client.lastLine("a3")).startsWith("a3 NO");

            // A different octet is a different mailbox
            client.sendRaw("a4 CREATE {1+}" + CRLF + "ü" + CRLF);
            assertThat(client.lastLine("a4")).startsWith("a4 OK");

            List<String> listed = client.command("a5", "LIST \"\" \"*\"");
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
        try (ImapTestClient client = ImapTestClient.connect(greenMail.getImap())) {
            assertThat(client.readGreeting()).startsWith("* OK");

            // Synchronizing literals for both LOGIN arguments
            client.sendLine("a1 LOGIN {13}");
            assertThat(client.readLine()).isEqualTo("+ OK");
            client.sendLine("foo@localhost {3}");
            assertThat(client.readLine()).isEqualTo("+ OK");
            client.sendLine("pwd");
            assertThat(client.lastLine("a1")).startsWith("a1 OK");

            // Empty synchronizing literal {0} followed by another argument
            client.sendLine("a2 LIST {0}");
            assertThat(client.readLine()).isEqualTo("+ OK");
            client.sendLine(" \"*\"");
            List<String> listLines = client.readUntilTag("a2");
            assertThat(listLines).anyMatch(l -> l.startsWith("* LIST") && l.endsWith("\"INBOX\""));
            assertThat(listLines.get(listLines.size() - 1)).startsWith("a2 OK");
        }
    }

    @Test
    public void malformedAndOversizedSynchronizingLiteralsKeepSessionSynchronized() throws Exception {
        greenMail.setUser("foo@localhost", "pwd");
        try (ImapTestClient client = ImapTestClient.connect(greenMail.getImap())) {
            assertThat(client.readGreeting()).startsWith("* OK");

            assertThat(client.lastLine("a1", "LOGIN foo@localhost pwd")).startsWith("a1 OK");

            // Each malformed or oversized synchronizing literal must return tagged BAD
            // without sending "+ OK" and without swallowing the following NOOP command.
            String[][] cases = {
                {"b1", "SELECT {5"},
                {"b2", "SELECT {bad}"},
                {"b3", "SELECT {+}"},
                {"b4", "SELECT {-1+}"},
                {"b5", "SELECT {9999999999}"},
                {"b6", "SELECT {70000}"}
            };
            int n = 1;
            for (String[] tc : cases) {
                List<String> errLines = client.command(tc[0], tc[1]);
                assertThat(errLines).as("no continuation prompt for %s", tc[0])
                    .noneMatch(l -> l.startsWith("+"));
                assertThat(errLines.get(errLines.size() - 1))
                    .as("expected tagged BAD for %s", tc[0])
                    .startsWith(tc[0] + " BAD ");

                String noopTag = "n" + n++;
                assertThat(client.command(noopTag, "NOOP"))
                    .as("session stays synchronized after %s", tc[0])
                    .containsExactly(noopTag + " OK NOOP completed.");
            }
        }
    }

    @Test
    public void oversizedNonSynchronizingLiteralClosesConnectionWithBye() throws Exception {
        greenMail.setUser("foo@localhost", "pwd");
        try (ImapTestClient client = ImapTestClient.connect(greenMail.getImap())) {
            assertThat(client.readGreeting()).startsWith("* OK");

            assertThat(client.lastLine("a1", "LOGIN foo@localhost pwd")).startsWith("a1 OK");

            // RFC 2088 §4: client does not wait for '+' on LITERAL+, so rejecting an oversized
            // literal closes the connection with * BYE instead of parsing payload as commands.
            client.sendRaw("a2 SELECT {70000+}" + CRLF + "payload-that-must-not-run-as-command" + CRLF);
            assertThat(client.readLine()).startsWith("a2 BAD ");
            assertThat(client.readLine()).startsWith("* BYE ");
            assertThat(client.readLine()).isNull();
        }
    }
}
