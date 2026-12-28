package com.icegreen.greenmail.imap;

import com.icegreen.greenmail.junit.GreenMailRule;
import com.icegreen.greenmail.test.ImapTestClient;
import com.icegreen.greenmail.util.ServerSetupTest;
import org.junit.Rule;
import org.junit.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

public class MailboxNameQuotingTest {
    @Rule
    public final GreenMailRule greenMail = new GreenMailRule(ServerSetupTest.SMTP_IMAP);

    @Test
    public void listAndStatusEscapeQuoteInMailboxName() throws Exception {
        greenMail.setUser("foo@localhost", "pwd");
        try (ImapTestClient client = ImapTestClient.connect(greenMail.getImap())) {
            client.readGreeting();
            assertThat(client.lastLine("a1", "LOGIN foo@localhost pwd")).startsWith("a1 OK");
            // Mailbox name containing a double quote: ab"cd
            assertThat(client.lastLine("a2", "CREATE \"ab\\\"cd\"")).startsWith("a2 OK");
            List<String> listLines = client.command("a3", "LIST \"\" \"*\"");
            List<String> statusLines = client.command("a4", "STATUS \"ab\\\"cd\" (MESSAGES)");

            String listLine = listLines.stream().filter(l -> l.contains("cd")).findFirst().orElseThrow();
            String statusLine = statusLines.stream().filter(l -> l.contains("cd")).findFirst().orElseThrow();
            assertThat(listLine).contains("\"ab\\\"cd\"");
            assertThat(statusLine).contains("\"ab\\\"cd\"");
        }
    }
}
