package com.icegreen.greenmail.imap.commands;

import com.icegreen.greenmail.imap.ImapHostManager;
import com.icegreen.greenmail.imap.ImapHostManagerImpl;
import com.icegreen.greenmail.imap.ImapSessionFolder;
import com.icegreen.greenmail.imap.ImapSessionImpl;
import com.icegreen.greenmail.imap.ImapSessionState;
import com.icegreen.greenmail.imap.RecordingImapHandler;
import com.icegreen.greenmail.junit.GreenMailRule;
import com.icegreen.greenmail.store.InMemoryStore;
import com.icegreen.greenmail.store.MailFolder;
import com.icegreen.greenmail.test.ConcurrencyTestSupport;
import com.icegreen.greenmail.test.ImapTestClient;
import com.icegreen.greenmail.user.GreenMailUser;
import com.icegreen.greenmail.user.UserManager;
import com.icegreen.greenmail.util.ServerSetupTest;
import jakarta.mail.Flags;
import jakarta.mail.Folder;
import jakarta.mail.Message;
import jakarta.mail.Session;
import jakarta.mail.Store;
import jakarta.mail.internet.InternetAddress;
import jakarta.mail.internet.MimeMessage;
import org.assertj.core.api.SoftAssertions;
import org.eclipse.angus.mail.iap.Response;
import org.eclipse.angus.mail.imap.IMAPFolder;
import org.eclipse.angus.mail.imap.protocol.IMAPResponse;
import org.junit.Rule;
import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.Date;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import static com.icegreen.greenmail.imap.commands.ImapCommandTestSupport.CRLF;
import static com.icegreen.greenmail.imap.commands.ImapCommandTestSupport.assertValidStates;
import static com.icegreen.greenmail.imap.commands.ImapCommandTestSupport.deliverTextMessages;
import static com.icegreen.greenmail.imap.commands.ImapCommandTestSupport.doCommand;
import static com.icegreen.greenmail.imap.commands.ImapCommandTestSupport.doOkCommand;
import static com.icegreen.greenmail.imap.commands.ImapCommandTestSupport.executeCommand;
import static com.icegreen.greenmail.imap.commands.ImapCommandTestSupport.withOpenInbox;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Protocol, sort-key semantics, concurrency, null-safety, and RFC 5256 / RFC 3501 §§6.4.4, 6.4.8,
 * 7.4.1, 9 regression tests for IMAP {@code SORT} and {@code UID SORT}.
 */
public class SortCommandTest {

    @Rule
    public final GreenMailRule greenMail = new GreenMailRule(ServerSetupTest.IMAP);

    @Test
    public void selectedStateMatrixAndWireStateEnforcement() throws Exception {
        ImapCommandFactory factory = new ImapCommandFactory();
        ImapCommand cmd = factory.getCommand("SORT");
        assertValidStates(cmd, ImapSessionState.SELECTED);
        assertThat(cmd.validForState(null)).isFalse();

        greenMail.setUser("u@localhost", "u", "pwd");

        try (ImapTestClient client = ImapTestClient.connect(greenMail.getImap())) {
            assertThat(client.readGreeting()).startsWith("* OK");

            // NON_AUTHENTICATED state: SORT and UID SORT rejected with tagged BAD
            assertThat(client.command("n1", "SORT (ARRIVAL) UTF-8 ALL"))
                .singleElement().asString().startsWith("n1 BAD ");
            assertThat(client.command("n2", "UID SORT (ARRIVAL) UTF-8 ALL"))
                .singleElement().asString().startsWith("n2 BAD ");

            // AUTHENTICATED state: still rejected with tagged BAD
            assertThat(client.lastLine("l1", "LOGIN u pwd")).startsWith("l1 OK ");
            assertThat(client.command("a1", "SORT (ARRIVAL) UTF-8 ALL"))
                .singleElement().asString().startsWith("a1 BAD ");
            assertThat(client.command("a2", "UID SORT (ARRIVAL) UTF-8 ALL"))
                .singleElement().asString().startsWith("a2 BAD ");

            // EXAMINE (read-only SELECTED) and SELECT (read-write SELECTED) both allow SORT / UID SORT
            // Empty mailbox returns "* SORT" with no trailing space
            assertThat(client.lastLine("e1", "EXAMINE INBOX")).contains("[READ-ONLY]");
            assertThat(client.command("s1", "SORT (ARRIVAL) UTF-8 ALL"))
                .containsExactly("* SORT", "s1 OK SORT completed.");
            assertThat(client.command("s2", "UID SORT (ARRIVAL) UTF-8 ALL"))
                .containsExactly("* SORT", "s2 OK UID SORT completed.");

            assertThat(client.lastLine("x1", "SELECT INBOX")).contains("[READ-WRITE]");
            assertThat(client.command("s3", "sort (arrival) utf-8 all"))
                .containsExactly("* SORT", "s3 OK SORT completed.");
            assertThat(client.command("s4", "uid sort (reverse date) \"us-ascii\" all"))
                .containsExactly("* SORT", "s4 OK UID SORT completed.");
        }
    }

    @Test
    public void allSevenSortKeysDateFallbackAndAddrMailboxSemantics() throws Exception {
        GreenMailUser user = greenMail.setUser("u@localhost", "u", "pwd");
        MailFolder inbox = greenMail.getManagers().getImapHostManager().getInbox(user);
        Session session = greenMail.getImap().createSession();

        // Message 1: earliest Date via +0200 timezone (10:00 UTC), display name "Zebra" <alpha@z.com>,
        //            multi-recipient To (first="charlie"), missing Cc, medium size, folded RFC 2047 subject
        MimeMessage m1 = new MimeMessage(session);
        m1.setHeader("Date", "Mon, 01 Jan 2024 12:00:00 +0200");
        m1.setHeader("From", "\"Zebra User\" <alpha@z.example.com>");
        m1.setHeader("To", "charlie@example.com, aaa@example.com");
        m1.setSubject("=?UTF-8?Q?Re:_Beta_Topic?=");
        m1.setText("medium body content 1234567890");
        long uid1 = inbox.appendMessage(m1, new Flags(), new Date(1_704_114_000_000L)); // 2024-01-01T13:00:00Z

        // Message 2: raw RFC 5322 message with NO Date header -> falls back to INTERNALDATE (11:00 UTC),
        //            missing From header with Sender present (must NOT fall back to Sender -> ""),
        //            quoted local-part To ("b.user"@x.com), group Cc ("Team: member@x.com;"), smallest size,
        //            missing Subject ("")
        String rawM2 = "Sender: zzsender@example.com\r\n"
            + "To: \"b.user\"@example.com\r\n"
            + "Cc: Team: member@example.com;\r\n"
            + "\r\n"
            + "s\r\n";
        MimeMessage m2 = new MimeMessage(session, new ByteArrayInputStream(rawM2.getBytes(StandardCharsets.US_ASCII)));
        long uid2 = inbox.appendMessage(m2, new Flags(), new Date(1_704_106_800_000L)); // 2024-01-01T11:00:00Z

        // Message 3: unparseable Date header -> falls back to INTERNALDATE (12:00 UTC),
        //            uppercase From "Bob@example.com" (case-insensitive vs "alpha2"),
        //            display name "Aaron" <delta@a.example.com>, malformed Cc (safe "" fallback),
        //            largest size, "[list] Fwd: Alpha Topic (fwd)"
        MimeMessage m3 = new MimeMessage(session);
        m3.setHeader("Date", "not-a-valid-rfc5322-date");
        m3.setHeader("From", "\"Aaron\" <Bob@example.com>");
        m3.setHeader("To", "\"Aaron\" <delta@a.example.com>");
        m3.setHeader("Cc", "(unclosed-comment");
        m3.setSubject("[list] Fwd: Alpha Topic (fwd)");
        m3.setText("largest body ".repeat(40));
        long uid3 = inbox.appendMessage(m3, new Flags(), new Date(1_704_110_400_000L)); // 2024-01-01T12:00:00Z

        // Message 4: latest explicit Date (14:00 UTC), From "alpha2@a.example.com" (tests local-part
        //            "alpha" < "alpha2" without '@' interference), missing To (""), Cc "adam@example.com",
        //            subject "[fwd: Gamma Topic]"
        MimeMessage m4 = new MimeMessage(session);
        m4.setHeader("Date", "Mon, 01 Jan 2024 14:00:00 +0000");
        m4.setHeader("From", "alpha2@a.example.com");
        m4.setHeader("Cc", "adam@example.com");
        m4.setSubject("[fwd: Gamma Topic]");
        m4.setText("tiny");
        long uid4 = inbox.appendMessage(m4, new Flags(), new Date(1_704_103_200_000L)); // 2024-01-01T10:00:00Z

        try (ImapTestClient client = ImapTestClient.connect(greenMail.getImap())) {
            assertThat(client.readGreeting()).startsWith("* OK");
            assertThat(client.lastLine("l1", "LOGIN u pwd")).startsWith("l1 OK ");
            assertThat(client.lastLine("s1", "SELECT INBOX")).startsWith("s1 OK [READ-WRITE]");

            // ARRIVAL: m4 (10:00) < m2 (11:00) < m3 (12:00) < m1 (13:00)
            assertThat(client.command("k1", "SORT (ARRIVAL) UTF-8 ALL"))
                .containsExactly("* SORT 4 2 3 1", "k1 OK SORT completed.");
            assertThat(client.command("k2", "SORT (REVERSE ARRIVAL) UTF-8 ALL"))
                .containsExactly("* SORT 1 3 2 4", "k2 OK SORT completed.");

            // DATE: m1 (10:00 UTC) < m2 (fallback 11:00 UTC) < m3 (fallback 12:00 UTC) < m4 (14:00 UTC)
            assertThat(client.command("k3", "SORT (DATE) UTF-8 ALL"))
                .containsExactly("* SORT 1 2 3 4", "k3 OK SORT completed.");
            assertThat(client.command("k4", "UID SORT (REVERSE DATE) UTF-8 ALL"))
                .containsExactly("* SORT " + uid4 + " " + uid3 + " " + uid2 + " " + uid1,
                    "k4 OK UID SORT completed.");

            // FROM: m2 ("") < m1 ("alpha") < m4 ("alpha2") < m3 ("bob")
            assertThat(client.command("k5", "SORT (FROM) UTF-8 ALL"))
                .containsExactly("* SORT 2 1 4 3", "k5 OK SORT completed.");
            assertThat(client.command("k6", "SORT (REVERSE FROM) UTF-8 ALL"))
                .containsExactly("* SORT 3 4 1 2", "k6 OK SORT completed.");

            // TO: m4 ("") < m2 ("b.user") < m1 ("charlie") < m3 ("delta")
            assertThat(client.command("k7", "SORT (TO) UTF-8 ALL"))
                .containsExactly("* SORT 4 2 1 3", "k7 OK SORT completed.");

            // CC: m1 ("") & m3 ("") tied -> ascending MSN (1, 3) < m4 ("adam") < m2 ("team")
            assertThat(client.command("k8", "SORT (CC) UTF-8 ALL"))
                .containsExactly("* SORT 1 3 4 2", "k8 OK SORT completed.");
            // REVERSE CC: m2 ("team") > m4 ("adam") > tied "" (still ascending MSN 1, 3 per RFC 5256 §2.2!)
            assertThat(client.command("k9", "SORT (REVERSE CC) UTF-8 ALL"))
                .containsExactly("* SORT 2 4 1 3", "k9 OK SORT completed.");

            // SIZE: m2 (smallest) < m4 < m1 < m3 (largest)
            assertThat(client.command("k10", "SORT (SIZE) UTF-8 ALL"))
                .containsExactly("* SORT 2 4 1 3", "k10 OK SORT completed.");
            assertThat(client.command("k11", "SORT (REVERSE SIZE) UTF-8 ALL"))
                .containsExactly("* SORT 3 1 4 2", "k11 OK SORT completed.");

            // SUBJECT: m2 ("") < m3 ("alpha topic") < m1 ("beta topic") < m4 ("gamma topic")
            assertThat(client.command("k12", "SORT (SUBJECT) UTF-8 ALL"))
                .containsExactly("* SORT 2 3 1 4", "k12 OK SORT completed.");
            assertThat(client.command("k13", "SORT (REVERSE SUBJECT) UTF-8 ALL"))
                .containsExactly("* SORT 4 1 3 2", "k13 OK SORT completed.");
        }
    }

    @Test
    public void multipleCriteriaReverseScopingAndAscendingTieBreaker() throws Exception {
        GreenMailUser user = greenMail.setUser("u@localhost", "u", "pwd");
        MailFolder inbox = greenMail.getManagers().getImapHostManager().getInbox(user);
        Session session = greenMail.getImap().createSession();

        Date day1 = new Date(1_704_067_200_000L);
        Date day2 = new Date(1_704_153_600_000L);

        // m1 & m2 share day1 with subjects B and A
        // m3 & m4 share day2 with identical subject "Same" (tests tie-breaker!)
        MimeMessage m1 = new MimeMessage(session);
        m1.setSentDate(day1);
        m1.setSubject("B");
        m1.setText("body");
        long uid1 = inbox.appendMessage(m1, new Flags(), day1);

        MimeMessage m2 = new MimeMessage(session);
        m2.setSentDate(day1);
        m2.setSubject("A");
        m2.setText("body");
        long uid2 = inbox.appendMessage(m2, new Flags(), day1);

        MimeMessage m3 = new MimeMessage(session);
        m3.setSentDate(day2);
        m3.setSubject("Same");
        m3.setText("body");
        long uid3 = inbox.appendMessage(m3, new Flags(), day2);

        MimeMessage m4 = new MimeMessage(session);
        m4.setSentDate(day2);
        m4.setSubject("Re: same (fwd)");
        m4.setText("body");
        long uid4 = inbox.appendMessage(m4, new Flags(), day2);

        try (ImapTestClient client = ImapTestClient.connect(greenMail.getImap())) {
            assertThat(client.readGreeting()).startsWith("* OK");
            assertThat(client.lastLine("l1", "LOGIN u pwd")).startsWith("l1 OK ");
            assertThat(client.lastLine("s1", "SELECT INBOX")).startsWith("s1 OK [READ-WRITE]");

            // (DATE SUBJECT): day1 (A=2, B=1), then day2 (tied 3, 4 -> ascending)
            assertThat(client.command("c1", "SORT (DATE SUBJECT) UTF-8 ALL"))
                .containsExactly("* SORT 2 1 3 4", "c1 OK SORT completed.");

            // (REVERSE DATE SUBJECT): REVERSE applies ONLY to DATE, NOT SUBJECT
            assertThat(client.command("c2", "SORT (REVERSE DATE SUBJECT) UTF-8 ALL"))
                .containsExactly("* SORT 3 4 2 1", "c2 OK SORT completed.");

            // (DATE REVERSE SUBJECT): REVERSE applies ONLY to SUBJECT; ties (3, 4) stay ascending!
            assertThat(client.command("c3", "SORT (DATE REVERSE SUBJECT) UTF-8 ALL"))
                .containsExactly("* SORT 1 2 3 4", "c3 OK SORT completed.");

            // (REVERSE DATE REVERSE SUBJECT): day2 (tied 3, 4 -> ascending!), then day1 (B=1, A=2)
            assertThat(client.command("c4", "UID SORT (REVERSE DATE REVERSE SUBJECT) UTF-8 ALL"))
                .containsExactly("* SORT " + uid3 + " " + uid4 + " " + uid1 + " " + uid2,
                    "c4 OK UID SORT completed.");
        }
    }

    @Test
    public void baseSubjectExtractionCoversRfc5256Section21Cases() {
        assertThat(StoredMessageSorter.getBaseSubject(null)).isEmpty();
        assertThat(StoredMessageSorter.getBaseSubject("")).isEmpty();
        assertThat(StoredMessageSorter.getBaseSubject("   \t\r\n  ")).isEmpty();
        assertThat(StoredMessageSorter.getBaseSubject("Hello   \t\r\n  World")).isEqualTo("Hello World");
        assertThat(StoredMessageSorter.getBaseSubject("Subject (fwd) (FWD)  ")).isEqualTo("Subject");
        assertThat(StoredMessageSorter.getBaseSubject("Re: Subject")).isEqualTo("Subject");
        assertThat(StoredMessageSorter.getBaseSubject("RE[2]: Fwd [3] : Fw: Subject")).isEqualTo("Subject");
        assertThat(StoredMessageSorter.getBaseSubject("[list] [sub] Re: Subject")).isEqualTo("Subject");
        assertThat(StoredMessageSorter.getBaseSubject("[list] Subject")).isEqualTo("Subject");
        assertThat(StoredMessageSorter.getBaseSubject("[] Subject")).isEqualTo("Subject");
        assertThat(StoredMessageSorter.getBaseSubject("[only-blob]")).isEqualTo("[only-blob]");
        assertThat(StoredMessageSorter.getBaseSubject("[first] [second]")).isEqualTo("[second]");
        assertThat(StoredMessageSorter.getBaseSubject("[list] Re:")).isEmpty();
        assertThat(StoredMessageSorter.getBaseSubject("[fwd: Subject]")).isEqualTo("Subject");
        assertThat(StoredMessageSorter.getBaseSubject("[FWD: Re: Subject (fwd)]")).isEqualTo("Subject");
        assertThat(StoredMessageSorter.getBaseSubject("[fwd: [fwd: Re: Nested (fwd)]]")).isEqualTo("Nested");
        assertThat(StoredMessageSorter.getBaseSubject("[list] [fwd: Subject]")).isEqualTo("Subject");
        assertThat(StoredMessageSorter.getBaseSubject("[fwd:]")).isEmpty();
        assertThat(StoredMessageSorter.getBaseSubject("[fwd: ]")).isEmpty();
        assertThat(StoredMessageSorter.getBaseSubject("[fwd:")).isEqualTo("[fwd:");
        assertThat(StoredMessageSorter.getBaseSubject("Really: Keep")).isEqualTo("Really: Keep");
        assertThat(StoredMessageSorter.getBaseSubject("Fwdd: Keep")).isEqualTo("Fwdd: Keep");
    }

    @Test
    public void charsetBadCharsetAndLiteralHandlingWithoutDesync() throws Exception {
        GreenMailUser user = greenMail.setUser("u@localhost", "u", "pwd");
        MailFolder inbox = greenMail.getManagers().getImapHostManager().getInbox(user);
        Session session = greenMail.getImap().createSession();

        MimeMessage msg1 = new MimeMessage(session);
        msg1.setSubject("ascii", "UTF-8");
        msg1.setText("body1");
        inbox.store(msg1);

        MimeMessage msg2 = new MimeMessage(session);
        msg2.setSubject("Gr\u00fc\u00dfe \u03A0", "UTF-8");
        msg2.setText("body2");
        inbox.store(msg2);

        try (ImapTestClient client = ImapTestClient.connect(greenMail.getImap())) {
            assertThat(client.readGreeting()).startsWith("* OK");
            assertThat(client.lastLine("l1", "LOGIN u pwd")).startsWith("l1 OK ");
            assertThat(client.lastLine("s1", "SELECT INBOX")).startsWith("s1 OK [READ-WRITE]");

            // Valid UTF-8 synchronizing literal and LITERAL+ decoded with SORT charset
            byte[] utf8Bytes = "\u00fc\u00dfe".getBytes(StandardCharsets.UTF_8);
            client.sendRaw("u1 SORT (DATE) UTF-8 SUBJECT {" + utf8Bytes.length + "}" + CRLF);
            assertThat(client.readLine()).startsWith("+ ");
            client.sendBytes(utf8Bytes);
            client.sendRaw(CRLF);
            assertThat(client.readUntilTag("u1"))
                .containsExactly("* SORT 2", "u1 OK SORT completed.");

            client.sendRaw("u2 SORT (DATE) \"UTF-8\" SUBJECT {" + utf8Bytes.length + "+}" + CRLF);
            client.sendBytes(utf8Bytes);
            client.sendRaw(CRLF);
            assertThat(client.readUntilTag("u2"))
                .containsExactly("* SORT 2", "u2 OK SORT completed.");

            // Unsupported and illegal charset names return NO [BADCHARSET]
            assertThat(client.command("c1", "SORT (DATE) X-NO-SUCH-CS ALL"))
                .singleElement().asString().startsWith("c1 NO [BADCHARSET] SORT failed.");
            assertThat(client.command("c2", "UID SORT (DATE) \"bad/charset\" ALL"))
                .singleElement().asString().startsWith("c2 NO [BADCHARSET] UID SORT failed.");
            assertThat(client.command("c3", "SORT (DATE) \"\" ALL"))
                .singleElement().asString().startsWith("c3 NO [BADCHARSET] SORT failed.");

            // Unsupported charset with synchronizing literal rejects BEFORE "+ OK"
            assertThat(client.command("c4", "SORT (DATE) X-NO-SUCH-CS SUBJECT {5}"))
                .singleElement().asString().startsWith("c4 NO [BADCHARSET] SORT failed.");

            // Unsupported charset with LITERAL+ drains payload cleanly without desync
            client.sendRaw("c5 SORT (DATE) X-NO-SUCH-CS SUBJECT {5+}" + CRLF + "hello" + CRLF);
            assertThat(client.readUntilTag("c5"))
                .singleElement().asString().startsWith("c5 NO [BADCHARSET] SORT failed.");

            // Missing search criteria returns BAD even when charset is unsupported
            assertThat(client.command("c6", "SORT (DATE) X-NO-SUCH-CS"))
                .singleElement().asString().startsWith("c6 BAD ");

            // Connection remains fully synchronized and usable
            assertThat(client.command("ok1", "SORT (ARRIVAL) US-ASCII ALL"))
                .containsExactly("* SORT 1 2", "ok1 OK SORT completed.");
        }
    }

    @Test
    public void malformedSyntaxBareLfAndOversizedLiteralsWithoutDesyncOrFlushingExpunge() throws Exception {
        GreenMailUser user = greenMail.setUser("u@localhost", "u", "pwd");
        MailFolder inbox = greenMail.getManagers().getImapHostManager().getInbox(user);
        Session session = greenMail.getImap().createSession();
        inbox.store(simpleMessage(session, "s1", "b1"));
        inbox.store(simpleMessage(session, "s2", "b2"));

        try (ImapTestClient clientA = ImapTestClient.connect(greenMail.getImap());
             ImapTestClient clientB = ImapTestClient.connect(greenMail.getImap())) {
            assertThat(clientA.readGreeting()).startsWith("* OK");
            assertThat(clientA.lastLine("l1", "LOGIN u pwd")).startsWith("l1 OK ");
            assertThat(clientA.lastLine("s1", "SELECT INBOX")).startsWith("s1 OK [READ-WRITE]");

            // Session B expunges message 1 so Session A has a pending deferred EXPUNGE
            assertThat(clientB.readGreeting()).startsWith("* OK");
            assertThat(clientB.lastLine("bl1", "LOGIN u pwd")).startsWith("bl1 OK ");
            assertThat(clientB.lastLine("bs1", "SELECT INBOX")).startsWith("bs1 OK [READ-WRITE]");
            assertThat(clientB.lastLine("bs2", "STORE 1 +FLAGS (\\Deleted)")).startsWith("bs2 OK ");
            assertThat(clientB.lastLine("bs3", "EXPUNGE")).startsWith("bs3 OK ");

            String tooManyCriteria = "DATE ".repeat(SortCommandParser.MAX_SORT_CRITERIA + 1).trim();
            String[] malformed = {
                "SORT",
                "SORT   ",
                "UID SORT",
                "SORT () UTF-8 ALL",
                "SORT ( ) UTF-8 ALL",
                "SORT ( DATE) UTF-8 ALL",
                "SORT (DATE ) UTF-8 ALL",
                "SORT (DATE  SIZE) UTF-8 ALL",
                "SORT (REVERSE  DATE) UTF-8 ALL",
                "SORT (REVERSE) UTF-8 ALL",
                "SORT (DATE REVERSE) UTF-8 ALL",
                "SORT (REVERSE REVERSE DATE) UTF-8 ALL",
                "SORT (BOGUS) UTF-8 ALL",
                "SORT (\"DATE\") UTF-8 ALL",
                "SORT ({4}) UTF-8 ALL",
                "SORT ((DATE)) UTF-8 ALL",
                "SORT (DATE UTF-8 ALL",
                "SORT (DATE)UTF-8 ALL",
                "SORT (DATE)",
                "SORT (DATE) ",
                "SORT (DATE) UTF-8",
                "SORT (DATE) UTF-8 ",
                "SORT (DATE) \"UTF-8\"ALL",
                "SORT (DATE) {5}",
                "SORT (DATE) UTF]8 ALL",
                "SORT (DATE) UTF-8 CHARSET UTF-8 ALL",
                "SORT (DATE) UTF-8 ALL ",
                "SORT (DATE) UTF-8 ALL\tSEEN",
                "SORT (DATE) UTF-8 (ALL",
                "SORT (DATE) UTF-8 BOGUS",
                "SORT (DATE) UTF-8 OR",
                "SORT (" + tooManyCriteria + ") UTF-8 ALL"
            };
            int idx = 1;
            for (String cmd : malformed) {
                String tag = "m" + idx++;
                List<String> resp = clientA.command(tag, cmd);
                assertThat(resp).as("single BAD line for '%s'", cmd).hasSize(1);
                assertThat(resp.get(0)).as("BAD response for '%s'", cmd).startsWith(tag + " BAD ");
                if (cmd.startsWith("UID SORT")) {
                    assertThat(resp.get(0)).contains("<tag> UID SORT ");
                } else {
                    assertThat(resp.get(0)).contains("<tag> SORT ");
                }
            }

            // Bare-LF pipelined commands stay synchronized (missing args and unclosed '(' must not eat '\n')
            clientA.sendRaw("b1 SORT\nb2 SORT (DATE\nb3 SORT (DATE) UTF-8 2" + CRLF);
            assertThat(clientA.readUntilTag("b1"))
                .singleElement().asString().startsWith("b1 BAD ");
            assertThat(clientA.readUntilTag("b2"))
                .singleElement().asString().startsWith("b2 BAD ");
            // Deferred EXPUNGE was NEVER flushed by any malformed command; pending FETCH (FLAGS (\Deleted)) is delivered
            assertThat(clientA.readUntilTag("b3"))
                .containsExactly("* SORT 2", "* 1 FETCH (FLAGS (\\Deleted))", "b3 OK SORT completed.");

            // Stray CR rejected cleanly
            clientA.sendRaw("mCR SORT (DATE) UTF-8 ALL\rX" + CRLF);
            assertThat(clientA.readUntilTag("mCR"))
                .singleElement().asString().startsWith("mCR BAD ");
        }

        // Oversized LITERAL+ (> 64 KiB) returns BAD + * BYE and closes connection
        try (ImapTestClient client = ImapTestClient.connect(greenMail.getImap())) {
            assertThat(client.readGreeting()).startsWith("* OK");
            assertThat(client.lastLine("l1", "LOGIN u pwd")).startsWith("l1 OK ");
            assertThat(client.lastLine("s1", "SELECT INBOX")).startsWith("s1 OK [READ-WRITE]");

            client.sendLine("ov1 SORT (DATE) UTF-8 SUBJECT {65537+}");
            List<String> resp = client.readUntilTag("ov1");
            assertThat(resp.get(0)).startsWith("ov1 BAD ");
            assertThat(client.readLine()).startsWith("* BYE ");
            assertThat(client.readLine()).isNull();
        }
    }

    @Test
    public void unnotifiedTailExpungeAndExamineRecentPreservation() throws Exception {
        GreenMailUser user = greenMail.setUser("u@localhost", "u", "pwd");
        MailFolder inbox = greenMail.getManagers().getImapHostManager().getInbox(user);
        Session session = greenMail.getImap().createSession();
        long uid1 = inbox.appendMessage(simpleMessage(session, "one", "b1"), new Flags(), new Date(1000));
        long uid2 = inbox.appendMessage(simpleMessage(session, "two", "b2"), new Flags(), new Date(2000));
        inbox.appendMessage(simpleMessage(session, "three", "b3"), new Flags(), new Date(3000));

        try (ImapTestClient clientA = ImapTestClient.connect(greenMail.getImap());
             ImapTestClient clientB = ImapTestClient.connect(greenMail.getImap())) {
            assertThat(clientA.readGreeting()).startsWith("* OK");
            assertThat(clientA.lastLine("l1", "LOGIN u pwd")).startsWith("l1 OK ");
            assertThat(clientA.lastLine("e1", "EXAMINE INBOX")).startsWith("e1 OK [READ-ONLY]");

            // Session B expunges tail message (MSN 3) while Session A has not received * 3 EXPUNGE
            assertThat(clientB.readGreeting()).startsWith("* OK");
            assertThat(clientB.lastLine("bl1", "LOGIN u pwd")).startsWith("bl1 OK ");
            assertThat(clientB.lastLine("bs1", "SELECT INBOX")).startsWith("bs1 OK [READ-WRITE]");
            assertThat(clientB.lastLine("bs2", "STORE 3 +FLAGS (\\Deleted)")).startsWith("bs2 OK ");
            assertThat(clientB.lastLine("bs3", "EXPUNGE")).startsWith("bs3 OK ");

            // MSN * refers to client-visible MSN 3 (expunged), NOT MSN 2; SORT suppresses EXPUNGE
            assertThat(clientA.command("a1", "SORT (ARRIVAL) UTF-8 *"))
                .containsExactly("* SORT", "* 3 FETCH (FLAGS (\\Deleted))", "a1 OK SORT completed.");
            assertThat(clientA.command("a2", "SORT (ARRIVAL) UTF-8 2:*"))
                .containsExactly("* SORT 2", "a2 OK SORT completed.");
            assertThat(clientA.command("a3", "SORT (ARRIVAL) UTF-8 UID *"))
                .containsExactly("* SORT 2", "a3 OK SORT completed.");

            // Deliver a new message while clientA is read-only EXAMINE; verify EXISTS/RECENT and \Recent preserved
            inbox.appendMessage(simpleMessage(session, "four", "b4"), new Flags(), new Date(4000));
            List<String> sortResp = clientA.command("a4", "SORT (ARRIVAL) UTF-8 RECENT");
            assertThat(sortResp).contains("* SORT 4", "* 4 EXISTS", "* 1 RECENT", "a4 OK SORT completed.");
            assertThat(sortResp).noneMatch(line -> line.contains("EXPUNGE"));

            // \Recent is preserved under EXAMINE
            assertThat(clientA.command("a5", "SORT (ARRIVAL) UTF-8 RECENT"))
                .containsExactly("* SORT 4", "a5 OK SORT completed.");

            // UID SORT delivers deferred * 3 EXPUNGE after returning UIDs
            List<String> uidSort = clientA.command("a6", "UID SORT (ARRIVAL) UTF-8 1:2");
            assertThat(uidSort).containsExactly(
                "* SORT " + uid1 + " " + uid2,
                "* 3 EXPUNGE",
                "a6 OK UID SORT completed.");
        }
    }

    @Test
    public void nullDetachedAndClosingSessionGuards() throws Exception {
        ImapHostManager host = new ImapHostManagerImpl(new InMemoryStore());
        UserManager userManager = new UserManager(host);
        GreenMailUser user = userManager.createUser("u@localhost", "u", "pwd");
        MailFolder inbox = host.getInbox(user);
        inbox.store(simpleMessage(greenMail.getImap().createSession(), "one", "body"));

        SortCommand sortCmd = new SortCommand();
        ImapCommandFactory factory = new ImapCommandFactory();
        ImapCommand uidCmd = factory.getCommand("UID");

        // Selected folder is null -> tagged NO (never NPE)
        RecordingImapHandler handler1 = new RecordingImapHandler();
        ImapSessionImpl sessionNoFolder = new ImapSessionImpl(host, userManager, handler1, null);
        sessionNoFolder.setAuthenticated(user);
        assertThat(executeCommand(sortCmd, "s1", "(DATE) UTF-8 ALL" + CRLF, sessionNoFolder))
            .isEqualTo("s1 NO SORT failed. No mailbox selected." + CRLF);

        // Selected folder concurrently deselected/detached -> tagged NO on UID SORT
        RecordingImapHandler handler2 = new RecordingImapHandler();
        ImapSessionImpl sessionDetached = new ImapSessionImpl(host, userManager, handler2, null);
        sessionDetached.setAuthenticated(user);
        sessionDetached.setSelected(inbox, false);
        sessionDetached.getSelected().deselect();
        assertThat(executeCommand(uidCmd, "s2", "SORT (DATE) UTF-8 ALL" + CRLF, sessionDetached))
            .isEqualTo("s2 NO UID SORT failed. No mailbox selected." + CRLF);

        // Closing session (quitting handler) -> no output emitted after * BYE
        RecordingImapHandler handler3 = new RecordingImapHandler();
        ImapSessionImpl sessionClosing = new ImapSessionImpl(host, userManager, handler3, null);
        sessionClosing.setAuthenticated(user);
        sessionClosing.setSelected(inbox, false);
        handler3.close();
        assertThat(executeCommand(sortCmd, "s3", "(DATE) UTF-8 ALL" + CRLF, sessionClosing))
            .isEmpty();

        // Logged-out session (null handler) -> no output emitted after * BYE
        ImapSessionImpl sessionLoggedOut = new ImapSessionImpl(host, userManager, null, null);
        sessionLoggedOut.setAuthenticated(user);
        sessionLoggedOut.setSelected(inbox, false);
        sessionLoggedOut.closeConnection();
        assertThat(executeCommand(sortCmd, "s4", "(DATE) UTF-8 ALL" + CRLF, sessionLoggedOut))
            .isEmpty();
    }

    @Test
    public void concurrentSortAndUidSortUnderExpungeAndAppendNeverFail() throws Exception {
        GreenMailUser user = greenMail.setUser("u@localhost", "u", "pwd");
        MailFolder inbox = greenMail.getManagers().getImapHostManager().getInbox(user);
        Session session = greenMail.getImap().createSession();

        for (int i = 0; i < 10; i++) {
            inbox.appendMessage(simpleMessage(session, "init-" + i, "body-" + i), new Flags(), new Date(1000L * i));
        }

        AtomicBoolean stop = new AtomicBoolean(false);
        ConcurrencyTestSupport.runConcurrently(
            () -> {
                try (ImapTestClient writer = ImapTestClient.connect(greenMail.getImap())) {
                    assertThat(writer.readGreeting()).startsWith("* OK");
                    assertThat(writer.lastLine("l1", "LOGIN u pwd")).startsWith("l1 OK ");
                    assertThat(writer.lastLine("s1", "SELECT INBOX")).startsWith("s1 OK [READ-WRITE]");

                    for (int i = 0; i < 20; i++) {
                        inbox.appendMessage(
                            simpleMessage(session, "dyn-" + i, "payload-" + i),
                            new Flags(),
                            new Date(20_000L + i * 100L));
                        assertThat(writer.lastLine("f" + i, "STORE 1 +FLAGS (\\Deleted)")).startsWith("f" + i + " OK ");
                        assertThat(writer.lastLine("e" + i, "EXPUNGE")).startsWith("e" + i + " OK ");
                    }
                } finally {
                    stop.set(true);
                }
            },
            () -> {
                try (ImapTestClient reader = ImapTestClient.connect(greenMail.getImap())) {
                    assertThat(reader.readGreeting()).startsWith("* OK");
                    assertThat(reader.lastLine("l1", "LOGIN u pwd")).startsWith("l1 OK ");
                    assertThat(reader.lastLine("s1", "SELECT INBOX")).startsWith("s1 OK [READ-WRITE]");

                    int iter = 0;
                    while (!stop.get() || iter < 15) {
                        String tag = "r" + iter++;
                        List<String> resp = reader.command(tag, "SORT (REVERSE SUBJECT DATE) UTF-8 ALL");
                        assertThat(resp.get(0)).startsWith("* SORT");
                        assertThat(resp.get(resp.size() - 1)).isEqualTo(tag + " OK SORT completed.");
                    }
                }
            },
            () -> {
                try (ImapTestClient uidReader = ImapTestClient.connect(greenMail.getImap())) {
                    assertThat(uidReader.readGreeting()).startsWith("* OK");
                    assertThat(uidReader.lastLine("l1", "LOGIN u pwd")).startsWith("l1 OK ");
                    assertThat(uidReader.lastLine("s1", "SELECT INBOX")).startsWith("s1 OK [READ-WRITE]");

                    int iter = 0;
                    while (!stop.get() || iter < 15) {
                        String tag = "u" + iter++;
                        List<String> resp = uidReader.command(tag, "UID SORT (ARRIVAL SIZE) UTF-8 ALL");
                        assertThat(resp.get(0)).startsWith("* SORT");
                        assertThat(resp.get(resp.size() - 1)).isEqualTo(tag + " OK UID SORT completed.");
                    }
                }
            });
    }

    @Test
    public void jakartaMailSortInterop() throws Exception {
        GreenMailUser user = greenMail.setUser("u@localhost", "u", "pwd");
        MailFolder inbox = greenMail.getManagers().getImapHostManager().getInbox(user);
        Session session = greenMail.getImap().createSession();

        MimeMessage m1 = simpleMessage(session, "Re: Bravo", "body");
        m1.setFrom(new InternetAddress("Zoe <charlie@example.com>"));
        inbox.appendMessage(m1, new Flags(), new Date(3000));

        MimeMessage m2 = simpleMessage(session, "Alpha", "body");
        m2.setFrom(new InternetAddress("Amy <alice@example.com>"));
        inbox.appendMessage(m2, new Flags(), new Date(1000));

        try (Store store = greenMail.getImap().createStore()) {
            store.connect("u", "pwd");
            IMAPFolder folder = (IMAPFolder) store.getFolder("INBOX");
            folder.open(Folder.READ_ONLY);

            Message[] byFrom = folder.getSortedMessages(new org.eclipse.angus.mail.imap.SortTerm[]{
                org.eclipse.angus.mail.imap.SortTerm.FROM
            });
            assertThat(byFrom).hasSize(2);
            assertThat(byFrom[0].getSubject()).isEqualTo("Alpha");
            assertThat(byFrom[1].getSubject()).isEqualTo("Re: Bravo");

            Message[] byRevArrival = folder.getSortedMessages(new org.eclipse.angus.mail.imap.SortTerm[]{
                org.eclipse.angus.mail.imap.SortTerm.REVERSE,
                org.eclipse.angus.mail.imap.SortTerm.ARRIVAL
            });
            assertThat(byRevArrival).hasSize(2);
            assertThat(byRevArrival[0].getSubject()).isEqualTo("Re: Bravo");
            assertThat(byRevArrival[1].getSubject()).isEqualTo("Alpha");
        }
    }

    @Test
    public void sortKeysAreCaseInsensitiveAndSupportWildcardRanges() throws Exception {
        GreenMailUser user = greenMail.setUser("u@localhost", "u", "pwd");
        deliverTextMessages(user, 5, greenMail.getImap().getServerSetup());

        withOpenInbox(greenMail.getImap(), "u", "pwd", Folder.READ_WRITE, folder -> {
            // Expunge first message so MSNs (1..4) and UIDs (2..5) diverge
            folder.setFlags(new int[]{1}, new Flags(Flags.Flag.DELETED), true);
            folder.expunge();
            folder.setFlags(new int[]{2, 3}, new Flags(Flags.Flag.ANSWERED), true);
            long uid2 = folder.getUID(folder.getMessage(2));
            long uid3 = folder.getUID(folder.getMessage(3));

            SoftAssertions softly = new SoftAssertions();
            for (final String[] cmdAndExpected : new String[][]{
                {"SORT (DATE) UTF-8 answered", "2 3"},
                {"SORT (date) UTF-8 ANSWERED", "2 3"},
                {"SORT (reverse subject) utf-8 answered", "3 2"},
                {"uid sort (reverse subject) utf-8 answered", uid3 + " " + uid2},
                {"SORT (DATE) UTF-8 3:*", "3 4"}
            }) {
                Response[] ret = doCommand(folder, cmdAndExpected[0]);
                softly.assertThat(ret).as(cmdAndExpected[0]).hasSize(2);
                softly.assertThat(ret[ret.length - 1].isOK())
                    .as("%s returned %s", cmdAndExpected[0], ret[ret.length - 1]).isTrue();
                softly.assertThat(ret[0].getRest()).as(cmdAndExpected[0]).isEqualTo(cmdAndExpected[1]);
            }
            softly.assertAll();
        });
    }

    @Test
    public void sortRespectsPendingUnnotifiedHeadExpunge() throws Exception {
        GreenMailUser user = greenMail.setUser("u@localhost", "u", "pwd");
        deliverTextMessages(user, 3, greenMail.getImap().getServerSetup());

        withOpenInbox(greenMail.getImap(), "u", "pwd", Folder.READ_WRITE, folderA -> {
            assertThat(folderA.getMessageCount()).isEqualTo(3);

            // Session B expunges message 1 while Session A still sees MSNs 1, 2, 3
            withOpenInbox(greenMail.getImap(), "u", "pwd", Folder.READ_WRITE, folderB -> {
                folderB.setFlags(new int[]{1}, new Flags(Flags.Flag.DELETED), true);
                folderB.expunge();
            });

            // Session A has not received * 1 EXPUNGE yet: MSNs 2 and 3 remain 2 and 3 in SORT without EXPUNGE
            for (String[] cmdAndExpected : new String[][]{
                {"SORT (DATE) UTF-8 2", "2"},
                {"SORT (DATE) UTF-8 2:3", "2 3"}
            }) {
                Response[] ret = doOkCommand(folderA, cmdAndExpected[0]);
                assertThat(ret[0].getRest()).as(cmdAndExpected[0]).isEqualTo(cmdAndExpected[1]);
                assertThat(ret)
                    .as("%s must not emit EXPUNGE", cmdAndExpected[0])
                    .noneMatch(r -> r instanceof IMAPResponse && ((IMAPResponse) r).keyEquals("EXPUNGE"));
            }
        });
    }

    private static MimeMessage simpleMessage(Session session, String subject, String body) throws Exception {
        MimeMessage message = new MimeMessage(session);
        message.setSubject(subject, "UTF-8");
        message.setText(body, "UTF-8");
        message.setFrom(new InternetAddress("sender@localhost"));
        message.setRecipient(Message.RecipientType.TO, new InternetAddress("u@localhost"));
        return message;
    }
}
