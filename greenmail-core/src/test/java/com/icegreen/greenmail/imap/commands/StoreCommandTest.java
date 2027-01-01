package com.icegreen.greenmail.imap.commands;

import com.icegreen.greenmail.foedus.util.MsgRangeFilter;
import com.icegreen.greenmail.imap.ImapHostManager;
import com.icegreen.greenmail.imap.ImapHostManagerImpl;
import com.icegreen.greenmail.imap.ImapSessionFolder;
import com.icegreen.greenmail.imap.ImapSessionImpl;
import com.icegreen.greenmail.imap.ImapSessionState;
import com.icegreen.greenmail.imap.RecordingImapHandler;
import com.icegreen.greenmail.junit.GreenMailRule;
import com.icegreen.greenmail.mail.MovingMessage;
import com.icegreen.greenmail.store.FolderException;
import com.icegreen.greenmail.store.FolderListener;
import com.icegreen.greenmail.store.InMemoryStore;
import com.icegreen.greenmail.store.MailFolder;
import com.icegreen.greenmail.store.StoredMessage;
import com.icegreen.greenmail.test.ConcurrencyTestSupport;
import com.icegreen.greenmail.test.ImapTestClient;
import com.icegreen.greenmail.user.GreenMailUser;
import com.icegreen.greenmail.user.UserManager;
import com.icegreen.greenmail.util.GreenMailUtil;
import com.icegreen.greenmail.util.ServerSetupTest;
import jakarta.mail.Flags;
import jakarta.mail.Folder;
import jakarta.mail.Message;
import jakarta.mail.Store;
import jakarta.mail.internet.MimeMessage;
import jakarta.mail.search.SearchTerm;
import org.eclipse.angus.mail.iap.Response;
import org.eclipse.angus.mail.imap.IMAPFolder;
import org.eclipse.angus.mail.imap.protocol.FetchResponse;
import org.eclipse.angus.mail.imap.protocol.UID;
import org.junit.Rule;
import org.junit.Test;

import java.util.Date;
import java.util.List;

import static com.icegreen.greenmail.imap.commands.ImapCommandTestSupport.CRLF;
import static com.icegreen.greenmail.imap.commands.ImapCommandTestSupport.assertValidStates;
import static com.icegreen.greenmail.imap.commands.ImapCommandTestSupport.doOkCommand;
import static com.icegreen.greenmail.imap.commands.ImapCommandTestSupport.executeCommand;
import static com.icegreen.greenmail.imap.commands.ImapCommandTestSupport.withOpenInbox;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Protocol, concurrency, null-safety, and Jakarta Mail tests for IMAP {@code STORE} and
 * {@code UID STORE} (RFC 3501 §§6.4.6, 6.4.8, 7.4.1, 7.4.2, 9).
 */
public class StoreCommandTest {

    @Rule
    public final GreenMailRule greenMail = new GreenMailRule(ServerSetupTest.SMTP_IMAP);

    private void deliverMessages(GreenMailUser user, int count) throws Exception {
        for (int i = 1; i <= count; i++) {
            user.deliver(GreenMailUtil.createTextEmail(
                user.getEmail(), "sender@localhost", "subject-" + i, "body-" + i,
                greenMail.getSmtp().getServerSetup()));
        }
    }

    @Test
    public void selectedStateMatrixAndWireStateEnforcement() throws Exception {
        ImapCommandFactory factory = new ImapCommandFactory();
        ImapCommand cmd = factory.getCommand("STORE");
        assertValidStates(cmd, ImapSessionState.SELECTED);
        assertThat(cmd.validForState(null)).isFalse();

        greenMail.setUser("u@localhost", "u", "pwd");

        try (ImapTestClient client = ImapTestClient.connect(greenMail.getImap())) {
            assertThat(client.readGreeting()).startsWith("* OK");

            // NON_AUTHENTICATED state: STORE and UID STORE rejected with tagged BAD
            assertThat(client.command("n1", "STORE 1 +FLAGS (\\Seen)"))
                .singleElement().asString().startsWith("n1 BAD ");
            assertThat(client.command("n2", "UID STORE 1 +FLAGS (\\Seen)"))
                .singleElement().asString().startsWith("n2 BAD ");

            // AUTHENTICATED state: still rejected with tagged BAD
            assertThat(client.lastLine("l1", "LOGIN u pwd")).startsWith("l1 OK ");
            assertThat(client.command("a1", "STORE 1 +FLAGS (\\Seen)"))
                .singleElement().asString().startsWith("a1 BAD ");
            assertThat(client.command("a2", "UID STORE 1 +FLAGS (\\Seen)"))
                .singleElement().asString().startsWith("a2 BAD ");
        }
    }

    @Test
    public void allDirectivesCaseInsensitivityParenthesizedAndUnparenthesizedFlags() throws Exception {
        GreenMailUser user = greenMail.setUser("u@localhost", "u", "pwd");
        deliverMessages(user, 2);

        try (ImapTestClient client = ImapTestClient.connect(greenMail.getImap())) {
            assertThat(client.readGreeting()).startsWith("* OK");
            assertThat(client.lastLine("l1", "LOGIN u pwd")).startsWith("l1 OK ");
            assertThat(client.lastLine("s1", "SELECT INBOX")).startsWith("s1 OK [READ-WRITE]");

            // +FLAGS parenthesized with system flags + custom keywords (case-insensitive command & directive)
            assertThat(client.command("st1", "sToRe 1 +fLaGs (\\seen \\Flagged $Forwarded custom_1)"))
                .containsExactly(
                    "* 1 FETCH (FLAGS (\\Flagged \\Seen $Forwarded custom_1))",
                    "st1 OK STORE completed.");

            // Unparenthesized single flag (RFC 3501 §9: flag *(SP flag))
            assertThat(client.command("st2", "STORE 1 +FLAGS \\Answered"))
                .containsExactly(
                    "* 1 FETCH (FLAGS (\\Answered \\Flagged \\Seen $Forwarded custom_1))",
                    "st2 OK STORE completed.");

            // Unparenthesized multiple flags + bare LF tolerance
            client.sendRaw("st3 STORE 2 +FLAGS \\Seen \\Draft $Label1\n");
            assertThat(client.readUntilTag("st3"))
                .containsExactly(
                    "* 2 FETCH (FLAGS (\\Draft \\Seen $Label1))",
                    "st3 OK STORE completed.");

            // -FLAGS removes system flags and custom keywords case-insensitively without registering unknown keywords
            assertThat(client.command("st4", "STORE 1 -FLAGS (\\FLAGGED CUSTOM_1 NeverDefined)"))
                .containsExactly(
                    "* 1 FETCH (FLAGS (\\Answered \\Seen $Forwarded))",
                    "st4 OK STORE completed.");

            // -FLAGS unparenthesized
            assertThat(client.command("st5", "STORE 1 -FLAGS \\Answered $forwarded"))
                .containsExactly(
                    "* 1 FETCH (FLAGS (\\Seen))",
                    "st5 OK STORE completed.");

            // FLAGS replaces both system flags and custom keywords
            assertThat(client.command("st6", "STORE 2 FLAGS \\Flagged $Replaced"))
                .containsExactly(
                    "* 2 FETCH (FLAGS (\\Flagged $Replaced))",
                    "st6 OK STORE completed.");

            // Empty flag-list () clears all mutable flags on FLAGS, leaves unchanged on +FLAGS / -FLAGS
            assertThat(client.command("st7", "STORE 2 FLAGS ()"))
                .containsExactly(
                    "* 2 FETCH (FLAGS ())",
                    "st7 OK STORE completed.");
            assertThat(client.command("st8", "STORE 1 +FLAGS ()"))
                .containsExactly(
                    "* 1 FETCH (FLAGS (\\Seen))",
                    "st8 OK STORE completed.");
            assertThat(client.command("st9", "STORE 1 -FLAGS ()"))
                .containsExactly(
                    "* 1 FETCH (FLAGS (\\Seen))",
                    "st9 OK STORE completed.");

            // .SILENT variants suppress untagged FETCH on the issuing session
            assertThat(client.command("st10", "STORE 1 +FLAGS.SILENT \\Flagged"))
                .containsExactly("st10 OK STORE completed.");
            assertThat(client.command("st11", "STORE 1 -flags.silent (\\Seen)"))
                .containsExactly("st11 OK STORE completed.");
            assertThat(client.command("st12", "STORE 1 FLAGS.SILENT (\\Draft $SilentKw)"))
                .containsExactly("st12 OK STORE completed.");
            assertThat(client.command("st13", "FETCH 1 (FLAGS)"))
                .containsExactly(
                    "* 1 FETCH (FLAGS (\\Draft $SilentKw))",
                    "st13 OK FETCH completed.");

            // Newly stored keywords (excluding NeverDefined from -FLAGS) are advertised on SELECT
            List<String> reselect = client.command("s2", "SELECT INBOX");
            assertThat(reselect).anySatisfy(line -> {
                assertThat(line).startsWith("* FLAGS (");
                assertThat(line).contains("$Forwarded", "custom_1", "$Label1", "$Replaced", "$SilentKw");
                assertThat(line).doesNotContain("NeverDefined");
            });
        }
    }

    @Test
    public void silentStoreNotifiesOtherSessionsAndRefreshesPendingExternalFlagChanges() throws Exception {
        GreenMailUser user = greenMail.setUser("u@localhost", "u", "pwd");
        deliverMessages(user, 2);

        try (ImapTestClient clientA = ImapTestClient.connect(greenMail.getImap());
             ImapTestClient clientB = ImapTestClient.connect(greenMail.getImap())) {
            assertThat(clientA.readGreeting()).startsWith("* OK");
            assertThat(clientB.readGreeting()).startsWith("* OK");

            assertThat(clientA.lastLine("a1", "LOGIN u pwd")).startsWith("a1 OK ");
            assertThat(clientA.lastLine("a2", "SELECT INBOX")).startsWith("a2 OK [READ-WRITE]");
            assertThat(clientB.lastLine("b1", "LOGIN u pwd")).startsWith("b1 OK ");
            assertThat(clientB.lastLine("b2", "SELECT INBOX")).startsWith("b2 OK [READ-WRITE]");

            // Session A runs .SILENT store with no pending external update -> no FETCH on A, FETCH on B
            assertThat(clientA.command("a3", "STORE 2 +FLAGS.SILENT (\\Answered)"))
                .containsExactly("a3 OK STORE completed.");
            assertThat(clientB.command("b3", "NOOP"))
                .containsExactly(
                    "* 2 FETCH (FLAGS (\\Answered))",
                    "b3 OK NOOP completed.");

            // Session B modifies message 1 externally, then Session A runs STORE 1 +FLAGS.SILENT (\Flagged).
            // Per RFC 3501 §6.4.6, Session A must see the combined post-STORE flags (\Flagged \Seen),
            // never stale pre-STORE flags (\Seen).
            assertThat(clientB.lastLine("b4", "STORE 1 +FLAGS (\\Seen)")).startsWith("b4 OK ");
            assertThat(clientA.command("a4", "STORE 1 +FLAGS.SILENT (\\Flagged)"))
                .containsExactly(
                    "* 1 FETCH (FLAGS (\\Flagged \\Seen))",
                    "a4 OK STORE completed.");

            // Same scenario with UID STORE 1 +FLAGS.SILENT (\Draft): must include both combined flags and UID 1
            assertThat(clientB.lastLine("b5", "STORE 1 +FLAGS (\\Answered)")).startsWith("b5 OK ");
            assertThat(clientA.command("a5", "UID STORE 1 +FLAGS.SILENT \\Draft"))
                .containsExactly(
                    "* 1 FETCH (FLAGS (\\Answered \\Draft \\Flagged \\Seen) UID 1)",
                    "a5 OK UID STORE completed.");
        }
    }

    @Test
    public void uidStoreIncludesUidHandlesRangesWildcardsAndNonExistentUids() throws Exception {
        GreenMailUser user = greenMail.setUser("u@localhost", "u", "pwd");
        deliverMessages(user, 3);
        greenMail.getManagers().getImapHostManager().createMailbox(user, "EmptyBox");

        try (ImapTestClient client = ImapTestClient.connect(greenMail.getImap())) {
            assertThat(client.readGreeting()).startsWith("* OK");
            assertThat(client.lastLine("l1", "LOGIN u pwd")).startsWith("l1 OK ");
            assertThat(client.lastLine("s1", "SELECT INBOX")).startsWith("s1 OK [READ-WRITE]");

            // Reverse range and overlapping ranges coalesced; every FETCH includes UID
            assertThat(client.command("u1", "uId sToRe 3:2,2 +FLAGS (\\Flagged)"))
                .containsExactly(
                    "* 2 FETCH (FLAGS (\\Flagged) UID 2)",
                    "* 3 FETCH (FLAGS (\\Flagged) UID 3)",
                    "u1 OK UID STORE completed.");

            // RFC 3501 §9: 999:* and *:999 include the last message in a non-empty mailbox
            assertThat(client.command("u2", "UID STORE 999:* +FLAGS \\Seen"))
                .containsExactly(
                    "* 3 FETCH (FLAGS (\\Flagged \\Seen) UID 3)",
                    "u2 OK UID STORE completed.");
            assertThat(client.command("u3", "UID STORE *:999 -FLAGS.SILENT \\Flagged"))
                .containsExactly("u3 OK UID STORE completed.");
            assertThat(client.command("f1", "UID FETCH 3 (FLAGS)"))
                .containsExactly(
                    "* 3 FETCH (FLAGS (\\Seen) UID 3)",
                    "f1 OK UID FETCH completed.");

            // Non-matching valid 32-bit UIDs return OK with zero FETCH and do not register keywords
            assertThat(client.command("u4", "UID STORE 999,4294967295 +FLAGS (\\Seen OrphanKw)"))
                .containsExactly("u4 OK UID STORE completed.");
            List<String> reselect = client.command("s2", "SELECT INBOX");
            assertThat(reselect).noneMatch(line -> line.contains("OrphanKw"));

            // Empty mailbox: UID STORE * and 1:* return OK; non-UID STORE * and 1 return BAD
            assertThat(client.lastLine("s3", "SELECT EmptyBox")).startsWith("s3 OK [READ-WRITE]");
            assertThat(client.command("u5", "UID STORE * +FLAGS (\\Seen)"))
                .containsExactly("u5 OK UID STORE completed.");
            assertThat(client.command("u6", "UID STORE 1:* +FLAGS (\\Seen)"))
                .containsExactly("u6 OK UID STORE completed.");
            assertThat(client.command("e1", "STORE * +FLAGS (\\Seen)"))
                .singleElement().asString().startsWith("e1 BAD ");
            assertThat(client.command("e2", "STORE 1 +FLAGS (\\Seen)"))
                .singleElement().asString().startsWith("e2 BAD ");
        }
    }

    @Test
    public void nonUidStoreWildcardAndExpungeSuppressionWithPendingExpunges() throws Exception {
        GreenMailUser user = greenMail.setUser("u@localhost", "u", "pwd");
        deliverMessages(user, 3);

        try (ImapTestClient clientA = ImapTestClient.connect(greenMail.getImap());
             ImapTestClient clientB = ImapTestClient.connect(greenMail.getImap())) {
            assertThat(clientA.readGreeting()).startsWith("* OK");
            assertThat(clientB.readGreeting()).startsWith("* OK");

            assertThat(clientA.lastLine("a1", "LOGIN u pwd")).startsWith("a1 OK ");
            assertThat(clientA.lastLine("a2", "SELECT INBOX")).contains("OK [READ-WRITE]");
            assertThat(clientB.lastLine("b1", "LOGIN u pwd")).startsWith("b1 OK ");
            assertThat(clientB.lastLine("b2", "SELECT INBOX")).contains("OK [READ-WRITE]");

            // Session B expunges the tail message (MSN 3 / UID 3) while Session A still sees 3 messages
            assertThat(clientB.lastLine("b3", "STORE 3 +FLAGS (\\Deleted)")).startsWith("b3 OK ");
            assertThat(clientB.lastLine("b4", "EXPUNGE")).startsWith("b4 OK ");

            // Session A runs STORE * and STORE 3:*: '*' is client-visible MSN 3 (already expunged),
            // so it must NOT corrupt surviving message 2 and must suppress EXPUNGE (RFC 3501 §7.4.1).
            // Note: Session B's earlier STORE 3 +FLAGS (\Deleted) queued an unsolicited FETCH for MSN 3.
            assertThat(clientA.command("a3", "STORE * +FLAGS (\\Flagged)"))
                .containsExactly(
                    "* 3 FETCH (FLAGS (\\Deleted))",
                    "a3 OK STORE completed.");
            assertThat(clientA.command("a4", "STORE 3:* +FLAGS (\\Answered)"))
                .containsExactly("a4 OK STORE completed.");
            assertThat(clientA.command("a5", "FETCH 2 (UID FLAGS)"))
                .containsExactly(
                    "* 2 FETCH (FLAGS () UID 2)",
                    "a5 OK FETCH completed.");

            // Session A runs STORE 2:*: matches surviving MSN 2, suppresses EXPUNGE
            assertThat(clientA.command("a6", "STORE 2:* +FLAGS (\\Draft)"))
                .containsExactly(
                    "* 2 FETCH (FLAGS (\\Draft))",
                    "a6 OK STORE completed.");

            // Session A runs UID STORE *: targets the actual last surviving UID (UID 2),
            // emits FETCH with UID before the pending * 3 EXPUNGE (RFC 3501 §7.4.1).
            assertThat(clientA.command("a7", "UID STORE * +FLAGS (\\Seen)"))
                .containsExactly(
                    "* 2 FETCH (FLAGS (\\Draft \\Seen) UID 2)",
                    "* 3 EXPUNGE",
                    "a7 OK UID STORE completed.");
        }
    }

    @Test
    public void examineReadOnlyRejectsStoreAndUidStoreWithoutSideEffects() throws Exception {
        GreenMailUser user = greenMail.setUser("u@localhost", "u", "pwd");
        deliverMessages(user, 2);

        try (ImapTestClient client = ImapTestClient.connect(greenMail.getImap())) {
            assertThat(client.readGreeting()).startsWith("* OK");
            assertThat(client.lastLine("l1", "LOGIN u pwd")).startsWith("l1 OK ");
            assertThat(client.lastLine("e1", "EXAMINE INBOX")).startsWith("e1 OK [READ-ONLY]");

            assertThat(client.command("ro1", "STORE 1 +FLAGS (\\Seen ReadOnlyKw)"))
                .containsExactly("ro1 NO STORE failed. Mailbox selected read only.");
            assertThat(client.command("ro2", "STORE 1 FLAGS.SILENT \\Flagged"))
                .containsExactly("ro2 NO STORE failed. Mailbox selected read only.");
            assertThat(client.command("ro3", "UID STORE 1 +FLAGS (\\Seen ReadOnlyKw)"))
                .containsExactly("ro3 NO UID STORE failed. Mailbox selected read only.");
            assertThat(client.command("ro4", "UID STORE 999 +FLAGS (\\Seen)"))
                .containsExactly("ro4 NO UID STORE failed. Mailbox selected read only.");

            // Syntax errors and out-of-range MSNs still return BAD on EXAMINE
            assertThat(client.command("ro5", "STORE 99 +FLAGS (\\Seen)"))
                .singleElement().asString().startsWith("ro5 BAD ");
            assertThat(client.command("ro6", "STORE 1 + FLAGS (\\Seen)"))
                .singleElement().asString().startsWith("ro6 BAD ");

            // Verify flags and permanentFlags were not mutated (\Recent stays set under EXAMINE)
            assertThat(client.command("f1", "FETCH 1 (FLAGS)"))
                .containsExactly(
                    "* 1 FETCH (FLAGS (\\Recent))",
                    "f1 OK FETCH completed.");
            List<String> selectLines = client.command("s1", "SELECT INBOX");
            assertThat(selectLines).noneMatch(line -> line.contains("ReadOnlyKw"));
        }
    }

    @Test
    public void malformedArgumentsAndInvalidFlagsReturnBadWithoutDesyncOrFlushingExpunge() throws Exception {
        GreenMailUser user = greenMail.setUser("u@localhost", "u", "pwd");
        deliverMessages(user, 2);

        try (ImapTestClient clientA = ImapTestClient.connect(greenMail.getImap());
             ImapTestClient clientB = ImapTestClient.connect(greenMail.getImap())) {
            assertThat(clientA.readGreeting()).startsWith("* OK");
            assertThat(clientB.readGreeting()).startsWith("* OK");

            assertThat(clientA.lastLine("a1", "LOGIN u pwd")).startsWith("a1 OK ");
            assertThat(clientA.lastLine("a2", "SELECT INBOX")).startsWith("a2 OK [READ-WRITE]");
            assertThat(clientB.lastLine("b1", "LOGIN u pwd")).startsWith("b1 OK ");
            assertThat(clientB.lastLine("b2", "SELECT INBOX")).startsWith("b2 OK [READ-WRITE]");

            // Queue a pending expunge on session A so we verify malformed STORE never flushes it
            assertThat(clientB.lastLine("b3", "STORE 1 +FLAGS (\\Deleted)")).startsWith("b3 OK ");
            assertThat(clientB.lastLine("b4", "EXPUNGE")).startsWith("b4 OK ");

            String[] badCommands = {
                "STORE",
                "STORE 2",
                "STORE 2 +FLAGS",
                "STORE 2 +FLAGS ",
                "STORE 2 + FLAGS (\\Seen)",
                "STORE 2 - FLAGS.SILENT (\\Seen)",
                "STORE 2 ++FLAGS (\\Seen)",
                "STORE 2 +-FLAGS (\\Seen)",
                "STORE 2 FLAG (\\Seen)",
                "STORE 2 FLAGS.LOUD (\\Seen)",
                "STORE 2 \"FLAGS\" (\\Seen)",
                "STORE 2 {5}",
                "STORE 2 +FLAGS(\\Seen)",
                "STORE 2 +FLAGS {5}",
                "STORE 2 +FLAGS \"\\Seen\"",
                "STORE 2 +FLAGS \\Seen ",
                "STORE 2 +FLAGS \\Seen  \\Flagged",
                "STORE 2 +FLAGS \\Seen (\\Flagged)",
                "STORE 2 +FLAGS (\\Seen) \\Flagged",
                "STORE 2 +FLAGS \\Seen)",
                "STORE 2 +FLAGS ( \\Seen)",
                "STORE 2 +FLAGS (\\Seen )",
                "STORE 2 +FLAGS ( )",
                "STORE 2 +FLAGS (\\Seen",
                "STORE 2 +FLAGS (\\Seen))",
                "STORE 2 +FLAGS \\Recent",
                "STORE 2 -FLAGS.SILENT \\recent",
                "STORE 2 +FLAGS (\\Recent)",
                "STORE 2 +FLAGS \\*",
                "STORE 2 +FLAGS \\Unknown",
                "STORE 2 +FLAGS foo]bar",
                "STORE 2 +FLAGS a\"b",
                "STORE 2 +FLAGS a\\b",
                "STORE 2 +FLAGS \\Seen\t\\Flagged",
                "STORE 2\t+FLAGS (\\Seen)",
                "STORE 2 +FLAGS\t(\\Seen)",
                "STORE 2 +FLAGS (\\Seen) ",
                "STORE 2 +FLAGS (\\Seen)\t",
                "STORE 0 +FLAGS (\\Seen)",
                "STORE 01 +FLAGS (\\Seen)",
                "STORE 1: +FLAGS (\\Seen)",
                "STORE 1,,2 +FLAGS (\\Seen)",
                "STORE 1,99 +FLAGS (\\Seen)",
                "STORE 99:* +FLAGS (\\Seen)",
                "UID STORE 0 +FLAGS (\\Seen)",
                "UID STORE 01 +FLAGS (\\Seen)",
                "UID STORE 4294967296 +FLAGS (\\Seen)",
                "UID STORE 2 + FLAGS (\\Seen)",
                "UID STORE 2 +FLAGS \\Recent",
                "UID STORE 2 +FLAGS {5}"
            };

            for (int i = 0; i < badCommands.length; i++) {
                String tag = "bad" + i;
                List<String> lines = clientA.command(tag, badCommands[i]);
                assertThat(lines)
                    .as("Expected single tagged BAD without continuation or EXPUNGE for: %s", badCommands[i])
                    .hasSize(1);
                assertThat(lines.get(0)).startsWith(tag + " BAD ");
                if (badCommands[i].startsWith("UID ")) {
                    assertThat(lines.get(0)).contains("UID STORE");
                }
            }

            // Stray CR before LF must also be rejected without desync
            clientA.sendRaw("cr1 STORE 2 +FLAGS \\Seen\rextra\n");
            assertThat(clientA.readUntilTag("cr1"))
                .singleElement().asString().startsWith("cr1 BAD ");

            // Connection remains synchronized, message 2 flags unchanged, pending EXPUNGE still deferred
            // (Session B's pre-expunge STORE 1 +FLAGS (\Deleted) update is flushed without EXPUNGE).
            assertThat(clientA.command("f1", "FETCH 2 (UID FLAGS)"))
                .containsExactly(
                    "* 2 FETCH (FLAGS () UID 2)",
                    "* 1 FETCH (FLAGS (\\Deleted))",
                    "f1 OK FETCH completed.");
            assertThat(clientA.command("n1", "NOOP"))
                .containsExactly(
                    "* 1 EXPUNGE",
                    "n1 OK NOOP completed.");
        }
    }

    @Test
    public void concurrentStoreAndExpungeStayThreadSafeAndConsistent() throws Exception {
        GreenMailUser user = greenMail.setUser("u@localhost", "u", "pwd");
        deliverMessages(user, 20);

        ConcurrencyTestSupport.runConcurrently(
            () -> {
                try (ImapTestClient client = ImapTestClient.connect(greenMail.getImap())) {
                    assertThat(client.readGreeting()).startsWith("* OK");
                    assertThat(client.lastLine("l", "LOGIN u pwd")).startsWith("l OK ");
                    assertThat(client.lastLine("s", "SELECT INBOX")).startsWith("s OK [READ-WRITE]");
                    for (int i = 1; i <= 10; i++) {
                        String uid = String.valueOf(i);
                        assertThat(client.lastLine("d" + i, "UID STORE " + uid + " +FLAGS (\\Deleted)"))
                            .startsWith("d" + i + " OK ");
                        assertThat(client.lastLine("e" + i, "UID EXPUNGE " + uid))
                            .startsWith("e" + i + " OK ");
                    }
                }
            },
            () -> {
                try (ImapTestClient client = ImapTestClient.connect(greenMail.getImap())) {
                    assertThat(client.readGreeting()).startsWith("* OK");
                    assertThat(client.lastLine("l", "LOGIN u pwd")).startsWith("l OK ");
                    assertThat(client.lastLine("s", "SELECT INBOX")).startsWith("s OK [READ-WRITE]");
                    for (int i = 1; i <= 15; i++) {
                        assertThat(client.lastLine("u" + i, "UID STORE 1:20 +FLAGS (\\Seen CustomA)"))
                            .startsWith("u" + i + " OK UID STORE completed.");
                        assertThat(client.lastLine("r" + i, "UID STORE 11:20 FLAGS (\\Flagged CustomB)"))
                            .startsWith("r" + i + " OK UID STORE completed.");
                    }
                }
            },
            () -> {
                try (ImapTestClient client = ImapTestClient.connect(greenMail.getImap())) {
                    assertThat(client.readGreeting()).startsWith("* OK");
                    assertThat(client.lastLine("l", "LOGIN u pwd")).startsWith("l OK ");
                    assertThat(client.lastLine("s", "SELECT INBOX")).startsWith("s OK [READ-WRITE]");
                    for (int i = 1; i <= 15; i++) {
                        List<String> lines = client.command("m" + i, "STORE 1:* +FLAGS.SILENT \\Answered");
                        assertThat(lines).last().asString().startsWith("m" + i + " OK STORE completed.");
                        assertThat(lines).noneMatch(l -> l.endsWith(" EXPUNGE"));
                    }
                }
            }
        );

        // Remaining messages 11..20 must all exist with consistent flags
        MailFolder inbox = greenMail.getManagers().getImapHostManager().getInbox(user);
        assertThat(inbox.getMessageCount()).isEqualTo(10);
        for (StoredMessage msg : inbox.getMessages()) {
            assertThat(msg.getUid()).isBetween(11L, 20L);
            assertThat(msg.getFlags().contains(Flags.Flag.FLAGGED)
                || msg.getFlags().contains(Flags.Flag.ANSWERED)).isTrue();
        }
    }

    @Test
    public void nullDetachedClosingAndFolderFailureGuards() throws Exception {
        ImapHostManager host = new ImapHostManagerImpl(new InMemoryStore());
        UserManager users = new UserManager(host);
        GreenMailUser user = users.createUser("u@localhost", "u", "pwd");
        MailFolder inbox = host.getInbox(user);
        inbox.store(GreenMailUtil.createTextEmail("u@localhost", "s@localhost", "sub", "body", ServerSetupTest.SMTP));

        StoreCommand storeCmd = new StoreCommand();
        UidCommand uidCmd = new UidCommand();
        uidCmd.setCommandFactory(new ImapCommandFactory());

        // 1. Selected folder is null -> tagged NO (never NPE or BAD)
        ImapSessionImpl nullSelectedSession = new ImapSessionImpl(host, users, null, "127.0.0.1");
        nullSelectedSession.setAuthenticated(user);
        assertThat(executeCommand(storeCmd, "t1", "1 +FLAGS (\\Seen)", nullSelectedSession))
            .isEqualTo("t1 NO STORE failed. No mailbox selected." + CRLF);
        assertThat(executeCommand(uidCmd, "t2", "STORE 1 +FLAGS (\\Seen)", nullSelectedSession))
            .isEqualTo("t2 NO UID STORE failed. No mailbox selected." + CRLF);

        // 2. Selected folder concurrently detached via deselect() -> tagged NO (never NPE)
        ImapSessionImpl detachedSession = new ImapSessionImpl(host, users, null, "127.0.0.1");
        detachedSession.setAuthenticated(user);
        detachedSession.setSelected(inbox, false);
        detachedSession.getSelected().deselect();
        assertThat(executeCommand(storeCmd, "t3", "1 +FLAGS (\\Seen)", detachedSession))
            .isEqualTo("t3 NO STORE failed. No mailbox selected." + CRLF);
        assertThat(executeCommand(uidCmd, "t4", "STORE 1 +FLAGS (\\Seen)", detachedSession))
            .isEqualTo("t4 NO UID STORE failed. No mailbox selected." + CRLF);

        // 3. Quitting handler -> produces no post-BYE output and does not mutate flags
        RecordingImapHandler quittingHandler = new RecordingImapHandler(users, host);
        quittingHandler.setQuitting(true);
        ImapSessionImpl quittingSession = new ImapSessionImpl(host, users, quittingHandler, "127.0.0.1");
        quittingSession.setAuthenticated(user);
        quittingSession.setSelected(inbox, false);
        assertThat(executeCommand(storeCmd, "t5", "1 +FLAGS (\\Seen)", quittingSession)).isEmpty();
        assertThat(inbox.getMessages().get(0).isSet(Flags.Flag.SEEN)).isFalse();
        quittingSession.deselect();

        // 4. Genuine backing storage FolderException (message still exists) -> tagged NO
        MailFolder failingFolder = new FailingSetFlagsFolder(inbox);
        ImapSessionImpl failingSession = new ImapSessionImpl(host, users, null, "127.0.0.1");
        failingSession.setAuthenticated(user);
        failingSession.setSelected(failingFolder, false);
        assertThat(executeCommand(storeCmd, "t6", "1 +FLAGS (\\Seen)", failingSession))
            .isEqualTo("t6 NO STORE failed. Storage backend unavailable" + CRLF);
        failingSession.deselect();
    }

    @Test
    public void jakartaMailSetFlagsInterop() throws Exception {
        GreenMailUser user = greenMail.setUser("u@localhost", "u", "pwd");
        deliverMessages(user, 2);

        try (Store store = greenMail.getImap().createStore()) {
            store.connect("u", "pwd");
            try (IMAPFolder inbox = (IMAPFolder) store.getFolder("INBOX")) {
                inbox.open(Folder.READ_WRITE);

                Flags flags = new Flags();
                flags.add(Flags.Flag.SEEN);
                flags.add(Flags.Flag.FLAGGED);
                flags.add("$Important");

                Message msg1 = inbox.getMessage(1);
                inbox.setFlags(new Message[]{msg1}, flags, true);
                assertThat(msg1.isSet(Flags.Flag.SEEN)).isTrue();
                assertThat(msg1.isSet(Flags.Flag.FLAGGED)).isTrue();
                assertThat(msg1.getFlags().contains("$Important")).isTrue();

                inbox.setFlags(new Message[]{msg1}, new Flags(Flags.Flag.FLAGGED), false);
                assertThat(msg1.isSet(Flags.Flag.FLAGGED)).isFalse();
                assertThat(msg1.isSet(Flags.Flag.SEEN)).isTrue();
                assertThat(msg1.getFlags().contains("$Important")).isTrue();
            }

            try (IMAPFolder readOnly = (IMAPFolder) store.getFolder("INBOX")) {
                readOnly.open(Folder.READ_ONLY);
                Message msg2 = readOnly.getMessage(2);
                assertThatThrownBy(() -> readOnly.setFlags(new Message[]{msg2}, new Flags(Flags.Flag.SEEN), true))
                    .isInstanceOf(IllegalStateException.class);
            }
        }
    }

    @Test
    public void jakartaMailUserKeywordsPersistInPermanentFlagsAndReplaceClearsKeyword() throws Exception {
        GreenMailUser user = greenMail.setUser("u@localhost", "u", "pwd");
        deliverMessages(user, 1);

        withOpenInbox(greenMail.getImap(), "u", "pwd", Folder.READ_WRITE, folder -> {
            assertThat(folder.getPermanentFlags().contains("MyKeyword")).isFalse();

            // 1) STORE +FLAGS registers keyword in folder permanent flags across reopen
            doOkCommand(folder, "STORE 1 +FLAGS (MyKeyword)");
            folder.close(false);
            folder.open(Folder.READ_WRITE);
            assertThat(folder.getPermanentFlags().contains("MyKeyword")).isTrue();
            assertThat(folder.getMessage(1).getFlags().contains("MyKeyword")).isTrue();

            // 2) Removing the keyword from all messages still retains it in folder permanent flags
            folder.setFlags(new int[]{1}, new Flags("MyKeyword"), false);
            assertThat(folder.getMessage(1).getFlags().contains("MyKeyword")).isFalse();
            folder.close(false);
            folder.open(Folder.READ_WRITE);
            assertThat(folder.getPermanentFlags().contains("MyKeyword")).isTrue();

            // 3) Re-add keyword, then replace form STORE FLAGS (\Seen) clears user keyword
            folder.setFlags(new int[]{1}, new Flags("MyKeyword"), true);
            assertThat(folder.getMessage(1).getFlags().contains("MyKeyword")).isTrue();
            doOkCommand(folder, "STORE 1 FLAGS (\\Seen)");
            folder.close(false);
            folder.open(Folder.READ_ONLY);

            Flags flags = folder.getMessage(1).getFlags();
            assertThat(flags.contains(Flags.Flag.SEEN)).isTrue();
            assertThat(flags.contains("MyKeyword")).isFalse();
        });
    }

    @Test
    public void storeReplaceFlagsPreservesRecentFlag() throws Exception {
        GreenMailUser user = greenMail.setUser("u@localhost", "u", "pwd");

        withOpenInbox(greenMail.getImap(), "u", "pwd", Folder.READ_WRITE, folder -> {
            // Deliver a message while INBOX is selected so \Recent is set and not yet reset
            deliverMessages(user, 1);

            MailFolder mailFolder = greenMail.getManagers().getImapHostManager().getInbox(user);
            assertThat(mailFolder.getMessages()).hasSize(1);
            assertThat(mailFolder.getMessages().get(0).isSet(Flags.Flag.RECENT)).isTrue();

            // Replace flags via STORE FLAGS (\Seen); \Recent must not be cleared before unsolicited RECENT reporting
            Response[] ret = doOkCommand(folder, "STORE 1 FLAGS (\\Seen)");
            assertThat(ret)
                .extracting(r -> r.toString().trim())
                .contains("* 1 RECENT");
        });
    }

    @Test
    public void storeAndUidStoreWildcardWhenMsnsAndUidsDiverge() throws Exception {
        GreenMailUser user = greenMail.setUser("u@localhost", "u", "pwd");
        deliverMessages(user, 5);
        MailFolder inbox = greenMail.getManagers().getImapHostManager().getInbox(user);

        withOpenInbox(greenMail.getImap(), "u", "pwd", Folder.READ_WRITE, folder -> {
            // Expunge first two messages so MSNs (1..3) and UIDs (3..5) diverge
            folder.setFlags(new int[]{1, 2}, new Flags(Flags.Flag.DELETED), true);
            folder.expunge();
            assertThat(folder.getMessageCount()).isEqualTo(3);
            long uid5 = folder.getUID(folder.getMessage(3));
            assertThat(uid5).isGreaterThan(3L);

            for (String command : new String[]{
                "STORE *",
                "STORE 3:*",
                "UID STORE *",
                "UID STORE 9999:*",
                "UID STORE *:9999"
            }) {
                doOkCommand(folder, "STORE 1:3 -FLAGS (\\Flagged)");
                Response[] ret = doOkCommand(folder, command + " +FLAGS (\\Flagged)");
                assertThat(ret).as(command).hasSize(2); // 1 untagged FETCH + tagged OK
                assertThat(ret[0]).as(command).isInstanceOf(FetchResponse.class);
                assertThat(((FetchResponse) ret[0]).getNumber()).as(command).isEqualTo(3);
                if (command.startsWith("UID ")) {
                    assertThat(((FetchResponse) ret[0]).getItem(UID.class).uid).as(command).isEqualTo(uid5);
                }
                assertThat(inbox.getMessages()).as(command)
                    .filteredOn(m -> m.isSet(Flags.Flag.FLAGGED))
                    .extracting(m -> m.getMimeMessage().getSubject())
                    .containsExactly("subject-5");
            }
        });
    }

    /**
     * Delegating {@link MailFolder} that simulates a storage failure in {@link #setFlags}
     * while the target message still exists.
     */
    private static final class FailingSetFlagsFolder implements MailFolder {
        private final MailFolder delegate;

        private FailingSetFlagsFolder(MailFolder delegate) {
            this.delegate = delegate;
        }

        @Override
        public void setFlags(Flags flags, boolean value, long uid, FolderListener silentListener, boolean addUid)
                throws FolderException {
            throw new FolderException("Storage backend unavailable");
        }

        @Override
        public void replaceFlags(Flags flags, long uid, FolderListener silentListener, boolean addUid)
                throws FolderException {
            throw new FolderException("Storage backend unavailable");
        }

        @Override
        public String getName() {
            return delegate.getName();
        }

        @Override
        public String getFullName() {
            return delegate.getFullName();
        }

        @Override
        public Flags getAvailableFlags() {
            return delegate.getAvailableFlags();
        }

        @Override
        public Flags getPermanentFlags() {
            return delegate.getPermanentFlags();
        }

        @Override
        public int getMessageCount() {
            return delegate.getMessageCount();
        }

        @Override
        public int getRecentCount(boolean reset) {
            return delegate.getRecentCount(reset);
        }

        @Override
        public long getUidValidity() {
            return delegate.getUidValidity();
        }

        @Override
        public int getFirstUnseen() {
            return delegate.getFirstUnseen();
        }

        @Override
        public int getUnseenCount() {
            return delegate.getUnseenCount();
        }

        @Override
        public boolean isSelectable() {
            return delegate.isSelectable();
        }

        @Override
        public long getUIDNext() {
            return delegate.getUIDNext();
        }

        @Override
        public long appendMessage(MimeMessage message, Flags flags, Date internalDate) {
            return delegate.appendMessage(message, flags, internalDate);
        }

        @Override
        public void deleteAllMessages() {
            delegate.deleteAllMessages();
        }

        @Override
        public void expunge() throws FolderException {
            delegate.expunge();
        }

        @Override
        public void expunge(IdRange[] idRanges) {
            delegate.expunge(idRanges);
        }

        @Override
        public void addListener(FolderListener listener) {
            delegate.addListener(listener);
        }

        @Override
        public void removeListener(FolderListener listener) {
            delegate.removeListener(listener);
        }

        @Override
        public void store(MovingMessage mail) throws Exception {
            delegate.store(mail);
        }

        @Override
        public void store(MimeMessage mail) throws Exception {
            delegate.store(mail);
        }

        @Override
        public StoredMessage getMessage(long uid) {
            return delegate.getMessage(uid);
        }

        @Override
        public long[] getMessageUids() {
            return delegate.getMessageUids();
        }

        @Override
        public long[] search(SearchTerm searchTerm) {
            return delegate.search(searchTerm);
        }

        @Override
        public long copyMessage(long uid, MailFolder toFolder) throws FolderException {
            return delegate.copyMessage(uid, toFolder);
        }

        @Override
        public long moveMessage(long uid, MailFolder toFolder) throws FolderException {
            return delegate.moveMessage(uid, toFolder);
        }

        @Override
        public int getMsn(long uid) throws FolderException {
            return delegate.getMsn(uid);
        }

        @Override
        public void signalDeletion() {
            delegate.signalDeletion();
        }

        @Override
        public List<StoredMessage> getMessages(MsgRangeFilter msgRangeFilter) {
            return delegate.getMessages(msgRangeFilter);
        }

        @Override
        public List<StoredMessage> getMessages() {
            return delegate.getMessages();
        }

        @Override
        public List<StoredMessage> getNonDeletedMessages() {
            return delegate.getNonDeletedMessages();
        }
    }
}
