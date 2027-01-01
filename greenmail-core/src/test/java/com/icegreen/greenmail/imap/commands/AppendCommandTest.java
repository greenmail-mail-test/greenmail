package com.icegreen.greenmail.imap.commands;

import com.icegreen.greenmail.imap.ImapHostManagerImpl;
import com.icegreen.greenmail.imap.ImapSessionImpl;
import com.icegreen.greenmail.imap.ImapSessionState;
import com.icegreen.greenmail.junit.GreenMailRule;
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
import jakarta.mail.MessagingException;
import jakarta.mail.Session;
import jakarta.mail.internet.MimeMessage;
import org.eclipse.angus.mail.imap.AppendUID;
import org.eclipse.angus.mail.imap.IMAPFolder;
import org.eclipse.angus.mail.imap.IMAPStore;
import org.junit.Rule;
import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static com.icegreen.greenmail.imap.commands.ImapCommandTestSupport.CRLF;
import static com.icegreen.greenmail.imap.commands.ImapCommandTestSupport.assertValidStates;
import static com.icegreen.greenmail.imap.commands.ImapCommandTestSupport.executeCommand;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Protocol, state, wire-parsing, flag-list, date-time, literal/{@code LITERAL+}, {@code \Noselect},
 * {@code [TRYCREATE]}, {@code [APPENDUID]}, unsolicited-response, concurrency, null-safety, and
 * Jakarta Mail tests for {@code APPEND} (RFC 3501 §6.3.11, RFC 4315 §3, RFC 2088).
 */
public class AppendCommandTest {
    private static final Pattern APPENDUID_PATTERN = Pattern.compile(
        "^[A-Za-z0-9]+ OK \\[APPENDUID (\\d+) (\\d+)] APPEND completed\\.$"
    );

    @Rule
    public final GreenMailRule greenMail = new GreenMailRule(ServerSetupTest.IMAP);

    @Test
    public void stateEnforcementCaseInsensitivityAndUidRejection() throws Exception {
        GreenMailUser user = greenMail.setUser("foo@localhost", "pwd");
        MailFolder inbox = greenMail.getManagers().getImapHostManager().getInbox(user);
        long uidValidity = inbox.getUidValidity();

        ImapCommand cmd = new ImapCommandFactory().getCommand(AppendCommand.NAME);
        assertValidStates(cmd, ImapSessionState.AUTHENTICATED, ImapSessionState.SELECTED);
        assertThat(cmd.validForState(null)).isFalse();

        try (ImapTestClient client = ImapTestClient.connect(greenMail.getImap())) {
            client.readGreeting();

            // Rejected in NON_AUTHENTICATED state without sending "+ OK"
            assertThat(client.command("n1", "APPEND INBOX {5}"))
                .containsExactly("n1 BAD Command APPEND not valid in this state");

            assertThat(client.lastLine("l0", "LOGIN foo@localhost pwd")).startsWith("l0 OK ");

            // Case-insensitive dispatch in AUTHENTICATED state
            String a1Msg = "Subject: a1\r\n\r\n";
            client.sendRaw("a1 aPpEnD INBOX {" + a1Msg.length() + "+}" + CRLF + a1Msg + CRLF);
            assertThat(client.readUntilTag("a1"))
                .containsExactly("a1 OK [APPENDUID " + uidValidity + " 1] APPEND completed.");

            // Valid in SELECT (READ-WRITE) and EXAMINE (READ-ONLY); UID APPEND rejected with BAD
            long expectedUid = 2;
            for (String selectCmd : new String[]{"SELECT INBOX", "EXAMINE INBOX"}) {
                assertThat(client.lastLine("sel", selectCmd)).startsWith("sel OK ");
                assertThat(client.lastLine("u1", "UID APPEND INBOX {5}")).startsWith("u1 BAD ");

                String body = "Subject: s" + expectedUid + "\r\n\r\n";
                client.sendRaw("s1 aPpEnD INBOX {" + body.length() + "+}" + CRLF + body + CRLF);
                List<String> lines = client.readUntilTag("s1");
                assertThat(lines.get(lines.size() - 1))
                    .isEqualTo("s1 OK [APPENDUID " + uidValidity + " " + expectedUid + "] APPEND completed.");
                expectedUid++;
            }
        }
    }

    @Test
    public void synchronizingAndNonSynchronizingLiteralsWithMailboxVariants() throws Exception {
        GreenMailUser user = greenMail.setUser("foo@localhost", "pwd");

        try (ImapTestClient client = ImapTestClient.connect(greenMail.getImap())) {
            client.readGreeting();
            assertThat(client.lastLine("l0", "LOGIN foo@localhost pwd")).startsWith("l0 OK ");

            // Create mailboxes exercising astring/quoted/UTF-7/bracketed names
            assertThat(client.lastLine("c1", "CREATE [Gmail].Sent")).startsWith("c1 OK ");
            assertThat(client.lastLine("c2", "CREATE \"My \\\"Box\\\"\"")).startsWith("c2 OK ");
            assertThat(client.lastLine("c3", "CREATE \"&AMQ-\"")).startsWith("c3 OK ");
            assertThat(client.lastLine("c4", "CREATE INBOX.Sub")).startsWith("c4 OK ");

            // 1) Synchronizing literal {n}: waits for "+ OK" before payload
            String msg1 = "Subject: sync\r\n\r\nbody1";
            client.sendLine("a1 APPEND inbox {" + msg1.length() + "}");
            assertThat(client.readLine()).isEqualTo("+ OK");
            client.sendRaw(msg1 + CRLF);
            assertThat(client.lastLine("a1")).matches(APPENDUID_PATTERN);

            // 2) Two synchronizing literals in one command (mailbox literal + message literal)
            String msg2 = "Subject: dual-sync\r\n\r\nbody2";
            client.sendLine("a2 APPEND {5}");
            assertThat(client.readLine()).isEqualTo("+ OK");
            client.sendRaw("iNbOx {" + msg2.length() + "}" + CRLF);
            assertThat(client.readLine()).isEqualTo("+ OK");
            client.sendRaw(msg2 + CRLF);
            assertThat(client.lastLine("a2")).matches(APPENDUID_PATTERN);

            // 3) LITERAL+ mailbox + LITERAL+ body + own-namespace + special names
            String ownInbox = "#mail." + user.getQualifiedMailboxName() + ".INBOX";
            String msg3 = "Subject: variant\r\n\r\nok";
            for (String mailboxExpr : new String[]{
                "{5+}" + CRLF + "INBOX",
                '"' + ownInbox + '"',
                "[Gmail].Sent",
                "\"My \\\"Box\\\"\"",
                "\"&AMQ-\"",
                "inbox.Sub"
            }) {
                client.sendRaw("v1 APPEND " + mailboxExpr + " {" + msg3.length() + "+}" + CRLF + msg3 + CRLF);
                assertThat(client.lastLine("v1"))
                    .as("APPEND to %s", mailboxExpr)
                    .matches(APPENDUID_PATTERN);
            }

            assertThat(greenMail.getManagers().getImapHostManager().getInbox(user).getMessageCount()).isEqualTo(4);
            assertThat(greenMail.getManagers().getImapHostManager().getFolder(user, "[Gmail].Sent").getMessageCount()).isEqualTo(1);
            assertThat(greenMail.getManagers().getImapHostManager().getFolder(user, "My \"Box\"").getMessageCount()).isEqualTo(1);
            assertThat(greenMail.getManagers().getImapHostManager().getFolder(user, "\u00c4").getMessageCount()).isEqualTo(1);
            assertThat(greenMail.getManagers().getImapHostManager().getFolder(user, "INBOX.Sub").getMessageCount()).isEqualTo(1);
        }
    }

    @Test
    public void optionalFlagsCustomKeywordsAndRecentRejection() throws Exception {
        GreenMailUser user = greenMail.setUser("foo@localhost", "pwd");

        try (ImapTestClient client = ImapTestClient.connect(greenMail.getImap())) {
            client.readGreeting();
            assertThat(client.lastLine("l0", "LOGIN foo@localhost pwd")).startsWith("l0 OK ");

            String payload = "Subject: flags\r\n\r\nbody";

            // Omitted flag-list -> empty flags (only server-managed \Recent)
            client.sendRaw("a1 APPEND INBOX {" + payload.length() + "+}" + CRLF + payload + CRLF);
            assertThat(client.lastLine("a1")).matches(APPENDUID_PATTERN);

            // Empty flag-list ()
            client.sendRaw("a2 APPEND INBOX () {" + payload.length() + "+}" + CRLF + payload + CRLF);
            assertThat(client.lastLine("a2")).matches(APPENDUID_PATTERN);

            // System flags (mixed case) + custom keywords
            client.sendRaw("a3 APPEND INBOX (\\seen \\Answered \\Deleted \\Draft \\Flagged $Forwarded CustomTag) {"
                + payload.length() + "+}" + CRLF + payload + CRLF);
            assertThat(client.lastLine("a3")).matches(APPENDUID_PATTERN);

            // Invalid flags (\Recent, \*, invalid keyword) must return BAD without "+ OK"
            for (String invalidFlags : new String[]{
                "(\\Recent)",
                "(\\Seen \\recent)",
                "(\\*)",
                "(\\UnknownSystem)",
                "(bad\"kw)",
                "( \\Seen)",
                "(\\Seen )"
            }) {
                assertThat(client.command("b1", "APPEND INBOX " + invalidFlags + " {5}"))
                    .as("invalid flag list %s", invalidFlags)
                    .hasSize(1)
                    .allSatisfy(line -> assertThat(line).startsWith("b1 BAD "));
            }

            // SELECT advertises newly defined custom keywords in FLAGS and PERMANENTFLAGS
            List<String> selectLines = client.command("s1", "SELECT INBOX");
            assertThat(selectLines).anyMatch(l -> l.startsWith("* FLAGS (") && l.contains("$Forwarded") && l.contains("CustomTag"));
            assertThat(selectLines).anyMatch(l -> l.startsWith("* OK [PERMANENTFLAGS (") && l.contains("$Forwarded") && l.contains("CustomTag"));

            // Verify stored flags per message
            List<StoredMessage> stored = greenMail.getManagers().getImapHostManager().getInbox(user).getMessages();
            assertThat(stored).hasSize(3);
            assertThat(stored.get(0).getFlags().getSystemFlags()).isEmpty();
            assertThat(stored.get(0).getFlags().getUserFlags()).isEmpty();
            assertThat(stored.get(1).getFlags().getSystemFlags()).isEmpty();
            assertThat(stored.get(1).getFlags().getUserFlags()).isEmpty();

            Flags m3Flags = stored.get(2).getFlags();
            assertThat(m3Flags.contains(Flags.Flag.SEEN)).isTrue();
            assertThat(m3Flags.contains(Flags.Flag.ANSWERED)).isTrue();
            assertThat(m3Flags.contains(Flags.Flag.DELETED)).isTrue();
            assertThat(m3Flags.contains(Flags.Flag.DRAFT)).isTrue();
            assertThat(m3Flags.contains(Flags.Flag.FLAGGED)).isTrue();
            assertThat(m3Flags.getUserFlags()).containsExactlyInAnyOrder("$Forwarded", "CustomTag");
        }
    }

    @Test
    public void optionalDateTimeParsingAndInternalDatePreservation() throws Exception {
        GreenMailUser user = greenMail.setUser("foo@localhost", "pwd");

        try (ImapTestClient client = ImapTestClient.connect(greenMail.getImap())) {
            client.readGreeting();
            assertThat(client.lastLine("l0", "LOGIN foo@localhost pwd")).startsWith("l0 OK ");

            String payload = "Subject: date\r\n\r\nbody";

            // Space-padded single-digit day, zero-padded, unpadded, leap day, mixed-case month
            String[][] validDates = {
                {" 7-Feb-1994 21:52:25 -0800", "1994-02-08T05:52:25Z"},
                {"07-Feb-1994 21:52:25 +0530", "1994-02-07T16:22:25Z"},
                {"7-Feb-1994 21:52:25 +0000", "1994-02-07T21:52:25Z"},
                {"29-Feb-2024 00:00:00 +0000", "2024-02-29T00:00:00Z"},
                {"18-jUl-2017 12:33:30 -0000", "2017-07-18T12:33:30Z"}
            };

            for (int i = 0; i < validDates.length; i++) {
                client.sendRaw("d" + i + " APPEND INBOX \"" + validDates[i][0] + "\" {"
                    + payload.length() + "+}" + CRLF + payload + CRLF);
                assertThat(client.lastLine("d" + i)).matches(APPENDUID_PATTERN);
            }

            // Omitted date-time defaults to current timestamp
            long beforeMs = System.currentTimeMillis() - 1000L;
            client.sendRaw("dn APPEND INBOX {" + payload.length() + "+}" + CRLF + payload + CRLF);
            assertThat(client.lastLine("dn")).matches(APPENDUID_PATTERN);
            long afterMs = System.currentTimeMillis() + 1000L;

            // Invalid date-times rejected with BAD without sending "+ OK"
            for (String invalidDate : new String[]{
                "31-Feb-2017 12:00:00 +0000",
                "29-Feb-2023 12:00:00 +0000",
                " 0-Feb-1994 12:00:00 +0000",
                "18-Foo-2017 12:00:00 +0000",
                "18-Jul-2017 24:00:00 +0000",
                "18-Jul-2017 12:60:00 +0000",
                "18-Jul-2017 12:00:60 +0000",
                "18-Jul-2017 12:00:00 +1900",
                "18-Jul-2017 12:00:00 +0060",
                "18-Jul-2017 12:00:00 +0000 extra",
                "18-Jul-17 12:00:00 +0000"
            }) {
                assertThat(client.command("bd", "APPEND INBOX \"" + invalidDate + "\" {5}"))
                    .as("invalid date %s", invalidDate)
                    .hasSize(1)
                    .allSatisfy(line -> assertThat(line).startsWith("bd BAD "));
            }

            List<StoredMessage> stored = greenMail.getManagers().getImapHostManager().getInbox(user).getMessages();
            assertThat(stored).hasSize(validDates.length + 1);
            for (int i = 0; i < validDates.length; i++) {
                assertThat(stored.get(i).getReceivedDate().toInstant())
                    .as("stored date for %s", validDates[i][0])
                    .isEqualTo(Instant.parse(validDates[i][1]));
            }
            long defaultTime = stored.get(validDates.length).getReceivedDate().getTime();
            assertThat(defaultTime).isBetween(beforeMs, afterMs);

            // FETCH INTERNALDATE succeeds for all appended messages
            assertThat(client.lastLine("s1", "SELECT INBOX")).startsWith("s1 OK ");
            List<String> fetchLines = client.command("f1", "FETCH 1:" + stored.size() + " (INTERNALDATE)");
            assertThat(fetchLines).hasSize(stored.size() + 1);
            assertThat(fetchLines.get(fetchLines.size() - 1)).startsWith("f1 OK ");
        }
    }

    @Test
    public void binaryEightBitEmptyAndHeaderlessMessages() throws Exception {
        GreenMailUser user = greenMail.setUser("foo@localhost", "pwd");

        try (ImapTestClient client = ImapTestClient.connect(greenMail.getImap())) {
            client.readGreeting();
            assertThat(client.lastLine("l0", "LOGIN foo@localhost pwd")).startsWith("l0 OK ");

            // 1) 8-bit UTF-8 message
            byte[] utf8Msg = ("Subject: UTF8\r\nContent-Type: text/plain; charset=UTF-8\r\n\r\nGr\u00fc\u00dfe \u20ac\r\n")
                .getBytes(StandardCharsets.UTF_8);
            client.sendRaw("a1 APPEND INBOX {" + utf8Msg.length + "+}" + CRLF);
            client.sendBytes(utf8Msg);
            client.sendRaw(CRLF);
            assertThat(client.lastLine("a1")).matches(APPENDUID_PATTERN);

            // 2) Raw binary octets including NUL and 0x80..0xFF in body
            ByteArrayOutputStream binOut = new ByteArrayOutputStream();
            binOut.write("Subject: bin\r\nContent-Type: application/octet-stream\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
            byte[] rawBody = new byte[]{0x00, 0x01, (byte) 0x80, (byte) 0xfe, (byte) 0xff, '\n', '\r', '\n'};
            binOut.write(rawBody);
            byte[] binMsg = binOut.toByteArray();
            client.sendRaw("a2 APPEND INBOX {" + binMsg.length + "+}" + CRLF);
            client.sendBytes(binMsg);
            client.sendRaw(CRLF);
            assertThat(client.lastLine("a2")).matches(APPENDUID_PATTERN);

            // 3) Headerless draft message
            client.sendRaw("a3 APPEND INBOX {5+}" + CRLF + "hello" + CRLF);
            assertThat(client.lastLine("a3")).matches(APPENDUID_PATTERN);

            // 4) Zero-length literal ({0+} and synchronizing {0})
            client.sendRaw("a4 APPEND INBOX {0+}" + CRLF + CRLF);
            assertThat(client.lastLine("a4")).matches(APPENDUID_PATTERN);

            client.sendLine("a5 APPEND INBOX {0}");
            assertThat(client.readLine()).isEqualTo("+ OK");
            client.sendRaw(CRLF);
            assertThat(client.lastLine("a5")).matches(APPENDUID_PATTERN);

            List<StoredMessage> stored = greenMail.getManagers().getImapHostManager().getInbox(user).getMessages();
            assertThat(stored).hasSize(5);
            assertThat((String) stored.get(0).getMimeMessage().getContent()).isEqualTo("Gr\u00fc\u00dfe \u20ac\r\n");

            ByteArrayOutputStream readBin = new ByteArrayOutputStream();
            GreenMailUtil.copyStream(stored.get(1).getMimeMessage().getInputStream(), readBin);
            assertThat(readBin.toByteArray()).isEqualTo(rawBody);
        }
    }

    @Test
    public void missingNoSelectCrossUserAndTryCreateSemantics() throws Exception {
        GreenMailUser foo = greenMail.setUser("foo@localhost", "pwd");
        GreenMailUser bar = greenMail.setUser("bar@localhost", "pwd");

        try (ImapTestClient client = ImapTestClient.connect(greenMail.getImap())) {
            client.readGreeting();
            assertThat(client.lastLine("l0", "LOGIN foo@localhost pwd")).startsWith("l0 OK ");
            assertThat(client.lastLine("s0", "SELECT INBOX")).startsWith("s0 OK ");

            // 1) Synchronizing literal to non-existent mailbox rejects BEFORE "+ OK" with [TRYCREATE]
            List<String> syncMissing = client.command("m1", "APPEND DoesNotExist {100}");
            assertThat(syncMissing).containsExactly("m1 NO [TRYCREATE] APPEND failed. No such mailbox");
            // Connection remains synchronized
            assertThat(client.lastLine("n1", "NOOP")).startsWith("n1 OK ");

            // 2) LITERAL+ (> 8 KiB chunk size) to non-existent mailbox drains payload cleanly without desync
            String largePayload = "X".repeat(20 * 1024);
            client.sendRaw("m2 APPEND DoesNotExist {" + largePayload.length() + "+}" + CRLF + largePayload + CRLF);
            assertThat(client.readUntilTag("m2"))
                .containsExactly("m2 NO [TRYCREATE] APPEND failed. No such mailbox");
            assertThat(client.lastLine("n2", "NOOP")).startsWith("n2 OK ");

            // Creating the mailbox after [TRYCREATE] allows APPEND to succeed
            assertThat(client.lastLine("c1", "CREATE DoesNotExist")).startsWith("c1 OK ");
            client.sendRaw("m3 APPEND DoesNotExist {5+}" + CRLF + "hello" + CRLF);
            assertThat(client.lastLine("m3")).matches(APPENDUID_PATTERN);

            // 3) \Noselect implicit parent and downgraded parent rejected with [TRYCREATE]
            assertThat(client.lastLine("c2", "CREATE Parent.Child")).startsWith("c2 OK ");
            assertThat(client.command("ns1", "APPEND Parent {50}"))
                .containsExactly("ns1 NO [TRYCREATE] APPEND failed. Mailbox is not selectable");
            client.sendRaw("ns2 APPEND Parent {5+}" + CRLF + "hello" + CRLF);
            assertThat(client.readUntilTag("ns2"))
                .containsExactly("ns2 NO [TRYCREATE] APPEND failed. Mailbox is not selectable");
            assertThat(greenMail.getManagers().getImapHostManager().getFolder(foo, "Parent").getMessageCount()).isZero();

            // Upgrading \Noselect Parent via CREATE allows APPEND to succeed
            assertThat(client.lastLine("c3", "CREATE Parent")).startsWith("c3 OK ");
            client.sendRaw("ns3 APPEND Parent {5+}" + CRLF + "hello" + CRLF);
            assertThat(client.lastLine("ns3")).matches(APPENDUID_PATTERN);

            // Downgrading Parent back to \Noselect via DELETE rejects APPEND again
            assertThat(client.lastLine("d1", "DELETE Parent")).startsWith("d1 OK ");
            assertThat(client.command("ns4", "APPEND Parent {50}"))
                .containsExactly("ns4 NO [TRYCREATE] APPEND failed. Mailbox is not selectable");

            // 4) Cross-user, namespace roots, invalid delimiters, malformed UTF-7, CR/LF literal name
            String otherInbox = "#mail." + bar.getQualifiedMailboxName() + ".INBOX";
            String fooRoot = "#mail." + foo.getQualifiedMailboxName();
            for (String invalidTarget : new String[]{
                '"' + otherInbox + '"',
                "\"\"",
                "\"#mail\"",
                '"' + fooRoot + '"',
                "\"a..b\"",
                "\"a.\"",
                "\".a\"",
                "\"&\"",
                "{8+}" + CRLF + "Bad" + CRLF + "* X"
            }) {
                client.sendRaw("x1 APPEND " + invalidTarget + " {5+}" + CRLF + "hello" + CRLF);
                List<String> resp = client.readUntilTag("x1");
                assertThat(resp)
                    .as("rejected target %s", invalidTarget)
                    .hasSize(1);
                assertThat(resp.get(0)).startsWith("x1 NO [TRYCREATE] ");
            }

            // Cross-user INBOX untouched and selected INBOX still active
            assertThat(greenMail.getManagers().getImapHostManager().getInbox(bar).getMessageCount()).isZero();
            assertThat(client.lastLine("chk", "CHECK")).startsWith("chk OK ");
        }
    }

    @Test
    public void malformedSyntaxOversizedLiteralAndMidLiteralEof() throws Exception {
        GreenMailUser user = greenMail.setUser("foo@localhost", "pwd");

        try (ImapTestClient client = ImapTestClient.connect(greenMail.getImap())) {
            client.readGreeting();
            assertThat(client.lastLine("l0", "LOGIN foo@localhost pwd")).startsWith("l0 OK ");

            // Syntax errors rejected with BAD (never "+ OK"), connection stays synchronized
            for (String badCmd : new String[]{
                "APPEND",
                "APPEND INBOX",
                "APPEND INBOX (\\Seen)",
                "APPEND INBOX \"18-Jul-2017 12:33:30 +0000\"",
                "APPEND INBOX \"hello\"",
                "APPEND INBOX \"18-Jul-2017 12:33:30 +0000\" (\\Seen) {5}",
                "APPEND INBOX (\\Seen) (\\Flagged) {5}",
                "APPEND \"INBOX\"{5}",
                "APPEND INBOX (\\Seen){5}",
                "APPEND INBOX \"18-Jul-2017 12:33:30 +0000\"{5}",
                "APPEND INBOX {}",
                "APPEND INBOX {abc}",
                "APPEND INBOX {-1}",
                "APPEND INBOX {5} extra",
                "APPEND INBOX {70000000}" // Oversized synchronizing literal: BAD, stays open
            }) {
                List<String> resp = client.command("b1", badCmd);
                assertThat(resp).as("BAD for %s", badCmd).hasSize(1);
                assertThat(resp.get(0)).startsWith("b1 BAD ");
            }

            // Trailing data / trailing space / stray CR after LITERAL+ payload -> BAD
            for (String badTrailer : new String[]{
                "t1 APPEND INBOX {5+}" + CRLF + "hello extra" + CRLF,
                "t1 APPEND INBOX {5+}" + CRLF + "hello " + CRLF,
                "t1 APPEND INBOX {5+}" + CRLF + "hello\rX\n",
                "t1 APPEND DoesNotExist {5+}" + CRLF + "hello extra" + CRLF
            }) {
                client.sendRaw(badTrailer);
                List<String> resp = client.readUntilTag("t1");
                assertThat(resp).hasSize(1);
                assertThat(resp.get(0)).startsWith("t1 BAD ");
            }

            // Connection still works after all syntax errors
            assertThat(client.lastLine("n1", "NOOP")).startsWith("n1 OK ");
            assertThat(greenMail.getManagers().getImapHostManager().getInbox(user).getMessageCount()).isZero();

            // Oversized LITERAL+ closes connection with BAD + BYE (RFC 2088 §4)
            client.sendLine("ov1 APPEND INBOX {70000000+}");
            assertThat(client.readLine()).startsWith("ov1 BAD ");
            assertThat(client.readLine()).startsWith("* BYE ");
            assertThat(client.readLine()).isNull();
        }

        // Mid-literal EOF (only 2 of 10 bytes sent) stores no partial message
        try (ImapTestClient client = ImapTestClient.connect(greenMail.getImap())) {
            client.readGreeting();
            assertThat(client.lastLine("l0", "LOGIN foo@localhost pwd")).startsWith("l0 OK ");
            client.sendLine("e1 APPEND INBOX {10}");
            assertThat(client.readLine()).isEqualTo("+ OK");
            client.sendRaw("hi");
        }

        // EOF immediately after LITERAL+ bytes without trailing CRLF stores no partial message
        try (ImapTestClient client = ImapTestClient.connect(greenMail.getImap())) {
            client.readGreeting();
            assertThat(client.lastLine("l0", "LOGIN foo@localhost pwd")).startsWith("l0 OK ");
            client.sendRaw("e2 APPEND INBOX {5+}" + CRLF + "hello");
        }

        // Verify server remained healthy and stored zero partial messages
        try (ImapTestClient client = ImapTestClient.connect(greenMail.getImap())) {
            client.readGreeting();
            assertThat(client.lastLine("l0", "LOGIN foo@localhost pwd")).startsWith("l0 OK ");
            assertThat(client.command("st1", "STATUS INBOX (MESSAGES)"))
                .containsExactly("* STATUS \"INBOX\" (MESSAGES 0)", "st1 OK STATUS completed.");
        }
    }

    @Test
    public void unsolicitedResponsesForSelectedExaminedAndOtherMailboxes() throws Exception {
        GreenMailUser user = greenMail.setUser("foo@localhost", "pwd");
        MailFolder inbox = greenMail.getManagers().getImapHostManager().getInbox(user);

        try (ImapTestClient client1 = ImapTestClient.connect(greenMail.getImap());
             ImapTestClient client2 = ImapTestClient.connect(greenMail.getImap())) {
            client1.readGreeting();
            client2.readGreeting();
            assertThat(client1.lastLine("l1", "LOGIN foo@localhost pwd")).startsWith("l1 OK ");
            assertThat(client2.lastLine("l2", "LOGIN foo@localhost pwd")).startsWith("l2 OK ");
            assertThat(client1.lastLine("c1", "CREATE Archive")).startsWith("c1 OK ");

            // 1) Appending to currently EXAMINEd mailbox emits EXISTS & RECENT and preserves \Recent
            assertThat(client1.lastLine("ex1", "EXAMINE INBOX")).startsWith("ex1 OK ");
            String e1 = "Subject: e1\r\n\r\n";
            client1.sendRaw("ap1 APPEND INBOX {" + e1.length() + "+}" + CRLF + e1 + CRLF);
            List<String> examineAppend = client1.readUntilTag("ap1");
            assertThat(examineAppend).containsExactly(
                "* 1 EXISTS",
                "* 1 RECENT",
                "ap1 OK [APPENDUID " + inbox.getUidValidity() + " 1] APPEND completed."
            );
            assertThat(inbox.getRecentCount(false)).isEqualTo(1);

            // 2) Appending to currently SELECTed mailbox emits EXISTS & RECENT and claims \Recent
            assertThat(client1.lastLine("sel1", "SELECT INBOX")).startsWith("sel1 OK ");
            assertThat(inbox.getRecentCount(false)).isZero();

            String s2 = "Subject: s2\r\n\r\n";
            client1.sendRaw("ap2 APPEND INBOX {" + s2.length() + "+}" + CRLF + s2 + CRLF);
            List<String> selectAppend = client1.readUntilTag("ap2");
            assertThat(selectAppend).containsExactly(
                "* 2 EXISTS",
                "* 1 RECENT",
                "ap2 OK [APPENDUID " + inbox.getUidValidity() + " 2] APPEND completed."
            );
            assertThat(inbox.getRecentCount(false)).isZero();

            // 3) Appending to a different mailbox does NOT emit EXISTS for that mailbox on client1,
            //    while client2 (watching Archive) sees EXISTS on NOOP.
            assertThat(client2.lastLine("sel2", "SELECT Archive")).startsWith("sel2 OK ");
            MailFolder archive = greenMail.getManagers().getImapHostManager().getFolder(user, "Archive");

            String a1 = "Subject: a1\r\n\r\n";
            client1.sendRaw("ap3 APPEND Archive {" + a1.length() + "+}" + CRLF + a1 + CRLF);
            List<String> otherAppend = client1.readUntilTag("ap3");
            assertThat(otherAppend).containsExactly(
                "ap3 OK [APPENDUID " + archive.getUidValidity() + " 1] APPEND completed."
            );

            List<String> noopArchive = client2.command("n2", "NOOP");
            assertThat(noopArchive).contains("* 1 EXISTS", "* 1 RECENT");
        }
    }

    @Test
    public void concurrentAppendsPreserveAscendingUidsAndConcurrentDeleteDuringUpload() throws Exception {
        GreenMailUser user = greenMail.setUser("foo@localhost", "pwd");
        MailFolder inbox = greenMail.getManagers().getImapHostManager().getInbox(user);

        // 1) Parallel APPENDs into INBOX must produce strictly ascending UIDs matching MSN order
        int threads = 4;
        int appendsPerThread = 15;
        List<Long> reportedUids = new ArrayList<>();
        List<ConcurrencyTestSupport.ThrowingRunnable> tasks = new ArrayList<>(threads);
        for (int w = 0; w < threads; w++) {
            final int worker = w;
            tasks.add(() -> {
                try (ImapTestClient client = ImapTestClient.connect(greenMail.getImap())) {
                    client.readGreeting();
                    assertThat(client.lastLine("l", "LOGIN foo@localhost pwd")).startsWith("l OK ");

                    List<Long> localUids = new ArrayList<>(appendsPerThread);
                    for (int i = 0; i < appendsPerThread; i++) {
                        // Vary payload size so MIME parsing times differ across threads
                        String body = "Subject: w" + worker + "-" + i + "\r\n\r\n" + "a".repeat((worker + 1) * 200 + i);
                        client.sendRaw("a" + i + " APPEND INBOX {" + body.length() + "+}" + CRLF + body + CRLF);
                        String tagged = client.lastLine("a" + i);
                        Matcher matcher = APPENDUID_PATTERN.matcher(tagged);
                        assertThat(matcher.matches()).as("APPENDUID response: %s", tagged).isTrue();
                        localUids.add(Long.parseLong(matcher.group(2)));
                    }
                    synchronized (reportedUids) {
                        reportedUids.addAll(localUids);
                    }
                }
            });
        }
        ConcurrencyTestSupport.runConcurrently(1, 15_000L, tasks);

        int expectedTotal = threads * appendsPerThread;
        List<StoredMessage> stored = inbox.getMessages();
        assertThat(stored).hasSize(expectedTotal);
        assertThat(reportedUids).hasSize(expectedTotal);
        Set<Long> uniqueUids = new HashSet<>(reportedUids);
        assertThat(uniqueUids).hasSize(expectedTotal);

        long prevUid = 0;
        for (StoredMessage msg : stored) {
            assertThat(msg.getUid())
                .as("UIDs in mailbox must be strictly ascending with MSN order (RFC 3501 §2.3.1.1)")
                .isGreaterThan(prevUid);
            prevUid = msg.getUid();
        }
        assertThat(inbox.getUIDNext()).isEqualTo(prevUid + 1);

        // 2) Concurrent DELETE during synchronizing APPEND upload rejects cleanly with NO [TRYCREATE]
        try (ImapTestClient uploader = ImapTestClient.connect(greenMail.getImap());
             ImapTestClient deleter = ImapTestClient.connect(greenMail.getImap())) {
            uploader.readGreeting();
            deleter.readGreeting();
            assertThat(uploader.lastLine("l1", "LOGIN foo@localhost pwd")).startsWith("l1 OK ");
            assertThat(deleter.lastLine("l2", "LOGIN foo@localhost pwd")).startsWith("l2 OK ");
            assertThat(uploader.lastLine("c1", "CREATE Ephemeral")).startsWith("c1 OK ");

            MailFolder ephemeral = greenMail.getManagers().getImapHostManager().getFolder(user, "Ephemeral");
            uploader.sendLine("ap1 APPEND Ephemeral {5}");
            assertThat(uploader.readLine()).isEqualTo("+ OK");

            // Another session deletes Ephemeral before the client transmits the literal payload
            assertThat(deleter.lastLine("d1", "DELETE Ephemeral")).startsWith("d1 OK ");

            uploader.sendRaw("hello" + CRLF);
            assertThat(uploader.readUntilTag("ap1"))
                .containsExactly("ap1 NO [TRYCREATE] APPEND failed. No such mailbox");
            // Orphaned deleted folder must NOT receive the message; connection stays synchronized
            assertThat(ephemeral.getMessageCount()).isZero();
            assertThat(uploader.lastLine("n1", "NOOP")).startsWith("n1 OK ");
        }
    }

    @Test
    public void nullSessionDependenciesAndAppendFailureReturnNoWithoutTryCreate() throws Exception {
        ImapCommand cmd = new ImapCommandFactory().getCommand(AppendCommand.NAME);

        // Null host (both synchronizing and LITERAL+)
        ImapSessionImpl nullHostSession = new ImapSessionImpl(null, null, null, null);
        GreenMailUser user = new UserManager(new ImapHostManagerImpl(new InMemoryStore()))
            .createUser("u@localhost", "u@localhost", "pwd");
        nullHostSession.setAuthenticated(user);

        String syncNoHost = executeCommand(cmd, "a1", "INBOX {5}", nullHostSession);
        assertThat(syncNoHost)
            .doesNotContain("+ OK")
            .doesNotContain("[TRYCREATE]")
            .isEqualTo("a1 NO APPEND failed. Mail store unavailable" + CRLF);

        String plusNoHost = executeCommand(cmd, "a2", "INBOX {5+}" + CRLF + "hello", nullHostSession);
        assertThat(plusNoHost)
            .doesNotContain("[TRYCREATE]")
            .isEqualTo("a2 NO APPEND failed. Mail store unavailable" + CRLF);

        // Null user (both synchronizing and LITERAL+)
        ImapHostManagerImpl host = new ImapHostManagerImpl(new InMemoryStore());
        ImapSessionImpl nullUserSession = new ImapSessionImpl(host, new UserManager(host), null, null);
        String syncNoUser = executeCommand(cmd, "a3", "INBOX {5}", nullUserSession);
        assertThat(syncNoUser)
            .doesNotContain("+ OK")
            .doesNotContain("[TRYCREATE]")
            .isEqualTo("a3 NO APPEND failed. No authenticated user" + CRLF);

        String plusNoUser = executeCommand(cmd, "a4", "INBOX {5+}" + CRLF + "hello", nullUserSession);
        assertThat(plusNoUser)
            .doesNotContain("[TRYCREATE]")
            .isEqualTo("a4 NO APPEND failed. No authenticated user" + CRLF);

        // Runtime failure inside folder.appendMessage() returns tagged NO (not uncaught crash)
        MailFolder failingFolder = (MailFolder) Proxy.newProxyInstance(
            MailFolder.class.getClassLoader(),
            new Class<?>[]{MailFolder.class},
            (proxy, method, args) -> {
                if ("isSelectable".equals(method.getName())) {
                    return Boolean.TRUE;
                }
                if ("appendMessage".equals(method.getName())) {
                    throw new IllegalStateException("Simulated MIME storage failure");
                }
                throw new UnsupportedOperationException(method.getName());
            }
        );
        ImapHostManagerImpl failingHost = new ImapHostManagerImpl(new InMemoryStore()) {
            @Override
            public MailFolder getFolder(GreenMailUser targetUser, String mailboxName, boolean mustExist) {
                return failingFolder;
            }
        };
        ImapSessionImpl failingSession = new ImapSessionImpl(failingHost, new UserManager(failingHost), null, null);
        failingSession.setAuthenticated(user);
        String appendFailed = executeCommand(cmd, "a5", "INBOX {5+}" + CRLF + "hello", failingSession);
        assertThat(appendFailed)
            .doesNotContain("[TRYCREATE]")
            .startsWith("a5 NO APPEND failed. Can not append message");
    }

    @Test
    public void jakartaMailAppendAndAppendUidRoundTrip() throws Exception {
        greenMail.setUser("foo@localhost", "pwd");

        try (IMAPStore store = greenMail.getImap().createStore()) {
            store.connect("foo@localhost", "pwd");
            try (IMAPFolder inbox = (IMAPFolder) store.getFolder("INBOX")) {
                inbox.open(Folder.READ_WRITE);

                MimeMessage msg = GreenMailUtil.createTextEmail(
                    "foo@localhost", "sender@localhost", "Jakarta Append", "Hello via APPEND",
                    greenMail.getImap().getServerSetup());
                Flags flags = new Flags();
                flags.add(Flags.Flag.SEEN);
                flags.add("$Important");
                msg.setFlags(flags, true);

                AppendUID[] appendUids = inbox.appendUIDMessages(new Message[]{msg});
                assertThat(appendUids).hasSize(1);
                assertThat(appendUids[0].uidvalidity).isEqualTo(inbox.getUIDValidity());
                assertThat(appendUids[0].uid).isEqualTo(1L);

                Message fetched = inbox.getMessageByUID(appendUids[0].uid);
                assertThat(fetched).isNotNull();
                assertThat(fetched.getSubject()).isEqualTo("Jakarta Append");
                assertThat(fetched.getFlags().contains(Flags.Flag.SEEN)).isTrue();
                assertThat(fetched.getFlags().getUserFlags()).contains("$Important");
                assertThat(fetched.getReceivedDate()).isInstanceOf(Date.class);
            }

            // Appending to a non-existent folder fails with MessagingException
            IMAPFolder missing = (IMAPFolder) store.getFolder("NoSuchBox");
            MimeMessage msg = GreenMailUtil.createTextEmail(
                "foo@localhost", "sender@localhost", "Missing", "Body",
                greenMail.getImap().getServerSetup());
            assertThatThrownBy(() -> missing.appendMessages(new Message[]{msg}))
                .isInstanceOf(MessagingException.class);
        }
    }

    @Test
    public void jakartaMailAppendRegistersPermanentKeyword() throws Exception {
        greenMail.setUser("foo@localhost", "pwd");

        try (IMAPStore store = greenMail.getImap().createStore()) {
            store.connect("foo@localhost", "pwd");
            try (IMAPFolder inbox = (IMAPFolder) store.getFolder("INBOX")) {
                inbox.open(Folder.READ_WRITE);
                assertThat(inbox.getPermanentFlags().contains("MyKeyword")).isFalse();

                MimeMessage message = new MimeMessage((Session) null);
                message.setSubject("append permanent flag");
                message.setText("content");
                message.setFlags(new Flags("MyKeyword"), true);

                inbox.appendMessages(new Message[]{message});
                inbox.close(true);
                inbox.open(Folder.READ_WRITE);

                assertThat(inbox.getPermanentFlags().contains("MyKeyword")).isTrue();
            }
        }
    }
}
