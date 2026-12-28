package com.icegreen.greenmail.imap;

import com.icegreen.greenmail.junit.GreenMailRule;
import com.icegreen.greenmail.test.ImapTestClient;
import com.icegreen.greenmail.util.ServerSetupTest;
import org.junit.Rule;
import org.junit.Test;

import java.io.IOException;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

public class QuotaRootNameQuotingTest {
    private static final String CRLF = "\r\n";

    @Rule
    public final GreenMailRule greenMail = new GreenMailRule(ServerSetupTest.IMAP);

    @Test
    public void getQuotaRootDoesNotInjectResponseLines() throws IOException {
        greenMail.setUser("foo@localhost", "pwd");

        try (ImapTestClient client = ImapTestClient.connect(greenMail.getImap())) {
            assertThat(client.readGreeting()).startsWith("* OK");
            assertThat(client.lastLine("a1", "LOGIN foo@localhost pwd")).startsWith("a1 OK");

            // Create mailbox with CRLF first
            client.sendRaw("a1.1 CREATE {8+}" + CRLF + "INBOX" + CRLF + "X" + CRLF);
            assertThat(client.lastLine("a1.1")).startsWith("a1.1 OK");

            // Mailbox name supplied as a non-synchronizing literal carrying a CRLF
            // ("INBOX\r\nX" == 8 bytes).
            client.sendRaw("a2 GETQUOTAROOT {8+}" + CRLF + "INBOX" + CRLF + "X" + CRLF);

            List<String> lines = client.readUntilTag("a2");
            List<String> untagged = lines.subList(0, lines.size() - 1);

            // The CRLF carried in the mailbox name must not split the response into
            // a forged "X" line; the name is emitted as a single quoted token.
            assertThat(untagged).doesNotContain("X");
            assertThat(untagged).containsExactly("* QUOTAROOT \"INBOXX\"");
        }
    }
}
