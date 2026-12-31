package com.icegreen.greenmail.imap.commands;

import com.icegreen.greenmail.imap.ImapSessionImpl;
import com.icegreen.greenmail.imap.ImapSessionState;
import com.icegreen.greenmail.junit.GreenMailRule;
import com.icegreen.greenmail.test.ImapTestClient;
import com.icegreen.greenmail.util.GreenMailUtil;
import com.icegreen.greenmail.util.ServerSetup;
import com.icegreen.greenmail.util.ServerSetupTest;
import org.eclipse.angus.mail.imap.IMAPStore;
import org.junit.Rule;
import org.junit.Test;

import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;

import static com.icegreen.greenmail.imap.commands.ImapCommandTestSupport.assertValidStates;
import static com.icegreen.greenmail.imap.commands.ImapCommandTestSupport.executeCommand;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Protocol tests for IMAP CAPABILITY command (RFC 3501 §§6.1.1, 7.2.1, 7.4.1, 9;
 * RFC 2088; RFC 2177; RFC 2595; RFC 2087; RFC 4315; RFC 4959; RFC 5256; RFC 6851).
 */
public class CapabilityCommandTest {
    private static final String CRLF = "\r\n";

    @Rule
    public final GreenMailRule greenMail = new GreenMailRule(new ServerSetup[]{
        ServerSetupTest.SMTP.dynamicPort(),
        ServerSetupTest.IMAP.dynamicPort(),
        ServerSetupTest.IMAPS.dynamicPort()
    });

    @Test
    public void capabilityListsExactSupportedTokensAcrossSessionStates() throws Exception {
        greenMail.setUser("foo@localhost", "pwd");

        try (ImapTestClient client = ImapTestClient.connect(greenMail.getImap())) {
            assertThat(client.readGreeting()).startsWith("* OK");

            // NON_AUTHENTICATED (plaintext, STARTTLS enabled, QUOTA enabled)
            List<String> preAuth = client.command("a1", "CAPABILITY");
            assertThat(preAuth).hasSize(2);
            List<String> preAuthTokens = parseCapabilityTokens(preAuth.get(0));
            assertThat(preAuthTokens).containsExactly(
                "IMAP4rev1", "LITERAL+", "UIDPLUS", "SORT", "IDLE", "MOVE",
                "SASL-IR", "AUTH=XOAUTH2", "QUOTA", "STARTTLS");
            assertValidCapabilityTokens(preAuthTokens);
            assertThat(preAuth.get(1)).isEqualTo("a1 OK CAPABILITY completed.");

            // Authenticate -> AUTHENTICATED state
            assertThat(client.lastLine("a2", "LOGIN foo@localhost pwd")).startsWith("a2 OK");

            // AUTHENTICATED: STARTTLS omitted (RFC 3501 §6.2.1), AUTH=XOAUTH2 & SASL-IR retained (RFC 3501 §6.1.1 / RFC 4959 §3)
            List<String> auth = client.command("a3", "capability");
            assertThat(auth).hasSize(2);
            List<String> authTokens = parseCapabilityTokens(auth.get(0));
            assertThat(authTokens).containsExactly(
                "IMAP4rev1", "LITERAL+", "UIDPLUS", "SORT", "IDLE", "MOVE",
                "SASL-IR", "AUTH=XOAUTH2", "QUOTA");
            assertThat(authTokens).doesNotContain("STARTTLS", "AUTH=PLAIN", "LOGINDISABLED");
            assertThat(auth.get(1)).isEqualTo("a3 OK CAPABILITY completed.");

            // Select -> SELECTED state
            assertThat(client.lastLine("a4", "SELECT INBOX")).startsWith("a4 OK");

            // SELECTED: mixed-case command name, same capabilities, state remains SELECTED
            List<String> selected = client.command("a5", "CaPaBiLiTy");
            assertThat(selected).hasSize(2);
            assertThat(parseCapabilityTokens(selected.get(0))).containsExactlyElementsOf(authTokens);
            assertThat(selected.get(1)).isEqualTo("a5 OK CAPABILITY completed.");

            // Confirm state was not altered (CLOSE is only valid in SELECTED state)
            assertThat(client.lastLine("a6", "CLOSE")).startsWith("a6 OK");
        }
    }

    @Test
    public void capabilityReflectsDynamicQuotaToggleAndJakartaMailClient() throws Exception {
        greenMail.setUser("foo@localhost", "pwd");

        try (ImapTestClient client = ImapTestClient.connect(greenMail.getImap())) {
            assertThat(client.readGreeting()).startsWith("* OK");

            // Default: QUOTA enabled
            List<String> withQuota = client.command("a1", "CAPABILITY");
            assertThat(parseCapabilityTokens(withQuota.get(0))).contains("QUOTA");

            // Disable QUOTA dynamically -> omitted immediately
            greenMail.setQuotaSupported(false);
            List<String> withoutQuota = client.command("a2", "CAPABILITY");
            assertThat(parseCapabilityTokens(withoutQuota.get(0))).doesNotContain("QUOTA");

            // Re-enable QUOTA dynamically -> advertised again
            greenMail.setQuotaSupported(true);
            List<String> restoredQuota = client.command("a3", "CAPABILITY");
            assertThat(parseCapabilityTokens(restoredQuota.get(0))).contains("QUOTA");
        }

        // Verify Jakarta Mail / Angus Mail client sees advertised capabilities consistently
        try (IMAPStore store = greenMail.getImap().createStore()) {
            store.connect("foo@localhost", "pwd");
            assertThat(store.hasCapability("IMAP4rev1")).isTrue();
            assertThat(store.hasCapability("LITERAL+")).isTrue();
            assertThat(store.hasCapability("UIDPLUS")).isTrue();
            assertThat(store.hasCapability("SORT")).isTrue();
            assertThat(store.hasCapability("IDLE")).isTrue();
            assertThat(store.hasCapability("MOVE")).isTrue();
            assertThat(store.hasCapability("SASL-IR")).isTrue();
            assertThat(store.hasCapability("AUTH=XOAUTH2")).isTrue();
            assertThat(store.hasCapability("QUOTA")).isTrue();
            assertThat(store.hasCapability("STARTTLS")).isFalse();
        }
    }

    @Test
    public void capabilityRejectsUnexpectedArgumentsAndMalformedLineEndingsWithoutDesync() throws Exception {
        try (ImapTestClient client = ImapTestClient.connect(greenMail.getImap())) {
            assertThat(client.readGreeting()).startsWith("* OK");

            String[][] badRequests = {
                {"b1", "b1 CAPABILITY extra" + CRLF},
                {"b2", "b2 CAPABILITY IMAP4rev1" + CRLF},
                {"b3", "b3 CAPABILITY " + CRLF},
                {"b4", "b4 CAPABILITY\t" + CRLF},
                {"b5", "b5 CAPABILITY\rextra\n"}
            };
            for (String[] tc : badRequests) {
                client.sendRaw(tc[1]);
                List<String> lines = client.readUntilTag(tc[0]);
                assertThat(lines).as("no untagged CAPABILITY on syntax error for %s", tc[0]).hasSize(1);
                assertThat(lines.get(0)).startsWith(tc[0] + " BAD ");
            }

            // Bare LF tolerance and synchronization check
            client.sendRaw("c1 CAPABILITY\n");
            List<String> ok = client.readUntilTag("c1");
            assertThat(ok).hasSize(2);
            assertThat(ok.get(0)).startsWith("* CAPABILITY IMAP4rev1 ");
            assertThat(ok.get(1)).isEqualTo("c1 OK CAPABILITY completed.");
        }
    }

    @Test
    public void capabilityDeliversPendingUnsolicitedUpdatesIncludingExpungeInSelectedState() throws Exception {
        greenMail.setUser("foo@localhost", "pwd");
        GreenMailUtil.sendTextEmail("foo@localhost", "bar@localhost", "msg1", "body1",
            greenMail.getSmtp().getServerSetup());
        assertThat(greenMail.waitForIncomingEmail(1)).isTrue();

        try (ImapTestClient client1 = ImapTestClient.connect(greenMail.getImap());
             ImapTestClient client2 = ImapTestClient.connect(greenMail.getImap())) {
            assertThat(client1.readGreeting()).startsWith("* OK");
            assertThat(client2.readGreeting()).startsWith("* OK");

            // Session 1 selects INBOX
            assertThat(client1.lastLine("a1", "LOGIN foo@localhost pwd")).startsWith("a1 OK");
            assertThat(client1.lastLine("a2", "SELECT INBOX")).startsWith("a2 OK");

            // Session 2 selects INBOX, flags message 1 as \Deleted, expunges it, and appends a new message
            assertThat(client2.lastLine("b1", "LOGIN foo@localhost pwd")).startsWith("b1 OK");
            assertThat(client2.lastLine("b2", "SELECT INBOX")).startsWith("b2 OK");
            assertThat(client2.lastLine("b3", "STORE 1 +FLAGS (\\Deleted)")).startsWith("b3 OK");
            assertThat(client2.lastLine("b4", "EXPUNGE")).startsWith("b4 OK");
            GreenMailUtil.sendTextEmail("foo@localhost", "bar@localhost", "msg2", "body2",
                greenMail.getSmtp().getServerSetup());
            assertThat(greenMail.waitForIncomingEmail(1)).isTrue();

            // Invalid CAPABILITY syntax must not flush unsolicited updates or emit * CAPABILITY
            List<String> bad = client1.command("a3", "CAPABILITY unexpected");
            assertThat(bad).hasSize(1);
            assertThat(bad.get(0)).startsWith("a3 BAD ");

            // Valid CAPABILITY emits * CAPABILITY plus pending EXISTS/RECENT/FETCH/EXPUNGE (RFC 3501 §7.4.1)
            List<String> cap = client1.command("a4", "CAPABILITY");
            assertThat(cap.get(0)).startsWith("* CAPABILITY IMAP4rev1 ");
            assertThat(cap).anyMatch(line -> line.endsWith(" EXISTS"));
            assertThat(cap).anyMatch(line -> line.endsWith(" RECENT"));
            assertThat(cap).anyMatch(line -> line.equals("* 1 EXPUNGE"));
            assertThat(cap.get(cap.size() - 1)).isEqualTo("a4 OK CAPABILITY completed.");
        }
    }

    @Test
    public void capabilityInExaminePreservesRecentFlag() throws Exception {
        greenMail.setUser("foo@localhost", "pwd");

        try (ImapTestClient client = ImapTestClient.connect(greenMail.getImap())) {
            assertThat(client.readGreeting()).startsWith("* OK");

            assertThat(client.lastLine("a1", "LOGIN foo@localhost pwd")).startsWith("a1 OK");
            assertThat(client.lastLine("a2", "EXAMINE INBOX")).startsWith("a2 OK [READ-ONLY]");

            // Deliver a message while INBOX is EXAMINEd
            GreenMailUtil.sendTextEmail("foo@localhost", "bar@localhost", "recent", "body",
                greenMail.getSmtp().getServerSetup());
            assertThat(greenMail.waitForIncomingEmail(1)).isTrue();

            // CAPABILITY reports 1 EXISTS and 1 RECENT without clearing \Recent (RFC 3501 §6.3.2)
            List<String> cap = client.command("a3", "CAPABILITY");
            assertThat(cap).anyMatch(line -> line.equals("* 1 EXISTS"));
            assertThat(cap).anyMatch(line -> line.equals("* 1 RECENT"));
            assertThat(cap.get(cap.size() - 1)).isEqualTo("a3 OK CAPABILITY completed.");

            // Subsequent SELECT still observes 1 RECENT
            List<String> select = client.command("a4", "SELECT INBOX");
            assertThat(select).anyMatch(line -> line.equals("* 1 RECENT"));
            assertThat(select.get(select.size() - 1)).startsWith("a4 OK [READ-WRITE]");
        }
    }

    @Test
    public void capabilityOmitsStartTlsOnImapsAndAfterStartTlsUpgrade() throws Exception {
        // IMAPS (implicit TLS): STARTTLS must be omitted even in NON_AUTHENTICATED state
        try (ImapTestClient imapsClient = ImapTestClient.connectSsl(greenMail.getImaps())) {
            assertThat(imapsClient.readGreeting()).startsWith("* OK");
            List<String> imapsCaps = imapsClient.command("a1", "CAPABILITY");
            assertThat(imapsCaps).hasSize(2);
            List<String> tokens = parseCapabilityTokens(imapsCaps.get(0));
            assertThat(tokens).containsExactly(
                "IMAP4rev1", "LITERAL+", "UIDPLUS", "SORT", "IDLE", "MOVE",
                "SASL-IR", "AUTH=XOAUTH2", "QUOTA");
            assertValidCapabilityTokens(tokens);
            assertThat(imapsCaps.get(1)).isEqualTo("a1 OK CAPABILITY completed.");
        }

        // Plaintext IMAP upgraded via STARTTLS: STARTTLS advertised before upgrade, omitted after
        try (ImapTestClient client = ImapTestClient.connect(greenMail.getImap())) {
            assertThat(client.readGreeting()).startsWith("* OK");
            assertThat(parseCapabilityTokens(client.command("b1", "CAPABILITY").get(0)))
                .contains("STARTTLS");

            assertThat(client.lastLine("b2", "STARTTLS")).startsWith("b2 OK");
            client.upgradeToTls();

            List<String> postTlsCaps = client.command("b3", "CAPABILITY");
            assertThat(postTlsCaps).hasSize(2);
            assertThat(parseCapabilityTokens(postTlsCaps.get(0))).containsExactly(
                "IMAP4rev1", "LITERAL+", "UIDPLUS", "SORT", "IDLE", "MOVE",
                "SASL-IR", "AUTH=XOAUTH2", "QUOTA");
            assertThat(postTlsCaps.get(1)).isEqualTo("b3 OK CAPABILITY completed.");
        }
    }

    @Test
    public void registeredCommandsAndUidEnabledCommandsMatchCapabilityMatrix() {
        ImapCommandFactory factory = new ImapCommandFactory();

        // Exact 31 registered commands: 25 RFC 3501 + IDLE (RFC 2177) + SORT (RFC 5256)
        // + MOVE (RFC 6851) + GETQUOTA/GETQUOTAROOT/SETQUOTA (RFC 2087)
        Set<String> anyState = Set.of("CAPABILITY", "NOOP", "LOGOUT");
        Set<String> nonAuthOnly = Set.of("STARTTLS", "AUTHENTICATE", "LOGIN");
        Set<String> authAndSelected = Set.of(
            "SELECT", "EXAMINE", "CREATE", "DELETE", "RENAME",
            "SUBSCRIBE", "UNSUBSCRIBE", "LIST", "LSUB", "STATUS", "APPEND",
            "IDLE", "GETQUOTA", "GETQUOTAROOT", "SETQUOTA");
        Set<String> selectedOnly = Set.of(
            "CHECK", "CLOSE", "EXPUNGE", "COPY", "SEARCH", "FETCH", "STORE", "UID",
            "SORT", "MOVE");

        Set<String> expectedAll = new TreeSet<>();
        expectedAll.addAll(anyState);
        expectedAll.addAll(nonAuthOnly);
        expectedAll.addAll(authAndSelected);
        expectedAll.addAll(selectedOnly);

        assertThat(factory.getRegisteredCommandNames())
            .containsExactlyInAnyOrderElementsOf(expectedAll);

        Set<String> uidEnabled = new TreeSet<>();
        for (String name : expectedAll) {
            ImapCommand cmd = factory.getCommand(name);
            assertThat(cmd).as("command %s", name).isNotNull();
            assertThat(cmd.getName()).isEqualTo(name);
            if (cmd instanceof UidEnabledCommand) {
                uidEnabled.add(name);
            }
            if (anyState.contains(name)) {
                assertValidStates(cmd, ImapSessionState.NON_AUTHENTICATED,
                    ImapSessionState.AUTHENTICATED, ImapSessionState.SELECTED);
            } else if (nonAuthOnly.contains(name)) {
                assertValidStates(cmd, ImapSessionState.NON_AUTHENTICATED);
            } else if (authAndSelected.contains(name)) {
                assertValidStates(cmd, ImapSessionState.AUTHENTICATED, ImapSessionState.SELECTED);
            } else {
                assertValidStates(cmd, ImapSessionState.SELECTED);
            }
        }

        // Exact 7 UID-enabled commands: 4 RFC 3501 + UID EXPUNGE (RFC 4315) + UID SORT (RFC 5256) + UID MOVE (RFC 6851)
        assertThat(uidEnabled).containsExactly(
            "COPY", "EXPUNGE", "FETCH", "MOVE", "SEARCH", "SORT", "STORE");
    }

    @Test
    public void capabilityHandlesNullHandlerAndNullHostWithoutThrowing() {
        ImapSessionImpl session = new ImapSessionImpl(null, null, null, "127.0.0.1");
        assertThat(session.getState()).isEqualTo(ImapSessionState.NON_AUTHENTICATED);

        String wire = executeCommand(new CapabilityCommand(), "a1", "", session);

        String[] lines = wire.split("\r\n");
        assertThat(lines).hasSize(2);
        assertThat(parseCapabilityTokens(lines[0])).containsExactly(
            "IMAP4rev1", "LITERAL+", "UIDPLUS", "SORT", "IDLE", "MOVE", "SASL-IR", "AUTH=XOAUTH2");
        assertThat(lines[1]).isEqualTo("a1 OK CAPABILITY completed.");
    }

    private static List<String> parseCapabilityTokens(String line) {
        assertThat(line).startsWith("* CAPABILITY ");
        return Arrays.asList(line.substring("* CAPABILITY ".length()).split(" "));
    }

    private static void assertValidCapabilityTokens(List<String> tokens) {
        Set<String> unique = new LinkedHashSet<>(tokens);
        assertThat(unique).as("capability tokens must not contain duplicates").hasSameSizeAs(tokens);
        for (String token : tokens) {
            assertThat(token).isNotEmpty();
            // RFC 3501 §9: capability = ("AUTH=" auth-type) / atom; atom excludes atom-specials
            String atom = token.startsWith("AUTH=") ? token.substring("AUTH=".length()) : token;
            assertThat(atom).isNotEmpty();
            for (int i = 0; i < atom.length(); i++) {
                char c = atom.charAt(i);
                assertThat(c).as("valid ATOM-CHAR in capability '%s'", token)
                    .isGreaterThan((char) 0x20)
                    .isLessThan((char) 0x7f);
                assertThat("(){%*\"\\]").doesNotContain(String.valueOf(c));
            }
        }
    }
}
