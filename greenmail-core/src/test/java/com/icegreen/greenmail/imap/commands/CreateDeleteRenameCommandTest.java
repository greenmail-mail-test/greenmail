package com.icegreen.greenmail.imap.commands;

import com.icegreen.greenmail.imap.ImapConstants;
import com.icegreen.greenmail.imap.ImapRequestLineReader;
import com.icegreen.greenmail.imap.ImapResponse;
import com.icegreen.greenmail.imap.ImapSessionImpl;
import com.icegreen.greenmail.imap.ImapSessionState;
import com.icegreen.greenmail.junit.GreenMailRule;
import com.icegreen.greenmail.store.MailFolder;
import com.icegreen.greenmail.user.GreenMailUser;
import com.icegreen.greenmail.user.UserManager;
import com.icegreen.greenmail.util.GreenMailUtil;
import com.icegreen.greenmail.util.ServerSetupTest;
import jakarta.mail.Flags;
import jakarta.mail.Folder;
import org.eclipse.angus.mail.imap.IMAPFolder;
import org.eclipse.angus.mail.imap.IMAPStore;
import org.junit.Rule;
import org.junit.Test;

import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Protocol, state, wire-parsing, UIDVALIDITY, and concurrency tests for
 * {@code CREATE} (RFC 3501 §6.3.3), {@code DELETE} (RFC 3501 §6.3.4), and
 * {@code RENAME} (RFC 3501 §6.3.5).
 */
public class CreateDeleteRenameCommandTest {
    private static final String CRLF = "\r\n";
    private static final Pattern UIDVALIDITY_PATTERN = Pattern.compile("\\[UIDVALIDITY (\\d+)]");

    @Rule
    public final GreenMailRule greenMail = new GreenMailRule(ServerSetupTest.SMTP_IMAP);

    @Test
    public void stateEnforcementAndUidRejection() throws Exception {
        greenMail.setUser("foo@localhost", "pwd");

        // Direct validForState contract checks
        ImapCommandFactory factory = new ImapCommandFactory();
        for (String name : new String[]{"CREATE", "DELETE", "RENAME"}) {
            ImapCommand cmd = factory.getCommand(name);
            assertThat(cmd).as(name).isNotNull();
            assertThat(cmd.validForState(ImapSessionState.NON_AUTHENTICATED)).as(name + " NON_AUTH").isFalse();
            assertThat(cmd.validForState(ImapSessionState.AUTHENTICATED)).as(name + " AUTH").isTrue();
            assertThat(cmd.validForState(ImapSessionState.SELECTED)).as(name + " SELECTED").isTrue();
            assertThat(cmd.validForState(ImapSessionState.LOGOUT)).as(name + " LOGOUT").isFalse();
            assertThat(cmd.validForState(null)).as(name + " null").isFalse();
        }

        String host = greenMail.getImap().getBindTo();
        int port = greenMail.getImap().getPort();
        try (Socket socket = new Socket(host, port);
             OutputStream out = socket.getOutputStream();
             BufferedReader in = reader(socket)) {
            socket.setSoTimeout(5000);
            in.readLine();

            // Rejected in NON_AUTHENTICATED state with tagged BAD
            send(out, "n1 CREATE Work" + CRLF);
            assertThat(readUntilTag(in, "n1")).containsExactly("n1 BAD Command CREATE not valid in this state");
            send(out, "n2 DELETE INBOX" + CRLF);
            assertThat(readUntilTag(in, "n2")).containsExactly("n2 BAD Command DELETE not valid in this state");
            send(out, "n3 RENAME INBOX Archive" + CRLF);
            assertThat(readUntilTag(in, "n3")).containsExactly("n3 BAD Command RENAME not valid in this state");

            login(out, in, "foo@localhost", "pwd");
            send(out, "s1 SELECT INBOX" + CRLF);
            assertThat(lastLine(readUntilTag(in, "s1"))).startsWith("s1 OK [READ-WRITE]");

            // UID prefix must be rejected with tagged BAD without mutating mailboxes
            send(out, "u1 UID CREATE Work" + CRLF);
            assertThat(lastLine(readUntilTag(in, "u1"))).startsWith("u1 BAD ");
            send(out, "u2 UID DELETE INBOX" + CRLF);
            assertThat(lastLine(readUntilTag(in, "u2"))).startsWith("u2 BAD ");
            send(out, "u3 UID RENAME INBOX Archive" + CRLF);
            assertThat(lastLine(readUntilTag(in, "u3"))).startsWith("u3 BAD ");

            // Case-insensitive command dispatch works in AUTHENTICATED and SELECTED states
            send(out, "c1 cReAtE Work" + CRLF);
            assertThat(readUntilTag(in, "c1")).containsExactly("c1 OK CREATE completed.");
            send(out, "r1 rEnAmE Work WorkRenamed" + CRLF);
            assertThat(readUntilTag(in, "r1")).containsExactly("r1 OK RENAME completed.");
            send(out, "d1 dElEtE WorkRenamed" + CRLF);
            assertThat(readUntilTag(in, "d1")).containsExactly("d1 OK DELETE completed.");
        }
    }

    @Test
    public void createRfcRulesAstringFormsAndControlCharRejection() throws Exception {
        GreenMailUser user = greenMail.setUser("foo@localhost", "pwd");
        String userNs = ImapConstants.USER_NAMESPACE + "." + user.getQualifiedMailboxName();

        String host = greenMail.getImap().getBindTo();
        int port = greenMail.getImap().getPort();
        try (Socket socket = new Socket(host, port);
             OutputStream out = socket.getOutputStream();
             BufferedReader in = reader(socket)) {
            socket.setSoTimeout(5000);
            in.readLine();
            login(out, in, "foo@localhost", "pwd");

            // 1) Cannot create INBOX (any case, trailing delimiter, or qualified)
            int n = 1;
            for (String inboxVariant : new String[]{
                "INBOX", "inbox", "InBoX", "\"INBOX.\"", "\"" + userNs + ".INBOX\""
            }) {
                String tag = "i" + n++;
                send(out, tag + " CREATE " + inboxVariant + CRLF);
                assertThat(lastLine(readUntilTag(in, tag))).as(inboxVariant).startsWith(tag + " NO ");
            }

            // 2) Trailing single delimiter ignored (RFC 3501 §6.3.3); duplicate rejected
            send(out, "c1 CREATE owatagusiam." + CRLF);
            assertThat(readUntilTag(in, "c1")).containsExactly("c1 OK CREATE completed.");
            send(out, "c2 CREATE owatagusiam" + CRLF);
            assertThat(lastLine(readUntilTag(in, "c2"))).startsWith("c2 NO ");
            send(out, "c3 CREATE OWATAGUSIAM" + CRLF);
            assertThat(lastLine(readUntilTag(in, "c3"))).startsWith("c3 NO ");
            send(out, "c4 CREATE owatagusiam.blurdybloop" + CRLF);
            assertThat(readUntilTag(in, "c4")).containsExactly("c4 OK CREATE completed.");

            // 3) Intermediate \Noselect parent created and later upgraded to selectable
            send(out, "c5 CREATE foo.bar.zap" + CRLF);
            assertThat(readUntilTag(in, "c5")).containsExactly("c5 OK CREATE completed.");
            send(out, "l1 LIST \"\" \"foo*\"" + CRLF);
            List<String> fooList = readUntilTag(in, "l1");
            assertThat(fooList).contains(
                "* LIST (\\Noselect) \".\" \"foo\"",
                "* LIST (\\Noselect) \".\" \"foo.bar\"",
                "* LIST () \".\" \"foo.bar.zap\""
            );
            send(out, "c6 CREATE foo" + CRLF);
            assertThat(readUntilTag(in, "c6")).containsExactly("c6 OK CREATE completed.");
            send(out, "c7 CREATE foo" + CRLF);
            assertThat(lastLine(readUntilTag(in, "c7"))).startsWith("c7 NO ");

            // 4) All astring forms: ASTRING-CHAR ']', quoted escapes, synchronizing literal, LITERAL+, modified UTF-7
            send(out, "a1 CREATE [Gmail]" + CRLF);
            assertThat(readUntilTag(in, "a1")).containsExactly("a1 OK CREATE completed.");

            send(out, "a2 CREATE \"My \\\"Quoted\\\" Box\"" + CRLF);
            assertThat(readUntilTag(in, "a2")).containsExactly("a2 OK CREATE completed.");

            send(out, "a3 CREATE {7}" + CRLF);
            assertThat(in.readLine()).isEqualTo("+ OK");
            send(out, "SyncLit" + CRLF);
            assertThat(readUntilTag(in, "a3")).containsExactly("a3 OK CREATE completed.");

            send(out, "a4 CREATE {7+}" + CRLF + "PlusLit" + CRLF);
            assertThat(readUntilTag(in, "a4")).containsExactly("a4 OK CREATE completed.");

            send(out, "a5 CREATE \"Entw&APw-rfe\"" + CRLF);
            assertThat(readUntilTag(in, "a5")).containsExactly("a5 OK CREATE completed.");

            // 5) Empty names and NUL literal names (RFC 3501 §9 CHAR8 excludes %x00) rejected with single-line NO
            send(out, "b1 CREATE \"\"" + CRLF);
            assertThat(lastLine(readUntilTag(in, "b1"))).startsWith("b1 NO ");
            send(out, "b2 CREATE {0+}" + CRLF + CRLF);
            assertThat(lastLine(readUntilTag(in, "b2"))).startsWith("b2 NO ");

            send(out, "b4 CREATE {5+}" + CRLF + "a\0b\0c" + CRLF);
            List<String> nulLines = readUntilTag(in, "b4");
            assertThat(nulLines).hasSize(1);
            assertThat(nulLines.get(0)).startsWith("b4 NO ").contains("Invalid mailbox name");

            // Modified UTF-7 encoded NUL ("&AAA-") is valid ASCII on the wire but decodes to U+0000
            send(out, "b4b CREATE \"a&AAA-b\"" + CRLF);
            List<String> utf7NulLines = readUntilTag(in, "b4b");
            assertThat(utf7NulLines).hasSize(1);
            assertThat(utf7NulLines.get(0)).startsWith("b4b NO ").contains("Invalid mailbox name");

            // Duplicate CREATE with CR/LF literal must not inject extra response lines
            send(out, "b5 CREATE {8+}" + CRLF + "ok" + CRLF + "name" + CRLF);
            assertThat(readUntilTag(in, "b5")).containsExactly("b5 OK CREATE completed.");
            send(out, "b6 CREATE {8+}" + CRLF + "ok" + CRLF + "name" + CRLF);
            List<String> dupCrlf = readUntilTag(in, "b6");
            assertThat(dupCrlf).hasSize(1);
            assertThat(dupCrlf.get(0)).startsWith("b6 NO ");

            // LIST encodes CR/LF via modified UTF-7 (single line, no injection) and NUL box was not created
            send(out, "l2 LIST \"\" \"*\"" + CRLF);
            List<String> allList = readUntilTag(in, "l2");
            assertThat(allList).noneMatch(l -> l.contains("a\0"));
            assertThat(allList).anyMatch(l -> l.startsWith("* LIST () \".\" \"ok&AA0ACg-name\""));
        }
    }

    @Test
    public void deleteInboxKeepsInboxSelectedInSelectAndExamineStates() throws Exception {
        greenMail.setUser("foo@localhost", "pwd");
        GreenMailUtil.sendTextEmail("foo@localhost", "from@localhost", "keep me", "body",
            greenMail.getSmtp().getServerSetup());

        String host = greenMail.getImap().getBindTo();
        int port = greenMail.getImap().getPort();
        try (Socket socket = new Socket(host, port);
             OutputStream out = socket.getOutputStream();
             BufferedReader in = reader(socket)) {
            socket.setSoTimeout(5000);
            in.readLine();
            login(out, in, "foo@localhost", "pwd");

            // Test both SELECT (read-write) and EXAMINE (read-only)
            for (String selectCmd : new String[]{"SELECT INBOX", "EXAMINE INBOX"}) {
                send(out, "s1 " + selectCmd + CRLF);
                assertThat(lastLine(readUntilTag(in, "s1"))).startsWith("s1 OK ");

                // Attempting DELETE INBOX (and case variant) must return NO AND keep INBOX selected!
                send(out, "d1 DELETE INBOX" + CRLF);
                assertThat(lastLine(readUntilTag(in, "d1"))).startsWith("d1 NO ");

                send(out, "d2 DELETE inbox" + CRLF);
                assertThat(lastLine(readUntilTag(in, "d2"))).startsWith("d2 NO ");

                // Selected-state FETCH must still succeed (proving INBOX was NOT deselected)
                send(out, "f1 FETCH 1 (UID)" + CRLF);
                List<String> fetchLines = readUntilTag(in, "f1");
                assertThat(fetchLines).anyMatch(l -> l.startsWith("* 1 FETCH (UID "));
                assertThat(lastLine(fetchLines)).startsWith("f1 OK ");
            }
        }
    }

    @Test
    public void deleteHierarchyNoselectSubscriptionsAndSelectedSessions() throws Exception {
        greenMail.setUser("foo@localhost", "pwd");

        String host = greenMail.getImap().getBindTo();
        int port = greenMail.getImap().getPort();
        try (Socket s1 = new Socket(host, port);
             OutputStream out1 = s1.getOutputStream();
             BufferedReader in1 = reader(s1);
             Socket s2 = new Socket(host, port);
             OutputStream out2 = s2.getOutputStream();
             BufferedReader in2 = reader(s2)) {
            s1.setSoTimeout(5000);
            s2.setSoTimeout(5000);
            in1.readLine();
            in2.readLine();
            login(out1, in1, "foo@localhost", "pwd");
            login(out2, in2, "foo@localhost", "pwd");

            // RFC 3501 §6.3.4 example 1: \Noselect parent with child cannot be deleted until child is deleted
            send(out1, "c1 CREATE foo.bar" + CRLF);
            assertThat(readUntilTag(in1, "c1")).containsExactly("c1 OK CREATE completed.");
            send(out1, "sub1 SUBSCRIBE foo.bar" + CRLF);
            assertThat(readUntilTag(in1, "sub1")).containsExactly("sub1 OK SUBSCRIBE completed.");

            send(out1, "d1 DELETE foo" + CRLF);
            assertThat(lastLine(readUntilTag(in1, "d1"))).startsWith("d1 NO ");

            send(out1, "d2 DELETE foo.bar" + CRLF);
            assertThat(readUntilTag(in1, "d2")).containsExactly("d2 OK DELETE completed.");

            // foo remains \Noselect with no children and can now be deleted
            send(out1, "l1 LIST \"\" \"foo*\"" + CRLF);
            assertThat(readUntilTag(in1, "l1")).containsExactly(
                "* LIST (\\Noselect) \".\" \"foo\"",
                "l1 OK LIST completed."
            );
            send(out1, "d3 DELETE foo" + CRLF);
            assertThat(readUntilTag(in1, "d3")).containsExactly("d3 OK DELETE completed.");

            // Subscription to deleted foo.bar is preserved as \Noselect in LSUB
            send(out1, "lsub1 LSUB \"\" \"*\"" + CRLF);
            assertThat(readUntilTag(in1, "lsub1")).containsExactly(
                "* LSUB (\\Noselect) \".\" \"foo.bar\"",
                "lsub1 OK LSUB completed."
            );

            // RFC 3501 §6.3.4 example 2: selectable parent with child becomes \Noselect while child stays selected
            send(out1, "c2 CREATE parent" + CRLF);
            assertThat(readUntilTag(in1, "c2")).containsExactly("c2 OK CREATE completed.");
            send(out1, "c3 CREATE parent.child" + CRLF);
            assertThat(readUntilTag(in1, "c3")).containsExactly("c3 OK CREATE completed.");
            send(out1, "sel1 SELECT parent.child" + CRLF);
            assertThat(lastLine(readUntilTag(in1, "sel1"))).startsWith("sel1 OK [READ-WRITE]");

            send(out1, "d4 DELETE parent" + CRLF);
            assertThat(readUntilTag(in1, "d4")).containsExactly("d4 OK DELETE completed.");

            // parent is now \Noselect, parent.child still exists and remains selected in s1
            send(out1, "l2 LIST \"\" \"parent*\"" + CRLF);
            assertThat(readUntilTag(in1, "l2")).contains(
                "* LIST (\\Noselect) \".\" \"parent\"",
                "* LIST () \".\" \"parent.child\""
            );
            send(out1, "chk1 CHECK" + CRLF);
            assertThat(readUntilTag(in1, "chk1")).containsExactly("chk1 OK CHECK completed.");

            // Deleting a currently selected non-INBOX mailbox:
            // s1 (issuer) deselects to AUTHENTICATED and gets OK; s2 (other session) receives * BYE and closes
            send(out2, "sel2 SELECT parent.child" + CRLF);
            assertThat(lastLine(readUntilTag(in2, "sel2"))).startsWith("sel2 OK [READ-WRITE]");

            send(out1, "d5 DELETE parent.child" + CRLF);
            assertThat(readUntilTag(in1, "d5")).containsExactly("d5 OK DELETE completed.");

            // s1 is now deselected (AUTHENTICATED state): selected-state CHECK must return BAD
            send(out1, "chk2 CHECK" + CRLF);
            assertThat(lastLine(readUntilTag(in1, "chk2"))).startsWith("chk2 BAD ");

            // s2 receives * BYE and EOF
            String byeLine = in2.readLine();
            assertThat(byeLine).startsWith("* BYE ").contains("deleted");
            assertThat(in2.readLine()).isNull();
        }
    }

    @Test
    public void renameRfcRulesNoselectParentInvalidTargetsAndUidValidity() throws Exception {
        greenMail.setUser("foo@localhost", "pwd");

        String host = greenMail.getImap().getBindTo();
        int port = greenMail.getImap().getPort();
        try (Socket socket = new Socket(host, port);
             OutputStream out = socket.getOutputStream();
             BufferedReader in = reader(socket)) {
            socket.setSoTimeout(5000);
            in.readLine();
            login(out, in, "foo@localhost", "pwd");

            // RFC 3501 §6.3.5 example: renaming selectable leaf and \Noselect parent with inferiors
            send(out, "c1 CREATE blurdybloop" + CRLF);
            assertThat(readUntilTag(in, "c1")).containsExactly("c1 OK CREATE completed.");
            send(out, "c2 CREATE foo.bar" + CRLF);
            assertThat(readUntilTag(in, "c2")).containsExactly("c2 OK CREATE completed.");

            send(out, "r1 RENAME blurdybloop sarasoop" + CRLF);
            assertThat(readUntilTag(in, "r1")).containsExactly("r1 OK RENAME completed.");
            send(out, "r2 RENAME foo zowie" + CRLF);
            assertThat(readUntilTag(in, "r2")).containsExactly("r2 OK RENAME completed.");

            send(out, "l1 LIST \"\" \"*\"" + CRLF);
            assertThat(readUntilTag(in, "l1")).contains(
                "* LIST () \".\" \"INBOX\"",
                "* LIST () \".\" \"sarasoop\"",
                "* LIST (\\Noselect) \".\" \"zowie\"",
                "* LIST () \".\" \"zowie.bar\""
            ).noneMatch(l -> l.contains("blurdybloop") || l.contains("\"foo\""));

            // Reject invalid RENAME targets without mutating hierarchy
            send(out, "e1 RENAME doesnotexist target" + CRLF);
            assertThat(lastLine(readUntilTag(in, "e1"))).startsWith("e1 NO ");
            send(out, "e2 RENAME sarasoop INBOX" + CRLF);
            assertThat(lastLine(readUntilTag(in, "e2"))).startsWith("e2 NO ");
            send(out, "e3 RENAME sarasoop SARASOOP" + CRLF);
            assertThat(lastLine(readUntilTag(in, "e3"))).startsWith("e3 NO ");
            send(out, "e4 RENAME sarasoop zowie" + CRLF); // existing \Noselect target
            assertThat(lastLine(readUntilTag(in, "e4"))).startsWith("e4 NO ");
            send(out, "e5 RENAME zowie zowie.bar.loop" + CRLF); // self-descendant
            assertThat(lastLine(readUntilTag(in, "e5"))).startsWith("e5 NO ");
            send(out, "e6 RENAME sarasoop missingparent.target" + CRLF); // missing parent
            assertThat(lastLine(readUntilTag(in, "e6"))).startsWith("e6 NO ");
            send(out, "e7 RENAME sarasoop {5+}" + CRLF + "a\0b\0c" + CRLF); // NUL in target
            List<String> nulErr = readUntilTag(in, "e7");
            assertThat(nulErr).hasSize(1);
            assertThat(nulErr.get(0)).startsWith("e7 NO ").contains("Invalid target mailbox name");

            send(out, "e8 RENAME sarasoop \"a&AAA-b\"" + CRLF); // Modified UTF-7 NUL in target
            List<String> utf7NulErr = readUntilTag(in, "e8");
            assertThat(utf7NulErr).hasSize(1);
            assertThat(utf7NulErr.get(0)).startsWith("e8 NO ").contains("Invalid target mailbox name");

            // Synchronizing literals and LITERAL+ for both RENAME arguments
            send(out, "r4 RENAME {8}" + CRLF);
            assertThat(in.readLine()).isEqualTo("+ OK");
            send(out, "sarasoop {9+}" + CRLF + "LitTarget" + CRLF);
            assertThat(readUntilTag(in, "r4")).containsExactly("r4 OK RENAME completed.");

            // UIDVALIDITY must strictly increase across DELETE -> CREATE and RENAME -> CREATE in the same second
            send(out, "s1 SELECT LitTarget" + CRLF);
            long uv1 = extractUidValidity(readUntilTag(in, "s1"));
            send(out, "d1 DELETE LitTarget" + CRLF);
            assertThat(readUntilTag(in, "d1")).containsExactly("d1 OK DELETE completed.");
            send(out, "c4 CREATE LitTarget" + CRLF);
            assertThat(readUntilTag(in, "c4")).containsExactly("c4 OK CREATE completed.");
            send(out, "s2 SELECT LitTarget" + CRLF);
            long uv2 = extractUidValidity(readUntilTag(in, "s2"));
            assertThat(uv2).isGreaterThan(uv1);

            send(out, "r5 RENAME LitTarget LitTargetMoved" + CRLF);
            assertThat(readUntilTag(in, "r5")).containsExactly("r5 OK RENAME completed.");
            send(out, "c5 CREATE LitTarget" + CRLF);
            assertThat(readUntilTag(in, "c5")).containsExactly("c5 OK CREATE completed.");
            send(out, "s3 SELECT LitTarget" + CRLF);
            long uv3 = extractUidValidity(readUntilTag(in, "s3"));
            assertThat(uv3).isGreaterThan(uv2);
        }
    }

    @Test
    public void renameInboxMovesMessagesWithFlagsPreservesInferiorsAndNotifiesSelectedSessions() throws Exception {
        GreenMailUser user = greenMail.setUser("foo@localhost", "pwd");
        MailFolder inbox = greenMail.getManagers().getImapHostManager().getInbox(user);
        long inboxUidValidity = inbox.getUidValidity();

        GreenMailUtil.sendTextEmail("foo@localhost", "from@localhost", "m1", "body1",
            greenMail.getSmtp().getServerSetup());
        GreenMailUtil.sendTextEmail("foo@localhost", "from@localhost", "m2", "body2",
            greenMail.getSmtp().getServerSetup());

        String host = greenMail.getImap().getBindTo();
        int port = greenMail.getImap().getPort();
        try (Socket s1 = new Socket(host, port);
             OutputStream out1 = s1.getOutputStream();
             BufferedReader in1 = reader(s1);
             Socket s2 = new Socket(host, port);
             OutputStream out2 = s2.getOutputStream();
             BufferedReader in2 = reader(s2)) {
            s1.setSoTimeout(5000);
            s2.setSoTimeout(5000);
            in1.readLine();
            in2.readLine();
            login(out1, in1, "foo@localhost", "pwd");
            login(out2, in2, "foo@localhost", "pwd");

            // Create an INBOX inferior and set flags + custom keyword on message 1
            send(out1, "c1 CREATE INBOX.Sub" + CRLF);
            assertThat(readUntilTag(in1, "c1")).containsExactly("c1 OK CREATE completed.");
            send(out1, "sel1 SELECT INBOX" + CRLF);
            assertThat(lastLine(readUntilTag(in1, "sel1"))).startsWith("sel1 OK [READ-WRITE]");
            send(out1, "st1 STORE 1 +FLAGS (\\Seen \\Flagged $Important)" + CRLF);
            assertThat(lastLine(readUntilTag(in1, "st1"))).startsWith("st1 OK ");

            // Second session also selects INBOX (read-only EXAMINE)
            send(out2, "sel2 EXAMINE INBOX" + CRLF);
            assertThat(lastLine(readUntilTag(in2, "sel2"))).startsWith("sel2 OK [READ-ONLY]");

            // RENAME INBOX to a nested target (auto-creating \Noselect parent)
            send(out1, "r1 RENAME inbox Archive.2026" + CRLF);
            List<String> renameLines = readUntilTag(in1, "r1");
            // Issuing session with INBOX selected receives EXPUNGE notifications for moved messages
            assertThat(renameLines).containsExactly(
                "* 1 EXPUNGE",
                "* 1 EXPUNGE",
                "r1 OK RENAME completed."
            );

            // Second session with INBOX selected also receives EXPUNGE notifications on NOOP
            send(out2, "n2 NOOP" + CRLF);
            assertThat(readUntilTag(in2, "n2")).containsExactly(
                "* 1 EXPUNGE",
                "* 1 EXPUNGE",
                "n2 OK NOOP completed."
            );

            // INBOX still exists (empty, same UIDVALIDITY, preserved UIDNEXT) and INBOX.Sub is untouched
            send(out1, "st2 STATUS INBOX (MESSAGES UIDVALIDITY UIDNEXT)" + CRLF);
            List<String> statusInbox = readUntilTag(in1, "st2");
            assertThat(statusInbox.get(0))
                .contains("MESSAGES 0")
                .contains("UIDVALIDITY " + inboxUidValidity)
                .contains("UIDNEXT 3");
            send(out1, "l1 LIST \"\" \"*\"" + CRLF);
            assertThat(readUntilTag(in1, "l1")).contains(
                "* LIST () \".\" \"INBOX\"",
                "* LIST () \".\" \"INBOX.Sub\"",
                "* LIST (\\Noselect) \".\" \"Archive\"",
                "* LIST () \".\" \"Archive.2026\""
            );

            // Archive.2026 holds both moved messages with preserved flags & custom keyword
            send(out1, "sel3 SELECT Archive.2026" + CRLF);
            List<String> selectArchive = readUntilTag(in1, "sel3");
            assertThat(selectArchive).anyMatch(l -> l.startsWith("* FLAGS (") && l.contains("$Important"));
            assertThat(selectArchive).contains("* 2 EXISTS", "* 2 RECENT");

            send(out1, "f1 FETCH 1:2 (FLAGS)" + CRLF);
            List<String> fetchArchive = readUntilTag(in1, "f1");
            assertThat(fetchArchive.get(0)).contains("\\Seen", "\\Flagged", "$Important");

            // Renaming empty INBOX under INBOX (RENAME INBOX INBOX.EmptySnap) also works
            send(out1, "r2 RENAME INBOX INBOX.EmptySnap" + CRLF);
            assertThat(readUntilTag(in1, "r2")).containsExactly("r2 OK RENAME completed.");
            assertThat(greenMail.getManagers().getImapHostManager().getFolder(user, "INBOX.EmptySnap"))
                .isNotNull();
        }
    }

    @Test
    public void malformedSyntaxReturnsBadWithoutSideEffectsOrDesync() throws Exception {
        greenMail.setUser("foo@localhost", "pwd");

        String host = greenMail.getImap().getBindTo();
        int port = greenMail.getImap().getPort();
        try (Socket socket = new Socket(host, port);
             OutputStream out = socket.getOutputStream();
             BufferedReader in = reader(socket)) {
            socket.setSoTimeout(5000);
            in.readLine();
            login(out, in, "foo@localhost", "pwd");

            send(out, "c0 CREATE Existing" + CRLF);
            assertThat(readUntilTag(in, "c0")).containsExactly("c0 OK CREATE completed.");

            String[] malformed = {
                "CREATE",
                "CREATE a b",
                "CREATE a ",
                "CREATE a\t",
                "CREATE a\r",
                "CREATE {bad}",
                "DELETE",
                "DELETE Existing extra",
                "DELETE Existing ",
                "DELETE Existing\t",
                "RENAME",
                "RENAME Existing",
                "RENAME Existing Target extra",
                "RENAME Existing Target ",
                "RENAME Existing Target\t"
            };

            int n = 1;
            for (String cmd : malformed) {
                String tag = "b" + n++;
                send(out, tag + " " + cmd + CRLF);
                List<String> lines = readUntilTag(in, tag);
                assertThat(lines).as(cmd).noneMatch(l -> l.startsWith("+"));
                assertThat(lastLine(lines)).as(cmd).startsWith(tag + " BAD ");

                // Connection remains synchronized
                String noopTag = "n" + n;
                send(out, noopTag + " NOOP" + CRLF);
                assertThat(readUntilTag(in, noopTag))
                    .as("NOOP after %s", cmd)
                    .containsExactly(noopTag + " OK NOOP completed.");
            }

            // Existing mailbox was never deleted/renamed and no "a" or "Target" was created
            send(out, "l1 LIST \"\" \"*\"" + CRLF);
            assertThat(readUntilTag(in, "l1")).containsExactlyInAnyOrder(
                "* LIST () \".\" \"INBOX\"",
                "* LIST () \".\" \"Existing\"",
                "l1 OK LIST completed."
            );
        }
    }

    @Test
    public void unsolicitedResponsesDeliveredOnCreateDeleteRenameWhileSelected() throws Exception {
        greenMail.setUser("foo@localhost", "pwd");

        String host = greenMail.getImap().getBindTo();
        int port = greenMail.getImap().getPort();
        try (Socket socket = new Socket(host, port);
             OutputStream out = socket.getOutputStream();
             BufferedReader in = reader(socket)) {
            socket.setSoTimeout(5000);
            in.readLine();
            login(out, in, "foo@localhost", "pwd");

            send(out, "s1 EXAMINE INBOX" + CRLF);
            assertThat(lastLine(readUntilTag(in, "s1"))).startsWith("s1 OK [READ-ONLY]");

            GreenMailUtil.sendTextEmail("foo@localhost", "from@localhost", "arr1", "body1",
                greenMail.getSmtp().getServerSetup());
            send(out, "c1 CREATE Box1" + CRLF);
            assertThat(readUntilTag(in, "c1")).containsExactly(
                "* 1 EXISTS",
                "* 1 RECENT",
                "c1 OK CREATE completed."
            );

            GreenMailUtil.sendTextEmail("foo@localhost", "from@localhost", "arr2", "body2",
                greenMail.getSmtp().getServerSetup());
            send(out, "r1 RENAME Box1 Box2" + CRLF);
            assertThat(readUntilTag(in, "r1")).containsExactly(
                "* 2 EXISTS",
                "* 2 RECENT",
                "r1 OK RENAME completed."
            );

            GreenMailUtil.sendTextEmail("foo@localhost", "from@localhost", "arr3", "body3",
                greenMail.getSmtp().getServerSetup());
            send(out, "d1 DELETE Box2" + CRLF);
            assertThat(readUntilTag(in, "d1")).containsExactly(
                "* 3 EXISTS",
                "* 3 RECENT",
                "d1 OK DELETE completed."
            );
        }
    }

    @Test
    public void nullHostReturnsTaggedNoWithoutNullPointerException() {
        UserManager userManager = greenMail.getManagers().getUserManager();
        ImapSessionImpl session = new ImapSessionImpl(null, userManager, null, "127.0.0.1");
        session.setAuthenticated(greenMail.setUser("foo@localhost", "pwd"));

        ImapCommandFactory factory = new ImapCommandFactory();
        String[][] cases = {
            {"CREATE", " Work" + CRLF},
            {"DELETE", " Work" + CRLF},
            {"RENAME", " Work Other" + CRLF}
        };
        for (String[] tc : cases) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            ImapResponse response = new ImapResponse(out);
            response.setTag("t1");
            ImapRequestLineReader request = new ImapRequestLineReader(
                new ByteArrayInputStream(tc[1].getBytes(StandardCharsets.US_ASCII)), out);

            factory.getCommand(tc[0]).process(request, response, session);

            String wire = out.toString(StandardCharsets.US_ASCII);
            assertThat(wire).as(tc[0]).startsWith("t1 NO " + tc[0] + " failed.");
        }
    }

    @Test
    public void jakartaMailCreateRenameAndDeleteWorkEndToEnd() throws Exception {
        greenMail.setUser("foo@localhost", "pwd");
        GreenMailUtil.sendTextEmail("foo@localhost", "from@localhost", "j1", "body",
            greenMail.getSmtp().getServerSetup());

        try (IMAPStore store = greenMail.getImap().createStore()) {
            store.connect("foo@localhost", "pwd");

            IMAPFolder work = (IMAPFolder) store.getFolder("Work");
            assertThat(work.create(Folder.HOLDS_FOLDERS | Folder.HOLDS_MESSAGES)).isTrue();
            assertThat(work.exists()).isTrue();

            IMAPFolder sub = (IMAPFolder) work.getFolder("Sub");
            assertThat(sub.create(Folder.HOLDS_MESSAGES)).isTrue();

            IMAPFolder targetParent = (IMAPFolder) store.getFolder("ArchiveRoot");
            assertThat(targetParent.create(Folder.HOLDS_FOLDERS | Folder.HOLDS_MESSAGES)).isTrue();

            IMAPFolder renamed = (IMAPFolder) targetParent.getFolder("WorkMoved");
            assertThat(work.renameTo(renamed)).isTrue();
            assertThat(work.exists()).isFalse();
            assertThat(renamed.exists()).isTrue();
            assertThat(renamed.getFolder("Sub").exists()).isTrue();

            // Delete sub then parent
            assertThat(renamed.getFolder("Sub").delete(false)).isTrue();
            assertThat(renamed.delete(false)).isTrue();
            assertThat(renamed.exists()).isFalse();

            // Deleting INBOX fails cleanly
            IMAPFolder inbox = (IMAPFolder) store.getFolder("INBOX");
            assertThat(inbox.delete(false)).isFalse();
            assertThat(inbox.exists()).isTrue();
            inbox.open(Folder.READ_ONLY);
            assertThat(inbox.getMessageCount()).isEqualTo(1);
            inbox.close(false);
        }
    }

    private static BufferedReader reader(Socket socket) throws IOException {
        return new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.ISO_8859_1));
    }

    private static void send(OutputStream out, String data) throws IOException {
        out.write(data.getBytes(StandardCharsets.ISO_8859_1));
        out.flush();
    }

    private static void login(OutputStream out, BufferedReader in, String user, String pass) throws IOException {
        send(out, "l0 LOGIN " + user + " " + pass + CRLF);
        assertThat(lastLine(readUntilTag(in, "l0"))).startsWith("l0 OK ");
    }

    private static List<String> readUntilTag(BufferedReader in, String tag) throws IOException {
        List<String> lines = new ArrayList<>();
        String line;
        while ((line = in.readLine()) != null) {
            lines.add(line);
            if (line.startsWith(tag + " ")) {
                break;
            }
        }
        return lines;
    }

    private static String lastLine(List<String> lines) {
        assertThat(lines).isNotEmpty();
        return lines.get(lines.size() - 1);
    }

    private static long extractUidValidity(List<String> selectLines) {
        for (String line : selectLines) {
            Matcher m = UIDVALIDITY_PATTERN.matcher(line);
            if (m.find()) {
                return Long.parseLong(m.group(1));
            }
        }
        throw new AssertionError("Missing UIDVALIDITY in " + selectLines);
    }
}
