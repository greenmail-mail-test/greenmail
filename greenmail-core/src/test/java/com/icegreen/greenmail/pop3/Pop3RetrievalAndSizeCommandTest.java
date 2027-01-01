package com.icegreen.greenmail.pop3;

import com.icegreen.greenmail.junit.GreenMailRule;
import com.icegreen.greenmail.store.MailFolder;
import com.icegreen.greenmail.test.Pop3TestClient;
import com.icegreen.greenmail.user.GreenMailUser;
import com.icegreen.greenmail.util.GreenMailUtil;
import com.icegreen.greenmail.util.ServerSetupTest;
import org.junit.Rule;
import org.junit.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

public class Pop3RetrievalAndSizeCommandTest {

    @Rule
    public final GreenMailRule greenMail = new GreenMailRule(ServerSetupTest.SMTP_POP3);

    @Test
    public void topByteStuffsLinesStartingWithDot() throws IOException {
        String to = "test@localhost";
        greenMail.setUser(to, "pwd");
        // Body with a bare "." line and a ".dot" line. RetrCommand already
        // byte-stuffs these per RFC 1939 §3; TOP must do the same or the
        // multi-line response terminates early at the first "." line.
        GreenMailUtil.sendTextEmail(to, "from@localhost", "s",
            "first\r\n.\r\n.dot\r\nlast", greenMail.getSmtp().getServerSetup());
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
}
