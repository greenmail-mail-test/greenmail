package com.icegreen.greenmail.imap.commands;

import com.icegreen.greenmail.imap.ImapHostManager;
import com.icegreen.greenmail.imap.ImapHostManagerImpl;
import com.icegreen.greenmail.imap.ImapRequestLineReader;
import com.icegreen.greenmail.imap.ImapResponse;
import com.icegreen.greenmail.imap.ImapSessionFolder;
import com.icegreen.greenmail.imap.ImapSessionImpl;
import com.icegreen.greenmail.imap.ImapSessionState;
import com.icegreen.greenmail.junit.GreenMailRule;
import com.icegreen.greenmail.store.InMemoryStore;
import com.icegreen.greenmail.store.MailFolder;
import com.icegreen.greenmail.test.ImapTestClient;
import com.icegreen.greenmail.user.GreenMailUser;
import com.icegreen.greenmail.user.UserManager;
import com.icegreen.greenmail.util.GreenMailUtil;
import com.icegreen.greenmail.util.ServerSetupTest;
import jakarta.mail.Flags;
import jakarta.mail.Folder;
import jakarta.mail.Session;
import org.eclipse.angus.mail.imap.IMAPFolder;
import org.eclipse.angus.mail.imap.IMAPStore;
import org.junit.Rule;
import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Properties;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Protocol, state, read-only, wire-parsing, and concurrency tests for
 * {@code SELECT} (RFC 3501 §6.3.1) and {@code EXAMINE} (RFC 3501 §6.3.2).
 */
public class SelectAndExamineCommandTest {
    private static final String CRLF = "\r\n";

    @Rule
    public final GreenMailRule greenMail = new GreenMailRule(ServerSetupTest.SMTP_IMAP);

    @Test
    public void selectAndExamineEmitRequiredUntaggedResponsesAndRespectRecentAndPermanentFlags() throws Exception {
        GreenMailUser user = greenMail.setUser("foo@localhost", "pwd");
        MailFolder inbox = greenMail.getManagers().getImapHostManager().getInbox(user);
        long expectedUidValidity = inbox.getUidValidity();

        // 1) Empty mailbox: EXISTS 0, RECENT 0, no [UNSEEN], UIDNEXT 1
        try (ImapTestClient client = ImapTestClient.connect(greenMail.getImap())) {
            client.readGreeting();
            assertThat(client.lastLine("l0", "LOGIN foo@localhost pwd")).startsWith("l0 OK");

            List<String> emptySelect = client.command("a1", "SELECT INBOX");
            assertThat(emptySelect).containsExactly(
                "* FLAGS (\\Answered \\Deleted \\Draft \\Flagged \\Seen)",
                "* 0 EXISTS",
                "* 0 RECENT",
                "* OK [UIDVALIDITY " + expectedUidValidity + "] UIDs valid",
                "* OK [UIDNEXT 1] Predicted next UID",
                "* OK No messages unseen",
                "* OK [PERMANENTFLAGS (\\Answered \\Deleted \\Draft \\Flagged \\Seen \\*)] Flags permitted.",
                "a1 OK [READ-WRITE] SELECT completed."
            );

            List<String> emptyExamine = client.command("a2", "EXAMINE INBOX");
            assertThat(emptyExamine).containsExactly(
                "* FLAGS (\\Answered \\Deleted \\Draft \\Flagged \\Seen)",
                "* 0 EXISTS",
                "* 0 RECENT",
                "* OK [UIDVALIDITY " + expectedUidValidity + "] UIDs valid",
                "* OK [UIDNEXT 1] Predicted next UID",
                "* OK No messages unseen",
                "* OK [PERMANENTFLAGS ()] No permanent flags permitted.",
                "a2 OK [READ-ONLY] EXAMINE completed."
            );
        }

        // 2) Deliver two messages: both are \Recent and unseen
        GreenMailUtil.sendTextEmail("foo@localhost", "from@localhost", "msg1", "body1",
            greenMail.getSmtp().getServerSetup());
        GreenMailUtil.sendTextEmail("foo@localhost", "from@localhost", "msg2", "body2",
            greenMail.getSmtp().getServerSetup());

        // EXAMINE from two separate sessions must NOT clear \Recent (RFC 3501 §6.3.2)
        for (int attempt = 0; attempt < 2; attempt++) {
            try (ImapTestClient client = ImapTestClient.connect(greenMail.getImap())) {
                client.readGreeting();
                assertThat(client.lastLine("l0", "LOGIN foo@localhost pwd")).startsWith("l0 OK");

                List<String> examineLines = client.command("e1", "EXAMINE INBOX");
                assertThat(examineLines).containsExactly(
                    "* FLAGS (\\Answered \\Deleted \\Draft \\Flagged \\Seen)",
                    "* 2 EXISTS",
                    "* 2 RECENT",
                    "* OK [UIDVALIDITY " + expectedUidValidity + "] UIDs valid",
                    "* OK [UIDNEXT 3] Predicted next UID",
                    "* OK [UNSEEN 1] Message 1 is the first unseen",
                    "* OK [PERMANENTFLAGS ()] No permanent flags permitted.",
                    "e1 OK [READ-ONLY] EXAMINE completed."
                );
            }
        }

        // 3) SELECT sees 2 RECENT and clears \Recent; mark msg 1 \Seen + add keyword CustomTag
        try (ImapTestClient client = ImapTestClient.connect(greenMail.getImap())) {
            client.readGreeting();
            assertThat(client.lastLine("l0", "LOGIN foo@localhost pwd")).startsWith("l0 OK");

            List<String> selectLines = client.command("s1", "SELECT INBOX");
            assertThat(selectLines).containsExactly(
                "* FLAGS (\\Answered \\Deleted \\Draft \\Flagged \\Seen)",
                "* 2 EXISTS",
                "* 2 RECENT",
                "* OK [UIDVALIDITY " + expectedUidValidity + "] UIDs valid",
                "* OK [UIDNEXT 3] Predicted next UID",
                "* OK [UNSEEN 1] Message 1 is the first unseen",
                "* OK [PERMANENTFLAGS (\\Answered \\Deleted \\Draft \\Flagged \\Seen \\*)] Flags permitted.",
                "s1 OK [READ-WRITE] SELECT completed."
            );

            assertThat(client.lastLine("s2", "STORE 1 +FLAGS (\\Seen CustomTag)")).startsWith("s2 OK");

            // Re-SELECT: RECENT is now 0, UNSEEN is 2, and both FLAGS and PERMANENTFLAGS include CustomTag
            List<String> reselectLines = client.command("s3", "SELECT INBOX");
            assertThat(reselectLines).containsExactly(
                "* FLAGS (\\Answered \\Deleted \\Draft \\Flagged \\Seen CustomTag)",
                "* 2 EXISTS",
                "* 0 RECENT",
                "* OK [UIDVALIDITY " + expectedUidValidity + "] UIDs valid",
                "* OK [UIDNEXT 3] Predicted next UID",
                "* OK [UNSEEN 2] Message 2 is the first unseen",
                "* OK [PERMANENTFLAGS (\\Answered \\Deleted \\Draft \\Flagged \\Seen \\* CustomTag)] Flags permitted.",
                "s3 OK [READ-WRITE] SELECT completed."
            );

            // EXAMINE advertises CustomTag in FLAGS (without \*) while keeping PERMANENTFLAGS empty
            List<String> examineWithKeyword = client.command("s4", "EXAMINE INBOX");
            assertThat(examineWithKeyword).containsExactly(
                "* FLAGS (\\Answered \\Deleted \\Draft \\Flagged \\Seen CustomTag)",
                "* 2 EXISTS",
                "* 0 RECENT",
                "* OK [UIDVALIDITY " + expectedUidValidity + "] UIDs valid",
                "* OK [UIDNEXT 3] Predicted next UID",
                "* OK [UNSEEN 2] Message 2 is the first unseen",
                "* OK [PERMANENTFLAGS ()] No permanent flags permitted.",
                "s4 OK [READ-ONLY] EXAMINE completed."
            );

            // Mark msg 2 \Seen too: [UNSEEN] must be omitted when all messages are seen
            assertThat(client.lastLine("s5", "SELECT INBOX")).startsWith("s5 OK [READ-WRITE]");
            assertThat(client.lastLine("s6", "STORE 2 +FLAGS (\\Seen)")).startsWith("s6 OK");

            List<String> allSeen = client.command("s7", "SELECT INBOX");
            assertThat(allSeen).noneMatch(l -> l.contains("[UNSEEN"));
            assertThat(allSeen).contains("* OK No messages unseen");
            assertThat(allSeen.get(allSeen.size() - 1)).isEqualTo("s7 OK [READ-WRITE] SELECT completed.");
        }
    }

    @Test
    public void selectAndExamineDeselectPreviousMailboxWithoutExpungingEvenOnFailure() throws Exception {
        greenMail.setUser("foo@localhost", "pwd");
        greenMail.setUser("other@localhost", "pwd");
        GreenMailUtil.sendTextEmail("foo@localhost", "from@localhost", "msg1", "body1",
            greenMail.getSmtp().getServerSetup());
        GreenMailUtil.sendTextEmail("foo@localhost", "from@localhost", "msg2", "body2",
            greenMail.getSmtp().getServerSetup());

        try (ImapTestClient client = ImapTestClient.connect(greenMail.getImap())) {
            client.readGreeting();
            assertThat(client.lastLine("l0", "LOGIN foo@localhost pwd")).startsWith("l0 OK");

            // Create a selectable folder and a \Noselect parent via nested child
            assertThat(client.lastLine("c1", "CREATE Archive")).startsWith("c1 OK");
            assertThat(client.lastLine("c2", "CREATE Parent.Child")).startsWith("c2 OK");

            // Select INBOX and mark message 1 \Deleted
            assertThat(client.lastLine("a1", "SELECT INBOX")).startsWith("a1 OK [READ-WRITE]");
            assertThat(client.lastLine("a2", "STORE 1 +FLAGS (\\Deleted)")).startsWith("a2 OK");

            // 1) Switching to another mailbox implicitly closes INBOX without expunging \Deleted
            assertThat(client.lastLine("a3", "SELECT Archive")).startsWith("a3 OK [READ-WRITE]");
            List<String> backToInbox = client.command("a4", "SELECT INBOX");
            assertThat(backToInbox).contains("* 2 EXISTS");
            assertThat(backToInbox.get(backToInbox.size() - 1)).startsWith("a4 OK [READ-WRITE]");

            // 2) Failed SELECT (non-existent mailbox) MUST deselect INBOX and return to AUTHENTICATED (RFC 3501 §6.3.1)
            assertThat(client.command("a5", "SELECT DoesNotExist"))
                .containsExactly("a5 NO SELECT failed. No such mailbox");

            // Selected-state command must now fail with BAD (session is in AUTHENTICATED state)
            assertThat(client.command("a6", "FETCH 1 FLAGS")).singleElement().asString().startsWith("a6 BAD ");

            // Re-select INBOX: \Deleted message was still not expunged
            List<String> afterFailedSelect = client.command("a7", "SELECT INBOX");
            assertThat(afterFailedSelect).contains("* 2 EXISTS");
            assertThat(afterFailedSelect.get(afterFailedSelect.size() - 1)).startsWith("a7 OK [READ-WRITE]");

            // 3) Failed EXAMINE on \Noselect parent MUST deselect INBOX and report non-selectable reason
            assertThat(client.command("a8", "EXAMINE Parent"))
                .containsExactly("a8 NO EXAMINE failed. Mailbox is not selectable");

            assertThat(client.command("a9", "CLOSE")).singleElement().asString().startsWith("a9 BAD ");

            // 4) Failed SELECT on empty name, invalid delimiter paths, foreign namespace, and literal with CR/LF
            assertThat(client.command("b1", "SELECT \"\"")).containsExactly("b1 NO SELECT failed. No such mailbox");
            assertThat(client.command("b2", "SELECT INBOX.")).containsExactly("b2 NO SELECT failed. No such mailbox");
            assertThat(client.command("b3", "SELECT .INBOX")).containsExactly("b3 NO SELECT failed. No such mailbox");
            assertThat(client.command("b4", "SELECT Parent..Child"))
                .containsExactly("b4 NO SELECT failed. No such mailbox");
            assertThat(client.command("b5", "SELECT \"#mail.other@localhost.INBOX\""))
                .containsExactly("b5 NO SELECT failed. No such mailbox");

            // Literal containing CR/LF/NUL must stay on a single NO line without forging extra responses
            String injected = "bad\r\n* OK forged\0";
            client.sendRaw("b6 SELECT {" + injected.length() + "+}" + CRLF + injected + CRLF);
            assertThat(client.readUntilTag("b6")).containsExactly("b6 NO SELECT failed. No such mailbox");

            // Session remains healthy and INBOX still has both messages
            List<String> finalSelect = client.command("b7", "SELECT INBOX");
            assertThat(finalSelect).contains("* 2 EXISTS");
            assertThat(finalSelect.get(finalSelect.size() - 1)).startsWith("b7 OK [READ-WRITE]");
        }
    }

    @Test
    public void selectAndExamineDoNotLeakPendingUpdatesFromPreviouslySelectedMailbox() throws Exception {
        greenMail.setUser("foo@localhost", "pwd");
        GreenMailUtil.sendTextEmail("foo@localhost", "from@localhost", "msg1", "body1",
            greenMail.getSmtp().getServerSetup());

        try (ImapTestClient client1 = ImapTestClient.connect(greenMail.getImap());
             ImapTestClient client2 = ImapTestClient.connect(greenMail.getImap())) {
            client1.readGreeting();
            client2.readGreeting();
            assertThat(client1.lastLine("l0", "LOGIN foo@localhost pwd")).startsWith("l0 OK");
            assertThat(client2.lastLine("l0", "LOGIN foo@localhost pwd")).startsWith("l0 OK");

            assertThat(client1.lastLine("a1", "CREATE Other")).startsWith("a1 OK");
            assertThat(client1.lastLine("a2", "SELECT INBOX")).startsWith("a2 OK [READ-WRITE]");

            // Session 2 adds a message, mutates flags, and expunges msg 1 in INBOX,
            // queueing pending EXISTS/FETCH/EXPUNGE updates on Session 1's ImapSessionFolder.
            assertThat(client2.lastLine("b1", "SELECT INBOX")).startsWith("b1 OK [READ-WRITE]");
            assertThat(client2.lastLine("b2", "STORE 1 +FLAGS (\\Deleted)")).startsWith("b2 OK");
            assertThat(client2.lastLine("b3", "EXPUNGE")).startsWith("b3 OK");

            // Session 1 switches to Other via SELECT: must not leak INBOX's pending EXPUNGE/FETCH updates
            List<String> selectOther = client1.command("a3", "SELECT Other");
            assertThat(selectOther).noneMatch(l -> l.contains("EXPUNGE") || l.contains("FETCH"));
            assertThat(selectOther).contains("* 0 EXISTS");
            assertThat(selectOther.get(selectOther.size() - 1)).isEqualTo("a3 OK [READ-WRITE] SELECT completed.");

            assertThat(client1.command("a4", "NOOP")).containsExactly("a4 OK NOOP completed.");
        }
    }

    @Test
    public void selectAndExamineSupportAllMailboxAstringFormsCaseInsensitivityAndPipelining() throws Exception {
        greenMail.setUser("foo@localhost", "pwd");

        try (ImapTestClient client = ImapTestClient.connect(greenMail.getImap())) {
            client.readGreeting();
            assertThat(client.lastLine("l0", "LOGIN foo@localhost pwd")).startsWith("l0 OK");

            // Create mailboxes exercising ASTRING-CHAR ']', quoted spaces/escapes, INBOX inferior, and modified UTF-7
            assertThat(client.lastLine("c1", "CREATE [Gmail]")).startsWith("c1 OK");
            assertThat(client.lastLine("c2", "CREATE \"My \\\"Quoted\\\" Box\"")).startsWith("c2 OK");
            assertThat(client.lastLine("c3", "CREATE INBOX.Sub")).startsWith("c3 OK");
            assertThat(client.lastLine("c4", "CREATE \"Entw&APw-rfe\"")).startsWith("c4 OK");

            // Case-insensitive command + case-insensitive INBOX (unquoted, quoted, LITERAL+, bare LF)
            client.sendRaw("a1 select iNbOx\n");
            assertThat(client.lastLine("a1")).isEqualTo("a1 OK [READ-WRITE] SELECT completed.");

            assertThat(client.lastLine("a2", "examine \"inbox\"")).isEqualTo("a2 OK [READ-ONLY] EXAMINE completed.");

            client.sendRaw("a3 SELECT {5+}" + CRLF + "InBoX" + CRLF);
            assertThat(client.lastLine("a3")).isEqualTo("a3 OK [READ-WRITE] SELECT completed.");

            // Case-insensitive INBOX prefix for inferior mailbox
            assertThat(client.lastLine("a4", "SELECT iNbOx.Sub")).isEqualTo("a4 OK [READ-WRITE] SELECT completed.");

            // Unquoted ASTRING-CHAR ']'
            assertThat(client.lastLine("a5", "SELECT [Gmail]")).isEqualTo("a5 OK [READ-WRITE] SELECT completed.");

            // Quoted string with spaces and escaped quotes
            assertThat(client.lastLine("a6", "EXAMINE \"My \\\"Quoted\\\" Box\""))
                .isEqualTo("a6 OK [READ-ONLY] EXAMINE completed.");

            // Modified UTF-7 mailbox name
            assertThat(client.lastLine("a7", "SELECT \"Entw&APw-rfe\""))
                .isEqualTo("a7 OK [READ-WRITE] SELECT completed.");

            // Synchronizing literal {n} with "+ OK" continuation
            String literalName = "My \"Quoted\" Box";
            client.sendLine("a8 SELECT {" + literalName.length() + "}");
            assertThat(client.readLine()).isEqualTo("+ OK");
            client.sendLine(literalName);
            assertThat(client.lastLine("a8")).isEqualTo("a8 OK [READ-WRITE] SELECT completed.");

            // Pipelined EXAMINE followed immediately by NOOP
            client.sendRaw("p1 EXAMINE INBOX" + CRLF + "p2 NOOP" + CRLF);
            assertThat(client.lastLine("p1")).isEqualTo("p1 OK [READ-ONLY] EXAMINE completed.");
            assertThat(client.readUntilTag("p2")).containsExactly("p2 OK NOOP completed.");
        }
    }

    @Test
    public void malformedSyntaxAndInvalidStatesReturnBadWithoutDeselecting() throws Exception {
        greenMail.setUser("foo@localhost", "pwd");
        GreenMailUtil.sendTextEmail("foo@localhost", "from@localhost", "msg1", "body1",
            greenMail.getSmtp().getServerSetup());

        try (ImapTestClient client = ImapTestClient.connect(greenMail.getImap())) {
            client.readGreeting();

            // 1) NON_AUTHENTICATED state rejects SELECT and EXAMINE with BAD
            assertThat(client.command("n1", "SELECT INBOX")).singleElement().asString().startsWith("n1 BAD ");
            assertThat(client.command("n2", "EXAMINE INBOX")).singleElement().asString().startsWith("n2 BAD ");

            assertThat(client.lastLine("l0", "LOGIN foo@localhost pwd")).startsWith("l0 OK");

            // Select INBOX first so we can verify syntax errors do NOT deselect it
            assertThat(client.lastLine("a1", "SELECT INBOX")).startsWith("a1 OK [READ-WRITE]");

            // 2) UID SELECT and UID EXAMINE are not UID-enabled commands (RFC 3501 §6.4.8)
            assertThat(client.command("u1", "UID SELECT INBOX")).singleElement().asString().startsWith("u1 BAD ");
            assertThat(client.command("u2", "UID EXAMINE INBOX")).singleElement().asString().startsWith("u2 BAD ");

            // 3) Malformed SELECT and EXAMINE syntax: missing arg, extra args, trailing space, TAB, stray CR, bad literal
            String[][] badCases = {
                {"b1", "b1 SELECT" + CRLF, "<tag> SELECT mailbox"},
                {"b2", "b2 EXAMINE" + CRLF, "<tag> EXAMINE mailbox"},
                {"b3", "b3 SELECT INBOX EXTRA" + CRLF, "<tag> SELECT mailbox"},
                {"b4", "b4 EXAMINE INBOX EXTRA" + CRLF, "<tag> EXAMINE mailbox"},
                {"b5", "b5 SELECT INBOX " + CRLF, "<tag> SELECT mailbox"},
                {"b6", "b6 EXAMINE INBOX " + CRLF, "<tag> EXAMINE mailbox"},
                {"b7", "b7 SELECT INBOX\t" + CRLF, "<tag> SELECT mailbox"},
                {"b8", "b8 EXAMINE INBOX\rEXTRA" + CRLF, "<tag> EXAMINE mailbox"},
                {"b9", "b9 SELECT \"unterminated" + CRLF, "<tag> SELECT mailbox"},
                {"b10", "b10 EXAMINE {bad}" + CRLF, "<tag> EXAMINE mailbox"},
                {"b11", "b11 SELECT\tINBOX" + CRLF, "Protocol Error"}
            };
            for (String[] tc : badCases) {
                client.sendRaw(tc[1]);
                List<String> lines = client.readUntilTag(tc[0]);
                assertThat(lines).as("single BAD line for %s", tc[0])
                    .hasSize(1)
                    .first().asString()
                    .startsWith(tc[0] + " BAD ")
                    .contains(tc[2]);
            }

            // INBOX must STILL be selected after all syntax errors above!
            List<String> fetchLines = client.command("ok1", "FETCH 1 FLAGS");
            assertThat(fetchLines).anyMatch(l -> l.startsWith("* 1 FETCH (FLAGS"));
            assertThat(fetchLines.get(fetchLines.size() - 1)).startsWith("ok1 OK");
        }
    }

    @Test
    public void validForStateNullHostAndConcurrentLogoutAreHandledSafely() throws Exception {
        SelectCommand selectCmd = new SelectCommand();
        ExamineCommand examineCmd = new ExamineCommand();

        for (ImapCommand cmd : new ImapCommand[]{selectCmd, examineCmd}) {
            assertThat(cmd.validForState(ImapSessionState.NON_AUTHENTICATED)).isFalse();
            assertThat(cmd.validForState(ImapSessionState.AUTHENTICATED)).isTrue();
            assertThat(cmd.validForState(ImapSessionState.SELECTED)).isTrue();
            assertThat(cmd.validForState(ImapSessionState.LOGOUT)).isFalse();
            assertThat(cmd.validForState(null)).isFalse();
        }
        assertThat(selectCmd.getExpectedMessage()).isEqualTo("<tag> SELECT mailbox");
        assertThat(examineCmd.getExpectedMessage()).isEqualTo("<tag> EXAMINE mailbox");

        // 1) Null ImapHostManager returns tagged NO instead of throwing NPE
        ImapSessionImpl nullHostSession = new ImapSessionImpl(null, null, null, "127.0.0.1");
        nullHostSession.setAuthenticated(null);
        ByteArrayOutputStream out1 = new ByteArrayOutputStream();
        ImapResponse resp1 = new ImapResponse(out1);
        resp1.setTag("t1");
        selectCmd.process(lineReader("INBOX" + CRLF), resp1, nullHostSession);
        assertThat(out1.toString(StandardCharsets.ISO_8859_1))
            .isEqualTo("t1 NO SELECT failed. Mail store unavailable" + CRLF);

        // 2) Null user returns tagged NO ("No such mailbox") instead of throwing NPE
        ImapHostManager hostManager = new ImapHostManagerImpl(new InMemoryStore());
        ImapSessionImpl nullUserSession = new ImapSessionImpl(hostManager, new UserManager(hostManager), null, "127.0.0.1");
        nullUserSession.setAuthenticated(null);
        ByteArrayOutputStream out2 = new ByteArrayOutputStream();
        ImapResponse resp2 = new ImapResponse(out2);
        resp2.setTag("t2");
        examineCmd.process(lineReader("INBOX" + CRLF), resp2, nullUserSession);
        assertThat(out2.toString(StandardCharsets.ISO_8859_1))
            .isEqualTo("t2 NO EXAMINE failed. No such mailbox" + CRLF);

        // 3) Session already transitioned to LOGOUT aborts quietly without NPE or post-BYE output
        UserManager userManager = new UserManager(hostManager);
        GreenMailUser user = userManager.createUser("foo@localhost", "foo@localhost", "pwd");
        ImapSessionImpl loggedOutSession = new ImapSessionImpl(hostManager, userManager, null, "127.0.0.1");
        loggedOutSession.setAuthenticated(user);
        loggedOutSession.closeConnection(); // transitions to LOGOUT
        ByteArrayOutputStream out3 = new ByteArrayOutputStream();
        ImapResponse resp3 = new ImapResponse(out3);
        resp3.setTag("t3");
        selectCmd.process(lineReader("INBOX" + CRLF), resp3, loggedOutSession);
        assertThat(out3.toString(StandardCharsets.ISO_8859_1)).isEmpty();
    }

    @Test
    public void sessionFolderPermanentFlagsRespectsReadOnlyAndDefensiveCopies() throws Exception {
        ImapHostManager hostManager = new ImapHostManagerImpl(new InMemoryStore());
        UserManager userManager = new UserManager(hostManager);
        GreenMailUser user = userManager.createUser("foo@localhost", "foo@localhost", "pwd");
        MailFolder inbox = hostManager.getInbox(user);

        // Mutating returned Flags must not corrupt the folder's internal flag sets
        Flags available = inbox.getAvailableFlags();
        available.add("InjectedKeyword");
        assertThat(inbox.getAvailableFlags().contains("InjectedKeyword")).isFalse();

        Flags permanent = inbox.getPermanentFlags();
        permanent.remove(Flags.Flag.SEEN);
        assertThat(inbox.getPermanentFlags().contains(Flags.Flag.SEEN)).isTrue();

        ImapSessionImpl session = new ImapSessionImpl(hostManager, userManager, null, "127.0.0.1");
        session.setAuthenticated(user);

        // Read-only ImapSessionFolder returns empty permanent flags
        session.setSelected(inbox, true);
        ImapSessionFolder roFolder = session.getSelected();
        assertThat(roFolder.getPermanentFlags().getSystemFlags()).isEmpty();
        assertThat(roFolder.getPermanentFlags().getUserFlags()).isEmpty();

        // Deselected ImapSessionFolder returns empty permanent flags without NPE
        session.setSelected(inbox, false);
        ImapSessionFolder rwFolder = session.getSelected();
        assertThat(rwFolder.getPermanentFlags().contains(Flags.Flag.USER)).isTrue();
        rwFolder.deselect();
        assertThat(rwFolder.getPermanentFlags().getSystemFlags()).isEmpty();
    }

    @Test
    public void selectKeepsExistsAndUnseenConsistentWhenExpungeOccursDuringSelection() throws Exception {
        ImapHostManager hostManager = new ImapHostManagerImpl(new InMemoryStore());
        UserManager userManager = new UserManager(hostManager);
        GreenMailUser user = userManager.createUser("foo@localhost", "foo@localhost", "pwd");
        MailFolder inbox = hostManager.getInbox(user);

        // Append two unseen messages, marking message 1 \Deleted so another session can expunge it
        long uid1 = inbox.appendMessage(GreenMailUtil.createTextEmail("foo@localhost", "from@localhost",
            "m1", "b1", greenMail.getSmtp().getServerSetup()), new Flags(Flags.Flag.DELETED), new java.util.Date());
        inbox.appendMessage(GreenMailUtil.createTextEmail("foo@localhost", "from@localhost",
            "m2", "b2", greenMail.getSmtp().getServerSetup()), new Flags(), new java.util.Date());
        assertThat(uid1).isEqualTo(1L);

        // Wrap MailFolder via dynamic proxy so expunge runs immediately after addListener
        MailFolder racingInbox = (MailFolder) java.lang.reflect.Proxy.newProxyInstance(
            MailFolder.class.getClassLoader(),
            new Class<?>[]{MailFolder.class},
            (proxy, method, args) -> {
                Object result = method.invoke(inbox, args);
                if ("addListener".equals(method.getName())) {
                    inbox.expunge();
                }
                return result;
            });
        ImapHostManager racingHost = new ImapHostManagerImpl(new InMemoryStore()) {
            @Override
            public MailFolder getFolder(GreenMailUser u, String mailboxName, boolean mustExist) {
                return racingInbox;
            }
        };
        ImapSessionImpl racingSession = new ImapSessionImpl(racingHost, userManager, null, "127.0.0.1");
        racingSession.setAuthenticated(user);

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ImapResponse response = new ImapResponse(out);
        response.setTag("r1");
        new SelectCommand().process(lineReader("INBOX" + CRLF), response, racingSession);

        String wire = out.toString(StandardCharsets.ISO_8859_1);
        // Pre-expunge client-visible view reports 2 EXISTS and UNSEEN 2 (matching pending * 1 EXPUNGE)
        assertThat(wire).contains("* 2 EXISTS" + CRLF);
        assertThat(wire).contains("* OK [UNSEEN 2] Message 2 is the first unseen" + CRLF);
        assertThat(wire).endsWith("r1 OK [READ-WRITE] SELECT completed." + CRLF);

        // Subsequent NOOP delivers the pending * 1 EXPUNGE, bringing client view cleanly down to 1 message
        ByteArrayOutputStream noopOut = new ByteArrayOutputStream();
        ImapResponse noopResp = new ImapResponse(noopOut);
        noopResp.setTag("r2");
        new NoopCommand().process(lineReader(CRLF), noopResp, racingSession);
        assertThat(noopOut.toString(StandardCharsets.ISO_8859_1))
            .isEqualTo("* 1 EXPUNGE" + CRLF + "r2 OK NOOP completed." + CRLF);
    }

    @Test
    public void jakartaMailOpenReadWriteAndReadOnlyExposeConsistentFolderState() throws Exception {
        greenMail.setUser("foo@localhost", "pwd");
        GreenMailUtil.sendTextEmail("foo@localhost", "from@localhost", "subject", "body",
            greenMail.getSmtp().getServerSetup());

        Properties props = new Properties();
        props.setProperty("mail.imap.host", greenMail.getImap().getBindTo());
        props.setProperty("mail.imap.port", String.valueOf(greenMail.getImap().getPort()));
        Session mailSession = Session.getInstance(props);

        try (IMAPStore store = (IMAPStore) mailSession.getStore("imap")) {
            store.connect("foo@localhost", "pwd");
            IMAPFolder inbox = (IMAPFolder) store.getFolder("INBOX");

            // Open READ_ONLY -> EXAMINE
            inbox.open(Folder.READ_ONLY);
            assertThat(inbox.getMode()).isEqualTo(Folder.READ_ONLY);
            assertThat(inbox.getMessageCount()).isEqualTo(1);
            assertThat(inbox.getNewMessageCount()).isEqualTo(1);
            assertThat(inbox.getUIDValidity()).isPositive();
            assertThat(inbox.getUIDNext()).isEqualTo(2L);
            assertThat(inbox.getPermanentFlags().getSystemFlags()).isEmpty();
            assertThat(inbox.getPermanentFlags().getUserFlags()).isEmpty();
            inbox.close(false);

            // Open READ_WRITE -> SELECT (still sees \Recent=1 because EXAMINE did not clear it)
            inbox.open(Folder.READ_WRITE);
            assertThat(inbox.getMode()).isEqualTo(Folder.READ_WRITE);
            assertThat(inbox.getMessageCount()).isEqualTo(1);
            assertThat(inbox.getNewMessageCount()).isEqualTo(1);
            assertThat(inbox.getPermanentFlags().contains(Flags.Flag.SEEN)).isTrue();
            assertThat(inbox.getPermanentFlags().contains(Flags.Flag.USER)).isTrue();
            inbox.close(false);

            // Re-open READ_WRITE -> \Recent was cleared by previous SELECT
            inbox.open(Folder.READ_WRITE);
            assertThat(inbox.getNewMessageCount()).isEqualTo(0);
            inbox.close(false);
        }
    }

    private static ImapRequestLineReader lineReader(String data) {
        return new ImapRequestLineReader(
            new ByteArrayInputStream(data.getBytes(StandardCharsets.ISO_8859_1)),
            new ByteArrayOutputStream());
    }
}
