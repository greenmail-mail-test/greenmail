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
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static com.icegreen.greenmail.imap.commands.ImapCommandTestSupport.CRLF;
import static com.icegreen.greenmail.imap.commands.ImapCommandTestSupport.assertValidStates;
import static com.icegreen.greenmail.imap.commands.ImapCommandTestSupport.executeCommand;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Protocol, concurrency, atomicity, null-safety, and Jakarta Mail tests for IMAP {@code MOVE}
 * and {@code UID MOVE} (RFC 6851 §§3.1–3.3, 4.3; RFC 4315 §3 {@code COPYUID}).
 */
public class MoveCommandTest {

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
        ImapCommand cmd = factory.getCommand("MOVE");
        assertValidStates(cmd, ImapSessionState.SELECTED);
        assertThat(cmd.validForState(null)).isFalse();

        greenMail.setUser("u@localhost", "u", "pwd");

        try (ImapTestClient client = ImapTestClient.connect(greenMail.getImap())) {
            assertThat(client.readGreeting()).startsWith("* OK");

            // NON_AUTHENTICATED state: MOVE and UID MOVE rejected with tagged BAD
            assertThat(client.command("n1", "MOVE 1 Archive"))
                .singleElement().asString().startsWith("n1 BAD ");
            assertThat(client.command("n2", "UID MOVE 1 Archive"))
                .singleElement().asString().startsWith("n2 BAD ");

            // AUTHENTICATED state: still rejected with tagged BAD
            assertThat(client.lastLine("l1", "LOGIN u pwd")).startsWith("l1 OK ");
            assertThat(client.command("a1", "MOVE 1 Archive"))
                .singleElement().asString().startsWith("a1 BAD ");
            assertThat(client.command("a2", "UID MOVE 1 Archive"))
                .singleElement().asString().startsWith("a2 BAD ");
        }
    }

    @Test
    public void moveAndUidMoveResponseOrderPreserveFlagsKeywordsInternalDateAndDoNotSetDeleted() throws Exception {
        GreenMailUser user = greenMail.setUser("u@localhost", "u", "pwd");
        ImapHostManager host = greenMail.getManagers().getImapHostManager();
        MailFolder inbox = host.getInbox(user);
        MailFolder archive = host.createMailbox(user, "Archive");

        String rawMsg1 = "From: alice@example.com\r\n"
            + "To: u@localhost\r\n"
            + "Subject: Preserved Move 1\r\n"
            + "Message-ID: <move-msg-1@example.com>\r\n"
            + "Content-Type: text/plain; charset=UTF-8\r\n"
            + "\r\n"
            + "Hello moved body 1\r\n";
        byte[] rawBytes1 = rawMsg1.getBytes(StandardCharsets.UTF_8);

        String rawMsg2 = "From: bob@example.com\r\n"
            + "To: u@localhost\r\n"
            + "Subject: PreDeleted Move 2\r\n"
            + "Message-ID: <move-msg-2@example.com>\r\n"
            + "\r\n"
            + "Hello moved body 2\r\n";
        byte[] rawBytes2 = rawMsg2.getBytes(StandardCharsets.UTF_8);

        String rawMsg3 = "From: carol@example.com\r\n"
            + "To: u@localhost\r\n"
            + "Subject: Unflagged Move 3\r\n"
            + "Message-ID: <move-msg-3@example.com>\r\n"
            + "\r\n"
            + "Hello moved body 3\r\n";
        byte[] rawBytes3 = rawMsg3.getBytes(StandardCharsets.UTF_8);

        try (ImapTestClient client = ImapTestClient.connect(greenMail.getImap())) {
            assertThat(client.readGreeting()).startsWith("* OK");
            assertThat(client.lastLine("l1", "LOGIN u pwd")).startsWith("l1 OK ");

            // Append message 1 with system flags + custom keywords + explicit INTERNALDATE
            client.sendRaw("ap1 APPEND INBOX (\\Seen \\Flagged \\Answered \\Draft $Forwarded custom_kw) "
                + "\"15-May-2020 10:20:30 +0000\" {" + rawBytes1.length + "+}" + CRLF);
            client.sendRaw(rawMsg1 + CRLF);
            assertThat(client.lastLine("ap1")).startsWith("ap1 OK [APPENDUID ");

            // Append message 2 already flagged \Deleted
            client.sendRaw("ap2 APPEND INBOX (\\Deleted) \"01-Jan-2021 00:00:00 +0000\" {"
                + rawBytes2.length + "+}" + CRLF);
            client.sendRaw(rawMsg2 + CRLF);
            assertThat(client.lastLine("ap2")).startsWith("ap2 OK [APPENDUID ");

            // Append message 3 with empty flags (MOVE must NOT add \Seen or \Deleted)
            client.sendRaw("ap3 APPEND INBOX () \"20-Feb-2022 12:34:56 +0000\" {"
                + rawBytes3.length + "+}" + CRLF);
            client.sendRaw(rawMsg3 + CRLF);
            assertThat(client.lastLine("ap3")).startsWith("ap3 OK [APPENDUID ");

            assertThat(client.lastLine("s1", "SELECT INBOX")).startsWith("s1 OK [READ-WRITE]");
            String origInternalDate1 = extractInternalDate(client.command("fd1", "FETCH 1 (INTERNALDATE)"));
            String origInternalDate2 = extractInternalDate(client.command("fd2", "FETCH 2 (INTERNALDATE)"));
            String origInternalDate3 = extractInternalDate(client.command("fd3", "FETCH 3 (INTERNALDATE)"));

            // RFC 6851 §§3.3, 4.3: Untagged * OK [COPYUID ...] MUST precede * <msn> EXPUNGE,
            // tagged OK MUST NOT duplicate [COPYUID], and no STORE/FETCH (\Deleted) is emitted.
            assertThat(client.command("m1", "mOvE 1 Archive")).containsExactly(
                "* OK [COPYUID " + archive.getUidValidity() + " 1 1] Moved",
                "* 1 EXPUNGE",
                "m1 OK MOVE completed.");

            // Case-insensitive UID MOVE of remaining UIDs 2 and 3
            assertThat(client.command("m2", "uId mOvE 2,3 Archive")).containsExactly(
                "* OK [COPYUID " + archive.getUidValidity() + " 2:3 2:3] Moved",
                "* 1 EXPUNGE",
                "* 1 EXPUNGE",
                "m2 OK UID MOVE completed.");

            assertThat(inbox.getMessageCount()).isZero();

            // Selecting Archive shows 3 EXISTS, 3 RECENT, and both custom keywords in FLAGS
            List<String> selectArchive = client.command("s2", "SELECT Archive");
            assertThat(selectArchive).contains("* 3 EXISTS", "* 3 RECENT");
            assertThat(selectArchive).anySatisfy(line -> {
                assertThat(line).startsWith("* FLAGS (");
                assertThat(line).contains("$Forwarded", "custom_kw");
            });

            // Verify flags, INTERNALDATE, Message-ID, and body of all moved messages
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
            assertThat(client.command("af3", "FETCH 3 (FLAGS INTERNALDATE)"))
                .anySatisfy(line -> {
                    assertThat(line).contains("FLAGS ()");
                    assertThat(line).contains("INTERNALDATE " + origInternalDate3);
                });

            List<StoredMessage> archiveMsgs = archive.getMessages();
            assertThat(archiveMsgs).hasSize(3);
            assertThat(archiveMsgs.get(0).getMimeMessage().getMessageID()).isEqualTo("<move-msg-1@example.com>");
            assertThat(archiveMsgs.get(0).getMimeMessage().getSubject()).isEqualTo("Preserved Move 1");
            assertThat(GreenMailUtil.getBody(archiveMsgs.get(0).getMimeMessage())).contains("Hello moved body 1");
            assertThat(archiveMsgs.get(1).getMimeMessage().getMessageID()).isEqualTo("<move-msg-2@example.com>");
            assertThat(archiveMsgs.get(2).getMimeMessage().getMessageID()).isEqualTo("<move-msg-3@example.com>");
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

            // Reverse & overlapping range coalesced in ascending UID order
            assertThat(client.command("m1", "MOVE 3:1,2,* Archive")).containsExactly(
                "* OK [COPYUID " + archive.getUidValidity() + " 1,3,5 1:3] Moved",
                "* 1 EXPUNGE",
                "* 1 EXPUNGE",
                "* 1 EXPUNGE",
                "m1 OK MOVE completed.");
            assertThat(archive.getMessages())
                .extracting(m -> m.getMimeMessage().getSubject())
                .containsExactly("subject-1", "subject-3", "subject-5");

            // Deliver 6 more messages (UIDs 6..11) and sync
            deliverMessages(user, 6);
            assertThat(client.lastLine("n1", "NOOP")).startsWith("n1 OK ");

            // Sequential tail-shifting MOVE *, MOVE <last>:*, UID MOVE *, and high:* / *:high wildcard ranges
            assertThat(client.command("m2", "MOVE * Archive")).containsExactly(
                "* OK [COPYUID " + archive.getUidValidity() + " 11 4] Moved",
                "* 6 EXPUNGE",
                "m2 OK MOVE completed.");
            assertThat(client.command("m3", "MOVE 5:* Archive")).containsExactly(
                "* OK [COPYUID " + archive.getUidValidity() + " 10 5] Moved",
                "* 5 EXPUNGE",
                "m3 OK MOVE completed.");
            assertThat(client.command("u1", "UID MOVE 9:8,8 Archive")).containsExactly(
                "* OK [COPYUID " + archive.getUidValidity() + " 8:9 6:7] Moved",
                "* 3 EXPUNGE",
                "* 3 EXPUNGE",
                "u1 OK UID MOVE completed.");
            assertThat(client.command("u1b", "UID MOVE * Archive")).containsExactly(
                "* OK [COPYUID " + archive.getUidValidity() + " 7 8] Moved",
                "* 2 EXPUNGE",
                "u1b OK UID MOVE completed.");
            assertThat(client.command("u2", "UID MOVE 999:* Archive")).containsExactly(
                "* OK [COPYUID " + archive.getUidValidity() + " 6 9] Moved",
                "* 1 EXPUNGE",
                "u2 OK UID MOVE completed.");
            deliverMessages(user, 1);
            assertThat(client.lastLine("n1b", "NOOP")).startsWith("n1b OK ");
            assertThat(client.command("u3", "UID MOVE *:999 Archive")).containsExactly(
                "* OK [COPYUID " + archive.getUidValidity() + " 12 10] Moved",
                "* 1 EXPUNGE",
                "u3 OK UID MOVE completed.");

            // Non-matching valid 32-bit UIDs return OK without COPYUID or EXPUNGE
            assertThat(client.command("u4", "UID MOVE 2,4,999,4294967295 Archive"))
                .containsExactly("u4 OK UID MOVE completed.");
            assertThat(archive.getMessageCount()).isEqualTo(10);

            // Re-deliver 2 messages to verify out-of-range MSN rejection is atomic
            deliverMessages(user, 2);
            assertThat(client.lastLine("n2", "NOOP")).startsWith("n2 OK ");

            assertThat(client.command("b1", "MOVE 1,99 Archive"))
                .singleElement().asString().startsWith("b1 BAD ");
            assertThat(client.command("b2", "MOVE 99:* Archive"))
                .singleElement().asString().startsWith("b2 BAD ");
            assertThat(client.command("b3", "MOVE 99 MissingBox"))
                .singleElement().asString().startsWith("b3 BAD ");
            assertThat(archive.getMessageCount()).isEqualTo(10);
            assertThat(host.getInbox(user).getMessageCount()).isEqualTo(2);

            // Empty mailbox: non-UID MOVE * and 1 return BAD; UID MOVE * and 1:* return OK without COPYUID
            assertThat(client.lastLine("s2", "SELECT EmptyBox")).startsWith("s2 OK [READ-WRITE]");
            assertThat(client.command("eb1", "MOVE * Archive"))
                .singleElement().asString().startsWith("eb1 BAD ");
            assertThat(client.command("eb2", "MOVE 1 Archive"))
                .singleElement().asString().startsWith("eb2 BAD ");
            assertThat(client.command("eu1", "UID MOVE * Archive"))
                .containsExactly("eu1 OK UID MOVE completed.");
            assertThat(client.command("eu2", "UID MOVE 1:* Archive"))
                .containsExactly("eu2 OK UID MOVE completed.");
            assertThat(archive.getMessageCount()).isEqualTo(10);
        }
    }

    @Test
    public void readOnlyExamineRejectedAndMoveToSelfSemantics() throws Exception {
        GreenMailUser user = greenMail.setUser("u@localhost", "u", "pwd");
        ImapHostManager host = greenMail.getManagers().getImapHostManager();
        MailFolder inbox = host.getInbox(user);
        MailFolder archive = host.createMailbox(user, "Archive");
        host.createMailbox(user, "EmptyBox");

        deliverMessages(user, 2);

        try (ImapTestClient clientA = ImapTestClient.connect(greenMail.getImap());
             ImapTestClient clientB = ImapTestClient.connect(greenMail.getImap())) {
            assertThat(clientA.readGreeting()).startsWith("* OK");
            assertThat(clientB.readGreeting()).startsWith("* OK");
            assertThat(clientA.lastLine("a1", "LOGIN u pwd")).startsWith("a1 OK ");
            assertThat(clientB.lastLine("b1", "LOGIN u pwd")).startsWith("b1 OK ");

            // EXAMINE INBOX (read-only): MOVE and UID MOVE rejected with NO without [TRYCREATE],
            // leaving source untouched and preserving \Recent.
            assertThat(clientA.lastLine("a2", "EXAMINE INBOX")).startsWith("a2 OK [READ-ONLY]");
            assertThat(clientA.command("a3", "MOVE 1 Archive"))
                .containsExactly("a3 NO MOVE failed. Mailbox selected read only.");
            assertThat(clientA.command("a4", "UID MOVE 1 Archive"))
                .containsExactly("a4 NO UID MOVE failed. Mailbox selected read only.");
            assertThat(clientA.command("a5", "MOVE 1 MissingBox"))
                .containsExactly("a5 NO MOVE failed. Mailbox selected read only.");
            assertThat(clientA.command("a6", "UID MOVE 1 MissingBox"))
                .containsExactly("a6 NO UID MOVE failed. Mailbox selected read only.");
            assertThat(clientA.command("a7", "MOVE 1 INBOX"))
                .containsExactly("a7 NO MOVE failed. Mailbox selected read only.");
            assertThat(inbox.getMessageCount()).isEqualTo(2);
            assertThat(archive.getMessageCount()).isZero();

            // EXAMINE empty mailbox: invalid MSN returns BAD before read-only; UID MOVE returns read-only NO
            assertThat(clientA.lastLine("a8", "EXAMINE EmptyBox")).startsWith("a8 OK [READ-ONLY]");
            assertThat(clientA.command("a9", "MOVE 1 Archive"))
                .singleElement().asString().startsWith("a9 BAD ");
            assertThat(clientA.command("a10", "UID MOVE 1 Archive"))
                .containsExactly("a10 NO UID MOVE failed. Mailbox selected read only.");

            // Session B SELECTs INBOX -> both messages still have \Recent because EXAMINE preserved it
            assertThat(clientB.command("b2", "SELECT INBOX")).contains("* 2 EXISTS", "* 2 RECENT");

            // Re-SELECT INBOX in Session A and tag message 1 with custom keyword before self-move
            assertThat(clientA.lastLine("a11", "SELECT INBOX")).startsWith("a11 OK [READ-WRITE]");
            assertThat(clientA.lastLine("a12", "STORE 1 +FLAGS.SILENT (\\Flagged $Keep)")).startsWith("a12 OK ");
            String origDate1 = extractInternalDate(clientA.command("a13", "FETCH 1 (INTERNALDATE)"));
            assertThat(clientB.lastLine("b3", "NOOP")).startsWith("b3 OK ");

            // MOVE to the same mailbox: assigns new UIDs 3:4, emits COPYUID before EXISTS/RECENT/EXPUNGE,
            // no infinite loop, flags and INTERNALDATE preserved.
            assertThat(clientA.command("a14", "MOVE 1:2 INBOX")).containsExactly(
                "* OK [COPYUID " + inbox.getUidValidity() + " 1:2 3:4] Moved",
                "* 4 EXISTS",
                "* 2 RECENT",
                "* 1 EXPUNGE",
                "* 1 EXPUNGE",
                "a14 OK MOVE completed.");
            assertThat(inbox.getMessageCount()).isEqualTo(2);
            assertThat(inbox.getMessageUids()).containsExactly(3L, 4L);

            assertThat(clientA.command("a15", "FETCH 1 (UID FLAGS INTERNALDATE)")).anySatisfy(line -> {
                assertThat(line).contains("UID 3");
                assertThat(line).contains("FLAGS (\\Flagged $Keep)");
                assertThat(line).contains("INTERNALDATE " + origDate1);
            });

            // Peer Session B receives consistent EXISTS + 0 RECENT + 2 EXPUNGE on NOOP
            assertThat(clientB.command("b4", "NOOP")).containsExactly(
                "* 4 EXISTS",
                "* 0 RECENT",
                "* 1 EXPUNGE",
                "* 1 EXPUNGE",
                "b4 OK NOOP completed.");
        }
    }

    @Test
    public void destinationTryCreateNoSelectAndMailboxNameForms() throws Exception {
        GreenMailUser user = greenMail.setUser("u@localhost", "u", "pwd");
        GreenMailUser other = greenMail.setUser("other@localhost", "other", "pwd");
        deliverMessages(user, 9);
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

            // Non-existent mailbox returns NO [TRYCREATE] for MOVE and UID MOVE without touching source
            assertThat(client.command("m1", "MOVE 1 MissingBox"))
                .containsExactly("m1 NO [TRYCREATE] MOVE failed. No such mailbox");
            assertThat(client.command("m2", "UID MOVE 1 MissingBox"))
                .containsExactly("m2 NO [TRYCREATE] UID MOVE failed. No such mailbox");
            assertThat(client.command("m3", "UID MOVE 999 MissingBox"))
                .containsExactly("m3 NO [TRYCREATE] UID MOVE failed. No such mailbox");

            // \Noselect destinations rejected with NO [TRYCREATE] without losing source messages
            assertThat(client.command("ns1", "MOVE 1 NoSelectParent"))
                .containsExactly("ns1 NO [TRYCREATE] MOVE failed. Mailbox is not selectable");
            assertThat(client.command("ns2", "UID MOVE 1 NoSelectParent"))
                .containsExactly("ns2 NO [TRYCREATE] UID MOVE failed. Mailbox is not selectable");
            assertThat(client.command("ns3", "MOVE 1 Downgraded"))
                .containsExactly("ns3 NO [TRYCREATE] MOVE failed. Mailbox is not selectable");
            assertThat(host.getFolder(user, "NoSelectParent").getMessageCount()).isZero();
            assertThat(host.getFolder(user, "Downgraded").getMessageCount()).isZero();
            assertThat(inbox.getMessageCount()).isEqualTo(9);

            // Upgrading \Noselect via CREATE makes MOVE succeed
            assertThat(client.lastLine("cr1", "CREATE NoSelectParent")).startsWith("cr1 OK ");
            assertThat(client.command("ns4", "MOVE 1 NoSelectParent")).containsExactly(
                "* OK [COPYUID " + host.getFolder(user, "NoSelectParent").getUidValidity() + " 1 1] Moved",
                "* 1 EXPUNGE",
                "ns4 OK MOVE completed.");

            // All RFC 3501 §9 mailbox astring forms: atom with ], quoted escapes, {n}, {n+}, UTF-7, INBOX, own ns
            assertThat(client.command("f1", "MOVE 1 [Gmail]")).containsExactly(
                "* OK [COPYUID " + bracketBox.getUidValidity() + " 2 1] Moved",
                "* 1 EXPUNGE",
                "f1 OK MOVE completed.");
            assertThat(client.command("f2", "MOVE 1 \"Work \\\"2026\\\" \\\\Box\"")).containsExactly(
                "* OK [COPYUID " + quotedBox.getUidValidity() + " 3 1] Moved",
                "* 1 EXPUNGE",
                "f2 OK MOVE completed.");

            // Synchronizing literal {7} -> server sends + OK continuation
            client.sendRaw("f3 MOVE 1 {7}" + CRLF);
            assertThat(client.readLine()).startsWith("+ ");
            client.sendRaw("LitDest" + CRLF);
            assertThat(client.readUntilTag("f3")).containsExactly(
                "* OK [COPYUID " + litBox.getUidValidity() + " 4 1] Moved",
                "* 1 EXPUNGE",
                "f3 OK MOVE completed.");

            // LITERAL+ {7+}
            client.sendRaw("f4 MOVE 1 {7+}" + CRLF + "LitDest" + CRLF);
            assertThat(client.readUntilTag("f4")).containsExactly(
                "* OK [COPYUID " + litBox.getUidValidity() + " 5 2] Moved",
                "* 1 EXPUNGE",
                "f4 OK MOVE completed.");

            // Modified UTF-7
            assertThat(client.command("f5", "MOVE 1 \"" + encodedUtf7 + "\"")).containsExactly(
                "* OK [COPYUID " + utf7Box.getUidValidity() + " 6 1] Moved",
                "* 1 EXPUNGE",
                "f5 OK MOVE completed.");

            // Case-insensitive INBOX via atom and LITERAL+ (self-move)
            assertThat(client.command("f6", "MOVE 1 iNbOx")).containsExactly(
                "* OK [COPYUID " + inbox.getUidValidity() + " 7 10] Moved",
                "* 4 EXISTS",
                "* 1 RECENT",
                "* 1 EXPUNGE",
                "f6 OK MOVE completed.");
            client.sendRaw("f7 MOVE 1 {5+}" + CRLF + "inbox" + CRLF);
            assertThat(client.readUntilTag("f7")).containsExactly(
                "* OK [COPYUID " + inbox.getUidValidity() + " 8 11] Moved",
                "* 4 EXISTS",
                "* 1 RECENT",
                "* 1 EXPUNGE",
                "f7 OK MOVE completed.");

            // Own-namespace qualified destination
            String ownQualified = ImapConstants.USER_NAMESPACE + ImapConstants.HIERARCHY_DELIMITER
                + user.getQualifiedMailboxName() + ImapConstants.HIERARCHY_DELIMITER + "LitDest";
            assertThat(client.command("f8", "MOVE 1 \"" + ownQualified + "\"")).containsExactly(
                "* OK [COPYUID " + litBox.getUidValidity() + " 9 3] Moved",
                "* 1 EXPUNGE",
                "f8 OK MOVE completed.");

            // Cross-user, root, invalid delimiter, malformed UTF-7 isolation without touching remaining messages
            int remainingBeforeIso = inbox.getMessageCount();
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
                assertThat(client.command("iso", "MOVE 1 " + target))
                    .as("MOVE 1 %s", target)
                    .singleElement().asString().startsWith("iso NO ");
            }
            assertThat(host.getInbox(other).getMessageCount()).isZero();
            assertThat(inbox.getMessageCount()).isEqualTo(remainingBeforeIso);

            // CR/LF literal destination must remain a single-line NO response without line injection
            client.sendRaw("inj MOVE 1 {6+}" + CRLF + "Bad" + CRLF + "X" + CRLF);
            List<String> injResp = client.readUntilTag("inj");
            assertThat(injResp).hasSize(1);
            assertThat(injResp.get(0)).startsWith("inj NO [TRYCREATE] MOVE failed.");
            assertThat(injResp.get(0)).doesNotContain("Bad").doesNotContain("X");
            assertThat(inbox.getMessageCount()).isEqualTo(remainingBeforeIso);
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
                {"x1", "x1 MOVE" + CRLF},
                {"x2", "x2 MOVE 1" + CRLF},
                {"x3", "x3 UID MOVE" + CRLF},
                {"x4", "x4 UID MOVE 1" + CRLF},
                {"x5", "x5 MOVE 1 Archive extra" + CRLF},
                {"x6", "x6 MOVE 1 Archive " + CRLF},
                {"x7", "x7 MOVE 1\tArchive" + CRLF},
                {"x8", "x8 MOVE 1 Archive\rX" + CRLF},
                {"x9", "x9 MOVE \"1\" Archive" + CRLF},
                {"x10", "x10 MOVE 0 Archive" + CRLF},
                {"x11", "x11 MOVE 01 Archive" + CRLF},
                {"x12", "x12 MOVE 4294967296 Archive" + CRLF},
                {"x13", "x13 MOVE 1: Archive" + CRLF},
                {"x14", "x14 MOVE :1 Archive" + CRLF},
                {"x15", "x15 MOVE 1,,2 Archive" + CRLF},
                {"x16", "x16 MOVE 1, Archive" + CRLF},
                {"x17", "x17 MOVE ,1 Archive" + CRLF},
                {"x18", "x18 MOVE 1:2:3 Archive" + CRLF},
                {"x19", "x19 MOVE 1{7}" + CRLF},
                {"x20", "x20 MOVE 0 {7}" + CRLF},
                {"x21", "x21 MOVE 1 \"Archive\"x" + CRLF},
                {"x22", "x22 MOVE 1 {7+}" + CRLF + "Archivex" + CRLF},
                {"x23", "x23 UID MOVE 0 Archive" + CRLF},
                {"x24", "x24 UID MOVE 4294967296 Archive" + CRLF}
            };
            for (String[] tc : malformedCommands) {
                clientA.sendRaw(tc[1]);
                List<String> resp = clientA.readUntilTag(tc[0]);
                assertThat(resp).as("single tagged BAD without continuation or EXPUNGE for %s", tc[0])
                    .hasSize(1);
                assertThat(resp.get(0)).startsWith(tc[0] + " BAD ");
            }
            assertThat(archive.getMessageCount()).isZero();

            // Connection stays synchronized and pending updates remain intact until NOOP
            assertThat(clientA.command("n1", "NOOP")).containsExactly(
                "* 1 FETCH (FLAGS (\\Deleted))",
                "* 1 EXPUNGE",
                "n1 OK NOOP completed.");

            // Bare LF tolerance
            clientA.sendRaw("lf1 MOVE 1 Archive\n");
            assertThat(clientA.readUntilTag("lf1")).containsExactly(
                "* OK [COPYUID " + archive.getUidValidity() + " 2 1] Moved",
                "* 1 EXPUNGE",
                "lf1 OK MOVE completed.");
        }
    }

    @Test
    public void pendingUnnotifiedExpungesRespectClientVisibleMsnAndWildcard() throws Exception {
        GreenMailUser user = greenMail.setUser("u@localhost", "u", "pwd");
        deliverMessages(user, 5);
        ImapHostManager host = greenMail.getManagers().getImapHostManager();
        MailFolder archive = host.createMailbox(user, "Archive");

        try (ImapTestClient clientA = ImapTestClient.connect(greenMail.getImap());
             ImapTestClient clientB = ImapTestClient.connect(greenMail.getImap());
             ImapTestClient archiveIdleClient = ImapTestClient.connect(greenMail.getImap())) {
            assertThat(clientA.readGreeting()).startsWith("* OK");
            assertThat(clientB.readGreeting()).startsWith("* OK");
            assertThat(archiveIdleClient.readGreeting()).startsWith("* OK");

            assertThat(clientA.lastLine("a1", "LOGIN u pwd")).startsWith("a1 OK ");
            assertThat(clientA.lastLine("a2", "SELECT INBOX")).startsWith("a2 OK [READ-WRITE]");
            assertThat(clientB.lastLine("b1", "LOGIN u pwd")).startsWith("b1 OK ");
            assertThat(clientB.lastLine("b2", "SELECT INBOX")).startsWith("b2 OK [READ-WRITE]");
            assertThat(archiveIdleClient.lastLine("i1", "LOGIN u pwd")).startsWith("i1 OK ");
            assertThat(archiveIdleClient.lastLine("i2", "SELECT Archive")).startsWith("i2 OK [READ-WRITE]");

            // Start IDLE on Archive to verify real-time destination notifications from MOVE
            archiveIdleClient.sendRaw("i3 IDLE" + CRLF);
            assertThat(archiveIdleClient.readLine()).isEqualTo("+ idling");

            // 1) Middle expunge: Session B expunges MSN 2 (UID 2); Session A still sees MSNs 1..5
            assertThat(clientB.lastLine("b3", "STORE 2 +FLAGS.SILENT (\\Deleted)")).startsWith("b3 OK ");
            assertThat(clientB.lastLine("b4", "EXPUNGE")).startsWith("b4 OK ");

            // MSN 6 is out of range (5 visible), must reject without flushing * 2 EXPUNGE
            assertThat(clientA.command("a3", "MOVE 6 Archive"))
                .singleElement().asString().startsWith("a3 BAD ");

            // MOVE 5 moves UID 5 (client-visible MSN 5), emits COPYUID before pre-EXPUNGE FETCH + EXPUNGEs
            assertThat(clientA.command("a4", "MOVE 5 Archive")).containsExactly(
                "* OK [COPYUID " + archive.getUidValidity() + " 5 1] Moved",
                "* 2 FETCH (FLAGS (\\Deleted))",
                "* 2 EXPUNGE",
                "* 4 EXPUNGE",
                "a4 OK MOVE completed.");

            // Archive IDLE client receives real-time EXISTS/RECENT push from MOVE
            assertThat(archiveIdleClient.readLine()).isEqualTo("* 1 EXISTS");
            assertThat(archiveIdleClient.readLine()).isEqualTo("* 1 RECENT");
            archiveIdleClient.sendRaw("DONE" + CRLF);
            assertThat(archiveIdleClient.readUntilTag("i3")).containsExactly("i3 OK IDLE completed.");

            // Sync Session B (sees * 4 EXPUNGE from Session A's move of UID 5)
            assertThat(clientB.command("b5", "NOOP")).containsExactly(
                "* 4 EXPUNGE",
                "b5 OK NOOP completed.");

            // 2) Tail expunge with MOVE *: Both sessions now see 3 messages (UIDs 1, 3, 4).
            // Session B expunges MSN 3 (UID 4). Session A's '*' refers to expunged MSN 3, NOT UID 3!
            assertThat(clientB.lastLine("b6", "STORE 3 +FLAGS.SILENT (\\Deleted)")).startsWith("b6 OK ");
            assertThat(clientB.lastLine("b7", "EXPUNGE")).startsWith("b7 OK ");

            assertThat(clientA.command("a5", "MOVE * Archive")).containsExactly(
                "* 3 FETCH (FLAGS (\\Deleted))",
                "* 3 EXPUNGE",
                "a5 OK MOVE completed.");
            assertThat(archive.getMessageCount()).isEqualTo(1);
            assertThat(host.getInbox(user).getMessageUids()).containsExactly(1L, 3L);

            // 3) Tail expunge with MOVE 1:*: Session A sees 2 messages (UIDs 1, 3).
            // Session B expunges MSN 2 (UID 3). MOVE 1:* moves only surviving MSN 1 (UID 1).
            assertThat(clientB.lastLine("b8", "STORE 2 +FLAGS.SILENT (\\Deleted)")).startsWith("b8 OK ");
            assertThat(clientB.lastLine("b9", "EXPUNGE")).startsWith("b9 OK ");

            assertThat(clientA.command("a6", "MOVE 1:* Archive")).containsExactly(
                "* OK [COPYUID " + archive.getUidValidity() + " 1 2] Moved",
                "* 2 FETCH (FLAGS (\\Deleted))",
                "* 2 EXPUNGE",
                "* 1 EXPUNGE",
                "a6 OK MOVE completed.");
            assertThat(host.getInbox(user).getMessageCount()).isZero();

            // 4) Tail expunge with UID MOVE *: deliver 2 more messages (UIDs 6, 7), sync both sessions,
            // expunge UID 7 in Session B; UID MOVE * in Session A moves highest surviving UID (UID 6).
            deliverMessages(user, 2);
            assertThat(clientA.lastLine("a7", "NOOP")).startsWith("a7 OK ");
            assertThat(clientB.lastLine("b10", "NOOP")).startsWith("b10 OK ");
            assertThat(clientB.lastLine("b11", "UID STORE 7 +FLAGS.SILENT (\\Deleted)")).startsWith("b11 OK ");
            assertThat(clientB.lastLine("b12", "EXPUNGE")).startsWith("b12 OK ");

            assertThat(clientA.command("a8", "UID MOVE * Archive")).containsExactly(
                "* OK [COPYUID " + archive.getUidValidity() + " 6 3] Moved",
                "* 2 FETCH (FLAGS (\\Deleted) UID 7)",
                "* 2 EXPUNGE",
                "* 1 EXPUNGE",
                "a8 OK UID MOVE completed.");
            assertThat(archive.getMessages())
                .extracting(m -> m.getMimeMessage().getSubject())
                .containsExactly("subject-5", "subject-1", "subject-1");
        }
    }

    @Test
    public void concurrentMoveSameTargetAndBidirectionalMoveRemainAtomicAndDeadlockFree() throws Exception {
        GreenMailUser user = greenMail.setUser("u@localhost", "u", "pwd");
        ImapHostManager host = greenMail.getManagers().getImapHostManager();
        MailFolder sharedTarget = host.createMailbox(user, "SharedTarget");
        MailFolder boxA = host.createMailbox(user, "BoxA");
        MailFolder boxB = host.createMailbox(user, "BoxB");

        // 20 messages in INBOX raced by two concurrent MOVE workers targeting SharedTarget
        deliverMessages(user, 20);

        // 10 messages in BoxA and 10 in BoxB moved bidirectionally to verify deadlock freedom & conservation
        List<String> expectedAbSubjects = new ArrayList<>();
        for (int i = 1; i <= 10; i++) {
            String subA = "boxA-" + i;
            String subB = "boxB-" + i;
            expectedAbSubjects.add(subA);
            expectedAbSubjects.add(subB);
            boxA.appendMessage(GreenMailUtil.createTextEmail(
                user.getEmail(), "sender@localhost", subA, "bodyA-" + i,
                greenMail.getSmtp().getServerSetup()), new Flags(), new Date());
            boxB.appendMessage(GreenMailUtil.createTextEmail(
                user.getEmail(), "sender@localhost", subB, "bodyB-" + i,
                greenMail.getSmtp().getServerSetup()), new Flags(), new Date());
        }

        ConcurrencyTestSupport.runConcurrently(
            // Worker 1 & Worker 2: both race to UID MOVE 1:20 from INBOX -> SharedTarget
            () -> {
                try (ImapTestClient c = ImapTestClient.connect(greenMail.getImap())) {
                    assertThat(c.readGreeting()).startsWith("* OK");
                    assertThat(c.lastLine("l", "LOGIN u pwd")).startsWith("l OK ");
                    assertThat(c.lastLine("s", "SELECT INBOX")).startsWith("s OK ");
                    List<String> lines = c.command("m1", "UID MOVE 1:20 SharedTarget");
                    assertThat(lines).last().asString().isEqualTo("m1 OK UID MOVE completed.");
                    assertCopyUidLineIfPresent(lines, sharedTarget.getUidValidity());
                }
            },
            () -> {
                try (ImapTestClient c = ImapTestClient.connect(greenMail.getImap())) {
                    assertThat(c.readGreeting()).startsWith("* OK");
                    assertThat(c.lastLine("l", "LOGIN u pwd")).startsWith("l OK ");
                    assertThat(c.lastLine("s", "SELECT INBOX")).startsWith("s OK ");
                    List<String> lines = c.command("m2", "UID MOVE 1:20 SharedTarget");
                    assertThat(lines).last().asString().isEqualTo("m2 OK UID MOVE completed.");
                    assertCopyUidLineIfPresent(lines, sharedTarget.getUidValidity());
                }
            },
            // Worker 3: moves BoxA -> BoxB concurrently with Worker 4 moving BoxB -> BoxA (AB-BA deadlock test)
            () -> {
                try (ImapTestClient c = ImapTestClient.connect(greenMail.getImap())) {
                    assertThat(c.readGreeting()).startsWith("* OK");
                    assertThat(c.lastLine("l", "LOGIN u pwd")).startsWith("l OK ");
                    assertThat(c.lastLine("s", "SELECT BoxA")).startsWith("s OK ");
                    List<String> lines = c.command("ab", "UID MOVE 1:10 BoxB");
                    assertThat(lines).last().asString().isEqualTo("ab OK UID MOVE completed.");
                    assertCopyUidLineIfPresent(lines, boxB.getUidValidity());
                }
            },
            // Worker 4: moves BoxB -> BoxA concurrently with Worker 3
            () -> {
                try (ImapTestClient c = ImapTestClient.connect(greenMail.getImap())) {
                    assertThat(c.readGreeting()).startsWith("* OK");
                    assertThat(c.lastLine("l", "LOGIN u pwd")).startsWith("l OK ");
                    assertThat(c.lastLine("s", "SELECT BoxB")).startsWith("s OK ");
                    List<String> lines = c.command("ba", "UID MOVE 1:10 BoxA");
                    assertThat(lines).last().asString().isEqualTo("ba OK UID MOVE completed.");
                    assertCopyUidLineIfPresent(lines, boxA.getUidValidity());
                }
            }
        );

        // Exact conservation for concurrent INBOX -> SharedTarget: 0 left in INBOX, exactly 20 unique in SharedTarget
        assertThat(host.getInbox(user).getMessageCount()).isZero();
        assertThat(sharedTarget.getMessageCount()).isEqualTo(20);
        List<String> expectedInboxSubjects = new ArrayList<>();
        for (int i = 1; i <= 20; i++) {
            expectedInboxSubjects.add("subject-" + i);
        }
        assertThat(sharedTarget.getMessages())
            .extracting(m -> m.getMimeMessage().getSubject())
            .containsExactlyInAnyOrderElementsOf(expectedInboxSubjects);

        // Exact conservation for bidirectional BoxA <-> BoxB: 20 total messages with zero loss or duplication
        List<String> combinedAbSubjects = new ArrayList<>();
        for (StoredMessage msg : boxA.getMessages()) {
            combinedAbSubjects.add(msg.getMimeMessage().getSubject());
        }
        for (StoredMessage msg : boxB.getMessages()) {
            combinedAbSubjects.add(msg.getMimeMessage().getSubject());
        }
        assertThat(combinedAbSubjects).containsExactlyInAnyOrderElementsOf(expectedAbSubjects);
    }

    @Test
    public void nullDependenciesDetachedFolderClosingSessionAtomicityAndPartialFailureUnitTests() throws Exception {
        ImapHostManagerImpl host = new ImapHostManagerImpl(new InMemoryStore());
        UserManager userManager = new UserManager(host);
        GreenMailUser user = userManager.createUser("u@localhost", "u", "pwd");
        MailFolder inbox = host.getInbox(user);
        MailFolder archive = host.createMailbox(user, "Archive");
        inbox.appendMessage(GreenMailUtil.createTextEmail(
            "u@localhost", "s@localhost", "sub-1", "body-1", ServerSetupTest.SMTP), new Flags(), new Date());
        inbox.appendMessage(GreenMailUtil.createTextEmail(
            "u@localhost", "s@localhost", "sub-2", "body-2", ServerSetupTest.SMTP), new Flags(), new Date());

        MoveCommand cmd = new MoveCommand();

        // 1) No selected folder -> tagged NO (no NPE)
        ImapSessionImpl noSelectedSession = new ImapSessionImpl(host, userManager, null, "127.0.0.1");
        noSelectedSession.setAuthenticated(user);
        assertThat(executeCommand(cmd, "m1", "1 Archive", noSelectedSession))
            .isEqualTo("m1 NO MOVE failed. No mailbox selected." + CRLF);

        // 2) Detached ImapSessionFolder (concurrent deselect) -> tagged NO (no NPE)
        ImapSessionImpl detachedSession = new ImapSessionImpl(host, userManager, null, "127.0.0.1");
        detachedSession.setAuthenticated(user);
        detachedSession.setSelected(inbox, false);
        ImapSessionFolder sessionFolder = detachedSession.getSelected();
        sessionFolder.deselect();
        assertThat(executeCommand(cmd, "m2", "1 Archive", detachedSession))
            .isEqualTo("m2 NO MOVE failed. No mailbox selected." + CRLF);
        assertThatThrownBy(() -> sessionFolder.moveMessage(1L, archive))
            .isInstanceOf(FolderException.class)
            .hasMessageContaining("No mailbox selected");

        // 3) Null ImapHostManager -> tagged NO WITHOUT [TRYCREATE]
        ImapSessionImpl nullHostSession = new ImapSessionImpl(null, userManager, null, "127.0.0.1");
        nullHostSession.setAuthenticated(user);
        nullHostSession.setSelected(inbox, false);
        assertThat(executeCommand(cmd, "m3", "1 Archive", nullHostSession))
            .isEqualTo("m3 NO MOVE failed. Mail store unavailable" + CRLF);

        // 4) Null authenticated user -> tagged NO WITHOUT [TRYCREATE]
        ImapSessionImpl nullUserSession = new ImapSessionImpl(host, userManager, null, "127.0.0.1");
        nullUserSession.setSelected(inbox, false);
        assertThat(executeCommand(cmd, "m4", "1 Archive", nullUserSession))
            .isEqualTo("m4 NO MOVE failed. No authenticated user" + CRLF);

        // 5) Closing / LOGOUT session -> emits no output and performs no move
        RecordingImapHandler closingHandler = new RecordingImapHandler();
        closingHandler.close();
        ImapSessionImpl closingSession = new ImapSessionImpl(host, userManager, closingHandler, "127.0.0.1");
        closingSession.setAuthenticated(user);
        closingSession.setSelected(inbox, false);
        assertThat(executeCommand(cmd, "m5", "1 Archive", closingSession)).isEmpty();
        assertThat(archive.getMessageCount()).isZero();
        assertThat(inbox.getMessageCount()).isEqualTo(2);

        ImapSessionImpl loggedOutSession = new ImapSessionImpl(host, userManager, null, "127.0.0.1");
        loggedOutSession.setAuthenticated(user);
        loggedOutSession.setSelected(inbox, false);
        loggedOutSession.closeConnection();
        assertThat(executeCommand(cmd, "m5b", "1 Archive", loggedOutSession)).isEmpty();
        assertThat(archive.getMessageCount()).isZero();
        assertThat(inbox.getMessageCount()).isEqualTo(2);

        // 6) HierarchicalFolder.moveMessage atomicity & non-HierarchicalFolder guards:
        //    null destination and missing UID leave source untouched
        assertThatThrownBy(() -> inbox.moveMessage(999L, archive))
            .isInstanceOf(FolderException.class)
            .hasMessageContaining("No such message with uid 999");
        assertThatThrownBy(() -> inbox.moveMessage(1L, null))
            .isInstanceOf(FolderException.class)
            .hasMessageContaining("Destination folder is null");
        assertThat(inbox.getMessageCount()).isEqualTo(2);

        //    Failing non-HierarchicalFolder destination must NOT expunge source message (RFC 6851 §3.3)
        MailFolder failingDest = new FailingAppendFolder(archive);
        assertThatThrownBy(() -> inbox.moveMessage(1L, failingDest))
            .isInstanceOf(FolderException.class)
            .hasMessageContaining("Can not move message 1 to folder Archive");
        assertThat(inbox.getMessageCount()).isEqualTo(2);
        assertThat(archive.getMessageCount()).isZero();

        //    Succeeding non-HierarchicalFolder MailFolder wrapper works without ClassCastException
        MailFolder customDest = new DelegatingMailFolder(archive);
        long movedUid = inbox.moveMessage(2L, customDest);
        assertThat(movedUid).isEqualTo(1L);
        assertThat(inbox.getMessageCount()).isEqualTo(1);
        assertThat(archive.getMessageCount()).isEqualTo(1);
        // Restore second message to INBOX (UID 3) and reset Archive for partial-failure tests
        archive.deleteAllMessages();
        inbox.appendMessage(GreenMailUtil.createTextEmail(
            "u@localhost", "s@localhost", "sub-3", "body-3", ServerSetupTest.SMTP), new Flags(), new Date());

        // 7) Immediate storage FolderException on first message: NO without COPYUID/EXPUNGE; source intact
        ImapSessionImpl immediateFailSession = new ImapSessionImpl(host, userManager, null, "127.0.0.1");
        immediateFailSession.setAuthenticated(user);
        immediateFailSession.setSelected(new FailingOnUidMoveFolder(inbox, 1L), false);
        assertThat(executeCommand(cmd, "m6", "1 Archive", immediateFailSession))
            .isEqualTo("m6 NO MOVE failed. Disk full" + CRLF);
        assertThat(inbox.getMessageCount()).isEqualTo(2);
        assertThat(archive.getMessageCount()).isZero();

        // 8) Partial failure mid-loop (UID 1 succeeds, UID 3 throws FolderException):
        //    emits COPYUID and EXPUNGE for UID 1 before tagged NO, leaving UID 3 intact in INBOX (RFC 6851 §3.3).
        ImapSessionImpl partialFailSession = new ImapSessionImpl(host, userManager, null, "127.0.0.1");
        partialFailSession.setAuthenticated(user);
        partialFailSession.setSelected(new FailingOnUidMoveFolder(inbox, 3L), false);
        String partialOutput = executeCommand(cmd, "m7", "1:2 Archive", partialFailSession);
        assertThat(partialOutput).isEqualTo(
            "* OK [COPYUID " + archive.getUidValidity() + " 1 2] Moved" + CRLF
                + "* 1 EXPUNGE" + CRLF
                + "m7 NO MOVE failed. Disk full" + CRLF);
        assertThat(archive.getMessageCount()).isEqualTo(1);
        assertThat(inbox.getMessageCount()).isEqualTo(1);
        assertThat(inbox.getMessageUids()).containsExactly(3L);
    }

    @Test
    public void jakartaMailMoveMessagesAndMoveUidMessagesInteroperability() throws Exception {
        GreenMailUser user = greenMail.setUser("u@localhost", "u", "pwd");
        deliverMessages(user, 3);
        ImapHostManager host = greenMail.getManagers().getImapHostManager();
        MailFolder archive = host.createMailbox(user, "Archive");

        try (Store store = greenMail.getImap().createStore()) {
            store.connect("u", "pwd");
            IMAPFolder inbox = (IMAPFolder) store.getFolder("INBOX");
            IMAPFolder archiveFolder = (IMAPFolder) store.getFolder("Archive");
            IMAPFolder missingFolder = (IMAPFolder) store.getFolder("DoesNotExist");

            inbox.open(Folder.READ_WRITE);
            try {
                // moveUIDMessages parses untagged * OK [COPYUID ...] and returns AppendUID[]
                Message[] firstTwo = inbox.getMessages(1, 2);
                AppendUID[] movedUids = inbox.moveUIDMessages(firstTwo, archiveFolder);
                assertThat(movedUids).hasSize(2);
                assertThat(movedUids[0].uidvalidity).isEqualTo(archive.getUidValidity());
                assertThat(movedUids[0].uid).isEqualTo(1L);
                assertThat(movedUids[1].uidvalidity).isEqualTo(archive.getUidValidity());
                assertThat(movedUids[1].uid).isEqualTo(2L);
                // Jakarta Mail marks expunged messages without shifting cached message numbers until reopen/expunge
                assertThat(firstTwo[0].isExpunged()).isTrue();
                assertThat(firstTwo[1].isExpunged()).isTrue();
                assertThat(host.getInbox(user).getMessageCount()).isEqualTo(1);

                // Missing destination triggers FolderNotFoundException via [TRYCREATE] without losing message
                Message remaining = inbox.getMessage(3);
                assertThat(remaining.isExpunged()).isFalse();
                assertThatThrownBy(() -> inbox.moveMessages(new Message[]{remaining}, missingFolder))
                    .isInstanceOf(FolderNotFoundException.class);
                assertThat(remaining.isExpunged()).isFalse();
                assertThat(host.getInbox(user).getMessageCount()).isEqualTo(1);

                // moveMessages moves the final message
                inbox.moveMessages(new Message[]{remaining}, archiveFolder);
                assertThat(remaining.isExpunged()).isTrue();
                assertThat(host.getInbox(user).getMessageCount()).isZero();
            } finally {
                inbox.close(false);
            }

            inbox.open(Folder.READ_ONLY);
            try {
                assertThat(inbox.getMessageCount()).isZero();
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

    private static void assertCopyUidLineIfPresent(List<String> responseLines, long expectedUidValidity) {
        int copyUidIndex = -1;
        int firstExpungeIndex = -1;
        for (int i = 0; i < responseLines.size(); i++) {
            String line = responseLines.get(i);
            if (line.startsWith("* OK [COPYUID ")) {
                assertThat(copyUidIndex).as("at most one COPYUID line in %s", responseLines).isEqualTo(-1);
                copyUidIndex = i;
                Matcher m = COPYUID_PATTERN.matcher(line);
                assertThat(m.find()).as("valid COPYUID in %s", line).isTrue();
                assertThat(Long.parseLong(m.group(1))).isEqualTo(expectedUidValidity);
                assertThat(countUidSet(m.group(2)))
                    .as("equal source/dest cardinality in %s", line)
                    .isEqualTo(countUidSet(m.group(3)));
            } else if (line.endsWith(" EXPUNGE") && firstExpungeIndex < 0) {
                firstExpungeIndex = i;
            }
        }
        if (copyUidIndex >= 0 && firstExpungeIndex >= 0) {
            assertThat(copyUidIndex)
                .as("COPYUID must precede EXPUNGE in %s", responseLines)
                .isLessThan(firstExpungeIndex);
        }
        // Tagged OK must not duplicate [COPYUID]
        assertThat(responseLines.get(responseLines.size() - 1)).doesNotContain("[COPYUID");
    }

    private static long countUidSet(String uidSet) {
        long count = 0;
        for (String part : uidSet.split(",")) {
            int colon = part.indexOf(':');
            if (colon < 0) {
                count++;
            } else {
                long lo = Long.parseLong(part.substring(0, colon));
                long hi = Long.parseLong(part.substring(colon + 1));
                count += Math.abs(hi - lo) + 1;
            }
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
        @Override public long appendMessage(MimeMessage message, Flags flags, Date internalDate) {
            return delegate.appendMessage(message, flags, internalDate);
        }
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
        @Override public long copyMessage(long uid, MailFolder toFolder) throws FolderException {
            return delegate.copyMessage(uid, toFolder);
        }
        @Override public long moveMessage(long uid, MailFolder toFolder) throws FolderException {
            return delegate.moveMessage(uid, toFolder);
        }
        @Override public void setFlags(Flags flags, boolean value, long uid, FolderListener silentListener, boolean addUid)
            throws FolderException {
            delegate.setFlags(flags, value, uid, silentListener, addUid);
        }
        @Override public void replaceFlags(Flags flags, long uid, FolderListener silentListener, boolean addUid)
            throws FolderException {
            delegate.replaceFlags(flags, uid, silentListener, addUid);
        }
        @Override public int getMsn(long uid) throws FolderException { return delegate.getMsn(uid); }
        @Override public void signalDeletion() { delegate.signalDeletion(); }
        @Override public List<StoredMessage> getMessages(MsgRangeFilter msgRangeFilter) {
            return delegate.getMessages(msgRangeFilter);
        }
        @Override public List<StoredMessage> getMessages() { return delegate.getMessages(); }
        @Override public List<StoredMessage> getNonDeletedMessages() { return delegate.getNonDeletedMessages(); }
    }

    private static final class FailingAppendFolder extends DelegatingMailFolder {
        FailingAppendFolder(MailFolder delegate) {
            super(delegate);
        }

        @Override
        public long appendMessage(MimeMessage message, Flags flags, Date internalDate) {
            throw new IllegalStateException("Simulated append failure");
        }
    }

    private static final class FailingOnUidMoveFolder extends DelegatingMailFolder {
        private final long failUid;

        FailingOnUidMoveFolder(MailFolder delegate, long failUid) {
            super(delegate);
            this.failUid = failUid;
        }

        @Override
        public long moveMessage(long uid, MailFolder toFolder) throws FolderException {
            if (uid == failUid) {
                throw new FolderException("Disk full");
            }
            return delegate.moveMessage(uid, toFolder);
        }
    }
}
