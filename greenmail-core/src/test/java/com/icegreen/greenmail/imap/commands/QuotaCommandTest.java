package com.icegreen.greenmail.imap.commands;

import com.icegreen.greenmail.imap.ImapHostManager;
import com.icegreen.greenmail.imap.ImapHostManagerImpl;
import com.icegreen.greenmail.imap.ImapSessionImpl;
import com.icegreen.greenmail.imap.ImapSessionState;
import com.icegreen.greenmail.imap.RecordingImapHandler;
import com.icegreen.greenmail.junit.GreenMailRule;
import com.icegreen.greenmail.store.InMemoryStore;
import com.icegreen.greenmail.store.MailFolder;
import com.icegreen.greenmail.store.Store;
import com.icegreen.greenmail.test.ConcurrencyTestSupport;
import com.icegreen.greenmail.test.ImapTestClient;
import com.icegreen.greenmail.user.GreenMailUser;
import com.icegreen.greenmail.user.UserManager;
import com.icegreen.greenmail.util.ServerSetupTest;
import jakarta.mail.Flags;
import jakarta.mail.Quota;
import jakarta.mail.Session;
import jakarta.mail.internet.MimeMessage;
import org.eclipse.angus.mail.imap.IMAPStore;
import org.junit.Rule;
import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import static com.icegreen.greenmail.imap.commands.ImapCommandTestSupport.CRLF;
import static com.icegreen.greenmail.imap.commands.ImapCommandTestSupport.assertValidStates;
import static com.icegreen.greenmail.imap.commands.ImapCommandTestSupport.executeCommand;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Protocol, parsing, unit-calculation, hierarchy, concurrency, null-safety, and RFC 2087 /
 * RFC 3501 §§5.2, 7.4.1, 9 regression tests for IMAP {@code GETQUOTA}, {@code GETQUOTAROOT},
 * and {@code SETQUOTA}.
 */
public class QuotaCommandTest {

    @Rule
    public final GreenMailRule greenMail = new GreenMailRule(ServerSetupTest.IMAP);

    @Test
    public void stateMatrixCaseInsensitivityAndUidRejection() throws Exception {
        ImapCommandFactory factory = new ImapCommandFactory();
        for (String name : Arrays.asList("GETQUOTA", "GETQUOTAROOT", "SETQUOTA")) {
            ImapCommand cmd = factory.getCommand(name);
            assertValidStates(cmd, ImapSessionState.AUTHENTICATED, ImapSessionState.SELECTED);
            assertThat(cmd.validForState(null)).isFalse();
        }

        greenMail.setUser("u@localhost", "u", "pwd");

        try (ImapTestClient client = ImapTestClient.connect(greenMail.getImap())) {
            assertThat(client.readGreeting()).startsWith("* OK");

            // NON_AUTHENTICATED: all three commands rejected with tagged BAD
            assertThat(client.command("n1", "GETQUOTA \"\""))
                .singleElement().asString().startsWith("n1 BAD ");
            assertThat(client.command("n2", "GETQUOTAROOT INBOX"))
                .singleElement().asString().startsWith("n2 BAD ");
            assertThat(client.command("n3", "SETQUOTA \"\" (STORAGE 10)"))
                .singleElement().asString().startsWith("n3 BAD ");

            // AUTHENTICATED: all three commands succeed (case-insensitive)
            assertThat(client.lastLine("l1", "LOGIN u pwd")).startsWith("l1 OK ");
            assertThat(client.command("a1", "setquota \"\" (storage 100 messages 5)"))
                .containsExactly(
                    "* QUOTA \"\" (STORAGE 0 100 MESSAGES 0 5)",
                    "a1 OK SETQUOTA completed.");
            assertThat(client.command("a2", "getquota \"\""))
                .containsExactly(
                    "* QUOTA \"\" (STORAGE 0 100 MESSAGES 0 5)",
                    "a2 OK GETQUOTA completed.");
            assertThat(client.command("a3", "GetQuotaRoot inbox"))
                .containsExactly(
                    "* QUOTAROOT \"INBOX\" \"\"",
                    "* QUOTA \"\" (STORAGE 0 100 MESSAGES 0 5)",
                    "a3 OK GETQUOTAROOT completed.");

            // EXAMINE (read-only SELECTED): all three commands still allowed (AuthenticatedStateCommand)
            assertThat(client.lastLine("e1", "EXAMINE INBOX")).contains("[READ-ONLY]");
            assertThat(client.command("e2", "SETQUOTA \"INBOX\" (STORAGE 50)"))
                .containsExactly(
                    "* QUOTA \"INBOX\" (STORAGE 0 50)",
                    "e2 OK SETQUOTA completed.");
            assertThat(client.command("e3", "GETQUOTA \"INBOX\""))
                .containsExactly(
                    "* QUOTA \"INBOX\" (STORAGE 0 50)",
                    "e3 OK GETQUOTA completed.");
            assertThat(client.command("e4", "GETQUOTAROOT INBOX"))
                .containsExactly(
                    "* QUOTAROOT \"INBOX\" \"INBOX\" \"\"",
                    "* QUOTA \"INBOX\" (STORAGE 0 50)",
                    "* QUOTA \"\" (STORAGE 0 100 MESSAGES 0 5)",
                    "e4 OK GETQUOTAROOT completed.");

            // UID wrapper rejects all quota commands with tagged BAD
            assertThat(client.command("u1", "UID GETQUOTA \"\""))
                .singleElement().asString().startsWith("u1 BAD ");
            assertThat(client.command("u2", "UID GETQUOTAROOT INBOX"))
                .singleElement().asString().startsWith("u2 BAD ");
            assertThat(client.command("u3", "UID SETQUOTA \"\" ()"))
                .singleElement().asString().startsWith("u3 BAD ");
        }
    }

    @Test
    public void setQuotaEmptyListReplacesLimitsDuplicatesZeroMaxAndUnsupportedResources() throws Exception {
        greenMail.setUser("u@localhost", "u", "pwd");

        try (ImapTestClient client = ImapTestClient.connect(greenMail.getImap())) {
            assertThat(client.readGreeting()).startsWith("* OK");
            assertThat(client.lastLine("l1", "LOGIN u pwd")).startsWith("l1 OK ");

            // Duplicate resource in one SETQUOTA updates in place; 0 and Long.MAX_VALUE accepted
            assertThat(client.command("s1", "SETQUOTA \"INBOX\" (STORAGE 10 storage 0 MESSAGES " + Long.MAX_VALUE + ")"))
                .containsExactly(
                    "* QUOTA \"INBOX\" (STORAGE 0 0 MESSAGES 0 " + Long.MAX_VALUE + ")",
                    "s1 OK SETQUOTA completed.");

            // Re-setting with only MESSAGES discards previous STORAGE limit (RFC 2087 §4.1)
            assertThat(client.command("s2", "SETQUOTA \"INBOX\" (MESSAGES 42)"))
                .containsExactly(
                    "* QUOTA \"INBOX\" (MESSAGES 0 42)",
                    "s2 OK SETQUOTA completed.");

            // Unsupported resource returns tagged NO without dropping connection or altering prior quota
            assertThat(client.command("s3", "SETQUOTA \"INBOX\" (STORAGE 10 BOGUS 5)"))
                .singleElement().asString().startsWith("s3 NO SETQUOTA failed.");
            assertThat(client.command("g1", "GETQUOTA \"INBOX\""))
                .containsExactly(
                    "* QUOTA \"INBOX\" (MESSAGES 0 42)",
                    "g1 OK GETQUOTA completed.");

            // Empty resource list () removes all administrative limits (RFC 2087 §§4.1, 5.1)
            assertThat(client.command("s4", "SETQUOTA \"INBOX\" ()"))
                .containsExactly(
                    "* QUOTA \"INBOX\" ()",
                    "s4 OK SETQUOTA completed.");
            assertThat(client.command("g2", "GETQUOTA \"INBOX\""))
                .containsExactly(
                    "* QUOTA \"INBOX\" ()",
                    "g2 OK GETQUOTA completed.");
            assertThat(client.command("r1", "GETQUOTAROOT INBOX"))
                .containsExactly(
                    "* QUOTAROOT \"INBOX\" \"INBOX\"",
                    "* QUOTA \"INBOX\" ()",
                    "r1 OK GETQUOTAROOT completed.");

            // Exact astring quota roots preserve lowercase/ampersand/dots (not decoded as modified UTF-7)
            assertThat(client.command("s5", "SETQUOTA \"a&b.c\" (STORAGE 77)"))
                .containsExactly(
                    "* QUOTA \"a&b.c\" (STORAGE 0 77)",
                    "s5 OK SETQUOTA completed.");
            assertThat(client.command("g3", "GETQUOTA \"a&b.c\""))
                .containsExactly(
                    "* QUOTA \"a&b.c\" (STORAGE 0 77)",
                    "g3 OK GETQUOTA completed.");
            assertThat(client.command("s6", "SETQUOTA \"inbox\" (STORAGE 88)"))
                .containsExactly(
                    "* QUOTA \"inbox\" (STORAGE 0 88)",
                    "s6 OK SETQUOTA completed.");
            assertThat(client.command("g4", "GETQUOTA \"inbox\""))
                .containsExactly(
                    "* QUOTA \"inbox\" (STORAGE 0 88)",
                    "g4 OK GETQUOTA completed.");
            // Original "INBOX" root remains distinct
            assertThat(client.command("g5", "GETQUOTA \"INBOX\""))
                .containsExactly(
                    "* QUOTA \"INBOX\" ()",
                    "g5 OK GETQUOTA completed.");
        }
    }

    @Test
    public void storageUses1024OctetRfc822SizeAndHierarchySubtreeAggregation() throws Exception {
        GreenMailUser user = greenMail.setUser("u@localhost", "u", "pwd");

        try (ImapTestClient client = ImapTestClient.connect(greenMail.getImap())) {
            assertThat(client.readGreeting()).startsWith("* OK");
            assertThat(client.lastLine("l1", "LOGIN u pwd")).startsWith("l1 OK ");

            assertThat(client.lastLine("c1", "CREATE Work")).startsWith("c1 OK ");
            assertThat(client.lastLine("c2", "CREATE Work.Projects")).startsWith("c2 OK ");
            assertThat(client.lastLine("c3", "CREATE Projects")).startsWith("c3 OK ");
            assertThat(client.lastLine("c4", "CREATE Temp")).startsWith("c4 OK ");

            // Set quotas on default "", parent "Work", child "Work.Projects", unrelated "Projects", and "Temp"
            assertThat(client.lastLine("q1", "SETQUOTA \"\" (STORAGE 500 MESSAGES 50)")).startsWith("q1 OK ");
            assertThat(client.lastLine("q2", "SETQUOTA \"Work\" (STORAGE 200 MESSAGES 20)")).startsWith("q2 OK ");
            assertThat(client.lastLine("q3", "SETQUOTA \"Work.Projects\" (STORAGE 100 MESSAGES 10)")).startsWith("q3 OK ");
            assertThat(client.lastLine("q4", "SETQUOTA \"Projects\" (STORAGE 99 MESSAGES 9)")).startsWith("q4 OK ");
            assertThat(client.lastLine("q5", "SETQUOTA \"Temp\" (STORAGE 50 MESSAGES 5)")).startsWith("q5 OK ");
            assertThat(client.lastLine("q6", "SETQUOTA \".\" (STORAGE 10 MESSAGES 10)")).startsWith("q6 OK ");
            assertThat(client.lastLine("q7", "SETQUOTA \"..\" (STORAGE 10 MESSAGES 10)")).startsWith("q7 OK ");

            // Append two messages totaling exactly 1024 octets into INBOX -> 1 KiB (summed before dividing!)
            appendRawMessage(user, "INBOX", buildExactSizeMessage(512));
            appendRawMessage(user, "INBOX", buildExactSizeMessage(512));
            assertThat(client.command("g1", "GETQUOTA \"\""))
                .containsExactly(
                    "* QUOTA \"\" (STORAGE 1 500 MESSAGES 2 50)",
                    "g1 OK GETQUOTA completed.");

            // Append 1-octet-over-boundary message into Work.Projects (total across account = 1024 + 512 = 1536 -> 2 KiB)
            appendRawMessage(user, "Work.Projects", buildExactSizeMessage(512));
            assertThat(client.command("g2", "GETQUOTA \"Work.Projects\""))
                .containsExactly(
                    "* QUOTA \"Work.Projects\" (STORAGE 1 100 MESSAGES 1 10)",
                    "g2 OK GETQUOTA completed.");
            // Parent "Work" aggregates Work + Work.Projects
            assertThat(client.command("g3", "GETQUOTA \"Work\""))
                .containsExactly(
                    "* QUOTA \"Work\" (STORAGE 1 200 MESSAGES 1 20)",
                    "g3 OK GETQUOTA completed.");
            // Default "" aggregates INBOX + Work.Projects (1536 octets -> 2 KiB, 3 messages)
            assertThat(client.command("g4", "GETQUOTA \"\""))
                .containsExactly(
                    "* QUOTA \"\" (STORAGE 2 500 MESSAGES 3 50)",
                    "g4 OK GETQUOTA completed.");

            // Add a 1025-octet message directly to Work -> Work subtree = 1537 octets -> 2 KiB, 2 messages
            appendRawMessage(user, "Work", buildExactSizeMessage(1025));
            assertThat(client.command("g5", "GETQUOTA \"Work\""))
                .containsExactly(
                    "* QUOTA \"Work\" (STORAGE 2 200 MESSAGES 2 20)",
                    "g5 OK GETQUOTA completed.");

            // GETQUOTAROOT Work.Projects lists exact -> ancestor -> default, NEVER unrelated top-level "Projects"
            assertThat(client.command("r1", "GETQUOTAROOT Work.Projects"))
                .containsExactly(
                    "* QUOTAROOT \"Work.Projects\" \"Work.Projects\" \"Work\" \"\"",
                    "* QUOTA \"Work.Projects\" (STORAGE 1 100 MESSAGES 1 10)",
                    "* QUOTA \"Work\" (STORAGE 2 200 MESSAGES 2 20)",
                    "* QUOTA \"\" (STORAGE 3 500 MESSAGES 4 50)",
                    "r1 OK GETQUOTAROOT completed.");

            // GETQUOTA on dotted root returns ONLY that exact root (not parent or default)
            assertThat(client.command("g6", "GETQUOTA \"Work.Projects\""))
                .containsExactly(
                    "* QUOTA \"Work.Projects\" (STORAGE 1 100 MESSAGES 1 10)",
                    "g6 OK GETQUOTA completed.");

            // Bogus "." and ".." roots must NOT resolve to userRoot (usage stays 0)
            assertThat(client.command("g7", "GETQUOTA \".\""))
                .containsExactly(
                    "* QUOTA \".\" (STORAGE 0 10 MESSAGES 0 10)",
                    "g7 OK GETQUOTA completed.");
            assertThat(client.command("g8", "GETQUOTA \"..\""))
                .containsExactly(
                    "* QUOTA \"..\" (STORAGE 0 10 MESSAGES 0 10)",
                    "g8 OK GETQUOTA completed.");

            // Deleted mailbox quota root reports 0 usage cleanly
            assertThat(client.lastLine("d1", "DELETE Temp")).startsWith("d1 OK ");
            assertThat(client.command("g9", "GETQUOTA \"Temp\""))
                .containsExactly(
                    "* QUOTA \"Temp\" (STORAGE 0 50 MESSAGES 0 5)",
                    "g9 OK GETQUOTA completed.");
        }
    }

    @Test
    public void literalsEscapingModifiedUtf7NamespaceAndLineInjectionProtection() throws Exception {
        GreenMailUser user = greenMail.setUser("u@localhost", "u", "pwd");
        GreenMailUser other = greenMail.setUser("other@localhost", "other", "pwd");

        try (ImapTestClient client = ImapTestClient.connect(greenMail.getImap())) {
            assertThat(client.readGreeting()).startsWith("* OK");
            assertThat(client.lastLine("l1", "LOGIN u pwd")).startsWith("l1 OK ");

            // Create nested INBOX child, \Noselect parent, and modified UTF-7 mailbox (INBOX.ö -> INBOX.&APY-)
            assertThat(client.lastLine("c1", "CREATE INBOX.Sub")).startsWith("c1 OK ");
            assertThat(client.lastLine("c2", "CREATE Parent.Child")).startsWith("c2 OK ");
            assertThat(client.lastLine("c3", "CREATE \"INBOX.&APY-\"")).startsWith("c3 OK ");

            // Synchronizing literal {n} in SETQUOTA and GETQUOTA
            client.sendRaw("s1 SETQUOTA {5}" + CRLF);
            assertThat(client.readLine()).startsWith("+ OK");
            client.sendRaw("INBOX (STORAGE 123)" + CRLF);
            assertThat(client.readUntilTag("s1")).containsExactly(
                "* QUOTA \"INBOX\" (STORAGE 0 123)",
                "s1 OK SETQUOTA completed.");

            client.sendRaw("g1 GETQUOTA {5}" + CRLF);
            assertThat(client.readLine()).startsWith("+ OK");
            client.sendRaw("INBOX" + CRLF);
            assertThat(client.readUntilTag("g1")).containsExactly(
                "* QUOTA \"INBOX\" (STORAGE 0 123)",
                "g1 OK GETQUOTA completed.");

            // LITERAL+ {n+} with backslash, double-quote, CR, LF, and NUL -> safely escaped & sanitized
            String nastyRoot = "a\"b\\c\r\nd\0e";
            client.sendRaw("s2 SETQUOTA {" + nastyRoot.length() + "+}" + CRLF + nastyRoot + " (STORAGE 7)" + CRLF);
            assertThat(client.readUntilTag("s2")).containsExactly(
                "* QUOTA \"a\\\"b\\\\cde\" (STORAGE 0 7)",
                "s2 OK SETQUOTA completed.");

            // Atom with ']' (ASTRING-CHAR)
            assertThat(client.command("s3", "SETQUOTA [Gmail] (MESSAGES 9)"))
                .containsExactly(
                    "* QUOTA \"[Gmail]\" (MESSAGES 0 9)",
                    "s3 OK SETQUOTA completed.");
            assertThat(client.command("g2", "GETQUOTA [Gmail]"))
                .containsExactly(
                    "* QUOTA \"[Gmail]\" (MESSAGES 0 9)",
                    "g2 OK GETQUOTA completed.");

            // GETQUOTAROOT case-insensitive inbox.sub and own-namespace #mail.<user>.INBOX match "INBOX" root
            assertThat(client.command("r1", "GETQUOTAROOT inbox.sub"))
                .containsExactly(
                    "* QUOTAROOT \"inbox.sub\" \"INBOX\"",
                    "* QUOTA \"INBOX\" (STORAGE 0 123)",
                    "r1 OK GETQUOTAROOT completed.");
            String ownQualifiedInbox = "#mail." + user.getQualifiedMailboxName() + ".INBOX";
            assertThat(client.command("r2", "GETQUOTAROOT " + ownQualifiedInbox))
                .containsExactly(
                    "* QUOTAROOT \"" + ownQualifiedInbox + "\" \"INBOX\"",
                    "* QUOTA \"INBOX\" (STORAGE 0 123)",
                    "r2 OK GETQUOTAROOT completed.");

            // Modified UTF-7 mailbox round-trip in GETQUOTAROOT
            assertThat(client.command("r3", "GETQUOTAROOT \"INBOX.&APY-\""))
                .containsExactly(
                    "* QUOTAROOT \"INBOX.&APY-\" \"INBOX\"",
                    "* QUOTA \"INBOX\" (STORAGE 0 123)",
                    "r3 OK GETQUOTAROOT completed.");

            // \Noselect parent exists as mailbox name -> allowed by GETQUOTAROOT
            assertThat(client.command("r4", "GETQUOTAROOT Parent"))
                .containsExactly(
                    "* QUOTAROOT \"Parent\"",
                    "r4 OK GETQUOTAROOT completed.");

            // GETQUOTAROOT "" permitted for Jakarta Mail default root lookup
            assertThat(client.command("r5", "GETQUOTAROOT \"\""))
                .containsExactly(
                    "* QUOTAROOT \"\"",
                    "r5 OK GETQUOTAROOT completed.");

            // Malformed modified UTF-7 ("&", "&A") MUST NOT collapse to "" and bypass existence validation
            assertThat(client.command("r6", "GETQUOTAROOT \"&\""))
                .singleElement().asString().startsWith("r6 NO ");
            assertThat(client.command("r7", "GETQUOTAROOT \"&A\""))
                .singleElement().asString().startsWith("r7 NO ");

            // Non-existent mailbox, namespace/account roots, & cross-user isolation
            assertThat(client.command("r8", "GETQUOTAROOT NoSuchBox"))
                .singleElement().asString().startsWith("r8 NO ");
            assertThat(client.command("r9", "GETQUOTAROOT #mail." + other.getQualifiedMailboxName() + ".INBOX"))
                .singleElement().asString().startsWith("r9 NO ");
            assertThat(client.command("r10", "GETQUOTAROOT \"#mail\""))
                .singleElement().asString().startsWith("r10 NO ");
            assertThat(client.command("r11", "GETQUOTAROOT \"#mail." + user.getQualifiedMailboxName() + "\""))
                .singleElement().asString().startsWith("r11 NO ");

            // Unknown GETQUOTA root with CRLF stays single-line NO
            client.sendRaw("g3 GETQUOTA {9+}" + CRLF + "bad\r\nFAKE" + CRLF);
            List<String> noLines = client.readUntilTag("g3");
            assertThat(noLines).hasSize(1);
            assertThat(noLines.get(0)).startsWith("g3 NO GETQUOTA failed. No such quota root: ");
        }
    }

    @Test
    public void malformedSyntaxRejectedWithBadAndConnectionStaysSynchronized() throws Exception {
        greenMail.setUser("u@localhost", "u", "pwd");

        try (ImapTestClient client = ImapTestClient.connect(greenMail.getImap())) {
            assertThat(client.readGreeting()).startsWith("* OK");
            assertThat(client.lastLine("l1", "LOGIN u pwd")).startsWith("l1 OK ");

            List<String> badCommands = Arrays.asList(
                // GETQUOTA malformed
                "GETQUOTA",
                "GETQUOTA \"\" extra",
                "GETQUOTA \"\" ",
                "GETQUOTA\t\"\"",
                // GETQUOTAROOT malformed
                "GETQUOTAROOT",
                "GETQUOTAROOT INBOX extra",
                "GETQUOTAROOT INBOX ",
                "GETQUOTAROOT\tINBOX",
                // SETQUOTA malformed
                "SETQUOTA",
                "SETQUOTA \"\"",
                "SETQUOTA \"\"(STORAGE 10)",
                "SETQUOTA \"\" ( )",
                "SETQUOTA \"\" ( STORAGE 10)",
                "SETQUOTA \"\" (STORAGE 10 )",
                "SETQUOTA \"\" (STORAGE  10)",
                "SETQUOTA \"\" (STORAGE 10  MESSAGES 5)",
                "SETQUOTA \"\" (STORAGE)",
                "SETQUOTA \"\" (STORAGE 10 MESSAGES)",
                "SETQUOTA \"\" (STORAGE -5)",
                "SETQUOTA \"\" (STORAGE +5)",
                "SETQUOTA \"\" (STORAGE abc)",
                "SETQUOTA \"\" (STORAGE 99999999999999999999)",
                "SETQUOTA \"\" (STORAGE 9223372036854775808)",
                "SETQUOTA \"\" (\"STORAGE\" 10)",
                "SETQUOTA \"\" ({7}\r\nSTORAGE 10)",
                "SETQUOTA \"\" (STORAGE 10",
                "SETQUOTA \"\" (STORAGE 10) extra",
                "SETQUOTA \"\" (STORAGE 10) ",
                "SETQUOTA \"\" (STORAGE 10)x"
            );

            int idx = 0;
            for (String bad : badCommands) {
                String tag = "b" + (++idx);
                if (bad.contains("\r\n")) {
                    // Verify {7} inside resource name is rejected BEFORE emitting "+ OK"
                    client.sendRaw(tag + " SETQUOTA \"\" ({7}" + CRLF);
                    String resp = client.readLine();
                    assertThat(resp).as(bad).startsWith(tag + " BAD ");
                } else {
                    List<String> lines = client.command(tag, bad);
                    assertThat(lines).as(bad).hasSize(1);
                    assertThat(lines.get(0)).as(bad).startsWith(tag + " BAD ");
                }
            }

            // Excessive resource count (> 64) rejected with tagged BAD
            StringBuilder many = new StringBuilder("SETQUOTA \"\" (");
            for (int i = 0; i < 65; i++) {
                if (i > 0) {
                    many.append(' ');
                }
                many.append("STORAGE ").append(i);
            }
            many.append(')');
            assertThat(client.command("bmax", many.toString()))
                .singleElement().asString().startsWith("bmax BAD ");

            // Bare-LF malformed SETQUOTA must not swallow next pipelined command
            client.sendRaw("lf1 SETQUOTA \"\"\nlf2 SETQUOTA \"\" (STORAGE 10\nlf3 NOOP\r\n");
            assertThat(client.readLine()).startsWith("lf1 BAD ");
            assertThat(client.readLine()).startsWith("lf2 BAD ");
            assertThat(client.readLine()).isEqualTo("lf3 OK NOOP completed.");

            // Verify connection remains healthy
            assertThat(client.command("ok1", "NOOP")).containsExactly("ok1 OK NOOP completed.");
        }
    }

    @Test
    public void quotaDisabledDrainsLiteralPlusAndPreservesState() throws Exception {
        greenMail.setUser("u@localhost", "u", "pwd");
        greenMail.setQuotaSupported(false);

        try (ImapTestClient client = ImapTestClient.connect(greenMail.getImap())) {
            assertThat(client.readGreeting()).startsWith("* OK");
            assertThat(client.lastLine("l1", "LOGIN u pwd")).startsWith("l1 OK ");

            // Plain commands return tagged NO
            assertThat(client.command("d1", "GETQUOTA \"\""))
                .singleElement().asString().startsWith("d1 NO GETQUOTA failed. Quota is not supported");
            assertThat(client.command("d2", "GETQUOTAROOT INBOX"))
                .singleElement().asString().startsWith("d2 NO GETQUOTAROOT failed. Quota is not supported");
            assertThat(client.command("d3", "SETQUOTA \"\" (STORAGE 10)"))
                .singleElement().asString().startsWith("d3 NO SETQUOTA failed. Quota is not supported");

            // LITERAL+ payloads must still be consumed cleanly so subsequent commands stay synchronized
            client.sendRaw("d4 GETQUOTA {5+}" + CRLF + "INBOX" + CRLF);
            assertThat(client.readUntilTag("d4"))
                .singleElement().asString().startsWith("d4 NO GETQUOTA failed. Quota is not supported");

            client.sendRaw("d5 GETQUOTAROOT {5+}" + CRLF + "INBOX" + CRLF);
            assertThat(client.readUntilTag("d5"))
                .singleElement().asString().startsWith("d5 NO GETQUOTAROOT failed. Quota is not supported");

            client.sendRaw("d6 SETQUOTA {5+}" + CRLF + "INBOX (STORAGE 10)" + CRLF);
            assertThat(client.readUntilTag("d6"))
                .singleElement().asString().startsWith("d6 NO SETQUOTA failed. Quota is not supported");

            // Syntax errors still return BAD even when quota is disabled
            assertThat(client.command("d7", "SETQUOTA \"\" (STORAGE -1)"))
                .singleElement().asString().startsWith("d7 BAD ");

            // Connection remains synchronized and no quota was saved
            assertThat(client.command("ok1", "NOOP")).containsExactly("ok1 OK NOOP completed.");
            greenMail.setQuotaSupported(true);
            assertThat(client.command("g1", "GETQUOTA \"INBOX\""))
                .singleElement().asString().startsWith("g1 NO GETQUOTA failed. No such quota root: INBOX");
        }
    }

    @Test
    public void unsolicitedResponsesDeliveredAndRecentPreservedUnderExamine() throws Exception {
        GreenMailUser user = greenMail.setUser("u@localhost", "u", "pwd");
        appendRawMessage(user, "INBOX", buildExactSizeMessage(200));

        try (ImapTestClient observer = ImapTestClient.connect(greenMail.getImap());
             ImapTestClient actor = ImapTestClient.connect(greenMail.getImap())) {
            assertThat(observer.readGreeting()).startsWith("* OK");
            assertThat(actor.readGreeting()).startsWith("* OK");
            assertThat(observer.lastLine("l1", "LOGIN u pwd")).startsWith("l1 OK ");
            assertThat(actor.lastLine("l2", "LOGIN u pwd")).startsWith("l2 OK ");

            // Observer selects INBOX read-only (EXAMINE)
            assertThat(observer.lastLine("e1", "EXAMINE INBOX")).contains("[READ-ONLY]");

            // Another message arrives while observer is in EXAMINE
            appendRawMessage(user, "INBOX", buildExactSizeMessage(200));

            // SETQUOTA delivers unsolicited EXISTS and RECENT without resetting \Recent
            List<String> setLines = observer.command("q1", "SETQUOTA \"INBOX\" (MESSAGES 10)");
            assertThat(setLines).anyMatch(l -> l.equals("* QUOTA \"INBOX\" (MESSAGES 2 10)"));
            assertThat(setLines).anyMatch(l -> l.equals("* 2 EXISTS"));
            assertThat(setLines).anyMatch(l -> l.equals("* 2 RECENT"));
            assertThat(setLines.get(setLines.size() - 1)).isEqualTo("q1 OK SETQUOTA completed.");

            // Actor deletes + expunges message 1 -> observer receives EXPUNGE on GETQUOTA
            assertThat(actor.lastLine("s1", "SELECT INBOX")).contains("[READ-WRITE]");
            assertThat(actor.lastLine("st1", "STORE 1 +FLAGS.SILENT (\\Deleted)")).startsWith("st1 OK ");
            assertThat(actor.lastLine("ex1", "EXPUNGE")).startsWith("ex1 OK ");

            List<String> getLines = observer.command("q2", "GETQUOTA \"INBOX\"");
            assertThat(getLines).anyMatch(l -> l.equals("* QUOTA \"INBOX\" (MESSAGES 1 10)"));
            assertThat(getLines).anyMatch(l -> l.equals("* 1 EXPUNGE"));
            assertThat(getLines.get(getLines.size() - 1)).isEqualTo("q2 OK GETQUOTA completed.");

            // Another message arrives -> GETQUOTAROOT delivers EXISTS
            appendRawMessage(user, "INBOX", buildExactSizeMessage(200));
            List<String> qrLines = observer.command("q3", "GETQUOTAROOT INBOX");
            assertThat(qrLines).anyMatch(l -> l.equals("* QUOTAROOT \"INBOX\" \"INBOX\""));
            assertThat(qrLines).anyMatch(l -> l.equals("* QUOTA \"INBOX\" (MESSAGES 2 10)"));
            assertThat(qrLines).anyMatch(l -> l.equals("* 2 EXISTS"));
            assertThat(qrLines.get(qrLines.size() - 1)).isEqualTo("q3 OK GETQUOTAROOT completed.");
        }
    }

    @Test
    public void prefixUserIsolationAndDefensiveCopiesInStore() {
        InMemoryStore store = new InMemoryStore();

        Quota aliceQuota = new Quota("INBOX");
        aliceQuota.setResourceLimit("STORAGE", 100L);
        Quota alice2Quota = new Quota("INBOX");
        alice2Quota.setResourceLimit("STORAGE", 200L);
        Quota aliceCollision = new Quota("2INBOX");
        aliceCollision.setResourceLimit("MESSAGES", 7L);

        store.setQuota(aliceQuota, "alice");
        store.setQuota(alice2Quota, "alice2");
        store.setQuota(aliceCollision, "alice");

        // Mutating caller's Quota after setQuota must not mutate stored quota
        aliceQuota.resources[0].limit = 999L;

        Quota[] fetchedAlice = store.getQuota("INBOX", "alice", false);
        assertThat(fetchedAlice).hasSize(1);
        assertThat(fetchedAlice[0].resources[0].limit).isEqualTo(100L);
        // Mutating returned Quota must not affect subsequent reads
        fetchedAlice[0].resources[0].limit = 888L;
        assertThat(store.getQuota("INBOX", "alice", false)[0].resources[0].limit).isEqualTo(100L);

        // "alice" + "2INBOX" must NOT collide with "alice2" + "INBOX"
        Quota[] fetchedAlice2 = store.getQuota("INBOX", "alice2", false);
        assertThat(fetchedAlice2).hasSize(1);
        assertThat(fetchedAlice2[0].resources).hasSize(1);
        assertThat(fetchedAlice2[0].resources[0].name).isEqualTo("STORAGE");
        assertThat(fetchedAlice2[0].resources[0].limit).isEqualTo(200L);

        // Deleting "alice" quotas must NOT wipe "alice2" quotas
        store.deleteQuota("alice");
        assertThat(store.getQuota("INBOX", "alice", false)).isEmpty();
        assertThat(store.getQuota("2INBOX", "alice", false)).isEmpty();
        assertThat(store.getQuota("INBOX", "alice2", false)).hasSize(1);

        // Store-level validation
        assertThatThrownBy(() -> store.setQuota(null, "alice2")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> store.setQuota(alice2Quota, null)).isInstanceOf(IllegalArgumentException.class);
        Quota negative = new Quota("INBOX");
        negative.setResourceLimit("STORAGE", -1L);
        assertThatThrownBy(() -> store.setQuota(negative, "alice2")).isInstanceOf(IllegalArgumentException.class);
        Quota unsupported = new Quota("INBOX");
        unsupported.setResourceLimit("UNKNOWN", 10L);
        assertThatThrownBy(() -> store.setQuota(unsupported, "alice2")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    public void concurrentSetGetAndDeleteQuotaRemainThreadSafe() throws Exception {
        InMemoryStore store = new InMemoryStore();
        ImapHostManager host = new ImapHostManagerImpl(store);
        UserManager userManager = new UserManager(host);
        GreenMailUser user = userManager.createUser("c@localhost", "c", "pwd");
        String prefix = user.getQualifiedMailboxName();

        AtomicBoolean stop = new AtomicBoolean(false);
        ConcurrencyTestSupport.runConcurrently(
            () -> {
                for (int i = 0; i < 200; i++) {
                    Quota q = new Quota(i % 2 == 0 ? "INBOX" : "");
                    if (i % 3 != 0) {
                        q.setResourceLimit("STORAGE", 100L + i);
                        q.setResourceLimit("MESSAGES", 10L + i);
                    }
                    store.setQuota(q, prefix);
                }
                stop.set(true);
            },
            () -> {
                while (!stop.get()) {
                    Quota[] qs = store.getQuota("INBOX", prefix, true);
                    for (Quota q : qs) {
                        assertThat(q.resources).isNotNull();
                    }
                }
            },
            () -> {
                for (int i = 0; i < 40 && !stop.get(); i++) {
                    store.deleteQuota(prefix);
                    Thread.yield();
                }
            }
        );
    }

    @Test
    public void nullDependenciesReturnCleanTaggedNoWithoutNpe() {
        ImapCommandFactory factory = new ImapCommandFactory();
        ImapCommand getQuota = factory.getCommand("GETQUOTA");
        ImapCommand getQuotaRoot = factory.getCommand("GETQUOTAROOT");
        ImapCommand setQuota = factory.getCommand("SETQUOTA");

        // Null host & null user
        ImapSessionImpl noHostSession = new ImapSessionImpl(null, null, new RecordingImapHandler(), null);
        assertThat(executeCommand(getQuota, "t1", "\"\"", noHostSession)).startsWith("t1 NO ");
        assertThat(executeCommand(getQuotaRoot, "t2", "INBOX", noHostSession)).startsWith("t2 NO ");
        assertThat(executeCommand(setQuota, "t3", "\"\" ()", noHostSession)).startsWith("t3 NO ");

        // Authenticated user, but host == null
        InMemoryStore store = new InMemoryStore();
        ImapHostManager host = new ImapHostManagerImpl(store);
        UserManager userManager = new UserManager(host);
        GreenMailUser user = createUserQuietly(userManager, "n@localhost");

        ImapSessionImpl nullHostWithUser = new ImapSessionImpl(null, userManager, new RecordingImapHandler(), null);
        nullHostWithUser.setAuthenticated(user);
        assertThat(executeCommand(getQuota, "t4", "\"\"", nullHostWithUser)).startsWith("t4 NO ");
        assertThat(executeCommand(getQuotaRoot, "t5", "INBOX", nullHostWithUser)).startsWith("t5 NO ");
        assertThat(executeCommand(setQuota, "t6", "\"\" ()", nullHostWithUser)).startsWith("t6 NO ");

        // Host whose getStore() returns null
        ImapHostManager nullStoreHost = new ImapHostManagerImpl(store) {
            @Override
            public Store getStore() {
                return null;
            }
        };
        ImapSessionImpl nullStoreSession = new ImapSessionImpl(nullStoreHost, userManager, new RecordingImapHandler(), null);
        nullStoreSession.setAuthenticated(user);
        assertThat(executeCommand(getQuota, "t7", "\"\"", nullStoreSession)).startsWith("t7 NO ");
        assertThat(executeCommand(getQuotaRoot, "t8", "INBOX", nullStoreSession)).startsWith("t8 NO ");
        assertThat(executeCommand(setQuota, "t9", "\"\" ()", nullStoreSession)).startsWith("t9 NO ");

        // Direct appendQuota with null quota.resources emits empty "()" without NPE
        StringBuilder buf = new StringBuilder();
        new GetQuotaCommand().appendQuota(new Quota("INBOX"), buf);
        assertThat(buf.toString()).isEqualTo("QUOTA \"INBOX\" ()");
    }

    @Test
    public void jakartaMailRoundTripEmptyLimitsAndModifiedUtf7() throws Exception {
        greenMail.setUser("jm@localhost", "jm", "pwd");

        try (IMAPStore store = greenMail.getImap().createStore()) {
            store.connect("jm", "pwd");
            assertThat(store.getFolder("Work.ö").create(jakarta.mail.Folder.HOLDS_MESSAGES)).isTrue();

            Quota workQuota = new Quota("Work");
            workQuota.setResourceLimit("STORAGE", 10L);
            workQuota.setResourceLimit("MESSAGES", 5L);
            store.setQuota(workQuota);

            Quota[] fetched = store.getQuota("Work.ö");
            assertThat(fetched).hasSize(1);
            assertThat(fetched[0].quotaRoot).isEqualTo("Work");
            assertThat(fetched[0].resources).hasSize(2);

            // Clearing limits via empty Quota sends SETQUOTA "Work" ()
            store.setQuota(new Quota("Work"));
            Quota[] cleared = store.getQuota("Work");
            assertThat(cleared).hasSize(1);
            assertThat(cleared[0].quotaRoot).isEqualTo("Work");
            assertThat(cleared[0].resources).isEmpty();
        }
    }

    @Test
    public void getQuotaRejectsUnknownRootWithoutFallingBackToDefaultRoot() throws Exception {
        greenMail.setUser("u@localhost", "u", "pwd");

        try (ImapTestClient client = ImapTestClient.connect(greenMail.getImap())) {
            assertThat(client.readGreeting()).startsWith("* OK");
            assertThat(client.lastLine("l1", "LOGIN u pwd")).startsWith("l1 OK ");

            // Unknown quota root before any quotas exist
            assertThat(client.command("g0", "GETQUOTA \"unknown\""))
                .singleElement().asString()
                .contains("NO GETQUOTA failed. No such quota root: unknown");

            // Non-mailbox quota root with slash/hash round-trip
            assertThat(client.command("s0", "SETQUOTA \"#user/alice\" (STORAGE 510)"))
                .containsExactly("* QUOTA \"#user/alice\" (STORAGE 0 510)", "s0 OK SETQUOTA completed.");
            assertThat(client.command("g1", "GETQUOTA \"#user/alice\""))
                .containsExactly("* QUOTA \"#user/alice\" (STORAGE 0 510)", "g1 OK GETQUOTA completed.");

            // Set a quota on the default (empty) root
            assertThat(client.command("s1", "SETQUOTA \"\" (STORAGE 111)"))
                .containsExactly("* QUOTA \"\" (STORAGE 0 111)", "s1 OK SETQUOTA completed.");

            // GETQUOTA on an unknown root must be rejected, not answered with the default root's quota
            assertThat(client.command("g2", "GETQUOTA \"whatever\""))
                .singleElement().asString()
                .contains("NO GETQUOTA failed. No such quota root: whatever");

            // GETQUOTA on "" and GETQUOTAROOT INBOX still return the default root
            assertThat(client.command("g3", "GETQUOTA \"\""))
                .containsExactly("* QUOTA \"\" (STORAGE 0 111)", "g3 OK GETQUOTA completed.");
            assertThat(client.command("r1", "GETQUOTAROOT INBOX"))
                .containsExactly(
                    "* QUOTAROOT \"INBOX\" \"\"",
                    "* QUOTA \"\" (STORAGE 0 111)",
                    "r1 OK GETQUOTAROOT completed.");
        }
    }

    @Test
    public void getQuotaRootDoesNotInjectResponseLines() throws Exception {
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

    private void appendRawMessage(GreenMailUser user, String mailboxName, String rawMessage) throws Exception {
        MimeMessage mime = new MimeMessage((Session) null,
            new ByteArrayInputStream(rawMessage.getBytes(StandardCharsets.ISO_8859_1)));
        MailFolder folder = greenMail.getManagers().getImapHostManager().getFolder(user, mailboxName, true);
        folder.appendMessage(mime, new Flags(), null);
    }

    private static String buildExactSizeMessage(int targetOctets) {
        String header = "From: a@localhost\r\nTo: b@localhost\r\nSubject: s\r\n\r\n";
        int bodyLen = Math.max(0, targetOctets - header.length());
        char[] body = new char[bodyLen];
        Arrays.fill(body, 'x');
        return header + new String(body);
    }

    private static GreenMailUser createUserQuietly(UserManager userManager, String email) {
        try {
            return userManager.createUser(email, email, "pwd");
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }
}
