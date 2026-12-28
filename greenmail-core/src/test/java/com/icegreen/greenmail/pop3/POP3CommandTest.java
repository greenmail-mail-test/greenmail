package com.icegreen.greenmail.pop3;

import com.icegreen.greenmail.junit.GreenMailRule;
import com.icegreen.greenmail.pop3.commands.AuthCommand;
import com.icegreen.greenmail.store.MailFolder;
import com.icegreen.greenmail.store.StoredMessage;
import com.icegreen.greenmail.test.Pop3TestClient;
import com.icegreen.greenmail.test.SaslTestUtil;
import com.icegreen.greenmail.user.GreenMailUser;
import com.icegreen.greenmail.user.UserException;
import com.icegreen.greenmail.util.GreenMailUtil;
import com.icegreen.greenmail.util.ServerSetup;
import com.icegreen.greenmail.util.ServerSetupTest;
import jakarta.mail.Flags;
import org.junit.Rule;
import org.junit.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

public class POP3CommandTest {

    @Rule
    public final GreenMailRule greenMail = new GreenMailRule(
        new ServerSetup[]{ServerSetupTest.SMTP, ServerSetupTest.POP3});

    @Test
    public void authPlain() throws IOException, UserException {
        try (Pop3TestClient client = Pop3TestClient.connect(greenMail.getPop3())) {
            // No such user
            assertThat(client.readGreeting()).startsWith("+OK POP3 GreenMail Server v");
            assertThat(client.command("AUTH PLAIN dGVzdAB0ZXN0AHRlc3RwYXNz" /* test / test / testpass */))
                .isEqualTo("-ERR Authentication failed: User <test> doesn't exist");

            greenMail.getUserManager()
                .createUser("test@localhost", "test", "testpass");

            // Invalid base64
            assertThat(client.command("AUTH PLAIN dGVzdAB0ZXN0AHRlc3RwY"))
                .isEqualTo("-ERR Authentication failed, expected base64 encoding : Last unit does not have enough valid bits");

            // Valid base64 with wrong password
            assertThat(client.command("AUTH PLAIN " + SaslTestUtil.plain("test", "test", "wrongpass")))
                .isEqualTo("-ERR Authentication failed: Invalid password");

            // Successful auth
            assertThat(client.command("AUTH PLAIN dGVzdAB0ZXN0AHRlc3RwYXNz" /* test / test / testpass */))
                .isEqualTo("+OK");
            assertThat(client.quit()).startsWith("+OK");
        }
    }

    @Test
    public void authPlainWithContinuation() throws IOException, UserException {
        greenMail.getUserManager()
            .createUser("test@localhost", "test", "testpass");
        try (Pop3TestClient client = Pop3TestClient.connect(greenMail.getPop3())) {
            assertThat(client.readGreeting()).startsWith("+OK POP3 GreenMail Server v");
            assertThat(client.command("AUTH PLAIN")).isEqualTo(AuthCommand.CONTINUATION);
            assertThat(client.command("dGVzdAB0ZXN0AHRlc3RwYXNz" /* test / test / testpass */))
                .isEqualTo("+OK");
            assertThat(client.quit()).startsWith("+OK");
        }
    }

    @Test
    public void authDisabled() throws IOException {
        greenMail.getUserManager().setAuthRequired(false);
        try (Pop3TestClient client = Pop3TestClient.connect(greenMail.getPop3())) {
            assertThat(client.readGreeting()).startsWith("+OK POP3 GreenMail Server v");
            assertThat(client.command("USER blar@blar.com")).isEqualTo("+OK");
            assertThat(client.quit()).startsWith("+OK");
        }
    }

    @Test
    public void authEnabled() throws IOException {
        greenMail.getUserManager().setAuthRequired(true);
        try (Pop3TestClient client = Pop3TestClient.connect(greenMail.getPop3())) {
            assertThat(client.readGreeting()).startsWith("+OK POP3 GreenMail Server v");
            assertThat(client.command("USER blar@blar.com")).isNotEqualTo("+OK");
            assertThat(client.quit()).startsWith("+OK");
        }
    }

    @Test
    public void authPlainRejectsCrlfInUsername() throws IOException {
        // The AUTH initial-response is base64 decoded, so the decoded SASL fields can carry
        // bytes that the line-oriented POP3 reader would otherwise strip. A username (authcid)
        // with an embedded CRLF splits the "-ERR Authentication failed: User <...>" error into
        // several response lines and lets an attacker forge a "+OK" status line.
        String malicious = SaslTestUtil.plain("", "nouser\r\n+OK injected", "p");
        try (Pop3TestClient client = Pop3TestClient.connect(greenMail.getPop3())) {
            assertThat(client.readGreeting()).startsWith("+OK POP3 GreenMail Server v");

            assertThat(client.command("AUTH PLAIN " + malicious)).startsWith("-ERR");

            // The next line read must be the reply to the following command, not an injected line.
            assertThat(client.command("AUTH FOO")).startsWith("-ERR Required syntax: AUTH mechanism <FOO>");
            assertThat(client.quit()).startsWith("+OK");
        }
    }

    @Test
    public void authXoauth2RejectsCrlfInUsername() throws IOException {
        String malicious = SaslTestUtil.xoauth2("nouser\r\n+OK injected", "t");
        try (Pop3TestClient client = Pop3TestClient.connect(greenMail.getPop3())) {
            assertThat(client.readGreeting()).startsWith("+OK POP3 GreenMail Server v");

            assertThat(client.command("AUTH XOAUTH2 " + malicious)).startsWith("-ERR");

            assertThat(client.command("AUTH FOO")).startsWith("-ERR Required syntax: AUTH mechanism <FOO>");
            assertThat(client.quit()).startsWith("+OK");
        }
    }

    @Test
    public void topByteStuffsLinesStartingWithDot() throws IOException {
        String to = "test@localhost";
        greenMail.setUser(to, "pwd");
        // Body with a bare "." line and a ".dot" line. RetrCommand already
        // byte-stuffs these per RFC 1939 §3; TOP must do the same or the
        // multi-line response terminates early at the first "." line.
        GreenMailUtil.sendTextEmailTest(to, "from@localhost", "s",
            "first\r\n.\r\n.dot\r\nlast");
        assertThat(greenMail.waitForIncomingEmail(5000, 1)).isTrue();

        try (Pop3TestClient client = Pop3TestClient.connect(greenMail.getPop3())) {
            assertThat(client.readGreeting()).startsWith("+OK POP3 GreenMail Server v");
            client.login(to, "pwd");
            assertThat(client.command("TOP 1 99")).startsWith("+OK");

            List<String> lines = client.readMultiLineResponse();
            assertThat(lines).contains("..", "..dot", "last");
            assertThat(client.quit()).startsWith("+OK");
        }
    }

    @Test
    public void retrByteStuffsLinesEndingWithBareLf() throws Exception {
        String to = "test@localhost";
        GreenMailUser user = greenMail.setUser(to, "pwd");
        // A stored message can carry bare LF line endings (SMTP DATA and IMAP APPEND
        // write the body octets verbatim). RetrCommand only stuffed a leading "." that
        // was preceded by CRLF, so a "." line ended with a bare LF reached the client
        // unstuffed and terminated the multi-line RETR response at "first".
        MailFolder inbox = greenMail.getManagers().getImapHostManager().getFolder(user, "INBOX");
        inbox.store(GreenMailUtil.newMimeMessage(
            "Subject: s\r\nFrom: from@localhost\r\n\r\nfirst\n.\n.dot\nlast\n"));

        try (Pop3TestClient client = Pop3TestClient.connect(greenMail.getPop3())) {
            assertThat(client.readGreeting()).startsWith("+OK POP3 GreenMail Server v");
            client.login(to, "pwd");
            assertThat(client.command("RETR 1")).startsWith("+OK");

            List<String> lines = client.readMultiLineResponse();
            assertThat(lines).contains("..", "..dot", "last");
            assertThat(client.quit()).startsWith("+OK");
        }
    }

    @Test
    public void retrNormalizesBareLfAndBareCrToCrlfOnTheWire() throws Exception {
        String to = "test@localhost";
        GreenMailUser user = greenMail.setUser(to, "pwd");
        MailFolder inbox = greenMail.getManagers().getImapHostManager().getFolder(user, "INBOX");
        inbox.store(GreenMailUtil.newMimeMessage(
            "Subject: lf\r\nFrom: from@localhost\r\n\r\nfirst\n.\n.dot\nlast\n"));
        inbox.store(GreenMailUtil.newMimeMessage(
            "Subject: cr\r\nFrom: from@localhost\r\n\r\nfirst\r.\r.dot\rlast\r"));
        inbox.store(GreenMailUtil.newMimeMessage(
            "Subject: no-eol\r\nFrom: from@localhost\r\n\r\nfirst\n."));

        try (Pop3TestClient client = Pop3TestClient.connect(greenMail.getPop3())) {
            assertThat(client.readCrlfLine()).startsWith("+OK POP3 GreenMail Server v");
            client.sendLine("USER " + to);
            assertThat(client.readCrlfLine()).isEqualTo("+OK");
            client.sendLine("PASS pwd");
            assertThat(client.readCrlfLine()).isEqualTo("+OK");

            // RFC 1939 §§3, 11: every line on the wire must be CRLF-terminated and leading '.' byte-stuffed.
            client.sendLine("RETR 1");
            assertThat(client.readCrlfLine()).isEqualTo("+OK");
            String wire1 = client.readRawMultiLineBody();
            assertThat(wire1).isEqualTo(
                "Subject: lf\r\nFrom: from@localhost\r\n\r\nfirst\r\n..\r\n..dot\r\nlast\r\n.\r\n");

            client.sendLine("RETR 2");
            assertThat(client.readCrlfLine()).isEqualTo("+OK");
            String wire2 = client.readRawMultiLineBody();
            assertThat(wire2).isEqualTo(
                "Subject: cr\r\nFrom: from@localhost\r\n\r\nfirst\r\n..\r\n..dot\r\nlast\r\n.\r\n");

            client.sendLine("RETR 3");
            assertThat(client.readCrlfLine()).isEqualTo("+OK");
            String wire3 = client.readRawMultiLineBody();
            assertThat(wire3).isEqualTo(
                "Subject: no-eol\r\nFrom: from@localhost\r\n\r\nfirst\r\n..\r\n.\r\n");

            client.sendLine("QUIT");
            assertThat(client.readCrlfLine()).startsWith("+OK");
        }
    }

    @Test
    public void statListAndRetrMatchExactNormalizedUnstuffedOctetSizes() throws Exception {
        String to = "sizecheck@localhost";
        GreenMailUser user = greenMail.setUser(to, "pwd");
        MailFolder inbox = greenMail.getManagers().getImapHostManager().getFolder(user, "INBOX");

        // 1) Bare LF + dot-stuffed lines (4 bare LFs -> +4 octets; 2 stuffed dots NOT counted)
        inbox.store(GreenMailUtil.newMimeMessage(
            "Subject: lf\r\nFrom: from@localhost\r\n\r\nfirst\n.\n.dot\nlast\n"));
        // 2) Bare CR + trailing bare CR + dot-stuffed lines (4 bare CRs -> +4 octets)
        inbox.store(GreenMailUtil.newMimeMessage(
            "Subject: cr\r\nFrom: from@localhost\r\n\r\nfirst\r.\r.dot\rlast\r"));
        // 3) Missing trailing EOL + bare LF + leading dot (+1 for bare LF, +2 for appended CRLF)
        inbox.store(GreenMailUtil.newMimeMessage(
            "Subject: no-eol\r\nFrom: from@localhost\r\n\r\nfirst\n."));
        // 4) Consecutive bare CR before CRLF + 8-bit octets + missing trailing EOL
        inbox.store(GreenMailUtil.newMimeMessage(
            "Subject: mixed\r\nFrom: from@localhost\r\n\r\nh\u00e9llo\r\r\nworld"));
        // 5) Real SMTP-delivered message (SmtpConnection.readData strips trailing CRLF before '.')
        GreenMailUtil.sendTextEmail(to, "from@localhost", "smtp",
            "line1\r\n.\r\n.dot\r\nlast", greenMail.getSmtp().getServerSetup());
        assertThat(greenMail.waitForIncomingEmail(5000, 1)).isTrue();

        int messageCount = 5;
        int[] expectedStuffedDotLines = {2, 2, 1, 0, 2};

        try (Pop3TestClient client = Pop3TestClient.connect(greenMail.getPop3())) {
            assertThat(client.readCrlfLine()).startsWith("+OK POP3 GreenMail Server v");
            client.sendLine("USER " + to);
            assertThat(client.readCrlfLine()).isEqualTo("+OK");
            client.sendLine("PASS pwd");
            assertThat(client.readCrlfLine()).isEqualTo("+OK");

            // Retrieve each message via RETR and compute exact unstuffed octet count per RFC 1939 §§3, 11.
            long[] retrUnstuffedSizes = new long[messageCount];
            long expectedTotal = 0;
            for (int i = 1; i <= messageCount; i++) {
                client.sendLine("RETR " + i);
                assertThat(client.readCrlfLine()).isEqualTo("+OK");
                String wireWithTerminator = client.readRawMultiLineBody();
                String wirePayload = wireWithTerminator.substring(0, wireWithTerminator.length() - ".\r\n".length());
                String unstuffed = unstuffPop3Lines(wirePayload);
                retrUnstuffedSizes[i - 1] = unstuffed.length();
                expectedTotal += retrUnstuffedSizes[i - 1];

                // Verify byte-stuffed leading '.' characters were added on wire and stripped on unstuff.
                assertThat(wirePayload.length() - unstuffed.length())
                    .as("byte-stuffed dot count for message %d", i)
                    .isEqualTo(expectedStuffedDotLines[i - 1]);
            }

            // STAT must report the exact sum of CRLF-normalized, unstuffed octets.
            client.sendLine("STAT");
            assertThat(client.readCrlfLine()).isEqualTo("+OK " + messageCount + " " + expectedTotal);

            // LIST (multi-line) must match each message's exact unstuffed RETR octet count.
            client.sendLine("LIST");
            assertThat(client.readCrlfLine()).isEqualTo("+OK");
            for (int i = 1; i <= messageCount; i++) {
                assertThat(client.readCrlfLine()).isEqualTo(i + " " + retrUnstuffedSizes[i - 1]);
            }
            assertThat(client.readCrlfLine()).isEqualTo(".");

            // LIST <msg> (single-line) must match each message's exact unstuffed RETR octet count.
            for (int i = 1; i <= messageCount; i++) {
                client.sendLine("LIST " + i);
                assertThat(client.readCrlfLine()).isEqualTo("+OK " + i + " " + retrUnstuffedSizes[i - 1]);
            }

            // Deleting message 5 (SMTP message) reduces STAT by its exact POP3 octet size.
            client.sendLine("DELE 5");
            assertThat(client.readCrlfLine()).startsWith("+OK");
            client.sendLine("STAT");
            assertThat(client.readCrlfLine())
                .isEqualTo("+OK " + (messageCount - 1) + " " + (expectedTotal - retrUnstuffedSizes[4]));

            client.sendLine("QUIT");
            assertThat(client.readCrlfLine()).startsWith("+OK");
        }
    }

    private static String unstuffPop3Lines(String wirePayload) {
        StringBuilder out = new StringBuilder(wirePayload.length());
        int pos = 0;
        while (pos < wirePayload.length()) {
            int crlf = wirePayload.indexOf("\r\n", pos);
            assertThat(crlf).as("every POP3 line must end with CRLF").isGreaterThanOrEqualTo(0);
            String line = wirePayload.substring(pos, crlf);
            if (line.startsWith("..")) {
                out.append(line.substring(1));
            } else {
                out.append(line);
            }
            out.append("\r\n");
            pos = crlf + 2;
        }
        return out.toString();
    }

    @Test
    public void uidlWithMalformedMessageNumberReturnsErrWithoutClosingConnection() throws Exception {
        String to = "test@localhost";
        GreenMailUser user = greenMail.setUser(to, "pwd");
        // UIDL builds a MsgRangeFilter from the client supplied argument, which parses it with
        // Integer.parseInt / a range pattern. A non-numeric argument raises NumberFormatException and
        // a malformed range (e.g. "1:2:3") raises IllegalStateException. UidlCommand only caught
        // FolderException, so the unchecked exception escaped and Pop3Handler tore the connection down,
        // unlike its sibling commands (RETR/DELE/LIST/TOP) which answer -ERR and keep the connection.
        MailFolder inbox = greenMail.getManagers().getImapHostManager().getFolder(user, "INBOX");
        inbox.store(GreenMailUtil.newMimeMessage("Subject: s\r\nFrom: from@localhost\r\n\r\nbody\r\n"));

        try (Pop3TestClient client = Pop3TestClient.connect(greenMail.getPop3())) {
            assertThat(client.readGreeting()).startsWith("+OK POP3 GreenMail Server v");
            client.login(to, "pwd");

            assertThat(client.command("UIDL notanumber")).startsWith("-ERR");
            assertThat(client.command("UIDL 1:2:3")).startsWith("-ERR");

            // Connection is still usable, so a valid UIDL still resolves the message.
            assertThat(client.command("UIDL 1")).startsWith("+OK 1 ");
            assertThat(client.quit()).startsWith("+OK");
        }
    }

    @Test
    public void listAndStatReportWholeMessageSize() throws Exception {
        String to = "test@localhost";
        GreenMailUser user = greenMail.setUser(to, "pwd");
        String raw = "Subject: s\r\nFrom: from@localhost\r\n\r\nbody\r\n";
        MailFolder inbox = greenMail.getManagers().getImapHostManager().getFolder(user, "INBOX");
        inbox.store(GreenMailUtil.newMimeMessage(raw));
        inbox.store(GreenMailUtil.newMimeMessage(raw));

        try (Pop3TestClient client = Pop3TestClient.connect(greenMail.getPop3())) {
            assertThat(client.readGreeting()).startsWith("+OK POP3 GreenMail Server v");
            client.login(to, "pwd");

            assertThat(client.command("STAT")).isEqualTo("+OK 2 " + 2 * raw.length());
            assertThat(client.command("LIST 1")).isEqualTo("+OK 1 " + raw.length());
            assertThat(client.command("LIST")).isEqualTo("+OK");
            assertThat(client.readMultiLineResponse())
                .containsExactly("1 " + raw.length(), "2 " + raw.length());
            assertThat(client.quit()).startsWith("+OK");
        }
    }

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
    public void authSupportsCancelEqualsInitialResponseAndTrailingSpaceValidation() throws Exception {
        greenMail.getUserManager().createUser("test@localhost", "test", "testpass");
        String validPlain = SaslTestUtil.plain("", "test", "testpass");

        try (Pop3TestClient client = Pop3TestClient.connect(greenMail.getPop3())) {
            assertThat(client.readGreeting()).startsWith("+OK POP3 GreenMail Server v");

            // Missing mechanism must not echo client input
            assertThat(client.command("AUTH")).isEqualTo("-ERR Required syntax: AUTH mechanism [initial-response]");

            // Trailing spaces must be rejected
            assertThat(client.command("AUTH PLAIN ")).startsWith("-ERR Invalid syntax");
            assertThat(client.command("AUTH PLAIN " + validPlain + " ")).startsWith("-ERR Invalid syntax");

            // Cancel AUTH PLAIN continuation with "*" (RFC 5034 §4)
            assertThat(client.command("AUTH PLAIN")).isEqualTo(AuthCommand.CONTINUATION);
            assertThat(client.command("*")).isEqualTo("-ERR Authentication cancelled");

            // Cancel AUTH XOAUTH2 continuation with "*" (RFC 5034 §4)
            assertThat(client.command("AUTH XOAUTH2")).isEqualTo(AuthCommand.CONTINUATION);
            assertThat(client.command("*")).isEqualTo("-ERR Authentication cancelled");

            // "=" is a zero-length initial response (RFC 5034 §4), NOT a continuation prompt
            assertThat(client.command("AUTH PLAIN =")).startsWith("-ERR Authentication failed, expected PLAIN format");
            assertThat(client.command("AUTH XOAUTH2 =")).startsWith("-ERR Authentication failed, expected XOAUTH2 format");

            // Session remains synchronized and valid auth succeeds
            assertThat(client.command("AUTH PLAIN " + validPlain)).isEqualTo("+OK");
            assertThat(client.quit()).startsWith("+OK");
        }
    }

    @Test
    public void authPlainValidatesAuthzid() throws Exception {
        greenMail.getUserManager().createUser("test@localhost", "test", "testpass");
        String mismatchedAuthzid = SaslTestUtil.plain("other@localhost", "test", "testpass");
        String emailAuthzid = SaslTestUtil.plain("test@localhost", "test", "testpass");

        try (Pop3TestClient client = Pop3TestClient.connect(greenMail.getPop3())) {
            assertThat(client.readGreeting()).startsWith("+OK POP3 GreenMail Server v");

            // Mismatched authzid must be rejected without authenticating
            assertThat(client.command("AUTH PLAIN " + mismatchedAuthzid)).startsWith("-ERR Authentication failed");

            // Matching email authzid succeeds
            assertThat(client.command("AUTH PLAIN " + emailAuthzid)).isEqualTo("+OK");
            assertThat(client.quit()).startsWith("+OK");
        }
    }

    @Test
    public void authContinuationHandlesClientEofCleanly() throws Exception {
        try (Pop3TestClient client = Pop3TestClient.connect(greenMail.getPop3())) {
            assertThat(client.readGreeting()).startsWith("+OK POP3 GreenMail Server v");
            assertThat(client.command("AUTH PLAIN")).isEqualTo(AuthCommand.CONTINUATION);
            // Close without sending continuation line (EOF)
            client.shutdownOutput();
            assertThat(client.readLine()).isNull();
        }
    }

    @Test
    public void authAutoCreatesUserWhenAuthDisabled() throws Exception {
        greenMail.getUserManager().setAuthRequired(false);
        String plainPayload = SaslTestUtil.plain("", "newplain@localhost", "anypass");
        String xoauthPayload = SaslTestUtil.xoauth2("newxoauth@localhost", "anytoken");

        try (Pop3TestClient client = Pop3TestClient.connect(greenMail.getPop3())) {
            assertThat(client.readGreeting()).startsWith("+OK POP3 GreenMail Server v");
            assertThat(client.command("AUTH PLAIN " + plainPayload)).isEqualTo("+OK");
            assertThat(client.quit()).startsWith("+OK");
        }

        try (Pop3TestClient client = Pop3TestClient.connect(greenMail.getPop3())) {
            assertThat(client.readGreeting()).startsWith("+OK POP3 GreenMail Server v");
            assertThat(client.command("AUTH XOAUTH2 " + xoauthPayload)).isEqualTo("+OK");
            assertThat(client.quit()).startsWith("+OK");
        }
    }

    @Test
    public void authContinuationRejectsOversizedLineAndKeepsSessionSynced() throws Exception {
        greenMail.getUserManager().createUser("test@localhost", "test", "testpass");
        String oversized = "A".repeat(20000);
        String validPlain = SaslTestUtil.plain("", "test", "testpass");

        try (Pop3TestClient client = Pop3TestClient.connect(greenMail.getPop3())) {
            assertThat(client.readGreeting()).startsWith("+OK POP3 GreenMail Server v");

            assertThat(client.command("AUTH PLAIN")).isEqualTo(AuthCommand.CONTINUATION);
            assertThat(client.command(oversized)).isEqualTo("-ERR Authentication response too long");

            // Session must stay synchronized for subsequent authentication
            assertThat(client.command("AUTH PLAIN " + validPlain)).isEqualTo("+OK");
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
    public void messageNumberCommandsRequireStrictPositiveIntegers() throws Exception {
        String to = "test@localhost";
        GreenMailUser user = greenMail.setUser(to, "pwd");
        String raw = "Subject: s\r\nFrom: from@localhost\r\n\r\nbody\r\n";
        MailFolder inbox = greenMail.getManagers().getImapHostManager().getFolder(user, "INBOX");
        inbox.store(GreenMailUtil.newMimeMessage(raw));

        String[] invalidNumbers = {
            "0", "01", "-1", "+1", "1:1", "1:*", "*:*", "abc", "99999999999999999999", "\u0661"
        };

        try (Pop3TestClient client = Pop3TestClient.connect(greenMail.getPop3(), StandardCharsets.UTF_8)) {
            assertThat(client.readGreeting()).startsWith("+OK POP3 GreenMail Server v");
            assertThat(client.command("USER " + to)).isEqualTo("+OK");
            assertThat(client.command("PASS pwd")).isEqualTo("+OK");

            for (String invalid : invalidNumbers) {
                assertThat(client.command("LIST " + invalid))
                    .as("LIST %s", invalid).isEqualTo("-ERR invalid message number");
                assertThat(client.command("UIDL " + invalid))
                    .as("UIDL %s", invalid).isEqualTo("-ERR invalid message number");
                assertThat(client.command("RETR " + invalid))
                    .as("RETR %s", invalid).isEqualTo("-ERR invalid message number");
                assertThat(client.command("TOP " + invalid + " 1"))
                    .as("TOP %s 1", invalid).isEqualTo("-ERR invalid message number");
                assertThat(client.command("DELE " + invalid))
                    .as("DELE %s", invalid).isEqualTo("-ERR invalid message number");
            }

            // Missing, trailing-space, and extra arguments must be rejected cleanly.
            String[] badSyntax = {
                "LIST ", "LIST 1 2", "UIDL ", "UIDL 1 2",
                "RETR", "RETR ", "RETR 1 2",
                "DELE", "DELE ", "DELE 1 2",
                "TOP", "TOP 1", "TOP 1 0 extra"
            };
            for (String cmd : badSyntax) {
                assertThat(client.command(cmd)).as("Command '%s'", cmd).startsWith("-ERR");
            }

            // Out-of-range positive integer returns -ERR no such message.
            for (String cmd : new String[]{"LIST 99", "UIDL 99", "RETR 99", "TOP 99 1", "DELE 99"}) {
                assertThat(client.command(cmd)).as("Command '%s'", cmd).isEqualTo("-ERR no such message");
            }

            // Session remains usable and valid canonical message number succeeds.
            assertThat(client.command("LIST 1")).isEqualTo("+OK 1 " + raw.length());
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
    public void authContinuationSocketTimeoutSendsPop3ErrAndClosesConnection() throws Exception {
        greenMail.getPop3().setClientSocketTimeout(150);
        try {
            // 1) Timeout waiting for AUTH PLAIN continuation line sends -ERR and closes cleanly.
            try (Pop3TestClient client = Pop3TestClient.connect(greenMail.getPop3())) {
                assertThat(client.readGreeting()).startsWith("+OK POP3 GreenMail Server v");
                assertThat(client.command("AUTH PLAIN")).isEqualTo(AuthCommand.CONTINUATION);

                String timeoutResponse = client.readLine();
                assertThat(timeoutResponse).startsWith("-ERR ").contains("SO_TIMEOUT: 150ms");
                assertThat(client.readLine()).isNull();
            }

            // 2) Timeout waiting for AUTH LOGIN password continuation sends -ERR and closes cleanly.
            try (Pop3TestClient client = Pop3TestClient.connect(greenMail.getPop3())) {
                assertThat(client.readGreeting()).startsWith("+OK POP3 GreenMail Server v");
                assertThat(client.command("AUTH LOGIN " + SaslTestUtil.base64("user")))
                    .isEqualTo(AuthCommand.LOGIN_PASSWORD_CHALLENGE);

                String timeoutResponse = client.readLine();
                assertThat(timeoutResponse).startsWith("-ERR ").contains("SO_TIMEOUT: 150ms");
                assertThat(client.readLine()).isNull();
            }
        } finally {
            greenMail.getPop3().setClientSocketTimeout(5000);
        }
    }

    @Test
    public void emptyAndWhitespaceLinesReturnErrWithoutClosingConnection() throws Exception {
        String to = "test@localhost";
        greenMail.setUser(to, "pwd");

        try (Pop3TestClient client = Pop3TestClient.connect(greenMail.getPop3())) {
            assertThat(client.readGreeting()).startsWith("+OK POP3 GreenMail Server v");

            // RFC 1939 §3: empty, whitespace-only, and leading-space lines must return -ERR without dropping session.
            assertThat(client.command("")).isEqualTo("-ERR Invalid command");
            assertThat(client.command("   ")).isEqualTo("-ERR Invalid command");
            assertThat(client.command("\t")).isEqualTo("-ERR Invalid command");
            assertThat(client.command(" USER " + to)).isEqualTo("-ERR Invalid command");
            assertThat(client.command("UNKNOWNCMD")).isEqualTo("-ERR Command 'UNKNOWNCMD' not recognized");

            // Connection stays alive and can authenticate and execute commands in TRANSACTION state.
            assertThat(client.command("USER " + to)).isEqualTo("+OK");
            assertThat(client.command("PASS pwd")).isEqualTo("+OK");

            assertThat(client.command("")).isEqualTo("-ERR Invalid command");
            assertThat(client.command("   ")).isEqualTo("-ERR Invalid command");
            assertThat(client.command("STAT")).isEqualTo("+OK 0 0");
            assertThat(client.quit()).startsWith("+OK");
        }
    }

    @Test
    public void passSupportsPasswordsWithSpacesAndValidatesSyntax() throws Exception {
        String to = "spaces@localhost";
        String passwordWithSpaces = "my secret  pass ";
        greenMail.setUser(to, to, passwordWithSpaces);

        try (Pop3TestClient client = Pop3TestClient.connect(greenMail.getPop3())) {
            assertThat(client.readGreeting()).startsWith("+OK POP3 GreenMail Server v");

            // PASS before USER must be rejected.
            assertThat(client.command("PASS anything")).isEqualTo("-ERR USER required");

            assertThat(client.command("USER " + to)).isEqualTo("+OK");

            // Missing password must be rejected with accurate syntax message.
            assertThat(client.command("PASS")).isEqualTo("-ERR Required syntax: PASS <password>");

            assertThat(client.command("USER " + to)).isEqualTo("+OK");
            assertThat(client.command("PASS ")).isEqualTo("-ERR Required syntax: PASS <password>");

            // Truncated prefix before the first space must NOT authenticate.
            assertThat(client.command("USER " + to)).isEqualTo("+OK");
            assertThat(client.command("PASS my")).startsWith("-ERR Authentication failed");

            // Full password containing internal, consecutive, and trailing spaces succeeds (RFC 1939 §7).
            assertThat(client.command("USER " + to)).isEqualTo("+OK");
            assertThat(client.command("PASS " + passwordWithSpaces)).isEqualTo("+OK");

            assertThat(client.command("STAT")).isEqualTo("+OK 0 0");
            assertThat(client.quit()).startsWith("+OK");
        }
    }

    @Test
    public void retrAndTopPreserveTrailingWhitespaceBlankLinesAndHeaderSeparator() throws Exception {
        String to = "test@localhost";
        GreenMailUser user = greenMail.setUser(to, "pwd");
        String withTrailing = "Subject: trailing\r\nFrom: from@localhost\r\n\r\nline1   \r\n   \r\n\r\n";
        String emptyBody = "Subject: empty\r\nFrom: from@localhost\r\n\r\n";
        MailFolder inbox = greenMail.getManagers().getImapHostManager().getFolder(user, "INBOX");
        inbox.store(GreenMailUtil.newMimeMessage(withTrailing));
        inbox.store(GreenMailUtil.newMimeMessage(emptyBody));

        try (Pop3TestClient client = Pop3TestClient.connect(greenMail.getPop3())) {
            assertThat(client.readGreeting()).startsWith("+OK POP3 GreenMail Server v");
            assertThat(client.command("USER " + to)).isEqualTo("+OK");
            assertThat(client.command("PASS pwd")).isEqualTo("+OK");

            // LIST sizes match exact raw byte counts.
            assertThat(client.command("LIST 1")).isEqualTo("+OK 1 " + withTrailing.length());
            assertThat(client.command("LIST 2")).isEqualTo("+OK 2 " + emptyBody.length());

            // RETR 1 preserves trailing spaces and trailing blank lines verbatim (matching LIST size).
            assertThat(client.command("RETR 1")).startsWith("+OK");
            assertThat(client.readRawMultiLineBody()).isEqualTo(withTrailing + ".\r\n");

            // RETR 2 preserves the blank line separating headers from the empty body.
            assertThat(client.command("RETR 2")).startsWith("+OK");
            assertThat(client.readMultiLineResponse())
                .containsExactly("Subject: empty", "From: from@localhost", "");

            // TOP 1 10 preserves trailing whitespace and trailing blank lines.
            assertThat(client.command("TOP 1 10")).startsWith("+OK");
            assertThat(client.readMultiLineResponse())
                .containsExactly("Subject: trailing", "From: from@localhost", "", "line1   ", "   ", "");

            // TOP 1 0 returns only headers and separating blank line; TOP 1 1 returns 1 body line.
            assertThat(client.command("TOP 1 0")).startsWith("+OK");
            assertThat(client.readMultiLineResponse())
                .containsExactly("Subject: trailing", "From: from@localhost", "");

            assertThat(client.command("TOP 1 1")).startsWith("+OK");
            assertThat(client.readMultiLineResponse())
                .containsExactly("Subject: trailing", "From: from@localhost", "", "line1   ");

            // TOP 2 0 on empty-body message still emits the blank separator line (RFC 1939 §7).
            assertThat(client.command("TOP 2 0")).startsWith("+OK");
            assertThat(client.readMultiLineResponse())
                .containsExactly("Subject: empty", "From: from@localhost", "");

            assertThat(client.quit()).startsWith("+OK");
        }
    }

    @Test
    public void capaAdvertisesStlsOnlyInAuthorizationStateWhenAvailable() throws Exception {
        String to = "test@localhost";
        greenMail.setUser(to, "pwd");

        try (Pop3TestClient client = Pop3TestClient.connect(greenMail.getPop3())) {
            assertThat(client.readGreeting()).startsWith("+OK POP3 GreenMail Server v");

            // RFC 2595 §4: STLS is advertised in AUTHORIZATION state when STARTTLS is enabled and not yet active.
            List<String> authCaps = client.capa();
            assertThat(authCaps).contains("STLS", "UIDL", "TOP", "USER");

            // Authenticate over plaintext to enter TRANSACTION state.
            assertThat(client.command("USER " + to)).isEqualTo("+OK");
            assertThat(client.command("PASS pwd")).isEqualTo("+OK");

            // RFC 2595 §4: STLS is only valid in AUTHORIZATION state and must not be advertised in TRANSACTION state.
            List<String> txCaps = client.capa();
            assertThat(txCaps).doesNotContain("STLS");
            assertThat(txCaps).contains("UIDL", "TOP", "USER");
            assertThat(client.quit()).startsWith("+OK");
        }

        // When STARTTLS is disabled, STLS must not be advertised even in AUTHORIZATION state.
        greenMail.getPop3().getServerSetup().setStartTlsEnabled(false);
        try (Pop3TestClient client = Pop3TestClient.connect(greenMail.getPop3())) {
            assertThat(client.readGreeting()).startsWith("+OK POP3 GreenMail Server v");
            List<String> disabledCaps = client.capa();
            assertThat(disabledCaps).doesNotContain("STLS");
            assertThat(client.quit()).startsWith("+OK");
        }
    }

    @Test
    public void topRejectsNegativeAndInvalidLineCounts() throws Exception {
        String to = "test@localhost";
        GreenMailUser user = greenMail.setUser(to, "pwd");
        MailFolder inbox = greenMail.getManagers().getImapHostManager().getFolder(user, "INBOX");
        inbox.store(GreenMailUtil.newMimeMessage("Subject: s\r\nFrom: from@localhost\r\n\r\nline1\r\nline2\r\n"));

        String[] invalidLineCounts = {
            "-1", "-0", "+0", "+1", "00", "01", "abc", "", "99999999999999999999", "\u0661"
        };

        try (Pop3TestClient client = Pop3TestClient.connect(greenMail.getPop3(), StandardCharsets.UTF_8)) {
            assertThat(client.readGreeting()).startsWith("+OK POP3 GreenMail Server v");
            assertThat(client.command("USER " + to)).isEqualTo("+OK");
            assertThat(client.command("PASS pwd")).isEqualTo("+OK");

            // RFC 1939 §7: TOP line count must be a non-negative integer.
            for (String invalid : invalidLineCounts) {
                assertThat(client.command("TOP 1 " + invalid))
                    .as("TOP 1 %s", invalid).isEqualTo("-ERR invalid line count");
            }

            // Session remains usable and valid 0 / positive line counts succeed.
            assertThat(client.command("TOP 1 0")).startsWith("+OK");
            assertThat(client.readMultiLineResponse())
                .containsExactly("Subject: s", "From: from@localhost", "");
            assertThat(client.quit()).startsWith("+OK");
        }
    }

    @Test
    public void passRequiresImmediatelyPrecedingSuccessfulUser() throws Exception {
        String to = "alice@localhost";
        greenMail.setUser(to, "alice", "secret");

        try (Pop3TestClient client = Pop3TestClient.connect(greenMail.getPop3())) {
            assertThat(client.readGreeting()).startsWith("+OK POP3 GreenMail Server v");

            // 1) Failed PASS clears pending USER; retrying PASS directly must be rejected.
            assertThat(client.command("USER alice")).isEqualTo("+OK");
            assertThat(client.command("PASS wrong")).startsWith("-ERR Authentication failed");
            assertThat(client.command("PASS secret")).isEqualTo("-ERR USER required");

            // 2) Failed USER (unknown user or syntax error) clears previously selected USER.
            assertThat(client.command("USER alice")).isEqualTo("+OK");
            assertThat(client.command("USER nonexistent")).startsWith("-ERR");
            assertThat(client.command("PASS secret")).isEqualTo("-ERR USER required");

            assertThat(client.command("USER alice")).isEqualTo("+OK");
            assertThat(client.command("USER")).isEqualTo("-ERR Required syntax: USER <username>");
            assertThat(client.command("PASS secret")).isEqualTo("-ERR USER required");

            // 3) Intervening commands (CAPA, failed AUTH, unknown command) clear pending USER.
            assertThat(client.command("USER alice")).isEqualTo("+OK");
            client.capa();
            assertThat(client.command("PASS secret")).isEqualTo("-ERR USER required");

            assertThat(client.command("USER alice")).isEqualTo("+OK");
            assertThat(client.command("AUTH PLAIN " + SaslTestUtil.plain("", "unknown", "pwd")))
                .startsWith("-ERR Authentication failed");
            assertThat(client.command("PASS secret")).isEqualTo("-ERR USER required");

            assertThat(client.command("USER alice")).isEqualTo("+OK");
            assertThat(client.command("UNKNOWNCMD")).startsWith("-ERR");
            assertThat(client.command("PASS secret")).isEqualTo("-ERR USER required");

            // 4) Re-issuing USER immediately followed by PASS succeeds.
            assertThat(client.command("USER alice")).isEqualTo("+OK");
            assertThat(client.command("PASS secret")).isEqualTo("+OK");
            assertThat(client.quit()).startsWith("+OK");
        }
    }

    @Test
    public void authXoauth2FailureHandlingAndContinuation() throws Exception {
        greenMail.getUserManager().createUser("oauth@localhost", "oauth@localhost", "valid-token");
        String malformedPayload = SaslTestUtil.base64("user=oauth@localhost");
        String blankUser = SaslTestUtil.xoauth2("   ", "valid-token");
        String unknownUser = SaslTestUtil.xoauth2("nobody@localhost", "valid-token");
        String wrongToken = SaslTestUtil.xoauth2("oauth@localhost", "wrong-token");
        String validToken = SaslTestUtil.xoauth2("oauth@localhost", "valid-token");

        try (Pop3TestClient client = Pop3TestClient.connect(greenMail.getPop3())) {
            assertThat(client.readGreeting()).startsWith("+OK POP3 GreenMail Server v");

            // Undecodable base64: direct -ERR (RFC 5034 §4).
            assertThat(client.command("AUTH XOAUTH2 !!!not-base64!!!"))
                .startsWith("-ERR Authentication failed, expected base64 encoding");

            // Malformed XOAUTH2 payload: direct -ERR.
            assertThat(client.command("AUTH XOAUTH2 " + malformedPayload))
                .startsWith("-ERR Authentication failed, expected XOAUTH2 format");

            // Blank username: direct -ERR.
            assertThat(client.command("AUTH XOAUTH2 " + blankUser))
                .isEqualTo("-ERR Authentication failed: empty username");

            // Unknown user and wrong token: direct -ERR (keeps session synchronized and compatible with Angus Mail).
            assertThat(client.command("AUTH XOAUTH2 " + unknownUser))
                .startsWith("-ERR Authentication failed");
            assertThat(client.command("AUTH XOAUTH2 " + wrongToken))
                .startsWith("-ERR Authentication failed");

            // Two-step continuation with valid credentials succeeds.
            assertThat(client.command("AUTH XOAUTH2")).isEqualTo(AuthCommand.CONTINUATION);
            assertThat(client.command(validToken)).isEqualTo("+OK");
            assertThat(client.quit()).startsWith("+OK");
        }
    }

    @Test
    public void authPlainRejectsBlankUsernameEvenWhenAuthDisabled() throws Exception {
        greenMail.getUserManager().setAuthRequired(false);
        String blankAuthcid = SaslTestUtil.plain("", "   ", "anypass");

        try (Pop3TestClient client = Pop3TestClient.connect(greenMail.getPop3())) {
            assertThat(client.readGreeting()).startsWith("+OK POP3 GreenMail Server v");
            assertThat(client.command("AUTH PLAIN " + blankAuthcid))
                .isEqualTo("-ERR Authentication failed: empty username");
            assertThat(client.quit()).startsWith("+OK");
        }
    }

    @Test
    public void authRejectsMalformedUtf8InBase64Payloads() throws Exception {
        greenMail.getUserManager().createUser("utf8@localhost", "utf8", "pwd");
        // Valid Base64 wrapping invalid UTF-8 bytes (0xFF, 0xFE)
        String invalidUtf8Plain = SaslTestUtil.base64(
            new byte[]{0, 'u', 't', 'f', '8', (byte) 0xFF, 0, 'p', 'w', 'd'});
        String invalidUtf8Bytes = SaslTestUtil.base64(new byte[]{(byte) 0xFF, (byte) 0xFE});

        try (Pop3TestClient client = Pop3TestClient.connect(greenMail.getPop3())) {
            assertThat(client.readGreeting()).startsWith("+OK POP3 GreenMail Server v");

            assertThat(client.command("AUTH PLAIN " + invalidUtf8Plain))
                .contains("-ERR Authentication failed").contains("Invalid UTF-8 encoding");
            assertThat(client.command("AUTH LOGIN " + invalidUtf8Bytes))
                .contains("-ERR Authentication failed").contains("Invalid UTF-8 encoding");
            assertThat(client.command("AUTH XOAUTH2 " + invalidUtf8Bytes))
                .contains("-ERR Authentication failed").contains("Invalid UTF-8 encoding");
            assertThat(client.command("AUTH OAUTHBEARER " + invalidUtf8Bytes))
                .contains("-ERR Authentication failed").contains("Invalid UTF-8 encoding");

            // Session remains synchronized and valid auth succeeds.
            assertThat(client.command("AUTH PLAIN " + SaslTestUtil.plain("", "utf8", "pwd"))).isEqualTo("+OK");
            assertThat(client.quit()).startsWith("+OK");
        }
    }

    @Test
    public void noArgCommandsRejectTrailingArgumentsAndSpaces() throws Exception {
        String to = "test@localhost";
        GreenMailUser user = greenMail.setUser(to, "pwd");
        MailFolder inbox = greenMail.getManagers().getImapHostManager().getFolder(user, "INBOX");
        inbox.store(GreenMailUtil.newMimeMessage("Subject: s\r\nFrom: f@localhost\r\n\r\nbody\r\n"));

        try (Pop3TestClient client = Pop3TestClient.connect(greenMail.getPop3())) {
            assertThat(client.readGreeting()).startsWith("+OK POP3 GreenMail Server v");

            // AUTHORIZATION state no-arg commands: CAPA, STLS, QUIT.
            assertThat(client.command("CAPA extra")).isEqualTo("-ERR Required syntax: CAPA");
            assertThat(client.command("CAPA ")).isEqualTo("-ERR Required syntax: CAPA");

            assertThat(client.command("STLS extra")).isEqualTo("-ERR Required syntax: STLS");
            assertThat(client.command("STLS ")).isEqualTo("-ERR Required syntax: STLS");

            // Rejected QUIT must not close the connection.
            assertThat(client.command("QUIT extra")).isEqualTo("-ERR Required syntax: QUIT");

            // Authenticate to TRANSACTION state.
            assertThat(client.command("USER " + to)).isEqualTo("+OK");
            assertThat(client.command("PASS pwd")).isEqualTo("+OK");

            assertThat(client.command("DELE 1")).startsWith("+OK");

            // TRANSACTION state no-arg commands: STAT, NOOP, RSET, CAPA, QUIT.
            assertThat(client.command("STAT extra")).isEqualTo("-ERR Required syntax: STAT");
            assertThat(client.command("STAT ")).isEqualTo("-ERR Required syntax: STAT");

            assertThat(client.command("NOOP extra")).isEqualTo("-ERR Required syntax: NOOP");
            assertThat(client.command("NOOP ")).isEqualTo("-ERR Required syntax: NOOP");

            // Rejected RSET must not undelete message 1.
            assertThat(client.command("RSET extra")).isEqualTo("-ERR Required syntax: RSET");
            assertThat(client.command("RSET ")).isEqualTo("-ERR Required syntax: RSET");
            assertThat(client.command("STAT")).isEqualTo("+OK 0 0");

            assertThat(client.command("CAPA extra")).isEqualTo("-ERR Required syntax: CAPA");

            // Rejected QUIT must not expunge message 1 or close the connection.
            assertThat(client.command("QUIT ")).isEqualTo("-ERR Required syntax: QUIT");
            assertThat(inbox.getMessages()).hasSize(1);

            // Valid RSET and QUIT still succeed.
            assertThat(client.command("RSET")).isEqualTo("+OK maildrop has 1 messages undeleted.");
            assertThat(client.quit()).startsWith("+OK");
        }

        assertThat(inbox.getMessages()).hasSize(1);
    }

    @Test
    public void oversizedCommandLineReturnsErrAndKeepsSessionSynced() throws Exception {
        String to = "test@localhost";
        greenMail.setUser(to, "pwd");
        String oversized = "NOOP " + "A".repeat(Pop3Handler.MAX_COMMAND_LINE_LENGTH + 5000);

        try (Pop3TestClient client = Pop3TestClient.connect(greenMail.getPop3())) {
            assertThat(client.readGreeting()).startsWith("+OK POP3 GreenMail Server v");

            // Oversized line after USER clears pending USER and keeps stream synchronized.
            assertThat(client.command("USER " + to)).isEqualTo("+OK");
            assertThat(client.command(oversized)).isEqualTo("-ERR Command line too long");
            assertThat(client.command("PASS pwd")).isEqualTo("-ERR USER required");

            // Normal login succeeds on the same connection.
            assertThat(client.command("USER " + to)).isEqualTo("+OK");
            assertThat(client.command("PASS pwd")).isEqualTo("+OK");

            // Oversized line in TRANSACTION state is rejected and drained cleanly.
            assertThat(client.command(oversized)).isEqualTo("-ERR Command line too long");
            assertThat(client.command("STAT")).isEqualTo("+OK 0 0");
            assertThat(client.quit()).startsWith("+OK");
        }
    }

    @Test
    public void eightBitIso88591PasswordDecodesExplicitly() throws Exception {
        String to = "latin1@localhost";
        String latin1Password = "pässwörd";
        greenMail.setUser(to, to, latin1Password);

        try (Pop3TestClient client = Pop3TestClient.connect(greenMail.getPop3(), StandardCharsets.ISO_8859_1)) {
            assertThat(client.readGreeting()).startsWith("+OK POP3 GreenMail Server v");
            assertThat(client.command("USER " + to)).isEqualTo("+OK");
            assertThat(client.command("PASS " + latin1Password)).isEqualTo("+OK");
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

    @Test
    public void stlsHidesStlsFromCapaAndResetsPendingUser() throws Exception {
        String to = "stls@localhost";
        greenMail.setUser(to, "pwd");

        try (Pop3TestClient client = Pop3TestClient.connect(greenMail.getPop3())) {
            assertThat(client.readGreeting()).startsWith("+OK POP3 GreenMail Server v");

            // Pre-STLS CAPA advertises STLS.
            assertThat(client.capa()).contains("STLS");

            // Select USER before STLS, then upgrade to TLS.
            assertThat(client.command("USER " + to)).isEqualTo("+OK");
            assertThat(client.command("STLS")).startsWith("+OK");

            client.upgradeToTls();

            // Post-STLS CAPA must omit STLS (RFC 2595 §4).
            List<String> postTlsCaps = client.capa();
            assertThat(postTlsCaps).doesNotContain("STLS");
            assertThat(postTlsCaps).contains("UIDL", "TOP", "USER");

            // Pre-STLS USER must have been cleared by STLS, so PASS without re-issuing USER fails.
            assertThat(client.command("PASS pwd")).isEqualTo("-ERR USER required");

            // Re-authenticating over TLS succeeds.
            assertThat(client.command("USER " + to)).isEqualTo("+OK");
            assertThat(client.command("PASS pwd")).isEqualTo("+OK");
            assertThat(client.quit()).startsWith("+OK");
        }
    }

    @Test
    public void capaAdvertisesRespCodesInAuthorizationAndTransactionStates() throws Exception {
        String to = "test@localhost";
        greenMail.setUser(to, "pwd");

        try (Pop3TestClient client = Pop3TestClient.connect(greenMail.getPop3())) {
            assertThat(client.readGreeting()).startsWith("+OK POP3 GreenMail Server v");

            // RFC 2449 §§6.4, 8: RESP-CODES must be advertised in AUTHORIZATION state when
            // extended response codes such as [IN-USE] are emitted.
            assertThat(client.capa()).contains("RESP-CODES");

            assertThat(client.command("USER " + to)).isEqualTo("+OK");
            assertThat(client.command("PASS pwd")).isEqualTo("+OK");

            // RFC 2449 §6.4: RESP-CODES is announced in both AUTHORIZATION and TRANSACTION states.
            assertThat(client.capa()).contains("RESP-CODES");
            assertThat(client.quit()).startsWith("+OK");
        }
    }

    @Test
    public void capaAdvertisesAllSupportedSaslMechanisms() throws Exception {
        try (Pop3TestClient client = Pop3TestClient.connect(greenMail.getPop3())) {
            assertThat(client.readGreeting()).startsWith("+OK POP3 GreenMail Server v");
            assertThat(client.capa()).contains("SASL PLAIN LOGIN XOAUTH2 OAUTHBEARER");
            assertThat(client.quit()).startsWith("+OK");
        }
    }

    @Test
    public void authLoginContinuationInitialResponseValidationAndErrors() throws Exception {
        greenMail.getUserManager().createUser("login@localhost", "loginuser", "loginpass");
        String userB64 = SaslTestUtil.base64("loginuser");
        String passB64 = SaslTestUtil.base64("loginpass");
        String wrongPassB64 = SaslTestUtil.base64("wrongpass");
        String unknownUserB64 = SaslTestUtil.base64("nobody");
        String blankUserB64 = SaslTestUtil.base64("   ");
        String crlfUserB64 = SaslTestUtil.base64("loginuser\r\n+OK injected");
        String crlfPassB64 = SaslTestUtil.base64("loginpass\r\n+OK injected");

        // Error and validation cases + two-step login success
        try (Pop3TestClient client = Pop3TestClient.connect(greenMail.getPop3())) {
            assertThat(client.readGreeting()).startsWith("+OK POP3 GreenMail Server v");

            // Cancel at username prompt
            assertThat(client.command("AUTH LOGIN")).isEqualTo(AuthCommand.LOGIN_USERNAME_CHALLENGE);
            assertThat(client.command("*")).isEqualTo("-ERR Authentication cancelled");

            // Cancel at password prompt
            assertThat(client.command("AUTH LOGIN " + userB64)).isEqualTo(AuthCommand.LOGIN_PASSWORD_CHALLENGE);
            assertThat(client.command("*")).isEqualTo("-ERR Authentication cancelled");

            // Undecodable base64 username
            assertThat(client.command("AUTH LOGIN !!!bad!!!"))
                .startsWith("-ERR Authentication failed, expected base64 encoding");

            // Undecodable base64 password
            assertThat(client.command("AUTH LOGIN " + userB64)).isEqualTo(AuthCommand.LOGIN_PASSWORD_CHALLENGE);
            assertThat(client.command("!!!bad!!!"))
                .startsWith("-ERR Authentication failed, expected base64 encoding");

            // Empty initial response ("="), empty continuation, blank username, and CR/LF injection
            // in username are rejected immediately without prompting for a password.
            assertThat(client.command("AUTH LOGIN =")).isEqualTo("-ERR Authentication failed: invalid credentials");

            assertThat(client.command("AUTH LOGIN")).isEqualTo(AuthCommand.LOGIN_USERNAME_CHALLENGE);
            assertThat(client.command("")).isEqualTo("-ERR Authentication failed: invalid credentials");

            assertThat(client.command("AUTH LOGIN " + blankUserB64))
                .isEqualTo("-ERR Authentication failed: invalid credentials");
            assertThat(client.command("AUTH LOGIN " + crlfUserB64))
                .isEqualTo("-ERR Authentication failed: invalid credentials");

            assertThat(client.command("AUTH LOGIN " + userB64)).isEqualTo(AuthCommand.LOGIN_PASSWORD_CHALLENGE);
            assertThat(client.command(crlfPassB64)).isEqualTo("-ERR Authentication failed: invalid credentials");

            // Unknown user and wrong password rejected
            assertThat(client.command("AUTH LOGIN " + unknownUserB64)).isEqualTo(AuthCommand.LOGIN_PASSWORD_CHALLENGE);
            assertThat(client.command(passB64)).startsWith("-ERR Authentication failed");

            assertThat(client.command("AUTH LOGIN " + userB64)).isEqualTo(AuthCommand.LOGIN_PASSWORD_CHALLENGE);
            assertThat(client.command(wrongPassB64)).isEqualTo("-ERR Authentication failed: Invalid password");

            // Valid two-step AUTH LOGIN succeeds
            assertThat(client.command("AUTH LOGIN")).isEqualTo(AuthCommand.LOGIN_USERNAME_CHALLENGE);
            assertThat(client.command(userB64)).isEqualTo(AuthCommand.LOGIN_PASSWORD_CHALLENGE);
            assertThat(client.command(passB64)).isEqualTo("+OK");
            assertThat(client.command("STAT")).isEqualTo("+OK 0 0");
            assertThat(client.quit()).startsWith("+OK");
        }

        // Valid initial-response AUTH LOGIN succeeds
        try (Pop3TestClient client = Pop3TestClient.connect(greenMail.getPop3())) {
            assertThat(client.readGreeting()).startsWith("+OK POP3 GreenMail Server v");
            assertThat(client.command("AUTH LOGIN " + userB64)).isEqualTo(AuthCommand.LOGIN_PASSWORD_CHALLENGE);
            assertThat(client.command(passB64)).isEqualTo("+OK");
            assertThat(client.quit()).startsWith("+OK");
        }

        // Auto-creates user when authentication is disabled
        greenMail.getUserManager().setAuthRequired(false);
        try (Pop3TestClient client = Pop3TestClient.connect(greenMail.getPop3())) {
            assertThat(client.readGreeting()).startsWith("+OK POP3 GreenMail Server v");
            assertThat(client.command("AUTH LOGIN " + SaslTestUtil.base64("autologin@localhost")))
                .isEqualTo(AuthCommand.LOGIN_PASSWORD_CHALLENGE);
            assertThat(client.command(SaslTestUtil.base64("anypass"))).isEqualTo("+OK");
            assertThat(client.quit()).startsWith("+OK");
        }
    }

    @Test
    public void authOAuthBearerSuccessContinuationAndRfc7628ErrorChallengeFlow() throws Exception {
        greenMail.getUserManager().createUser("bearer@localhost", "bearer@localhost", "valid-token");
        String validPayload = SaslTestUtil.oauthBearer("bearer@localhost", "localhost", 3110, "valid-token");
        String wrongTokenPayload = SaslTestUtil.oauthBearer("bearer@localhost", "wrong-token");
        String unknownUserPayload = SaslTestUtil.oauthBearer("nobody@localhost", "valid-token");
        String blankUserPayload = SaslTestUtil.oauthBearer("   ", "valid-token");
        String malformedPayload = SaslTestUtil.base64("n,a=bearer@localhost,\u0001");
        String dummyAck = "AQ==";

        // Error challenge flows + initial-response success
        try (Pop3TestClient client = Pop3TestClient.connect(greenMail.getPop3())) {
            assertThat(client.readGreeting()).startsWith("+OK POP3 GreenMail Server v");

            // Undecodable base64: direct -ERR without error challenge (RFC 5034 §4).
            assertThat(client.command("AUTH OAUTHBEARER !!!not-base64!!!"))
                .startsWith("-ERR Authentication failed, expected base64 encoding");

            // "=" empty initial response: RFC 7628 JSON error challenge -> AQ== -> -ERR.
            assertThat(client.command("AUTH OAUTHBEARER =")).isEqualTo(AuthCommand.OAUTHBEARER_ERROR_CHALLENGE);
            assertThat(client.command(dummyAck))
                .startsWith("-ERR Authentication failed, expected OAUTHBEARER format");

            // Malformed payload: JSON error challenge -> AQ== -> -ERR.
            assertThat(client.command("AUTH OAUTHBEARER " + malformedPayload))
                .isEqualTo(AuthCommand.OAUTHBEARER_ERROR_CHALLENGE);
            assertThat(client.command(dummyAck))
                .startsWith("-ERR Authentication failed, expected OAUTHBEARER format");

            // Blank username: JSON error challenge -> AQ== -> -ERR.
            assertThat(client.command("AUTH OAUTHBEARER " + blankUserPayload))
                .isEqualTo(AuthCommand.OAUTHBEARER_ERROR_CHALLENGE);
            assertThat(client.command(dummyAck))
                .isEqualTo("-ERR Authentication failed: empty username");

            // Unknown user: JSON error challenge -> AQ== -> -ERR.
            assertThat(client.command("AUTH OAUTHBEARER " + unknownUserPayload))
                .isEqualTo(AuthCommand.OAUTHBEARER_ERROR_CHALLENGE);
            assertThat(client.command(dummyAck)).startsWith("-ERR Authentication failed");

            // Wrong token: JSON error challenge -> AQ== -> -ERR.
            assertThat(client.command("AUTH OAUTHBEARER " + wrongTokenPayload))
                .isEqualTo(AuthCommand.OAUTHBEARER_ERROR_CHALLENGE);
            assertThat(client.command(dummyAck)).isEqualTo("-ERR Authentication failed: Invalid password");

            // Cancel during error challenge with "*".
            assertThat(client.command("AUTH OAUTHBEARER " + wrongTokenPayload))
                .isEqualTo(AuthCommand.OAUTHBEARER_ERROR_CHALLENGE);
            assertThat(client.command("*")).isEqualTo("-ERR Authentication cancelled");

            // Invalid base64 acknowledgement during error challenge.
            assertThat(client.command("AUTH OAUTHBEARER " + wrongTokenPayload))
                .isEqualTo(AuthCommand.OAUTHBEARER_ERROR_CHALLENGE);
            assertThat(client.command("!!!bad-ack!!!"))
                .startsWith("-ERR Authentication failed, expected base64 encoding");

            // Non-%x01 valid base64 acknowledgement during error challenge (RFC 7628 §3.2.2).
            assertThat(client.command("AUTH OAUTHBEARER " + wrongTokenPayload))
                .isEqualTo(AuthCommand.OAUTHBEARER_ERROR_CHALLENGE);
            assertThat(client.command(SaslTestUtil.base64("not-ctrl-a")))
                .isEqualTo("-ERR Authentication failed, expected OAUTHBEARER error acknowledgement");

            // Valid initial-response AUTH OAUTHBEARER succeeds.
            assertThat(client.command("AUTH OAUTHBEARER " + validPayload)).isEqualTo("+OK");
            assertThat(client.command("STAT")).isEqualTo("+OK 0 0");
            assertThat(client.quit()).startsWith("+OK");
        }

        // Valid initial-response AUTH OAUTHBEARER with multiple SP after "Bearer" (RFC 7628 §3.1) succeeds.
        String multiSpacePayload = SaslTestUtil.base64(
            "n,a=bearer@localhost,\u0001auth=Bearer   valid-token\u0001\u0001");
        try (Pop3TestClient client = Pop3TestClient.connect(greenMail.getPop3())) {
            assertThat(client.readGreeting()).startsWith("+OK POP3 GreenMail Server v");
            assertThat(client.command("AUTH OAUTHBEARER " + multiSpacePayload)).isEqualTo("+OK");
            assertThat(client.quit()).startsWith("+OK");
        }

        // Two-step continuation AUTH OAUTHBEARER + [IN-USE] lock contention while active
        try (Pop3TestClient client1 = Pop3TestClient.connect(greenMail.getPop3())) {
            assertThat(client1.readGreeting()).startsWith("+OK POP3 GreenMail Server v");
            assertThat(client1.command("AUTH OAUTHBEARER")).isEqualTo(AuthCommand.CONTINUATION);
            assertThat(client1.command(validPayload)).isEqualTo("+OK");

            // Concurrent OAUTHBEARER login gets direct -ERR [IN-USE] (not invalid_token challenge).
            try (Pop3TestClient client2 = Pop3TestClient.connect(greenMail.getPop3())) {
                assertThat(client2.readGreeting()).startsWith("+OK POP3 GreenMail Server v");
                assertThat(client2.command("AUTH OAUTHBEARER " + validPayload)).startsWith("-ERR [IN-USE]");
                assertThat(client2.quit()).startsWith("+OK");
            }

            assertThat(client1.quit()).startsWith("+OK");
        }

        // Auto-creates user when authentication is disabled
        greenMail.getUserManager().setAuthRequired(false);
        String autoPayload = SaslTestUtil.base64("n,a=autobearer@localhost,\u0001auth=Bearer   anytoken\u0001\u0001");
        try (Pop3TestClient client = Pop3TestClient.connect(greenMail.getPop3())) {
            assertThat(client.readGreeting()).startsWith("+OK POP3 GreenMail Server v");
            assertThat(client.command("AUTH OAUTHBEARER " + autoPayload)).isEqualTo("+OK");
            assertThat(client.quit()).startsWith("+OK");
        }
    }

    @Test
    public void errResponsesAreSanitizedAndCappedAt512Octets() throws Exception {
        greenMail.getUserManager().setAuthRequired(true);
        String longToken = "X".repeat(1000);
        String longUserWithControls = "user\u0007\t\u007F" + "u".repeat(1000);

        try (Pop3TestClient client = Pop3TestClient.connect(greenMail.getPop3())) {
            assertThat(client.readCrlfLine()).startsWith("+OK POP3 GreenMail Server v");

            // 1) Oversized unrecognized command
            client.sendLine(longToken);
            String resp = client.readCrlfLine();
            assertValidErrLine(resp);
            assertThat(resp.length()).isEqualTo(Pop3Connection.MAX_STATUS_LINE_LENGTH);
            assertThat(resp).startsWith("-ERR Command 'XXXX");

            // 2) Unrecognized command with NUL, TAB, BEL, DEL
            client.sendLine("FOO\u0000\t\u0007\u007FBAR");
            resp = client.readCrlfLine();
            assertValidErrLine(resp);
            assertThat(resp).isEqualTo("-ERR Command 'FOOBAR' not recognized");

            // 3) Oversized unsupported AUTH mechanism with control characters
            client.sendLine("AUTH MECH\u0000\t" + longToken);
            resp = client.readCrlfLine();
            assertValidErrLine(resp);
            assertThat(resp.length()).isEqualTo(Pop3Connection.MAX_STATUS_LINE_LENGTH);
            assertThat(resp).startsWith("-ERR Required syntax: AUTH mechanism <MECHXXXX");

            // 4) Oversized unknown printable-ASCII USER argument
            client.sendLine("USER user" + "u".repeat(1000));
            resp = client.readCrlfLine();
            assertValidErrLine(resp);
            assertThat(resp.length()).isEqualTo(Pop3Connection.MAX_STATUS_LINE_LENGTH);
            assertThat(resp).startsWith("-ERR Unable to find or create user 'useruuuu");

            // 5) Oversized unknown username in AUTH PLAIN (with control chars)
            client.sendLine("AUTH PLAIN " + SaslTestUtil.plain("", longUserWithControls, "pwd"));
            resp = client.readCrlfLine();
            assertValidErrLine(resp);
            assertThat(resp.length()).isEqualTo(Pop3Connection.MAX_STATUS_LINE_LENGTH);
            assertThat(resp).startsWith("-ERR Authentication failed: User <useruuuu");

            // 6) Oversized unknown username in AUTH LOGIN (with NUL and TAB)
            client.sendLine("AUTH LOGIN " + SaslTestUtil.base64("login\u0000\t" + "u".repeat(1000)));
            assertThat(client.readCrlfLine()).isEqualTo(AuthCommand.LOGIN_PASSWORD_CHALLENGE);
            client.sendLine(SaslTestUtil.base64("pwd"));
            resp = client.readCrlfLine();
            assertValidErrLine(resp);
            assertThat(resp.length()).isEqualTo(Pop3Connection.MAX_STATUS_LINE_LENGTH);
            assertThat(resp).startsWith("-ERR Authentication failed: User <loginuuuu");

            // 7) Oversized unknown username in AUTH XOAUTH2 (with control chars)
            client.sendLine("AUTH XOAUTH2 " + SaslTestUtil.xoauth2(longUserWithControls, "tok"));
            resp = client.readCrlfLine();
            assertValidErrLine(resp);
            assertThat(resp.length()).isEqualTo(Pop3Connection.MAX_STATUS_LINE_LENGTH);
            assertThat(resp).startsWith("-ERR Authentication failed: User <useruuuu");

            // 8) Oversized unknown username in AUTH OAUTHBEARER (via failOAuthBearer)
            client.sendLine("AUTH OAUTHBEARER " + SaslTestUtil.oauthBearer(longUserWithControls, "tok"));
            assertThat(client.readCrlfLine()).isEqualTo(AuthCommand.OAUTHBEARER_ERROR_CHALLENGE);
            client.sendLine(SaslTestUtil.base64("\u0001"));
            resp = client.readCrlfLine();
            assertValidErrLine(resp);
            assertThat(resp.length()).isEqualTo(Pop3Connection.MAX_STATUS_LINE_LENGTH);
            assertThat(resp).startsWith("-ERR Authentication failed: User <useruuuu");

            // Session remains cleanly synchronized
            client.sendLine("QUIT");
            assertThat(client.readCrlfLine()).startsWith("+OK");
        }
    }

    @Test
    public void userRejectsWhitespaceControlAndNonAsciiUsernames() throws Exception {
        String[] invalidUsernames = {
            "",
            " ",
            "\t",
            "\t\t",
            "\u000B",
            "\u000C",
            "\u0000",
            "\u0007",
            "\u001F",
            "\u007F",
            "\talice",
            "alice\t",
            "ali\u0000ce",
            "alice\u007F",
            "\u0080",
            "\u00A0",
            "user\u00FC"
        };

        // When authRequired == false, invalid USER arguments must be rejected and must never auto-create users.
        greenMail.getUserManager().setAuthRequired(false);
        try (Pop3TestClient client = Pop3TestClient.connect(greenMail.getPop3(), StandardCharsets.ISO_8859_1)) {
            assertThat(client.readCrlfLine()).startsWith("+OK POP3 GreenMail Server v");

            for (String invalid : invalidUsernames) {
                client.sendLine("USER " + invalid);
                assertThat(client.readCrlfLine())
                    .as("USER with invalid username (len=%d)", invalid.length())
                    .isEqualTo("-ERR Required syntax: USER <username>");
            }

            assertThat(greenMail.getUserManager().listUser()).isEmpty();

            // Boundary printable non-whitespace US-ASCII (0x21 '!' and 0x7E '~') is accepted.
            String validBoundaryUser = "!valid~@localhost";
            client.sendLine("USER " + validBoundaryUser);
            assertThat(client.readCrlfLine()).isEqualTo("+OK");

            client.sendLine("PASS anypass");
            assertThat(client.readCrlfLine()).isEqualTo("+OK");

            client.sendLine("QUIT");
            assertThat(client.readCrlfLine()).startsWith("+OK");
        }
        assertThat(greenMail.getUserManager().getUser("!valid~@localhost")).isNotNull();

        // When authRequired == true, invalid USER arguments must also be rejected and clear pending USER.
        greenMail.getUserManager().setAuthRequired(true);
        greenMail.setUser("alice@localhost", "alice", "secret");
        try (Pop3TestClient client = Pop3TestClient.connect(greenMail.getPop3(), StandardCharsets.ISO_8859_1)) {
            assertThat(client.readCrlfLine()).startsWith("+OK POP3 GreenMail Server v");

            for (String invalid : invalidUsernames) {
                client.sendLine("USER " + invalid);
                assertThat(client.readCrlfLine())
                    .as("USER with invalid username (authRequired=true, len=%d)", invalid.length())
                    .isEqualTo("-ERR Required syntax: USER <username>");
            }

            // Invalid USER after a valid USER clears the pending user so PASS is rejected.
            client.sendLine("USER alice");
            assertThat(client.readCrlfLine()).isEqualTo("+OK");
            client.sendLine("USER \t");
            assertThat(client.readCrlfLine()).isEqualTo("-ERR Required syntax: USER <username>");
            client.sendLine("PASS secret");
            assertThat(client.readCrlfLine()).isEqualTo("-ERR USER required");

            client.sendLine("QUIT");
            assertThat(client.readCrlfLine()).startsWith("+OK");
        }
    }

    private static void assertValidErrLine(String line) {
        assertThat(line).startsWith("-ERR");
        // RFC 1939 §3, RFC 2449 §4: max 512 octets including CRLF (510 octets before CRLF).
        assertThat(line.length()).isLessThanOrEqualTo(Pop3Connection.MAX_STATUS_LINE_LENGTH);
        for (int i = 0; i < line.length(); i++) {
            char c = line.charAt(i);
            assertThat(c).as("character at index %d", i).isBetween((char) 0x20, (char) 0x7E);
        }
    }
}
