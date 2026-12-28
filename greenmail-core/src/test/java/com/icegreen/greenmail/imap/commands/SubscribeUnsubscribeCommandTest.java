package com.icegreen.greenmail.imap.commands;

import com.icegreen.greenmail.imap.ImapConstants;
import com.icegreen.greenmail.imap.ImapHostManager;
import com.icegreen.greenmail.imap.ImapRequestLineReader;
import com.icegreen.greenmail.imap.ImapResponse;
import com.icegreen.greenmail.imap.ImapSessionImpl;
import com.icegreen.greenmail.imap.ImapSessionState;
import com.icegreen.greenmail.junit.GreenMailRule;
import com.icegreen.greenmail.store.MailFolder;
import com.icegreen.greenmail.test.ImapTestClient;
import com.icegreen.greenmail.user.GreenMailUser;
import com.icegreen.greenmail.user.UserManager;
import com.icegreen.greenmail.util.GreenMailUtil;
import com.icegreen.greenmail.util.ServerSetupTest;
import jakarta.mail.Folder;
import org.eclipse.angus.mail.imap.IMAPFolder;
import org.eclipse.angus.mail.imap.IMAPStore;
import org.junit.Rule;
import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Collection;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Protocol, state, wire-parsing, lifecycle, concurrency, and Jakarta Mail tests for
 * {@code SUBSCRIBE} (RFC 3501 §6.3.6) and {@code UNSUBSCRIBE} (RFC 3501 §6.3.7).
 */
public class SubscribeUnsubscribeCommandTest {
    private static final String CRLF = "\r\n";

    @Rule
    public final GreenMailRule greenMail = new GreenMailRule(ServerSetupTest.SMTP_IMAP);

    @Test
    public void stateEnforcementCaseInsensitivityAndUidRejection() throws Exception {
        greenMail.setUser("foo@localhost", "pwd");

        // Direct validForState contract checks
        ImapCommandFactory factory = new ImapCommandFactory();
        for (String name : new String[]{"SUBSCRIBE", "UNSUBSCRIBE"}) {
            ImapCommand cmd = factory.getCommand(name);
            assertThat(cmd).as(name).isNotNull();
            assertThat(cmd.validForState(ImapSessionState.NON_AUTHENTICATED)).as(name + " NON_AUTH").isFalse();
            assertThat(cmd.validForState(ImapSessionState.AUTHENTICATED)).as(name + " AUTH").isTrue();
            assertThat(cmd.validForState(ImapSessionState.SELECTED)).as(name + " SELECTED").isTrue();
            assertThat(cmd.validForState(ImapSessionState.LOGOUT)).as(name + " LOGOUT").isFalse();
            assertThat(cmd.validForState(null)).as(name + " null").isFalse();
        }

        try (ImapTestClient client = ImapTestClient.connect(greenMail.getImap())) {
            client.readGreeting();

            // Rejected in NON_AUTHENTICATED state with tagged BAD
            assertThat(client.command("n1", "SUBSCRIBE INBOX"))
                .containsExactly("n1 BAD Command SUBSCRIBE not valid in this state");
            assertThat(client.command("n2", "UNSUBSCRIBE INBOX"))
                .containsExactly("n2 BAD Command UNSUBSCRIBE not valid in this state");

            assertThat(client.lastLine("l0", "LOGIN foo@localhost pwd")).startsWith("l0 OK ");

            // Case-insensitive dispatch in AUTHENTICATED state
            assertThat(client.command("a1", "sUbScRiBe INBOX")).containsExactly("a1 OK SUBSCRIBE completed.");
            assertThat(client.command("a2", "uNsUbScRiBe INBOX")).containsExactly("a2 OK UNSUBSCRIBE completed.");

            // Valid in SELECT (READ-WRITE) and EXAMINE (READ-ONLY); UID prefix rejected with tagged BAD
            for (String selectCmd : new String[]{"SELECT INBOX", "EXAMINE INBOX"}) {
                assertThat(client.lastLine("s1", selectCmd)).startsWith("s1 OK ");

                assertThat(client.lastLine("u1", "UID SUBSCRIBE INBOX")).startsWith("u1 BAD ");
                assertThat(client.lastLine("u2", "UID UNSUBSCRIBE INBOX")).startsWith("u2 BAD ");

                assertThat(client.command("c1", "sUbScRiBe INBOX")).containsExactly("c1 OK SUBSCRIBE completed.");
                assertThat(client.command("c2", "uNsUbScRiBe INBOX")).containsExactly("c2 OK UNSUBSCRIBE completed.");
            }
        }
    }

    @Test
    public void inboxNormalizationAstringFormsAndIdempotency() throws Exception {
        GreenMailUser user = greenMail.setUser("foo@localhost", "pwd");
        String userNs = ImapConstants.USER_NAMESPACE + "." + user.getQualifiedMailboxName();

        try (ImapTestClient client = ImapTestClient.connect(greenMail.getImap())) {
            client.readGreeting();
            assertThat(client.lastLine("l0", "LOGIN foo@localhost pwd")).startsWith("l0 OK ");

            // 1) All case/astring/qualified variants of INBOX deduplicate to a single canonical INBOX subscription
            assertThat(client.command("i1", "SUBSCRIBE inbox")).containsExactly("i1 OK SUBSCRIBE completed.");
            assertThat(client.command("i2", "SUBSCRIBE \"iNbOx\"")).containsExactly("i2 OK SUBSCRIBE completed.");
            client.sendLine("i3 SUBSCRIBE {5}");
            assertThat(client.readLine()).isEqualTo("+ OK");
            client.sendLine("InBoX");
            assertThat(client.readUntilTag("i3")).containsExactly("i3 OK SUBSCRIBE completed.");
            client.sendRaw("i4 SUBSCRIBE {5+}" + CRLF + "INBOX" + CRLF);
            assertThat(client.readUntilTag("i4")).containsExactly("i4 OK SUBSCRIBE completed.");
            assertThat(client.command("i5", "SUBSCRIBE \"" + userNs + ".inbox\""))
                .containsExactly("i5 OK SUBSCRIBE completed.");

            assertThat(client.command("l1", "LSUB \"\" \"*\"")).containsExactly(
                "* LSUB () \".\" \"INBOX\"",
                "l1 OK LSUB completed."
            );

            // Unsubscribing via a case-different qualified name removes INBOX
            assertThat(client.command("i6", "UNSUBSCRIBE \"" + userNs.toUpperCase() + ".iNbOx\""))
                .containsExactly("i6 OK UNSUBSCRIBE completed.");
            assertThat(client.command("l2", "LSUB \"\" \"*\"")).containsExactly("l2 OK LSUB completed.");

            // 2) INBOX inferior preserves canonical creation casing on SUBSCRIBE and matches case-insensitively on UNSUBSCRIBE
            assertThat(client.command("c1", "CREATE INBOX.Alerts")).containsExactly("c1 OK CREATE completed.");
            assertThat(client.command("s1", "SUBSCRIBE \"inbox.alerts\"")).containsExactly("s1 OK SUBSCRIBE completed.");
            assertThat(client.command("s2", "SUBSCRIBE \"INBOX.ALERTS\"")).containsExactly("s2 OK SUBSCRIBE completed.");
            assertThat(client.command("l3", "LSUB \"\" \"*\"")).containsExactly(
                "* LSUB () \".\" \"INBOX.Alerts\"",
                "l3 OK LSUB completed."
            );
            assertThat(client.command("u1", "UNSUBSCRIBE \"InBoX.aLeRtS\""))
                .containsExactly("u1 OK UNSUBSCRIBE completed.");

            // 3) All astring forms: ASTRING-CHAR ']', quoted escapes, synchronizing literal, LITERAL+, modified UTF-7
            assertThat(client.command("c2", "CREATE [Gmail]")).containsExactly("c2 OK CREATE completed.");
            assertThat(client.command("c3", "CREATE \"My \\\"Quoted\\\" Box\""))
                .containsExactly("c3 OK CREATE completed.");
            assertThat(client.command("c4", "CREATE SyncLit")).containsExactly("c4 OK CREATE completed.");
            assertThat(client.command("c5", "CREATE PlusLit")).containsExactly("c5 OK CREATE completed.");
            assertThat(client.command("c6", "CREATE \"Entw&APw-rfe\"")).containsExactly("c6 OK CREATE completed.");

            assertThat(client.command("a1", "SUBSCRIBE [Gmail]")).containsExactly("a1 OK SUBSCRIBE completed.");
            assertThat(client.command("a2", "SUBSCRIBE \"My \\\"Quoted\\\" Box\""))
                .containsExactly("a2 OK SUBSCRIBE completed.");
            client.sendLine("a3 SUBSCRIBE {7}");
            assertThat(client.readLine()).isEqualTo("+ OK");
            client.sendLine("SyncLit");
            assertThat(client.readUntilTag("a3")).containsExactly("a3 OK SUBSCRIBE completed.");
            client.sendRaw("a4 SUBSCRIBE {7+}" + CRLF + "PlusLit" + CRLF);
            assertThat(client.readUntilTag("a4")).containsExactly("a4 OK SUBSCRIBE completed.");
            assertThat(client.command("a5", "SUBSCRIBE \"Entw&APw-rfe\"")).containsExactly("a5 OK SUBSCRIBE completed.");

            assertThat(client.command("l4", "LSUB \"\" \"*\"")).containsExactly(
                "* LSUB () \".\" \"[Gmail]\"",
                "* LSUB () \".\" \"My \\\"Quoted\\\" Box\"",
                "* LSUB () \".\" \"SyncLit\"",
                "* LSUB () \".\" \"PlusLit\"",
                "* LSUB () \".\" \"Entw&APw-rfe\"",
                "l4 OK LSUB completed."
            );

            // Unsubscribe all 5 via matching astring forms
            assertThat(client.command("ua1", "UNSUBSCRIBE [Gmail]")).containsExactly("ua1 OK UNSUBSCRIBE completed.");
            assertThat(client.command("ua2", "UNSUBSCRIBE \"My \\\"Quoted\\\" Box\""))
                .containsExactly("ua2 OK UNSUBSCRIBE completed.");
            client.sendLine("ua3 UNSUBSCRIBE {7}");
            assertThat(client.readLine()).isEqualTo("+ OK");
            client.sendLine("SyncLit");
            assertThat(client.readUntilTag("ua3")).containsExactly("ua3 OK UNSUBSCRIBE completed.");
            client.sendRaw("ua4 UNSUBSCRIBE {7+}" + CRLF + "PlusLit" + CRLF);
            assertThat(client.readUntilTag("ua4")).containsExactly("ua4 OK UNSUBSCRIBE completed.");
            assertThat(client.command("ua5", "UNSUBSCRIBE \"Entw&APw-rfe\""))
                .containsExactly("ua5 OK UNSUBSCRIBE completed.");

            assertThat(client.command("l5", "LSUB \"\" \"*\"")).containsExactly("l5 OK LSUB completed.");
        }
    }

    @Test
    public void lifecycleNoselectExistingUnsubscribedAndDeletedSubscriptions() throws Exception {
        greenMail.setUser("foo@localhost", "pwd");

        try (ImapTestClient client = ImapTestClient.connect(greenMail.getImap())) {
            client.readGreeting();
            assertThat(client.lastLine("l0", "LOGIN foo@localhost pwd")).startsWith("l0 OK ");

            // 1) Subscribing to a non-existent mailbox returns NO
            assertThat(client.lastLine("s0", "SUBSCRIBE NoSuchBox")).startsWith("s0 NO ");

            // 2) UNSUBSCRIBE on an existing, unsubscribed mailbox is idempotent (OK)
            assertThat(client.command("u0", "UNSUBSCRIBE INBOX")).containsExactly("u0 OK UNSUBSCRIBE completed.");

            // 3) UNSUBSCRIBE on a non-existent, unsubscribed mailbox returns NO
            assertThat(client.lastLine("u1", "UNSUBSCRIBE NoSuchBox")).startsWith("u1 NO ");

            // 4) Subscribing to an existing \Noselect intermediate hierarchy folder works and upgrades cleanly
            assertThat(client.command("c1", "CREATE Parent.Child")).containsExactly("c1 OK CREATE completed.");
            assertThat(client.command("s1", "SUBSCRIBE Parent")).containsExactly("s1 OK SUBSCRIBE completed.");
            assertThat(client.command("l1", "LSUB \"\" \"*\"")).containsExactly(
                "* LSUB (\\Noselect) \".\" \"Parent\"",
                "l1 OK LSUB completed."
            );
            assertThat(client.command("c2", "CREATE Parent")).containsExactly("c2 OK CREATE completed.");
            assertThat(client.command("l2", "LSUB \"\" \"*\"")).containsExactly(
                "* LSUB () \".\" \"Parent\"",
                "l2 OK LSUB completed."
            );
            assertThat(client.command("u2", "UNSUBSCRIBE Parent")).containsExactly("u2 OK UNSUBSCRIBE completed.");

            // 5) Failed SUBSCRIBE on a deleted-but-subscribed mailbox returns NO without removing the subscription
            assertThat(client.command("s2", "SUBSCRIBE Parent.Child")).containsExactly("s2 OK SUBSCRIBE completed.");
            assertThat(client.command("d1", "DELETE Parent.Child")).containsExactly("d1 OK DELETE completed.");
            assertThat(client.command("d2", "DELETE Parent")).containsExactly("d2 OK DELETE completed.");

            assertThat(client.lastLine("s3", "SUBSCRIBE Parent.Child")).startsWith("s3 NO ");
            assertThat(client.command("l3", "LSUB \"\" \"*\"")).containsExactly(
                "* LSUB (\\Noselect) \".\" \"Parent.Child\"",
                "l3 OK LSUB completed."
            );

            // Unsubscribing the unsubscribed deleted ancestor placeholder returns NO; unsubscribing the child succeeds
            assertThat(client.lastLine("u3", "UNSUBSCRIBE Parent")).startsWith("u3 NO ");
            assertThat(client.command("u4", "UNSUBSCRIBE Parent.Child"))
                .containsExactly("u4 OK UNSUBSCRIBE completed.");
            assertThat(client.lastLine("u5", "UNSUBSCRIBE Parent.Child")).startsWith("u5 NO ");

            // 6) RENAME retains old subscription as \Noselect and allows UNSUBSCRIBE on the old name
            assertThat(client.command("c3", "CREATE Archive")).containsExactly("c3 OK CREATE completed.");
            assertThat(client.command("s4", "SUBSCRIBE Archive")).containsExactly("s4 OK SUBSCRIBE completed.");
            assertThat(client.command("r1", "RENAME Archive Archive2")).containsExactly("r1 OK RENAME completed.");
            assertThat(client.command("l4", "LSUB \"\" \"*\"")).containsExactly(
                "* LSUB (\\Noselect) \".\" \"Archive\"",
                "l4 OK LSUB completed."
            );
            assertThat(client.command("u6", "UNSUBSCRIBE Archive")).containsExactly("u6 OK UNSUBSCRIBE completed.");
        }
    }

    @Test
    public void invalidNamesNamespaceIsolationAndLineInjectionProtection() throws Exception {
        GreenMailUser foo = greenMail.setUser("foo@localhost", "pwd");
        GreenMailUser bar = greenMail.setUser("bar@localhost", "pwd");
        String fooNs = ImapConstants.USER_NAMESPACE + "." + foo.getQualifiedMailboxName();
        String barNs = ImapConstants.USER_NAMESPACE + "." + bar.getQualifiedMailboxName();

        try (ImapTestClient client = ImapTestClient.connect(greenMail.getImap())) {
            client.readGreeting();
            assertThat(client.lastLine("l0", "LOGIN foo@localhost pwd")).startsWith("l0 OK ");

            // Invalid/empty/delimiter/NUL/namespace/cross-user names rejected with single-line NO
            String[] invalidArgs = {
                "\"\"",
                "\".\"",
                "\"..\"",
                "\"INBOX.\"",
                "\".INBOX\"",
                "\"A..B\"",
                "\"a&AAA-b\"",
                "\"#mail\"",
                "\"" + fooNs + "\"",
                "\"" + barNs + ".INBOX\"",
                "\"#other." + foo.getQualifiedMailboxName() + ".INBOX\"",
                "\"*\"",
                "\"%\""
            };
            int n = 1;
            for (String arg : invalidArgs) {
                String sTag = "s" + n;
                List<String> sLines = client.command(sTag, "SUBSCRIBE " + arg);
                assertThat(sLines).as("SUBSCRIBE " + arg).hasSize(1);
                assertThat(sLines.get(0)).as("SUBSCRIBE " + arg).startsWith(sTag + " NO ");

                String uTag = "u" + n;
                List<String> uLines = client.command(uTag, "UNSUBSCRIBE " + arg);
                assertThat(uLines).as("UNSUBSCRIBE " + arg).hasSize(1);
                assertThat(uLines.get(0)).as("UNSUBSCRIBE " + arg).startsWith(uTag + " NO ");
                n++;
            }

            // Empty literal and NUL literal rejected with single-line NO
            client.sendRaw("el1 SUBSCRIBE {0+}" + CRLF + CRLF);
            assertThat(client.readUntilTag("el1")).hasSize(1).first().asString().startsWith("el1 NO ");
            client.sendRaw("el2 UNSUBSCRIBE {0+}" + CRLF + CRLF);
            assertThat(client.readUntilTag("el2")).hasSize(1).first().asString().startsWith("el2 NO ");

            client.sendRaw("nl1 SUBSCRIBE {5+}" + CRLF + "a\0b\0c" + CRLF);
            assertThat(client.readUntilTag("nl1")).hasSize(1).first().asString().startsWith("nl1 NO ");
            client.sendRaw("nl2 UNSUBSCRIBE {5+}" + CRLF + "a\0b\0c" + CRLF);
            assertThat(client.readUntilTag("nl2")).hasSize(1).first().asString().startsWith("nl2 NO ");

            // CR/LF inside missing literal mailbox name must NOT inject extra response lines
            String injected = "missing" + CRLF + "x1 OK injected";
            int len = injected.length();
            client.sendRaw("inj1 SUBSCRIBE {" + len + "+}" + CRLF + injected + CRLF);
            List<String> injSub = client.readUntilTag("inj1");
            assertThat(injSub).hasSize(1);
            assertThat(injSub.get(0)).startsWith("inj1 NO ");

            client.sendRaw("inj2 UNSUBSCRIBE {" + len + "+}" + CRLF + injected + CRLF);
            List<String> injUnsub = client.readUntilTag("inj2");
            assertThat(injUnsub).hasSize(1);
            assertThat(injUnsub.get(0)).startsWith("inj2 NO ");
        }
    }

    @Test
    public void malformedSyntaxReturnsBadAndKeepsSessionSynchronized() throws Exception {
        greenMail.setUser("foo@localhost", "pwd");

        try (ImapTestClient client = ImapTestClient.connect(greenMail.getImap())) {
            client.readGreeting();
            assertThat(client.lastLine("l0", "LOGIN foo@localhost pwd")).startsWith("l0 OK ");

            String[] malformed = {
                "SUBSCRIBE",
                "SUBSCRIBE INBOX extra",
                "SUBSCRIBE INBOX ",
                "SUBSCRIBE INBOX\t",
                "SUBSCRIBE INBOX\rfoo",
                "SUBSCRIBE Foo*",
                "SUBSCRIBE Foo%",
                "SUBSCRIBE {abc}",
                "UNSUBSCRIBE",
                "UNSUBSCRIBE INBOX extra",
                "UNSUBSCRIBE INBOX ",
                "UNSUBSCRIBE INBOX\t",
                "UNSUBSCRIBE INBOX\rfoo",
                "UNSUBSCRIBE Foo*",
                "UNSUBSCRIBE Foo%",
                "UNSUBSCRIBE {abc}"
            };

            int n = 1;
            for (String cmd : malformed) {
                String tag = "b" + n++;
                String expectedName = cmd.startsWith("SUBSCRIBE") ? "SUBSCRIBE" : "UNSUBSCRIBE";
                List<String> lines = client.command(tag, cmd);
                assertThat(lines).as(cmd).hasSize(1);
                assertThat(lines.get(0)).as(cmd)
                    .startsWith(tag + " BAD ")
                    .contains("<tag> " + expectedName + " <mailbox>");
            }

            // TAB between command name and argument fails framing with tagged BAD
            for (String cmd : new String[]{"SUBSCRIBE\tINBOX", "UNSUBSCRIBE\tINBOX"}) {
                String tag = "b" + n++;
                List<String> lines = client.command(tag, cmd);
                assertThat(lines).as(cmd).hasSize(1);
                assertThat(lines.get(0)).as(cmd).startsWith(tag + " BAD ");
            }

            // Session remains cleanly synchronized after malformed inputs
            assertThat(client.command("ok1", "SUBSCRIBE INBOX")).containsExactly("ok1 OK SUBSCRIBE completed.");
            assertThat(client.command("ok2", "UNSUBSCRIBE INBOX")).containsExactly("ok2 OK UNSUBSCRIBE completed.");
        }
    }

    @Test
    public void unsolicitedResponsesDeliveredInSelectAndExamineStates() throws Exception {
        greenMail.setUser("foo@localhost", "pwd");

        try (ImapTestClient client1 = ImapTestClient.connect(greenMail.getImap());
             ImapTestClient client2 = ImapTestClient.connect(greenMail.getImap())) {
            client1.readGreeting();
            client2.readGreeting();
            assertThat(client1.lastLine("l0", "LOGIN foo@localhost pwd")).startsWith("l0 OK ");
            assertThat(client2.lastLine("l0", "LOGIN foo@localhost pwd")).startsWith("l0 OK ");

            // 1) In EXAMINE (READ-ONLY): EXISTS/RECENT are delivered WITHOUT clearing \Recent
            assertThat(client1.lastLine("e1", "EXAMINE INBOX")).startsWith("e1 OK [READ-ONLY]");

            GreenMailUtil.sendTextEmail("foo@localhost", "from@localhost", "arr1", "body1",
                greenMail.getSmtp().getServerSetup());
            assertThat(client1.command("sub1", "SUBSCRIBE INBOX")).containsExactly(
                "* 1 EXISTS",
                "* 1 RECENT",
                "sub1 OK SUBSCRIBE completed."
            );

            GreenMailUtil.sendTextEmail("foo@localhost", "from@localhost", "arr2", "body2",
                greenMail.getSmtp().getServerSetup());
            assertThat(client1.command("unsub1", "UNSUBSCRIBE INBOX")).containsExactly(
                "* 2 EXISTS",
                "* 2 RECENT",
                "unsub1 OK UNSUBSCRIBE completed."
            );

            // 2) Second session SELECTs INBOX, still sees both \Recent messages, and expunges message 1
            List<String> sel2 = client2.command("sel2", "SELECT INBOX");
            assertThat(sel2).contains("* 2 EXISTS", "* 2 RECENT");
            assertThat(sel2.get(sel2.size() - 1)).startsWith("sel2 OK [READ-WRITE]");

            assertThat(client2.lastLine("st2", "STORE 1 +FLAGS (\\Deleted)")).startsWith("st2 OK ");
            assertThat(client2.lastLine("ex2", "EXPUNGE")).startsWith("ex2 OK ");

            // Session 1 receives the unsolicited flag update and EXPUNGE on SUBSCRIBE
            assertThat(client1.command("sub2", "SUBSCRIBE INBOX")).containsExactly(
                "* 1 FETCH (FLAGS (\\Deleted))",
                "* 1 EXPUNGE",
                "sub2 OK SUBSCRIBE completed."
            );
        }
    }

    @Test
    public void nullHostAndNullUserReturnTaggedNoWithoutNullPointerException() {
        UserManager userManager = greenMail.getManagers().getUserManager();
        GreenMailUser user = greenMail.setUser("foo@localhost", "pwd");
        ImapCommandFactory factory = new ImapCommandFactory();

        // 1) Null host
        ImapSessionImpl nullHostSession = new ImapSessionImpl(null, userManager, null, "127.0.0.1");
        nullHostSession.setAuthenticated(user);

        for (String name : new String[]{"SUBSCRIBE", "UNSUBSCRIBE"}) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            ImapResponse response = new ImapResponse(out);
            response.setTag("t1");
            ImapRequestLineReader request = new ImapRequestLineReader(
                new ByteArrayInputStream((" INBOX" + CRLF).getBytes(StandardCharsets.US_ASCII)), out);

            factory.getCommand(name).process(request, response, nullHostSession);

            assertThat(out.toString(StandardCharsets.US_ASCII))
                .as("null host " + name)
                .startsWith("t1 NO " + name + " failed. Mail store unavailable");
        }

        // 2) Null user (e.g. raced with session logout/reset)
        ImapSessionImpl nullUserSession = new ImapSessionImpl(
            greenMail.getManagers().getImapHostManager(), userManager, null, "127.0.0.1");
        nullUserSession.setAuthenticated(null);

        for (String name : new String[]{"SUBSCRIBE", "UNSUBSCRIBE"}) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            ImapResponse response = new ImapResponse(out);
            response.setTag("t2");
            ImapRequestLineReader request = new ImapRequestLineReader(
                new ByteArrayInputStream((" INBOX" + CRLF).getBytes(StandardCharsets.US_ASCII)), out);

            factory.getCommand(name).process(request, response, nullUserSession);

            assertThat(out.toString(StandardCharsets.US_ASCII))
                .as("null user " + name)
                .startsWith("t2 NO " + name + " failed.");
        }
    }

    @Test
    public void concurrentSubscribeUnsubscribeAndAccountDeletionCleanup() throws Exception {
        ImapHostManager host = greenMail.getManagers().getImapHostManager();
        GreenMailUser user = greenMail.setUser("foo@localhost", "pwd");
        int mailboxCount = 12;
        for (int i = 0; i < mailboxCount; i++) {
            host.createMailbox(user, "Box" + i);
        }

        int threads = 8;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        List<Throwable> errors = new CopyOnWriteArrayList<>();

        try {
            for (int t = 0; t < threads; t++) {
                final int worker = t;
                pool.submit(() -> {
                    try {
                        start.await();
                        for (int round = 0; round < 30; round++) {
                            String name = "Box" + ((worker + round) % mailboxCount);
                            host.subscribe(user, name);
                            Collection<MailFolder> listed = host.listSubscribedMailboxes(user, "*");
                            assertThat(listed).isNotNull();
                            if ((round & 1) == 0) {
                                host.unsubscribe(user, name);
                            }
                        }
                    } catch (Throwable ex) {
                        errors.add(ex);
                    }
                });
            }
            start.countDown();
            pool.shutdown();
            assertThat(pool.awaitTermination(15, TimeUnit.SECONDS)).isTrue();
        } finally {
            pool.shutdownNow();
        }

        assertThat(errors).isEmpty();

        // No duplicate entries in LSUB after concurrent mutations
        for (int i = 0; i < mailboxCount; i++) {
            host.subscribe(user, "Box" + i);
            host.subscribe(user, "box" + i);
        }
        Collection<MailFolder> finalSubs = host.listSubscribedMailboxes(user, "*");
        assertThat(finalSubs).hasSize(mailboxCount);

        // Deleting and recreating the account clears old subscriptions
        greenMail.getManagers().getUserManager().deleteUser(user);
        GreenMailUser recreated = greenMail.setUser("foo@localhost", "pwd");
        assertThat(host.listSubscribedMailboxes(recreated, "*")).isEmpty();
    }

    @Test
    public void jakartaMailFolderSubscriptionRoundTrip() throws Exception {
        greenMail.setUser("foo@localhost", "pwd");

        try (IMAPStore store = greenMail.getImap().createStore()) {
            store.connect("foo@localhost", "pwd");

            IMAPFolder inbox = (IMAPFolder) store.getFolder("INBOX");
            assertThat(inbox.isSubscribed()).isFalse();
            inbox.setSubscribed(true);
            assertThat(inbox.isSubscribed()).isTrue();

            IMAPFolder utf7 = (IMAPFolder) store.getFolder("Entwürfe");
            assertThat(utf7.create(Folder.HOLDS_MESSAGES)).isTrue();
            utf7.setSubscribed(true);
            assertThat(utf7.isSubscribed()).isTrue();

            IMAPFolder nested = (IMAPFolder) store.getFolder("Projects").getFolder("Q4");
            assertThat(nested.create(Folder.HOLDS_MESSAGES)).isTrue();
            nested.setSubscribed(true);
            assertThat(nested.isSubscribed()).isTrue();

            Folder[] subscribed = store.getDefaultFolder().listSubscribed("*");
            assertThat(subscribed)
                .extracting(Folder::getFullName)
                .containsExactly("INBOX", "Entwürfe", "Projects.Q4");

            // Unsubscribe all and verify via Jakarta Mail
            inbox.setSubscribed(false);
            utf7.setSubscribed(false);
            nested.setSubscribed(false);
            assertThat(inbox.isSubscribed()).isFalse();
            assertThat(utf7.isSubscribed()).isFalse();
            assertThat(nested.isSubscribed()).isFalse();
            assertThat(store.getDefaultFolder().listSubscribed("*")).isEmpty();
        }
    }
}
