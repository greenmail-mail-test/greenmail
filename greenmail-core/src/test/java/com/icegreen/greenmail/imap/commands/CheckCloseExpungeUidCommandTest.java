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
import jakarta.mail.Store;
import org.eclipse.angus.mail.imap.IMAPFolder;
import org.junit.Rule;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static com.icegreen.greenmail.imap.commands.ImapCommandTestSupport.CRLF;
import static com.icegreen.greenmail.imap.commands.ImapCommandTestSupport.assertValidStates;
import static com.icegreen.greenmail.imap.commands.ImapCommandTestSupport.executeCommand;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Protocol, concurrency, null-safety, and Jakarta Mail tests for IMAP {@code CHECK}, {@code CLOSE},
 * {@code EXPUNGE}, {@code UID EXPUNGE}, and the {@code UID} wrapper
 * (RFC 3501 §§6.4.1, 6.4.2, 6.4.3, 6.4.8, 7.4.1, 9; RFC 4315 §2.1; RFC 5256 §3; RFC 6851 §3.1).
 */
public class CheckCloseExpungeUidCommandTest {
    private static final Pattern EXPUNGE_MSN_PATTERN = Pattern.compile("^\\* (\\d+) EXPUNGE$");

    @Rule
    public final GreenMailRule greenMail = new GreenMailRule(ServerSetupTest.SMTP_IMAP);

    private void deliverMessages(GreenMailUser user, int count) throws Exception {
        for (int i = 1; i <= count; i++) {
            user.deliver(GreenMailUtil.createTextEmail(
                user.getEmail(), "sender@localhost", "subject-" + i, "body-" + i,
                greenMail.getSmtp().getServerSetup()));
        }
    }

    private List<String> applyExpungeSequence(List<String> initial, List<String> responseLines) {
        List<String> remaining = new ArrayList<>(initial);
        for (String line : responseLines) {
            Matcher matcher = EXPUNGE_MSN_PATTERN.matcher(line);
            if (matcher.matches()) {
                int msn = Integer.parseInt(matcher.group(1));
                assertThat(msn).as("EXPUNGE MSN within client-visible bounds").isBetween(1, remaining.size());
                remaining.remove(msn - 1);
            }
        }
        return remaining;
    }

    @Test
    public void selectedStateMatrixAndWireStateEnforcement() throws Exception {
        ImapCommandFactory factory = new ImapCommandFactory();
        for (String name : Arrays.asList("CHECK", "CLOSE", "EXPUNGE", "UID")) {
            ImapCommand cmd = factory.getCommand(name);
            assertValidStates(cmd, ImapSessionState.SELECTED);
            assertThat(cmd.validForState(null)).as("%s.validForState(null)", name).isFalse();
        }

        greenMail.setUser("u@localhost", "u", "pwd");

        try (ImapTestClient client = ImapTestClient.connect(greenMail.getImap())) {
            assertThat(client.readGreeting()).startsWith("* OK");

            // NON_AUTHENTICATED state: all four rejected with tagged BAD
            assertThat(client.command("n1", "CHECK")).singleElement().asString().startsWith("n1 BAD ");
            assertThat(client.command("n2", "CLOSE")).singleElement().asString().startsWith("n2 BAD ");
            assertThat(client.command("n3", "EXPUNGE")).singleElement().asString().startsWith("n3 BAD ");
            assertThat(client.command("n4", "UID EXPUNGE 1")).singleElement().asString().startsWith("n4 BAD ");
            assertThat(client.command("n5", "UID LOGIN u pwd")).singleElement().asString().startsWith("n5 BAD ");

            // AUTHENTICATED state: all four still rejected with tagged BAD
            assertThat(client.lastLine("l1", "LOGIN u pwd")).startsWith("l1 OK ");
            assertThat(client.command("a1", "CHECK")).singleElement().asString().startsWith("a1 BAD ");
            assertThat(client.command("a2", "CLOSE")).singleElement().asString().startsWith("a2 BAD ");
            assertThat(client.command("a3", "EXPUNGE")).singleElement().asString().startsWith("a3 BAD ");
            assertThat(client.command("a4", "UID FETCH 1 (UID)")).singleElement().asString().startsWith("a4 BAD ");
            assertThat(client.command("a5", "UID SELECT INBOX")).singleElement().asString().startsWith("a5 BAD ");

            // SELECTED -> CLOSE transitions back to AUTHENTICATED; second CLOSE returns BAD
            assertThat(client.lastLine("s1", "SELECT INBOX")).startsWith("s1 OK [READ-WRITE]");
            assertThat(client.command("c1", "CLOSE")).containsExactly("c1 OK CLOSE completed.");
            assertThat(client.command("c2", "CLOSE")).singleElement().asString().startsWith("c2 BAD ");
            assertThat(client.command("c3", "CHECK")).singleElement().asString().startsWith("c3 BAD ");
            assertThat(client.command("c4", "EXPUNGE")).singleElement().asString().startsWith("c4 BAD ");
            assertThat(client.command("c5", "UID EXPUNGE 1")).singleElement().asString().startsWith("c5 BAD ");
        }
    }

    @Test
    public void checkDeliversUnsolicitedUpdatesPreservesFlagsAndRejectsArguments() throws Exception {
        GreenMailUser user = greenMail.setUser("u@localhost", "u", "pwd");
        deliverMessages(user, 2);

        try (ImapTestClient client1 = ImapTestClient.connect(greenMail.getImap());
             ImapTestClient client2 = ImapTestClient.connect(greenMail.getImap())) {
            assertThat(client1.readGreeting()).startsWith("* OK");
            assertThat(client2.readGreeting()).startsWith("* OK");

            assertThat(client1.lastLine("l1", "LOGIN u pwd")).startsWith("l1 OK ");
            assertThat(client1.lastLine("s1", "SELECT INBOX")).startsWith("s1 OK [READ-WRITE]");
            assertThat(client1.command("k1", "check")).containsExactly("k1 OK CHECK completed.");

            // Bare LF tolerance
            client1.sendRaw("k2 ChEcK\n");
            assertThat(client1.readUntilTag("k2")).containsExactly("k2 OK CHECK completed.");

            // Session 2 flags msg 2, expunges msg 1, and delivers msg 3
            assertThat(client2.lastLine("l2", "LOGIN u pwd")).startsWith("l2 OK ");
            assertThat(client2.lastLine("s2", "SELECT INBOX")).startsWith("s2 OK [READ-WRITE]");
            assertThat(client2.lastLine("f1", "STORE 2 +FLAGS (\\Flagged)")).startsWith("f1 OK ");
            assertThat(client2.lastLine("d1", "STORE 1 +FLAGS (\\Deleted)")).startsWith("d1 OK ");
            assertThat(client2.lastLine("e1", "EXPUNGE")).startsWith("e1 OK ");
            deliverMessages(user, 1);

            // FETCH suppresses EXPUNGE (RFC 3501 §7.4.1), delivering EXISTS/RECENT/FETCH first
            List<String> fetchLines = client1.command("ft1", "FETCH 2 (UID)");
            assertThat(fetchLines).noneMatch(l -> l.endsWith(" EXPUNGE"));

            // Malformed CHECK arguments must fail with BAD BEFORE flushing the deferred EXPUNGE
            String[][] badRequests = {
                {"b1", "b1 CHECK extra" + CRLF},
                {"b2", "b2 CHECK " + CRLF},
                {"b3", "b3 CHECK\t" + CRLF},
                {"b4", "b4 CHECK\rextra\n"},
                {"b5", "b5 CHECK {5}" + CRLF}
            };
            for (String[] tc : badRequests) {
                client1.sendRaw(tc[1]);
                List<String> badLines = client1.readUntilTag(tc[0]);
                assertThat(badLines).as("single tagged BAD without continuation or EXPUNGE for %s", tc[0]).hasSize(1);
                assertThat(badLines.get(0)).startsWith(tc[0] + " BAD ");
            }

            // UID CHECK is not allowed
            assertThat(client1.command("u1", "UID CHECK")).singleElement().asString().startsWith("u1 BAD ");

            // Valid CHECK now delivers the deferred EXPUNGE and keeps \Deleted messages unexpunged
            assertThat(client1.lastLine("d2", "STORE 2 +FLAGS (\\Deleted)")).startsWith("d2 OK ");
            assertThat(client1.command("k3", "CHECK")).containsExactly(
                "* 1 EXPUNGE",
                "k3 OK CHECK completed."
            );

            // Remaining 2 messages (including the \Deleted one) are still present and mailbox stays selected
            assertThat(client1.command("ft2", "FETCH 1:* (UID)"))
                .anyMatch(l -> l.startsWith("* 1 FETCH (UID 2)"))
                .anyMatch(l -> l.startsWith("* 2 FETCH (UID 3)"));

            // EXAMINE + CHECK preserves \Recent on newly arrived messages (RFC 3501 §6.3.2)
            assertThat(client1.lastLine("ex1", "EXAMINE INBOX")).startsWith("ex1 OK [READ-ONLY]");
            deliverMessages(user, 1);
            List<String> examineCheck = client1.command("k4", "CHECK");
            assertThat(examineCheck).containsExactly(
                "* 3 EXISTS",
                "* 1 RECENT",
                "k4 OK CHECK completed."
            );
            // Second observer sees the \Recent message is still \Recent
            assertThat(client2.command("st1", "STATUS INBOX (RECENT)"))
                .contains("* STATUS \"INBOX\" (RECENT 1)");
        }
    }

    @Test
    public void closeExpungesSilentlyInReadWriteAndPreservesDeletedInExamine() throws Exception {
        GreenMailUser user = greenMail.setUser("u@localhost", "u", "pwd");
        deliverMessages(user, 3);

        try (ImapTestClient client1 = ImapTestClient.connect(greenMail.getImap());
             ImapTestClient client2 = ImapTestClient.connect(greenMail.getImap())) {
            assertThat(client1.readGreeting()).startsWith("* OK");
            assertThat(client2.readGreeting()).startsWith("* OK");

            assertThat(client1.lastLine("l1", "LOGIN u pwd")).startsWith("l1 OK ");
            assertThat(client2.lastLine("l2", "LOGIN u pwd")).startsWith("l2 OK ");

            // Both sessions select INBOX
            assertThat(client1.lastLine("s1", "SELECT INBOX")).startsWith("s1 OK [READ-WRITE]");
            assertThat(client2.lastLine("s2", "SELECT INBOX")).startsWith("s2 OK [READ-WRITE]");

            // Mark msg 1 and msg 3 \Deleted
            assertThat(client1.lastLine("st1", "STORE 1,3 +FLAGS (\\Deleted)")).startsWith("st1 OK ");

            // Deliver msg 4 while selected (not yet notified to client1; \Recent should be preserved across CLOSE)
            deliverMessages(user, 1);

            // Malformed CLOSE requests must fail with BAD without expunging or deselecting
            String[][] badRequests = {
                {"b1", "b1 CLOSE extra" + CRLF},
                {"b2", "b2 CLOSE " + CRLF},
                {"b3", "b3 CLOSE\t" + CRLF},
                {"b4", "b4 CLOSE\rextra\n"},
                {"b5", "b5 CLOSE {3}" + CRLF}
            };
            for (String[] tc : badRequests) {
                client1.sendRaw(tc[1]);
                List<String> badLines = client1.readUntilTag(tc[0]);
                assertThat(badLines).as("single tagged BAD for %s", tc[0]).hasSize(1);
                assertThat(badLines.get(0)).startsWith(tc[0] + " BAD ");
            }
            assertThat(client1.command("u1", "UID CLOSE")).singleElement().asString().startsWith("u1 BAD ");

            // CLOSE in READ-WRITE silently expunges \Deleted (NO untagged EXPUNGE/EXISTS/RECENT/FETCH)
            assertThat(client1.command("c1", "close")).containsExactly("c1 OK CLOSE completed.");

            // Session 1 is now in AUTHENTICATED state; UIDNEXT stays 5, msgs 2 and 4 remain, msg 4 is still \Recent
            assertThat(client1.command("q1", "STATUS INBOX (MESSAGES RECENT UIDNEXT)"))
                .contains("* STATUS \"INBOX\" (MESSAGES 2 RECENT 1 UIDNEXT 5)");

            // Session 2 receives the expunge updates on NOOP
            List<String> noop2 = client2.command("n1", "NOOP");
            assertThat(noop2).filteredOn(l -> l.endsWith(" EXPUNGE")).hasSize(2);
            List<String> survivingUids = client2.command("f1", "FETCH 1:* (UID)");
            assertThat(survivingUids).containsExactly(
                "* 1 FETCH (UID 2)",
                "* 2 FETCH (UID 4)",
                "f1 OK FETCH completed."
            );

            // Mark remaining msg 1 (UID 2) \Deleted, then EXAMINE + CLOSE must NOT expunge it and return OK
            assertThat(client2.lastLine("st2", "STORE 1 +FLAGS (\\Deleted)")).startsWith("st2 OK ");
            assertThat(client1.lastLine("ex1", "EXAMINE INBOX")).startsWith("ex1 OK [READ-ONLY]");
            assertThat(client1.command("c2", "ClOsE")).containsExactly("c2 OK CLOSE completed.");

            // Both messages (including \Deleted UID 2) are still intact
            assertThat(client1.command("q2", "STATUS INBOX (MESSAGES UIDNEXT)"))
                .contains("* STATUS \"INBOX\" (MESSAGES 2 UIDNEXT 5)");
        }
    }

    @Test
    public void expungeAndUidExpungeBehaviorReadOnlyAndSequenceSets() throws Exception {
        GreenMailUser user = greenMail.setUser("u@localhost", "u", "pwd");
        deliverMessages(user, 8);

        try (ImapTestClient client = ImapTestClient.connect(greenMail.getImap())) {
            assertThat(client.readGreeting()).startsWith("* OK");
            assertThat(client.lastLine("l1", "LOGIN u pwd")).startsWith("l1 OK ");

            // Mark UIDs 1, 2, 4, 5, 6, 7 as \Deleted (leave UID 3 and tail UID 8 intact first)
            assertThat(client.lastLine("s1", "SELECT INBOX")).startsWith("s1 OK [READ-WRITE]");
            assertThat(client.lastLine("st1", "STORE 1,2,4,5,6,7 +FLAGS (\\Deleted)")).startsWith("st1 OK ");

            // When the last message (UID 8) is NOT \Deleted, UID EXPUNGE * must NOT expunge UID 7
            assertThat(client.command("ue0", "UID EXPUNGE *")).containsExactly("ue0 OK UID EXPUNGE completed.");
            assertThat(client.lastLine("st1b", "STORE 8 +FLAGS (\\Deleted)")).startsWith("st1b OK ");

            // 1) Plain EXPUNGE rejects arguments with accurate syntax (<tag> EXPUNGE, NOT <message-set>)
            String[][] badPlainExpunge = {
                {"ep1", "ep1 EXPUNGE 1" + CRLF},
                {"ep2", "ep2 EXPUNGE 1:2" + CRLF},
                {"ep3", "ep3 EXPUNGE " + CRLF},
                {"ep5", "ep5 EXPUNGE\rextra\n"},
                {"ep6", "ep6 EXPUNGE {1}" + CRLF}
            };
            for (String[] tc : badPlainExpunge) {
                client.sendRaw(tc[1]);
                List<String> lines = client.readUntilTag(tc[0]);
                assertThat(lines).as("single tagged BAD for %s", tc[0]).hasSize(1);
                assertThat(lines.get(0))
                    .startsWith(tc[0] + " BAD ")
                    .contains("'<tag> EXPUNGE'")
                    .doesNotContain("<message-set>");
            }
            // TAB immediately after command name is rejected at command-name atom parsing
            client.sendRaw("ep4 EXPUNGE\t" + CRLF);
            assertThat(client.readUntilTag("ep4")).singleElement().asString().startsWith("ep4 BAD ");

            // 2) UID EXPUNGE rejects malformed sequence sets with accurate syntax (<tag> UID EXPUNGE <sequence-set>)
            String[][] badUidExpunge = {
                {"eu1", "eu1 UID EXPUNGE" + CRLF},
                {"eu2", "eu2 UID EXPUNGE 0" + CRLF},
                {"eu3", "eu3 UID EXPUNGE 01" + CRLF},
                {"eu4", "eu4 UID EXPUNGE 4294967296" + CRLF},
                {"eu5", "eu5 UID EXPUNGE 1:" + CRLF},
                {"eu6", "eu6 UID EXPUNGE :1" + CRLF},
                {"eu7", "eu7 UID EXPUNGE 1,,2" + CRLF},
                {"eu8", "eu8 UID EXPUNGE 1:2:3" + CRLF},
                {"eu9", "eu9 UID EXPUNGE \"1\"" + CRLF},
                {"eu10", "eu10 UID EXPUNGE {1}" + CRLF},
                {"eu11", "eu11 UID EXPUNGE 1 2" + CRLF},
                {"eu12", "eu12 UID EXPUNGE 1 " + CRLF},
                {"eu13", "eu13 UID EXPUNGE 1\t" + CRLF},
                {"eu14", "eu14 UID EXPUNGE 1\rextra\n"}
            };
            for (String[] tc : badUidExpunge) {
                client.sendRaw(tc[1]);
                List<String> lines = client.readUntilTag(tc[0]);
                assertThat(lines).as("single tagged BAD for %s", tc[0]).hasSize(1);
                assertThat(lines.get(0))
                    .startsWith(tc[0] + " BAD ")
                    .contains("'<tag> UID EXPUNGE <sequence-set>'");
            }

            // 3) Read-only EXAMINE rejects both EXPUNGE and UID EXPUNGE with NO (syntax errors still BAD first)
            assertThat(client.lastLine("ex1", "EXAMINE INBOX")).startsWith("ex1 OK [READ-ONLY]");
            assertThat(client.command("ro1", "EXPUNGE"))
                .containsExactly("ro1 NO EXPUNGE failed. Mailbox selected read only.");
            assertThat(client.command("ro2", "UID EXPUNGE 1:*"))
                .containsExactly("ro2 NO UID EXPUNGE failed. Mailbox selected read only.");
            assertThat(client.command("ro3", "UID EXPUNGE 0"))
                .singleElement().asString().startsWith("ro3 BAD ");
            assertThat(client.command("ro4", "EXPUNGE 1"))
                .singleElement().asString().startsWith("ro4 BAD ");

            // Re-select READ-WRITE; all 8 messages still intact
            assertThat(client.lastLine("s2", "SELECT INBOX")).startsWith("s2 OK [READ-WRITE]");
            List<String> clientView = new ArrayList<>(Arrays.asList("1", "2", "3", "4", "5", "6", "7", "8"));

            // 4) UID EXPUNGE with non-existent UIDs & max 32-bit nz-number: 0 expunges, OK
            assertThat(client.command("ue1", "UID EXPUNGE 999")).containsExactly("ue1 OK UID EXPUNGE completed.");
            assertThat(client.command("ue2", "UID EXPUNGE 4294967295")).containsExactly("ue2 OK UID EXPUNGE completed.");

            // 5) UID EXPUNGE * removes ONLY last message (UID 8), NOT UID 7 even though UID 7 is also \Deleted
            List<String> ueWild = client.command("ue3", "uid expunge *");
            assertThat(ueWild).containsExactly("* 8 EXPUNGE", "ue3 OK UID EXPUNGE completed.");
            clientView = applyExpungeSequence(clientView, ueWild);
            assertThat(clientView).containsExactly("1", "2", "3", "4", "5", "6", "7");

            // 6) UID EXPUNGE 999:* and *:999 (RFC 3501 §9) each include the last UID
            List<String> ueHighStar = client.command("ue4", "UID EXPUNGE 999:*");
            assertThat(ueHighStar).containsExactly("* 7 EXPUNGE", "ue4 OK UID EXPUNGE completed.");
            clientView = applyExpungeSequence(clientView, ueHighStar);
            assertThat(clientView).containsExactly("1", "2", "3", "4", "5", "6");

            List<String> ueStarHigh = client.command("ue4b", "UID EXPUNGE *:999");
            assertThat(ueStarHigh).containsExactly("* 6 EXPUNGE", "ue4b OK UID EXPUNGE completed.");
            clientView = applyExpungeSequence(clientView, ueStarHigh);
            assertThat(clientView).containsExactly("1", "2", "3", "4", "5");

            // Lower-bound wildcard range (5:*) and overlapping literal + wildcard expunge the last message once
            List<String> ueOverlap = client.command("ue4c", "UID EXPUNGE 5,*");
            assertThat(ueOverlap).containsExactly("* 5 EXPUNGE", "ue4c OK UID EXPUNGE completed.");
            clientView = applyExpungeSequence(clientView, ueOverlap);
            assertThat(clientView).containsExactly("1", "2", "3", "4");

            // 7) UID EXPUNGE with reverse range & overlap (4:2,3): expunges \Deleted UIDs 2 and 4, keeps non-deleted UID 3 and out-of-set UID 1
            List<String> ueRev = client.command("ue5", "UID EXPUNGE 4:2,3");
            assertThat(ueRev).last().isEqualTo("ue5 OK UID EXPUNGE completed.");
            assertThat(ueRev).filteredOn(l -> l.endsWith(" EXPUNGE")).hasSize(2);
            clientView = applyExpungeSequence(clientView, ueRev);
            assertThat(clientView).containsExactly("1", "3");
            assertThat(client.command("ft1", "FETCH 1:* (UID)")).containsExactly(
                "* 1 FETCH (UID 1)",
                "* 2 FETCH (UID 3)",
                "ft1 OK FETCH completed."
            );

            // 8) Plain EXPUNGE removes remaining \Deleted UID 1, keeps non-deleted UID 3, preserves UIDNEXT = 9
            List<String> exp1 = client.command("e1", "expunge");
            assertThat(exp1).containsExactly("* 1 EXPUNGE", "e1 OK EXPUNGE completed.");
            assertThat(client.command("ft2", "FETCH 1:* (UID)")).containsExactly(
                "* 1 FETCH (UID 3)",
                "ft2 OK FETCH completed."
            );
            // Second EXPUNGE with 0 \Deleted messages emits only OK
            assertThat(client.command("e2", "EXPUNGE")).containsExactly("e2 OK EXPUNGE completed.");

            // Expunge last message (UID 3), then verify UID EXPUNGE * and 1:* succeed on empty mailbox & UIDNEXT stays 9
            assertThat(client.lastLine("st2", "STORE 1 +FLAGS (\\Deleted)")).startsWith("st2 OK ");
            assertThat(client.command("e3", "EXPUNGE")).containsExactly("* 1 EXPUNGE", "e3 OK EXPUNGE completed.");
            assertThat(client.command("ue6", "UID EXPUNGE *")).containsExactly("ue6 OK UID EXPUNGE completed.");
            assertThat(client.command("ue7", "UID EXPUNGE 1:*")).containsExactly("ue7 OK UID EXPUNGE completed.");
            assertThat(client.command("st3", "STATUS INBOX (MESSAGES UIDNEXT)"))
                .contains("* STATUS \"INBOX\" (MESSAGES 0 UIDNEXT 9)");
        }
    }

    @Test
    public void uidWrapperDispatchesAllSevenAllowedSubcommandsAndRejectsAllOthers() throws Exception {
        GreenMailUser user = greenMail.setUser("u@localhost", "u", "pwd");
        deliverMessages(user, 3);

        try (ImapTestClient client = ImapTestClient.connect(greenMail.getImap())) {
            assertThat(client.readGreeting()).startsWith("* OK");
            assertThat(client.lastLine("l1", "LOGIN u pwd")).startsWith("l1 OK ");
            assertThat(client.lastLine("cr1", "CREATE Archive")).startsWith("cr1 OK ");
            assertThat(client.lastLine("s1", "SELECT INBOX")).startsWith("s1 OK [READ-WRITE]");

            // 1) All 7 allowed UID subcommands (case-insensitive) emit RFC-consistent "OK UID <SUBCMD> completed."
            // while untagged * SEARCH and * SORT retain their standard response names
            List<String> uidFetch = client.command("u1", "uid fetch 1 (FLAGS)");
            assertThat(uidFetch).anyMatch(l -> l.startsWith("* 1 FETCH (") && l.contains("UID 1"));
            assertThat(uidFetch).last().isEqualTo("u1 OK UID FETCH completed.");

            List<String> uidStore = client.command("u2", "Uid Store 1 +FLAGS (\\Deleted)");
            assertThat(uidStore).anyMatch(l -> l.startsWith("* 1 FETCH (") && l.contains("UID 1"));
            assertThat(uidStore).last().isEqualTo("u2 OK UID STORE completed.");

            List<String> uidSearch = client.command("u3", "UID search ALL");
            assertThat(uidSearch).containsExactly("* SEARCH 1 2 3", "u3 OK UID SEARCH completed.");

            List<String> uidSort = client.command("u4", "uid SORT (ARRIVAL) UTF-8 ALL");
            assertThat(uidSort).containsExactly("* SORT 1 2 3", "u4 OK UID SORT completed.");

            List<String> uidCopy = client.command("u5", "UID Copy 2 Archive");
            assertThat(uidCopy).singleElement().asString()
                .matches("^u5 OK \\[COPYUID \\d+ 2 1] UID COPY completed\\.$");

            List<String> uidCopyEmpty = client.command("u5b", "UID COPY 999 Archive");
            assertThat(uidCopyEmpty).containsExactly("u5b OK UID COPY completed.");

            List<String> uidMove = client.command("u6", "uid move 2 Archive");
            assertThat(uidMove).anyMatch(l -> l.startsWith("* OK [COPYUID "));
            assertThat(uidMove).contains("* 2 EXPUNGE");
            assertThat(uidMove).last().isEqualTo("u6 OK UID MOVE completed.");

            List<String> uidExpunge = client.command("u7", "UID eXpUnGe 1");
            assertThat(uidExpunge).containsExactly("* 1 EXPUNGE", "u7 OK UID EXPUNGE completed.");

            // 2) Tagged NO responses from both direct checks and thrown FolderException include "UID <SUBCMD>"
            assertThat(client.command("nf1", "UID COPY 3 MissingBox"))
                .singleElement().asString().startsWith("nf1 NO [TRYCREATE] UID COPY failed.");
            assertThat(client.command("nf2", "UID MOVE 3 MissingBox"))
                .singleElement().asString().startsWith("nf2 NO [TRYCREATE] UID MOVE failed.");
            assertThat(client.command("nf3", "UID SEARCH CHARSET NO-SUCH-CHARSET ALL"))
                .singleElement().asString().startsWith("nf3 NO [BADCHARSET] UID SEARCH failed.");
            assertThat(client.command("nf4", "UID SORT (ARRIVAL) NO-SUCH-CHARSET ALL"))
                .singleElement().asString().startsWith("nf4 NO [BADCHARSET] UID SORT failed.");

            assertThat(client.lastLine("ex1", "EXAMINE INBOX")).startsWith("ex1 OK [READ-ONLY]");
            assertThat(client.command("nf5", "UID STORE 3 +FLAGS (\\Seen)"))
                .containsExactly("nf5 NO UID STORE failed. Mailbox selected read only.");
            assertThat(client.command("nf6", "UID MOVE 3 Archive"))
                .containsExactly("nf6 NO UID MOVE failed. Mailbox selected read only.");
            assertThat(client.command("nf7", "UID EXPUNGE 3"))
                .containsExactly("nf7 NO UID EXPUNGE failed. Mailbox selected read only.");

            // Re-select READ-WRITE for rejection checks
            assertThat(client.lastLine("s2", "SELECT INBOX")).startsWith("s2 OK [READ-WRITE]");

            // 3) Every non-UID registered command (all 24) + unknown subcommand rejected with BAD
            String[] disallowedUidCommands = {
                "CAPABILITY", "NOOP", "LOGOUT",
                "STARTTLS", "AUTHENTICATE XOAUTH2", "LOGIN u pwd",
                "SELECT INBOX", "EXAMINE INBOX", "CREATE Foo", "DELETE Archive", "RENAME Archive Archive2",
                "SUBSCRIBE INBOX", "UNSUBSCRIBE INBOX", "LIST \"\" \"*\"", "LSUB \"\" \"*\"",
                "STATUS INBOX (MESSAGES)", "APPEND INBOX {0+}" + CRLF, "IDLE",
                "GETQUOTA \"\"", "GETQUOTAROOT INBOX", "SETQUOTA \"\" ()",
                "CHECK", "CLOSE", "UID FETCH 3 (UID)",
                "FOOBAR"
            };
            int idx = 0;
            for (String sub : disallowedUidCommands) {
                String tag = "d" + (++idx);
                if (sub.endsWith(CRLF)) {
                    client.sendRaw(tag + " UID " + sub);
                } else {
                    client.sendRaw(tag + " UID " + sub + CRLF);
                }
                List<String> resp = client.readUntilTag(tag);
                assertThat(resp).as("UID %s must return single tagged BAD", sub.trim()).hasSize(1);
                assertThat(resp.get(0))
                    .startsWith(tag + " BAD ")
                    .contains("<sort-command>");
            }

            // 4) Malformed UID wrapper syntax (missing subcommand, quoted/literal/TAB/resp-special)
            String[][] malformedUid = {
                {"m1", "m1 UID" + CRLF},
                {"m2", "m2 UID " + CRLF},
                {"m3", "m3 UID \"FETCH\" 3 (UID)" + CRLF},
                {"m4", "m4 UID {5}" + CRLF},
                {"m5", "m5 UID\tFETCH 3 (UID)" + CRLF},
                {"m6", "m6 UID FETCH] 3 (UID)" + CRLF}
            };
            for (String[] tc : malformedUid) {
                client.sendRaw(tc[1]);
                List<String> resp = client.readUntilTag(tc[0]);
                assertThat(resp).as("single tagged BAD without continuation for %s", tc[0]).hasSize(1);
                assertThat(resp.get(0)).startsWith(tc[0] + " BAD ");
            }

            // 5) Subcommand syntax error includes specific "<tag> UID <SUBCMD> ..." syntax
            List<String> badCopyArgs = client.command("m7", "UID COPY 3");
            assertThat(badCopyArgs).singleElement().asString()
                .startsWith("m7 BAD ")
                .contains("'<tag> UID COPY <message-set> <mailbox>'");

            // Connection stays synchronized and mailbox remains intact
            assertThat(client.command("ok1", "FETCH 1 (UID)")).containsExactly(
                "* 1 FETCH (UID 3)",
                "ok1 OK FETCH completed."
            );
        }
    }

    @Test
    public void concurrentExpungeAndReadersRemainConsistentWithoutCme() throws Exception {
        GreenMailUser user = greenMail.setUser("u@localhost", "u", "pwd");
        int totalMessages = 40;
        deliverMessages(user, totalMessages);

        // Mark all even UIDs as \Deleted; odd UIDs must survive every concurrent operation
        try (ImapTestClient setup = ImapTestClient.connect(greenMail.getImap())) {
            assertThat(setup.readGreeting()).startsWith("* OK");
            assertThat(setup.lastLine("l1", "LOGIN u pwd")).startsWith("l1 OK ");
            assertThat(setup.lastLine("s1", "SELECT INBOX")).startsWith("s1 OK ");
            StringBuilder evenSet = new StringBuilder();
            for (int uid = 2; uid <= totalMessages; uid += 2) {
                if (evenSet.length() > 0) {
                    evenSet.append(',');
                }
                evenSet.append(uid);
            }
            assertThat(setup.lastLine("st1", "UID STORE " + evenSet + " +FLAGS (\\Deleted)")).startsWith("st1 OK ");
        }

        ConcurrencyTestSupport.runConcurrently(
            // Worker 1: UID EXPUNGE first half of even UIDs
            () -> {
                try (ImapTestClient client = ImapTestClient.connect(greenMail.getImap())) {
                    assertThat(client.readGreeting()).startsWith("* OK");
                    assertThat(client.lastLine("l1", "LOGIN u pwd")).startsWith("l1 OK ");
                    assertThat(client.lastLine("s1", "SELECT INBOX")).startsWith("s1 OK ");
                    for (int uid = 2; uid <= 20; uid += 2) {
                        assertThat(client.lastLine("e" + uid, "UID EXPUNGE " + uid))
                            .isEqualTo("e" + uid + " OK UID EXPUNGE completed.");
                    }
                    assertThat(client.lastLine("c1", "CLOSE")).isEqualTo("c1 OK CLOSE completed.");
                }
            },
            // Worker 2: plain EXPUNGE + CLOSE
            () -> {
                try (ImapTestClient client = ImapTestClient.connect(greenMail.getImap())) {
                    assertThat(client.readGreeting()).startsWith("* OK");
                    assertThat(client.lastLine("l1", "LOGIN u pwd")).startsWith("l1 OK ");
                    assertThat(client.lastLine("s1", "SELECT INBOX")).startsWith("s1 OK ");
                    assertThat(client.lastLine("e1", "EXPUNGE")).isEqualTo("e1 OK EXPUNGE completed.");
                    assertThat(client.lastLine("c1", "CLOSE")).isEqualTo("c1 OK CLOSE completed.");
                }
            },
            // Worker 3: concurrent readers (SELECT, STATUS, SEARCH, CHECK) iterating mailMessages
            () -> {
                try (ImapTestClient client = ImapTestClient.connect(greenMail.getImap())) {
                    assertThat(client.readGreeting()).startsWith("* OK");
                    assertThat(client.lastLine("l1", "LOGIN u pwd")).startsWith("l1 OK ");
                    for (int i = 0; i < 10; i++) {
                        assertThat(client.lastLine("ex" + i, "EXAMINE INBOX")).startsWith("ex" + i + " OK [READ-ONLY]");
                        assertThat(client.lastLine("sr" + i, "SEARCH UNSEEN")).endsWith("OK SEARCH completed.");
                        assertThat(client.lastLine("st" + i, "STATUS INBOX (MESSAGES RECENT UNSEEN UIDNEXT)"))
                            .endsWith("OK STATUS completed.");
                        assertThat(client.lastLine("ck" + i, "CHECK")).endsWith("OK CHECK completed.");
                        assertThat(client.lastLine("cl" + i, "CLOSE")).isEqualTo("cl" + i + " OK CLOSE completed.");
                    }
                }
            }
        );

        // Verify all 20 odd UIDs survived and UIDNEXT remained strictly monotonic (41)
        try (ImapTestClient verify = ImapTestClient.connect(greenMail.getImap())) {
            assertThat(verify.readGreeting()).startsWith("* OK");
            assertThat(verify.lastLine("l1", "LOGIN u pwd")).startsWith("l1 OK ");
            assertThat(verify.lastLine("s1", "SELECT INBOX")).startsWith("s1 OK ");
            List<String> search = verify.command("sr1", "UID SEARCH ALL");
            StringBuilder expectedUids = new StringBuilder("* SEARCH");
            for (int uid = 1; uid <= totalMessages; uid += 2) {
                expectedUids.append(' ').append(uid);
            }
            assertThat(search).containsExactly(expectedUids.toString(), "sr1 OK UID SEARCH completed.");
            assertThat(verify.command("st1", "STATUS INBOX (MESSAGES UIDNEXT)"))
                .contains("* STATUS \"INBOX\" (MESSAGES 20 UIDNEXT " + (totalMessages + 1) + ")");
        }
    }

    @Test
    public void nullSafetyAndConcurrentCloseUnitGuards() throws Exception {
        ImapHostManager host = new ImapHostManagerImpl(new InMemoryStore());
        UserManager users = new UserManager(host);
        GreenMailUser user = users.createUser("u@localhost", "u", "pwd");
        MailFolder inbox = host.getInbox(user);

        // 1) UidCommand without configured commandFactory returns clean tagged NO instead of NPE
        ImapSessionImpl selectedSession = new ImapSessionImpl(host, users, null, "127.0.0.1");
        selectedSession.setAuthenticated(user);
        selectedSession.setSelected(inbox, false);

        UidCommand unconfiguredUid = new UidCommand();
        assertThat(executeCommand(unconfiguredUid, "u1", "EXPUNGE 1", selectedSession))
            .isEqualTo("u1 NO UID failed. UID command factory unavailable" + CRLF);

        // 2) Deselected backing folder (simulating concurrent mailbox deletion / deselect) without LOGOUT:
        // CLOSE, EXPUNGE, and UID EXPUNGE return clean tagged NO instead of NPE
        ImapSessionFolder selectedFolder = selectedSession.getSelected();
        selectedFolder.deselect();

        ImapCommandFactory factory = new ImapCommandFactory();
        assertThat(executeCommand(factory.getCommand("EXPUNGE"), "e1", "", selectedSession))
            .isEqualTo("e1 NO EXPUNGE failed. No mailbox selected." + CRLF);
        assertThat(executeCommand(factory.getCommand("UID"), "e2", "EXPUNGE 1", selectedSession))
            .isEqualTo("e2 NO UID EXPUNGE failed. No mailbox selected." + CRLF);
        assertThat(executeCommand(factory.getCommand("CLOSE"), "c1", "", selectedSession))
            .isEqualTo("c1 NO CLOSE failed. No mailbox selected." + CRLF);
        // After CLOSE saw null underlying folder, session is cleanly deselected
        assertThat(selectedSession.getSelected()).isNull();
        assertThat(executeCommand(factory.getCommand("CLOSE"), "c2", "", selectedSession))
            .isEqualTo("c2 NO CLOSE failed. No mailbox selected." + CRLF);

        // 3) Quitting handler / LOGOUT state suppresses post-BYE writes for CHECK, CLOSE, EXPUNGE, UID EXPUNGE
        RecordingImapHandler quittingHandler = new RecordingImapHandler(users, host);
        quittingHandler.forceConnectionClose("Mailbox deleted");
        ImapSessionImpl closingSession = new ImapSessionImpl(host, users, quittingHandler, "127.0.0.1");
        closingSession.setAuthenticated(user);
        closingSession.setSelected(inbox, false);

        assertThat(executeCommand(factory.getCommand("CHECK"), "k1", "", closingSession)).isEmpty();
        assertThat(executeCommand(factory.getCommand("CLOSE"), "c3", "", closingSession)).isEmpty();
        assertThat(executeCommand(factory.getCommand("EXPUNGE"), "e3", "", closingSession)).isEmpty();
        assertThat(executeCommand(factory.getCommand("UID"), "e4", "EXPUNGE 1", closingSession)).isEmpty();
    }

    @Test
    public void jakartaMailCheckCloseExpungeAndUidExpungeInteroperability() throws Exception {
        GreenMailUser user = greenMail.setUser("u@localhost", "u", "pwd");
        deliverMessages(user, 5);

        try (Store store = greenMail.getImap().createStore()) {
            store.connect("u", "pwd");

            // 1) UID EXPUNGE via IMAPFolder.expunge(Message[]), plain EXPUNGE, and CLOSE (close(true))
            IMAPFolder inbox = (IMAPFolder) store.getFolder("INBOX");
            inbox.open(Folder.READ_WRITE);
            try {
                Message[] msgs = inbox.getMessages();
                assertThat(msgs).hasSize(5);
                // Mark 1, 2, 4 as \Deleted; only request UID EXPUNGE for 2 and 4
                msgs[0].setFlag(Flags.Flag.DELETED, true);
                msgs[1].setFlag(Flags.Flag.DELETED, true);
                msgs[3].setFlag(Flags.Flag.DELETED, true);

                Message[] uidExpunged = inbox.expunge(new Message[]{msgs[1], msgs[3]});
                assertThat(uidExpunged).hasSize(2);
                assertThat(inbox.getMessageCount()).isEqualTo(3);

                // 2) Plain EXPUNGE via IMAPFolder.expunge() removes remaining \Deleted (UID 1)
                Message[] plainExpunged = inbox.expunge();
                assertThat(plainExpunged).hasSize(1);
                assertThat(inbox.getMessageCount()).isEqualTo(2);

                // 3) Mark UID 3 (now MSN 1) \Deleted and close(true) -> CLOSE expunges silently
                inbox.getMessage(1).setFlag(Flags.Flag.DELETED, true);
                inbox.close(true);
            } finally {
                if (inbox.isOpen()) {
                    inbox.close(false);
                }
            }

            // 4) READ_ONLY open (EXAMINE) + close(false) preserves remaining message without error
            // Only UID 5 ("subject-5") remains
            IMAPFolder readOnlyInbox = (IMAPFolder) store.getFolder("INBOX");
            readOnlyInbox.open(Folder.READ_ONLY);
            try {
                assertThat(readOnlyInbox.getMessageCount()).isEqualTo(1);
                assertThat(readOnlyInbox.getMessage(1).getSubject()).isEqualTo("subject-5");
                assertThat(readOnlyInbox.getUID(readOnlyInbox.getMessage(1))).isEqualTo(5L);
            } finally {
                if (readOnlyInbox.isOpen()) {
                    readOnlyInbox.close(false);
                }
            }
        }
    }
}
