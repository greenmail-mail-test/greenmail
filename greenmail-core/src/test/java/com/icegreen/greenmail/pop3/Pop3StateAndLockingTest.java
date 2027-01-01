package com.icegreen.greenmail.pop3;

import com.icegreen.greenmail.junit.GreenMailRule;
import com.icegreen.greenmail.pop3.commands.AuthCommand;
import com.icegreen.greenmail.store.MailFolder;
import com.icegreen.greenmail.store.StoredMessage;
import com.icegreen.greenmail.test.Pop3TestClient;
import com.icegreen.greenmail.test.SaslTestUtil;
import com.icegreen.greenmail.user.GreenMailUser;
import com.icegreen.greenmail.util.GreenMailUtil;
import com.icegreen.greenmail.util.ServerSetupTest;
import jakarta.mail.Flags;
import org.junit.Rule;
import org.junit.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

public class Pop3StateAndLockingTest {

    @Rule
    public final GreenMailRule greenMail = new GreenMailRule(ServerSetupTest.POP3);

    @Test
    public void noopAndRsetRejectedInAuthorizationState() throws Exception {
        String to = "test@localhost";
        greenMail.setUser(to, "pwd");

        try (Pop3TestClient client = Pop3TestClient.connect(greenMail.getPop3())) {
            assertThat(client.readGreeting()).startsWith("+OK POP3 GreenMail Server v");

            // RFC 1939 §§3, 5: NOOP and RSET are valid only in the TRANSACTION state.
            assertThat(client.command("NOOP")).isEqualTo("-ERR Command 'NOOP' not valid for this state");
            assertThat(client.command("RSET")).isEqualTo("-ERR Command 'RSET' not valid for this state");

            // Still in AUTHORIZATION state after USER (before PASS); both must remain rejected,
            // and the +OK reply to USER also verifies RSET emitted only a single response line.
            assertThat(client.command("USER " + to)).isEqualTo("+OK");
            assertThat(client.command("NOOP")).isEqualTo("-ERR Command 'NOOP' not valid for this state");
            assertThat(client.command("RSET")).isEqualTo("-ERR Command 'RSET' not valid for this state");

            // After authentication (TRANSACTION state), both commands succeed.
            assertThat(client.command("USER " + to)).isEqualTo("+OK");
            assertThat(client.command("PASS pwd")).isEqualTo("+OK");

            assertThat(client.command("NOOP")).startsWith("+OK");
            assertThat(client.command("RSET")).isEqualTo("+OK maildrop has 0 messages undeleted.");
            assertThat(client.quit()).startsWith("+OK");
        }
    }

    @Test
    public void noopAndRsetInTransactionState() throws Exception {
        String to = "test@localhost";
        GreenMailUser user = greenMail.setUser(to, "pwd");
        String raw = "Subject: s\r\nFrom: from@localhost\r\n\r\nbody\r\n";
        MailFolder inbox = greenMail.getManagers().getImapHostManager().getFolder(user, "INBOX");
        inbox.store(GreenMailUtil.newMimeMessage(raw));

        try (Pop3TestClient client = Pop3TestClient.connect(greenMail.getPop3())) {
            assertThat(client.readGreeting()).startsWith("+OK POP3 GreenMail Server v");
            assertThat(client.command("USER " + to)).isEqualTo("+OK");
            assertThat(client.command("PASS pwd")).isEqualTo("+OK");

            assertThat(client.command("NOOP")).startsWith("+OK");
            assertThat(client.command("DELE 1")).startsWith("+OK");
            assertThat(client.command("STAT")).isEqualTo("+OK 0 0");

            // RSET must unmark deleted messages and emit a single +OK response line.
            assertThat(client.command("RSET")).isEqualTo("+OK maildrop has 1 messages undeleted.");

            // Follow-up STAT verifies both that the message was undeleted and that RSET
            // did not leave an extra +OK line in the stream.
            assertThat(client.command("STAT")).isEqualTo("+OK 1 " + raw.length());
            assertThat(client.quit()).startsWith("+OK");
        }
    }

    @Test
    public void deletedMessageRejectedByListRetrTopUidlAndDele() throws Exception {
        String to = "test@localhost";
        GreenMailUser user = greenMail.setUser(to, "pwd");
        String raw1 = "Subject: first\r\nFrom: from@localhost\r\n\r\nbody1\r\n";
        String raw2 = "Subject: second\r\nFrom: from@localhost\r\n\r\nbody2\r\n";
        MailFolder inbox = greenMail.getManagers().getImapHostManager().getFolder(user, "INBOX");
        inbox.store(GreenMailUtil.newMimeMessage(raw1));
        inbox.store(GreenMailUtil.newMimeMessage(raw2));

        try (Pop3TestClient client = Pop3TestClient.connect(greenMail.getPop3())) {
            assertThat(client.readGreeting()).startsWith("+OK POP3 GreenMail Server v");
            assertThat(client.command("USER " + to)).isEqualTo("+OK");
            assertThat(client.command("PASS pwd")).isEqualTo("+OK");

            assertThat(client.command("DELE 1")).startsWith("+OK");

            // RFC 1939 §§5, 7: any subsequent reference to a deleted message must return -ERR.
            assertThat(client.command("DELE 1")).isEqualTo("-ERR message already deleted");
            assertThat(client.command("LIST 1")).isEqualTo("-ERR message deleted");
            assertThat(client.command("RETR 1")).isEqualTo("-ERR message deleted");
            assertThat(client.command("TOP 1 1")).isEqualTo("-ERR message deleted");
            assertThat(client.command("UIDL 1")).isEqualTo("-ERR message deleted");

            // Non-deleted message 2 remains accessible under its original message number.
            assertThat(client.command("LIST 2")).isEqualTo("+OK 2 " + raw2.length());
            assertThat(client.command("UIDL 2")).startsWith("+OK 2 ");

            // After RSET, message 1 is accessible again.
            assertThat(client.command("RSET")).startsWith("+OK");
            assertThat(client.command("LIST 1")).isEqualTo("+OK 1 " + raw1.length());
            assertThat(client.command("UIDL 1")).startsWith("+OK 1 ");

            assertThat(client.command("TOP 1 1")).startsWith("+OK");
            client.readMultiLineResponse();

            assertThat(client.command("RETR 1")).startsWith("+OK");
            client.readMultiLineResponse();

            assertThat(client.quit()).startsWith("+OK");
        }
    }

    @Test
    public void disconnectWithoutQuitDoesNotDeleteOrLeakDeletedFlag() throws Exception {
        String to = "test@localhost";
        GreenMailUser user = greenMail.setUser(to, "pwd");
        String raw1 = "Subject: first\r\nFrom: from@localhost\r\n\r\nbody1\r\n";
        String raw2 = "Subject: second\r\nFrom: from@localhost\r\n\r\nbody2\r\n";
        MailFolder inbox = greenMail.getManagers().getImapHostManager().getFolder(user, "INBOX");
        inbox.store(GreenMailUtil.newMimeMessage(raw1));
        inbox.store(GreenMailUtil.newMimeMessage(raw2));

        // Session 1 marks message 1 deleted, then disconnects abnormally without QUIT.
        try (Pop3TestClient client = Pop3TestClient.connect(greenMail.getPop3())) {
            assertThat(client.readGreeting()).startsWith("+OK POP3 GreenMail Server v");
            assertThat(client.command("USER " + to)).isEqualTo("+OK");
            assertThat(client.command("PASS pwd")).isEqualTo("+OK");
            assertThat(client.command("DELE 1")).startsWith("+OK");
            assertThat(client.command("STAT")).isEqualTo("+OK 1 " + raw2.length());
            // Disconnect without sending QUIT (RFC 1939 §6: must not enter UPDATE state).
            client.shutdownOutput();
            assertThat(client.readLine()).isNull();
        }

        // Neither message may be deleted or flagged DELETED on the shared folder.
        List<StoredMessage> storedAfterDrop = inbox.getMessages();
        assertThat(storedAfterDrop).hasSize(2);
        assertThat(storedAfterDrop.get(0).isSet(Flags.Flag.DELETED)).isFalse();
        assertThat(storedAfterDrop.get(1).isSet(Flags.Flag.DELETED)).isFalse();

        // Session 2 sees both messages and QUITing without DELE leaves both intact.
        try (Pop3TestClient client = Pop3TestClient.connect(greenMail.getPop3())) {
            assertThat(client.readGreeting()).startsWith("+OK POP3 GreenMail Server v");
            assertThat(client.command("USER " + to)).isEqualTo("+OK");
            assertThat(client.command("PASS pwd")).isEqualTo("+OK");

            assertThat(client.command("STAT")).isEqualTo("+OK 2 " + (raw1.length() + raw2.length()));

            assertThat(client.command("LIST")).isEqualTo("+OK");
            assertThat(client.readMultiLineResponse())
                .containsExactly("1 " + raw1.length(), "2 " + raw2.length());

            assertThat(client.quit()).startsWith("+OK");
        }

        assertThat(inbox.getMessages()).hasSize(2);
    }

    @Test
    public void eofMidCommandDoesNotExecuteTruncatedCommandOrExpunge() throws Exception {
        String to = "test@localhost";
        GreenMailUser user = greenMail.setUser(to, "pwd");
        String raw = "Subject: first\r\nFrom: from@localhost\r\n\r\nbody\r\n";
        MailFolder inbox = greenMail.getManagers().getImapHostManager().getFolder(user, "INBOX");
        inbox.store(GreenMailUtil.newMimeMessage(raw));

        // 1) Truncated "QUIT" (no line terminator) and "QUIT\r" (missing LF) must not enter UPDATE state.
        for (String truncatedQuit : new String[]{"QUIT", "QUIT\r"}) {
            try (Pop3TestClient client = Pop3TestClient.connect(greenMail.getPop3())) {
                assertThat(client.readGreeting()).startsWith("+OK POP3 GreenMail Server v");
                assertThat(client.command("USER " + to)).isEqualTo("+OK");
                assertThat(client.command("PASS pwd")).isEqualTo("+OK");
                assertThat(client.command("DELE 1")).startsWith("+OK");

                // Send unterminated QUIT then close client output (RFC 1939 §3).
                client.sendRaw(truncatedQuit);
                client.shutdownOutput();
                assertThat(client.readLine()).isNull();
            }

            // Message must remain unexpunged and the maildrop lock must be released.
            assertThat(inbox.getMessages()).hasSize(1);
            assertThat(inbox.getMessages().get(0).isSet(Flags.Flag.DELETED)).isFalse();
        }

        // 2) Truncated AUTH continuation line before EOF closes cleanly without emitting -ERR.
        try (Pop3TestClient client = Pop3TestClient.connect(greenMail.getPop3())) {
            assertThat(client.readGreeting()).startsWith("+OK POP3 GreenMail Server v");
            assertThat(client.command("AUTH PLAIN")).isEqualTo(AuthCommand.CONTINUATION);
            client.sendRaw("dGVzdA");
            client.shutdownOutput();
            assertThat(client.readLine()).isNull();
        }

        // 3) Next session can acquire the lock and still sees the message intact.
        try (Pop3TestClient client = Pop3TestClient.connect(greenMail.getPop3())) {
            assertThat(client.readGreeting()).startsWith("+OK POP3 GreenMail Server v");
            assertThat(client.command("USER " + to)).isEqualTo("+OK");
            assertThat(client.command("PASS pwd")).isEqualTo("+OK");
            assertThat(client.command("STAT")).isEqualTo("+OK 1 " + raw.length());
            assertThat(client.quit()).startsWith("+OK");
        }
    }

    @Test
    public void deleFollowedByQuitExpungesOnlySessionDeletionsAndPreservesImapDeletedFlag() throws Exception {
        String to = "test@localhost";
        GreenMailUser user = greenMail.setUser(to, "pwd");
        String raw1 = "Subject: first\r\nFrom: from@localhost\r\n\r\nbody1\r\n";
        String raw2 = "Subject: second\r\nFrom: from@localhost\r\n\r\nbody2\r\n";
        MailFolder inbox = greenMail.getManagers().getImapHostManager().getFolder(user, "INBOX");
        inbox.store(GreenMailUtil.newMimeMessage(raw1));
        inbox.store(GreenMailUtil.newMimeMessage(raw2));

        // Simulate an IMAP session marking message 2 as \Deleted (not yet expunged).
        StoredMessage secondMessage = inbox.getMessages().get(1);
        secondMessage.setFlag(Flags.Flag.DELETED, true);
        long secondUid = secondMessage.getUid();

        try (Pop3TestClient client = Pop3TestClient.connect(greenMail.getPop3())) {
            assertThat(client.readGreeting()).startsWith("+OK POP3 GreenMail Server v");
            assertThat(client.command("USER " + to)).isEqualTo("+OK");
            assertThat(client.command("PASS pwd")).isEqualTo("+OK");

            // Both messages are visible in this POP3 session.
            assertThat(client.command("STAT")).isEqualTo("+OK 2 " + (raw1.length() + raw2.length()));

            // DELE 1 then RSET must not clear IMAP's \Deleted flag on message 2.
            assertThat(client.command("DELE 1")).startsWith("+OK");

            assertThat(client.command("LIST")).isEqualTo("+OK");
            assertThat(client.readMultiLineResponse()).containsExactly("2 " + raw2.length());

            assertThat(client.command("UIDL")).isEqualTo("+OK");
            assertThat(client.readMultiLineResponse()).containsExactly("2 " + secondUid);

            assertThat(client.command("RSET")).isEqualTo("+OK maildrop has 1 messages undeleted.");
            assertThat(secondMessage.isSet(Flags.Flag.DELETED)).isTrue();

            // DELE 1 then QUIT must expunge only message 1, leaving IMAP-flagged message 2 intact.
            assertThat(client.command("DELE 1")).startsWith("+OK");
            assertThat(client.quit()).startsWith("+OK");
        }

        List<StoredMessage> remaining = inbox.getMessages();
        assertThat(remaining).hasSize(1);
        assertThat(remaining.get(0).getUid()).isEqualTo(secondUid);
        assertThat(remaining.get(0).isSet(Flags.Flag.DELETED)).isTrue();
    }

    @Test
    public void maildropExclusiveLockRejectsConcurrentSessionWithInUse() throws Exception {
        String user1 = "user1@localhost";
        String user2 = "user2@localhost";
        greenMail.setUser(user1, "user1", "pwd1");
        greenMail.setUser(user2, "user2", "pwd2");
        String user1Plain = SaslTestUtil.plain("", "user1", "pwd1");

        try (Pop3TestClient client1 = Pop3TestClient.connect(greenMail.getPop3());
             Pop3TestClient client2 = Pop3TestClient.connect(greenMail.getPop3())) {
            assertThat(client1.readGreeting()).startsWith("+OK POP3 GreenMail Server v");
            assertThat(client2.readGreeting()).startsWith("+OK POP3 GreenMail Server v");

            // Session 1 acquires exclusive lock on user1's maildrop.
            assertThat(client1.command("USER user1")).isEqualTo("+OK");
            assertThat(client1.command("PASS pwd1")).isEqualTo("+OK");

            // Session 2 is rejected with -ERR [IN-USE] via PASS and AUTH PLAIN and stays in AUTHORIZATION state.
            assertThat(client2.command("USER user1")).isEqualTo("+OK");
            assertThat(client2.command("PASS pwd1")).startsWith("-ERR [IN-USE]");

            assertThat(client2.command("STAT")).startsWith("-ERR");
            assertThat(client2.command("AUTH PLAIN " + user1Plain)).startsWith("-ERR [IN-USE]");

            // Another user's maildrop is unaffected by user1's lock.
            try (Pop3TestClient client3 = Pop3TestClient.connect(greenMail.getPop3())) {
                assertThat(client3.readGreeting()).startsWith("+OK POP3 GreenMail Server v");
                assertThat(client3.command("USER user2")).isEqualTo("+OK");
                assertThat(client3.command("PASS pwd2")).isEqualTo("+OK");
                assertThat(client3.quit()).startsWith("+OK");
            }

            // Releasing session 1 via QUIT immediately frees the lock for session 2.
            assertThat(client1.quit()).startsWith("+OK");

            assertThat(client2.command("AUTH PLAIN " + user1Plain)).isEqualTo("+OK");
            assertThat(client2.command("STAT")).isEqualTo("+OK 0 0");
            assertThat(client2.quit()).startsWith("+OK");
        }
    }

    @Test
    public void abnormalDisconnectReleasesMaildropLock() throws Exception {
        greenMail.setUser("user@localhost", "user", "pwd");

        // Session 1 acquires lock then disconnects without QUIT.
        try (Pop3TestClient client = Pop3TestClient.connect(greenMail.getPop3())) {
            assertThat(client.readGreeting()).startsWith("+OK POP3 GreenMail Server v");
            assertThat(client.command("USER user")).isEqualTo("+OK");
            assertThat(client.command("PASS pwd")).isEqualTo("+OK");
            client.shutdownOutput();
            assertThat(client.readLine()).isNull();
        }

        // Session 2 can immediately acquire the lock once the server observed EOF and closed session 1.
        try (Pop3TestClient client = Pop3TestClient.connect(greenMail.getPop3())) {
            assertThat(client.readGreeting()).startsWith("+OK POP3 GreenMail Server v");
            assertThat(client.command("USER user")).isEqualTo("+OK");
            assertThat(client.command("PASS pwd")).isEqualTo("+OK");
            assertThat(client.quit()).startsWith("+OK");
        }
    }

    @Test
    public void sessionSnapshotIsolatesMidSessionArrivalsAndExternalExpunges() throws Exception {
        String to = "test@localhost";
        GreenMailUser user = greenMail.setUser(to, "pwd");
        String raw1 = "Subject: first\r\nFrom: from@localhost\r\n\r\nbody1\r\n";
        String raw2 = "Subject: second\r\nFrom: from@localhost\r\n\r\nbody2\r\n";
        String raw3 = "Subject: third\r\nFrom: from@localhost\r\n\r\nbody3\r\n";
        MailFolder inbox = greenMail.getManagers().getImapHostManager().getFolder(user, "INBOX");
        inbox.store(GreenMailUtil.newMimeMessage(raw1));
        inbox.store(GreenMailUtil.newMimeMessage(raw2));
        long uid1 = inbox.getMessages().get(0).getUid();
        long uid2 = inbox.getMessages().get(1).getUid();

        try (Pop3TestClient client = Pop3TestClient.connect(greenMail.getPop3())) {
            assertThat(client.readGreeting()).startsWith("+OK POP3 GreenMail Server v");
            assertThat(client.command("USER " + to)).isEqualTo("+OK");
            assertThat(client.command("PASS pwd")).isEqualTo("+OK");

            // While session 1 is in TRANSACTION state:
            // 1) A new message arrives (e.g. via SMTP).
            // 2) Message 1 is expunged externally (e.g. via IMAP).
            inbox.store(GreenMailUtil.newMimeMessage(raw3));
            inbox.getMessage(uid1).setFlag(Flags.Flag.DELETED, true);
            inbox.expunge();

            // RFC 1939 §§5, 8: session 1 still sees its original 2-message snapshot and stable MSNs.
            assertThat(client.command("STAT")).isEqualTo("+OK 2 " + (raw1.length() + raw2.length()));

            assertThat(client.command("LIST")).isEqualTo("+OK");
            assertThat(client.readMultiLineResponse())
                .containsExactly("1 " + raw1.length(), "2 " + raw2.length());

            assertThat(client.command("UIDL 2")).isEqualTo("+OK 2 " + uid2);
            assertThat(client.command("LIST 3")).isEqualTo("-ERR no such message");

            // DELE 2 must delete message 2 (uid2), NOT the newly arrived message 3.
            assertThat(client.command("DELE 2")).startsWith("+OK");
            assertThat(client.quit()).startsWith("+OK");
        }

        // Next session sees only message 3 (message 2 was expunged, message 3 was preserved).
        try (Pop3TestClient client = Pop3TestClient.connect(greenMail.getPop3())) {
            assertThat(client.readGreeting()).startsWith("+OK POP3 GreenMail Server v");
            assertThat(client.command("USER " + to)).isEqualTo("+OK");
            assertThat(client.command("PASS pwd")).isEqualTo("+OK");

            assertThat(client.command("STAT")).isEqualTo("+OK 1 " + raw3.length());
            assertThat(client.quit()).startsWith("+OK");
        }
    }

    @Test
    public void socketTimeoutSendsPop3ErrReleasesLockAndDoesNotExpunge() throws Exception {
        greenMail.getPop3().setClientSocketTimeout(150);
        String to = "test@localhost";
        GreenMailUser user = greenMail.setUser(to, "pwd");
        String raw = "Subject: s\r\nFrom: from@localhost\r\n\r\nbody\r\n";
        MailFolder inbox = greenMail.getManagers().getImapHostManager().getFolder(user, "INBOX");
        inbox.store(GreenMailUtil.newMimeMessage(raw));

        try (Pop3TestClient client = Pop3TestClient.connect(greenMail.getPop3())) {
            assertThat(client.readGreeting()).startsWith("+OK POP3 GreenMail Server v");
            assertThat(client.command("USER " + to)).isEqualTo("+OK");
            assertThat(client.command("PASS pwd")).isEqualTo("+OK");
            assertThat(client.command("DELE 1")).startsWith("+OK");

            // Remain idle until SO_TIMEOUT triggers; RFC 1939 §3 requires -ERR (not SMTP 421).
            String timeoutResponse = client.readLine();
            assertThat(timeoutResponse).startsWith("-ERR ").contains("SO_TIMEOUT: 150ms");
            assertThat(client.readLine()).isNull();
        }

        // Restore a normal timeout and verify lock was released and message was not expunged (RFC 1939 §6).
        greenMail.getPop3().setClientSocketTimeout(5000);
        try (Pop3TestClient client = Pop3TestClient.connect(greenMail.getPop3())) {
            assertThat(client.readGreeting()).startsWith("+OK POP3 GreenMail Server v");
            assertThat(client.command("USER " + to)).isEqualTo("+OK");
            assertThat(client.command("PASS pwd")).isEqualTo("+OK");
            assertThat(client.command("STAT")).isEqualTo("+OK 1 " + raw.length());
            assertThat(client.quit()).startsWith("+OK");
        }
    }

    @Test
    public void stateMachineRejectsCommandsInWrongStateApopAndQuitInAuthorization() throws Exception {
        String to = "test@localhost";
        greenMail.setUser(to, "pwd");

        // 1) AUTHORIZATION state: TRANSACTION-only commands rejected, APOP unsupported, QUIT closes cleanly.
        try (Pop3TestClient client = Pop3TestClient.connect(greenMail.getPop3())) {
            assertThat(client.readGreeting()).startsWith("+OK POP3 GreenMail Server v");

            String[][] authRejected = {
                {"STAT", "STAT"},
                {"LIST", "LIST"},
                {"LIST 1", "LIST"},
                {"RETR 1", "RETR"},
                {"DELE 1", "DELE"},
                {"TOP 1 0", "TOP"},
                {"UIDL", "UIDL"},
                {"UIDL 1", "UIDL"}
            };
            for (String[] entry : authRejected) {
                assertThat(client.command(entry[0]))
                    .as("AUTHORIZATION command '%s'", entry[0])
                    .isEqualTo("-ERR Command '" + entry[1] + "' not valid for this state");
            }

            // APOP returns -ERR APOP not supported and clears any pending USER.
            assertThat(client.command("USER " + to)).isEqualTo("+OK");
            assertThat(client.command("APOP " + to + " deadbeef")).isEqualTo("-ERR APOP not supported");
            assertThat(client.command("PASS pwd")).isEqualTo("-ERR USER required");

            // QUIT in AUTHORIZATION state succeeds and closes connection cleanly.
            assertThat(client.quit()).startsWith("+OK");
            assertThat(client.readLine()).isNull();
        }

        // 2) TRANSACTION state: AUTHORIZATION-only commands rejected.
        try (Pop3TestClient client = Pop3TestClient.connect(greenMail.getPop3())) {
            assertThat(client.readGreeting()).startsWith("+OK POP3 GreenMail Server v");
            assertThat(client.command("USER " + to)).isEqualTo("+OK");
            assertThat(client.command("PASS pwd")).isEqualTo("+OK");

            String[][] txRejected = {
                {"USER " + to, "USER"},
                {"PASS pwd", "PASS"},
                {"AUTH PLAIN " + SaslTestUtil.plain("", to, "pwd"), "AUTH"},
                {"APOP " + to + " deadbeef", "APOP"},
                {"STLS", "STLS"}
            };
            for (String[] entry : txRejected) {
                assertThat(client.command(entry[0]))
                    .as("TRANSACTION command '%s'", entry[0])
                    .isEqualTo("-ERR Command '" + entry[1] + "' not valid for this state");
            }
            assertThat(client.quit()).startsWith("+OK");
        }
    }
}
