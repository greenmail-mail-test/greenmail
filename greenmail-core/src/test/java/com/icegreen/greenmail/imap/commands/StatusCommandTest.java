package com.icegreen.greenmail.imap.commands;

import com.icegreen.greenmail.imap.ImapConstants;
import com.icegreen.greenmail.imap.ImapHostManagerImpl;
import com.icegreen.greenmail.imap.ImapSessionImpl;
import com.icegreen.greenmail.imap.ImapSessionState;
import com.icegreen.greenmail.junit.GreenMailRule;
import com.icegreen.greenmail.store.InMemoryStore;
import com.icegreen.greenmail.store.MailFolder;
import com.icegreen.greenmail.test.ConcurrencyTestSupport;
import com.icegreen.greenmail.test.ImapTestClient;
import com.icegreen.greenmail.user.GreenMailUser;
import com.icegreen.greenmail.user.UserManager;
import com.icegreen.greenmail.util.GreenMailUtil;
import com.icegreen.greenmail.util.ServerSetupTest;
import jakarta.mail.Folder;
import org.eclipse.angus.mail.imap.IMAPFolder;
import org.eclipse.angus.mail.imap.IMAPStore;
import org.junit.Rule;
import org.junit.Test;

import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static com.icegreen.greenmail.imap.commands.ImapCommandTestSupport.CRLF;
import static com.icegreen.greenmail.imap.commands.ImapCommandTestSupport.assertValidStates;
import static com.icegreen.greenmail.imap.commands.ImapCommandTestSupport.executeCommand;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Protocol, state, wire-parsing, quoting, {@code \Noselect}, wildcard, unsolicited-response,
 * concurrency, null-safety, and Jakarta Mail tests for {@code STATUS} (RFC 3501 §§6.3.10, 7.2.4).
 */
public class StatusCommandTest {
    private static final Pattern FULL_STATUS_PATTERN = Pattern.compile(
        "^\\* STATUS \"INBOX\" \\(MESSAGES (\\d+) RECENT (\\d+) UIDNEXT (\\d+) UIDVALIDITY (\\d+) UNSEEN (\\d+)\\)$"
    );

    @Rule
    public final GreenMailRule greenMail = new GreenMailRule(ServerSetupTest.SMTP_IMAP);

    @Test
    public void stateEnforcementCaseInsensitivityAndUidRejection() throws Exception {
        greenMail.setUser("foo@localhost", "pwd");

        ImapCommand cmd = new ImapCommandFactory().getCommand(StatusCommand.NAME);
        assertValidStates(cmd, ImapSessionState.AUTHENTICATED, ImapSessionState.SELECTED);
        assertThat(cmd.validForState(null)).isFalse();

        try (ImapTestClient client = ImapTestClient.connect(greenMail.getImap())) {
            client.readGreeting();

            // Rejected in NON_AUTHENTICATED state with tagged BAD
            assertThat(client.command("n1", "STATUS INBOX (MESSAGES)"))
                .containsExactly("n1 BAD Command STATUS not valid in this state");

            assertThat(client.lastLine("l0", "LOGIN foo@localhost pwd")).startsWith("l0 OK ");

            // Case-insensitive command dispatch in AUTHENTICATED state
            assertThat(client.command("a1", "sTaTuS INBOX (MESSAGES)")).containsExactly(
                "* STATUS \"INBOX\" (MESSAGES 0)",
                "a1 OK STATUS completed."
            );

            // Valid in SELECT (READ-WRITE) and EXAMINE (READ-ONLY); UID STATUS rejected with BAD
            for (String selectCmd : new String[]{"SELECT INBOX", "EXAMINE INBOX"}) {
                assertThat(client.lastLine("sel", selectCmd)).startsWith("sel OK ");
                assertThat(client.lastLine("u1", "UID STATUS INBOX (MESSAGES)")).startsWith("u1 BAD ");
                assertThat(client.command("s1", "sTaTuS INBOX (MESSAGES)")).containsExactly(
                    "* STATUS \"INBOX\" (MESSAGES 0)",
                    "s1 OK STATUS completed."
                );
            }
        }
    }

    @Test
    public void reportsAccurateStatusItemsAndPreservesRecentFlag() throws Exception {
        GreenMailUser user = greenMail.setUser("foo@localhost", "pwd");
        MailFolder inbox = greenMail.getManagers().getImapHostManager().getInbox(user);
        long initialUidValidity = inbox.getUidValidity();

        try (ImapTestClient client = ImapTestClient.connect(greenMail.getImap())) {
            client.readGreeting();
            assertThat(client.lastLine("l0", "LOGIN foo@localhost pwd")).startsWith("l0 OK ");

            // Empty mailbox status (case-insensitive, reversed order, duplicates collapsed)
            assertThat(client.command("st0", "STATUS INBOX (unseen uidvalidity uidnext recent messages MESSAGES)"))
                .containsExactly(
                    "* STATUS \"INBOX\" (MESSAGES 0 RECENT 0 UIDNEXT 1 UIDVALIDITY " + initialUidValidity + " UNSEEN 0)",
                    "st0 OK STATUS completed."
                );

            // Deliver 3 messages
            for (int i = 1; i <= 3; i++) {
                GreenMailUtil.sendTextEmail("foo@localhost", "sender@localhost",
                    "msg " + i, "body " + i, greenMail.getSmtp().getServerSetup());
            }
            assertThat(greenMail.waitForIncomingEmail(3)).isTrue();

            // Repeated STATUS must report RECENT 3 and MUST NOT clear \Recent (RFC 3501 §6.3.10)
            String expectedAll = "* STATUS \"INBOX\" (MESSAGES 3 RECENT 3 UIDNEXT 4 UIDVALIDITY "
                + initialUidValidity + " UNSEEN 3)";
            assertThat(client.command("st1", "STATUS INBOX (MESSAGES RECENT UIDNEXT UIDVALIDITY UNSEEN)"))
                .containsExactly(expectedAll, "st1 OK STATUS completed.");
            assertThat(client.command("st2", "STATUS INBOX (RECENT)"))
                .containsExactly("* STATUS \"INBOX\" (RECENT 3)", "st2 OK STATUS completed.");

            // EXAMINE confirms \Recent was preserved and is still 3; SELECT claims \Recent
            List<String> examineLines = client.command("ex1", "EXAMINE INBOX");
            assertThat(examineLines).contains("* 3 RECENT");
            List<String> selectLines = client.command("sel1", "SELECT INBOX");
            assertThat(selectLines).contains("* 3 RECENT").contains("* OK [UNSEEN 1] Message 1 is the first unseen");

            // Mark msg 2 \Seen and msg 3 \Deleted (still unexpunged):
            // msg 1 unseen, msg 2 seen, msg 3 unseen+\Deleted
            // -> SELECT [UNSEEN 1] (first unseen MSN) vs STATUS UNSEEN 2 (total unseen count)
            assertThat(client.lastLine("f1", "STORE 2 +FLAGS (\\Seen)")).startsWith("f1 OK ");
            assertThat(client.lastLine("f2", "STORE 3 +FLAGS (\\Deleted)")).startsWith("f2 OK ");
            assertThat(client.lastLine("cl1", "CLOSE")).startsWith("cl1 OK ");
            // CLOSE expunged msg 3 (\Deleted): now 2 messages remain (msg 1 unseen, msg 2 seen), UIDNEXT stays 4
            assertThat(client.command("st3", "STATUS INBOX (MESSAGES RECENT UIDNEXT UIDVALIDITY UNSEEN)"))
                .containsExactly(
                    "* STATUS \"INBOX\" (MESSAGES 2 RECENT 0 UIDNEXT 4 UIDVALIDITY " + initialUidValidity + " UNSEEN 1)",
                    "st3 OK STATUS completed."
                );

            // Re-add two unseen messages (UIDs 4 and 5) after msg 3 was expunged (total now 4 messages in INBOX)
            GreenMailUtil.sendTextEmail("foo@localhost", "sender@localhost",
                "msg 4", "body 4", greenMail.getSmtp().getServerSetup());
            GreenMailUtil.sendTextEmail("foo@localhost", "sender@localhost",
                "msg 5", "body 5", greenMail.getSmtp().getServerSetup());
            assertThat(greenMail.waitForIncomingEmail(4)).isTrue();

            assertThat(client.lastLine("sel2", "SELECT INBOX")).startsWith("sel2 OK ");
            assertThat(client.lastLine("f3", "STORE 1 +FLAGS (\\Seen)")).startsWith("f3 OK ");
            // Also flag msg 3 \Deleted without expunging: still counted in MESSAGES and UNSEEN
            assertThat(client.lastLine("f4", "STORE 3 +FLAGS (\\Deleted)")).startsWith("f4 OK ");

            // Verify SELECT reports [UNSEEN 3] (first unseen MSN) while STATUS reports UNSEEN 2 (count)
            List<String> examineAfter = client.command("ex2", "EXAMINE INBOX");
            assertThat(examineAfter).contains("* OK [UNSEEN 3] Message 3 is the first unseen");
            assertThat(client.command("st4", "STATUS INBOX (MESSAGES UNSEEN UIDNEXT)"))
                .containsExactly(
                    "* STATUS \"INBOX\" (MESSAGES 4 UIDNEXT 6 UNSEEN 2)",
                    "st4 OK STATUS completed."
                );

            // Recreated mailbox gets strictly greater UIDVALIDITY reported by STATUS
            assertThat(client.lastLine("cr1", "CREATE Recycle")).startsWith("cr1 OK ");
            MailFolder recycle1 = greenMail.getManagers().getImapHostManager().getFolder(user, "Recycle");
            long uidVal1 = recycle1.getUidValidity();
            assertThat(client.command("st5", "STATUS Recycle (UIDVALIDITY UIDNEXT)"))
                .containsExactly(
                    "* STATUS \"Recycle\" (UIDNEXT 1 UIDVALIDITY " + uidVal1 + ")",
                    "st5 OK STATUS completed."
                );
            assertThat(client.lastLine("dl1", "DELETE Recycle")).startsWith("dl1 OK ");
            assertThat(client.lastLine("cr2", "CREATE Recycle")).startsWith("cr2 OK ");
            MailFolder recycle2 = greenMail.getManagers().getImapHostManager().getFolder(user, "Recycle");
            long uidVal2 = recycle2.getUidValidity();
            assertThat(uidVal2).isGreaterThan(uidVal1);
            assertThat(client.command("st6", "STATUS Recycle (UIDVALIDITY)"))
                .containsExactly(
                    "* STATUS \"Recycle\" (UIDVALIDITY " + uidVal2 + ")",
                    "st6 OK STATUS completed."
                );
        }
    }

    @Test
    public void mailboxAstringFormsQuotingUtf7AndNoLineInjection() throws Exception {
        GreenMailUser user = greenMail.setUser("foo@localhost", "pwd");
        String qualifiedInbox = ImapConstants.USER_NAMESPACE + "." + user.getQualifiedMailboxName() + ".INBOX";

        try (ImapTestClient client = ImapTestClient.connect(greenMail.getImap())) {
            client.readGreeting();
            assertThat(client.lastLine("l0", "LOGIN foo@localhost pwd")).startsWith("l0 OK ");

            // INBOX case-insensitivity -> canonical "INBOX"
            assertThat(client.command("i1", "STATUS inbox (MESSAGES)")).containsExactly(
                "* STATUS \"INBOX\" (MESSAGES 0)",
                "i1 OK STATUS completed."
            );
            assertThat(client.command("i2", "STATUS \"InBoX\" (MESSAGES)")).containsExactly(
                "* STATUS \"INBOX\" (MESSAGES 0)",
                "i2 OK STATUS completed."
            );

            // Own-namespace qualified mailbox name
            assertThat(client.command("q1", "STATUS \"" + qualifiedInbox + "\" (MESSAGES)")).containsExactly(
                "* STATUS \"" + qualifiedInbox + "\" (MESSAGES 0)",
                "q1 OK STATUS completed."
            );

            // Unquoted atom containing ']' (ASTRING-CHAR)
            assertThat(client.lastLine("c1", "CREATE [Gmail]")).startsWith("c1 OK ");
            assertThat(client.command("s1", "STATUS [Gmail] (MESSAGES)")).containsExactly(
                "* STATUS \"[Gmail]\" (MESSAGES 0)",
                "s1 OK STATUS completed."
            );

            // Quoted spaces, escaped quote, and escaped backslash
            assertThat(client.lastLine("c2", "CREATE \"My \\\"Quoted\\\" \\\\Box\"")).startsWith("c2 OK ");
            assertThat(client.command("s2", "STATUS \"My \\\"Quoted\\\" \\\\Box\" (MESSAGES)")).containsExactly(
                "* STATUS \"My \\\"Quoted\\\" \\\\Box\" (MESSAGES 0)",
                "s2 OK STATUS completed."
            );

            // Modified UTF-7 non-ASCII ("Täst" -> "T&AOQ-st") and literal ampersand ("a&b" -> "a&-b")
            assertThat(client.lastLine("c3", "CREATE \"T&AOQ-st\"")).startsWith("c3 OK ");
            assertThat(client.command("s3", "STATUS \"T&AOQ-st\" (MESSAGES)")).containsExactly(
                "* STATUS \"T&AOQ-st\" (MESSAGES 0)",
                "s3 OK STATUS completed."
            );
            assertThat(client.lastLine("c4", "CREATE \"a&-b\"")).startsWith("c4 OK ");
            assertThat(client.command("s4", "STATUS \"a&-b\" (MESSAGES)")).containsExactly(
                "* STATUS \"a&-b\" (MESSAGES 0)",
                "s4 OK STATUS completed."
            );

            // Synchronizing literal {n} with "+ OK" and LITERAL+ {n+}
            assertThat(client.lastLine("c5", "CREATE Work.Sub")).startsWith("c5 OK ");
            client.sendLine("sl1 STATUS {8}");
            assertThat(client.readLine()).isEqualTo("+ OK");
            client.sendLine("Work.Sub (MESSAGES)");
            assertThat(client.readUntilTag("sl1")).containsExactly(
                "* STATUS \"Work.Sub\" (MESSAGES 0)",
                "sl1 OK STATUS completed."
            );

            client.sendRaw("pl1 STATUS {8+}" + CRLF + "Work.Sub (MESSAGES)" + CRLF);
            assertThat(client.readUntilTag("pl1")).containsExactly(
                "* STATUS \"Work.Sub\" (MESSAGES 0)",
                "pl1 OK STATUS completed."
            );

            // Mailbox created with a CR/LF literal must be encoded via modified UTF-7 (&AA0ACg-)
            // so * STATUS stays on a single line and cannot forge response lines.
            client.sendRaw("c6 CREATE {8+}" + CRLF + "foo" + CRLF + "bar" + CRLF);
            assertThat(client.lastLine("c6")).startsWith("c6 OK ");
            client.sendRaw("s6 STATUS {8+}" + CRLF + "foo" + CRLF + "bar (MESSAGES)" + CRLF);
            List<String> crlfLines = client.readUntilTag("s6");
            assertThat(crlfLines).containsExactly(
                "* STATUS \"foo&AA0ACg-bar\" (MESSAGES 0)",
                "s6 OK STATUS completed."
            );
        }
    }

    @Test
    public void rejectsNonExistentNoSelectWildcardsAndCrossUserMailboxes() throws Exception {
        GreenMailUser alice = greenMail.setUser("alice@localhost", "pwd");
        GreenMailUser bob = greenMail.setUser("bob@localhost", "pwd");
        String aliceNs = ImapConstants.USER_NAMESPACE + "." + alice.getQualifiedMailboxName();
        String bobNs = ImapConstants.USER_NAMESPACE + "." + bob.getQualifiedMailboxName();

        try (ImapTestClient client = ImapTestClient.connect(greenMail.getImap())) {
            client.readGreeting();
            assertThat(client.lastLine("l0", "LOGIN alice@localhost pwd")).startsWith("l0 OK ");
            assertThat(client.lastLine("sel", "SELECT INBOX")).startsWith("sel OK ");

            // Non-existent, invalid delimiters, malformed modified UTF-7, roots, and cross-user -> NO
            String[] noMailboxes = {
                "\"DoesNotExist\"",
                "\"\"",
                "\"#mail\"",
                "\"" + aliceNs + "\"",
                "\"" + bobNs + ".INBOX\"",
                "\"" + bobNs.toUpperCase() + ".inbox\"",
                "\"#mail.." + bob.getQualifiedMailboxName() + "..INBOX\"",
                "\"#other.foo\"",
                "\"INBOX.\"",
                "\".INBOX\"",
                "\"INBOX..Sub\"",
                "\"&\"",
                "\"&A\"",
                "\"*\"",
                "\"%\"",
                "\"INB*\""
            };
            int n = 1;
            for (String mbox : noMailboxes) {
                String tag = "no" + n++;
                List<String> resp = client.command(tag, "STATUS " + mbox + " (MESSAGES)");
                assertThat(resp).as("STATUS %s", mbox).hasSize(1);
                assertThat(resp.get(0)).as("STATUS %s", mbox).startsWith(tag + " NO STATUS failed. No such mailbox");
            }

            // \Noselect intermediate parent created by CREATE Parent.Child must be rejected with NO
            assertThat(client.lastLine("c1", "CREATE Parent.Child")).startsWith("c1 OK ");
            assertThat(client.command("ns1", "STATUS Parent (MESSAGES)")).containsExactly(
                "ns1 NO STATUS failed. Mailbox is not selectable"
            );
            // Child is selectable -> OK
            assertThat(client.command("ns2", "STATUS Parent.Child (MESSAGES)")).containsExactly(
                "* STATUS \"Parent.Child\" (MESSAGES 0)",
                "ns2 OK STATUS completed."
            );
            // Upgrading Parent to selectable allows STATUS
            assertThat(client.lastLine("c2", "CREATE Parent")).startsWith("c2 OK ");
            assertThat(client.command("ns3", "STATUS Parent (MESSAGES)")).containsExactly(
                "* STATUS \"Parent\" (MESSAGES 0)",
                "ns3 OK STATUS completed."
            );
            // Downgrading Parent back to \Noselect via DELETE rejects STATUS again
            assertThat(client.lastLine("d1", "DELETE Parent")).startsWith("d1 OK ");
            assertThat(client.command("ns4", "STATUS Parent (MESSAGES)")).containsExactly(
                "ns4 NO STATUS failed. Mailbox is not selectable"
            );

            // Quoted wildcard only matches a literal mailbox of that exact name (no wildcard expansion)
            assertThat(client.lastLine("c3", "CREATE \"*\"")).startsWith("c3 OK ");
            assertThat(client.command("wc1", "STATUS \"*\" (MESSAGES)")).containsExactly(
                "* STATUS \"*\" (MESSAGES 0)",
                "wc1 OK STATUS completed."
            );

            // Failed STATUS commands must NOT have deselected INBOX
            assertThat(client.lastLine("chk", "CHECK")).startsWith("chk OK ");
        }
    }

    @Test
    public void malformedSyntaxReturnsBadWithoutDesync() throws Exception {
        greenMail.setUser("foo@localhost", "pwd");

        try (ImapTestClient client = ImapTestClient.connect(greenMail.getImap())) {
            client.readGreeting();
            assertThat(client.lastLine("l0", "LOGIN foo@localhost pwd")).startsWith("l0 OK ");

            String[] invalidCommands = {
                "STATUS",
                "STATUS INBOX",
                "STATUS INBOX ()",
                "STATUS INBOX ( )",
                "STATUS INBOX ( MESSAGES)",
                "STATUS INBOX (MESSAGES )",
                "STATUS INBOX (MESSAGES  UNSEEN)",
                "STATUS INBOX (MESSAGES",
                "STATUS INBOX (MESSAGES UNSEEN",
                "STATUS INBOX (",
                "STATUS INBOX MESSAGES",
                "STATUS INBOX MESSAGES)",
                "STATUS INBOX ((MESSAGES))",
                "STATUS INBOX (MESSAGES))",
                "STATUS INBOX (MESSAGES)EXTRA",
                "STATUS INBOX (MESSAGES) EXTRA",
                "STATUS INBOX (MESSAGES) (UNSEEN)",
                "STATUS INBOX (MESSAGES) ",
                "STATUS INBOX (UNKNOWN)",
                "STATUS INBOX (MESSAGES BOGUS)",
                "STATUS INBOX (\"MESSAGES\")",
                "STATUS INBOX ({8}" + CRLF + "MESSAGES)",
                "STATUS INBOX (MESSAGES\tUNSEEN)",
                "STATUS \"INBOX\"(MESSAGES)",
                "STATUS INBOX(MESSAGES)",
                "STATUS * (MESSAGES)",
                "STATUS % (MESSAGES)"
            };

            int n = 1;
            for (String badCmd : invalidCommands) {
                String tag = "b" + n++;
                // Send raw for embedded-CRLF case so we verify no "+ OK" continuation is emitted
                if (badCmd.contains(CRLF)) {
                    String firstLine = badCmd.substring(0, badCmd.indexOf(CRLF));
                    client.sendLine(tag + " " + firstLine);
                    List<String> lines = client.readUntilTag(tag);
                    assertThat(lines).as(badCmd).hasSize(1);
                    assertThat(lines.get(0)).as(badCmd).startsWith(tag + " BAD ");
                } else {
                    List<String> lines = client.command(tag, badCmd);
                    assertThat(lines).as(badCmd).hasSize(1);
                    assertThat(lines.get(0)).as(badCmd)
                        .startsWith(tag + " BAD ")
                        .contains("Command should be '<tag> STATUS <mailbox> (<status-data-item>+)'");
                }
                // Connection must stay synchronized after every BAD response
                assertThat(client.command("ok" + n, "NOOP")).containsExactly("ok" + n + " OK NOOP completed.");
            }

            // Glued LITERAL+ mailbox + "(" without space
            client.sendRaw("gl1 STATUS {5+}" + CRLF + "INBOX(MESSAGES)" + CRLF);
            assertThat(client.readUntilTag("gl1")).singleElement().asString().startsWith("gl1 BAD ");

            // Stray CR before EOL
            client.sendRaw("cr1 STATUS INBOX (MESSAGES)\rEXTRA" + CRLF);
            assertThat(client.readUntilTag("cr1")).singleElement().asString().startsWith("cr1 BAD ");

            // Overlong status item (> MAX_TOKEN_LENGTH) rejected cleanly without desync
            String overlongItem = "A".repeat(CommandParser.MAX_TOKEN_LENGTH + 1);
            assertThat(client.command("ol1", "STATUS INBOX (" + overlongItem + ")"))
                .singleElement().asString().startsWith("ol1 BAD ");
            assertThat(client.command("okFinal", "NOOP")).containsExactly("okFinal OK NOOP completed.");
        }
    }

    @Test
    public void deliversUnsolicitedResponsesInSelectedAndExamineModes() throws Exception {
        greenMail.setUser("foo@localhost", "pwd");

        try (ImapTestClient client1 = ImapTestClient.connect(greenMail.getImap());
             ImapTestClient client2 = ImapTestClient.connect(greenMail.getImap())) {
            client1.readGreeting();
            client2.readGreeting();
            assertThat(client1.lastLine("l1", "LOGIN foo@localhost pwd")).startsWith("l1 OK ");
            assertThat(client2.lastLine("l2", "LOGIN foo@localhost pwd")).startsWith("l2 OK ");
            assertThat(client1.lastLine("c1", "CREATE Other")).startsWith("c1 OK ");

            // Deliver 1 message to INBOX and append 1 message to Other (remains \Recent in Other)
            GreenMailUtil.sendTextEmail("foo@localhost", "sender@localhost",
                "m1", "body1", greenMail.getSmtp().getServerSetup());
            assertThat(greenMail.waitForIncomingEmail(1)).isTrue();
            client2.sendRaw("ap1 APPEND Other {13+}" + CRLF + "Subject: x\r\n\r\n" + CRLF);
            assertThat(client2.lastLine("ap1")).startsWith("ap1 OK ");

            // Client1 SELECTs INBOX; client2 flags & expunges msg 1, then a new message m2 arrives
            // (so client2's EXPUNGE does not claim m2's \Recent flag before client1 sees it)
            assertThat(client1.lastLine("sel1", "SELECT INBOX")).startsWith("sel1 OK ");
            assertThat(client2.lastLine("sel2", "SELECT INBOX")).startsWith("sel2 OK ");
            assertThat(client2.lastLine("fl2", "STORE 1 +FLAGS (\\Flagged \\Deleted)")).startsWith("fl2 OK ");
            assertThat(client2.lastLine("ex2", "EXPUNGE")).startsWith("ex2 OK ");
            GreenMailUtil.sendTextEmail("foo@localhost", "sender@localhost",
                "m2", "body2", greenMail.getSmtp().getServerSetup());
            assertThat(greenMail.waitForIncomingEmail(2)).isTrue();

            // Client1 runs STATUS Other (MESSAGES RECENT): receives * STATUS "Other", plus
            // unsolicited EXISTS/RECENT/FETCH/EXPUNGE for selected INBOX, while Other keeps \Recent
            List<String> statusResp = client1.command("st1", "STATUS Other (MESSAGES RECENT)");
            assertThat(statusResp).contains(
                "* STATUS \"Other\" (MESSAGES 1 RECENT 1)",
                "* 2 EXISTS",
                "* 1 RECENT",
                "* 1 EXPUNGE",
                "st1 OK STATUS completed."
            );
            assertThat(statusResp).anyMatch(l -> l.startsWith("* 1 FETCH (FLAGS (") && l.contains("\\Flagged"));

            // Other's \Recent was NOT cleared
            assertThat(client1.command("st2", "STATUS Other (RECENT)")).containsExactly(
                "* STATUS \"Other\" (RECENT 1)",
                "st2 OK STATUS completed."
            );

            // In EXAMINE (read-only) mode on INBOX, unsolicited RECENT on INBOX must preserve \Recent
            assertThat(client1.lastLine("ex1", "EXAMINE INBOX")).startsWith("ex1 OK ");
            GreenMailUtil.sendTextEmail("foo@localhost", "sender@localhost",
                "m3", "body3", greenMail.getSmtp().getServerSetup());
            assertThat(greenMail.waitForIncomingEmail(3)).isTrue();

            List<String> examineStatus = client1.command("st3", "STATUS Other (MESSAGES)");
            assertThat(examineStatus).contains(
                "* STATUS \"Other\" (MESSAGES 1)",
                "* 2 EXISTS",
                "* 1 RECENT",
                "st3 OK STATUS completed."
            );
            // INBOX's newly arrived message still has \Recent=1 (verified on client1 without clearing \Recent)
            assertThat(client1.command("st4", "STATUS INBOX (RECENT)")).containsExactly(
                "* STATUS \"INBOX\" (RECENT 1)",
                "st4 OK STATUS completed."
            );
        }
    }

    @Test
    public void concurrentStatusDuringDeliveriesRemainsConsistent() throws Exception {
        greenMail.setUser("foo@localhost", "pwd");

        final int deliveries = 15;
        ConcurrencyTestSupport.runConcurrently(
            () -> {
                for (int i = 0; i < deliveries; i++) {
                    GreenMailUtil.sendTextEmail("foo@localhost", "sender@localhost",
                        "concurrent " + i, "body", greenMail.getSmtp().getServerSetup());
                }
            },
            () -> runStatusPollingLoop("r1", 25),
            () -> runStatusPollingLoop("r2", 25)
        );
        assertThat(greenMail.waitForIncomingEmail(deliveries)).isTrue();
    }

    private void runStatusPollingLoop(String prefix, int iterations) throws Exception {
        try (ImapTestClient client = ImapTestClient.connect(greenMail.getImap())) {
            client.readGreeting();
            assertThat(client.lastLine(prefix + "l", "LOGIN foo@localhost pwd")).startsWith(prefix + "l OK ");
            long lastUidNext = 1L;
            long expectedUidValidity = -1L;

            for (int i = 0; i < iterations; i++) {
                String tag = prefix + "s" + i;
                List<String> lines = client.command(tag, "STATUS INBOX (MESSAGES RECENT UIDNEXT UIDVALIDITY UNSEEN)");
                assertThat(lines).hasSize(2);
                assertThat(lines.get(1)).isEqualTo(tag + " OK STATUS completed.");

                Matcher m = FULL_STATUS_PATTERN.matcher(lines.get(0));
                assertThat(m.matches()).as("STATUS line: %s", lines.get(0)).isTrue();
                int messages = Integer.parseInt(m.group(1));
                int recent = Integer.parseInt(m.group(2));
                long uidNext = Long.parseLong(m.group(3));
                long uidValidity = Long.parseLong(m.group(4));
                int unseen = Integer.parseInt(m.group(5));

                assertThat(recent).isBetween(0, messages);
                assertThat(unseen).isBetween(0, messages);
                assertThat(uidNext).isGreaterThanOrEqualTo(lastUidNext);
                lastUidNext = uidNext;
                if (expectedUidValidity < 0) {
                    assertThat(uidValidity).isPositive();
                    expectedUidValidity = uidValidity;
                } else {
                    assertThat(uidValidity).isEqualTo(expectedUidValidity);
                }
            }
        }
    }

    @Test
    public void nullHostAndNullUserReturnNoInsteadOfNpe() {
        StatusCommand cmd = new StatusCommand();
        ImapHostManagerImpl host = new ImapHostManagerImpl(new InMemoryStore());
        UserManager userManager = new UserManager(host);

        // Null host
        ImapSessionImpl noHostSession = new ImapSessionImpl(null, userManager, null, "127.0.0.1");
        noHostSession.setAuthenticated(greenMail.setUser("foo@localhost", "pwd"));
        String noHostOut = executeCommand(cmd, "t1", "INBOX (MESSAGES)", noHostSession);
        assertThat(noHostOut).isEqualTo("t1 NO STATUS failed. Mail store unavailable" + CRLF);

        // Null user
        ImapSessionImpl noUserSession = new ImapSessionImpl(host, userManager, null, "127.0.0.1");
        noUserSession.setAuthenticated(null);
        String noUserOut = executeCommand(cmd, "t2", "INBOX (MESSAGES)", noUserSession);
        assertThat(noUserOut).isEqualTo("t2 NO STATUS failed. No authenticated user" + CRLF);
    }

    @Test
    public void jakartaMailClosedFolderStatusQueriesWorkAndPreserveRecent() throws Exception {
        greenMail.setUser("foo@localhost", "pwd");
        GreenMailUtil.sendTextEmail("foo@localhost", "sender@localhost",
            "one", "body1", greenMail.getSmtp().getServerSetup());
        GreenMailUtil.sendTextEmail("foo@localhost", "sender@localhost",
            "two", "body2", greenMail.getSmtp().getServerSetup());
        assertThat(greenMail.waitForIncomingEmail(2)).isTrue();

        try (IMAPStore store = greenMail.getImap().createStore()) {
            store.connect("foo@localhost", "pwd");
            IMAPFolder inbox = (IMAPFolder) store.getFolder("INBOX");

            // Querying a closed IMAPFolder uses IMAP STATUS under the hood
            assertThat(inbox.isOpen()).isFalse();
            assertThat(inbox.getMessageCount()).isEqualTo(2);
            assertThat(inbox.getUnreadMessageCount()).isEqualTo(2);
            assertThat(inbox.getNewMessageCount()).isEqualTo(2);
            assertThat(inbox.getUIDNext()).isEqualTo(3L);
            long uidValidity = inbox.getUIDValidity();
            assertThat(uidValidity).isPositive();

            // Repeated STATUS query on closed folder still sees \Recent=2, and opening READ_WRITE sees 2
            assertThat(inbox.getNewMessageCount()).isEqualTo(2);
            inbox.open(Folder.READ_WRITE);
            try {
                assertThat(inbox.getNewMessageCount()).isEqualTo(2);
                assertThat(inbox.getUIDValidity()).isEqualTo(uidValidity);
                assertThat(inbox.getUIDNext()).isEqualTo(3L);
            } finally {
                inbox.close(false);
            }
        }
    }
}
