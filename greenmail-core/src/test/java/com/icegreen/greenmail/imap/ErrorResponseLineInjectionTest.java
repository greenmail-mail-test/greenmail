package com.icegreen.greenmail.imap;

import com.icegreen.greenmail.junit.GreenMailRule;
import com.icegreen.greenmail.test.ImapTestClient;
import com.icegreen.greenmail.util.ServerSetupTest;
import org.junit.Rule;
import org.junit.Test;

import java.io.IOException;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

public class ErrorResponseLineInjectionTest {
    private static final String CRLF = "\r\n";

    @Rule
    public final GreenMailRule greenMail = new GreenMailRule(ServerSetupTest.IMAP);

    @Test
    public void mailboxNameInErrorResponseDoesNotInjectLines() throws IOException {
        greenMail.setUser("foo@localhost", "pwd");

        try (ImapTestClient client = ImapTestClient.connect(greenMail.getImap())) {
            assertThat(client.readGreeting()).startsWith("* OK");
            assertThat(client.lastLine("a1", "LOGIN foo@localhost pwd")).startsWith("a1 OK");

            // Non-existent mailbox name supplied as a non-synchronizing literal carrying a
            // CRLF ("INBOX\r\nX" == 8 bytes). DELETE fails and the name is echoed back in
            // the tagged "NO ... No such folder : <name>" response.
            client.sendRaw("a2 DELETE {8+}" + CRLF + "INBOX" + CRLF + "X" + CRLF);

            List<String> lines = client.readUntilTag("a2");
            // The CRLF carried in the mailbox name must not split the response into a
            // forged "X" line; the whole reason stays on the single tagged line.
            assertThat(lines).doesNotContain("X");
            assertThat(lines).hasSize(1);
            assertThat(lines.get(0)).startsWith("a2 NO").contains("No such folder : INBOXX");
        }
    }
}
