package com.icegreen.greenmail.imap.commands;

import com.icegreen.greenmail.imap.ImapConstants;
import com.icegreen.greenmail.imap.ImapHostManager;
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
import com.icegreen.greenmail.util.ServerSetupTest;
import jakarta.mail.Folder;
import org.eclipse.angus.mail.imap.IMAPFolder;
import org.eclipse.angus.mail.imap.IMAPStore;
import org.junit.Rule;
import org.junit.Test;

import java.lang.reflect.Proxy;
import java.util.Collection;
import java.util.Collections;
import java.util.List;

import static com.icegreen.greenmail.imap.commands.ImapCommandTestSupport.assertValidStates;
import static com.icegreen.greenmail.imap.commands.ImapCommandTestSupport.deliverTextMessage;
import static com.icegreen.greenmail.imap.commands.ImapCommandTestSupport.executeCommand;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Protocol, state, wire-parsing, wildcard, lifecycle, concurrency, and Jakarta Mail tests for
 * {@code LIST} (RFC 3501 §§6.3.8, 7.2.2) and {@code LSUB} (RFC 3501 §§6.3.9, 7.2.3).
 */
public class ListAndLsubCommandTest {
    private static final String CRLF = "\r\n";

    @Rule
    public final GreenMailRule greenMail = new GreenMailRule(ServerSetupTest.IMAP);

    @Test
    public void stateEnforcementCaseInsensitivityAndUidRejection() throws Exception {
        greenMail.setUser("foo@localhost", "pwd");

        ImapCommandFactory factory = new ImapCommandFactory();
        for (String name : new String[]{"LIST", "LSUB"}) {
            ImapCommand cmd = factory.getCommand(name);
            assertValidStates(cmd, ImapSessionState.AUTHENTICATED, ImapSessionState.SELECTED);
            assertThat(cmd.validForState(null)).as(name + " null").isFalse();
        }

        try (ImapTestClient client = ImapTestClient.connect(greenMail.getImap())) {
            client.readGreeting();

            // Rejected in NON_AUTHENTICATED state with tagged BAD
            assertThat(client.command("n1", "LIST \"\" \"*\""))
                .containsExactly("n1 BAD Command LIST not valid in this state");
            assertThat(client.command("n2", "LSUB \"\" \"*\""))
                .containsExactly("n2 BAD Command LSUB not valid in this state");

            assertThat(client.lastLine("l0", "LOGIN foo@localhost pwd")).startsWith("l0 OK ");
            assertThat(client.command("s0", "SUBSCRIBE INBOX")).containsExactly("s0 OK SUBSCRIBE completed.");

            // Case-insensitive dispatch in AUTHENTICATED state
            assertThat(client.command("a1", "lIsT \"\" \"INBOX\"")).containsExactly(
                "* LIST () \".\" \"INBOX\"",
                "a1 OK LIST completed."
            );
            assertThat(client.command("a2", "lSuB \"\" \"INBOX\"")).containsExactly(
                "* LSUB () \".\" \"INBOX\"",
                "a2 OK LSUB completed."
            );

            // Valid in SELECT (READ-WRITE) and EXAMINE (READ-ONLY); UID prefix rejected with tagged BAD
            for (String selectCmd : new String[]{"SELECT INBOX", "EXAMINE INBOX"}) {
                assertThat(client.lastLine("sel", selectCmd)).startsWith("sel OK ");

                assertThat(client.lastLine("u1", "UID LIST \"\" \"*\"")).startsWith("u1 BAD ");
                assertThat(client.lastLine("u2", "UID LSUB \"\" \"*\"")).startsWith("u2 BAD ");

                assertThat(client.command("c1", "lIsT \"\" \"INBOX\"")).containsExactly(
                    "* LIST () \".\" \"INBOX\"",
                    "c1 OK LIST completed."
                );
                assertThat(client.command("c2", "lSuB \"\" \"INBOX\"")).containsExactly(
                    "* LSUB () \".\" \"INBOX\"",
                    "c2 OK LSUB completed."
                );
            }
        }
    }

    @Test
    public void hierarchyDelimiterInquiryAndMalformedUtf7Safety() throws Exception {
        GreenMailUser user = greenMail.setUser("foo@localhost", "pwd");
        String userNs = ImapConstants.USER_NAMESPACE + "." + user.getQualifiedMailboxName();

        try (ImapTestClient client = ImapTestClient.connect(greenMail.getImap())) {
            client.readGreeting();
            assertThat(client.lastLine("l0", "LOGIN foo@localhost pwd")).startsWith("l0 OK ");
            assertThat(client.command("s0", "SUBSCRIBE INBOX")).containsExactly("s0 OK SUBSCRIBE completed.");

            // Empty mailbox pattern returns hierarchy delimiter and root name (RFC 3501 §6.3.8)
            String[][] inquiryCases = {
                {"LIST \"\" \"\"", "* LIST (\\Noselect) \".\" \"\"", "LIST"},
                {"LIST \"INBOX\" \"\"", "* LIST (\\Noselect) \".\" \"\"", "LIST"},
                {"LIST \"Foo.Bar\" \"\"", "* LIST (\\Noselect) \".\" \"\"", "LIST"},
                {"LIST \"#other.foo\" \"\"", "* LIST (\\Noselect) \".\" \"\"", "LIST"},
                {"LIST \"#mail\" \"\"", "* LIST (\\Noselect) \".\" \"#mail\"", "LIST"},
                {"LIST \"#MAIL\" \"\"", "* LIST (\\Noselect) \".\" \"#mail\"", "LIST"},
                {"LIST \"#mail.\" \"\"", "* LIST (\\Noselect) \".\" \"#mail\"", "LIST"},
                {"LIST \"#mail.foo.bar\" \"\"", "* LIST (\\Noselect) \".\" \"#mail\"", "LIST"},
                {"LSUB \"\" \"\"", "* LSUB (\\Noselect) \".\" \"\"", "LSUB"},
                {"LSUB \"#mail.foo\" \"\"", "* LSUB (\\Noselect) \".\" \"#mail\"", "LSUB"}
            };
            int n = 1;
            for (String[] tc : inquiryCases) {
                String tag = "q" + n++;
                assertThat(client.command(tag, tc[0]))
                    .as(tc[0])
                    .containsExactly(tc[1], tag + " OK " + tc[2] + " completed.");
            }

            // Empty synchronizing literal {0} and LITERAL+ {0+} also trigger hierarchy inquiry
            client.sendLine("sl1 LIST {0}");
            assertThat(client.readLine()).isEqualTo("+ OK");
            client.sendLine(" {0}");
            assertThat(client.readLine()).isEqualTo("+ OK");
            client.sendLine("");
            assertThat(client.readUntilTag("sl1")).containsExactly(
                "* LIST (\\Noselect) \".\" \"\"",
                "sl1 OK LIST completed."
            );

            client.sendRaw("pl1 LSUB {0+}" + CRLF + " {0+}" + CRLF + CRLF);
            assertThat(client.readUntilTag("pl1")).containsExactly(
                "* LSUB (\\Noselect) \".\" \"\"",
                "pl1 OK LSUB completed."
            );

            // Non-empty malformed modified UTF-7 (e.g. "&" or "&A") decodes to empty in Angus Mail:
            // must NOT falsely trigger the empty-pattern hierarchy delimiter inquiry
            for (String badPattern : new String[]{"\"&\"", "\"&A\"", "&"}) {
                assertThat(client.command("mp" + n, "LIST \"\" " + badPattern))
                    .as("LIST pattern " + badPattern)
                    .containsExactly("mp" + n + " OK LIST completed.");
                n++;
                assertThat(client.command("mp" + n, "LSUB \"\" " + badPattern))
                    .as("LSUB pattern " + badPattern)
                    .containsExactly("mp" + n + " OK LSUB completed.");
                n++;
            }

            // Non-empty malformed modified UTF-7 reference must NOT silently fall back to empty reference
            assertThat(client.command("mr1", "LIST \"&\" \"*\""))
                .containsExactly("mr1 OK LIST completed.");
            assertThat(client.command("mr2", "LSUB \"&\" \"*\""))
                .containsExactly("mr2 OK LSUB completed.");
            // Namespace breakout in mailboxPattern still overrides a malformed reference
            assertThat(client.command("mr3", "LIST \"&\" \"" + userNs + ".INBOX\"")).containsExactly(
                "* LIST () \".\" \"" + userNs + ".INBOX\"",
                "mr3 OK LIST completed."
            );
        }
    }

    @Test
    public void referenceCombinationBreakoutAndNamespaceIsolation() throws Exception {
        GreenMailUser foo = greenMail.setUser("foo@localhost", "pwd");
        GreenMailUser bar = greenMail.setUser("bar@localhost", "pwd");
        String fooNs = ImapConstants.USER_NAMESPACE + "." + foo.getQualifiedMailboxName();
        String barNs = ImapConstants.USER_NAMESPACE + "." + bar.getQualifiedMailboxName();

        try (ImapTestClient client = ImapTestClient.connect(greenMail.getImap())) {
            client.readGreeting();
            assertThat(client.lastLine("l0", "LOGIN foo@localhost pwd")).startsWith("l0 OK ");

            assertThat(client.command("c1", "CREATE Foo.Bar")).containsExactly("c1 OK CREATE completed.");
            assertThat(client.command("c2", "CREATE Foo.Bar.Baz")).containsExactly("c2 OK CREATE completed.");
            assertThat(client.command("c3", "CREATE INBOX.Alerts")).containsExactly("c3 OK CREATE completed.");

            // Relative reference forms (with/without trailing delimiter, leading delimiter on pattern, case-insensitive)
            for (String cmd : new String[]{
                "LIST \"Foo\" \"%\"",
                "LIST \"Foo.\" \"%\"",
                "LIST \"Foo\" \".%\"",
                "LIST \"Foo.\" \".%\"",
                "LIST \"foo\" \"%\""
            }) {
                assertThat(client.command("r1", cmd))
                    .as(cmd)
                    .containsExactly(
                        "* LIST () \".\" \"Foo.Bar\"",
                        "r1 OK LIST completed."
                    );
            }

            assertThat(client.command("r2", "LIST \"Foo\" \"*\"")).containsExactly(
                "* LIST () \".\" \"Foo.Bar\"",
                "* LIST () \".\" \"Foo.Bar.Baz\"",
                "r2 OK LIST completed."
            );

            // INBOX / inbox reference lists children under canonical INBOX
            for (String cmd : new String[]{"LIST \"INBOX\" \"%\"", "LIST \"inbox\" \"%\"", "LIST \"inbox.\" \"%\""}) {
                assertThat(client.command("ri", cmd))
                    .as(cmd)
                    .containsExactly(
                        "* LIST () \".\" \"INBOX.Alerts\"",
                        "ri OK LIST completed."
                    );
            }

            // Namespace breakout: fully-qualified pattern overrides non-empty reference
            assertThat(client.command("br1", "LIST \"Foo\" \"" + fooNs + ".INBOX\"")).containsExactly(
                "* LIST () \".\" \"" + fooNs + ".INBOX\"",
                "br1 OK LIST completed."
            );

            // Fully-qualified reference preserves personal namespace prefix in results
            for (String cmd : new String[]{
                "LIST \"" + fooNs + "\" \"INBOX\"",
                "LIST \"" + fooNs + ".\" \"INBOX\"",
                "LIST \"#mail\" \"" + foo.getQualifiedMailboxName() + ".INBOX\""
            }) {
                assertThat(client.command("qr", cmd))
                    .as(cmd)
                    .containsExactly(
                        "* LIST () \".\" \"" + fooNs + ".INBOX\"",
                        "qr OK LIST completed."
                    );
            }

            // Cross-user, foreign-namespace, root-only, and empty-segment patterns match nothing
            String[] isolatedPatterns = {
                "LIST \"\" \"#mail\"",
                "LIST \"\" \"#mail.*\"",
                "LIST \"\" \"#mail.%\"",
                "LIST \"\" \"" + fooNs + "\"",
                "LIST \"\" \"" + barNs + ".*\"",
                "LIST \"" + barNs + "\" \"*\"",
                "LIST \"Foo\" \"" + barNs + ".INBOX\"",
                "LIST \"#other\" \"*\"",
                "LIST \"\" \".\"",
                "LIST \"\" \".*\"",
                "LIST \"\" \"Foo.\"",
                "LIST \"\" \"INBOX.\"",
                "LIST \"\" \"Foo..Bar\"",
                "LIST \".\" \"INBOX\"",
                "LIST \".\" \".INBOX\""
            };
            int n = 1;
            for (String cmd : isolatedPatterns) {
                String tag = "iso" + n++;
                assertThat(client.command(tag, cmd))
                    .as(cmd)
                    .containsExactly(tag + " OK LIST completed.");
            }

            // LSUB likewise must not leak namespace roots, cross-user subscriptions, or empty-segment matches
            for (String cmd : new String[]{
                "LSUB \"\" \"#mail\"",
                "LSUB \"\" \"" + fooNs + "\"",
                "LSUB \"\" \"" + barNs + ".*\"",
                "LSUB \"\" \".\"",
                "LSUB \"\" \".*\"",
                "LSUB \"\" \"Foo.\""
            }) {
                String tag = "liso" + n++;
                assertThat(client.command(tag, cmd))
                    .as(cmd)
                    .containsExactly(tag + " OK LSUB completed.");
            }

            // NUL byte inside literal pattern returns 0 matches cleanly
            client.sendRaw("nul1 LIST \"\" {3+}" + CRLF + "a\0b" + CRLF);
            assertThat(client.readUntilTag("nul1")).containsExactly("nul1 OK LIST completed.");
        }
    }

    @Test
    public void wildcardsInboxVisibilityQuotingAndModifiedUtf7() throws Exception {
        greenMail.setUser("foo@localhost", "pwd");

        try (ImapTestClient client = ImapTestClient.connect(greenMail.getImap())) {
            client.readGreeting();
            assertThat(client.lastLine("l0", "LOGIN foo@localhost pwd")).startsWith("l0 OK ");

            assertThat(client.command("c1", "CREATE Deep.Mid.Leaf")).containsExactly("c1 OK CREATE completed.");
            assertThat(client.command("c2", "CREATE INBOX.Sub")).containsExactly("c2 OK CREATE completed.");
            assertThat(client.command("c3", "CREATE [Gmail].Sent")).containsExactly("c3 OK CREATE completed.");
            assertThat(client.command("c4", "CREATE \"ab\\\"cd\"")).containsExactly("c4 OK CREATE completed.");
            assertThat(client.command("c5", "CREATE \"a\\\\b\"")).containsExactly("c5 OK CREATE completed.");
            assertThat(client.command("c6", "CREATE \"Entw&APw-rfe\"")).containsExactly("c6 OK CREATE completed.");
            assertThat(client.command("c7", "CREATE \"A&-B\"")).containsExactly("c7 OK CREATE completed.");

            // Unquoted '%' returns top-level mailboxes including \Noselect hierarchy levels
            assertThat(client.command("w1", "LIST \"\" %")).containsExactlyInAnyOrder(
                "* LIST () \".\" \"INBOX\"",
                "* LIST (\\Noselect) \".\" \"Deep\"",
                "* LIST (\\Noselect) \".\" \"[Gmail]\"",
                "* LIST () \".\" \"ab\\\"cd\"",
                "* LIST () \".\" \"a\\\\b\"",
                "* LIST () \".\" \"Entw&APw-rfe\"",
                "* LIST () \".\" \"A&-B\"",
                "w1 OK LIST completed."
            );

            // Stepping down hierarchy with '%' returns \Noselect intermediate and selectable leaf
            assertThat(client.command("w2", "LIST \"\" Deep.%")).containsExactly(
                "* LIST (\\Noselect) \".\" \"Deep.Mid\"",
                "w2 OK LIST completed."
            );
            assertThat(client.command("w3", "LIST \"\" Deep.Mid.%")).containsExactly(
                "* LIST () \".\" \"Deep.Mid.Leaf\"",
                "w3 OK LIST completed."
            );

            // Unquoted list-char pattern with ']' and '*'
            assertThat(client.command("w4", "LIST \"\" [Gmail].*")).containsExactly(
                "* LIST () \".\" \"[Gmail].Sent\"",
                "w4 OK LIST completed."
            );

            // Special INBOX matching: case-insensitive match always returned as canonical "INBOX"
            for (String pattern : new String[]{"INBOX", "inbox", "InBoX", "inb*", "INB%", "i%x"}) {
                assertThat(client.command("ib", "LIST \"\" " + pattern))
                    .as("pattern " + pattern)
                    .contains(
                        "* LIST () \".\" \"INBOX\"",
                        "ib OK LIST completed."
                    );
            }
            assertThat(client.command("ib1", "LIST \"\" INBOX%")).containsExactly(
                "* LIST () \".\" \"INBOX\"",
                "ib1 OK LIST completed."
            );
            assertThat(client.command("ib2", "LIST \"\" INBOX*")).containsExactlyInAnyOrder(
                "* LIST () \".\" \"INBOX\"",
                "* LIST () \".\" \"INBOX.Sub\"",
                "ib2 OK LIST completed."
            );

            // Modified UTF-7 wildcard matching and literal '&' round-trip
            assertThat(client.command("u1", "LIST \"\" \"Entw&APw-*\"")).containsExactly(
                "* LIST () \".\" \"Entw&APw-rfe\"",
                "u1 OK LIST completed."
            );
            assertThat(client.command("u2", "LIST \"\" \"A&-*\"")).containsExactly(
                "* LIST () \".\" \"A&-B\"",
                "u2 OK LIST completed."
            );

            // Synchronizing literal and LITERAL+ mailbox patterns
            client.sendLine("lit1 LIST \"\" {6}");
            assertThat(client.readLine()).isEqualTo("+ OK");
            client.sendLine("Deep.%");
            assertThat(client.readUntilTag("lit1")).containsExactly(
                "* LIST (\\Noselect) \".\" \"Deep.Mid\"",
                "lit1 OK LIST completed."
            );

            client.sendRaw("lit2 LIST \"\" {8+}" + CRLF + "[Gmail]*" + CRLF);
            assertThat(client.readUntilTag("lit2")).containsExactlyInAnyOrder(
                "* LIST (\\Noselect) \".\" \"[Gmail]\"",
                "* LIST () \".\" \"[Gmail].Sent\"",
                "lit2 OK LIST completed."
            );
        }
    }

    @Test
    public void lsubSubscribedDeletedRenamedAndPercentAncestorSemantics() throws Exception {
        greenMail.setUser("foo@localhost", "pwd");

        try (ImapTestClient client = ImapTestClient.connect(greenMail.getImap())) {
            client.readGreeting();
            assertThat(client.lastLine("l0", "LOGIN foo@localhost pwd")).startsWith("l0 OK ");

            // Create selectable Parent and Parent.Child.Grand; subscribe ONLY to Parent.Child.Grand
            assertThat(client.command("c1", "CREATE Parent")).containsExactly("c1 OK CREATE completed.");
            assertThat(client.command("c2", "CREATE Parent.Child.Grand")).containsExactly("c2 OK CREATE completed.");
            assertThat(client.command("s1", "SUBSCRIBE Parent.Child.Grand"))
                .containsExactly("s1 OK SUBSCRIBE completed.");

            // RFC 3501 §6.3.9: '%' returns unsubscribed ancestor with \Noselect even when Parent is selectable in LIST
            assertThat(client.command("ls1", "LSUB \"\" \"%\"")).containsExactly(
                "* LSUB (\\Noselect) \".\" \"Parent\"",
                "ls1 OK LSUB completed."
            );
            assertThat(client.command("ls2", "LSUB \"Parent\" \"%\"")).containsExactly(
                "* LSUB (\\Noselect) \".\" \"Parent.Child\"",
                "ls2 OK LSUB completed."
            );
            assertThat(client.command("ls3", "LSUB \"parent.\" \"%\"")).containsExactly(
                "* LSUB (\\Noselect) \".\" \"Parent.Child\"",
                "ls3 OK LSUB completed."
            );
            assertThat(client.command("ls4", "LSUB \"Parent.Child\" \"%\"")).containsExactly(
                "* LSUB () \".\" \"Parent.Child.Grand\"",
                "ls4 OK LSUB completed."
            );

            // Non-trailing '%' does NOT synthesize unsubscribed hierarchy ancestors
            assertThat(client.command("ls5", "LSUB \"\" \"P%t\""))
                .containsExactly("ls5 OK LSUB completed.");

            // '*' returns only directly subscribed mailboxes, not unsubscribed parents
            assertThat(client.command("ls6", "LSUB \"\" \"*\"")).containsExactly(
                "* LSUB () \".\" \"Parent.Child.Grand\"",
                "ls6 OK LSUB completed."
            );

            // Once Parent itself is subscribed, LSUB '%' returns Parent as selectable (not \Noselect)
            assertThat(client.command("s2", "SUBSCRIBE Parent")).containsExactly("s2 OK SUBSCRIBE completed.");
            assertThat(client.command("ls7", "LSUB \"\" \"%\"")).containsExactly(
                "* LSUB () \".\" \"Parent\"",
                "ls7 OK LSUB completed."
            );

            // Deleting Parent.Child.Grand retains it as \Noselect in LSUB '*' and Parent.Child as \Noselect in '%'
            assertThat(client.command("d1", "DELETE Parent.Child.Grand")).containsExactly("d1 OK DELETE completed.");
            assertThat(client.command("ls8", "LSUB \"\" \"*\"")).containsExactly(
                "* LSUB (\\Noselect) \".\" \"Parent.Child.Grand\"",
                "* LSUB () \".\" \"Parent\"",
                "ls8 OK LSUB completed."
            );
            assertThat(client.command("ls9", "LSUB \"Parent\" \"%\"")).containsExactly(
                "* LSUB (\\Noselect) \".\" \"Parent.Child\"",
                "ls9 OK LSUB completed."
            );

            // Recreating restores selectable status in LSUB
            assertThat(client.command("c3", "CREATE Parent.Child.Grand")).containsExactly("c3 OK CREATE completed.");
            assertThat(client.command("ls10", "LSUB \"Parent.Child\" \"%\"")).containsExactly(
                "* LSUB () \".\" \"Parent.Child.Grand\"",
                "ls10 OK LSUB completed."
            );

            // Renaming keeps the old subscription as \Noselect
            assertThat(client.command("r1", "RENAME Parent.Child.Grand Parent.Child.Moved"))
                .containsExactly("r1 OK RENAME completed.");
            assertThat(client.command("ls11", "LSUB \"Parent.Child\" \"%\"")).containsExactly(
                "* LSUB (\\Noselect) \".\" \"Parent.Child.Grand\"",
                "ls11 OK LSUB completed."
            );
        }
    }

    @Test
    public void wildcardsInLeadingMiddleAndMultiSegmentPositionsAndLsubAcrossRename() throws Exception {
        greenMail.setUser("foo@localhost", "pwd");

        try (ImapTestClient client = ImapTestClient.connect(greenMail.getImap())) {
            client.readGreeting();
            assertThat(client.lastLine("l0", "LOGIN foo@localhost pwd")).startsWith("l0 OK ");

            assertThat(client.lastLine("c1", "CREATE \"Foo.Bar\"")).startsWith("c1 OK ");
            assertThat(client.lastLine("c2", "CREATE \"Foo.Bar.Baz\"")).startsWith("c2 OK ");
            assertThat(client.lastLine("c3", "CREATE \"FooBar\"")).startsWith("c3 OK ");
            assertThat(client.lastLine("c4", "CREATE \"Alpha.Bar\"")).startsWith("c4 OK ");

            // Wildcards in leading, middle, and multi-segment positions
            assertThat(client.command("w1", "LIST \"\" \"*.Bar\"")).containsExactlyInAnyOrder(
                "* LIST () \".\" \"Foo.Bar\"",
                "* LIST () \".\" \"Alpha.Bar\"",
                "w1 OK LIST completed."
            );
            assertThat(client.command("w2", "LIST \"\" \"%.Baz\""))
                .containsExactly("w2 OK LIST completed.");
            assertThat(client.command("w3", "LIST \"\" \"%.%.Baz\"")).containsExactly(
                "* LIST () \".\" \"Foo.Bar.Baz\"",
                "w3 OK LIST completed."
            );
            assertThat(client.command("w4", "LIST \"\" \"f*r\"")).containsExactlyInAnyOrder(
                "* LIST () \".\" \"Foo.Bar\"",
                "* LIST () \".\" \"FooBar\"",
                "w4 OK LIST completed."
            );
            assertThat(client.command("w5", "LIST \"\" \"f%r\"")).containsExactly(
                "* LIST () \".\" \"FooBar\"",
                "w5 OK LIST completed."
            );
            assertThat(client.command("w6", "LIST \"\" \"INB*X\"")).containsExactly(
                "* LIST () \".\" \"INBOX\"",
                "w6 OK LIST completed."
            );

            // LSUB with leading wildcards and subscription persistence across RENAME + UNSUBSCRIBE
            assertThat(client.lastLine("s1", "SUBSCRIBE \"Foo.Bar\"")).startsWith("s1 OK ");
            assertThat(client.lastLine("s2", "SUBSCRIBE \"FooBar\"")).startsWith("s2 OK ");
            assertThat(client.lastLine("r1", "RENAME \"FooBar\" \"RenamedBox\"")).startsWith("r1 OK ");

            assertThat(client.command("l1", "LSUB \"\" \"*.Bar\"")).containsExactly(
                "* LSUB () \".\" \"Foo.Bar\"",
                "l1 OK LSUB completed."
            );
            assertThat(client.command("l2", "LSUB \"\" \"*Bar\"")).containsExactlyInAnyOrder(
                "* LSUB () \".\" \"Foo.Bar\"",
                "* LSUB (\\Noselect) \".\" \"FooBar\"",
                "l2 OK LSUB completed."
            );

            assertThat(client.lastLine("u1", "UNSUBSCRIBE \"FooBar\"")).startsWith("u1 OK ");
            assertThat(client.command("l3", "LSUB \"\" \"*Bar\"")).containsExactly(
                "* LSUB () \".\" \"Foo.Bar\"",
                "l3 OK LSUB completed."
            );
        }
    }

    @Test
    public void malformedSyntaxReturnsBadWithArgSyntaxAndKeepsSessionSynchronized() throws Exception {
        greenMail.setUser("foo@localhost", "pwd");

        try (ImapTestClient client = ImapTestClient.connect(greenMail.getImap())) {
            client.readGreeting();
            assertThat(client.lastLine("l0", "LOGIN foo@localhost pwd")).startsWith("l0 OK ");

            String[] malformed = {
                "LIST",
                "LIST \"\"",
                "LIST \"\" \"*\" extra",
                "LIST \"\" \"*\" ",
                "LIST \"\" \"*\"\t",
                "LIST \"\" \"*\"\rfoo",
                "LIST * *",
                "LIST % *",
                "LIST \"\" (",
                "LIST \"\" )",
                "LIST \"\" \"a\"b",
                "LIST \"a\"b \"*\"",
                "LIST \"\" {abc}",
                "LSUB",
                "LSUB \"\"",
                "LSUB \"\" \"*\" extra",
                "LSUB \"\" \"*\" ",
                "LSUB \"\" \"*\"\t",
                "LSUB \"\" \"*\"\rfoo",
                "LSUB * *",
                "LSUB % *",
                "LSUB \"\" (",
                "LSUB \"\" )",
                "LSUB \"\" \"a\"b",
                "LSUB \"\" {abc}"
            };

            int n = 1;
            for (String cmd : malformed) {
                String tag = "b" + n++;
                String expectedName = cmd.startsWith("LIST") ? "LIST" : "LSUB";
                List<String> lines = client.command(tag, cmd);
                assertThat(lines).as(cmd).hasSize(1);
                assertThat(lines.get(0)).as(cmd)
                    .startsWith(tag + " BAD ")
                    .contains("<tag> " + expectedName + " <reference-name> <mailbox-name-with-wildcards>");
            }

            // TAB between command name and arguments returns tagged BAD
            for (String cmd : new String[]{"LIST\t\"\" \"*\"", "LSUB\t\"\" \"*\""}) {
                String tag = "b" + n++;
                List<String> lines = client.command(tag, cmd);
                assertThat(lines).as(cmd).hasSize(1);
                assertThat(lines.get(0)).as(cmd).startsWith(tag + " BAD ");
            }

            // Session remains cleanly synchronized after malformed commands
            assertThat(client.command("ok1", "LIST \"\" \"INBOX\"")).containsExactly(
                "* LIST () \".\" \"INBOX\"",
                "ok1 OK LIST completed."
            );
            assertThat(client.command("ok2", "LSUB \"\" \"\"")).containsExactly(
                "* LSUB (\\Noselect) \".\" \"\"",
                "ok2 OK LSUB completed."
            );
        }
    }

    @Test
    public void unsolicitedResponsesDeliveredInSelectAndExamineStates() throws Exception {
        GreenMailUser user = greenMail.setUser("foo@localhost", "pwd");

        try (ImapTestClient client1 = ImapTestClient.connect(greenMail.getImap());
             ImapTestClient client2 = ImapTestClient.connect(greenMail.getImap())) {
            client1.readGreeting();
            client2.readGreeting();
            assertThat(client1.lastLine("l0", "LOGIN foo@localhost pwd")).startsWith("l0 OK ");
            assertThat(client2.lastLine("l0", "LOGIN foo@localhost pwd")).startsWith("l0 OK ");

            assertThat(client1.command("s0", "SUBSCRIBE INBOX")).containsExactly("s0 OK SUBSCRIBE completed.");
            assertThat(client1.lastLine("e1", "EXAMINE INBOX")).startsWith("e1 OK [READ-ONLY]");

            // Arrival delivered on empty-pattern LIST without clearing \Recent under EXAMINE
            deliverTextMessage(user, "arr1", "body1", greenMail.getImap().getServerSetup());
            assertThat(client1.command("lst1", "LIST \"\" \"\"")).containsExactly(
                "* LIST (\\Noselect) \".\" \"\"",
                "* 1 EXISTS",
                "* 1 RECENT",
                "lst1 OK LIST completed."
            );

            // Second arrival delivered on LSUB without clearing \Recent under EXAMINE
            deliverTextMessage(user, "arr2", "body2", greenMail.getImap().getServerSetup());
            assertThat(client1.command("lsub1", "LSUB \"\" \"INBOX\"")).containsExactly(
                "* LSUB () \".\" \"INBOX\"",
                "* 2 EXISTS",
                "* 2 RECENT",
                "lsub1 OK LSUB completed."
            );

            // Second session SELECTs INBOX, still sees both \Recent messages, and expunges message 1
            List<String> sel2 = client2.command("sel2", "SELECT INBOX");
            assertThat(sel2).contains("* 2 EXISTS", "* 2 RECENT");
            assertThat(sel2.get(sel2.size() - 1)).startsWith("sel2 OK [READ-WRITE]");

            assertThat(client2.lastLine("st2", "STORE 1 +FLAGS (\\Deleted)")).startsWith("st2 OK ");
            assertThat(client2.lastLine("ex2", "EXPUNGE")).startsWith("ex2 OK ");

            // Session 1 receives pending flag update and EXPUNGE during LIST
            assertThat(client1.command("lst2", "LIST \"\" \"INBOX\"")).containsExactly(
                "* LIST () \".\" \"INBOX\"",
                "* 1 FETCH (FLAGS (\\Deleted))",
                "* 1 EXPUNGE",
                "lst2 OK LIST completed."
            );
        }
    }

    @Test
    public void nullHostNullUserAndCustomDelimiterEscaping() throws Exception {
        UserManager userManager = greenMail.getManagers().getUserManager();
        GreenMailUser user = greenMail.setUser("foo@localhost", "pwd");
        ImapCommandFactory factory = new ImapCommandFactory();

        // 1) Null host returns tagged NO instead of NPE for both empty and non-empty patterns
        ImapSessionImpl nullHostSession = new ImapSessionImpl(null, userManager, null, "127.0.0.1");
        nullHostSession.setAuthenticated(user);
        for (String name : new String[]{"LIST", "LSUB"}) {
            for (String args : new String[]{" \"\" \"\"", " \"\" \"*\""}) {
                String wire = executeCommand(factory.getCommand(name), "t1", args, nullHostSession);
                assertThat(wire)
                    .as("null host " + name + args)
                    .startsWith("t1 NO " + name + " failed. Mail store unavailable");
            }
        }

        // 2) Null user returns tagged NO instead of NPE for both empty and non-empty patterns
        ImapSessionImpl nullUserSession = new ImapSessionImpl(
            greenMail.getManagers().getImapHostManager(), userManager, null, "127.0.0.1");
        nullUserSession.setAuthenticated(null);
        for (String name : new String[]{"LIST", "LSUB"}) {
            for (String args : new String[]{" \"\" \"\"", " \"\" \"*\""}) {
                String wire = executeCommand(factory.getCommand(name), "t2", args, nullUserSession);
                assertThat(wire)
                    .as("null user " + name + args)
                    .startsWith("t2 NO " + name + " failed. No authenticated user");
            }
        }

        // 3) Custom host with backslash hierarchy delimiter escapes delimiter per RFC 3501 §9 QUOTED-CHAR
        String userPrefix = ImapConstants.USER_NAMESPACE + "\\" + user.getQualifiedMailboxName() + "\\";
        ImapHostManager backslashHost = new BackslashDelimiterHost(userPrefix + "Work\\Sub");
        ImapSessionImpl customSession = new ImapSessionImpl(backslashHost, userManager, null, "127.0.0.1");
        customSession.setAuthenticated(user);

        String emptyInquiry = executeCommand(factory.getCommand("LIST"), "d1", " \"\" \"\"", customSession);
        assertThat(emptyInquiry).isEqualTo(
            "* LIST (\\Noselect) \"\\\\\" \"\"" + CRLF
                + "d1 OK LIST completed." + CRLF
        );

        String listed = executeCommand(factory.getCommand("LIST"), "d2", " \"\" \"*\"", customSession);
        assertThat(listed).isEqualTo(
            "* LIST () \"\\\\\" \"Work\\\\Sub\"" + CRLF
                + "d2 OK LIST completed." + CRLF
        );
    }

    @Test
    public void concurrentListAndLsubDuringMailboxMutations() throws Exception {
        ImapHostManager host = greenMail.getManagers().getImapHostManager();
        GreenMailUser user = greenMail.setUser("foo@localhost", "pwd");
        for (int i = 0; i < 6; i++) {
            host.createMailbox(user, "Seed" + i + ".Leaf");
            host.subscribe(user, "Seed" + i + ".Leaf");
        }

        List<Throwable> failures = ConcurrencyTestSupport.runConcurrentlyCollectingFailures(
            () -> {
                for (int i = 0; i < 20; i++) {
                    String name = "Temp" + i;
                    host.createMailbox(user, name + ".Sub");
                    host.subscribe(user, name + ".Sub");
                    host.renameMailbox(user, name + ".Sub", name + ".Moved");
                    host.deleteMailbox(user, name + ".Moved");
                    host.deleteMailbox(user, name);
                    host.unsubscribe(user, name + ".Sub");
                }
            },
            () -> {
                for (int i = 0; i < 40; i++) {
                    assertThat(host.listMailboxes(user, "*")).isNotEmpty();
                    assertThat(host.listMailboxes(user, "%")).isNotEmpty();
                }
            },
            () -> {
                for (int i = 0; i < 40; i++) {
                    assertThat(host.listSubscribedMailboxes(user, "*")).isNotEmpty();
                    assertThat(host.listSubscribedMailboxes(user, "%")).isNotEmpty();
                }
            }
        );

        assertThat(failures).isEmpty();
    }

    @Test
    public void jakartaMailListAndListSubscribedRoundTrip() throws Exception {
        greenMail.setUser("foo@localhost", "pwd");

        try (IMAPStore store = greenMail.getImap().createStore()) {
            store.connect("foo@localhost", "pwd");

            Folder defaultFolder = store.getDefaultFolder();
            assertThat(defaultFolder.getSeparator()).isEqualTo('.');

            IMAPFolder nested = (IMAPFolder) store.getFolder("Projects").getFolder("2026");
            assertThat(nested.create(Folder.HOLDS_MESSAGES)).isTrue();
            nested.setSubscribed(true);

            IMAPFolder utf7 = (IMAPFolder) store.getFolder("Entwürfe");
            assertThat(utf7.create(Folder.HOLDS_MESSAGES)).isTrue();
            utf7.setSubscribed(true);

            // list("%") returns top-level folders, with Projects marked HOLDS_FOLDERS (non-selectable)
            Folder[] topLevel = defaultFolder.list("%");
            assertThat(topLevel)
                .extracting(Folder::getFullName)
                .containsExactlyInAnyOrder("INBOX", "Projects", "Entwürfe");
            Folder projects = store.getFolder("Projects");
            assertThat(projects.getType() & Folder.HOLDS_MESSAGES).isZero();
            assertThat(projects.list("%"))
                .extracting(Folder::getFullName)
                .containsExactly("Projects.2026");

            // listSubscribed("%") returns non-selectable Projects ancestor and subscribed Entwürfe
            Folder[] subTop = defaultFolder.listSubscribed("%");
            assertThat(subTop)
                .extracting(Folder::getFullName)
                .containsExactlyInAnyOrder("Projects", "Entwürfe");

            // listSubscribed("*") returns only directly subscribed mailboxes
            Folder[] subAll = defaultFolder.listSubscribed("*");
            assertThat(subAll)
                .extracting(Folder::getFullName)
                .containsExactlyInAnyOrder("Projects.2026", "Entwürfe");
        }
    }

    @Test
    public void listAndStatusEscapeQuoteInMailboxName() throws Exception {
        greenMail.setUser("foo@localhost", "pwd");
        try (ImapTestClient client = ImapTestClient.connect(greenMail.getImap())) {
            client.readGreeting();
            assertThat(client.lastLine("a1", "LOGIN foo@localhost pwd")).startsWith("a1 OK");
            // Mailbox name containing a double quote: ab"cd
            assertThat(client.lastLine("a2", "CREATE \"ab\\\"cd\"")).startsWith("a2 OK");
            List<String> listLines = client.command("a3", "LIST \"\" \"*\"");
            List<String> statusLines = client.command("a4", "STATUS \"ab\\\"cd\" (MESSAGES)");

            String listLine = listLines.stream().filter(l -> l.contains("cd")).findFirst().orElseThrow();
            String statusLine = statusLines.stream().filter(l -> l.contains("cd")).findFirst().orElseThrow();
            assertThat(listLine).contains("\"ab\\\"cd\"");
            assertThat(statusLine).contains("\"ab\\\"cd\"");
        }
    }

    private static final class BackslashDelimiterHost extends ImapHostManagerImpl {
        private final MailFolder singleFolder;

        BackslashDelimiterHost(String fullName) {
            super(new InMemoryStore());
            this.singleFolder = (MailFolder) Proxy.newProxyInstance(
                MailFolder.class.getClassLoader(),
                new Class<?>[]{MailFolder.class},
                (proxy, method, args) -> {
                    switch (method.getName()) {
                        case "getFullName":
                        case "getName":
                            return fullName;
                        case "isSelectable":
                            return true;
                        default:
                            throw new UnsupportedOperationException(method.getName());
                    }
                });
        }

        @Override
        public char getHierarchyDelimiter() {
            return '\\';
        }

        @Override
        public Collection<MailFolder> listMailboxes(GreenMailUser user, String mailboxPattern) {
            return Collections.singletonList(singleFolder);
        }
    }
}
