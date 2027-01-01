package com.icegreen.greenmail.imap.commands;

import com.icegreen.greenmail.imap.ImapConstants;
import com.icegreen.greenmail.imap.ImapSessionImpl;
import com.icegreen.greenmail.imap.ImapSessionState;
import com.icegreen.greenmail.junit.GreenMailRule;
import com.icegreen.greenmail.store.MailFolder;
import com.icegreen.greenmail.test.ImapTestClient;
import com.icegreen.greenmail.user.GreenMailUser;
import com.icegreen.greenmail.user.UserManager;
import com.icegreen.greenmail.util.ServerSetupTest;
import jakarta.mail.Folder;
import org.eclipse.angus.mail.imap.IMAPFolder;
import org.eclipse.angus.mail.imap.IMAPStore;
import org.junit.Rule;
import org.junit.Test;

import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static com.icegreen.greenmail.imap.commands.ImapCommandTestSupport.assertValidStates;
import static com.icegreen.greenmail.imap.commands.ImapCommandTestSupport.deliverTextMessage;
import static com.icegreen.greenmail.imap.commands.ImapCommandTestSupport.executeCommand;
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
    public final GreenMailRule greenMail = new GreenMailRule(ServerSetupTest.IMAP);

    @Test
    public void stateEnforcementAndUidRejection() throws Exception {
        greenMail.setUser("foo@localhost", "pwd");

        // Direct validForState contract checks
        ImapCommandFactory factory = new ImapCommandFactory();
        for (String name : new String[]{"CREATE", "DELETE", "RENAME"}) {
            ImapCommand cmd = factory.getCommand(name);
            assertValidStates(cmd, ImapSessionState.AUTHENTICATED, ImapSessionState.SELECTED);
            assertThat(cmd.validForState(null)).as(name + " null").isFalse();
        }

        try (ImapTestClient client = ImapTestClient.connect(greenMail.getImap())) {
            client.readGreeting();

            // Rejected in NON_AUTHENTICATED state with tagged BAD
            assertThat(client.command("n1", "CREATE Work"))
                .containsExactly("n1 BAD Command CREATE not valid in this state");
            assertThat(client.command("n2", "DELETE INBOX"))
                .containsExactly("n2 BAD Command DELETE not valid in this state");
            assertThat(client.command("n3", "RENAME INBOX Archive"))
                .containsExactly("n3 BAD Command RENAME not valid in this state");

            assertThat(client.lastLine("l0", "LOGIN foo@localhost pwd")).startsWith("l0 OK ");
            assertThat(client.lastLine("s1", "SELECT INBOX")).startsWith("s1 OK [READ-WRITE]");

            // UID prefix must be rejected with tagged BAD without mutating mailboxes
            assertThat(client.lastLine("u1", "UID CREATE Work")).startsWith("u1 BAD ");
            assertThat(client.lastLine("u2", "UID DELETE INBOX")).startsWith("u2 BAD ");
            assertThat(client.lastLine("u3", "UID RENAME INBOX Archive")).startsWith("u3 BAD ");

            // Case-insensitive command dispatch works in AUTHENTICATED and SELECTED states
            assertThat(client.command("c1", "cReAtE Work")).containsExactly("c1 OK CREATE completed.");
            assertThat(client.command("r1", "rEnAmE Work WorkRenamed")).containsExactly("r1 OK RENAME completed.");
            assertThat(client.command("d1", "dElEtE WorkRenamed")).containsExactly("d1 OK DELETE completed.");
        }
    }

    @Test
    public void createRfcRulesAstringFormsAndControlCharRejection() throws Exception {
        GreenMailUser user = greenMail.setUser("foo@localhost", "pwd");
        String userNs = ImapConstants.USER_NAMESPACE + "." + user.getQualifiedMailboxName();

        try (ImapTestClient client = ImapTestClient.connect(greenMail.getImap())) {
            client.readGreeting();
            assertThat(client.lastLine("l0", "LOGIN foo@localhost pwd")).startsWith("l0 OK ");

            // 1) Cannot create INBOX (any case, trailing delimiter, or qualified)
            int n = 1;
            for (String inboxVariant : new String[]{
                "INBOX", "inbox", "InBoX", "\"INBOX.\"", "\"" + userNs + ".INBOX\""
            }) {
                String tag = "i" + n++;
                assertThat(client.lastLine(tag, "CREATE " + inboxVariant)).as(inboxVariant).startsWith(tag + " NO ");
            }

            // 2) Trailing single delimiter ignored (RFC 3501 §6.3.3); duplicate rejected
            assertThat(client.command("c1", "CREATE owatagusiam.")).containsExactly("c1 OK CREATE completed.");
            assertThat(client.lastLine("c2", "CREATE owatagusiam")).startsWith("c2 NO ");
            assertThat(client.lastLine("c3", "CREATE OWATAGUSIAM")).startsWith("c3 NO ");
            assertThat(client.command("c4", "CREATE owatagusiam.blurdybloop"))
                .containsExactly("c4 OK CREATE completed.");

            // 3) Intermediate \Noselect parent created and later upgraded to selectable
            assertThat(client.command("c5", "CREATE foo.bar.zap")).containsExactly("c5 OK CREATE completed.");
            List<String> fooList = client.command("l1", "LIST \"\" \"foo*\"");
            assertThat(fooList).contains(
                "* LIST (\\Noselect) \".\" \"foo\"",
                "* LIST (\\Noselect) \".\" \"foo.bar\"",
                "* LIST () \".\" \"foo.bar.zap\""
            );
            assertThat(client.command("c6", "CREATE foo")).containsExactly("c6 OK CREATE completed.");
            assertThat(client.lastLine("c7", "CREATE foo")).startsWith("c7 NO ");

            // 4) All astring forms: ASTRING-CHAR ']', quoted escapes, synchronizing literal, LITERAL+, modified UTF-7
            assertThat(client.command("a1", "CREATE [Gmail]")).containsExactly("a1 OK CREATE completed.");

            assertThat(client.command("a2", "CREATE \"My \\\"Quoted\\\" Box\""))
                .containsExactly("a2 OK CREATE completed.");

            client.sendLine("a3 CREATE {7}");
            assertThat(client.readLine()).isEqualTo("+ OK");
            client.sendLine("SyncLit");
            assertThat(client.readUntilTag("a3")).containsExactly("a3 OK CREATE completed.");

            client.sendRaw("a4 CREATE {7+}" + CRLF + "PlusLit" + CRLF);
            assertThat(client.readUntilTag("a4")).containsExactly("a4 OK CREATE completed.");

            assertThat(client.command("a5", "CREATE \"Entw&APw-rfe\"")).containsExactly("a5 OK CREATE completed.");

            // 5) Empty names and NUL literal names (RFC 3501 §9 CHAR8 excludes %x00) rejected with single-line NO
            assertThat(client.lastLine("b1", "CREATE \"\"")).startsWith("b1 NO ");
            client.sendRaw("b2 CREATE {0+}" + CRLF + CRLF);
            assertThat(client.lastLine("b2")).startsWith("b2 NO ");

            client.sendRaw("b4 CREATE {5+}" + CRLF + "a\0b\0c" + CRLF);
            List<String> nulLines = client.readUntilTag("b4");
            assertThat(nulLines).hasSize(1);
            assertThat(nulLines.get(0)).startsWith("b4 NO ").contains("Invalid mailbox name");

            // Modified UTF-7 encoded NUL ("&AAA-") is valid ASCII on the wire but decodes to U+0000
            List<String> utf7NulLines = client.command("b4b", "CREATE \"a&AAA-b\"");
            assertThat(utf7NulLines).hasSize(1);
            assertThat(utf7NulLines.get(0)).startsWith("b4b NO ").contains("Invalid mailbox name");

            // Duplicate CREATE with CR/LF literal must not inject extra response lines
            client.sendRaw("b5 CREATE {8+}" + CRLF + "ok" + CRLF + "name" + CRLF);
            assertThat(client.readUntilTag("b5")).containsExactly("b5 OK CREATE completed.");
            client.sendRaw("b6 CREATE {8+}" + CRLF + "ok" + CRLF + "name" + CRLF);
            List<String> dupCrlf = client.readUntilTag("b6");
            assertThat(dupCrlf).hasSize(1);
            assertThat(dupCrlf.get(0)).startsWith("b6 NO ");

            // LIST encodes CR/LF via modified UTF-7 (single line, no injection) and NUL box was not created
            List<String> allList = client.command("l2", "LIST \"\" \"*\"");
            assertThat(allList).noneMatch(l -> l.contains("a\0"));
            assertThat(allList).anyMatch(l -> l.startsWith("* LIST () \".\" \"ok&AA0ACg-name\""));
        }
    }

    @Test
    public void deleteInboxKeepsInboxSelectedInSelectAndExamineStates() throws Exception {
        GreenMailUser user = greenMail.setUser("foo@localhost", "pwd");
        String qualifiedInbox = ImapConstants.USER_NAMESPACE + ImapConstants.HIERARCHY_DELIMITER
            + user.getQualifiedMailboxName() + ImapConstants.HIERARCHY_DELIMITER + ImapConstants.INBOX_NAME;
        deliverTextMessage(user, "keep me", "body", greenMail.getImap().getServerSetup());

        try (ImapTestClient client = ImapTestClient.connect(greenMail.getImap())) {
            client.readGreeting();
            assertThat(client.lastLine("l0", "LOGIN foo@localhost pwd")).startsWith("l0 OK ");

            // Test both SELECT (read-write) and EXAMINE (read-only)
            for (String selectCmd : new String[]{"SELECT INBOX", "EXAMINE INBOX"}) {
                assertThat(client.lastLine("s1", selectCmd)).startsWith("s1 OK ");

                // Attempting DELETE INBOX (case variants, aliased delimiter forms, and qualified name)
                // must return NO AND keep INBOX selected!
                int n = 1;
                for (String target : new String[]{
                    "INBOX", "inbox", "\"INBOX.\"", "\".INBOX\"", "\"INBOX..\"", "\"" + qualifiedInbox + "\""
                }) {
                    String tag = "d" + n++;
                    assertThat(client.lastLine(tag, "DELETE " + target)).as(target).startsWith(tag + " NO ");
                }

                // Selected-state FETCH must still succeed (proving INBOX was NOT deselected)
                List<String> fetchLines = client.command("f1", "FETCH 1 (UID)");
                assertThat(fetchLines).anyMatch(l -> l.startsWith("* 1 FETCH (UID "));
                assertThat(fetchLines.get(fetchLines.size() - 1)).startsWith("f1 OK ");
            }
        }
    }

    @Test
    public void deleteHierarchyNoselectSubscriptionsAndSelectedSessions() throws Exception {
        greenMail.setUser("foo@localhost", "pwd");

        try (ImapTestClient client1 = ImapTestClient.connect(greenMail.getImap());
             ImapTestClient client2 = ImapTestClient.connect(greenMail.getImap())) {
            client1.readGreeting();
            client2.readGreeting();
            assertThat(client1.lastLine("l0", "LOGIN foo@localhost pwd")).startsWith("l0 OK ");
            assertThat(client2.lastLine("l0", "LOGIN foo@localhost pwd")).startsWith("l0 OK ");

            // RFC 3501 §6.3.4 example 1: \Noselect parent with child cannot be deleted until child is deleted
            assertThat(client1.command("c1", "CREATE foo.bar")).containsExactly("c1 OK CREATE completed.");
            assertThat(client1.command("sub1", "SUBSCRIBE foo.bar")).containsExactly("sub1 OK SUBSCRIBE completed.");

            assertThat(client1.lastLine("d1", "DELETE foo")).startsWith("d1 NO ");

            assertThat(client1.command("d2", "DELETE foo.bar")).containsExactly("d2 OK DELETE completed.");

            // foo remains \Noselect with no children and can now be deleted
            assertThat(client1.command("l1", "LIST \"\" \"foo*\"")).containsExactly(
                "* LIST (\\Noselect) \".\" \"foo\"",
                "l1 OK LIST completed."
            );
            assertThat(client1.command("d3", "DELETE foo")).containsExactly("d3 OK DELETE completed.");

            // Subscription to deleted foo.bar is preserved as \Noselect in LSUB
            assertThat(client1.command("lsub1", "LSUB \"\" \"*\"")).containsExactly(
                "* LSUB (\\Noselect) \".\" \"foo.bar\"",
                "lsub1 OK LSUB completed."
            );

            // RFC 3501 §6.3.4 example 2: selectable parent with child becomes \Noselect while child stays selected
            assertThat(client1.command("c2", "CREATE parent")).containsExactly("c2 OK CREATE completed.");
            assertThat(client1.command("c3", "CREATE parent.child")).containsExactly("c3 OK CREATE completed.");
            assertThat(client1.lastLine("sel1", "SELECT parent.child")).startsWith("sel1 OK [READ-WRITE]");

            assertThat(client1.command("d4", "DELETE parent")).containsExactly("d4 OK DELETE completed.");

            // parent is now \Noselect, parent.child still exists and remains selected in client1
            assertThat(client1.command("l2", "LIST \"\" \"parent*\"")).contains(
                "* LIST (\\Noselect) \".\" \"parent\"",
                "* LIST () \".\" \"parent.child\""
            );
            assertThat(client1.command("chk1", "CHECK")).containsExactly("chk1 OK CHECK completed.");

            // Deleting a currently selected non-INBOX mailbox:
            // client1 (issuer) deselects to AUTHENTICATED and gets OK; client2 (other session) receives * BYE and closes
            assertThat(client2.lastLine("sel2", "SELECT parent.child")).startsWith("sel2 OK [READ-WRITE]");

            assertThat(client1.command("d5", "DELETE parent.child")).containsExactly("d5 OK DELETE completed.");

            // client1 is now deselected (AUTHENTICATED state): selected-state CHECK must return BAD
            assertThat(client1.lastLine("chk2", "CHECK")).startsWith("chk2 BAD ");

            // client2 receives * BYE and EOF
            String byeLine = client2.readLine();
            assertThat(byeLine).startsWith("* BYE ").contains("deleted");
            assertThat(client2.readLine()).isNull();
        }
    }

    @Test
    public void renameRfcRulesNoselectParentInvalidTargetsAndUidValidity() throws Exception {
        greenMail.setUser("foo@localhost", "pwd");

        try (ImapTestClient client = ImapTestClient.connect(greenMail.getImap())) {
            client.readGreeting();
            assertThat(client.lastLine("l0", "LOGIN foo@localhost pwd")).startsWith("l0 OK ");

            // RFC 3501 §6.3.5 example: renaming selectable leaf and \Noselect parent with inferiors
            assertThat(client.command("c1", "CREATE blurdybloop")).containsExactly("c1 OK CREATE completed.");
            assertThat(client.command("c2", "CREATE foo.bar")).containsExactly("c2 OK CREATE completed.");

            assertThat(client.command("r1", "RENAME blurdybloop sarasoop")).containsExactly("r1 OK RENAME completed.");
            assertThat(client.command("r2", "RENAME foo zowie")).containsExactly("r2 OK RENAME completed.");

            assertThat(client.command("l1", "LIST \"\" \"*\"")).contains(
                "* LIST () \".\" \"INBOX\"",
                "* LIST () \".\" \"sarasoop\"",
                "* LIST (\\Noselect) \".\" \"zowie\"",
                "* LIST () \".\" \"zowie.bar\""
            ).noneMatch(l -> l.contains("blurdybloop") || l.contains("\"foo\""));

            // Reject invalid RENAME targets without mutating hierarchy
            assertThat(client.command("c3", "CREATE ExistingSelectable"))
                .containsExactly("c3 OK CREATE completed.");
            assertThat(client.lastLine("e1", "RENAME doesnotexist target")).startsWith("e1 NO ");
            assertThat(client.lastLine("e2", "RENAME sarasoop INBOX")).startsWith("e2 NO ");
            assertThat(client.lastLine("e3", "RENAME sarasoop SARASOOP")).startsWith("e3 NO ");
            assertThat(client.lastLine("e3b", "RENAME sarasoop ExistingSelectable")).startsWith("e3b NO ");
            assertThat(client.lastLine("e4", "RENAME sarasoop zowie")).startsWith("e4 NO "); // existing \Noselect target
            assertThat(client.lastLine("e5", "RENAME zowie zowie.bar.loop")).startsWith("e5 NO "); // self-descendant
            assertThat(client.lastLine("e6", "RENAME sarasoop missingparent.target")).startsWith("e6 NO "); // missing parent
            client.sendRaw("e7 RENAME sarasoop {5+}" + CRLF + "a\0b\0c" + CRLF); // NUL in target
            List<String> nulErr = client.readUntilTag("e7");
            assertThat(nulErr).hasSize(1);
            assertThat(nulErr.get(0)).startsWith("e7 NO ").contains("Invalid target mailbox name");

            List<String> utf7NulErr = client.command("e8", "RENAME sarasoop \"a&AAA-b\""); // Modified UTF-7 NUL in target
            assertThat(utf7NulErr).hasSize(1);
            assertThat(utf7NulErr.get(0)).startsWith("e8 NO ").contains("Invalid target mailbox name");

            // Synchronizing literals and LITERAL+ for both RENAME arguments
            client.sendLine("r4 RENAME {8}");
            assertThat(client.readLine()).isEqualTo("+ OK");
            client.sendRaw("sarasoop {9+}" + CRLF + "LitTarget" + CRLF);
            assertThat(client.readUntilTag("r4")).containsExactly("r4 OK RENAME completed.");

            // UIDVALIDITY must strictly increase across DELETE -> CREATE and RENAME -> CREATE in the same second
            long uv1 = extractUidValidity(client.command("s1", "SELECT LitTarget"));
            assertThat(client.command("d1", "DELETE LitTarget")).containsExactly("d1 OK DELETE completed.");
            assertThat(client.command("c4", "CREATE LitTarget")).containsExactly("c4 OK CREATE completed.");
            long uv2 = extractUidValidity(client.command("s2", "SELECT LitTarget"));
            assertThat(uv2).isGreaterThan(uv1);

            assertThat(client.command("r5", "RENAME LitTarget LitTargetMoved"))
                .containsExactly("r5 OK RENAME completed.");
            assertThat(client.command("c5", "CREATE LitTarget")).containsExactly("c5 OK CREATE completed.");
            long uv3 = extractUidValidity(client.command("s3", "SELECT LitTarget"));
            assertThat(uv3).isGreaterThan(uv2);
        }
    }

    @Test
    public void renameInboxMovesMessagesWithFlagsPreservesInferiorsAndNotifiesSelectedSessions() throws Exception {
        GreenMailUser user = greenMail.setUser("foo@localhost", "pwd");
        MailFolder inbox = greenMail.getManagers().getImapHostManager().getInbox(user);
        long inboxUidValidity = inbox.getUidValidity();

        deliverTextMessage(user, "m1", "body1", greenMail.getImap().getServerSetup());
        deliverTextMessage(user, "m2", "body2", greenMail.getImap().getServerSetup());

        try (ImapTestClient client1 = ImapTestClient.connect(greenMail.getImap());
             ImapTestClient client2 = ImapTestClient.connect(greenMail.getImap())) {
            client1.readGreeting();
            client2.readGreeting();
            assertThat(client1.lastLine("l0", "LOGIN foo@localhost pwd")).startsWith("l0 OK ");
            assertThat(client2.lastLine("l0", "LOGIN foo@localhost pwd")).startsWith("l0 OK ");

            // Create an INBOX inferior and set flags + custom keyword on message 1
            assertThat(client1.command("c1", "CREATE INBOX.Sub")).containsExactly("c1 OK CREATE completed.");
            assertThat(client1.lastLine("sel1", "SELECT INBOX")).startsWith("sel1 OK [READ-WRITE]");
            assertThat(client1.lastLine("st1", "STORE 1 +FLAGS (\\Seen \\Flagged $Important)")).startsWith("st1 OK ");

            // Second session also selects INBOX (read-only EXAMINE)
            assertThat(client2.lastLine("sel2", "EXAMINE INBOX")).startsWith("sel2 OK [READ-ONLY]");

            // RENAME INBOX to a nested target (auto-creating \Noselect parent)
            List<String> renameLines = client1.command("r1", "RENAME inbox Archive.2026");
            // Issuing session with INBOX selected receives EXPUNGE notifications for moved messages
            assertThat(renameLines).containsExactly(
                "* 1 EXPUNGE",
                "* 1 EXPUNGE",
                "r1 OK RENAME completed."
            );

            // Second session with INBOX selected also receives EXPUNGE notifications on NOOP
            assertThat(client2.command("n2", "NOOP")).containsExactly(
                "* 1 EXPUNGE",
                "* 1 EXPUNGE",
                "n2 OK NOOP completed."
            );

            // INBOX still exists (empty, same UIDVALIDITY, preserved UIDNEXT) and INBOX.Sub is untouched
            List<String> statusInbox = client1.command("st2", "STATUS INBOX (MESSAGES UIDVALIDITY UIDNEXT)");
            assertThat(statusInbox.get(0))
                .contains("MESSAGES 0")
                .contains("UIDVALIDITY " + inboxUidValidity)
                .contains("UIDNEXT 3");
            assertThat(client1.command("l1", "LIST \"\" \"*\"")).contains(
                "* LIST () \".\" \"INBOX\"",
                "* LIST () \".\" \"INBOX.Sub\"",
                "* LIST (\\Noselect) \".\" \"Archive\"",
                "* LIST () \".\" \"Archive.2026\""
            );

            // Archive.2026 holds both moved messages with preserved flags & custom keyword
            List<String> selectArchive = client1.command("sel3", "SELECT Archive.2026");
            assertThat(selectArchive).anyMatch(l -> l.startsWith("* FLAGS (") && l.contains("$Important"));
            assertThat(selectArchive).contains("* 2 EXISTS", "* 2 RECENT");

            List<String> fetchArchive = client1.command("f1", "FETCH 1:2 (FLAGS)");
            assertThat(fetchArchive.get(0)).contains("\\Seen", "\\Flagged", "$Important");

            // Renaming empty INBOX under INBOX (RENAME INBOX INBOX.EmptySnap) also works
            assertThat(client1.command("r2", "RENAME INBOX INBOX.EmptySnap"))
                .containsExactly("r2 OK RENAME completed.");
            assertThat(greenMail.getManagers().getImapHostManager().getFolder(user, "INBOX.EmptySnap"))
                .isNotNull();
        }
    }

    @Test
    public void malformedSyntaxReturnsBadWithoutSideEffectsOrDesync() throws Exception {
        greenMail.setUser("foo@localhost", "pwd");

        try (ImapTestClient client = ImapTestClient.connect(greenMail.getImap())) {
            client.readGreeting();
            assertThat(client.lastLine("l0", "LOGIN foo@localhost pwd")).startsWith("l0 OK ");

            assertThat(client.command("c0", "CREATE Existing")).containsExactly("c0 OK CREATE completed.");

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
                List<String> lines = client.command(tag, cmd);
                assertThat(lines).as(cmd).noneMatch(l -> l.startsWith("+"));
                assertThat(lines).as(cmd).isNotEmpty();
                assertThat(lines.get(lines.size() - 1)).as(cmd).startsWith(tag + " BAD ");

                // Connection remains synchronized
                String noopTag = "n" + n;
                assertThat(client.command(noopTag, "NOOP"))
                    .as("NOOP after %s", cmd)
                    .containsExactly(noopTag + " OK NOOP completed.");
            }

            // Existing mailbox was never deleted/renamed and no "a" or "Target" was created
            assertThat(client.command("l1", "LIST \"\" \"*\"")).containsExactlyInAnyOrder(
                "* LIST () \".\" \"INBOX\"",
                "* LIST () \".\" \"Existing\"",
                "l1 OK LIST completed."
            );
        }
    }

    @Test
    public void unsolicitedResponsesDeliveredOnCreateDeleteRenameWhileSelected() throws Exception {
        GreenMailUser user = greenMail.setUser("foo@localhost", "pwd");

        try (ImapTestClient client = ImapTestClient.connect(greenMail.getImap())) {
            client.readGreeting();
            assertThat(client.lastLine("l0", "LOGIN foo@localhost pwd")).startsWith("l0 OK ");

            assertThat(client.lastLine("s1", "EXAMINE INBOX")).startsWith("s1 OK [READ-ONLY]");

            deliverTextMessage(user, "arr1", "body1", greenMail.getImap().getServerSetup());
            assertThat(client.command("c1", "CREATE Box1")).containsExactly(
                "* 1 EXISTS",
                "* 1 RECENT",
                "c1 OK CREATE completed."
            );

            deliverTextMessage(user, "arr2", "body2", greenMail.getImap().getServerSetup());
            assertThat(client.command("r1", "RENAME Box1 Box2")).containsExactly(
                "* 2 EXISTS",
                "* 2 RECENT",
                "r1 OK RENAME completed."
            );

            deliverTextMessage(user, "arr3", "body3", greenMail.getImap().getServerSetup());
            assertThat(client.command("d1", "DELETE Box2")).containsExactly(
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
            {"CREATE", " Work"},
            {"DELETE", " Work"},
            {"RENAME", " Work Other"}
        };
        for (String[] tc : cases) {
            String wire = executeCommand(factory.getCommand(tc[0]), "t1", tc[1], session);
            assertThat(wire).as(tc[0]).startsWith("t1 NO " + tc[0] + " failed.");
        }
    }

    @Test
    public void jakartaMailCreateRenameAndDeleteWorkEndToEnd() throws Exception {
        GreenMailUser user = greenMail.setUser("foo@localhost", "pwd");
        deliverTextMessage(user, "j1", "body", greenMail.getImap().getServerSetup());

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
            try (IMAPFolder inbox = (IMAPFolder) store.getFolder("INBOX")) {
                assertThat(inbox.delete(false)).isFalse();
                assertThat(inbox.exists()).isTrue();
                inbox.open(Folder.READ_ONLY);
                assertThat(inbox.getMessageCount()).isEqualTo(1);
            }
        }
    }

    @Test
    public void renameToUnusableParentKeepsMailboxAndMessages() throws Exception {
        GreenMailUser user = greenMail.setUser("foo@localhost", "pwd");
        deliverTextMessage(user, "keep", "body", greenMail.getImap().getServerSetup());

        try (ImapTestClient client = ImapTestClient.connect(greenMail.getImap())) {
            client.readGreeting();
            assertThat(client.lastLine("l0", "LOGIN foo@localhost pwd")).startsWith("l0 OK ");
            assertThat(client.lastLine("s0", "SELECT INBOX")).startsWith("s0 OK ");
            assertThat(client.lastLine("c1", "CREATE foo")).startsWith("c1 OK ");
            assertThat(client.lastLine("cp1", "COPY 1 foo")).startsWith("cp1 OK ");

            // The new parent does not exist, and a mailbox cannot become a child of itself.
            assertThat(client.lastLine("r1", "RENAME foo missing.bar")).startsWith("r1 NO ");
            assertThat(client.lastLine("r2", "RENAME foo foo.bar")).startsWith("r2 NO ");

            // The rejected renames must not have dropped foo or the message it holds.
            assertThat(client.command("st1", "STATUS foo (MESSAGES)"))
                .containsExactly("* STATUS \"foo\" (MESSAGES 1)", "st1 OK STATUS completed.");
        }
    }

    @Test
    public void renameNestedHierarchyQualifiedTargetAndCreateNoSelectUpgrade() throws Exception {
        GreenMailUser user = greenMail.setUser("foo@localhost", "pwd");
        String fooNs = ImapConstants.USER_NAMESPACE + ImapConstants.HIERARCHY_DELIMITER
            + user.getQualifiedMailboxName();

        try (ImapTestClient client = ImapTestClient.connect(greenMail.getImap())) {
            client.readGreeting();
            assertThat(client.lastLine("l0", "LOGIN foo@localhost pwd")).startsWith("l0 OK ");

            // CREATE a.b.c creates \Noselect intermediate folders a and a.b; CREATE a upgrades it
            assertThat(client.lastLine("c1", "CREATE \"a.b.c\"")).startsWith("c1 OK ");
            assertThat(client.lastLine("s1", "SELECT \"a\"")).startsWith("s1 NO ");
            assertThat(client.lastLine("c2", "CREATE \"a\"")).startsWith("c2 OK ");
            assertThat(client.lastLine("c3", "CREATE \"a\"")).startsWith("c3 NO ");
            assertThat(client.lastLine("s2", "SELECT \"a\"")).startsWith("s2 OK ");

            // Multi-level rename, cross-branch move, top-level promotion, same-basename collision, qualified target
            assertThat(client.lastLine("r1", "RENAME \"a.b.c\" \"a.b.d\"")).startsWith("r1 OK ");
            assertThat(client.lastLine("c4", "CREATE \"other\"")).startsWith("c4 OK ");
            assertThat(client.lastLine("r2", "RENAME \"a.b\" \"other.moved\"")).startsWith("r2 OK ");
            assertThat(client.lastLine("s3", "SELECT \"other.moved.d\"")).startsWith("s3 OK ");

            assertThat(client.lastLine("r3", "RENAME \"other.moved\" \"top\"")).startsWith("r3 OK ");
            assertThat(client.lastLine("s4", "SELECT \"top.d\"")).startsWith("s4 OK ");

            assertThat(client.lastLine("c5", "CREATE \"x.foo.bar\"")).startsWith("c5 OK ");
            assertThat(client.lastLine("c6", "CREATE \"foo\"")).startsWith("c6 OK ");
            assertThat(client.lastLine("r4", "RENAME \"x.foo.bar\" \"foo.baz\"")).startsWith("r4 OK ");
            assertThat(client.lastLine("s5", "SELECT \"foo.baz\"")).startsWith("s5 OK ");
            assertThat(client.lastLine("s6", "SELECT \"x.foo.baz\"")).startsWith("s6 NO ");

            assertThat(client.lastLine("r5", "RENAME \"top\" \"" + fooNs + ".qualified\"")).startsWith("r5 OK ");
            assertThat(client.lastLine("s7", "SELECT \"qualified.d\"")).startsWith("s7 OK ");
        }
    }

    @Test
    public void rejectsNamespaceRootsCrossUserTargetsAndInvalidDelimiters() throws Exception {
        GreenMailUser foo = greenMail.setUser("foo@localhost", "pwd");
        GreenMailUser other = greenMail.setUser("other@localhost", "pwd2");
        String fooNs = ImapConstants.USER_NAMESPACE + ImapConstants.HIERARCHY_DELIMITER
            + foo.getQualifiedMailboxName();
        String otherNs = ImapConstants.USER_NAMESPACE + ImapConstants.HIERARCHY_DELIMITER
            + other.getQualifiedMailboxName();

        try (ImapTestClient client = ImapTestClient.connect(greenMail.getImap())) {
            client.readGreeting();
            assertThat(client.lastLine("l0", "LOGIN foo@localhost pwd")).startsWith("l0 OK ");
            assertThat(client.lastLine("c0", "CREATE \"MyBox\"")).startsWith("c0 OK ");
            assertThat(client.lastLine("c1", "CREATE \"Trail.\"")).startsWith("c1 OK ");

            // Namespace roots, account roots, cross-user targets, and invalid delimiter positions
            int n = 1;
            for (String cmd : new String[]{
                "CREATE \"\"",
                "CREATE \"#mail\"",
                "CREATE \"" + fooNs + "\"",
                "CREATE \"" + otherNs + ".planted\"",
                "CREATE \".Lead\"",
                "CREATE \"A..B\"",
                "CREATE \"Double..\"",
                "CREATE \".\"",
                "DELETE \"\"",
                "DELETE \"#mail\"",
                "DELETE \"" + fooNs + "\"",
                "DELETE \"Trail.\"",
                "RENAME \"\" \"Pwned\"",
                "RENAME \"#mail\" \"Pwned\"",
                "RENAME \"" + fooNs + "\" \"Pwned\"",
                "RENAME \"MyBox\" \"\"",
                "RENAME \"MyBox\" \"#mail\"",
                "RENAME \"MyBox\" \"" + fooNs + "\"",
                "RENAME \"MyBox\" \"" + otherNs + ".Stolen\"",
                "RENAME \"MyBox\" \"#other\"",
                "RENAME \"Trail.\" \"Other\"",
                "RENAME \"Trail\" \"Other.\""
            }) {
                String tag = "rej" + n++;
                assertThat(client.lastLine(tag, cmd)).as(cmd).startsWith(tag + " NO ");
            }

            assertThat(greenMail.getManagers().getImapHostManager().getFolder(foo, "MyBox")).isNotNull();
            assertThat(greenMail.getManagers().getImapHostManager().listMailboxes(other, "*")).hasSize(1);
        }
    }

    @Test
    public void mailboxNameInErrorResponseDoesNotInjectLines() throws Exception {
        greenMail.setUser("foo@localhost", "pwd");

        try (ImapTestClient client = ImapTestClient.connect(greenMail.getImap())) {
            assertThat(client.readGreeting()).startsWith("* OK");
            assertThat(client.lastLine("a1", "LOGIN foo@localhost pwd")).startsWith("a1 OK");

            // Non-existent mailbox name supplied as a non-synchronizing literal carrying a
            // CRLF ("INBOX\r\nX" == 8 bytes). DELETE fails and the name is echoed back in
            // the tagged "NO ... No such folder : <name>" response.
            client.sendRaw("a2 DELETE {8+}" + CRLF + "INBOX" + CRLF + "X" + CRLF);

            List<String> lines = client.readUntilTag("a2");
            // The CRLF carried in the mailbox name must not split the response into a
            // forged "X" line; the whole reason stays on the single tagged line.
            assertThat(lines).doesNotContain("X");
            assertThat(lines).hasSize(1);
            assertThat(lines.get(0)).startsWith("a2 NO").contains("No such folder : INBOXX");
        }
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
