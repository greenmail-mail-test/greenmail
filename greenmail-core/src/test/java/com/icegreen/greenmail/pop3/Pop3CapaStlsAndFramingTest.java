package com.icegreen.greenmail.pop3;

import com.icegreen.greenmail.junit.GreenMailRule;
import com.icegreen.greenmail.pop3.commands.AuthCommand;
import com.icegreen.greenmail.store.MailFolder;
import com.icegreen.greenmail.test.Pop3TestClient;
import com.icegreen.greenmail.test.SaslTestUtil;
import com.icegreen.greenmail.user.GreenMailUser;
import com.icegreen.greenmail.util.GreenMail;
import com.icegreen.greenmail.util.ServerSetupTest;
import org.junit.Rule;
import org.junit.Test;

import java.util.List;

import static com.icegreen.greenmail.pop3.Pop3TestSupport.deliverMessages;
import static org.assertj.core.api.Assertions.assertThat;

public class Pop3CapaStlsAndFramingTest {

    @Rule
    public final GreenMailRule greenMail = new GreenMailRule(ServerSetupTest.POP3.createCopy());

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
            client.login(to, "pwd");

            assertThat(client.command("")).isEqualTo("-ERR Invalid command");
            assertThat(client.command("   ")).isEqualTo("-ERR Invalid command");
            assertThat(client.command("STAT")).isEqualTo("+OK 0 0");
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
            client.login(to, "pwd");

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
    public void noArgCommandsRejectTrailingArgumentsAndSpaces() throws Exception {
        String to = "test@localhost";
        GreenMailUser user = greenMail.setUser(to, "pwd");
        MailFolder inbox = deliverMessages(greenMail, user, "Subject: s\r\nFrom: f@localhost\r\n\r\nbody\r\n");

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
            client.login(to, "pwd");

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
            client.login(to, "pwd");

            // Oversized line in TRANSACTION state is rejected and drained cleanly.
            assertThat(client.command(oversized)).isEqualTo("-ERR Command line too long");
            assertThat(client.command("STAT")).isEqualTo("+OK 0 0");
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
            client.login(to, "pwd");
            assertThat(client.quit()).startsWith("+OK");
        }
    }

    @Test
    public void pop3sCapabilitiesOmitStlsAndRejectStlsCommand() throws Exception {
        GreenMail pop3s = new GreenMail(ServerSetupTest.POP3S.dynamicPort());
        pop3s.start();
        try (Pop3TestClient client = Pop3TestClient.connectSsl(pop3s.getPop3s())) {
            assertThat(client.readGreeting()).startsWith("+OK POP3 GreenMail Server v");

            List<String> caps = client.capa();
            assertThat(caps).doesNotContain("STLS");
            assertThat(caps).contains("UIDL", "TOP", "USER");

            assertThat(client.command("STLS")).isEqualTo("-ERR TLS already active");
            assertThat(client.quit()).startsWith("+OK");
        } finally {
            pop3s.stop();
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

            client.login(to, "pwd");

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
