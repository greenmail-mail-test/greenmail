package com.icegreen.greenmail.imap.commands;

import com.icegreen.greenmail.foedus.util.MsgRangeFilter;
import com.icegreen.greenmail.imap.ImapConstants;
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
import jakarta.mail.FolderNotFoundException;
import jakarta.mail.Message;
import jakarta.mail.Store;
import jakarta.mail.internet.MimeMessage;
import jakarta.mail.search.SearchTerm;
import org.eclipse.angus.mail.imap.AppendUID;
import org.eclipse.angus.mail.imap.IMAPFolder;
import org.eclipse.angus.mail.imap.protocol.BASE64MailboxEncoder;
import org.junit.Rule;
import org.junit.Test;

import java.nio.charset.StandardCharsets;
import java.util.Date;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static com.icegreen.greenmail.imap.commands.ImapCommandTestSupport.CRLF;
import static com.icegreen.greenmail.imap.commands.ImapCommandTestSupport.assertValidStates;
import static com.icegreen.greenmail.imap.commands.ImapCommandTestSupport.executeCommand;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Protocol, concurrency, null-safety, and Jakarta Mail tests for IMAP {@code COPY} and
 * {@code UID COPY} (RFC 3501 §§6.4.7, 6.4.8, 7.2.2, 7.4.1, 9; RFC 4315 §3 {@code COPYUID}).
 */
public class CopyCommandTest {

    private static final Pattern COPYUID_PATTERN =
        Pattern.compile("\\[COPYUID (\\d+) ([0-9,:]+) ([0-9,:]+)]");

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
        ImapCommand cmd = factory.getCommand("COPY");
        assertValidStates(cmd, ImapSessionState.SELECTED);
        assertThat(cmd.validForState(null)).isFalse();

        greenMail.setUser("u@localhost", "u", "pwd");

        try (ImapTestClient client = ImapTestClient.connect(greenMail.getImap())) {
            assertThat(client.readGreeting()).startsWith("* OK");

            // NON_AUTHENTICATED state: COPY and UID COPY rejected with tagged BAD
            assertThat(client.command("n1", "COPY 1 Archive"))
                .singleElement().asString().startsWith("n1 BAD ");
            assertThat(client.command("n2", "UID COPY 1 Archive"))
                .singleElement().asString().startsWith("n2 BAD ");

            // AUTHENTICATED state: still rejected with tagged BAD
            assertThat(client.lastLine("l1", "LOGIN u pwd")).startsWith("l1 OK ");
            assertThat(client.command("a1", "COPY 1 Archive"))
                .singleElement().asString().startsWith("a1 BAD ");
            assertThat(client.command("a2", "UID COPY 1 Archive"))
                .singleElement().asString().startsWith("a2 BAD ");
        }
    }

    @Test
    public void copyAndUidCopyPreserveFlagsKeywordsInternalDateContentAndSetRecent() throws Exception {
        GreenMailUser user = greenMail.setUser("u@localhost", "u", "pwd");
        ImapHostManager host = greenMail.getManagers().getImapHostManager();
        MailFolder archive = host.createMailbox(user, "Archive");

        String rawMsg1 = "From: alice@example.com\r\n"
            + "To: u@localhost\r\n"
            + "Subject: Preserved Copy 1\r\n"
            + "Message-ID: <copy-msg-1@example.com>\r\n"
            + "Content-Type: text/plain; charset=UTF-8\r\n"
            + "\r\n"
            + "Hello copied body 1\r\n";
        byte[] rawBytes1 = rawMsg1.getBytes(StandardCharsets.UTF_8);

        String rawMsg2 = "From: bob@example.com\r\n"
            + "To: u@localhost\r\n"
            + "Subject: Unseen Copy 2\r\n"
            + "Message-ID: <copy-msg-2@example.com>\r\n"
            + "\r\n"
            + "Hello copied body 2\r\n";
        byte[] rawBytes2 = rawMsg2.getBytes(StandardCharsets.UTF_8);

        try (ImapTestClient client = ImapTestClient.connect(greenMail.getImap())) {
            assertThat(client.readGreeting()).startsWith("* OK");
            assertThat(client.lastLine("l1", "LOGIN u pwd")).startsWith("l1 OK ");

            // Append message 1 with explicit flags (system + custom keywords) and explicit INTERNALDATE
            client.sendRaw("ap1 APPEND INBOX (\\Seen \\Flagged \\Answered \\Draft $Forwarded custom_kw) "
                + "\"15-May-2020 10:20:30 +0000\" {" + rawBytes1.length + "+}" + CRLF);
            client.sendRaw(rawMsg1 + CRLF);
            assertThat(client.lastLine("ap1")).startsWith("ap1 OK [APPENDUID ");

            // Append message 2 without \Seen to verify COPY does not implicitly set \Seen
            client.sendRaw("ap2 APPEND INBOX (\\Deleted) \"01-Jan-2021 00:00:00 +0000\" {"
                + rawBytes2.length + "+}" + CRLF);
            client.sendRaw(rawMsg2 + CRLF);
            assertThat(client.lastLine("ap2")).startsWith("ap2 OK [APPENDUID ");

            assertThat(client.lastLine("s1", "SELECT INBOX")).startsWith("s1 OK [READ-WRITE]");
            String origInternalDate1 = extractInternalDate(client.command("fd1", "FETCH 1 (INTERNALDATE)"));
            String origInternalDate2 = extractInternalDate(client.command("fd2", "FETCH 2 (INTERNALDATE)"));

            // Case-insensitive COPY and UID COPY
            assertThat(client.command("c1", "cOpY 1 Archive"))
                .containsExactly("c1 OK [COPYUID " + archive.getUidValidity() + " 1 1] COPY completed.");
            assertThat(client.command("c2", "uId cOpY 2 Archive"))
                .containsExactly("c2 OK [COPYUID " + archive.getUidValidity() + " 2 2] UID COPY completed.");

            // COPY must not implicitly mark message 2 \Seen in INBOX
            assertThat(client.command("sf2", "FETCH 2 (FLAGS)"))
                .containsExactly("* 2 FETCH (FLAGS (\\Deleted))", "sf2 OK FETCH completed.");

            // Mutating source flags after COPY must not affect copies in Archive
            assertThat(client.lastLine("st1", "STORE 1 FLAGS.SILENT ()")).startsWith("st1 OK ");

            // Selecting Archive shows 2 EXISTS, 2 RECENT (RFC 3501 §6.4.7), and both custom keywords
            List<String> selectArchive = client.command("s2", "SELECT Archive");
            assertThat(selectArchive).contains("* 2 EXISTS", "* 2 RECENT");
            assertThat(selectArchive).anySatisfy(line -> {
                assertThat(line).startsWith("* FLAGS (");
                assertThat(line).contains("$Forwarded", "custom_kw");
            });

            // Verify copied flags, INTERNALDATE, Message-ID, and body
            assertThat(client.command("af1", "FETCH 1 (FLAGS INTERNALDATE)"))
                .anySatisfy(line -> {
                    assertThat(line).contains("FLAGS (\\Answered \\Draft \\Flagged \\Seen $Forwarded custom_kw)");
                    assertThat(line).contains("INTERNALDATE " + origInternalDate1);
                });
            assertThat(client.command("af2", "FETCH 2 (FLAGS INTERNALDATE)"))
                .anySatisfy(line -> {
                    assertThat(line).contains("FLAGS (\\Deleted)");
                    assertThat(line).contains("INTERNALDATE " + origInternalDate2);
                });

            List<StoredMessage> archiveMsgs = archive.getMessages();
            assertThat(archiveMsgs).hasSize(2);
            assertThat(archiveMsgs.get(0).getMimeMessage().getMessageID()).isEqualTo("<copy-msg-1@example.com>");
            assertThat(archiveMsgs.get(0).getMimeMessage().getSubject()).isEqualTo("Preserved Copy 1");
            assertThat(GreenMailUtil.getBody(archiveMsgs.get(0).getMimeMessage())).contains("Hello copied body 1");
            assertThat(archiveMsgs.get(1).getMimeMessage().getMessageID()).isEqualTo("<copy-msg-2@example.com>");

            // Mutating destination copy flags must not affect source in INBOX
            assertThat(client.lastLine("st2", "STORE 2 +FLAGS.SILENT (\\Seen)")).startsWith("st2 OK ");
            assertThat(client.lastLine("s3", "SELECT INBOX")).startsWith("s3 OK [READ-WRITE]");
            assertThat(client.command("sf2b", "FETCH 2 (FLAGS)"))
                .containsExactly("* 2 FETCH (FLAGS (\\Deleted))", "sf2b OK FETCH completed.");
        }
    }

    @Test
    public void sequenceSetsRangesWildcardsAndUidSemantics() throws Exception {
        GreenMailUser user = greenMail.setUser("u@localhost", "u", "pwd");
        deliverMessages(user, 5);
        ImapHostManager host = greenMail.getManagers().getImapHostManager();
        MailFolder archive = host.createMailbox(user, "Archive");
        host.createMailbox(user, "EmptyBox");

        try (ImapTestClient client = ImapTestClient.connect(greenMail.getImap())) {
            assertThat(client.readGreeting()).startsWith("* OK");
            assertThat(client.lastLine("l1", "LOGIN u pwd")).startsWith("l1 OK ");
            assertThat(client.lastLine("s1", "SELECT INBOX")).startsWith("s1 OK [READ-WRITE]");

            // Expunge UIDs 2 and 4 so surviving messages have non-contiguous UIDs 1, 3, 5 (MSNs 1, 2, 3)
            assertThat(client.lastLine("d1", "STORE 2,4 +FLAGS.SILENT (\\Deleted)")).startsWith("d1 OK ");
            assertThat(client.lastLine("e1", "EXPUNGE")).startsWith("e1 OK ");

            // Reverse & overlapping range coalesced in ascending UID order with non-contiguous source UIDs
            assertThat(client.command("c1", "COPY 3:1,2,* Archive"))
                .containsExactly("c1 OK [COPYUID " + archive.getUidValidity() + " 1,3,5 1:3] COPY completed.");
            assertThat(archive.getMessages())
                .extracting(m -> m.getMimeMessage().getSubject())
                .containsExactly("subject-1", "subject-3", "subject-5");

            // UID COPY with reverse/overlapping set, divergent UID lower bound (uid > max MSN 3), and high:* / *:high
            assertThat(client.command("u1", "UID COPY 5:3,3 Archive"))
                .containsExactly("u1 OK [COPYUID " + archive.getUidValidity() + " 3,5 4:5] UID COPY completed.");
            assertThat(client.command("u2", "UID COPY 999:* Archive"))
                .containsExactly("u2 OK [COPYUID " + archive.getUidValidity() + " 5 6] UID COPY completed.");
            assertThat(client.command("u3", "UID COPY *:999 Archive"))
                .containsExactly("u3 OK [COPYUID " + archive.getUidValidity() + " 5 7] UID COPY completed.");
            assertThat(client.command("u3b", "UID COPY 4:* Archive"))
                .containsExactly("u3b OK [COPYUID " + archive.getUidValidity() + " 5 8] UID COPY completed.");
            assertThat(client.command("u3c", "UID COPY * Archive"))
                .containsExactly("u3c OK [COPYUID " + archive.getUidValidity() + " 5 9] UID COPY completed.");
            assertThat(client.command("c2", "COPY * Archive"))
                .containsExactly("c2 OK [COPYUID " + archive.getUidValidity() + " 5 10] COPY completed.");
            assertThat(client.command("c3", "COPY 3:* Archive"))
                .containsExactly("c3 OK [COPYUID " + archive.getUidValidity() + " 5 11] COPY completed.");

            // Non-matching valid 32-bit UIDs return OK without COPYUID
            assertThat(client.command("u4", "UID COPY 2,4,999,4294967295 Archive"))
                .containsExactly("u4 OK UID COPY completed.");
            assertThat(archive.getMessageCount()).isEqualTo(11);

            // Out-of-range MSN rejected with BAD atomically (even if destination does not exist)
            assertThat(client.command("b1", "COPY 1,99 Archive"))
                .singleElement().asString().startsWith("b1 BAD ");
            assertThat(client.command("b2", "COPY 99:* Archive"))
                .singleElement().asString().startsWith("b2 BAD ");
            assertThat(client.command("b3", "COPY 99 MissingBox"))
                .singleElement().asString().startsWith("b3 BAD ");
            assertThat(archive.getMessageCount()).isEqualTo(11);

            // Empty mailbox: non-UID COPY * and 1 return BAD; UID COPY * and 1:* return OK without COPYUID
            assertThat(client.lastLine("s2", "SELECT EmptyBox")).startsWith("s2 OK [READ-WRITE]");
            assertThat(client.command("eb1", "COPY * Archive"))
                .singleElement().asString().startsWith("eb1 BAD ");
            assertThat(client.command("eb2", "COPY 1 Archive"))
                .singleElement().asString().startsWith("eb2 BAD ");
            assertThat(client.command("eu1", "UID COPY * Archive"))
                .containsExactly("eu1 OK UID COPY completed.");
            assertThat(client.command("eu2", "UID COPY 1:* Archive"))
                .containsExactly("eu2 OK UID COPY completed.");
            assertThat(archive.getMessageCount()).isEqualTo(11);
        }
    }

    @Test
    public void copyAllowedUnderExamineReadOnlyAndCopyToSelf() throws Exception {
        GreenMailUser user = greenMail.setUser("u@localhost", "u", "pwd");
        deliverMessages(user, 2);
        ImapHostManager host = greenMail.getManagers().getImapHostManager();
        MailFolder inbox = host.getInbox(user);
        MailFolder archive = host.createMailbox(user, "Archive");

        try (ImapTestClient clientA = ImapTestClient.connect(greenMail.getImap());
             ImapTestClient clientB = ImapTestClient.connect(greenMail.getImap())) {
            assertThat(clientA.readGreeting()).startsWith("* OK");
            assertThat(clientB.readGreeting()).startsWith("* OK");
            assertThat(clientA.lastLine("a1", "LOGIN u pwd")).startsWith("a1 OK ");
            assertThat(clientB.lastLine("b1", "LOGIN u pwd")).startsWith("b1 OK ");

            // EXAMINE INBOX (read-only): COPY to another mailbox succeeds without clearing \Recent
            assertThat(clientA.lastLine("a2", "EXAMINE INBOX")).startsWith("a2 OK [READ-ONLY]");
            assertThat(clientA.command("a3", "COPY 1 Archive"))
                .containsExactly("a3 OK [COPYUID " + archive.getUidValidity() + " 1 1] COPY completed.");
            assertThat(clientA.command("a4", "UID COPY 2 Archive"))
                .containsExactly("a4 OK [COPYUID " + archive.getUidValidity() + " 2 2] UID COPY completed.");
            assertThat(archive.getMessageCount()).isEqualTo(2);

            // COPY to self while EXAMINEd: succeeds, emits EXISTS + RECENT, and preserves \Recent on all 3
            List<String> selfExamineCopy = clientA.command("a5", "COPY 1 INBOX");
            assertThat(selfExamineCopy).containsExactly(
                "* 3 EXISTS",
                "* 3 RECENT",
                "a5 OK [COPYUID " + inbox.getUidValidity() + " 1 3] COPY completed.");

            // Session B SELECTs INBOX -> sees all 3 messages still marked \Recent (EXAMINE preserved them)
            List<String> selectB = clientB.command("b2", "SELECT INBOX");
            assertThat(selectB).contains("* 3 EXISTS", "* 3 RECENT");

            // Session B (SELECT read-write) copies 1:2 to self -> no infinite loop, claims \Recent on copies
            List<String> selfSelectCopy = clientB.command("b3", "COPY 1:2 INBOX");
            assertThat(selfSelectCopy).containsExactly(
                "* 5 EXISTS",
                "* 2 RECENT",
                "b3 OK [COPYUID " + inbox.getUidValidity() + " 1:2 4:5] COPY completed.");
            assertThat(inbox.getMessageCount()).isEqualTo(5);

            // Session A sees 5 EXISTS and 0 RECENT because Session B already claimed \Recent
            assertThat(clientA.command("a6", "NOOP")).containsExactly(
                "* 5 EXISTS",
                "* 0 RECENT",
                "a6 OK NOOP completed.");
        }
    }

    @Test
    public void destinationTryCreateNoSelectAndMailboxNameForms() throws Exception {
        GreenMailUser user = greenMail.setUser("u@localhost", "u", "pwd");
        GreenMailUser other = greenMail.setUser("other@localhost", "other", "pwd");
        deliverMessages(user, 1);
        ImapHostManager host = greenMail.getManagers().getImapHostManager();
        MailFolder inbox = host.getInbox(user);

        // Create implicit \Noselect parent "NoSelectParent" and downgraded \Noselect parent "Downgraded"
        host.createMailbox(user, "NoSelectParent.Child");
        host.createMailbox(user, "Downgraded");
        host.createMailbox(user, "Downgraded.Child");
        host.deleteMailbox(user, "Downgraded");

        // Special-name selectable destinations
        MailFolder bracketBox = host.createMailbox(user, "[Gmail]");
        MailFolder quotedBox = host.createMailbox(user, "Work \"2026\" \\Box");
        MailFolder litBox = host.createMailbox(user, "LitDest");
        MailFolder utf7Box = host.createMailbox(user, "日本語");
        String encodedUtf7 = BASE64MailboxEncoder.encode("日本語");

        try (ImapTestClient client = ImapTestClient.connect(greenMail.getImap())) {
            assertThat(client.readGreeting()).startsWith("* OK");
            assertThat(client.lastLine("l1", "LOGIN u pwd")).startsWith("l1 OK ");
            assertThat(client.lastLine("s1", "SELECT INBOX")).startsWith("s1 OK [READ-WRITE]");

            // Non-existent mailbox returns NO [TRYCREATE] for both COPY and UID COPY (including non-matching UID)
            assertThat(client.command("m1", "COPY 1 MissingBox"))
                .containsExactly("m1 NO [TRYCREATE] COPY failed. No such mailbox");
            assertThat(client.command("m2", "UID COPY 1 MissingBox"))
                .containsExactly("m2 NO [TRYCREATE] UID COPY failed. No such mailbox");
            assertThat(client.command("m3", "UID COPY 999 MissingBox"))
                .containsExactly("m3 NO [TRYCREATE] UID COPY failed. No such mailbox");

            // \Noselect destinations rejected with NO [TRYCREATE] (RFC 3501 §§6.4.7, 7.2.2)
            assertThat(client.command("ns1", "COPY 1 NoSelectParent"))
                .containsExactly("ns1 NO [TRYCREATE] COPY failed. Mailbox is not selectable");
            assertThat(client.command("ns2", "UID COPY 1 NoSelectParent"))
                .containsExactly("ns2 NO [TRYCREATE] UID COPY failed. Mailbox is not selectable");
            assertThat(client.command("ns3", "COPY 1 Downgraded"))
                .containsExactly("ns3 NO [TRYCREATE] COPY failed. Mailbox is not selectable");
            assertThat(host.getFolder(user, "NoSelectParent").getMessageCount()).isZero();
            assertThat(host.getFolder(user, "Downgraded").getMessageCount()).isZero();

            // Upgrading \Noselect via CREATE makes COPY succeed
            assertThat(client.lastLine("cr1", "CREATE NoSelectParent")).startsWith("cr1 OK ");
            assertThat(client.command("ns4", "COPY 1 NoSelectParent"))
                .singleElement().asString().startsWith("ns4 OK [COPYUID ");

            // All RFC 3501 §9 mailbox astring forms: atom with ], quoted escapes, {n}, {n+}, UTF-7, INBOX, own ns
            assertThat(client.command("f1", "COPY 1 [Gmail]"))
                .containsExactly("f1 OK [COPYUID " + bracketBox.getUidValidity() + " 1 1] COPY completed.");
            assertThat(client.command("f2", "COPY 1 \"Work \\\"2026\\\" \\\\Box\""))
                .containsExactly("f2 OK [COPYUID " + quotedBox.getUidValidity() + " 1 1] COPY completed.");

            // Synchronizing literal {7} -> server sends + OK continuation
            client.sendRaw("f3 COPY 1 {7}" + CRLF);
            assertThat(client.readLine()).startsWith("+ ");
            client.sendRaw("LitDest" + CRLF);
            assertThat(client.readUntilTag("f3"))
                .containsExactly("f3 OK [COPYUID " + litBox.getUidValidity() + " 1 1] COPY completed.");

            // LITERAL+ {7+}
            client.sendRaw("f4 COPY 1 {7+}" + CRLF + "LitDest" + CRLF);
            assertThat(client.readUntilTag("f4"))
                .containsExactly("f4 OK [COPYUID " + litBox.getUidValidity() + " 1 2] COPY completed.");

            // Modified UTF-7
            assertThat(client.command("f5", "COPY 1 \"" + encodedUtf7 + "\""))
                .containsExactly("f5 OK [COPYUID " + utf7Box.getUidValidity() + " 1 1] COPY completed.");

            // Case-insensitive INBOX via atom, quoted, literal
            assertThat(client.lastLine("f6", "COPY 1 iNbOx"))
                .isEqualTo("f6 OK [COPYUID " + inbox.getUidValidity() + " 1 2] COPY completed.");
            client.sendRaw("f7 COPY 1 {5+}" + CRLF + "inbox" + CRLF);
            assertThat(client.readUntilTag("f7"))
                .last().asString().isEqualTo("f7 OK [COPYUID " + inbox.getUidValidity() + " 1 3] COPY completed.");

            // Own-namespace qualified destination
            String ownQualified = ImapConstants.USER_NAMESPACE + ImapConstants.HIERARCHY_DELIMITER
                + user.getQualifiedMailboxName() + ImapConstants.HIERARCHY_DELIMITER + "LitDest";
            assertThat(client.command("f8", "COPY 1 \"" + ownQualified + "\""))
                .containsExactly("f8 OK [COPYUID " + litBox.getUidValidity() + " 1 3] COPY completed.");

            // Cross-user, root, invalid delimiter, malformed UTF-7, and CR/LF literal isolation
            String otherQualified = ImapConstants.USER_NAMESPACE + ImapConstants.HIERARCHY_DELIMITER
                + other.getQualifiedMailboxName() + ImapConstants.HIERARCHY_DELIMITER + "INBOX";
            String ownAccountRoot = ImapConstants.USER_NAMESPACE + ImapConstants.HIERARCHY_DELIMITER
                + user.getQualifiedMailboxName();
            for (String target : new String[]{
                "\"" + otherQualified + "\"",
                "\"\"",
                "\"#mail\"",
                "\"" + ownAccountRoot + "\"",
                "\".leading\"",
                "\"a..b\"",
                "\"trailing.\"",
                "\"&\"",
                "\"&A\""
            }) {
                assertThat(client.command("iso", "COPY 1 " + target))
                    .as("COPY 1 %s", target)
                    .singleElement().asString().startsWith("iso NO ");
            }
            assertThat(host.getInbox(other).getMessageCount()).isZero();

            // CR/LF literal destination must remain a single-line NO response without line injection
            client.sendRaw("inj COPY 1 {6+}" + CRLF + "Bad" + CRLF + "X" + CRLF);
            List<String> injResp = client.readUntilTag("inj");
            assertThat(injResp).hasSize(1);
            assertThat(injResp.get(0)).startsWith("inj NO [TRYCREATE] COPY failed.");
            assertThat(injResp.get(0)).doesNotContain("Bad").doesNotContain("X");
        }
    }

    @Test
    public void malformedSyntaxRejectedWithoutContinuationOrFlushingPendingExpunges() throws Exception {
        GreenMailUser user = greenMail.setUser("u@localhost", "u", "pwd");
        deliverMessages(user, 2);
        ImapHostManager host = greenMail.getManagers().getImapHostManager();
        MailFolder archive = host.createMailbox(user, "Archive");

        try (ImapTestClient clientA = ImapTestClient.connect(greenMail.getImap());
             ImapTestClient clientB = ImapTestClient.connect(greenMail.getImap())) {
            assertThat(clientA.readGreeting()).startsWith("* OK");
            assertThat(clientB.readGreeting()).startsWith("* OK");

            assertThat(clientA.lastLine("a1", "LOGIN u pwd")).startsWith("a1 OK ");
            assertThat(clientA.lastLine("a2", "SELECT INBOX")).startsWith("a2 OK [READ-WRITE]");
            assertThat(clientB.lastLine("b1", "LOGIN u pwd")).startsWith("b1 OK ");
            assertThat(clientB.lastLine("b2", "SELECT INBOX")).startsWith("b2 OK [READ-WRITE]");

            // Session B expunges message 1 -> Session A now has a pending unnotified * 1 EXPUNGE
            assertThat(clientB.lastLine("b3", "STORE 1 +FLAGS.SILENT (\\Deleted)")).startsWith("b3 OK ");
            assertThat(clientB.lastLine("b4", "EXPUNGE")).startsWith("b4 OK ");

            String[][] malformedCommands = {
                {"x1", "x1 COPY" + CRLF},
                {"x2", "x2 COPY 1" + CRLF},
                {"x3", "x3 UID COPY" + CRLF},
                {"x4", "x4 UID COPY 1" + CRLF},
                {"x5", "x5 COPY 1 Archive extra" + CRLF},
                {"x6", "x6 COPY 1 Archive " + CRLF},
                {"x7", "x7 COPY 1\tArchive" + CRLF},
                {"x8", "x8 COPY 1 Archive\rX" + CRLF},
                {"x9", "x9 COPY \"1\" Archive" + CRLF},
                {"x10", "x10 COPY 0 Archive" + CRLF},
                {"x11", "x11 COPY 01 Archive" + CRLF},
                {"x12", "x12 COPY 4294967296 Archive" + CRLF},
                {"x13", "x13 COPY 1: Archive" + CRLF},
                {"x14", "x14 COPY :1 Archive" + CRLF},
                {"x15", "x15 COPY 1,,2 Archive" + CRLF},
                {"x16", "x16 COPY 1, Archive" + CRLF},
                {"x17", "x17 COPY ,1 Archive" + CRLF},
                {"x18", "x18 COPY 1:2:3 Archive" + CRLF},
                {"x19", "x19 COPY 1{7}" + CRLF},
                {"x20", "x20 COPY 0 {7}" + CRLF},
                {"x21", "x21 COPY 1 \"Archive\"x" + CRLF},
                {"x22", "x22 COPY 1 {7+}" + CRLF + "Archivex" + CRLF},
                {"x23", "x23 UID COPY 0 Archive" + CRLF},
                {"x24", "x24 UID COPY 4294967296 Archive" + CRLF}
            };
            for (String[] tc : malformedCommands) {
                clientA.sendRaw(tc[1]);
                List<String> resp = clientA.readUntilTag(tc[0]);
                assertThat(resp).as("single tagged BAD without continuation or EXPUNGE for %s", tc[0])
                    .hasSize(1);
                assertThat(resp.get(0)).startsWith(tc[0] + " BAD ");
            }
            assertThat(archive.getMessageCount()).isZero();

            // Connection stays synchronized and pending updates are still intact until NOOP
            assertThat(clientA.command("n1", "NOOP")).containsExactly(
                "* 1 FETCH (FLAGS (\\Deleted))",
                "* 1 EXPUNGE",
                "n1 OK NOOP completed.");

            // Bare LF tolerance
            clientA.sendRaw("lf1 COPY 1 Archive\n");
            assertThat(clientA.readUntilTag("lf1"))
                .containsExactly("lf1 OK [COPYUID " + archive.getUidValidity() + " 2 1] COPY completed.");
        }
    }

    @Test
    public void pendingUnnotifiedExpungesRespectClientVisibleMsnAndWildcard() throws Exception {
        GreenMailUser user = greenMail.setUser("u@localhost", "u", "pwd");
        deliverMessages(user, 4);
        ImapHostManager host = greenMail.getManagers().getImapHostManager();
        MailFolder archive = host.createMailbox(user, "Archive");

        try (ImapTestClient clientA = ImapTestClient.connect(greenMail.getImap());
             ImapTestClient clientB = ImapTestClient.connect(greenMail.getImap())) {
            assertThat(clientA.readGreeting()).startsWith("* OK");
            assertThat(clientB.readGreeting()).startsWith("* OK");

            assertThat(clientA.lastLine("a1", "LOGIN u pwd")).startsWith("a1 OK ");
            assertThat(clientA.lastLine("a2", "SELECT INBOX")).startsWith("a2 OK [READ-WRITE]");
            assertThat(clientB.lastLine("b1", "LOGIN u pwd")).startsWith("b1 OK ");
            assertThat(clientB.lastLine("b2", "SELECT INBOX")).startsWith("b2 OK [READ-WRITE]");

            // 1) Middle expunge: Session B expunges MSN 2 (UID 2); Session A still sees MSNs 1..4
            assertThat(clientB.lastLine("b3", "STORE 2 +FLAGS.SILENT (\\Deleted)")).startsWith("b3 OK ");
            assertThat(clientB.lastLine("b4", "EXPUNGE")).startsWith("b4 OK ");

            // MSN 5 is out of range (4 visible), must reject without flushing * 2 EXPUNGE
            assertThat(clientA.command("a3", "COPY 5 Archive"))
                .singleElement().asString().startsWith("a3 BAD ");

            // COPY 4 copies UID 4 (client-visible MSN 4), then emits pre-EXPUNGE FETCH, * 2 EXPUNGE, and COPYUID
            assertThat(clientA.command("a4", "COPY 4 Archive"))
                .containsExactly(
                    "* 2 FETCH (FLAGS (\\Deleted))",
                    "* 2 EXPUNGE",
                    "a4 OK [COPYUID " + archive.getUidValidity() + " 4 1] COPY completed.");

            // 2) Tail expunge with COPY *: Session A now sees 3 messages (UIDs 1, 3, 4).
            // Session B expunges MSN 3 (UID 4). Session A's '*' refers to expunged MSN 3, NOT UID 3!
            assertThat(clientB.lastLine("b5", "STORE 3 +FLAGS.SILENT (\\Deleted)")).startsWith("b5 OK ");
            assertThat(clientB.lastLine("b6", "EXPUNGE")).startsWith("b6 OK ");

            assertThat(clientA.command("a5", "COPY * Archive"))
                .containsExactly(
                    "* 3 FETCH (FLAGS (\\Deleted))",
                    "* 3 EXPUNGE",
                    "a5 OK COPY completed.");
            assertThat(archive.getMessageCount()).isEqualTo(1);

            // 3) Tail expunge with COPY 1:*: Session A now sees 2 messages (UIDs 1, 3).
            // Session B expunges MSN 2 (UID 3). COPY 1:* copies only surviving MSN 1 (UID 1) and emits * 2 EXPUNGE.
            assertThat(clientB.lastLine("b7", "STORE 2 +FLAGS.SILENT (\\Deleted)")).startsWith("b7 OK ");
            assertThat(clientB.lastLine("b8", "EXPUNGE")).startsWith("b8 OK ");

            assertThat(clientA.command("a6", "COPY 1:* Archive"))
                .containsExactly(
                    "* 2 FETCH (FLAGS (\\Deleted))",
                    "* 2 EXPUNGE",
                    "a6 OK [COPYUID " + archive.getUidValidity() + " 1 2] COPY completed.");

            // 4) Tail expunge with UID COPY *: deliver 2 more messages (UIDs 5, 6), sync both sessions,
            // expunge UID 6 in Session B; UID COPY * in Session A copies highest surviving UID (UID 5).
            deliverMessages(user, 2);
            assertThat(clientA.lastLine("a7", "NOOP")).startsWith("a7 OK ");
            assertThat(clientB.lastLine("b9", "NOOP")).startsWith("b9 OK ");
            assertThat(clientB.lastLine("b10", "UID STORE 6 +FLAGS.SILENT (\\Deleted)")).startsWith("b10 OK ");
            assertThat(clientB.lastLine("b11", "EXPUNGE")).startsWith("b11 OK ");

            assertThat(clientA.command("a8", "UID COPY * Archive"))
                .containsExactly(
                    "* 3 FETCH (FLAGS (\\Deleted) UID 6)",
                    "* 3 EXPUNGE",
                    "a8 OK [COPYUID " + archive.getUidValidity() + " 5 3] UID COPY completed.");
            assertThat(archive.getMessages())
                .extracting(m -> m.getMimeMessage().getSubject())
                .containsExactly("subject-4", "subject-1", "subject-1");
        }
    }

    @Test
    public void concurrentCopyExpungeAndBidirectionalCopyRemainConsistentAndDeadlockFree() throws Exception {
        GreenMailUser user = greenMail.setUser("u@localhost", "u", "pwd");
        ImapHostManager host = greenMail.getManagers().getImapHostManager();
        MailFolder boxA = host.createMailbox(user, "BoxA");
        MailFolder boxB = host.createMailbox(user, "BoxB");
        MailFolder archive = host.createMailbox(user, "Archive");

        // Populate INBOX (for copy vs expunge) and BoxA/BoxB (for bidirectional AB-BA deadlock test)
        deliverMessages(user, 30);
        for (int i = 1; i <= 10; i++) {
            boxA.appendMessage(GreenMailUtil.createTextEmail(
                user.getEmail(), "sender@localhost", "boxA-" + i, "bodyA-" + i,
                greenMail.getSmtp().getServerSetup()), new Flags(), new Date());
            boxB.appendMessage(GreenMailUtil.createTextEmail(
                user.getEmail(), "sender@localhost", "boxB-" + i, "bodyB-" + i,
                greenMail.getSmtp().getServerSetup()), new Flags(), new Date());
        }

        // Pre-mark even UIDs in INBOX as \Deleted
        try (ImapTestClient setup = ImapTestClient.connect(greenMail.getImap())) {
            assertThat(setup.readGreeting()).startsWith("* OK");
            assertThat(setup.lastLine("l1", "LOGIN u pwd")).startsWith("l1 OK ");
            assertThat(setup.lastLine("s1", "SELECT INBOX")).startsWith("s1 OK ");
            StringBuilder evenUids = new StringBuilder();
            for (int uid = 2; uid <= 30; uid += 2) {
                if (evenUids.length() > 0) {
                    evenUids.append(',');
                }
                evenUids.append(uid);
            }
            assertThat(setup.lastLine("st1", "UID STORE " + evenUids + " +FLAGS.SILENT (\\Deleted)"))
                .startsWith("st1 OK ");
        }

        AtomicBoolean stop = new AtomicBoolean(false);
        ConcurrencyTestSupport.runConcurrently(
            // Worker 1: expunges even UIDs in INBOX one by one
            () -> {
                try (ImapTestClient c = ImapTestClient.connect(greenMail.getImap())) {
                    assertThat(c.readGreeting()).startsWith("* OK");
                    assertThat(c.lastLine("l", "LOGIN u pwd")).startsWith("l OK ");
                    assertThat(c.lastLine("s", "SELECT INBOX")).startsWith("s OK ");
                    for (int uid = 2; uid <= 30; uid += 2) {
                        assertThat(c.lastLine("e" + uid, "UID EXPUNGE " + uid)).startsWith("e" + uid + " OK ");
                    }
                } finally {
                    stop.set(true);
                }
            },
            // Worker 2: repeatedly runs UID COPY 1:30 Archive while INBOX is expunging
            () -> {
                try (ImapTestClient c = ImapTestClient.connect(greenMail.getImap())) {
                    assertThat(c.readGreeting()).startsWith("* OK");
                    assertThat(c.lastLine("l", "LOGIN u pwd")).startsWith("l OK ");
                    assertThat(c.lastLine("s", "SELECT INBOX")).startsWith("s OK ");
                    int i = 0;
                    while (!stop.get() || i < 5) {
                        String tag = "u" + (i++);
                        String tagged = c.lastLine(tag, "UID COPY 1:30 Archive");
                        assertThat(tagged).startsWith(tag + " OK ");
                        assertCopyUidEqualCardinality(tagged);
                    }
                }
            },
            // Worker 3: copies BoxA -> BoxB concurrently with Worker 4 copying BoxB -> BoxA
            () -> {
                try (ImapTestClient c = ImapTestClient.connect(greenMail.getImap())) {
                    assertThat(c.readGreeting()).startsWith("* OK");
                    assertThat(c.lastLine("l", "LOGIN u pwd")).startsWith("l OK ");
                    assertThat(c.lastLine("s", "SELECT BoxA")).startsWith("s OK ");
                    for (int i = 0; i < 5; i++) {
                        String tag = "ab" + i;
                        String tagged = c.lastLine(tag, "UID COPY 1:10 BoxB");
                        assertThat(tagged).startsWith(tag + " OK [COPYUID " + boxB.getUidValidity() + " 1:10 ");
                        assertCopyUidEqualCardinality(tagged);
                    }
                }
            },
            // Worker 4: copies BoxB -> BoxA concurrently with Worker 3 (AB-BA deadlock regression)
            () -> {
                try (ImapTestClient c = ImapTestClient.connect(greenMail.getImap())) {
                    assertThat(c.readGreeting()).startsWith("* OK");
                    assertThat(c.lastLine("l", "LOGIN u pwd")).startsWith("l OK ");
                    assertThat(c.lastLine("s", "SELECT BoxB")).startsWith("s OK ");
                    for (int i = 0; i < 5; i++) {
                        String tag = "ba" + i;
                        String tagged = c.lastLine(tag, "UID COPY 1:10 BoxA");
                        assertThat(tagged).startsWith(tag + " OK [COPYUID " + boxA.getUidValidity() + " 1:10 ");
                        assertCopyUidEqualCardinality(tagged);
                    }
                }
            }
        );

        assertThat(host.getInbox(user).getMessageCount()).isEqualTo(15);
        assertThat(archive.getMessageCount()).isGreaterThanOrEqualTo(15);
        assertThat(boxA.getMessageCount()).isEqualTo(60);
        assertThat(boxB.getMessageCount()).isEqualTo(60);
    }

    @Test
    public void nullDependenciesDetachedFolderClosingSessionAndStorageFailureUnitTests() throws Exception {
        ImapHostManagerImpl host = new ImapHostManagerImpl(new InMemoryStore());
        UserManager userManager = new UserManager(host);
        GreenMailUser user = userManager.createUser("u@localhost", "u", "pwd");
        MailFolder inbox = host.getInbox(user);
        MailFolder archive = host.createMailbox(user, "Archive");
        inbox.appendMessage(GreenMailUtil.createTextEmail(
            "u@localhost", "s@localhost", "sub", "body", ServerSetupTest.SMTP), new Flags(), new Date());

        CopyCommand cmd = new CopyCommand();

        // 1) No selected folder -> tagged NO (no NPE)
        ImapSessionImpl noSelectedSession = new ImapSessionImpl(host, userManager, null, "127.0.0.1");
        noSelectedSession.setAuthenticated(user);
        assertThat(executeCommand(cmd, "c1", "1 Archive", noSelectedSession))
            .isEqualTo("c1 NO COPY failed. No mailbox selected." + CRLF);

        // 2) Detached ImapSessionFolder (concurrent deselect) -> tagged NO (no NPE)
        ImapSessionImpl detachedSession = new ImapSessionImpl(host, userManager, null, "127.0.0.1");
        detachedSession.setAuthenticated(user);
        detachedSession.setSelected(inbox, false);
        ImapSessionFolder sessionFolder = detachedSession.getSelected();
        sessionFolder.deselect();
        assertThat(executeCommand(cmd, "c2", "1 Archive", detachedSession))
            .isEqualTo("c2 NO COPY failed. No mailbox selected." + CRLF);
        assertThatThrownBy(() -> sessionFolder.copyMessage(1L, archive))
            .isInstanceOf(FolderException.class)
            .hasMessageContaining("No mailbox selected");

        // 3) Null ImapHostManager -> tagged NO WITHOUT [TRYCREATE]
        ImapSessionImpl nullHostSession = new ImapSessionImpl(null, userManager, null, "127.0.0.1");
        nullHostSession.setAuthenticated(user);
        nullHostSession.setSelected(inbox, false);
        assertThat(executeCommand(cmd, "c3", "1 Archive", nullHostSession))
            .isEqualTo("c3 NO COPY failed. Mail store unavailable" + CRLF);

        // 4) Null authenticated user -> tagged NO WITHOUT [TRYCREATE]
        ImapSessionImpl nullUserSession = new ImapSessionImpl(host, userManager, null, "127.0.0.1");
        nullUserSession.setSelected(inbox, false);
        assertThat(executeCommand(cmd, "c4", "1 Archive", nullUserSession))
            .isEqualTo("c4 NO COPY failed. No authenticated user" + CRLF);

        // 5) Closing / LOGOUT session -> emits no output and performs no copy
        RecordingImapHandler closingHandler = new RecordingImapHandler();
        closingHandler.close();
        ImapSessionImpl closingSession = new ImapSessionImpl(host, userManager, closingHandler, "127.0.0.1");
        closingSession.setAuthenticated(user);
        closingSession.setSelected(inbox, false);
        assertThat(executeCommand(cmd, "c5", "1 Archive", closingSession)).isEmpty();
        assertThat(archive.getMessageCount()).isZero();

        ImapSessionImpl loggedOutSession = new ImapSessionImpl(host, userManager, null, "127.0.0.1");
        loggedOutSession.setAuthenticated(user);
        loggedOutSession.setSelected(inbox, false);
        loggedOutSession.closeConnection();
        assertThat(executeCommand(cmd, "c5b", "1 Archive", loggedOutSession)).isEmpty();
        assertThat(archive.getMessageCount()).isZero();

        // 6) HierarchicalFolder.copyMessage direct error guards: non-existent UID and null destination
        assertThatThrownBy(() -> inbox.copyMessage(999L, archive))
            .isInstanceOf(FolderException.class)
            .hasMessageContaining("No such message with uid 999");
        assertThatThrownBy(() -> inbox.copyMessage(1L, null))
            .isInstanceOf(FolderException.class)
            .hasMessageContaining("Destination folder is null");

        // 7) HierarchicalFolder.copyMessage wraps IllegalStateException from toFolder.appendMessage
        MailFolder failingDest = new FailingAppendFolder(archive);
        assertThatThrownBy(() -> inbox.copyMessage(1L, failingDest))
            .isInstanceOf(FolderException.class)
            .hasMessageContaining("Can not copy message 1 to folder Archive");

        // 8) Genuine storage FolderException on an existing message must NOT be swallowed as concurrent expunge
        ImapSessionImpl failingSourceSession = new ImapSessionImpl(host, userManager, null, "127.0.0.1");
        failingSourceSession.setAuthenticated(user);
        failingSourceSession.setSelected(new FailingCopyFolder(inbox), false);
        assertThat(executeCommand(cmd, "c6", "1 Archive", failingSourceSession))
            .isEqualTo("c6 NO COPY failed. Disk full" + CRLF);
    }

    @Test
    public void jakartaMailCopyMessagesAndCopyUidMessagesInteroperability() throws Exception {
        GreenMailUser user = greenMail.setUser("u@localhost", "u", "pwd");
        deliverMessages(user, 3);
        ImapHostManager host = greenMail.getManagers().getImapHostManager();
        MailFolder archive = host.createMailbox(user, "Archive");

        try (Store store = greenMail.getImap().createStore()) {
            store.connect("u", "pwd");
            IMAPFolder inbox = (IMAPFolder) store.getFolder("INBOX");
            IMAPFolder archiveFolder = (IMAPFolder) store.getFolder("Archive");
            IMAPFolder missingFolder = (IMAPFolder) store.getFolder("DoesNotExist");

            // copyUIDMessages from READ_WRITE folder
            inbox.open(Folder.READ_WRITE);
            try {
                Message[] msgs = inbox.getMessages(1, 2);
                AppendUID[] copiedUids = inbox.copyUIDMessages(msgs, archiveFolder);
                assertThat(copiedUids).hasSize(2);
                assertThat(copiedUids[0].uidvalidity).isEqualTo(archive.getUidValidity());
                assertThat(copiedUids[0].uid).isEqualTo(1L);
                assertThat(copiedUids[1].uidvalidity).isEqualTo(archive.getUidValidity());
                assertThat(copiedUids[1].uid).isEqualTo(2L);

                // Missing destination triggers FolderNotFoundException via [TRYCREATE]
                assertThatThrownBy(() -> inbox.copyMessages(new Message[]{msgs[0]}, missingFolder))
                    .isInstanceOf(FolderNotFoundException.class);
            } finally {
                inbox.close(false);
            }

            // copyMessages from READ_ONLY (EXAMINE) folder succeeds
            inbox.open(Folder.READ_ONLY);
            try {
                inbox.copyMessages(new Message[]{inbox.getMessage(3)}, archiveFolder);
            } finally {
                inbox.close(false);
            }

            archiveFolder.open(Folder.READ_ONLY);
            try {
                assertThat(archiveFolder.getMessageCount()).isEqualTo(3);
                assertThat(archiveFolder.getMessages())
                    .extracting(Message::getSubject)
                    .containsExactly("subject-1", "subject-2", "subject-3");
            } finally {
                archiveFolder.close(false);
            }
        }
    }

    private static String extractInternalDate(List<String> fetchLines) {
        for (String line : fetchLines) {
            int idx = line.indexOf("INTERNALDATE ");
            if (idx >= 0) {
                int start = line.indexOf('"', idx);
                int end = line.indexOf('"', start + 1);
                if (start >= 0 && end > start) {
                    return line.substring(start, end + 1);
                }
            }
        }
        throw new AssertionError("No INTERNALDATE found in " + fetchLines);
    }

    private static void assertCopyUidEqualCardinality(String taggedOkLine) {
        Matcher m = COPYUID_PATTERN.matcher(taggedOkLine);
        if (!m.find()) {
            return; // 0 messages matched -> COPYUID legitimately omitted
        }
        long srcCount = countUidSet(m.group(2));
        long dstCount = countUidSet(m.group(3));
        assertThat(dstCount)
            .as("COPYUID source/dest cardinality in %s", taggedOkLine)
            .isEqualTo(srcCount)
            .isGreaterThan(0L);
    }

    private static long countUidSet(String uidSet) {
        long count = 0;
        for (IdRange range : IdRange.parseRangeSequence(uidSet)) {
            count += (range.getHighVal() - range.getLowVal() + 1);
        }
        return count;
    }

    private static class DelegatingMailFolder implements MailFolder {
        protected final MailFolder delegate;

        DelegatingMailFolder(MailFolder delegate) {
            this.delegate = delegate;
        }

        @Override public String getName() { return delegate.getName(); }
        @Override public String getFullName() { return delegate.getFullName(); }
        @Override public Flags getAvailableFlags() { return delegate.getAvailableFlags(); }
        @Override public Flags getPermanentFlags() { return delegate.getPermanentFlags(); }
        @Override public int getMessageCount() { return delegate.getMessageCount(); }
        @Override public int getRecentCount(boolean reset) { return delegate.getRecentCount(reset); }
        @Override public long getUidValidity() { return delegate.getUidValidity(); }
        @Override public int getFirstUnseen() { return delegate.getFirstUnseen(); }
        @Override public int getUnseenCount() { return delegate.getUnseenCount(); }
        @Override public boolean isSelectable() { return delegate.isSelectable(); }
        @Override public long getUIDNext() { return delegate.getUIDNext(); }
        @Override public long appendMessage(MimeMessage m, Flags f, Date d) { return delegate.appendMessage(m, f, d); }
        @Override public void deleteAllMessages() { delegate.deleteAllMessages(); }
        @Override public void expunge() throws FolderException { delegate.expunge(); }
        @Override public void expunge(IdRange[] idRanges) { delegate.expunge(idRanges); }
        @Override public void addListener(FolderListener listener) { delegate.addListener(listener); }
        @Override public void removeListener(FolderListener listener) { delegate.removeListener(listener); }
        @Override public void store(MovingMessage mail) throws Exception { delegate.store(mail); }
        @Override public void store(MimeMessage mail) throws Exception { delegate.store(mail); }
        @Override public StoredMessage getMessage(long uid) { return delegate.getMessage(uid); }
        @Override public long[] getMessageUids() { return delegate.getMessageUids(); }
        @Override public long[] search(SearchTerm searchTerm) { return delegate.search(searchTerm); }
        @Override public long copyMessage(long uid, MailFolder toFolder) throws FolderException { return delegate.copyMessage(uid, toFolder); }
        @Override public long moveMessage(long uid, MailFolder toFolder) throws FolderException { return delegate.moveMessage(uid, toFolder); }
        @Override public void setFlags(Flags flags, boolean value, long uid, FolderListener silentListener, boolean addUid) throws FolderException { delegate.setFlags(flags, value, uid, silentListener, addUid); }
        @Override public void replaceFlags(Flags flags, long uid, FolderListener silentListener, boolean addUid) throws FolderException { delegate.replaceFlags(flags, uid, silentListener, addUid); }
        @Override public int getMsn(long uid) throws FolderException { return delegate.getMsn(uid); }
        @Override public void signalDeletion() { delegate.signalDeletion(); }
        @Override public List<StoredMessage> getMessages(MsgRangeFilter msgRangeFilter) { return delegate.getMessages(msgRangeFilter); }
        @Override public List<StoredMessage> getMessages() { return delegate.getMessages(); }
        @Override public List<StoredMessage> getNonDeletedMessages() { return delegate.getNonDeletedMessages(); }
    }

    private static final class FailingAppendFolder extends DelegatingMailFolder {
        FailingAppendFolder(MailFolder delegate) {
            super(delegate);
        }

        @Override
        public long appendMessage(MimeMessage m, Flags f, Date d) {
            throw new IllegalStateException("Simulated MIME/storage failure");
        }
    }

    private static final class FailingCopyFolder extends DelegatingMailFolder {
        FailingCopyFolder(MailFolder delegate) {
            super(delegate);
        }

        @Override
        public long copyMessage(long uid, MailFolder toFolder) throws FolderException {
            throw new FolderException("Disk full");
        }
    }
}
