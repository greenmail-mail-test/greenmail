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
import com.icegreen.greenmail.util.GreenMailUtil;
import com.icegreen.greenmail.util.ServerSetupTest;
import jakarta.mail.Flags;
import jakarta.mail.Folder;
import jakarta.mail.Message;
import jakarta.mail.MessagingException;
import jakarta.mail.Session;
import jakarta.mail.internet.InternetAddress;
import jakarta.mail.internet.MimeBodyPart;
import jakarta.mail.internet.MimeMessage;
import jakarta.mail.internet.MimeMultipart;
import org.assertj.core.api.SoftAssertions;
import org.eclipse.angus.mail.iap.Argument;
import org.eclipse.angus.mail.iap.Response;
import org.eclipse.angus.mail.imap.IMAPFolder;
import org.eclipse.angus.mail.imap.protocol.IMAPResponse;
import org.junit.Rule;
import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import static com.icegreen.greenmail.imap.commands.ImapCommandTestSupport.CRLF;
import static com.icegreen.greenmail.imap.commands.ImapCommandTestSupport.assertValidStates;
import static com.icegreen.greenmail.imap.commands.ImapCommandTestSupport.deliverTextMessages;
import static com.icegreen.greenmail.imap.commands.ImapCommandTestSupport.doCommand;
import static com.icegreen.greenmail.imap.commands.ImapCommandTestSupport.doOkCommand;
import static com.icegreen.greenmail.imap.commands.ImapCommandTestSupport.executeCommand;
import static com.icegreen.greenmail.imap.commands.ImapCommandTestSupport.withOpenInbox;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Protocol, concurrency, null-safety, and RFC 3501 §§6.4.4, 6.4.8, 7.2.5, 7.4.1, 9
 * regression tests for IMAP {@code SEARCH} and {@code UID SEARCH}.
 */
public class SearchCommandTest {

    @Rule
    public final GreenMailRule greenMail = new GreenMailRule(ServerSetupTest.IMAP);

    @Test
    public void selectedStateMatrixAndWireStateEnforcement() throws Exception {
        ImapCommandFactory factory = new ImapCommandFactory();
        ImapCommand cmd = factory.getCommand("SEARCH");
        assertValidStates(cmd, ImapSessionState.SELECTED);
        assertThat(cmd.validForState(null)).isFalse();

        greenMail.setUser("u@localhost", "u", "pwd");

        try (ImapTestClient client = ImapTestClient.connect(greenMail.getImap())) {
            assertThat(client.readGreeting()).startsWith("* OK");

            // NON_AUTHENTICATED state: SEARCH and UID SEARCH rejected with tagged BAD
            assertThat(client.command("n1", "SEARCH ALL"))
                .singleElement().asString().startsWith("n1 BAD ");
            assertThat(client.command("n2", "UID SEARCH ALL"))
                .singleElement().asString().startsWith("n2 BAD ");

            // AUTHENTICATED state: still rejected with tagged BAD
            assertThat(client.lastLine("l1", "LOGIN u pwd")).startsWith("l1 OK ");
            assertThat(client.command("a1", "SEARCH ALL"))
                .singleElement().asString().startsWith("a1 BAD ");
            assertThat(client.command("a2", "UID SEARCH ALL"))
                .singleElement().asString().startsWith("a2 BAD ");

            // EXAMINE (read-only SELECTED) and SELECT (read-write SELECTED) both allow SEARCH / UID SEARCH
            assertThat(client.lastLine("e1", "EXAMINE INBOX")).contains("[READ-ONLY]");
            assertThat(client.command("s1", "SEARCH ALL"))
                .containsExactly("* SEARCH", "s1 OK SEARCH completed.");
            assertThat(client.command("s2", "UID SEARCH ALL"))
                .containsExactly("* SEARCH", "s2 OK UID SEARCH completed.");

            assertThat(client.lastLine("x1", "SELECT INBOX")).contains("[READ-WRITE]");
            assertThat(client.command("s3", "search all"))
                .containsExactly("* SEARCH", "s3 OK SEARCH completed.");
            assertThat(client.command("s4", "uid search all"))
                .containsExactly("* SEARCH", "s4 OK UID SEARCH completed.");
        }
    }

    @Test
    public void flagAndKeywordKeysAndRecentNewOldUnderExamine() throws Exception {
        GreenMailUser user = greenMail.setUser("u@localhost", "u", "pwd");
        MailFolder inbox = greenMail.getManagers().getImapHostManager().getInbox(user);
        Session session = greenMail.getImap().createSession();

        // Message 1: \Answered, \Seen, user keyword "Priority", \Recent (unset below to test OLD)
        MimeMessage m1 = simpleMessage(session, "one", "body1");
        Flags f1 = new Flags();
        f1.add(Flags.Flag.ANSWERED);
        f1.add(Flags.Flag.SEEN);
        f1.add("Priority");
        inbox.appendMessage(m1, f1, new Date());

        // Message 2: \Deleted, \Draft, \Flagged, user keyword "SEEN" (distinct from \Seen!), \Recent stays set
        MimeMessage m2 = simpleMessage(session, "two", "body2");
        Flags f2 = new Flags();
        f2.add(Flags.Flag.DELETED);
        f2.add(Flags.Flag.DRAFT);
        f2.add(Flags.Flag.FLAGGED);
        f2.add("SEEN");
        inbox.appendMessage(m2, f2, new Date());

        // Message 3: \Seen + \Recent (stays RECENT, NOT NEW because \Seen is set)
        MimeMessage m3 = simpleMessage(session, "three", "body3");
        inbox.appendMessage(m3, new Flags(Flags.Flag.SEEN), new Date());

        // Mark message 1 as non-recent so OLD / RECENT / NEW are all distinctly exercised
        inbox.getMessages().get(0).setFlag(Flags.Flag.RECENT, false);

        try (ImapTestClient client = ImapTestClient.connect(greenMail.getImap())) {
            assertThat(client.readGreeting()).startsWith("* OK");
            assertThat(client.lastLine("l1", "LOGIN u pwd")).startsWith("l1 OK ");
            // Use EXAMINE so \Recent is preserved
            assertThat(client.lastLine("e1", "EXAMINE INBOX")).startsWith("e1 OK [READ-ONLY]");

            assertThat(client.command("k1", "SEARCH ANSWERED")).containsExactly("* SEARCH 1", "k1 OK SEARCH completed.");
            assertThat(client.command("k2", "SEARCH UNANSWERED")).containsExactly("* SEARCH 2 3", "k2 OK SEARCH completed.");
            assertThat(client.command("k3", "SEARCH DELETED")).containsExactly("* SEARCH 2", "k3 OK SEARCH completed.");
            assertThat(client.command("k4", "SEARCH UNDELETED")).containsExactly("* SEARCH 1 3", "k4 OK SEARCH completed.");
            assertThat(client.command("k5", "SEARCH DRAFT")).containsExactly("* SEARCH 2", "k5 OK SEARCH completed.");
            assertThat(client.command("k6", "SEARCH UNDRAFT")).containsExactly("* SEARCH 1 3", "k6 OK SEARCH completed.");
            assertThat(client.command("k7", "SEARCH FLAGGED")).containsExactly("* SEARCH 2", "k7 OK SEARCH completed.");
            assertThat(client.command("k8", "SEARCH UNFLAGGED")).containsExactly("* SEARCH 1 3", "k8 OK SEARCH completed.");
            assertThat(client.command("k9", "SEARCH SEEN")).containsExactly("* SEARCH 1 3", "k9 OK SEARCH completed.");
            assertThat(client.command("k10", "SEARCH UNSEEN")).containsExactly("* SEARCH 2", "k10 OK SEARCH completed.");
            assertThat(client.command("k11", "SEARCH RECENT")).containsExactly("* SEARCH 2 3", "k11 OK SEARCH completed.");
            assertThat(client.command("k12", "SEARCH OLD")).containsExactly("* SEARCH 1", "k12 OK SEARCH completed.");
            assertThat(client.command("k13", "SEARCH NEW")).containsExactly("* SEARCH 2", "k13 OK SEARCH completed.");

            // Case-insensitive user keyword matching and isolation from system flags
            assertThat(client.command("k14", "SEARCH KEYWORD priority"))
                .containsExactly("* SEARCH 1", "k14 OK SEARCH completed.");
            assertThat(client.command("k15", "SEARCH UNKEYWORD PRIORITY"))
                .containsExactly("* SEARCH 2 3", "k15 OK SEARCH completed.");
            // KEYWORD SEEN matches user keyword "SEEN" on msg 2, NOT \Seen on msgs 1 & 3
            assertThat(client.command("k16", "SEARCH KEYWORD SEEN"))
                .containsExactly("* SEARCH 2", "k16 OK SEARCH completed.");
            assertThat(client.command("k17", "SEARCH UNKEYWORD seen"))
                .containsExactly("* SEARCH 1 3", "k17 OK SEARCH completed.");
            assertThat(client.command("k18", "SEARCH KEYWORD ANSWERED"))
                .containsExactly("* SEARCH", "k18 OK SEARCH completed.");
        }
    }

    @Test
    public void headerTextBodyMultipartAndCharsetLiteralSearch() throws Exception {
        GreenMailUser user = greenMail.setUser("u@localhost", "u", "pwd");
        MailFolder inbox = greenMail.getManagers().getImapHostManager().getInbox(user);
        Session session = greenMail.getImap().createSession();

        // Message 1: folded + RFC 2047 custom header, base64 UTF-8 body
        String rawMsg1 = "From: =?UTF-8?Q?M=C3=BCller?= <mueller@example.com>\r\n"
            + "To: u@localhost\r\n"
            + "Subject: =?UTF-8?B?Q2Fmw6k=?=\r\n"
            + "Message-ID: <trace-101@example.com>\r\n"
            + "X-Note: hello\r\n"
            + " =?UTF-8?Q?M=C3=BCller?=\r\n"
            + "X-Empty:\r\n"
            + "MIME-Version: 1.0\r\n"
            + "Content-Type: text/plain; charset=UTF-8\r\n"
            + "Content-Transfer-Encoding: base64\r\n"
            + "\r\n"
            + "TcO8bGxlciBQaWFubw==\r\n"; // "Müller Piano"
        MimeMessage m1 = new MimeMessage(session, new ByteArrayInputStream(rawMsg1.getBytes(StandardCharsets.ISO_8859_1)));
        inbox.store(m1);

        // Message 2: multipart/mixed with text/plain + binary attachment
        MimeMessage m2 = new MimeMessage(session);
        m2.setFrom(new InternetAddress("bob@example.com"));
        m2.setRecipient(Message.RecipientType.TO, new InternetAddress("u@localhost"));
        m2.setSubject("Multipart message");
        m2.setHeader("X-Ticket", "TKT-777");
        MimeMultipart mp = new MimeMultipart();
        MimeBodyPart textPart = new MimeBodyPart();
        textPart.setText("Quarterly report inside multipart", "UTF-8");
        mp.addBodyPart(textPart);
        MimeBodyPart binPart = new MimeBodyPart();
        binPart.setContent(new byte[]{1, 2, 3, 4}, "application/octet-stream");
        mp.addBodyPart(binPart);
        m2.setContent(mp);
        m2.saveChanges();
        inbox.store(m2);

        try (ImapTestClient client = ImapTestClient.connect(greenMail.getImap())) {
            assertThat(client.readGreeting()).startsWith("* OK");
            assertThat(client.lastLine("l1", "LOGIN u pwd")).startsWith("l1 OK ");
            assertThat(client.lastLine("s1", "SELECT INBOX")).startsWith("s1 OK [READ-WRITE]");

            // Folded + RFC 2047 HEADER and empty-string header existence check
            byte[] utf8Mueller = "Müller".getBytes(StandardCharsets.UTF_8);
            client.sendRaw("h1 SEARCH CHARSET UTF-8 HEADER X-Note {" + utf8Mueller.length + "+}" + CRLF);
            client.sendBytes(utf8Mueller);
            client.sendRaw(CRLF);
            assertThat(client.readUntilTag("h1")).containsExactly("* SEARCH 1", "h1 OK SEARCH completed.");

            assertThat(client.command("h2", "SEARCH HEADER X-Empty \"\""))
                .containsExactly("* SEARCH 1", "h2 OK SEARCH completed.");
            assertThat(client.command("h3", "SEARCH HEADER X-Missing \"\""))
                .containsExactly("* SEARCH", "h3 OK SEARCH completed.");

            // Synchronizing literal for both CHARSET and SUBJECT (ISO-8859-1)
            byte[] latin1Cafe = "Café".getBytes(StandardCharsets.ISO_8859_1);
            client.sendLine("h4 SEARCH CHARSET {10}");
            assertThat(client.readLine()).startsWith("+ ");
            client.sendLine("ISO-8859-1 SUBJECT {" + latin1Cafe.length + "}");
            assertThat(client.readLine()).startsWith("+ ");
            client.sendBytes(latin1Cafe);
            client.sendRaw(CRLF);
            assertThat(client.readUntilTag("h4")).containsExactly("* SEARCH 1", "h4 OK SEARCH completed.");

            // Decoded base64 UTF-8 BODY and multipart BODY
            client.sendRaw("b1 SEARCH CHARSET \"UTF-8\" BODY {" + utf8Mueller.length + "+}" + CRLF);
            client.sendBytes(utf8Mueller);
            client.sendRaw(CRLF);
            assertThat(client.readUntilTag("b1")).containsExactly("* SEARCH 1", "b1 OK SEARCH completed.");

            assertThat(client.command("b2", "SEARCH BODY \"quarterly report\""))
                .containsExactly("* SEARCH 2", "b2 OK SEARCH completed.");

            // TEXT matches custom headers, Message-ID, header names, RFC 2047 headers, and body
            assertThat(client.command("t1", "SEARCH TEXT \"trace-101@example.com\""))
                .containsExactly("* SEARCH 1", "t1 OK SEARCH completed.");
            assertThat(client.command("t2", "SEARCH TEXT \"TKT-777\""))
                .containsExactly("* SEARCH 2", "t2 OK SEARCH completed.");
            assertThat(client.command("t3", "SEARCH TEXT \"X-Ticket\""))
                .containsExactly("* SEARCH 2", "t3 OK SEARCH completed.");
            client.sendRaw("t4 SEARCH CHARSET {5+}" + CRLF + "UTF-8 TEXT {" + utf8Mueller.length + "+}" + CRLF);
            client.sendBytes(utf8Mueller);
            client.sendRaw(CRLF);
            assertThat(client.readUntilTag("t4")).containsExactly("* SEARCH 1", "t4 OK SEARCH completed.");
        }
    }

    @Test
    public void charsetUnsupportedSynchronizingAndLiteralPlusStaySynchronized() throws Exception {
        GreenMailUser user = greenMail.setUser("u@localhost", "u", "pwd");
        MailFolder inbox = greenMail.getManagers().getImapHostManager().getInbox(user);
        inbox.store(simpleMessage(greenMail.getImap().createSession(), "hello", "world"));

        try (ImapTestClient client = ImapTestClient.connect(greenMail.getImap())) {
            assertThat(client.readGreeting()).startsWith("* OK");
            assertThat(client.lastLine("l1", "LOGIN u pwd")).startsWith("l1 OK ");
            assertThat(client.lastLine("s1", "SELECT INBOX")).startsWith("s1 OK [READ-WRITE]");

            // Unsupported charset returns NO [BADCHARSET] for SEARCH and UID SEARCH
            assertThat(client.command("c1", "SEARCH CHARSET X-NO-SUCH-CS ALL"))
                .singleElement().asString().startsWith("c1 NO [BADCHARSET] SEARCH failed.");
            assertThat(client.command("c2", "UID SEARCH CHARSET \"bad/charset\" ALL"))
                .singleElement().asString().startsWith("c2 NO [BADCHARSET] UID SEARCH failed.");
            assertThat(client.command("c3", "SEARCH CHARSET \"\" ALL"))
                .singleElement().asString().startsWith("c3 NO [BADCHARSET] SEARCH failed.");

            // Unsupported charset with synchronizing literal rejects BEFORE "+ OK"
            assertThat(client.command("c4", "SEARCH CHARSET X-NO-SUCH-CS SUBJECT {5}"))
                .singleElement().asString().startsWith("c4 NO [BADCHARSET] SEARCH failed.");

            // Unsupported charset with LITERAL+ drains payload so next command stays synchronized
            client.sendRaw("c5 SEARCH CHARSET X-NO-SUCH-CS SUBJECT {5+}" + CRLF + "hello" + CRLF);
            assertThat(client.readUntilTag("c5"))
                .singleElement().asString().startsWith("c5 NO [BADCHARSET] SEARCH failed.");

            // CR/LF inside literal charset name stays on a single response line (no response injection)
            client.sendRaw("c6 SEARCH CHARSET {11+}" + CRLF + "BAD\r\nINJECT ALL" + CRLF);
            assertThat(client.readUntilTag("c6"))
                .singleElement().asString().startsWith("c6 NO [BADCHARSET] SEARCH failed.");

            // Connection remains fully usable
            assertThat(client.command("ok1", "SEARCH ALL"))
                .containsExactly("* SEARCH 1", "ok1 OK SEARCH completed.");
        }
    }

    @Test
    public void malformedSyntaxAndOversizedLiteralsReturnBadWithoutDesyncOrFlushingExpunge() throws Exception {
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

            String[] malformed = {
                "SEARCH",
                "SEARCH   ",
                "UID SEARCH",
                "SEARCH ALL ",
                "SEARCH (ALL) ",
                "SEARCH ALL\tSEEN",
                "SEARCH (ALL",
                "SEARCH ((ALL)",
                "SEARCH ALL )",
                "SEARCH (NOT)",
                "SEARCH (OR)",
                "SEARCH ()",
                "SEARCH (SEEN)(FLAGGED)",
                "SEARCH " + "(".repeat(65) + "ALL" + ")".repeat(65),
                "SEARCH LARGER 4294967296",
                "SEARCH SINCE 31-Feb-2010",
                "SEARCH CHARSET",
                "SEARCH CHARSET UTF-8",
                "SEARCH CHARSET X-NO-SUCH-CS",
                "SEARCH KEYWORD \\Seen",
                "SEARCH KEYWORD {3}",
                "SEARCH KEYWORD *",
                "SEARCH KEYWORD foo*",
                "SEARCH UNKEYWORD foo*",
                "SEARCH %",
                "SEARCH 1:",
                "SEARCH 1:*x",
                "SEARCH OR ANSWERED",
                "SEARCH SUBJECT {65537}"
            };
            int idx = 1;
            for (String cmd : malformed) {
                String tag = "m" + idx++;
                List<String> resp = clientA.command(tag, cmd);
                assertThat(resp).as("single BAD line for '%s'", cmd).hasSize(1);
                assertThat(resp.get(0)).as("BAD response for '%s'", cmd).startsWith(tag + " BAD ");
                if (cmd.startsWith("UID SEARCH")) {
                    assertThat(resp.get(0)).contains("<tag> UID SEARCH ");
                } else {
                    assertThat(resp.get(0)).contains("<tag> SEARCH ");
                }
            }

            // Stray CR rejected cleanly
            clientA.sendRaw("mCR SEARCH ALL\rX" + CRLF);
            assertThat(clientA.readUntilTag("mCR"))
                .singleElement().asString().startsWith("mCR BAD ");

            // Deferred EXPUNGE was NEVER flushed by any of the malformed commands above,
            // while pending FETCH (FLAGS (\Deleted)) from Session B's STORE is delivered on SEARCH
            assertThat(clientA.command("check1", "SEARCH 2"))
                .containsExactly("* SEARCH 2", "* 1 FETCH (FLAGS (\\Deleted))", "check1 OK SEARCH completed.");
        }

        // Oversized LITERAL+ (> 64 KiB) returns BAD + * BYE and closes connection
        try (ImapTestClient client = ImapTestClient.connect(greenMail.getImap())) {
            assertThat(client.readGreeting()).startsWith("* OK");
            assertThat(client.lastLine("l1", "LOGIN u pwd")).startsWith("l1 OK ");
            assertThat(client.lastLine("s1", "SELECT INBOX")).startsWith("s1 OK [READ-WRITE]");

            client.sendLine("ov1 SEARCH SUBJECT {65537+}");
            List<String> resp = client.readUntilTag("ov1");
            assertThat(resp.get(0)).startsWith("ov1 BAD ");
            String bye = client.readLine();
            assertThat(bye).startsWith("* BYE ");
            assertThat(client.readLine()).isNull();
        }
    }

    @Test
    public void tailExpungeDoesNotMatchPrecedingMessageForMsnWildcard() throws Exception {
        GreenMailUser user = greenMail.setUser("u@localhost", "u", "pwd");
        MailFolder inbox = greenMail.getManagers().getImapHostManager().getInbox(user);
        Session session = greenMail.getImap().createSession();
        long uid1 = inbox.appendMessage(simpleMessage(session, "one", "b1"), new Flags(), new Date());
        long uid2 = inbox.appendMessage(simpleMessage(session, "two", "b2"), new Flags(), new Date());
        inbox.appendMessage(simpleMessage(session, "three", "b3"), new Flags(), new Date());

        try (ImapTestClient clientA = ImapTestClient.connect(greenMail.getImap());
             ImapTestClient clientB = ImapTestClient.connect(greenMail.getImap())) {
            assertThat(clientA.readGreeting()).startsWith("* OK");
            assertThat(clientA.lastLine("l1", "LOGIN u pwd")).startsWith("l1 OK ");
            assertThat(clientA.lastLine("s1", "SELECT INBOX")).startsWith("s1 OK [READ-WRITE]");

            // Session B expunges tail message (MSN 3) while Session A has not received * 3 EXPUNGE
            assertThat(clientB.readGreeting()).startsWith("* OK");
            assertThat(clientB.lastLine("bl1", "LOGIN u pwd")).startsWith("bl1 OK ");
            assertThat(clientB.lastLine("bs1", "SELECT INBOX")).startsWith("bs1 OK [READ-WRITE]");
            assertThat(clientB.lastLine("bs2", "STORE 3 +FLAGS (\\Deleted)")).startsWith("bs2 OK ");
            assertThat(clientB.lastLine("bs3", "EXPUNGE")).startsWith("bs3 OK ");

            // MSN * refers to client-visible MSN 3 (expunged), NOT MSN 2; SEARCH must suppress EXPUNGE
            assertThat(clientA.command("a1", "SEARCH *"))
                .containsExactly("* SEARCH", "* 3 FETCH (FLAGS (\\Deleted))", "a1 OK SEARCH completed.");
            assertThat(clientA.command("a2", "SEARCH 3:*"))
                .containsExactly("* SEARCH", "a2 OK SEARCH completed.");
            // 2:* covers MSN 2..3, so MSN 2 still matches
            assertThat(clientA.command("a3", "SEARCH 2:*"))
                .containsExactly("* SEARCH 2", "a3 OK SEARCH completed.");
            // UID * refers to the highest surviving UID (uid2, MSN 2)
            assertThat(clientA.command("a4", "SEARCH UID *"))
                .containsExactly("* SEARCH 2", "a4 OK SEARCH completed.");
            // Reverse and overlapping sequence ranges
            assertThat(clientA.command("a5", "SEARCH 2:1,1"))
                .containsExactly("* SEARCH 1 2", "a5 OK SEARCH completed.");

            // UID SEARCH UID * returns uid2 and delivers deferred * 3 EXPUNGE
            List<String> uidResp = clientA.command("a6", "UID SEARCH UID *");
            assertThat(uidResp).containsExactly(
                "* SEARCH " + uid2,
                "* 3 EXPUNGE",
                "a6 OK UID SEARCH completed.");

            // After EXPUNGE is delivered, MSN * now refers to MSN 2 (uid2) and UID 1:2 returns uid1 uid2
            assertThat(clientA.command("a7", "SEARCH *"))
                .containsExactly("* SEARCH 2", "a7 OK SEARCH completed.");
            assertThat(clientA.command("a8", "UID SEARCH ALL"))
                .containsExactly("* SEARCH " + uid1 + " " + uid2, "a8 OK UID SEARCH completed.");
        }
    }

    @Test
    public void unsolicitedUpdatesAndExamineRecentPreservation() throws Exception {
        GreenMailUser user = greenMail.setUser("u@localhost", "u", "pwd");
        MailFolder inbox = greenMail.getManagers().getImapHostManager().getInbox(user);
        Session session = greenMail.getImap().createSession();
        inbox.store(simpleMessage(session, "initial", "body"));

        try (ImapTestClient examiner = ImapTestClient.connect(greenMail.getImap());
             ImapTestClient writer = ImapTestClient.connect(greenMail.getImap())) {
            assertThat(examiner.readGreeting()).startsWith("* OK");
            assertThat(examiner.lastLine("l1", "LOGIN u pwd")).startsWith("l1 OK ");
            assertThat(examiner.lastLine("e1", "EXAMINE INBOX")).startsWith("e1 OK [READ-ONLY]");

            assertThat(writer.readGreeting()).startsWith("* OK");
            assertThat(writer.lastLine("wl1", "LOGIN u pwd")).startsWith("wl1 OK ");
            assertThat(writer.lastLine("ws1", "SELECT INBOX")).startsWith("ws1 OK [READ-WRITE]");
            assertThat(writer.lastLine("ws2", "STORE 1 +FLAGS (\\Flagged)")).startsWith("ws2 OK ");

            // Deliver a second message while examiner is selected read-only
            inbox.store(simpleMessage(session, "arrived", "body2"));

            List<String> searchResp = examiner.command("s1", "SEARCH ALL");
            assertThat(searchResp).contains("* SEARCH 1 2", "* 2 EXISTS", "* 1 RECENT", "s1 OK SEARCH completed.");
            assertThat(searchResp).anyMatch(line -> line.startsWith("* 1 FETCH (FLAGS (") && line.contains("\\Flagged"));

            // EXAMINE must not have cleared \Recent on the newly arrived message
            assertThat(examiner.command("s2", "SEARCH RECENT"))
                .containsExactly("* SEARCH 2", "s2 OK SEARCH completed.");
        }
    }

    @Test
    public void largeUnsigned32BitSizeAndDateBoundaryOnWire() throws Exception {
        GreenMailUser user = greenMail.setUser("u@localhost", "u", "pwd");
        MailFolder inbox = greenMail.getManagers().getImapHostManager().getInbox(user);
        Session session = greenMail.getImap().createSession();
        SimpleDateFormat fmt = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.ROOT);

        MimeMessage m1 = simpleMessage(session, "dated", "short");
        m1.setHeader("Date", "Tue, 5 Jan 2010 00:30:00 +0700");
        inbox.appendMessage(m1, new Flags(), fmt.parse("2010-01-02 12:00:00"));

        MimeMessage m2 = simpleMessage(session, "nodate", "short");
        m2.removeHeader("Date");
        inbox.appendMessage(m2, new Flags(), fmt.parse("2010-01-03 12:00:00"));

        try (ImapTestClient client = ImapTestClient.connect(greenMail.getImap())) {
            assertThat(client.readGreeting()).startsWith("* OK");
            assertThat(client.lastLine("l1", "LOGIN u pwd")).startsWith("l1 OK ");
            assertThat(client.lastLine("s1", "SELECT INBOX")).startsWith("s1 OK [READ-WRITE]");

            // Unsigned 32-bit LARGER/SMALLER boundaries (> Integer.MAX_VALUE and 0)
            assertThat(client.command("sz1", "SEARCH LARGER 0"))
                .containsExactly("* SEARCH 1 2", "sz1 OK SEARCH completed.");
            assertThat(client.command("sz2", "SEARCH SMALLER 0"))
                .containsExactly("* SEARCH", "sz2 OK SEARCH completed.");
            assertThat(client.command("sz3", "SEARCH LARGER 2147483648"))
                .containsExactly("* SEARCH", "sz3 OK SEARCH completed.");
            assertThat(client.command("sz4", "SEARCH SMALLER 4294967295"))
                .containsExactly("* SEARCH 1 2", "sz4 OK SEARCH completed.");

            // Quoted and unquoted dates, and missing Date header behavior
            assertThat(client.command("d1", "SEARCH ON \"02-Jan-2010\""))
                .containsExactly("* SEARCH 1", "d1 OK SEARCH completed.");
            assertThat(client.command("d2", "SEARCH SINCE 3-Jan-2010"))
                .containsExactly("* SEARCH 2", "d2 OK SEARCH completed.");
            assertThat(client.command("d3", "SEARCH BEFORE 3-Jan-2010"))
                .containsExactly("* SEARCH 1", "d3 OK SEARCH completed.");
            assertThat(client.command("d4", "SEARCH SENTON \"5-Jan-2010\""))
                .containsExactly("* SEARCH 1", "d4 OK SEARCH completed.");
            assertThat(client.command("d5", "SEARCH NOT SENTON 5-Jan-2010"))
                .containsExactly("* SEARCH 2", "d5 OK SEARCH completed.");
        }
    }

    @Test
    public void concurrentSearchStoreAppendAndExpunge() throws Exception {
        GreenMailUser user = greenMail.setUser("u@localhost", "u", "pwd");
        MailFolder inbox = greenMail.getManagers().getImapHostManager().getInbox(user);
        Session session = greenMail.getImap().createSession();
        for (int i = 1; i <= 10; i++) {
            inbox.store(simpleMessage(session, "seed-" + i, "body-" + i));
        }

        ConcurrencyTestSupport.runConcurrently(
            () -> {
                try (ImapTestClient c = ImapTestClient.connect(greenMail.getImap())) {
                    assertThat(c.readGreeting()).startsWith("* OK");
                    assertThat(c.lastLine("l1", "LOGIN u pwd")).startsWith("l1 OK ");
                    assertThat(c.lastLine("s1", "SELECT INBOX")).startsWith("s1 OK ");
                    for (int i = 0; i < 20; i++) {
                        List<String> r1 = c.command("q" + i, "SEARCH ALL");
                        assertThat(r1.get(0)).startsWith("* SEARCH");
                        assertThat(r1.get(r1.size() - 1)).isEqualTo("q" + i + " OK SEARCH completed.");
                        assertThat(r1).noneMatch(line -> line.endsWith(" EXPUNGE"));

                        List<String> r2 = c.command("u" + i, "UID SEARCH OR SEEN TEXT seed");
                        assertThat(r2.get(0)).startsWith("* SEARCH");
                        assertThat(r2.get(r2.size() - 1)).isEqualTo("u" + i + " OK UID SEARCH completed.");
                    }
                }
            },
            () -> {
                try (ImapTestClient c = ImapTestClient.connect(greenMail.getImap())) {
                    assertThat(c.readGreeting()).startsWith("* OK");
                    assertThat(c.lastLine("l1", "LOGIN u pwd")).startsWith("l1 OK ");
                    assertThat(c.lastLine("s1", "SELECT INBOX")).startsWith("s1 OK ");
                    for (int i = 1; i <= 10; i++) {
                        c.lastLine("f" + i, "UID STORE " + i + " +FLAGS (\\Seen)");
                        if (i % 3 == 0) {
                            c.lastLine("d" + i, "UID STORE " + i + " +FLAGS (\\Deleted)");
                            c.lastLine("e" + i, "UID EXPUNGE " + i);
                        }
                    }
                }
            },
            () -> {
                for (int i = 11; i <= 20; i++) {
                    inbox.store(simpleMessage(session, "added-" + i, "body-" + i));
                }
            }
        );
    }

    @Test
    public void nullDetachedAndClosingSessionGuards() throws Exception {
        ImapHostManager host = new ImapHostManagerImpl(new InMemoryStore());
        UserManager userManager = new UserManager(host);
        GreenMailUser user = userManager.createUser("u@localhost", "u", "pwd");
        MailFolder inbox = host.getInbox(user);

        // 1. Null selected folder -> NO SEARCH failed. No mailbox selected.
        ImapSessionImpl noSelection = new ImapSessionImpl(host, userManager, null, null);
        noSelection.setAuthenticated(user);
        String out1 = executeCommand(new SearchCommand(), "a1", " ALL", noSelection);
        assertThat(out1).isEqualTo("a1 NO SEARCH failed. No mailbox selected." + CRLF);

        // 2. Detached backing folder (deselected) -> NO UID SEARCH failed. No mailbox selected.
        ImapSessionImpl detached = new ImapSessionImpl(host, userManager, null, null);
        detached.setAuthenticated(user);
        detached.setSelected(inbox, false);
        ImapSessionFolder selectedFolder = detached.getSelected();
        selectedFolder.deselect();
        UidCommand uidCmd = new UidCommand();
        uidCmd.setCommandFactory(new ImapCommandFactory());
        String out2 = executeCommand(uidCmd, "a2", " SEARCH ALL", detached);
        assertThat(out2).isEqualTo("a2 NO UID SEARCH failed. No mailbox selected." + CRLF);

        // 3. Closing / quitting handler -> no output written after * BYE
        RecordingImapHandler quittingHandler = new RecordingImapHandler();
        quittingHandler.forceConnectionClose("Mailbox deleted");
        ImapSessionImpl closing = new ImapSessionImpl(host, userManager, quittingHandler, null);
        closing.setAuthenticated(user);
        closing.setSelected(inbox, false);
        String out3 = executeCommand(new SearchCommand(), "a3", " ALL", closing);
        assertThat(out3).isEmpty();
    }

    @Test
    public void searchAndUidSearchSequenceSetsNotFlagsAndText() throws Exception {
        GreenMailUser user = greenMail.setUser("u@localhost", "u", "pwd");
        deliverTextMessages(user, 10, greenMail.getImap().getServerSetup());

        withOpenInbox(greenMail.getImap(), "u", "pwd", Folder.READ_WRITE, folder -> {
            final Message[] messages = folder.getMessages();
            Map<Integer, Long> uids = new HashMap<>();
            for (Message msg : messages) {
                uids.put(msg.getMessageNumber(), folder.getUID(msg));
            }

            // MSN sequence sets including implicit AND of two sequence sets
            assertThat(doOkCommand(folder, "SEARCH 1")[0].getRest()).isEqualTo("1");
            assertThat(doOkCommand(folder, "SEARCH 2:2")[0].getRest()).isEqualTo("2");
            assertThat(doOkCommand(folder, "SEARCH 2:4")[0].getRest()).isEqualTo("2 3 4");
            assertThat(doOkCommand(folder, "SEARCH 1,2:4,8")[0].getRest()).isEqualTo("1 2 3 4 8");
            assertThat(doOkCommand(folder, "SEARCH 1,2:4 3,8")[0].getRest()).isEqualTo("3");

            // UID SEARCH with UID and MSN sequence sets
            assertThat(doOkCommand(folder, "UID SEARCH UID 3:*")[0].getRest())
                .isEqualTo(msnListToUidString(uids, 3, 4, 5, 6, 7, 8, 9, 10));
            assertThat(doOkCommand(folder, "UID SEARCH 1")[0].getRest()).isEqualTo(uids.get(1).toString());
            assertThat(doOkCommand(folder, "UID SEARCH 2:2")[0].getRest()).isEqualTo(uids.get(2).toString());
            assertThat(doOkCommand(folder, "UID SEARCH 2:4")[0].getRest())
                .isEqualTo(msnListToUidString(uids, 2, 3, 4));
            assertThat(doOkCommand(folder, "UID SEARCH 1,2:4,8")[0].getRest())
                .isEqualTo(msnListToUidString(uids, 1, 2, 3, 4, 8));

            // Chained parenthesized NOT flag queries
            folder.setFlags(new int[]{2, 3}, new Flags(Flags.Flag.ANSWERED), true);
            assertThat(doOkCommand(folder,
                "SEARCH NOT (ANSWERED) NOT (DELETED) NOT (SEEN) NOT (FLAGGED) ALL")[0].getRest())
                .isEqualTo("1 4 5 6 7 8 9 10");

            // Case-insensitive UID SEARCH TEXT against body and To header
            assertThat(doOkCommand(folder, "UID SEARCH TEXT conTEnt2")[0].getRest())
                .isEqualTo(uids.get(3).toString());
            assertThat(doOkCommand(folder, "UID SEARCH TEXT u@localHOST")[0].getRest())
                .isEqualTo(msnListToUidString(uids, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10));
        });
    }

    @Test
    public void searchSequenceSetWildcardsWhenMsnsAndUidsDiverge() throws Exception {
        GreenMailUser user = greenMail.setUser("u@localhost", "u", "pwd");
        deliverTextMessages(user, 10, greenMail.getImap().getServerSetup());

        withOpenInbox(greenMail.getImap(), "u", "pwd", Folder.READ_WRITE, folder -> {
            final long lastUid = folder.getUID(folder.getMessage(10));

            // Expunge the first two messages so MSNs (1..8) and UIDs (3..10) diverge
            folder.setFlags(new int[]{1, 2}, new Flags(Flags.Flag.DELETED), true);
            folder.expunge();
            folder.setFlags(new int[]{3}, new Flags(Flags.Flag.SEEN), true);

            SoftAssertions softly = new SoftAssertions();
            for (final String[] cmdAndExpected : new String[][]{
                {"SEARCH 1:*", "1 2 3 4 5 6 7 8"},
                {"SEARCH 1:* UNSEEN", "1 2 4 5 6 7 8"},
                {"SEARCH UNSEEN 2:*", "2 4 5 6 7 8"},
                {"SEARCH (1:* SEEN)", "3"},
                {"SEARCH (1:*)", "1 2 3 4 5 6 7 8"},
                {"SEARCH (*)", "8"},
                {"SEARCH (SEEN 1:*)", "3"},
                {"SEARCH *:*", "8"},
                {"SEARCH *:7", "7 8"},
                {"SEARCH *:20", "8"},
                {"SEARCH *", "8"},
                {"SEARCH 2,*", "2 8"},
                {"SEARCH 20:*", "8"},
                {"SEARCH NOT *", "1 2 3 4 5 6 7"},
                {"SEARCH UID *", "8"},
                {"UID SEARCH *", String.valueOf(lastUid)},
                {"UID SEARCH UID *", String.valueOf(lastUid)},
                {"UID SEARCH UID " + (lastUid + 1) + ":*", String.valueOf(lastUid)},
                {"UID SEARCH UID *:" + (lastUid + 1), String.valueOf(lastUid)}
            }) {
                Response[] ret = doCommand(folder, cmdAndExpected[0]);
                softly.assertThat(ret).as(cmdAndExpected[0]).hasSize(2);
                softly.assertThat(ret[ret.length - 1].isOK())
                    .as("%s returned %s", cmdAndExpected[0], ret[ret.length - 1]).isTrue();
                softly.assertThat(ret[0].getRest()).as(cmdAndExpected[0]).isEqualTo(cmdAndExpected[1]);
            }

            // Empty mailbox: SEARCH * and UID SEARCH UID * return empty SEARCH + OK
            folder.setFlags(new int[]{1, 2, 3, 4, 5, 6, 7, 8}, new Flags(Flags.Flag.DELETED), true);
            folder.expunge();
            for (String emptyCmd : new String[]{"SEARCH *", "UID SEARCH UID *"}) {
                Response[] ret = doCommand(folder, emptyCmd);
                softly.assertThat(ret).as(emptyCmd).hasSize(2);
                softly.assertThat(ret[ret.length - 1].isOK()).as(emptyCmd).isTrue();
                softly.assertThat(ret[0].getRest()).as(emptyCmd).isEmpty();
            }
            softly.assertAll();
        });
    }

    @Test
    public void searchKeysAreCaseInsensitive() throws Exception {
        GreenMailUser user = greenMail.setUser("u@localhost", "u", "pwd");
        deliverTextMessages(user, 6, greenMail.getImap().getServerSetup());

        withOpenInbox(greenMail.getImap(), "u", "pwd", Folder.READ_WRITE, folder -> {
            folder.setFlags(new int[]{2, 3}, new Flags(Flags.Flag.ANSWERED), true);
            long uid2 = folder.getUID(folder.getMessage(2));
            long uid3 = folder.getUID(folder.getMessage(3));

            SoftAssertions softly = new SoftAssertions();
            for (final String[] cmdAndExpected : new String[][]{
                {"SEARCH ANSWERED", "2 3"},
                {"SEARCH answered", "2 3"},
                {"SEARCH Not Answered", "1 4 5 6"},
                {"SEARCH or answered 5", "2 3 5"},
                {"SEARCH subject \"search 4\"", "5"},
                {"SEARCH charset utf-8 answered", "2 3"},
                {"uid search answered", uid2 + " " + uid3},
                {"uid search uid " + uid2 + ":" + uid3, uid2 + " " + uid3}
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
    public void uidSearchTextWithCharsetLiterals() throws Exception {
        GreenMailUser user = greenMail.setUser("u@localhost", "u", "pwd");

        withOpenInbox(greenMail.getImap(), "u", "pwd", Folder.READ_ONLY, folder -> {
            String[][] cases = {
                {"US-ASCII", "ABC", "1"},
                {"ISO-8859-15", "\u00c4\u00e4\u20AC", "2"},
                {"UTF-8", "\u00c4\u00e4\u03A0", "3"}
            };

            for (String[] charsetAndQuery : cases) {
                final String charset = charsetAndQuery[0];
                final String search = charsetAndQuery[1];

                MimeMessage email = GreenMailUtil.createTextEmail("u@localhost", "foo@localhost",
                    "some subject", "some content", greenMail.getImap().getServerSetup());
                email.setSubject("subject " + search, charset);
                user.deliver(email);

                final Argument arg = new Argument();
                arg.writeBytes(search.getBytes(charset));
                // Try with and without quotes around charset name
                searchAndValidateWithCharset(folder, charsetAndQuery[2], charset, arg);
                searchAndValidateWithCharset(folder, charsetAndQuery[2], '"' + charset + '"', arg);
            }
        });
    }

    @Test
    public void parenthesizedSearchKeysAndUidSequenceValidation() throws Exception {
        GreenMailUser user = greenMail.setUser("u@localhost", "u", "pwd");
        deliverTextMessages(user, 3, greenMail.getImap().getServerSetup());

        withOpenInbox(greenMail.getImap(), "u", "pwd", Folder.READ_ONLY, folder -> {
            long uid1 = folder.getUID(folder.getMessage(1));
            long uid2 = folder.getUID(folder.getMessage(2));
            long uid3 = folder.getUID(folder.getMessage(3));

            SoftAssertions softly = new SoftAssertions();
            for (String[] cmdAndExpected : new String[][]{
                {"SEARCH (UID " + uid1 + ")", "1"},
                {"SEARCH (UID *)", "3"},
                {"SEARCH (UID " + uid1 + ":" + uid2 + ")", "1 2"},
                {"UID SEARCH (UID " + uid3 + ")", String.valueOf(uid3)},
                {"SEARCH (LARGER 1)", "1 2 3"},
                {"SEARCH (SUBJECT 0)", "1"},
                {"SEARCH (FROM bar@localhost)", "1 2 3"},
                {"SEARCH (SINCE 01-Jan-2000)", "1 2 3"}
            }) {
                Response[] ret = doCommand(folder, cmdAndExpected[0]);
                softly.assertThat(ret[ret.length - 1].isOK()).as(cmdAndExpected[0]).isTrue();
                softly.assertThat(ret[0].getRest()).as(cmdAndExpected[0]).isEqualTo(cmdAndExpected[1]);
            }

            for (String invalid : new String[]{
                "SEARCH UID \"1:*\"",
                "SEARCH UID ,*",
                "SEARCH UID 1,,*",
                "SEARCH UID 1:*,",
                "SEARCH KEYWORD foo(SEEN)",
                "SEARCH 1(SEEN)",
                "SEARCH 1:*(SEEN)",
                "SEARCH SEEN(UNSEEN)",
                "SEARCH SEQUENCE_SET 1:*",
                "SEARCH sequence_set 1:*",
                "SEARCH SEEN CHARSET UTF-8 ALL",
                "SEARCH (CHARSET UTF-8 ALL)",
                "SEARCH CHARSET UTF-8 CHARSET US-ASCII ALL"
            }) {
                Response[] ret = doCommand(folder, invalid);
                softly.assertThat(ret[ret.length - 1].isBAD()).as(invalid).isTrue();
            }
            softly.assertAll();
        });
    }

    @Test
    public void searchRespectsPendingUnnotifiedHeadExpunge() throws Exception {
        GreenMailUser user = greenMail.setUser("u@localhost", "u", "pwd");
        deliverTextMessages(user, 3, greenMail.getImap().getServerSetup());

        withOpenInbox(greenMail.getImap(), "u", "pwd", Folder.READ_WRITE, folderA -> {
            assertThat(folderA.getMessageCount()).isEqualTo(3);
            long uid2 = folderA.getUID(folderA.getMessage(2));
            long uid3 = folderA.getUID(folderA.getMessage(3));

            // Session B expunges message 1 while Session A still sees MSNs 1, 2, 3
            withOpenInbox(greenMail.getImap(), "u", "pwd", Folder.READ_WRITE, folderB -> {
                folderB.setFlags(new int[]{1}, new Flags(Flags.Flag.DELETED), true);
                folderB.expunge();
            });

            // Session A has not received * 1 EXPUNGE yet: MSNs 2 and 3 remain 2 and 3 in SEARCH
            SoftAssertions softly = new SoftAssertions();
            for (String[] cmdAndExpected : new String[][]{
                {"SEARCH 1", ""},
                {"SEARCH 2", "2"},
                {"SEARCH 3", "3"},
                {"SEARCH 2:3", "2 3"},
                {"SEARCH *", "3"}
            }) {
                Response[] ret = doOkCommand(folderA, cmdAndExpected[0]);
                softly.assertThat(ret[0].getRest()).as(cmdAndExpected[0]).isEqualTo(cmdAndExpected[1]);
                softly.assertThat(ret)
                    .as("%s must not emit EXPUNGE", cmdAndExpected[0])
                    .noneMatch(r -> r instanceof IMAPResponse && ((IMAPResponse) r).keyEquals("EXPUNGE"));
            }
            softly.assertAll();

            // UID SEARCH evaluates against pre-EXPUNGE MSNs (finding uid2 & uid3) and then emits * 1 EXPUNGE
            Response[] uidSearch = doOkCommand(folderA, "UID SEARCH 2:3");
            assertThat(uidSearch[0].getRest()).isEqualTo(uid2 + " " + uid3);
            assertThat(uidSearch).anyMatch(r -> r instanceof IMAPResponse && ((IMAPResponse) r).keyEquals("EXPUNGE"));

            // After * 1 EXPUNGE has been delivered, MSNs shift to 1 and 2
            assertThat(doOkCommand(folderA, "SEARCH 1")[0].getRest()).isEqualTo("1");
            assertThat(doOkCommand(folderA, "SEARCH 2")[0].getRest()).isEqualTo("2");
            assertThat(doOkCommand(folderA, "SEARCH 3")[0].getRest()).isEmpty();
        });
    }

    private static void searchAndValidateWithCharset(IMAPFolder folder, String expected, String charset,
                                                     Argument arg) throws MessagingException {
        Response[] ret = (Response[]) folder.doCommand(
            protocol -> protocol.command("UID SEARCH CHARSET " + charset + " TEXT", arg));
        IMAPResponse response = (IMAPResponse) ret[0];
        assertThat(response.isBAD()).isFalse();
        assertThat(response.getRest()).as("Failed for charset " + charset).isEqualTo(expected);
    }

    private static String msnListToUidString(Map<Integer, Long> uids, int... msnList) {
        StringBuilder buf = new StringBuilder();
        for (int msn : msnList) {
            if (buf.length() > 0) {
                buf.append(' ');
            }
            buf.append(uids.get(msn));
        }
        return buf.toString();
    }

    private static MimeMessage simpleMessage(Session session, String subject, String body) throws Exception {
        MimeMessage message = new MimeMessage(session);
        message.setFrom(new InternetAddress("from@example.com"));
        message.setRecipient(Message.RecipientType.TO, new InternetAddress("u@localhost"));
        message.setSubject(subject);
        message.setText(body);
        return message;
    }
}
