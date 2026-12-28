package com.icegreen.greenmail.pop3;

import com.icegreen.greenmail.junit.GreenMailRule;
import com.icegreen.greenmail.pop3.commands.AuthCommand;
import com.icegreen.greenmail.store.MailFolder;
import com.icegreen.greenmail.store.StoredMessage;
import com.icegreen.greenmail.user.GreenMailUser;
import com.icegreen.greenmail.user.UserException;
import com.icegreen.greenmail.util.DummySSLSocketFactory;
import com.icegreen.greenmail.util.GreenMailUtil;
import com.icegreen.greenmail.util.ServerSetup;
import com.icegreen.greenmail.util.ServerSetupTest;
import jakarta.mail.Flags;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;

import javax.net.ssl.SSLSocket;
import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

public class POP3CommandTest {
    private static final String CRLF = "\r\n";

    @Rule
    public final GreenMailRule greenMail = new GreenMailRule(
        new ServerSetup[]{ServerSetupTest.SMTP, ServerSetupTest.POP3});

    private int port;
    private String hostAddress;

    @Before
    public void setUp() {
        hostAddress = greenMail.getPop3().getBindTo();
        port = greenMail.getPop3().getPort();
    }

    @FunctionalInterface
    public interface ConnectionHandler {
        void apply(PrintStream printStream, BufferedReader reader) throws IOException;
    }

    private void withConnection(ConnectionHandler handler) throws IOException {
        try (Socket socket = new Socket(hostAddress, port)) {
            assertThat(socket.isConnected()).isTrue();
            try (PrintStream printStream = new PrintStream(socket.getOutputStream());
                 final BufferedReader reader = new BufferedReader(new InputStreamReader(socket.getInputStream()))) {
                handler.apply(printStream, reader);
                // Gracefully close connection
                printStream.print("QUIT"+ CRLF);
            }
        }
    }

    @Test
    public void authPlain() throws IOException {
        withConnection((printStream, reader) -> {
            // No such user
            assertThat(reader.readLine()).startsWith("+OK POP3 GreenMail Server v");
            printStream.print("AUTH PLAIN dGVzdAB0ZXN0AHRlc3RwYXNz" + CRLF /* test / test / testpass */);
            assertThat(reader.readLine()).isEqualTo("-ERR Authentication failed: User <test> doesn't exist");

            try {
                greenMail.getUserManager()
                        .createUser("test@localhost", "test", "testpass");
            } catch (UserException e) {
                throw new IllegalStateException(e);
            }

            // Invalid base64
            printStream.print("AUTH PLAIN dGVzdAB0ZXN0AHRlc3RwY" + CRLF);
            assertThat(reader.readLine()).isEqualTo("-ERR Authentication failed, expected base64 encoding : Last unit does not have enough valid bits");

            // Valid base64 with wrong password
            printStream.print("AUTH PLAIN " + base64("test\u0000test\u0000wrongpass") + CRLF);
            assertThat(reader.readLine()).isEqualTo("-ERR Authentication failed: Invalid password");

            // Successful auth
            printStream.print("AUTH PLAIN dGVzdAB0ZXN0AHRlc3RwYXNz" + CRLF /* test / test / testpass */);
            assertThat(reader.readLine()).isEqualTo("+OK");
        });
    }

    @Test
    public void authPlainWithContinuation() throws IOException, UserException {
        greenMail.getUserManager()
                .createUser("test@localhost", "test", "testpass");
        withConnection((printStream, reader) -> {
            assertThat(reader.readLine()).startsWith("+OK POP3 GreenMail Server v");
            printStream.print("AUTH PLAIN" + CRLF /* test / test / testpass */);
            assertThat(reader.readLine()).isEqualTo(AuthCommand.CONTINUATION);
            printStream.print("dGVzdAB0ZXN0AHRlc3RwYXNz" + CRLF /* test / test / <invalid> */);
            assertThat(reader.readLine()).isEqualTo("+OK");
        });
    }

    @Test
    public void authDisabled() throws IOException {
        greenMail.getUserManager().setAuthRequired(false);
        withConnection((printStream, reader) -> {
            assertThat(reader.readLine()).startsWith("+OK POP3 GreenMail Server v");
            printStream.print("USER blar@blar.com" + CRLF);
            assertThat(reader.readLine()).isEqualTo("+OK");
        });
    }

    @Test
    public void authEnabled() throws IOException {
        greenMail.getUserManager().setAuthRequired(true);
        withConnection((printStream, reader) -> {
            assertThat(reader.readLine()).startsWith("+OK POP3 GreenMail Server v");
            printStream.print("USER blar@blar.com" + CRLF);
            assertThat(reader.readLine()).isNotEqualTo("+OK");
        });
    }

    @Test
    public void authPlainRejectsCrlfInUsername() throws IOException {
        // The AUTH initial-response is base64 decoded, so the decoded SASL fields can carry
        // bytes that the line-oriented POP3 reader would otherwise strip. A username (authcid)
        // with an embedded CRLF splits the "-ERR Authentication failed: User <...>" error into
        // several response lines and lets an attacker forge a "+OK" status line.
        String nul = String.valueOf((char) 0);
        String crlf = "" + (char) 13 + (char) 10;
        String malicious = base64(nul + "nouser" + crlf + "+OK injected" + nul + "p");
        withConnection((printStream, reader) -> {
            assertThat(reader.readLine()).startsWith("+OK POP3 GreenMail Server v");

            printStream.print("AUTH PLAIN " + malicious + CRLF);
            assertThat(reader.readLine()).startsWith("-ERR");

            // The next line read must be the reply to the following command, not an injected line.
            printStream.print("AUTH FOO" + CRLF);
            assertThat(reader.readLine()).startsWith("-ERR Required syntax: AUTH mechanism <FOO>");
        });
    }

    @Test
    public void authXoauth2RejectsCrlfInUsername() throws IOException {
        String ctrlA = String.valueOf((char) 1);
        String crlf = "" + (char) 13 + (char) 10;
        String malicious = base64("user=nouser" + crlf + "+OK injected" + ctrlA + "auth=Bearer t" + ctrlA + ctrlA);
        withConnection((printStream, reader) -> {
            assertThat(reader.readLine()).startsWith("+OK POP3 GreenMail Server v");

            printStream.print("AUTH XOAUTH2 " + malicious + CRLF);
            assertThat(reader.readLine()).startsWith("-ERR");

            printStream.print("AUTH FOO" + CRLF);
            assertThat(reader.readLine()).startsWith("-ERR Required syntax: AUTH mechanism <FOO>");
        });
    }

    private static String base64(String value) {
        return Base64.getEncoder().encodeToString(value.getBytes(StandardCharsets.UTF_8));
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

        withConnection((printStream, reader) -> {
            assertThat(reader.readLine()).startsWith("+OK POP3 GreenMail Server v");
            printStream.print("USER " + to + CRLF);
            assertThat(reader.readLine()).startsWith("+OK");
            printStream.print("PASS pwd" + CRLF);
            assertThat(reader.readLine()).startsWith("+OK");
            printStream.print("TOP 1 99" + CRLF);
            assertThat(reader.readLine()).startsWith("+OK");

            List<String> lines = new ArrayList<>();
            String line;
            while ((line = reader.readLine()) != null && !".".equals(line)) {
                lines.add(line);
            }
            assertThat(line).isEqualTo(".");
            assertThat(lines).contains("..", "..dot", "last");
        });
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

        withConnection((printStream, reader) -> {
            assertThat(reader.readLine()).startsWith("+OK POP3 GreenMail Server v");
            printStream.print("USER " + to + CRLF);
            assertThat(reader.readLine()).startsWith("+OK");
            printStream.print("PASS pwd" + CRLF);
            assertThat(reader.readLine()).startsWith("+OK");
            printStream.print("RETR 1" + CRLF);
            assertThat(reader.readLine()).startsWith("+OK");

            List<String> lines = new ArrayList<>();
            String line;
            while ((line = reader.readLine()) != null && !".".equals(line)) {
                lines.add(line);
            }
            assertThat(line).isEqualTo(".");
            assertThat(lines).contains("..", "..dot", "last");
        });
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

        try (Socket socket = new Socket(hostAddress, port);
             PrintStream out = new PrintStream(socket.getOutputStream(), false, StandardCharsets.ISO_8859_1);
             InputStream in = socket.getInputStream()) {
            assertThat(readCrlfLine(in)).startsWith("+OK POP3 GreenMail Server v");
            out.print("USER " + to + CRLF);
            out.flush();
            assertThat(readCrlfLine(in)).isEqualTo("+OK");
            out.print("PASS pwd" + CRLF);
            out.flush();
            assertThat(readCrlfLine(in)).isEqualTo("+OK");

            // RFC 1939 §§3, 11: every line on the wire must be CRLF-terminated and leading '.' byte-stuffed.
            out.print("RETR 1" + CRLF);
            out.flush();
            assertThat(readCrlfLine(in)).isEqualTo("+OK");
            String wire1 = readRawMultiLineBody(in);
            assertThat(wire1).isEqualTo(
                "Subject: lf\r\nFrom: from@localhost\r\n\r\nfirst\r\n..\r\n..dot\r\nlast\r\n.\r\n");

            out.print("RETR 2" + CRLF);
            out.flush();
            assertThat(readCrlfLine(in)).isEqualTo("+OK");
            String wire2 = readRawMultiLineBody(in);
            assertThat(wire2).isEqualTo(
                "Subject: cr\r\nFrom: from@localhost\r\n\r\nfirst\r\n..\r\n..dot\r\nlast\r\n.\r\n");

            out.print("RETR 3" + CRLF);
            out.flush();
            assertThat(readCrlfLine(in)).isEqualTo("+OK");
            String wire3 = readRawMultiLineBody(in);
            assertThat(wire3).isEqualTo(
                "Subject: no-eol\r\nFrom: from@localhost\r\n\r\nfirst\r\n..\r\n.\r\n");

            out.print("QUIT" + CRLF);
            out.flush();
            assertThat(readCrlfLine(in)).startsWith("+OK");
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

        try (Socket socket = new Socket(hostAddress, port);
             PrintStream out = new PrintStream(socket.getOutputStream(), false, StandardCharsets.ISO_8859_1);
             InputStream in = socket.getInputStream()) {
            assertThat(readCrlfLine(in)).startsWith("+OK POP3 GreenMail Server v");
            out.print("USER " + to + CRLF);
            out.flush();
            assertThat(readCrlfLine(in)).isEqualTo("+OK");
            out.print("PASS pwd" + CRLF);
            out.flush();
            assertThat(readCrlfLine(in)).isEqualTo("+OK");

            // Retrieve each message via RETR and compute exact unstuffed octet count per RFC 1939 §§3, 11.
            long[] retrUnstuffedSizes = new long[messageCount];
            long expectedTotal = 0;
            for (int i = 1; i <= messageCount; i++) {
                out.print("RETR " + i + CRLF);
                out.flush();
                assertThat(readCrlfLine(in)).isEqualTo("+OK");
                String wireWithTerminator = readRawMultiLineBody(in);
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
            out.print("STAT" + CRLF);
            out.flush();
            assertThat(readCrlfLine(in)).isEqualTo("+OK " + messageCount + " " + expectedTotal);

            // LIST (multi-line) must match each message's exact unstuffed RETR octet count.
            out.print("LIST" + CRLF);
            out.flush();
            assertThat(readCrlfLine(in)).isEqualTo("+OK");
            for (int i = 1; i <= messageCount; i++) {
                assertThat(readCrlfLine(in)).isEqualTo(i + " " + retrUnstuffedSizes[i - 1]);
            }
            assertThat(readCrlfLine(in)).isEqualTo(".");

            // LIST <msg> (single-line) must match each message's exact unstuffed RETR octet count.
            for (int i = 1; i <= messageCount; i++) {
                out.print("LIST " + i + CRLF);
                out.flush();
                assertThat(readCrlfLine(in)).isEqualTo("+OK " + i + " " + retrUnstuffedSizes[i - 1]);
            }

            // Deleting message 5 (SMTP message) reduces STAT by its exact POP3 octet size.
            out.print("DELE 5" + CRLF);
            out.flush();
            assertThat(readCrlfLine(in)).startsWith("+OK");
            out.print("STAT" + CRLF);
            out.flush();
            assertThat(readCrlfLine(in))
                .isEqualTo("+OK " + (messageCount - 1) + " " + (expectedTotal - retrUnstuffedSizes[4]));

            out.print("QUIT" + CRLF);
            out.flush();
            assertThat(readCrlfLine(in)).startsWith("+OK");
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

    private static String readCrlfLine(InputStream in) throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        int prev = -1;
        int cur;
        while ((cur = in.read()) != -1) {
            if (prev == '\r' && cur == '\n') {
                byte[] bytes = buf.toByteArray();
                return new String(bytes, 0, bytes.length - 1, StandardCharsets.ISO_8859_1);
            }
            buf.write(cur);
            prev = cur;
        }
        throw new IOException("Unexpected EOF before CRLF");
    }

    private static String readRawMultiLineBody(InputStream in) throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        int b;
        while ((b = in.read()) != -1) {
            buf.write(b);
            String soFar = buf.toString(StandardCharsets.ISO_8859_1);
            if (soFar.equals(".\r\n") || soFar.endsWith("\r\n.\r\n")) {
                return soFar;
            }
        }
        throw new IOException("Unexpected EOF before CRLF.CRLF terminator");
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

        withConnection((printStream, reader) -> {
            assertThat(reader.readLine()).startsWith("+OK POP3 GreenMail Server v");
            printStream.print("USER " + to + CRLF);
            assertThat(reader.readLine()).startsWith("+OK");
            printStream.print("PASS pwd" + CRLF);
            assertThat(reader.readLine()).startsWith("+OK");

            printStream.print("UIDL notanumber" + CRLF);
            assertThat(reader.readLine()).startsWith("-ERR");

            printStream.print("UIDL 1:2:3" + CRLF);
            assertThat(reader.readLine()).startsWith("-ERR");

            // Connection is still usable, so a valid UIDL still resolves the message.
            printStream.print("UIDL 1" + CRLF);
            assertThat(reader.readLine()).startsWith("+OK 1 ");
        });
    }

    @Test
    public void listAndStatReportWholeMessageSize() throws Exception {
        String to = "test@localhost";
        GreenMailUser user = greenMail.setUser(to, "pwd");
        String raw = "Subject: s\r\nFrom: from@localhost\r\n\r\nbody\r\n";
        MailFolder inbox = greenMail.getManagers().getImapHostManager().getFolder(user, "INBOX");
        inbox.store(GreenMailUtil.newMimeMessage(raw));
        inbox.store(GreenMailUtil.newMimeMessage(raw));

        withConnection((printStream, reader) -> {
            assertThat(reader.readLine()).startsWith("+OK POP3 GreenMail Server v");
            printStream.print("USER " + to + CRLF);
            assertThat(reader.readLine()).startsWith("+OK");
            printStream.print("PASS pwd" + CRLF);
            assertThat(reader.readLine()).startsWith("+OK");

            printStream.print("STAT" + CRLF);
            assertThat(reader.readLine()).isEqualTo("+OK 2 " + 2 * raw.length());
            printStream.print("LIST 1" + CRLF);
            assertThat(reader.readLine()).isEqualTo("+OK 1 " + raw.length());
            printStream.print("LIST" + CRLF);
            assertThat(reader.readLine()).isEqualTo("+OK");
            assertThat(reader.readLine()).isEqualTo("1 " + raw.length());
            assertThat(reader.readLine()).isEqualTo("2 " + raw.length());
            assertThat(reader.readLine()).isEqualTo(".");
        });
    }

    @Test
    public void noopAndRsetRejectedInAuthorizationState() throws Exception {
        String to = "test@localhost";
        greenMail.setUser(to, "pwd");

        withConnection((printStream, reader) -> {
            assertThat(reader.readLine()).startsWith("+OK POP3 GreenMail Server v");

            // RFC 1939 §§3, 5: NOOP and RSET are valid only in the TRANSACTION state.
            printStream.print("NOOP" + CRLF);
            assertThat(reader.readLine()).isEqualTo("-ERR Command 'NOOP' not valid for this state");

            printStream.print("RSET" + CRLF);
            assertThat(reader.readLine()).isEqualTo("-ERR Command 'RSET' not valid for this state");

            // Still in AUTHORIZATION state after USER (before PASS); both must remain rejected,
            // and the +OK reply to USER also verifies RSET emitted only a single response line.
            printStream.print("USER " + to + CRLF);
            assertThat(reader.readLine()).isEqualTo("+OK");

            printStream.print("NOOP" + CRLF);
            assertThat(reader.readLine()).isEqualTo("-ERR Command 'NOOP' not valid for this state");

            printStream.print("RSET" + CRLF);
            assertThat(reader.readLine()).isEqualTo("-ERR Command 'RSET' not valid for this state");

            // After authentication (TRANSACTION state), both commands succeed.
            printStream.print("USER " + to + CRLF);
            assertThat(reader.readLine()).isEqualTo("+OK");
            printStream.print("PASS pwd" + CRLF);
            assertThat(reader.readLine()).isEqualTo("+OK");

            printStream.print("NOOP" + CRLF);
            assertThat(reader.readLine()).startsWith("+OK");

            printStream.print("RSET" + CRLF);
            assertThat(reader.readLine()).isEqualTo("+OK maildrop has 0 messages undeleted.");
        });
    }

    @Test
    public void noopAndRsetInTransactionState() throws Exception {
        String to = "test@localhost";
        GreenMailUser user = greenMail.setUser(to, "pwd");
        String raw = "Subject: s\r\nFrom: from@localhost\r\n\r\nbody\r\n";
        MailFolder inbox = greenMail.getManagers().getImapHostManager().getFolder(user, "INBOX");
        inbox.store(GreenMailUtil.newMimeMessage(raw));

        withConnection((printStream, reader) -> {
            assertThat(reader.readLine()).startsWith("+OK POP3 GreenMail Server v");
            printStream.print("USER " + to + CRLF);
            assertThat(reader.readLine()).isEqualTo("+OK");
            printStream.print("PASS pwd" + CRLF);
            assertThat(reader.readLine()).isEqualTo("+OK");

            printStream.print("NOOP" + CRLF);
            assertThat(reader.readLine()).startsWith("+OK");

            printStream.print("DELE 1" + CRLF);
            assertThat(reader.readLine()).startsWith("+OK");

            printStream.print("STAT" + CRLF);
            assertThat(reader.readLine()).isEqualTo("+OK 0 0");

            // RSET must unmark deleted messages and emit a single +OK response line.
            printStream.print("RSET" + CRLF);
            assertThat(reader.readLine()).isEqualTo("+OK maildrop has 1 messages undeleted.");

            // Follow-up STAT verifies both that the message was undeleted and that RSET
            // did not leave an extra +OK line in the stream.
            printStream.print("STAT" + CRLF);
            assertThat(reader.readLine()).isEqualTo("+OK 1 " + raw.length());
        });
    }

    @Test
    public void authSupportsCancelEqualsInitialResponseAndTrailingSpaceValidation() throws Exception {
        greenMail.getUserManager().createUser("test@localhost", "test", "testpass");
        String validPlain = base64("\u0000test\u0000testpass");

        withConnection((printStream, reader) -> {
            assertThat(reader.readLine()).startsWith("+OK POP3 GreenMail Server v");

            // Missing mechanism must not echo client input
            printStream.print("AUTH" + CRLF);
            assertThat(reader.readLine()).isEqualTo("-ERR Required syntax: AUTH mechanism [initial-response]");

            // Trailing spaces must be rejected
            printStream.print("AUTH PLAIN " + CRLF);
            assertThat(reader.readLine()).startsWith("-ERR Invalid syntax");
            printStream.print("AUTH PLAIN " + validPlain + " " + CRLF);
            assertThat(reader.readLine()).startsWith("-ERR Invalid syntax");

            // Cancel AUTH PLAIN continuation with "*" (RFC 5034 §4)
            printStream.print("AUTH PLAIN" + CRLF);
            assertThat(reader.readLine()).isEqualTo(AuthCommand.CONTINUATION);
            printStream.print("*" + CRLF);
            assertThat(reader.readLine()).isEqualTo("-ERR Authentication cancelled");

            // Cancel AUTH XOAUTH2 continuation with "*" (RFC 5034 §4)
            printStream.print("AUTH XOAUTH2" + CRLF);
            assertThat(reader.readLine()).isEqualTo(AuthCommand.CONTINUATION);
            printStream.print("*" + CRLF);
            assertThat(reader.readLine()).isEqualTo("-ERR Authentication cancelled");

            // "=" is a zero-length initial response (RFC 5034 §4), NOT a continuation prompt
            printStream.print("AUTH PLAIN =" + CRLF);
            assertThat(reader.readLine()).startsWith("-ERR Authentication failed, expected PLAIN format");
            printStream.print("AUTH XOAUTH2 =" + CRLF);
            assertThat(reader.readLine()).startsWith("-ERR Authentication failed, expected XOAUTH2 format");

            // Session remains synchronized and valid auth succeeds
            printStream.print("AUTH PLAIN " + validPlain + CRLF);
            assertThat(reader.readLine()).isEqualTo("+OK");
        });
    }

    @Test
    public void authPlainValidatesAuthzid() throws Exception {
        greenMail.getUserManager().createUser("test@localhost", "test", "testpass");
        String mismatchedAuthzid = base64("other@localhost\u0000test\u0000testpass");
        String emailAuthzid = base64("test@localhost\u0000test\u0000testpass");

        withConnection((printStream, reader) -> {
            assertThat(reader.readLine()).startsWith("+OK POP3 GreenMail Server v");

            // Mismatched authzid must be rejected without authenticating
            printStream.print("AUTH PLAIN " + mismatchedAuthzid + CRLF);
            assertThat(reader.readLine()).startsWith("-ERR Authentication failed");

            // Matching email authzid succeeds
            printStream.print("AUTH PLAIN " + emailAuthzid + CRLF);
            assertThat(reader.readLine()).isEqualTo("+OK");
        });
    }

    @Test
    public void authContinuationHandlesClientEofCleanly() throws Exception {
        try (Socket socket = new Socket(hostAddress, port);
             PrintStream printStream = new PrintStream(socket.getOutputStream());
             BufferedReader reader = new BufferedReader(new InputStreamReader(socket.getInputStream()))) {
            assertThat(reader.readLine()).startsWith("+OK POP3 GreenMail Server v");
            printStream.print("AUTH PLAIN" + CRLF);
            assertThat(reader.readLine()).isEqualTo(AuthCommand.CONTINUATION);
            // Close without sending continuation line (EOF)
            socket.shutdownOutput();
            assertThat(reader.readLine()).isNull();
        }
    }

    @Test
    public void authAutoCreatesUserWhenAuthDisabled() throws Exception {
        greenMail.getUserManager().setAuthRequired(false);
        String plainPayload = base64("\u0000newplain@localhost\u0000anypass");
        String xoauthPayload = base64("user=newxoauth@localhost\u0001auth=Bearer anytoken\u0001\u0001");

        withConnection((printStream, reader) -> {
            assertThat(reader.readLine()).startsWith("+OK POP3 GreenMail Server v");
            printStream.print("AUTH PLAIN " + plainPayload + CRLF);
            assertThat(reader.readLine()).isEqualTo("+OK");
        });

        withConnection((printStream, reader) -> {
            assertThat(reader.readLine()).startsWith("+OK POP3 GreenMail Server v");
            printStream.print("AUTH XOAUTH2 " + xoauthPayload + CRLF);
            assertThat(reader.readLine()).isEqualTo("+OK");
        });
    }

    @Test
    public void authContinuationRejectsOversizedLineAndKeepsSessionSynced() throws Exception {
        greenMail.getUserManager().createUser("test@localhost", "test", "testpass");
        String oversized = "A".repeat(20000);
        String validPlain = base64("\u0000test\u0000testpass");

        withConnection((printStream, reader) -> {
            assertThat(reader.readLine()).startsWith("+OK POP3 GreenMail Server v");

            printStream.print("AUTH PLAIN" + CRLF);
            assertThat(reader.readLine()).isEqualTo(AuthCommand.CONTINUATION);
            printStream.print(oversized + CRLF);
            assertThat(reader.readLine()).isEqualTo("-ERR Authentication response too long");

            // Session must stay synchronized for subsequent authentication
            printStream.print("AUTH PLAIN " + validPlain + CRLF);
            assertThat(reader.readLine()).isEqualTo("+OK");
        });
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

        withConnection((printStream, reader) -> {
            assertThat(reader.readLine()).startsWith("+OK POP3 GreenMail Server v");
            printStream.print("USER " + to + CRLF);
            assertThat(reader.readLine()).isEqualTo("+OK");
            printStream.print("PASS pwd" + CRLF);
            assertThat(reader.readLine()).isEqualTo("+OK");

            printStream.print("DELE 1" + CRLF);
            assertThat(reader.readLine()).startsWith("+OK");

            // RFC 1939 §§5, 7: any subsequent reference to a deleted message must return -ERR.
            printStream.print("DELE 1" + CRLF);
            assertThat(reader.readLine()).isEqualTo("-ERR message already deleted");

            printStream.print("LIST 1" + CRLF);
            assertThat(reader.readLine()).isEqualTo("-ERR message deleted");

            printStream.print("RETR 1" + CRLF);
            assertThat(reader.readLine()).isEqualTo("-ERR message deleted");

            printStream.print("TOP 1 1" + CRLF);
            assertThat(reader.readLine()).isEqualTo("-ERR message deleted");

            printStream.print("UIDL 1" + CRLF);
            assertThat(reader.readLine()).isEqualTo("-ERR message deleted");

            // Non-deleted message 2 remains accessible under its original message number.
            printStream.print("LIST 2" + CRLF);
            assertThat(reader.readLine()).isEqualTo("+OK 2 " + raw2.length());

            printStream.print("UIDL 2" + CRLF);
            assertThat(reader.readLine()).startsWith("+OK 2 ");

            // After RSET, message 1 is accessible again.
            printStream.print("RSET" + CRLF);
            assertThat(reader.readLine()).startsWith("+OK");

            printStream.print("LIST 1" + CRLF);
            assertThat(reader.readLine()).isEqualTo("+OK 1 " + raw1.length());

            printStream.print("UIDL 1" + CRLF);
            assertThat(reader.readLine()).startsWith("+OK 1 ");

            printStream.print("TOP 1 1" + CRLF);
            assertThat(reader.readLine()).startsWith("+OK");
            String line;
            while ((line = reader.readLine()) != null && !".".equals(line)) {
                // drain response
            }
            assertThat(line).isEqualTo(".");

            printStream.print("RETR 1" + CRLF);
            assertThat(reader.readLine()).startsWith("+OK");
            while ((line = reader.readLine()) != null && !".".equals(line)) {
                // drain response
            }
            assertThat(line).isEqualTo(".");
        });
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

        withConnection((printStream, reader) -> {
            assertThat(reader.readLine()).startsWith("+OK POP3 GreenMail Server v");
            printStream.print("USER " + to + CRLF);
            assertThat(reader.readLine()).isEqualTo("+OK");
            printStream.print("PASS pwd" + CRLF);
            assertThat(reader.readLine()).isEqualTo("+OK");

            for (String invalid : invalidNumbers) {
                printStream.print("LIST " + invalid + CRLF);
                assertThat(reader.readLine()).as("LIST %s", invalid).isEqualTo("-ERR invalid message number");

                printStream.print("UIDL " + invalid + CRLF);
                assertThat(reader.readLine()).as("UIDL %s", invalid).isEqualTo("-ERR invalid message number");

                printStream.print("RETR " + invalid + CRLF);
                assertThat(reader.readLine()).as("RETR %s", invalid).isEqualTo("-ERR invalid message number");

                printStream.print("TOP " + invalid + " 1" + CRLF);
                assertThat(reader.readLine()).as("TOP %s 1", invalid).isEqualTo("-ERR invalid message number");

                printStream.print("DELE " + invalid + CRLF);
                assertThat(reader.readLine()).as("DELE %s", invalid).isEqualTo("-ERR invalid message number");
            }

            // Missing, trailing-space, and extra arguments must be rejected cleanly.
            String[] badSyntax = {
                "LIST ", "LIST 1 2", "UIDL ", "UIDL 1 2",
                "RETR", "RETR ", "RETR 1 2",
                "DELE", "DELE ", "DELE 1 2",
                "TOP", "TOP 1", "TOP 1 0 extra"
            };
            for (String cmd : badSyntax) {
                printStream.print(cmd + CRLF);
                assertThat(reader.readLine()).as("Command '%s'", cmd).startsWith("-ERR");
            }

            // Out-of-range positive integer returns -ERR no such message.
            for (String cmd : new String[]{"LIST 99", "UIDL 99", "RETR 99", "TOP 99 1", "DELE 99"}) {
                printStream.print(cmd + CRLF);
                assertThat(reader.readLine()).as("Command '%s'", cmd).isEqualTo("-ERR no such message");
            }

            // Session remains usable and valid canonical message number succeeds.
            printStream.print("LIST 1" + CRLF);
            assertThat(reader.readLine()).isEqualTo("+OK 1 " + raw.length());
        });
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
        try (Socket socket = new Socket(hostAddress, port);
             PrintStream printStream = new PrintStream(socket.getOutputStream());
             BufferedReader reader = new BufferedReader(new InputStreamReader(socket.getInputStream()))) {
            assertThat(reader.readLine()).startsWith("+OK POP3 GreenMail Server v");
            printStream.print("USER " + to + CRLF);
            assertThat(reader.readLine()).isEqualTo("+OK");
            printStream.print("PASS pwd" + CRLF);
            assertThat(reader.readLine()).isEqualTo("+OK");
            printStream.print("DELE 1" + CRLF);
            assertThat(reader.readLine()).startsWith("+OK");
            printStream.print("STAT" + CRLF);
            assertThat(reader.readLine()).isEqualTo("+OK 1 " + raw2.length());
            // Disconnect without sending QUIT (RFC 1939 §6: must not enter UPDATE state).
            socket.shutdownOutput();
            assertThat(reader.readLine()).isNull();
        }

        // Neither message may be deleted or flagged DELETED on the shared folder.
        List<StoredMessage> storedAfterDrop = inbox.getMessages();
        assertThat(storedAfterDrop).hasSize(2);
        assertThat(storedAfterDrop.get(0).isSet(Flags.Flag.DELETED)).isFalse();
        assertThat(storedAfterDrop.get(1).isSet(Flags.Flag.DELETED)).isFalse();

        // Session 2 sees both messages and QUITing without DELE leaves both intact.
        withConnection((printStream, reader) -> {
            assertThat(reader.readLine()).startsWith("+OK POP3 GreenMail Server v");
            printStream.print("USER " + to + CRLF);
            assertThat(reader.readLine()).isEqualTo("+OK");
            printStream.print("PASS pwd" + CRLF);
            assertThat(reader.readLine()).isEqualTo("+OK");

            printStream.print("STAT" + CRLF);
            assertThat(reader.readLine()).isEqualTo("+OK 2 " + (raw1.length() + raw2.length()));

            printStream.print("LIST" + CRLF);
            assertThat(reader.readLine()).isEqualTo("+OK");
            assertThat(reader.readLine()).isEqualTo("1 " + raw1.length());
            assertThat(reader.readLine()).isEqualTo("2 " + raw2.length());
            assertThat(reader.readLine()).isEqualTo(".");

            printStream.print("QUIT" + CRLF);
            assertThat(reader.readLine()).startsWith("+OK");
        });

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
            try (Socket socket = new Socket(hostAddress, port);
                 PrintStream printStream = new PrintStream(socket.getOutputStream(), false, StandardCharsets.ISO_8859_1);
                 BufferedReader reader = new BufferedReader(
                     new InputStreamReader(socket.getInputStream(), StandardCharsets.ISO_8859_1))) {
                assertThat(reader.readLine()).startsWith("+OK POP3 GreenMail Server v");
                printStream.print("USER " + to + CRLF);
                printStream.flush();
                assertThat(reader.readLine()).isEqualTo("+OK");
                printStream.print("PASS pwd" + CRLF);
                printStream.flush();
                assertThat(reader.readLine()).isEqualTo("+OK");
                printStream.print("DELE 1" + CRLF);
                printStream.flush();
                assertThat(reader.readLine()).startsWith("+OK");

                // Send unterminated QUIT then close client output (RFC 1939 §3).
                printStream.print(truncatedQuit);
                printStream.flush();
                socket.shutdownOutput();
                assertThat(reader.readLine()).isNull();
            }

            // Message must remain unexpunged and the maildrop lock must be released.
            assertThat(inbox.getMessages()).hasSize(1);
            assertThat(inbox.getMessages().get(0).isSet(Flags.Flag.DELETED)).isFalse();
        }

        // 2) Truncated AUTH continuation line before EOF closes cleanly without emitting -ERR.
        try (Socket socket = new Socket(hostAddress, port);
             PrintStream printStream = new PrintStream(socket.getOutputStream(), false, StandardCharsets.ISO_8859_1);
             BufferedReader reader = new BufferedReader(
                 new InputStreamReader(socket.getInputStream(), StandardCharsets.ISO_8859_1))) {
            assertThat(reader.readLine()).startsWith("+OK POP3 GreenMail Server v");
            printStream.print("AUTH PLAIN" + CRLF);
            printStream.flush();
            assertThat(reader.readLine()).isEqualTo(AuthCommand.CONTINUATION);
            printStream.print("dGVzdA");
            printStream.flush();
            socket.shutdownOutput();
            assertThat(reader.readLine()).isNull();
        }

        // 3) Next session can acquire the lock and still sees the message intact.
        withConnection((printStream, reader) -> {
            assertThat(reader.readLine()).startsWith("+OK POP3 GreenMail Server v");
            printStream.print("USER " + to + CRLF);
            assertThat(reader.readLine()).isEqualTo("+OK");
            printStream.print("PASS pwd" + CRLF);
            assertThat(reader.readLine()).isEqualTo("+OK");
            printStream.print("STAT" + CRLF);
            assertThat(reader.readLine()).isEqualTo("+OK 1 " + raw.length());
        });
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

        withConnection((printStream, reader) -> {
            assertThat(reader.readLine()).startsWith("+OK POP3 GreenMail Server v");
            printStream.print("USER " + to + CRLF);
            assertThat(reader.readLine()).isEqualTo("+OK");
            printStream.print("PASS pwd" + CRLF);
            assertThat(reader.readLine()).isEqualTo("+OK");

            // Both messages are visible in this POP3 session.
            printStream.print("STAT" + CRLF);
            assertThat(reader.readLine()).isEqualTo("+OK 2 " + (raw1.length() + raw2.length()));

            // DELE 1 then RSET must not clear IMAP's \Deleted flag on message 2.
            printStream.print("DELE 1" + CRLF);
            assertThat(reader.readLine()).startsWith("+OK");

            printStream.print("LIST" + CRLF);
            assertThat(reader.readLine()).isEqualTo("+OK");
            assertThat(reader.readLine()).isEqualTo("2 " + raw2.length());
            assertThat(reader.readLine()).isEqualTo(".");

            printStream.print("UIDL" + CRLF);
            assertThat(reader.readLine()).isEqualTo("+OK");
            assertThat(reader.readLine()).isEqualTo("2 " + secondUid);
            assertThat(reader.readLine()).isEqualTo(".");

            printStream.print("RSET" + CRLF);
            assertThat(reader.readLine()).isEqualTo("+OK maildrop has 1 messages undeleted.");
            assertThat(secondMessage.isSet(Flags.Flag.DELETED)).isTrue();

            // DELE 1 then QUIT must expunge only message 1, leaving IMAP-flagged message 2 intact.
            printStream.print("DELE 1" + CRLF);
            assertThat(reader.readLine()).startsWith("+OK");
            printStream.print("QUIT" + CRLF);
            assertThat(reader.readLine()).startsWith("+OK");
        });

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
        String user1Plain = base64("\u0000user1\u0000pwd1");

        try (Socket s1 = new Socket(hostAddress, port);
             PrintStream out1 = new PrintStream(s1.getOutputStream());
             BufferedReader in1 = new BufferedReader(new InputStreamReader(s1.getInputStream()));
             Socket s2 = new Socket(hostAddress, port);
             PrintStream out2 = new PrintStream(s2.getOutputStream());
             BufferedReader in2 = new BufferedReader(new InputStreamReader(s2.getInputStream()))) {
            assertThat(in1.readLine()).startsWith("+OK POP3 GreenMail Server v");
            assertThat(in2.readLine()).startsWith("+OK POP3 GreenMail Server v");

            // Session 1 acquires exclusive lock on user1's maildrop.
            out1.print("USER user1" + CRLF);
            assertThat(in1.readLine()).isEqualTo("+OK");
            out1.print("PASS pwd1" + CRLF);
            assertThat(in1.readLine()).isEqualTo("+OK");

            // Session 2 is rejected with -ERR [IN-USE] via PASS and AUTH PLAIN and stays in AUTHORIZATION state.
            out2.print("USER user1" + CRLF);
            assertThat(in2.readLine()).isEqualTo("+OK");
            out2.print("PASS pwd1" + CRLF);
            assertThat(in2.readLine()).startsWith("-ERR [IN-USE]");

            out2.print("STAT" + CRLF);
            assertThat(in2.readLine()).startsWith("-ERR");

            out2.print("AUTH PLAIN " + user1Plain + CRLF);
            assertThat(in2.readLine()).startsWith("-ERR [IN-USE]");

            // Another user's maildrop is unaffected by user1's lock.
            withConnection((out3, in3) -> {
                assertThat(in3.readLine()).startsWith("+OK POP3 GreenMail Server v");
                out3.print("USER user2" + CRLF);
                assertThat(in3.readLine()).isEqualTo("+OK");
                out3.print("PASS pwd2" + CRLF);
                assertThat(in3.readLine()).isEqualTo("+OK");
            });

            // Releasing session 1 via QUIT immediately frees the lock for session 2.
            out1.print("QUIT" + CRLF);
            assertThat(in1.readLine()).startsWith("+OK");

            out2.print("AUTH PLAIN " + user1Plain + CRLF);
            assertThat(in2.readLine()).isEqualTo("+OK");
            out2.print("STAT" + CRLF);
            assertThat(in2.readLine()).isEqualTo("+OK 0 0");
            out2.print("QUIT" + CRLF);
            assertThat(in2.readLine()).startsWith("+OK");
        }
    }

    @Test
    public void abnormalDisconnectReleasesMaildropLock() throws Exception {
        greenMail.setUser("user@localhost", "user", "pwd");

        // Session 1 acquires lock then disconnects without QUIT.
        try (Socket socket = new Socket(hostAddress, port);
             PrintStream out = new PrintStream(socket.getOutputStream());
             BufferedReader in = new BufferedReader(new InputStreamReader(socket.getInputStream()))) {
            assertThat(in.readLine()).startsWith("+OK POP3 GreenMail Server v");
            out.print("USER user" + CRLF);
            assertThat(in.readLine()).isEqualTo("+OK");
            out.print("PASS pwd" + CRLF);
            assertThat(in.readLine()).isEqualTo("+OK");
            socket.shutdownOutput();
            assertThat(in.readLine()).isNull();
        }

        // Session 2 can immediately acquire the lock once the server observed EOF and closed session 1.
        withConnection((out, in) -> {
            assertThat(in.readLine()).startsWith("+OK POP3 GreenMail Server v");
            out.print("USER user" + CRLF);
            assertThat(in.readLine()).isEqualTo("+OK");
            out.print("PASS pwd" + CRLF);
            assertThat(in.readLine()).isEqualTo("+OK");
            out.print("QUIT" + CRLF);
            assertThat(in.readLine()).startsWith("+OK");
        });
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

        withConnection((printStream, reader) -> {
            assertThat(reader.readLine()).startsWith("+OK POP3 GreenMail Server v");
            printStream.print("USER " + to + CRLF);
            assertThat(reader.readLine()).isEqualTo("+OK");
            printStream.print("PASS pwd" + CRLF);
            assertThat(reader.readLine()).isEqualTo("+OK");

            // While session 1 is in TRANSACTION state:
            // 1) A new message arrives (e.g. via SMTP).
            // 2) Message 1 is expunged externally (e.g. via IMAP).
            try {
                inbox.store(GreenMailUtil.newMimeMessage(raw3));
                inbox.getMessage(uid1).setFlag(Flags.Flag.DELETED, true);
                inbox.expunge();
            } catch (Exception e) {
                throw new RuntimeException(e);
            }

            // RFC 1939 §§5, 8: session 1 still sees its original 2-message snapshot and stable MSNs.
            printStream.print("STAT" + CRLF);
            assertThat(reader.readLine()).isEqualTo("+OK 2 " + (raw1.length() + raw2.length()));

            printStream.print("LIST" + CRLF);
            assertThat(reader.readLine()).isEqualTo("+OK");
            assertThat(reader.readLine()).isEqualTo("1 " + raw1.length());
            assertThat(reader.readLine()).isEqualTo("2 " + raw2.length());
            assertThat(reader.readLine()).isEqualTo(".");

            printStream.print("UIDL 2" + CRLF);
            assertThat(reader.readLine()).isEqualTo("+OK 2 " + uid2);

            printStream.print("LIST 3" + CRLF);
            assertThat(reader.readLine()).isEqualTo("-ERR no such message");

            // DELE 2 must delete message 2 (uid2), NOT the newly arrived message 3.
            printStream.print("DELE 2" + CRLF);
            assertThat(reader.readLine()).startsWith("+OK");

            printStream.print("QUIT" + CRLF);
            assertThat(reader.readLine()).startsWith("+OK");
        });

        // Next session sees only message 3 (message 2 was expunged, message 3 was preserved).
        withConnection((printStream, reader) -> {
            assertThat(reader.readLine()).startsWith("+OK POP3 GreenMail Server v");
            printStream.print("USER " + to + CRLF);
            assertThat(reader.readLine()).isEqualTo("+OK");
            printStream.print("PASS pwd" + CRLF);
            assertThat(reader.readLine()).isEqualTo("+OK");

            printStream.print("STAT" + CRLF);
            assertThat(reader.readLine()).isEqualTo("+OK 1 " + raw3.length());

            printStream.print("QUIT" + CRLF);
            assertThat(reader.readLine()).startsWith("+OK");
        });
    }

    @Test
    public void socketTimeoutSendsPop3ErrReleasesLockAndDoesNotExpunge() throws Exception {
        greenMail.getPop3().setClientSocketTimeout(150);
        String to = "test@localhost";
        GreenMailUser user = greenMail.setUser(to, "pwd");
        String raw = "Subject: s\r\nFrom: from@localhost\r\n\r\nbody\r\n";
        MailFolder inbox = greenMail.getManagers().getImapHostManager().getFolder(user, "INBOX");
        inbox.store(GreenMailUtil.newMimeMessage(raw));

        try (Socket socket = new Socket(hostAddress, port);
             PrintStream printStream = new PrintStream(socket.getOutputStream());
             BufferedReader reader = new BufferedReader(new InputStreamReader(socket.getInputStream()))) {
            assertThat(reader.readLine()).startsWith("+OK POP3 GreenMail Server v");
            printStream.print("USER " + to + CRLF);
            assertThat(reader.readLine()).isEqualTo("+OK");
            printStream.print("PASS pwd" + CRLF);
            assertThat(reader.readLine()).isEqualTo("+OK");
            printStream.print("DELE 1" + CRLF);
            assertThat(reader.readLine()).startsWith("+OK");

            // Remain idle until SO_TIMEOUT triggers; RFC 1939 §3 requires -ERR (not SMTP 421).
            String timeoutResponse = reader.readLine();
            assertThat(timeoutResponse).startsWith("-ERR ").contains("SO_TIMEOUT: 150ms");
            assertThat(reader.readLine()).isNull();
        }

        // Restore a normal timeout and verify lock was released and message was not expunged (RFC 1939 §6).
        greenMail.getPop3().setClientSocketTimeout(5000);
        withConnection((printStream, reader) -> {
            assertThat(reader.readLine()).startsWith("+OK POP3 GreenMail Server v");
            printStream.print("USER " + to + CRLF);
            assertThat(reader.readLine()).isEqualTo("+OK");
            printStream.print("PASS pwd" + CRLF);
            assertThat(reader.readLine()).isEqualTo("+OK");
            printStream.print("STAT" + CRLF);
            assertThat(reader.readLine()).isEqualTo("+OK 1 " + raw.length());
            printStream.print("QUIT" + CRLF);
            assertThat(reader.readLine()).startsWith("+OK");
        });
    }

    @Test
    public void authContinuationSocketTimeoutSendsPop3ErrAndClosesConnection() throws Exception {
        greenMail.getPop3().setClientSocketTimeout(150);
        try {
            // 1) Timeout waiting for AUTH PLAIN continuation line sends -ERR and closes cleanly.
            try (Socket socket = new Socket(hostAddress, port);
                 PrintStream printStream = new PrintStream(socket.getOutputStream(), false, StandardCharsets.ISO_8859_1);
                 BufferedReader reader = new BufferedReader(
                     new InputStreamReader(socket.getInputStream(), StandardCharsets.ISO_8859_1))) {
                assertThat(reader.readLine()).startsWith("+OK POP3 GreenMail Server v");
                printStream.print("AUTH PLAIN" + CRLF);
                printStream.flush();
                assertThat(reader.readLine()).isEqualTo(AuthCommand.CONTINUATION);

                String timeoutResponse = reader.readLine();
                assertThat(timeoutResponse).startsWith("-ERR ").contains("SO_TIMEOUT: 150ms");
                assertThat(reader.readLine()).isNull();
            }

            // 2) Timeout waiting for AUTH LOGIN password continuation sends -ERR and closes cleanly.
            try (Socket socket = new Socket(hostAddress, port);
                 PrintStream printStream = new PrintStream(socket.getOutputStream(), false, StandardCharsets.ISO_8859_1);
                 BufferedReader reader = new BufferedReader(
                     new InputStreamReader(socket.getInputStream(), StandardCharsets.ISO_8859_1))) {
                assertThat(reader.readLine()).startsWith("+OK POP3 GreenMail Server v");
                printStream.print("AUTH LOGIN " + base64("user") + CRLF);
                printStream.flush();
                assertThat(reader.readLine()).isEqualTo(AuthCommand.LOGIN_PASSWORD_CHALLENGE);

                String timeoutResponse = reader.readLine();
                assertThat(timeoutResponse).startsWith("-ERR ").contains("SO_TIMEOUT: 150ms");
                assertThat(reader.readLine()).isNull();
            }
        } finally {
            greenMail.getPop3().setClientSocketTimeout(5000);
        }
    }

    @Test
    public void emptyAndWhitespaceLinesReturnErrWithoutClosingConnection() throws Exception {
        String to = "test@localhost";
        greenMail.setUser(to, "pwd");

        withConnection((printStream, reader) -> {
            assertThat(reader.readLine()).startsWith("+OK POP3 GreenMail Server v");

            // RFC 1939 §3: empty, whitespace-only, and leading-space lines must return -ERR without dropping session.
            printStream.print(CRLF);
            assertThat(reader.readLine()).isEqualTo("-ERR Invalid command");

            printStream.print("   " + CRLF);
            assertThat(reader.readLine()).isEqualTo("-ERR Invalid command");

            printStream.print("\t" + CRLF);
            assertThat(reader.readLine()).isEqualTo("-ERR Invalid command");

            printStream.print(" USER " + to + CRLF);
            assertThat(reader.readLine()).isEqualTo("-ERR Invalid command");

            printStream.print("UNKNOWNCMD" + CRLF);
            assertThat(reader.readLine()).isEqualTo("-ERR Command 'UNKNOWNCMD' not recognized");

            // Connection stays alive and can authenticate and execute commands in TRANSACTION state.
            printStream.print("USER " + to + CRLF);
            assertThat(reader.readLine()).isEqualTo("+OK");
            printStream.print("PASS pwd" + CRLF);
            assertThat(reader.readLine()).isEqualTo("+OK");

            printStream.print(CRLF);
            assertThat(reader.readLine()).isEqualTo("-ERR Invalid command");

            printStream.print("   " + CRLF);
            assertThat(reader.readLine()).isEqualTo("-ERR Invalid command");

            printStream.print("STAT" + CRLF);
            assertThat(reader.readLine()).isEqualTo("+OK 0 0");
        });
    }

    @Test
    public void passSupportsPasswordsWithSpacesAndValidatesSyntax() throws Exception {
        String to = "spaces@localhost";
        String passwordWithSpaces = "my secret  pass ";
        greenMail.setUser(to, to, passwordWithSpaces);

        withConnection((printStream, reader) -> {
            assertThat(reader.readLine()).startsWith("+OK POP3 GreenMail Server v");

            // PASS before USER must be rejected.
            printStream.print("PASS anything" + CRLF);
            assertThat(reader.readLine()).isEqualTo("-ERR USER required");

            printStream.print("USER " + to + CRLF);
            assertThat(reader.readLine()).isEqualTo("+OK");

            // Missing password must be rejected with accurate syntax message.
            printStream.print("PASS" + CRLF);
            assertThat(reader.readLine()).isEqualTo("-ERR Required syntax: PASS <password>");

            printStream.print("USER " + to + CRLF);
            assertThat(reader.readLine()).isEqualTo("+OK");
            printStream.print("PASS " + CRLF);
            assertThat(reader.readLine()).isEqualTo("-ERR Required syntax: PASS <password>");

            // Truncated prefix before the first space must NOT authenticate.
            printStream.print("USER " + to + CRLF);
            assertThat(reader.readLine()).isEqualTo("+OK");
            printStream.print("PASS my" + CRLF);
            assertThat(reader.readLine()).startsWith("-ERR Authentication failed");

            // Full password containing internal, consecutive, and trailing spaces succeeds (RFC 1939 §7).
            printStream.print("USER " + to + CRLF);
            assertThat(reader.readLine()).isEqualTo("+OK");
            printStream.print("PASS " + passwordWithSpaces + CRLF);
            assertThat(reader.readLine()).isEqualTo("+OK");

            printStream.print("STAT" + CRLF);
            assertThat(reader.readLine()).isEqualTo("+OK 0 0");
        });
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

        withConnection((printStream, reader) -> {
            assertThat(reader.readLine()).startsWith("+OK POP3 GreenMail Server v");
            printStream.print("USER " + to + CRLF);
            assertThat(reader.readLine()).isEqualTo("+OK");
            printStream.print("PASS pwd" + CRLF);
            assertThat(reader.readLine()).isEqualTo("+OK");

            // LIST sizes match exact raw byte counts.
            printStream.print("LIST 1" + CRLF);
            assertThat(reader.readLine()).isEqualTo("+OK 1 " + withTrailing.length());
            printStream.print("LIST 2" + CRLF);
            assertThat(reader.readLine()).isEqualTo("+OK 2 " + emptyBody.length());

            // RETR 1 preserves trailing spaces and trailing blank lines verbatim (matching LIST size).
            printStream.print("RETR 1" + CRLF);
            assertThat(reader.readLine()).startsWith("+OK");
            StringBuilder retr1 = new StringBuilder();
            String line;
            while ((line = reader.readLine()) != null && !".".equals(line)) {
                retr1.append(line).append(CRLF);
            }
            assertThat(line).isEqualTo(".");
            assertThat(retr1.toString()).isEqualTo(withTrailing);

            // RETR 2 preserves the blank line separating headers from the empty body.
            printStream.print("RETR 2" + CRLF);
            assertThat(reader.readLine()).startsWith("+OK");
            List<String> retr2Lines = new ArrayList<>();
            while ((line = reader.readLine()) != null && !".".equals(line)) {
                retr2Lines.add(line);
            }
            assertThat(line).isEqualTo(".");
            assertThat(retr2Lines).containsExactly("Subject: empty", "From: from@localhost", "");

            // TOP 1 10 preserves trailing whitespace and trailing blank lines.
            printStream.print("TOP 1 10" + CRLF);
            assertThat(reader.readLine()).startsWith("+OK");
            List<String> top1All = new ArrayList<>();
            while ((line = reader.readLine()) != null && !".".equals(line)) {
                top1All.add(line);
            }
            assertThat(line).isEqualTo(".");
            assertThat(top1All).containsExactly("Subject: trailing", "From: from@localhost", "", "line1   ", "   ", "");

            // TOP 1 0 returns only headers and separating blank line; TOP 1 1 returns 1 body line.
            printStream.print("TOP 1 0" + CRLF);
            assertThat(reader.readLine()).startsWith("+OK");
            List<String> top1Zero = new ArrayList<>();
            while ((line = reader.readLine()) != null && !".".equals(line)) {
                top1Zero.add(line);
            }
            assertThat(line).isEqualTo(".");
            assertThat(top1Zero).containsExactly("Subject: trailing", "From: from@localhost", "");

            printStream.print("TOP 1 1" + CRLF);
            assertThat(reader.readLine()).startsWith("+OK");
            List<String> top1One = new ArrayList<>();
            while ((line = reader.readLine()) != null && !".".equals(line)) {
                top1One.add(line);
            }
            assertThat(line).isEqualTo(".");
            assertThat(top1One).containsExactly("Subject: trailing", "From: from@localhost", "", "line1   ");

            // TOP 2 0 on empty-body message still emits the blank separator line (RFC 1939 §7).
            printStream.print("TOP 2 0" + CRLF);
            assertThat(reader.readLine()).startsWith("+OK");
            List<String> top2Lines = new ArrayList<>();
            while ((line = reader.readLine()) != null && !".".equals(line)) {
                top2Lines.add(line);
            }
            assertThat(line).isEqualTo(".");
            assertThat(top2Lines).containsExactly("Subject: empty", "From: from@localhost", "");
        });
    }

    @Test
    public void capaAdvertisesStlsOnlyInAuthorizationStateWhenAvailable() throws Exception {
        String to = "test@localhost";
        greenMail.setUser(to, "pwd");

        withConnection((printStream, reader) -> {
            assertThat(reader.readLine()).startsWith("+OK POP3 GreenMail Server v");

            // RFC 2595 §4: STLS is advertised in AUTHORIZATION state when STARTTLS is enabled and not yet active.
            printStream.print("CAPA" + CRLF);
            assertThat(reader.readLine()).startsWith("+OK");
            List<String> authCaps = new ArrayList<>();
            String line;
            while ((line = reader.readLine()) != null && !".".equals(line)) {
                authCaps.add(line);
            }
            assertThat(line).isEqualTo(".");
            assertThat(authCaps).contains("STLS", "UIDL", "TOP", "USER");

            // Authenticate over plaintext to enter TRANSACTION state.
            printStream.print("USER " + to + CRLF);
            assertThat(reader.readLine()).isEqualTo("+OK");
            printStream.print("PASS pwd" + CRLF);
            assertThat(reader.readLine()).isEqualTo("+OK");

            // RFC 2595 §4: STLS is only valid in AUTHORIZATION state and must not be advertised in TRANSACTION state.
            printStream.print("CAPA" + CRLF);
            assertThat(reader.readLine()).startsWith("+OK");
            List<String> txCaps = new ArrayList<>();
            while ((line = reader.readLine()) != null && !".".equals(line)) {
                txCaps.add(line);
            }
            assertThat(line).isEqualTo(".");
            assertThat(txCaps).doesNotContain("STLS");
            assertThat(txCaps).contains("UIDL", "TOP", "USER");
        });

        // When STARTTLS is disabled, STLS must not be advertised even in AUTHORIZATION state.
        greenMail.getPop3().getServerSetup().setStartTlsEnabled(false);
        withConnection((printStream, reader) -> {
            assertThat(reader.readLine()).startsWith("+OK POP3 GreenMail Server v");
            printStream.print("CAPA" + CRLF);
            assertThat(reader.readLine()).startsWith("+OK");
            List<String> disabledCaps = new ArrayList<>();
            String line;
            while ((line = reader.readLine()) != null && !".".equals(line)) {
                disabledCaps.add(line);
            }
            assertThat(line).isEqualTo(".");
            assertThat(disabledCaps).doesNotContain("STLS");
        });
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

        withConnection((printStream, reader) -> {
            assertThat(reader.readLine()).startsWith("+OK POP3 GreenMail Server v");
            printStream.print("USER " + to + CRLF);
            assertThat(reader.readLine()).isEqualTo("+OK");
            printStream.print("PASS pwd" + CRLF);
            assertThat(reader.readLine()).isEqualTo("+OK");

            // RFC 1939 §7: TOP line count must be a non-negative integer.
            for (String invalid : invalidLineCounts) {
                printStream.print("TOP 1 " + invalid + CRLF);
                assertThat(reader.readLine()).as("TOP 1 %s", invalid).isEqualTo("-ERR invalid line count");
            }

            // Session remains usable and valid 0 / positive line counts succeed.
            printStream.print("TOP 1 0" + CRLF);
            assertThat(reader.readLine()).startsWith("+OK");
            List<String> lines = new ArrayList<>();
            String line;
            while ((line = reader.readLine()) != null && !".".equals(line)) {
                lines.add(line);
            }
            assertThat(line).isEqualTo(".");
            assertThat(lines).containsExactly("Subject: s", "From: from@localhost", "");
        });
    }

    @Test
    public void passRequiresImmediatelyPrecedingSuccessfulUser() throws Exception {
        String to = "alice@localhost";
        greenMail.setUser(to, "alice", "secret");

        withConnection((printStream, reader) -> {
            assertThat(reader.readLine()).startsWith("+OK POP3 GreenMail Server v");

            // 1) Failed PASS clears pending USER; retrying PASS directly must be rejected.
            printStream.print("USER alice" + CRLF);
            assertThat(reader.readLine()).isEqualTo("+OK");
            printStream.print("PASS wrong" + CRLF);
            assertThat(reader.readLine()).startsWith("-ERR Authentication failed");
            printStream.print("PASS secret" + CRLF);
            assertThat(reader.readLine()).isEqualTo("-ERR USER required");

            // 2) Failed USER (unknown user or syntax error) clears previously selected USER.
            printStream.print("USER alice" + CRLF);
            assertThat(reader.readLine()).isEqualTo("+OK");
            printStream.print("USER nonexistent" + CRLF);
            assertThat(reader.readLine()).startsWith("-ERR");
            printStream.print("PASS secret" + CRLF);
            assertThat(reader.readLine()).isEqualTo("-ERR USER required");

            printStream.print("USER alice" + CRLF);
            assertThat(reader.readLine()).isEqualTo("+OK");
            printStream.print("USER" + CRLF);
            assertThat(reader.readLine()).isEqualTo("-ERR Required syntax: USER <username>");
            printStream.print("PASS secret" + CRLF);
            assertThat(reader.readLine()).isEqualTo("-ERR USER required");

            // 3) Intervening commands (CAPA, failed AUTH, unknown command) clear pending USER.
            printStream.print("USER alice" + CRLF);
            assertThat(reader.readLine()).isEqualTo("+OK");
            printStream.print("CAPA" + CRLF);
            assertThat(reader.readLine()).startsWith("+OK");
            String line;
            while ((line = reader.readLine()) != null && !".".equals(line)) {
                // drain capabilities
            }
            assertThat(line).isEqualTo(".");
            printStream.print("PASS secret" + CRLF);
            assertThat(reader.readLine()).isEqualTo("-ERR USER required");

            printStream.print("USER alice" + CRLF);
            assertThat(reader.readLine()).isEqualTo("+OK");
            printStream.print("AUTH PLAIN " + base64("\u0000unknown\u0000pwd") + CRLF);
            assertThat(reader.readLine()).startsWith("-ERR Authentication failed");
            printStream.print("PASS secret" + CRLF);
            assertThat(reader.readLine()).isEqualTo("-ERR USER required");

            printStream.print("USER alice" + CRLF);
            assertThat(reader.readLine()).isEqualTo("+OK");
            printStream.print("UNKNOWNCMD" + CRLF);
            assertThat(reader.readLine()).startsWith("-ERR");
            printStream.print("PASS secret" + CRLF);
            assertThat(reader.readLine()).isEqualTo("-ERR USER required");

            // 4) Re-issuing USER immediately followed by PASS succeeds.
            printStream.print("USER alice" + CRLF);
            assertThat(reader.readLine()).isEqualTo("+OK");
            printStream.print("PASS secret" + CRLF);
            assertThat(reader.readLine()).isEqualTo("+OK");
        });
    }

    @Test
    public void authXoauth2FailureHandlingAndContinuation() throws Exception {
        greenMail.getUserManager().createUser("oauth@localhost", "oauth@localhost", "valid-token");
        String malformedPayload = base64("user=oauth@localhost");
        String blankUser = base64("user=   \u0001auth=Bearer valid-token\u0001\u0001");
        String unknownUser = base64("user=nobody@localhost\u0001auth=Bearer valid-token\u0001\u0001");
        String wrongToken = base64("user=oauth@localhost\u0001auth=Bearer wrong-token\u0001\u0001");
        String validToken = base64("user=oauth@localhost\u0001auth=Bearer valid-token\u0001\u0001");

        withConnection((printStream, reader) -> {
            assertThat(reader.readLine()).startsWith("+OK POP3 GreenMail Server v");

            // Undecodable base64: direct -ERR (RFC 5034 §4).
            printStream.print("AUTH XOAUTH2 !!!not-base64!!!" + CRLF);
            assertThat(reader.readLine()).startsWith("-ERR Authentication failed, expected base64 encoding");

            // Malformed XOAUTH2 payload: direct -ERR.
            printStream.print("AUTH XOAUTH2 " + malformedPayload + CRLF);
            assertThat(reader.readLine()).startsWith("-ERR Authentication failed, expected XOAUTH2 format");

            // Blank username: direct -ERR.
            printStream.print("AUTH XOAUTH2 " + blankUser + CRLF);
            assertThat(reader.readLine()).isEqualTo("-ERR Authentication failed: empty username");

            // Unknown user and wrong token: direct -ERR (keeps session synchronized and compatible with Angus Mail).
            printStream.print("AUTH XOAUTH2 " + unknownUser + CRLF);
            assertThat(reader.readLine()).startsWith("-ERR Authentication failed");

            printStream.print("AUTH XOAUTH2 " + wrongToken + CRLF);
            assertThat(reader.readLine()).startsWith("-ERR Authentication failed");

            // Two-step continuation with valid credentials succeeds.
            printStream.print("AUTH XOAUTH2" + CRLF);
            assertThat(reader.readLine()).isEqualTo(AuthCommand.CONTINUATION);
            printStream.print(validToken + CRLF);
            assertThat(reader.readLine()).isEqualTo("+OK");
        });
    }

    @Test
    public void authPlainRejectsBlankUsernameEvenWhenAuthDisabled() throws Exception {
        greenMail.getUserManager().setAuthRequired(false);
        String blankAuthcid = base64("\u0000   \u0000anypass");

        withConnection((printStream, reader) -> {
            assertThat(reader.readLine()).startsWith("+OK POP3 GreenMail Server v");
            printStream.print("AUTH PLAIN " + blankAuthcid + CRLF);
            assertThat(reader.readLine()).isEqualTo("-ERR Authentication failed: empty username");
        });
    }

    @Test
    public void authRejectsMalformedUtf8InBase64Payloads() throws Exception {
        greenMail.getUserManager().createUser("utf8@localhost", "utf8", "pwd");
        // Valid Base64 wrapping invalid UTF-8 bytes (0xFF, 0xFE)
        String invalidUtf8Plain = Base64.getEncoder().encodeToString(
            new byte[]{0, 'u', 't', 'f', '8', (byte) 0xFF, 0, 'p', 'w', 'd'});
        String invalidUtf8Bytes = Base64.getEncoder().encodeToString(new byte[]{(byte) 0xFF, (byte) 0xFE});

        withConnection((printStream, reader) -> {
            assertThat(reader.readLine()).startsWith("+OK POP3 GreenMail Server v");

            printStream.print("AUTH PLAIN " + invalidUtf8Plain + CRLF);
            assertThat(reader.readLine()).contains("-ERR Authentication failed").contains("Invalid UTF-8 encoding");

            printStream.print("AUTH LOGIN " + invalidUtf8Bytes + CRLF);
            assertThat(reader.readLine()).contains("-ERR Authentication failed").contains("Invalid UTF-8 encoding");

            printStream.print("AUTH XOAUTH2 " + invalidUtf8Bytes + CRLF);
            assertThat(reader.readLine()).contains("-ERR Authentication failed").contains("Invalid UTF-8 encoding");

            printStream.print("AUTH OAUTHBEARER " + invalidUtf8Bytes + CRLF);
            assertThat(reader.readLine()).contains("-ERR Authentication failed").contains("Invalid UTF-8 encoding");

            // Session remains synchronized and valid auth succeeds.
            printStream.print("AUTH PLAIN " + base64("\u0000utf8\u0000pwd") + CRLF);
            assertThat(reader.readLine()).isEqualTo("+OK");
        });
    }

    @Test
    public void noArgCommandsRejectTrailingArgumentsAndSpaces() throws Exception {
        String to = "test@localhost";
        GreenMailUser user = greenMail.setUser(to, "pwd");
        MailFolder inbox = greenMail.getManagers().getImapHostManager().getFolder(user, "INBOX");
        inbox.store(GreenMailUtil.newMimeMessage("Subject: s\r\nFrom: f@localhost\r\n\r\nbody\r\n"));

        withConnection((printStream, reader) -> {
            assertThat(reader.readLine()).startsWith("+OK POP3 GreenMail Server v");

            // AUTHORIZATION state no-arg commands: CAPA, STLS, QUIT.
            printStream.print("CAPA extra" + CRLF);
            assertThat(reader.readLine()).isEqualTo("-ERR Required syntax: CAPA");
            printStream.print("CAPA " + CRLF);
            assertThat(reader.readLine()).isEqualTo("-ERR Required syntax: CAPA");

            printStream.print("STLS extra" + CRLF);
            assertThat(reader.readLine()).isEqualTo("-ERR Required syntax: STLS");
            printStream.print("STLS " + CRLF);
            assertThat(reader.readLine()).isEqualTo("-ERR Required syntax: STLS");

            // Rejected QUIT must not close the connection.
            printStream.print("QUIT extra" + CRLF);
            assertThat(reader.readLine()).isEqualTo("-ERR Required syntax: QUIT");

            // Authenticate to TRANSACTION state.
            printStream.print("USER " + to + CRLF);
            assertThat(reader.readLine()).isEqualTo("+OK");
            printStream.print("PASS pwd" + CRLF);
            assertThat(reader.readLine()).isEqualTo("+OK");

            printStream.print("DELE 1" + CRLF);
            assertThat(reader.readLine()).startsWith("+OK");

            // TRANSACTION state no-arg commands: STAT, NOOP, RSET, CAPA, QUIT.
            printStream.print("STAT extra" + CRLF);
            assertThat(reader.readLine()).isEqualTo("-ERR Required syntax: STAT");
            printStream.print("STAT " + CRLF);
            assertThat(reader.readLine()).isEqualTo("-ERR Required syntax: STAT");

            printStream.print("NOOP extra" + CRLF);
            assertThat(reader.readLine()).isEqualTo("-ERR Required syntax: NOOP");
            printStream.print("NOOP " + CRLF);
            assertThat(reader.readLine()).isEqualTo("-ERR Required syntax: NOOP");

            // Rejected RSET must not undelete message 1.
            printStream.print("RSET extra" + CRLF);
            assertThat(reader.readLine()).isEqualTo("-ERR Required syntax: RSET");
            printStream.print("RSET " + CRLF);
            assertThat(reader.readLine()).isEqualTo("-ERR Required syntax: RSET");
            printStream.print("STAT" + CRLF);
            assertThat(reader.readLine()).isEqualTo("+OK 0 0");

            printStream.print("CAPA extra" + CRLF);
            assertThat(reader.readLine()).isEqualTo("-ERR Required syntax: CAPA");

            // Rejected QUIT must not expunge message 1 or close the connection.
            printStream.print("QUIT " + CRLF);
            assertThat(reader.readLine()).isEqualTo("-ERR Required syntax: QUIT");
            assertThat(inbox.getMessages()).hasSize(1);

            // Valid RSET and QUIT still succeed.
            printStream.print("RSET" + CRLF);
            assertThat(reader.readLine()).isEqualTo("+OK maildrop has 1 messages undeleted.");
            printStream.print("QUIT" + CRLF);
            assertThat(reader.readLine()).startsWith("+OK");
        });

        assertThat(inbox.getMessages()).hasSize(1);
    }

    @Test
    public void oversizedCommandLineReturnsErrAndKeepsSessionSynced() throws Exception {
        String to = "test@localhost";
        greenMail.setUser(to, "pwd");
        String oversized = "NOOP " + "A".repeat(Pop3Handler.MAX_COMMAND_LINE_LENGTH + 5000);

        withConnection((printStream, reader) -> {
            assertThat(reader.readLine()).startsWith("+OK POP3 GreenMail Server v");

            // Oversized line after USER clears pending USER and keeps stream synchronized.
            printStream.print("USER " + to + CRLF);
            assertThat(reader.readLine()).isEqualTo("+OK");
            printStream.print(oversized + CRLF);
            assertThat(reader.readLine()).isEqualTo("-ERR Command line too long");
            printStream.print("PASS pwd" + CRLF);
            assertThat(reader.readLine()).isEqualTo("-ERR USER required");

            // Normal login succeeds on the same connection.
            printStream.print("USER " + to + CRLF);
            assertThat(reader.readLine()).isEqualTo("+OK");
            printStream.print("PASS pwd" + CRLF);
            assertThat(reader.readLine()).isEqualTo("+OK");

            // Oversized line in TRANSACTION state is rejected and drained cleanly.
            printStream.print(oversized + CRLF);
            assertThat(reader.readLine()).isEqualTo("-ERR Command line too long");
            printStream.print("STAT" + CRLF);
            assertThat(reader.readLine()).isEqualTo("+OK 0 0");
        });
    }

    @Test
    public void eightBitIso88591PasswordDecodesExplicitly() throws Exception {
        String to = "latin1@localhost";
        String latin1Password = "pässwörd";
        greenMail.setUser(to, to, latin1Password);

        try (Socket socket = new Socket(hostAddress, port);
             PrintStream printStream = new PrintStream(socket.getOutputStream(), false, StandardCharsets.ISO_8859_1);
             BufferedReader reader = new BufferedReader(
                 new InputStreamReader(socket.getInputStream(), StandardCharsets.ISO_8859_1))) {
            assertThat(reader.readLine()).startsWith("+OK POP3 GreenMail Server v");
            printStream.print("USER " + to + CRLF);
            printStream.flush();
            assertThat(reader.readLine()).isEqualTo("+OK");
            printStream.print("PASS " + latin1Password + CRLF);
            printStream.flush();
            assertThat(reader.readLine()).isEqualTo("+OK");
            printStream.print("QUIT" + CRLF);
            printStream.flush();
            assertThat(reader.readLine()).startsWith("+OK");
        }
    }

    @Test
    public void stateMachineRejectsCommandsInWrongStateApopAndQuitInAuthorization() throws Exception {
        String to = "test@localhost";
        greenMail.setUser(to, "pwd");

        // 1) AUTHORIZATION state: TRANSACTION-only commands rejected, APOP unsupported, QUIT closes cleanly.
        try (Socket socket = new Socket(hostAddress, port);
             PrintStream printStream = new PrintStream(socket.getOutputStream());
             BufferedReader reader = new BufferedReader(new InputStreamReader(socket.getInputStream()))) {
            assertThat(reader.readLine()).startsWith("+OK POP3 GreenMail Server v");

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
                printStream.print(entry[0] + CRLF);
                assertThat(reader.readLine())
                    .as("AUTHORIZATION command '%s'", entry[0])
                    .isEqualTo("-ERR Command '" + entry[1] + "' not valid for this state");
            }

            // APOP returns -ERR APOP not supported and clears any pending USER.
            printStream.print("USER " + to + CRLF);
            assertThat(reader.readLine()).isEqualTo("+OK");
            printStream.print("APOP " + to + " deadbeef" + CRLF);
            assertThat(reader.readLine()).isEqualTo("-ERR APOP not supported");
            printStream.print("PASS pwd" + CRLF);
            assertThat(reader.readLine()).isEqualTo("-ERR USER required");

            // QUIT in AUTHORIZATION state succeeds and closes connection cleanly.
            printStream.print("QUIT" + CRLF);
            assertThat(reader.readLine()).startsWith("+OK");
            assertThat(reader.readLine()).isNull();
        }

        // 2) TRANSACTION state: AUTHORIZATION-only commands rejected.
        withConnection((printStream, reader) -> {
            assertThat(reader.readLine()).startsWith("+OK POP3 GreenMail Server v");
            printStream.print("USER " + to + CRLF);
            assertThat(reader.readLine()).isEqualTo("+OK");
            printStream.print("PASS pwd" + CRLF);
            assertThat(reader.readLine()).isEqualTo("+OK");

            String[][] txRejected = {
                {"USER " + to, "USER"},
                {"PASS pwd", "PASS"},
                {"AUTH PLAIN " + base64("\u0000" + to + "\u0000pwd"), "AUTH"},
                {"APOP " + to + " deadbeef", "APOP"},
                {"STLS", "STLS"}
            };
            for (String[] entry : txRejected) {
                printStream.print(entry[0] + CRLF);
                assertThat(reader.readLine())
                    .as("TRANSACTION command '%s'", entry[0])
                    .isEqualTo("-ERR Command '" + entry[1] + "' not valid for this state");
            }
        });
    }

    @Test
    public void stlsHidesStlsFromCapaAndResetsPendingUser() throws Exception {
        String to = "stls@localhost";
        greenMail.setUser(to, "pwd");

        try (Socket plainSocket = new Socket(hostAddress, port)) {
            PrintStream plainOut = new PrintStream(plainSocket.getOutputStream(), false, StandardCharsets.ISO_8859_1);
            BufferedReader plainIn = new BufferedReader(
                new InputStreamReader(plainSocket.getInputStream(), StandardCharsets.ISO_8859_1));

            assertThat(plainIn.readLine()).startsWith("+OK POP3 GreenMail Server v");

            // Pre-STLS CAPA advertises STLS.
            plainOut.print("CAPA" + CRLF);
            plainOut.flush();
            assertThat(plainIn.readLine()).startsWith("+OK");
            List<String> preTlsCaps = new ArrayList<>();
            String line;
            while ((line = plainIn.readLine()) != null && !".".equals(line)) {
                preTlsCaps.add(line);
            }
            assertThat(line).isEqualTo(".");
            assertThat(preTlsCaps).contains("STLS");

            // Select USER before STLS, then upgrade to TLS.
            plainOut.print("USER " + to + CRLF);
            plainOut.flush();
            assertThat(plainIn.readLine()).isEqualTo("+OK");

            plainOut.print("STLS" + CRLF);
            plainOut.flush();
            assertThat(plainIn.readLine()).startsWith("+OK");

            SSLSocket sslSocket = (SSLSocket) DummySSLSocketFactory.getDefault()
                .createSocket(plainSocket, hostAddress, port, true);
            sslSocket.startHandshake();

            PrintStream tlsOut = new PrintStream(sslSocket.getOutputStream(), false, StandardCharsets.ISO_8859_1);
            BufferedReader tlsIn = new BufferedReader(
                new InputStreamReader(sslSocket.getInputStream(), StandardCharsets.ISO_8859_1));

            // Post-STLS CAPA must omit STLS (RFC 2595 §4).
            tlsOut.print("CAPA" + CRLF);
            tlsOut.flush();
            assertThat(tlsIn.readLine()).startsWith("+OK");
            List<String> postTlsCaps = new ArrayList<>();
            while ((line = tlsIn.readLine()) != null && !".".equals(line)) {
                postTlsCaps.add(line);
            }
            assertThat(line).isEqualTo(".");
            assertThat(postTlsCaps).doesNotContain("STLS");
            assertThat(postTlsCaps).contains("UIDL", "TOP", "USER");

            // Pre-STLS USER must have been cleared by STLS, so PASS without re-issuing USER fails.
            tlsOut.print("PASS pwd" + CRLF);
            tlsOut.flush();
            assertThat(tlsIn.readLine()).isEqualTo("-ERR USER required");

            // Re-authenticating over TLS succeeds.
            tlsOut.print("USER " + to + CRLF);
            tlsOut.flush();
            assertThat(tlsIn.readLine()).isEqualTo("+OK");
            tlsOut.print("PASS pwd" + CRLF);
            tlsOut.flush();
            assertThat(tlsIn.readLine()).isEqualTo("+OK");
            tlsOut.print("QUIT" + CRLF);
            tlsOut.flush();
            assertThat(tlsIn.readLine()).startsWith("+OK");
        }
    }

    @Test
    public void capaAdvertisesRespCodesInAuthorizationAndTransactionStates() throws Exception {
        String to = "test@localhost";
        greenMail.setUser(to, "pwd");

        withConnection((printStream, reader) -> {
            assertThat(reader.readLine()).startsWith("+OK POP3 GreenMail Server v");

            // RFC 2449 §§6.4, 8: RESP-CODES must be advertised in AUTHORIZATION state when
            // extended response codes such as [IN-USE] are emitted.
            printStream.print("CAPA" + CRLF);
            assertThat(reader.readLine()).startsWith("+OK");
            List<String> authCaps = new ArrayList<>();
            String line;
            while ((line = reader.readLine()) != null && !".".equals(line)) {
                authCaps.add(line);
            }
            assertThat(line).isEqualTo(".");
            assertThat(authCaps).contains("RESP-CODES");

            printStream.print("USER " + to + CRLF);
            assertThat(reader.readLine()).isEqualTo("+OK");
            printStream.print("PASS pwd" + CRLF);
            assertThat(reader.readLine()).isEqualTo("+OK");

            // RFC 2449 §6.4: RESP-CODES is announced in both AUTHORIZATION and TRANSACTION states.
            printStream.print("CAPA" + CRLF);
            assertThat(reader.readLine()).startsWith("+OK");
            List<String> txCaps = new ArrayList<>();
            while ((line = reader.readLine()) != null && !".".equals(line)) {
                txCaps.add(line);
            }
            assertThat(line).isEqualTo(".");
            assertThat(txCaps).contains("RESP-CODES");
        });
    }

    @Test
    public void capaAdvertisesAllSupportedSaslMechanisms() throws Exception {
        withConnection((printStream, reader) -> {
            assertThat(reader.readLine()).startsWith("+OK POP3 GreenMail Server v");
            printStream.print("CAPA" + CRLF);
            assertThat(reader.readLine()).startsWith("+OK");
            List<String> caps = new ArrayList<>();
            String line;
            while ((line = reader.readLine()) != null && !".".equals(line)) {
                caps.add(line);
            }
            assertThat(line).isEqualTo(".");
            assertThat(caps).contains("SASL PLAIN LOGIN XOAUTH2 OAUTHBEARER");
        });
    }

    @Test
    public void authLoginContinuationInitialResponseValidationAndErrors() throws Exception {
        greenMail.getUserManager().createUser("login@localhost", "loginuser", "loginpass");
        String userB64 = base64("loginuser");
        String passB64 = base64("loginpass");
        String wrongPassB64 = base64("wrongpass");
        String unknownUserB64 = base64("nobody");
        String blankUserB64 = base64("   ");
        String crlfUserB64 = base64("loginuser\r\n+OK injected");
        String crlfPassB64 = base64("loginpass\r\n+OK injected");

        // Error and validation cases + two-step login success
        withConnection((printStream, reader) -> {
            assertThat(reader.readLine()).startsWith("+OK POP3 GreenMail Server v");

            // Cancel at username prompt
            printStream.print("AUTH LOGIN" + CRLF);
            assertThat(reader.readLine()).isEqualTo(AuthCommand.LOGIN_USERNAME_CHALLENGE);
            printStream.print("*" + CRLF);
            assertThat(reader.readLine()).isEqualTo("-ERR Authentication cancelled");

            // Cancel at password prompt
            printStream.print("AUTH LOGIN " + userB64 + CRLF);
            assertThat(reader.readLine()).isEqualTo(AuthCommand.LOGIN_PASSWORD_CHALLENGE);
            printStream.print("*" + CRLF);
            assertThat(reader.readLine()).isEqualTo("-ERR Authentication cancelled");

            // Undecodable base64 username
            printStream.print("AUTH LOGIN !!!bad!!!" + CRLF);
            assertThat(reader.readLine()).startsWith("-ERR Authentication failed, expected base64 encoding");

            // Undecodable base64 password
            printStream.print("AUTH LOGIN " + userB64 + CRLF);
            assertThat(reader.readLine()).isEqualTo(AuthCommand.LOGIN_PASSWORD_CHALLENGE);
            printStream.print("!!!bad!!!" + CRLF);
            assertThat(reader.readLine()).startsWith("-ERR Authentication failed, expected base64 encoding");

            // Empty initial response ("="), empty continuation, blank username, and CR/LF injection
            // in username are rejected immediately without prompting for a password.
            printStream.print("AUTH LOGIN =" + CRLF);
            assertThat(reader.readLine()).isEqualTo("-ERR Authentication failed: invalid credentials");

            printStream.print("AUTH LOGIN" + CRLF);
            assertThat(reader.readLine()).isEqualTo(AuthCommand.LOGIN_USERNAME_CHALLENGE);
            printStream.print(CRLF);
            assertThat(reader.readLine()).isEqualTo("-ERR Authentication failed: invalid credentials");

            printStream.print("AUTH LOGIN " + blankUserB64 + CRLF);
            assertThat(reader.readLine()).isEqualTo("-ERR Authentication failed: invalid credentials");

            printStream.print("AUTH LOGIN " + crlfUserB64 + CRLF);
            assertThat(reader.readLine()).isEqualTo("-ERR Authentication failed: invalid credentials");

            printStream.print("AUTH LOGIN " + userB64 + CRLF);
            assertThat(reader.readLine()).isEqualTo(AuthCommand.LOGIN_PASSWORD_CHALLENGE);
            printStream.print(crlfPassB64 + CRLF);
            assertThat(reader.readLine()).isEqualTo("-ERR Authentication failed: invalid credentials");

            // Unknown user and wrong password rejected
            printStream.print("AUTH LOGIN " + unknownUserB64 + CRLF);
            assertThat(reader.readLine()).isEqualTo(AuthCommand.LOGIN_PASSWORD_CHALLENGE);
            printStream.print(passB64 + CRLF);
            assertThat(reader.readLine()).startsWith("-ERR Authentication failed");

            printStream.print("AUTH LOGIN " + userB64 + CRLF);
            assertThat(reader.readLine()).isEqualTo(AuthCommand.LOGIN_PASSWORD_CHALLENGE);
            printStream.print(wrongPassB64 + CRLF);
            assertThat(reader.readLine()).isEqualTo("-ERR Authentication failed: Invalid password");

            // Valid two-step AUTH LOGIN succeeds
            printStream.print("AUTH LOGIN" + CRLF);
            assertThat(reader.readLine()).isEqualTo(AuthCommand.LOGIN_USERNAME_CHALLENGE);
            printStream.print(userB64 + CRLF);
            assertThat(reader.readLine()).isEqualTo(AuthCommand.LOGIN_PASSWORD_CHALLENGE);
            printStream.print(passB64 + CRLF);
            assertThat(reader.readLine()).isEqualTo("+OK");
            printStream.print("STAT" + CRLF);
            assertThat(reader.readLine()).isEqualTo("+OK 0 0");
        });

        // Valid initial-response AUTH LOGIN succeeds
        withConnection((printStream, reader) -> {
            assertThat(reader.readLine()).startsWith("+OK POP3 GreenMail Server v");
            printStream.print("AUTH LOGIN " + userB64 + CRLF);
            assertThat(reader.readLine()).isEqualTo(AuthCommand.LOGIN_PASSWORD_CHALLENGE);
            printStream.print(passB64 + CRLF);
            assertThat(reader.readLine()).isEqualTo("+OK");
        });

        // Auto-creates user when authentication is disabled
        greenMail.getUserManager().setAuthRequired(false);
        withConnection((printStream, reader) -> {
            assertThat(reader.readLine()).startsWith("+OK POP3 GreenMail Server v");
            printStream.print("AUTH LOGIN " + base64("autologin@localhost") + CRLF);
            assertThat(reader.readLine()).isEqualTo(AuthCommand.LOGIN_PASSWORD_CHALLENGE);
            printStream.print(base64("anypass") + CRLF);
            assertThat(reader.readLine()).isEqualTo("+OK");
        });
    }

    @Test
    public void authOAuthBearerSuccessContinuationAndRfc7628ErrorChallengeFlow() throws Exception {
        greenMail.getUserManager().createUser("bearer@localhost", "bearer@localhost", "valid-token");
        String validPayload = base64("n,a=bearer@localhost,\u0001host=localhost\u0001port=3110\u0001auth=Bearer valid-token\u0001\u0001");
        String wrongTokenPayload = base64("n,a=bearer@localhost,\u0001auth=Bearer wrong-token\u0001\u0001");
        String unknownUserPayload = base64("n,a=nobody@localhost,\u0001auth=Bearer valid-token\u0001\u0001");
        String blankUserPayload = base64("n,a=   ,\u0001auth=Bearer valid-token\u0001\u0001");
        String malformedPayload = base64("n,a=bearer@localhost,\u0001");
        String dummyAck = "AQ==";

        // Error challenge flows + initial-response success
        withConnection((printStream, reader) -> {
            assertThat(reader.readLine()).startsWith("+OK POP3 GreenMail Server v");

            // Undecodable base64: direct -ERR without error challenge (RFC 5034 §4).
            printStream.print("AUTH OAUTHBEARER !!!not-base64!!!" + CRLF);
            assertThat(reader.readLine()).startsWith("-ERR Authentication failed, expected base64 encoding");

            // "=" empty initial response: RFC 7628 JSON error challenge -> AQ== -> -ERR.
            printStream.print("AUTH OAUTHBEARER =" + CRLF);
            assertThat(reader.readLine()).isEqualTo(AuthCommand.OAUTHBEARER_ERROR_CHALLENGE);
            printStream.print(dummyAck + CRLF);
            assertThat(reader.readLine()).startsWith("-ERR Authentication failed, expected OAUTHBEARER format");

            // Malformed payload: JSON error challenge -> AQ== -> -ERR.
            printStream.print("AUTH OAUTHBEARER " + malformedPayload + CRLF);
            assertThat(reader.readLine()).isEqualTo(AuthCommand.OAUTHBEARER_ERROR_CHALLENGE);
            printStream.print(dummyAck + CRLF);
            assertThat(reader.readLine()).startsWith("-ERR Authentication failed, expected OAUTHBEARER format");

            // Blank username: JSON error challenge -> AQ== -> -ERR.
            printStream.print("AUTH OAUTHBEARER " + blankUserPayload + CRLF);
            assertThat(reader.readLine()).isEqualTo(AuthCommand.OAUTHBEARER_ERROR_CHALLENGE);
            printStream.print(dummyAck + CRLF);
            assertThat(reader.readLine()).isEqualTo("-ERR Authentication failed: empty username");

            // Unknown user: JSON error challenge -> AQ== -> -ERR.
            printStream.print("AUTH OAUTHBEARER " + unknownUserPayload + CRLF);
            assertThat(reader.readLine()).isEqualTo(AuthCommand.OAUTHBEARER_ERROR_CHALLENGE);
            printStream.print(dummyAck + CRLF);
            assertThat(reader.readLine()).startsWith("-ERR Authentication failed");

            // Wrong token: JSON error challenge -> AQ== -> -ERR.
            printStream.print("AUTH OAUTHBEARER " + wrongTokenPayload + CRLF);
            assertThat(reader.readLine()).isEqualTo(AuthCommand.OAUTHBEARER_ERROR_CHALLENGE);
            printStream.print(dummyAck + CRLF);
            assertThat(reader.readLine()).isEqualTo("-ERR Authentication failed: Invalid password");

            // Cancel during error challenge with "*".
            printStream.print("AUTH OAUTHBEARER " + wrongTokenPayload + CRLF);
            assertThat(reader.readLine()).isEqualTo(AuthCommand.OAUTHBEARER_ERROR_CHALLENGE);
            printStream.print("*" + CRLF);
            assertThat(reader.readLine()).isEqualTo("-ERR Authentication cancelled");

            // Invalid base64 acknowledgement during error challenge.
            printStream.print("AUTH OAUTHBEARER " + wrongTokenPayload + CRLF);
            assertThat(reader.readLine()).isEqualTo(AuthCommand.OAUTHBEARER_ERROR_CHALLENGE);
            printStream.print("!!!bad-ack!!!" + CRLF);
            assertThat(reader.readLine()).startsWith("-ERR Authentication failed, expected base64 encoding");

            // Non-%x01 valid base64 acknowledgement during error challenge (RFC 7628 §3.2.2).
            printStream.print("AUTH OAUTHBEARER " + wrongTokenPayload + CRLF);
            assertThat(reader.readLine()).isEqualTo(AuthCommand.OAUTHBEARER_ERROR_CHALLENGE);
            printStream.print(base64("not-ctrl-a") + CRLF);
            assertThat(reader.readLine()).isEqualTo("-ERR Authentication failed, expected OAUTHBEARER error acknowledgement");

            // Valid initial-response AUTH OAUTHBEARER succeeds.
            printStream.print("AUTH OAUTHBEARER " + validPayload + CRLF);
            assertThat(reader.readLine()).isEqualTo("+OK");
            printStream.print("STAT" + CRLF);
            assertThat(reader.readLine()).isEqualTo("+OK 0 0");
        });

        // Valid initial-response AUTH OAUTHBEARER with multiple SP after "Bearer" (RFC 7628 §3.1) succeeds.
        String multiSpacePayload = base64("n,a=bearer@localhost,\u0001auth=Bearer   valid-token\u0001\u0001");
        withConnection((printStream, reader) -> {
            assertThat(reader.readLine()).startsWith("+OK POP3 GreenMail Server v");
            printStream.print("AUTH OAUTHBEARER " + multiSpacePayload + CRLF);
            assertThat(reader.readLine()).isEqualTo("+OK");
        });

        // Two-step continuation AUTH OAUTHBEARER + [IN-USE] lock contention while active
        try (Socket s1 = new Socket(hostAddress, port);
             PrintStream out1 = new PrintStream(s1.getOutputStream());
             BufferedReader in1 = new BufferedReader(new InputStreamReader(s1.getInputStream()))) {
            assertThat(in1.readLine()).startsWith("+OK POP3 GreenMail Server v");
            out1.print("AUTH OAUTHBEARER" + CRLF);
            assertThat(in1.readLine()).isEqualTo(AuthCommand.CONTINUATION);
            out1.print(validPayload + CRLF);
            assertThat(in1.readLine()).isEqualTo("+OK");

            // Concurrent OAUTHBEARER login gets direct -ERR [IN-USE] (not invalid_token challenge).
            withConnection((out2, in2) -> {
                assertThat(in2.readLine()).startsWith("+OK POP3 GreenMail Server v");
                out2.print("AUTH OAUTHBEARER " + validPayload + CRLF);
                assertThat(in2.readLine()).startsWith("-ERR [IN-USE]");
            });

            out1.print("QUIT" + CRLF);
            assertThat(in1.readLine()).startsWith("+OK");
        }

        // Auto-creates user when authentication is disabled
        greenMail.getUserManager().setAuthRequired(false);
        String autoPayload = base64("n,a=autobearer@localhost,\u0001auth=Bearer   anytoken\u0001\u0001");
        withConnection((printStream, reader) -> {
            assertThat(reader.readLine()).startsWith("+OK POP3 GreenMail Server v");
            printStream.print("AUTH OAUTHBEARER " + autoPayload + CRLF);
            assertThat(reader.readLine()).isEqualTo("+OK");
        });
    }

    @Test
    public void errResponsesAreSanitizedAndCappedAt512Octets() throws Exception {
        greenMail.getUserManager().setAuthRequired(true);
        String longToken = "X".repeat(1000);
        String longUserWithControls = "user\u0007\t\u007F" + "u".repeat(1000);

        try (Socket socket = new Socket(hostAddress, port);
             PrintStream out = new PrintStream(socket.getOutputStream(), false, StandardCharsets.ISO_8859_1);
             InputStream in = socket.getInputStream()) {
            assertThat(readCrlfLine(in)).startsWith("+OK POP3 GreenMail Server v");

            // 1) Oversized unrecognized command
            out.print(longToken + CRLF);
            out.flush();
            String resp = readCrlfLine(in);
            assertValidErrLine(resp);
            assertThat(resp.length()).isEqualTo(Pop3Connection.MAX_STATUS_LINE_LENGTH);
            assertThat(resp).startsWith("-ERR Command 'XXXX");

            // 2) Unrecognized command with NUL, TAB, BEL, DEL
            out.print("FOO\u0000\t\u0007\u007FBAR" + CRLF);
            out.flush();
            resp = readCrlfLine(in);
            assertValidErrLine(resp);
            assertThat(resp).isEqualTo("-ERR Command 'FOOBAR' not recognized");

            // 3) Oversized unsupported AUTH mechanism with control characters
            out.print("AUTH MECH\u0000\t" + longToken + CRLF);
            out.flush();
            resp = readCrlfLine(in);
            assertValidErrLine(resp);
            assertThat(resp.length()).isEqualTo(Pop3Connection.MAX_STATUS_LINE_LENGTH);
            assertThat(resp).startsWith("-ERR Required syntax: AUTH mechanism <MECHXXXX");

            // 4) Oversized unknown printable-ASCII USER argument
            out.print("USER user" + "u".repeat(1000) + CRLF);
            out.flush();
            resp = readCrlfLine(in);
            assertValidErrLine(resp);
            assertThat(resp.length()).isEqualTo(Pop3Connection.MAX_STATUS_LINE_LENGTH);
            assertThat(resp).startsWith("-ERR Unable to find or create user 'useruuuu");

            // 5) Oversized unknown username in AUTH PLAIN (with control chars)
            out.print("AUTH PLAIN " + base64("\u0000" + longUserWithControls + "\u0000pwd") + CRLF);
            out.flush();
            resp = readCrlfLine(in);
            assertValidErrLine(resp);
            assertThat(resp.length()).isEqualTo(Pop3Connection.MAX_STATUS_LINE_LENGTH);
            assertThat(resp).startsWith("-ERR Authentication failed: User <useruuuu");

            // 6) Oversized unknown username in AUTH LOGIN (with NUL and TAB)
            out.print("AUTH LOGIN " + base64("login\u0000\t" + "u".repeat(1000)) + CRLF);
            out.flush();
            assertThat(readCrlfLine(in)).isEqualTo(AuthCommand.LOGIN_PASSWORD_CHALLENGE);
            out.print(base64("pwd") + CRLF);
            out.flush();
            resp = readCrlfLine(in);
            assertValidErrLine(resp);
            assertThat(resp.length()).isEqualTo(Pop3Connection.MAX_STATUS_LINE_LENGTH);
            assertThat(resp).startsWith("-ERR Authentication failed: User <loginuuuu");

            // 7) Oversized unknown username in AUTH XOAUTH2 (with control chars)
            out.print("AUTH XOAUTH2 " + base64("user=" + longUserWithControls + "\u0001auth=Bearer tok\u0001\u0001") + CRLF);
            out.flush();
            resp = readCrlfLine(in);
            assertValidErrLine(resp);
            assertThat(resp.length()).isEqualTo(Pop3Connection.MAX_STATUS_LINE_LENGTH);
            assertThat(resp).startsWith("-ERR Authentication failed: User <useruuuu");

            // 8) Oversized unknown username in AUTH OAUTHBEARER (via failOAuthBearer)
            out.print("AUTH OAUTHBEARER " + base64("n,a=" + longUserWithControls + ",\u0001auth=Bearer tok\u0001\u0001") + CRLF);
            out.flush();
            assertThat(readCrlfLine(in)).isEqualTo(AuthCommand.OAUTHBEARER_ERROR_CHALLENGE);
            out.print(base64("\u0001") + CRLF);
            out.flush();
            resp = readCrlfLine(in);
            assertValidErrLine(resp);
            assertThat(resp.length()).isEqualTo(Pop3Connection.MAX_STATUS_LINE_LENGTH);
            assertThat(resp).startsWith("-ERR Authentication failed: User <useruuuu");

            // Session remains cleanly synchronized
            out.print("QUIT" + CRLF);
            out.flush();
            assertThat(readCrlfLine(in)).startsWith("+OK");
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
        try (Socket socket = new Socket(hostAddress, port);
             PrintStream out = new PrintStream(socket.getOutputStream(), false, StandardCharsets.ISO_8859_1);
             InputStream in = socket.getInputStream()) {
            assertThat(readCrlfLine(in)).startsWith("+OK POP3 GreenMail Server v");

            for (String invalid : invalidUsernames) {
                out.print("USER " + invalid + CRLF);
                out.flush();
                assertThat(readCrlfLine(in))
                    .as("USER with invalid username (len=%d)", invalid.length())
                    .isEqualTo("-ERR Required syntax: USER <username>");
            }

            assertThat(greenMail.getUserManager().listUser()).isEmpty();

            // Boundary printable non-whitespace US-ASCII (0x21 '!' and 0x7E '~') is accepted.
            String validBoundaryUser = "!valid~@localhost";
            out.print("USER " + validBoundaryUser + CRLF);
            out.flush();
            assertThat(readCrlfLine(in)).isEqualTo("+OK");

            out.print("PASS anypass" + CRLF);
            out.flush();
            assertThat(readCrlfLine(in)).isEqualTo("+OK");

            out.print("QUIT" + CRLF);
            out.flush();
            assertThat(readCrlfLine(in)).startsWith("+OK");
        }
        assertThat(greenMail.getUserManager().getUser("!valid~@localhost")).isNotNull();

        // When authRequired == true, invalid USER arguments must also be rejected and clear pending USER.
        greenMail.getUserManager().setAuthRequired(true);
        greenMail.setUser("alice@localhost", "alice", "secret");
        try (Socket socket = new Socket(hostAddress, port);
             PrintStream out = new PrintStream(socket.getOutputStream(), false, StandardCharsets.ISO_8859_1);
             InputStream in = socket.getInputStream()) {
            assertThat(readCrlfLine(in)).startsWith("+OK POP3 GreenMail Server v");

            for (String invalid : invalidUsernames) {
                out.print("USER " + invalid + CRLF);
                out.flush();
                assertThat(readCrlfLine(in))
                    .as("USER with invalid username (authRequired=true, len=%d)", invalid.length())
                    .isEqualTo("-ERR Required syntax: USER <username>");
            }

            // Invalid USER after a valid USER clears the pending user so PASS is rejected.
            out.print("USER alice" + CRLF);
            out.flush();
            assertThat(readCrlfLine(in)).isEqualTo("+OK");
            out.print("USER \t" + CRLF);
            out.flush();
            assertThat(readCrlfLine(in)).isEqualTo("-ERR Required syntax: USER <username>");
            out.print("PASS secret" + CRLF);
            out.flush();
            assertThat(readCrlfLine(in)).isEqualTo("-ERR USER required");

            out.print("QUIT" + CRLF);
            out.flush();
            assertThat(readCrlfLine(in)).startsWith("+OK");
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
