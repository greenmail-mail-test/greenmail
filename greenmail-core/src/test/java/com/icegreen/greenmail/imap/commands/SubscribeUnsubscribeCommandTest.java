package com.icegreen.greenmail.imap.commands;

import com.icegreen.greenmail.imap.ImapConstants;
import com.icegreen.greenmail.imap.ImapHostManager;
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

        String host = greenMail.getImap().getBindTo();
        int port = greenMail.getImap().getPort();
        try (Socket socket = new Socket(host, port);
             OutputStream out = socket.getOutputStream();
             BufferedReader in = reader(socket)) {
            socket.setSoTimeout(5000);
            in.readLine();

            // Rejected in NON_AUTHENTICATED state with tagged BAD
            send(out, "n1 SUBSCRIBE INBOX" + CRLF);
            assertThat(readUntilTag(in, "n1")).containsExactly("n1 BAD Command SUBSCRIBE not valid in this state");
            send(out, "n2 UNSUBSCRIBE INBOX" + CRLF);
            assertThat(readUntilTag(in, "n2")).containsExactly("n2 BAD Command UNSUBSCRIBE not valid in this state");

            login(out, in, "foo@localhost", "pwd");

            // Case-insensitive dispatch in AUTHENTICATED state
            send(out, "a1 sUbScRiBe INBOX" + CRLF);
            assertThat(readUntilTag(in, "a1")).containsExactly("a1 OK SUBSCRIBE completed.");
            send(out, "a2 uNsUbScRiBe INBOX" + CRLF);
            assertThat(readUntilTag(in, "a2")).containsExactly("a2 OK UNSUBSCRIBE completed.");

            // Valid in SELECT (READ-WRITE) and EXAMINE (READ-ONLY); UID prefix rejected with tagged BAD
            for (String selectCmd : new String[]{"SELECT INBOX", "EXAMINE INBOX"}) {
                send(out, "s1 " + selectCmd + CRLF);
                assertThat(lastLine(readUntilTag(in, "s1"))).startsWith("s1 OK ");

                send(out, "u1 UID SUBSCRIBE INBOX" + CRLF);
                assertThat(lastLine(readUntilTag(in, "u1"))).startsWith("u1 BAD ");
                send(out, "u2 UID UNSUBSCRIBE INBOX" + CRLF);
                assertThat(lastLine(readUntilTag(in, "u2"))).startsWith("u2 BAD ");

                send(out, "c1 sUbScRiBe INBOX" + CRLF);
                assertThat(readUntilTag(in, "c1")).containsExactly("c1 OK SUBSCRIBE completed.");
                send(out, "c2 uNsUbScRiBe INBOX" + CRLF);
                assertThat(readUntilTag(in, "c2")).containsExactly("c2 OK UNSUBSCRIBE completed.");
            }
        }
    }

    @Test
    public void inboxNormalizationAstringFormsAndIdempotency() throws Exception {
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

            // 1) All case/astring/qualified variants of INBOX deduplicate to a single canonical INBOX subscription
            send(out, "i1 SUBSCRIBE inbox" + CRLF);
            assertThat(readUntilTag(in, "i1")).containsExactly("i1 OK SUBSCRIBE completed.");
            send(out, "i2 SUBSCRIBE \"iNbOx\"" + CRLF);
            assertThat(readUntilTag(in, "i2")).containsExactly("i2 OK SUBSCRIBE completed.");
            send(out, "i3 SUBSCRIBE {5}" + CRLF);
            assertThat(in.readLine()).isEqualTo("+ OK");
            send(out, "InBoX" + CRLF);
            assertThat(readUntilTag(in, "i3")).containsExactly("i3 OK SUBSCRIBE completed.");
            send(out, "i4 SUBSCRIBE {5+}" + CRLF + "INBOX" + CRLF);
            assertThat(readUntilTag(in, "i4")).containsExactly("i4 OK SUBSCRIBE completed.");
            send(out, "i5 SUBSCRIBE \"" + userNs + ".inbox\"" + CRLF);
            assertThat(readUntilTag(in, "i5")).containsExactly("i5 OK SUBSCRIBE completed.");

            send(out, "l1 LSUB \"\" \"*\"" + CRLF);
            assertThat(readUntilTag(in, "l1")).containsExactly(
                "* LSUB () \".\" \"INBOX\"",
                "l1 OK LSUB completed."
            );

            // Unsubscribing via a case-different qualified name removes INBOX
            send(out, "i6 UNSUBSCRIBE \"" + userNs.toUpperCase() + ".iNbOx\"" + CRLF);
            assertThat(readUntilTag(in, "i6")).containsExactly("i6 OK UNSUBSCRIBE completed.");
            send(out, "l2 LSUB \"\" \"*\"" + CRLF);
            assertThat(readUntilTag(in, "l2")).containsExactly("l2 OK LSUB completed.");

            // 2) INBOX inferior preserves canonical creation casing on SUBSCRIBE and matches case-insensitively on UNSUBSCRIBE
            send(out, "c1 CREATE INBOX.Alerts" + CRLF);
            assertThat(readUntilTag(in, "c1")).containsExactly("c1 OK CREATE completed.");
            send(out, "s1 SUBSCRIBE \"inbox.alerts\"" + CRLF);
            assertThat(readUntilTag(in, "s1")).containsExactly("s1 OK SUBSCRIBE completed.");
            send(out, "s2 SUBSCRIBE \"INBOX.ALERTS\"" + CRLF);
            assertThat(readUntilTag(in, "s2")).containsExactly("s2 OK SUBSCRIBE completed.");
            send(out, "l3 LSUB \"\" \"*\"" + CRLF);
            assertThat(readUntilTag(in, "l3")).containsExactly(
                "* LSUB () \".\" \"INBOX.Alerts\"",
                "l3 OK LSUB completed."
            );
            send(out, "u1 UNSUBSCRIBE \"InBoX.aLeRtS\"" + CRLF);
            assertThat(readUntilTag(in, "u1")).containsExactly("u1 OK UNSUBSCRIBE completed.");

            // 3) All astring forms: ASTRING-CHAR ']', quoted escapes, synchronizing literal, LITERAL+, modified UTF-7
            send(out, "c2 CREATE [Gmail]" + CRLF);
            assertThat(readUntilTag(in, "c2")).containsExactly("c2 OK CREATE completed.");
            send(out, "c3 CREATE \"My \\\"Quoted\\\" Box\"" + CRLF);
            assertThat(readUntilTag(in, "c3")).containsExactly("c3 OK CREATE completed.");
            send(out, "c4 CREATE SyncLit" + CRLF);
            assertThat(readUntilTag(in, "c4")).containsExactly("c4 OK CREATE completed.");
            send(out, "c5 CREATE PlusLit" + CRLF);
            assertThat(readUntilTag(in, "c5")).containsExactly("c5 OK CREATE completed.");
            send(out, "c6 CREATE \"Entw&APw-rfe\"" + CRLF);
            assertThat(readUntilTag(in, "c6")).containsExactly("c6 OK CREATE completed.");

            send(out, "a1 SUBSCRIBE [Gmail]" + CRLF);
            assertThat(readUntilTag(in, "a1")).containsExactly("a1 OK SUBSCRIBE completed.");
            send(out, "a2 SUBSCRIBE \"My \\\"Quoted\\\" Box\"" + CRLF);
            assertThat(readUntilTag(in, "a2")).containsExactly("a2 OK SUBSCRIBE completed.");
            send(out, "a3 SUBSCRIBE {7}" + CRLF);
            assertThat(in.readLine()).isEqualTo("+ OK");
            send(out, "SyncLit" + CRLF);
            assertThat(readUntilTag(in, "a3")).containsExactly("a3 OK SUBSCRIBE completed.");
            send(out, "a4 SUBSCRIBE {7+}" + CRLF + "PlusLit" + CRLF);
            assertThat(readUntilTag(in, "a4")).containsExactly("a4 OK SUBSCRIBE completed.");
            send(out, "a5 SUBSCRIBE \"Entw&APw-rfe\"" + CRLF);
            assertThat(readUntilTag(in, "a5")).containsExactly("a5 OK SUBSCRIBE completed.");

            send(out, "l4 LSUB \"\" \"*\"" + CRLF);
            assertThat(readUntilTag(in, "l4")).containsExactly(
                "* LSUB () \".\" \"[Gmail]\"",
                "* LSUB () \".\" \"My \\\"Quoted\\\" Box\"",
                "* LSUB () \".\" \"SyncLit\"",
                "* LSUB () \".\" \"PlusLit\"",
                "* LSUB () \".\" \"Entw&APw-rfe\"",
                "l4 OK LSUB completed."
            );

            // Unsubscribe all 5 via matching astring forms
            send(out, "ua1 UNSUBSCRIBE [Gmail]" + CRLF);
            assertThat(readUntilTag(in, "ua1")).containsExactly("ua1 OK UNSUBSCRIBE completed.");
            send(out, "ua2 UNSUBSCRIBE \"My \\\"Quoted\\\" Box\"" + CRLF);
            assertThat(readUntilTag(in, "ua2")).containsExactly("ua2 OK UNSUBSCRIBE completed.");
            send(out, "ua3 UNSUBSCRIBE {7}" + CRLF);
            assertThat(in.readLine()).isEqualTo("+ OK");
            send(out, "SyncLit" + CRLF);
            assertThat(readUntilTag(in, "ua3")).containsExactly("ua3 OK UNSUBSCRIBE completed.");
            send(out, "ua4 UNSUBSCRIBE {7+}" + CRLF + "PlusLit" + CRLF);
            assertThat(readUntilTag(in, "ua4")).containsExactly("ua4 OK UNSUBSCRIBE completed.");
            send(out, "ua5 UNSUBSCRIBE \"Entw&APw-rfe\"" + CRLF);
            assertThat(readUntilTag(in, "ua5")).containsExactly("ua5 OK UNSUBSCRIBE completed.");

            send(out, "l5 LSUB \"\" \"*\"" + CRLF);
            assertThat(readUntilTag(in, "l5")).containsExactly("l5 OK LSUB completed.");
        }
    }

    @Test
    public void lifecycleNoselectExistingUnsubscribedAndDeletedSubscriptions() throws Exception {
        greenMail.setUser("foo@localhost", "pwd");

        String host = greenMail.getImap().getBindTo();
        int port = greenMail.getImap().getPort();
        try (Socket socket = new Socket(host, port);
             OutputStream out = socket.getOutputStream();
             BufferedReader in = reader(socket)) {
            socket.setSoTimeout(5000);
            in.readLine();
            login(out, in, "foo@localhost", "pwd");

            // 1) Subscribing to a non-existent mailbox returns NO
            send(out, "s0 SUBSCRIBE NoSuchBox" + CRLF);
            assertThat(lastLine(readUntilTag(in, "s0"))).startsWith("s0 NO ");

            // 2) UNSUBSCRIBE on an existing, unsubscribed mailbox is idempotent (OK)
            send(out, "u0 UNSUBSCRIBE INBOX" + CRLF);
            assertThat(readUntilTag(in, "u0")).containsExactly("u0 OK UNSUBSCRIBE completed.");

            // 3) UNSUBSCRIBE on a non-existent, unsubscribed mailbox returns NO
            send(out, "u1 UNSUBSCRIBE NoSuchBox" + CRLF);
            assertThat(lastLine(readUntilTag(in, "u1"))).startsWith("u1 NO ");

            // 4) Subscribing to an existing \Noselect intermediate hierarchy folder works and upgrades cleanly
            send(out, "c1 CREATE Parent.Child" + CRLF);
            assertThat(readUntilTag(in, "c1")).containsExactly("c1 OK CREATE completed.");
            send(out, "s1 SUBSCRIBE Parent" + CRLF);
            assertThat(readUntilTag(in, "s1")).containsExactly("s1 OK SUBSCRIBE completed.");
            send(out, "l1 LSUB \"\" \"*\"" + CRLF);
            assertThat(readUntilTag(in, "l1")).containsExactly(
                "* LSUB (\\Noselect) \".\" \"Parent\"",
                "l1 OK LSUB completed."
            );
            send(out, "c2 CREATE Parent" + CRLF);
            assertThat(readUntilTag(in, "c2")).containsExactly("c2 OK CREATE completed.");
            send(out, "l2 LSUB \"\" \"*\"" + CRLF);
            assertThat(readUntilTag(in, "l2")).containsExactly(
                "* LSUB () \".\" \"Parent\"",
                "l2 OK LSUB completed."
            );
            send(out, "u2 UNSUBSCRIBE Parent" + CRLF);
            assertThat(readUntilTag(in, "u2")).containsExactly("u2 OK UNSUBSCRIBE completed.");

            // 5) Failed SUBSCRIBE on a deleted-but-subscribed mailbox returns NO without removing the subscription
            send(out, "s2 SUBSCRIBE Parent.Child" + CRLF);
            assertThat(readUntilTag(in, "s2")).containsExactly("s2 OK SUBSCRIBE completed.");
            send(out, "d1 DELETE Parent.Child" + CRLF);
            assertThat(readUntilTag(in, "d1")).containsExactly("d1 OK DELETE completed.");
            send(out, "d2 DELETE Parent" + CRLF);
            assertThat(readUntilTag(in, "d2")).containsExactly("d2 OK DELETE completed.");

            send(out, "s3 SUBSCRIBE Parent.Child" + CRLF);
            assertThat(lastLine(readUntilTag(in, "s3"))).startsWith("s3 NO ");
            send(out, "l3 LSUB \"\" \"*\"" + CRLF);
            assertThat(readUntilTag(in, "l3")).containsExactly(
                "* LSUB (\\Noselect) \".\" \"Parent.Child\"",
                "l3 OK LSUB completed."
            );

            // Unsubscribing the unsubscribed deleted ancestor placeholder returns NO; unsubscribing the child succeeds
            send(out, "u3 UNSUBSCRIBE Parent" + CRLF);
            assertThat(lastLine(readUntilTag(in, "u3"))).startsWith("u3 NO ");
            send(out, "u4 UNSUBSCRIBE Parent.Child" + CRLF);
            assertThat(readUntilTag(in, "u4")).containsExactly("u4 OK UNSUBSCRIBE completed.");
            send(out, "u5 UNSUBSCRIBE Parent.Child" + CRLF);
            assertThat(lastLine(readUntilTag(in, "u5"))).startsWith("u5 NO ");

            // 6) RENAME retains old subscription as \Noselect and allows UNSUBSCRIBE on the old name
            send(out, "c3 CREATE Archive" + CRLF);
            assertThat(readUntilTag(in, "c3")).containsExactly("c3 OK CREATE completed.");
            send(out, "s4 SUBSCRIBE Archive" + CRLF);
            assertThat(readUntilTag(in, "s4")).containsExactly("s4 OK SUBSCRIBE completed.");
            send(out, "r1 RENAME Archive Archive2" + CRLF);
            assertThat(readUntilTag(in, "r1")).containsExactly("r1 OK RENAME completed.");
            send(out, "l4 LSUB \"\" \"*\"" + CRLF);
            assertThat(readUntilTag(in, "l4")).containsExactly(
                "* LSUB (\\Noselect) \".\" \"Archive\"",
                "l4 OK LSUB completed."
            );
            send(out, "u6 UNSUBSCRIBE Archive" + CRLF);
            assertThat(readUntilTag(in, "u6")).containsExactly("u6 OK UNSUBSCRIBE completed.");
        }
    }

    @Test
    public void invalidNamesNamespaceIsolationAndLineInjectionProtection() throws Exception {
        GreenMailUser foo = greenMail.setUser("foo@localhost", "pwd");
        GreenMailUser bar = greenMail.setUser("bar@localhost", "pwd");
        String fooNs = ImapConstants.USER_NAMESPACE + "." + foo.getQualifiedMailboxName();
        String barNs = ImapConstants.USER_NAMESPACE + "." + bar.getQualifiedMailboxName();

        String host = greenMail.getImap().getBindTo();
        int port = greenMail.getImap().getPort();
        try (Socket socket = new Socket(host, port);
             OutputStream out = socket.getOutputStream();
             BufferedReader in = reader(socket)) {
            socket.setSoTimeout(5000);
            in.readLine();
            login(out, in, "foo@localhost", "pwd");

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
                send(out, sTag + " SUBSCRIBE " + arg + CRLF);
                List<String> sLines = readUntilTag(in, sTag);
                assertThat(sLines).as("SUBSCRIBE " + arg).hasSize(1);
                assertThat(sLines.get(0)).as("SUBSCRIBE " + arg).startsWith(sTag + " NO ");

                String uTag = "u" + n;
                send(out, uTag + " UNSUBSCRIBE " + arg + CRLF);
                List<String> uLines = readUntilTag(in, uTag);
                assertThat(uLines).as("UNSUBSCRIBE " + arg).hasSize(1);
                assertThat(uLines.get(0)).as("UNSUBSCRIBE " + arg).startsWith(uTag + " NO ");
                n++;
            }

            // Empty literal and NUL literal rejected with single-line NO
            send(out, "el1 SUBSCRIBE {0+}" + CRLF + CRLF);
            assertThat(readUntilTag(in, "el1")).hasSize(1).first().asString().startsWith("el1 NO ");
            send(out, "el2 UNSUBSCRIBE {0+}" + CRLF + CRLF);
            assertThat(readUntilTag(in, "el2")).hasSize(1).first().asString().startsWith("el2 NO ");

            send(out, "nl1 SUBSCRIBE {5+}" + CRLF + "a\0b\0c" + CRLF);
            assertThat(readUntilTag(in, "nl1")).hasSize(1).first().asString().startsWith("nl1 NO ");
            send(out, "nl2 UNSUBSCRIBE {5+}" + CRLF + "a\0b\0c" + CRLF);
            assertThat(readUntilTag(in, "nl2")).hasSize(1).first().asString().startsWith("nl2 NO ");

            // CR/LF inside missing literal mailbox name must NOT inject extra response lines
            String injected = "missing" + CRLF + "x1 OK injected";
            int len = injected.length();
            send(out, "inj1 SUBSCRIBE {" + len + "+}" + CRLF + injected + CRLF);
            List<String> injSub = readUntilTag(in, "inj1");
            assertThat(injSub).hasSize(1);
            assertThat(injSub.get(0)).startsWith("inj1 NO ");

            send(out, "inj2 UNSUBSCRIBE {" + len + "+}" + CRLF + injected + CRLF);
            List<String> injUnsub = readUntilTag(in, "inj2");
            assertThat(injUnsub).hasSize(1);
            assertThat(injUnsub.get(0)).startsWith("inj2 NO ");
        }
    }

    @Test
    public void malformedSyntaxReturnsBadAndKeepsSessionSynchronized() throws Exception {
        greenMail.setUser("foo@localhost", "pwd");

        String host = greenMail.getImap().getBindTo();
        int port = greenMail.getImap().getPort();
        try (Socket socket = new Socket(host, port);
             OutputStream out = socket.getOutputStream();
             BufferedReader in = reader(socket)) {
            socket.setSoTimeout(5000);
            in.readLine();
            login(out, in, "foo@localhost", "pwd");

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
                send(out, tag + " " + cmd + CRLF);
                List<String> lines = readUntilTag(in, tag);
                assertThat(lines).as(cmd).hasSize(1);
                assertThat(lines.get(0)).as(cmd)
                    .startsWith(tag + " BAD ")
                    .contains("<tag> " + expectedName + " <mailbox>");
            }

            // TAB between command name and argument fails framing with tagged BAD
            for (String cmd : new String[]{"SUBSCRIBE\tINBOX", "UNSUBSCRIBE\tINBOX"}) {
                String tag = "b" + n++;
                send(out, tag + " " + cmd + CRLF);
                List<String> lines = readUntilTag(in, tag);
                assertThat(lines).as(cmd).hasSize(1);
                assertThat(lines.get(0)).as(cmd).startsWith(tag + " BAD ");
            }

            // Session remains cleanly synchronized after malformed inputs
            send(out, "ok1 SUBSCRIBE INBOX" + CRLF);
            assertThat(readUntilTag(in, "ok1")).containsExactly("ok1 OK SUBSCRIBE completed.");
            send(out, "ok2 UNSUBSCRIBE INBOX" + CRLF);
            assertThat(readUntilTag(in, "ok2")).containsExactly("ok2 OK UNSUBSCRIBE completed.");
        }
    }

    @Test
    public void unsolicitedResponsesDeliveredInSelectAndExamineStates() throws Exception {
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

            // 1) In EXAMINE (READ-ONLY): EXISTS/RECENT are delivered WITHOUT clearing \Recent
            send(out1, "e1 EXAMINE INBOX" + CRLF);
            assertThat(lastLine(readUntilTag(in1, "e1"))).startsWith("e1 OK [READ-ONLY]");

            GreenMailUtil.sendTextEmail("foo@localhost", "from@localhost", "arr1", "body1",
                greenMail.getSmtp().getServerSetup());
            send(out1, "sub1 SUBSCRIBE INBOX" + CRLF);
            assertThat(readUntilTag(in1, "sub1")).containsExactly(
                "* 1 EXISTS",
                "* 1 RECENT",
                "sub1 OK SUBSCRIBE completed."
            );

            GreenMailUtil.sendTextEmail("foo@localhost", "from@localhost", "arr2", "body2",
                greenMail.getSmtp().getServerSetup());
            send(out1, "unsub1 UNSUBSCRIBE INBOX" + CRLF);
            assertThat(readUntilTag(in1, "unsub1")).containsExactly(
                "* 2 EXISTS",
                "* 2 RECENT",
                "unsub1 OK UNSUBSCRIBE completed."
            );

            // 2) Second session SELECTs INBOX, still sees both \Recent messages, and expunges message 1
            send(out2, "sel2 SELECT INBOX" + CRLF);
            List<String> sel2 = readUntilTag(in2, "sel2");
            assertThat(sel2).contains("* 2 EXISTS", "* 2 RECENT");
            assertThat(lastLine(sel2)).startsWith("sel2 OK [READ-WRITE]");

            send(out2, "st2 STORE 1 +FLAGS (\\Deleted)" + CRLF);
            assertThat(lastLine(readUntilTag(in2, "st2"))).startsWith("st2 OK ");
            send(out2, "ex2 EXPUNGE" + CRLF);
            assertThat(lastLine(readUntilTag(in2, "ex2"))).startsWith("ex2 OK ");

            // Session 1 receives the unsolicited flag update and EXPUNGE on SUBSCRIBE
            send(out1, "sub2 SUBSCRIBE INBOX" + CRLF);
            assertThat(readUntilTag(in1, "sub2")).containsExactly(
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
}
