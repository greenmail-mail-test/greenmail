package com.icegreen.greenmail.imap.commands;

import com.icegreen.greenmail.imap.ImapHostManagerImpl;
import com.icegreen.greenmail.imap.ImapRequestLineReader;
import com.icegreen.greenmail.imap.ImapResponse;
import com.icegreen.greenmail.imap.ImapSessionImpl;
import com.icegreen.greenmail.imap.ImapSessionState;
import com.icegreen.greenmail.junit.GreenMailRule;
import com.icegreen.greenmail.store.InMemoryStore;
import com.icegreen.greenmail.user.GreenMailUser;
import com.icegreen.greenmail.user.UserImpl;
import com.icegreen.greenmail.user.UserManager;
import com.icegreen.greenmail.util.ServerSetupTest;
import jakarta.mail.AuthenticationFailedException;
import jakarta.mail.Session;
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
import java.util.List;
import java.util.Properties;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

public class LoginCommandTest {
    private static final String CRLF = "\r\n";

    @Rule
    public final GreenMailRule greenMail = new GreenMailRule(ServerSetupTest.IMAP);

    @Test
    public void loginSupportsAtomsRightBracketQuotedStringsLiteralsEmptyPasswordCaseAndBareLf() throws IOException {
        greenMail.setUser("foo@localhost", "pwd");
        greenMail.setUser("user]1@localhost", "pass]1");
        greenMail.setUser("user name@localhost", "p@ss \"word\" \\ (1)*%{}");
        greenMail.setUser("emptypass@localhost", "");

        String host = greenMail.getImap().getBindTo();
        int port = greenMail.getImap().getPort();

        // 1) Atom + case-insensitive command and username + bare LF tolerance
        try (Socket socket = new Socket(host, port);
             OutputStream out = socket.getOutputStream();
             BufferedReader in = reader(socket)) {
            in.readLine();
            send(out, "a1 login FOO@LOCALHOST pwd\n");
            assertThat(readUntilTag(in, "a1")).containsExactly("a1 OK LOGIN completed.");
        }

        // 2) ASTRING-CHAR ']' (RFC 3501 §9 resp-specials allowed unquoted in astring)
        try (Socket socket = new Socket(host, port);
             OutputStream out = socket.getOutputStream();
             BufferedReader in = reader(socket)) {
            in.readLine();
            send(out, "a1 LOGIN user]1@localhost pass]1" + CRLF);
            assertThat(readUntilTag(in, "a1")).containsExactly("a1 OK LOGIN completed.");
        }

        // 3) Quoted strings with spaces, escaped quotes/backslashes, and atom-specials
        try (Socket socket = new Socket(host, port);
             OutputStream out = socket.getOutputStream();
             BufferedReader in = reader(socket)) {
            in.readLine();
            send(out, "a1 LOGIN \"user name@localhost\" \"p@ss \\\"word\\\" \\\\ (1)*%{}\"" + CRLF);
            assertThat(readUntilTag(in, "a1")).containsExactly("a1 OK LOGIN completed.");
        }

        // 4) Empty password via quoted string and LITERAL+
        try (Socket socket = new Socket(host, port);
             OutputStream out = socket.getOutputStream();
             BufferedReader in = reader(socket)) {
            in.readLine();
            send(out, "a1 LOGIN emptypass@localhost \"\"" + CRLF);
            assertThat(readUntilTag(in, "a1")).containsExactly("a1 OK LOGIN completed.");
        }
        try (Socket socket = new Socket(host, port);
             OutputStream out = socket.getOutputStream();
             BufferedReader in = reader(socket)) {
            in.readLine();
            send(out, "a1 LOGIN emptypass@localhost {0+}" + CRLF + CRLF);
            assertThat(readUntilTag(in, "a1")).containsExactly("a1 OK LOGIN completed.");
        }

        // 5) Synchronizing literals ({n}) for both userid and password with spaces/specials
        String specialUser = "user name@localhost";
        String specialPass = "p@ss \"word\" \\ (1)*%{}";
        try (Socket socket = new Socket(host, port);
             OutputStream out = socket.getOutputStream();
             BufferedReader in = reader(socket)) {
            socket.setSoTimeout(5000);
            in.readLine();
            send(out, "a1 LOGIN {" + specialUser.length() + "}" + CRLF);
            assertThat(in.readLine()).isEqualTo("+ OK");
            send(out, specialUser + " {" + specialPass.length() + "}" + CRLF);
            assertThat(in.readLine()).isEqualTo("+ OK");
            send(out, specialPass + CRLF);
            assertThat(readUntilTag(in, "a1")).containsExactly("a1 OK LOGIN completed.");
        }

        // 6) Non-synchronizing literals (LITERAL+) with pipelined SELECT INBOX
        try (Socket socket = new Socket(host, port);
             OutputStream out = socket.getOutputStream();
             BufferedReader in = reader(socket)) {
            in.readLine();
            send(out, "a1 LOGIN {" + specialUser.length() + "+}" + CRLF + specialUser
                + " {" + specialPass.length() + "+}" + CRLF + specialPass + CRLF
                + "a2 SELECT INBOX" + CRLF);
            assertThat(readUntilTag(in, "a1")).containsExactly("a1 OK LOGIN completed.");
            assertThat(readUntilTag(in, "a2")).anyMatch(line -> line.startsWith("a2 OK [READ-WRITE]"));
        }
    }

    @Test
    public void loginFailuresReturnNoWithoutLeakingPasswordOrInjectingLinesAndStayNonAuthenticated() throws IOException {
        greenMail.setUser("alice@example.com", "alice-login", "SecretPass");
        String host = greenMail.getImap().getBindTo();
        int port = greenMail.getImap().getPort();

        try (Socket socket = new Socket(host, port);
             OutputStream out = socket.getOutputStream();
             BufferedReader in = reader(socket)) {
            in.readLine();

            String[][] failingCases = {
                {"f1", "LOGIN alice-login WrongSecretPass" + CRLF},
                {"f2", "LOGIN alice-login secretpass" + CRLF}, // case-sensitive password
                {"f3", "LOGIN nobody@example.com WrongSecretPass" + CRLF},
                {"f4", "LOGIN alice@example.com SecretPass" + CRLF}, // email != login when authRequired=true
                {"f5", "LOGIN \"\" WrongSecretPass" + CRLF},
                {"f6", "LOGIN \"   \" WrongSecretPass" + CRLF},
                {"f7", "LOGIN {0+}" + CRLF + " WrongSecretPass" + CRLF},
                {"f8", "LOGIN {17+}" + CRLF + "alice\r\n* OK forge WrongSecretPass" + CRLF},
                {"f9", "LOGIN {9+}" + CRLF + "alice\0bob WrongSecretPass" + CRLF}
            };

            for (String[] tc : failingCases) {
                String tag = tc[0];
                send(out, tag + " " + tc[1]);
                List<String> lines = readUntilTag(in, tag);
                assertThat(lines)
                    .as("Command '%s' should produce a single tagged NO line", tc[1].trim())
                    .hasSize(1);
                assertThat(lines.get(0))
                    .startsWith(tag + " NO ")
                    .doesNotContain("WrongSecretPass")
                    .doesNotContain("SecretPass");
            }

            // Failed pipelined LOGIN must leave session NON_AUTHENTICATED so subsequent SELECT returns BAD
            send(out, "p1 LOGIN alice-login wrong" + CRLF + "p2 SELECT INBOX" + CRLF);
            assertThat(readUntilTag(in, "p1")).hasSize(1).allMatch(line -> line.startsWith("p1 NO "));
            assertThat(readUntilTag(in, "p2")).containsExactly("p2 BAD Command SELECT not valid in this state");

            // Connection remains usable and valid credentials succeed
            send(out, "ok1 LOGIN alice-login SecretPass" + CRLF);
            assertThat(readUntilTag(in, "ok1")).containsExactly("ok1 OK LOGIN completed.");
            send(out, "ok2 SELECT INBOX" + CRLF);
            assertThat(readUntilTag(in, "ok2")).anyMatch(line -> line.startsWith("ok2 OK [READ-WRITE]"));
        }
    }

    @Test
    public void rejectsMalformedSyntaxWithBadAndKeepsSessionSynchronized() throws IOException {
        greenMail.setUser("foo@localhost", "pwd");
        String host = greenMail.getImap().getBindTo();
        int port = greenMail.getImap().getPort();

        String[] malformedCommands = {
            // Missing arguments
            "LOGIN",
            "LOGIN ",
            "LOGIN foo@localhost",
            "LOGIN foo@localhost ",
            // Extra arguments / trailing space / TAB / stray CR
            "LOGIN foo@localhost pwd extra",
            "LOGIN foo@localhost pwd ",
            "LOGIN foo@localhost\tpwd",
            "LOGIN \"foo@localhost\"\t\"pwd\"",
            "LOGIN \"foo@localhost\" \"pwd\"\t",
            "LOGIN foo@localhost pwd\rfoo",
            // Glued arguments without separating space
            "LOGIN\"foo@localhost\" \"pwd\"",
            "LOGIN \"foo@localhost\"pwd",
            "LOGIN foo@localhost\"pwd\"",
            "LOGIN {13+}" + CRLF + "foo@localhostpwd",
            "LOGIN {13+}" + CRLF + "foo@localhost\"pwd\"",
            "LOGIN \"foo@localhost\") \"pwd\"",
            "LOGIN foo@localhost \"pwd\")",
            // Unquoted atom-specials
            "LOGIN foo* pwd",
            "LOGIN foo% pwd",
            "LOGIN (foo) pwd",
            "LOGIN foo\\bar pwd",
            "LOGIN foo@localhost (pwd)",
            // Malformed quoted strings
            "LOGIN \"unterminated pwd",
            "LOGIN \"bad\\escape\" pwd",
            "LOGIN \"foo\0bar\" pwd",
            // Malformed or oversized synchronizing literals (must not emit "+ OK")
            "LOGIN {5",
            "LOGIN {bad}",
            "LOGIN {}",
            "LOGIN {-1}",
            "LOGIN {70000}"
        };

        try (Socket socket = new Socket(host, port);
             OutputStream out = socket.getOutputStream();
             BufferedReader in = reader(socket)) {
            socket.setSoTimeout(5000);
            in.readLine();

            for (int i = 0; i < malformedCommands.length; i++) {
                String tag = "b" + i;
                send(out, tag + " " + malformedCommands[i] + CRLF);
                List<String> lines = readUntilTag(in, tag);
                assertThat(lines)
                    .as("Malformed command '%s' should return single tagged BAD without continuation",
                        malformedCommands[i])
                    .hasSize(1)
                    .allMatch(line -> line.startsWith(tag + " BAD "));
            }

            // Synchronizing literal userid followed by missing password returns BAD and stays synchronized
            send(out, "s1 LOGIN {13}" + CRLF);
            assertThat(in.readLine()).isEqualTo("+ OK");
            send(out, "foo@localhost" + CRLF);
            assertThat(readUntilTag(in, "s1")).hasSize(1).allMatch(line -> line.startsWith("s1 BAD "));

            // Session remains synchronized for valid LOGIN
            send(out, "ok1 LOGIN foo@localhost pwd" + CRLF);
            assertThat(readUntilTag(in, "ok1")).containsExactly("ok1 OK LOGIN completed.");
        }
    }

    @Test
    public void oversizedNonSynchronizingLiteralClosesWithByeAndMidLiteralEofClosesCleanly() throws IOException {
        String host = greenMail.getImap().getBindTo();
        int port = greenMail.getImap().getPort();

        // RFC 2088 §4: oversized LITERAL+ returns BAD, emits * BYE, and closes connection
        try (Socket socket = new Socket(host, port);
             OutputStream out = socket.getOutputStream();
             BufferedReader in = reader(socket)) {
            socket.setSoTimeout(5000);
            in.readLine();
            send(out, "a1 LOGIN {70000+}" + CRLF + "not-a-command" + CRLF);
            assertThat(in.readLine()).startsWith("a1 BAD ");
            assertThat(in.readLine()).startsWith("* BYE ");
            assertThat(in.readLine()).isNull();
        }

        // Client EOF while server awaits synchronizing literal closes cleanly without spurious BAD
        try (Socket socket = new Socket(host, port);
             OutputStream out = socket.getOutputStream();
             BufferedReader in = reader(socket)) {
            socket.setSoTimeout(5000);
            in.readLine();
            send(out, "a1 LOGIN {13}" + CRLF);
            assertThat(in.readLine()).isEqualTo("+ OK");
            socket.shutdownOutput();
            assertThat(in.readLine()).isNull();
        }
    }

    @Test
    public void loginRejectedInAuthenticatedSelectedExamineAndViaUid() throws IOException {
        greenMail.setUser("foo@localhost", "pwd");
        String host = greenMail.getImap().getBindTo();
        int port = greenMail.getImap().getPort();

        try (Socket socket = new Socket(host, port);
             OutputStream out = socket.getOutputStream();
             BufferedReader in = reader(socket)) {
            in.readLine();

            // UID LOGIN in NON_AUTHENTICATED -> tagged BAD
            send(out, "u0 UID LOGIN foo@localhost pwd" + CRLF);
            assertThat(readUntilTag(in, "u0")).anyMatch(line -> line.startsWith("u0 BAD "));

            // Authenticate to enter AUTHENTICATED state
            send(out, "a1 LOGIN foo@localhost pwd" + CRLF);
            assertThat(readUntilTag(in, "a1")).containsExactly("a1 OK LOGIN completed.");

            // LOGIN rejected in AUTHENTICATED state without dropping auth
            send(out, "a2 LOGIN foo@localhost pwd" + CRLF);
            assertThat(readUntilTag(in, "a2"))
                .containsExactly("a2 BAD Command LOGIN not valid in this state");

            // SELECT INBOX -> SELECTED (read-write)
            send(out, "a3 SELECT INBOX" + CRLF);
            assertThat(readUntilTag(in, "a3")).anyMatch(line -> line.startsWith("a3 OK [READ-WRITE]"));

            // LOGIN and UID LOGIN rejected in SELECTED state
            send(out, "a4 LOGIN foo@localhost pwd" + CRLF);
            assertThat(readUntilTag(in, "a4"))
                .containsExactly("a4 BAD Command LOGIN not valid in this state");
            send(out, "u1 UID LOGIN foo@localhost pwd" + CRLF);
            assertThat(readUntilTag(in, "u1")).anyMatch(line -> line.startsWith("u1 BAD "));

            // EXAMINE INBOX -> SELECTED (read-only)
            send(out, "a5 EXAMINE INBOX" + CRLF);
            assertThat(readUntilTag(in, "a5")).anyMatch(line -> line.startsWith("a5 OK [READ-ONLY]"));

            // LOGIN rejected in EXAMINE state without dropping selection
            send(out, "a6 LOGIN foo@localhost pwd" + CRLF);
            assertThat(readUntilTag(in, "a6"))
                .containsExactly("a6 BAD Command LOGIN not valid in this state");
            send(out, "a7 NOOP" + CRLF);
            assertThat(readUntilTag(in, "a7")).containsExactly("a7 OK NOOP completed.");
        }
    }

    @Test
    public void loginWithAuthDisabledAutoCreatesUserResolvesEmailVsLoginAndRejectsInvalidUserIds() throws IOException {
        greenMail.getUserManager().setAuthRequired(false);
        try {
            greenMail.setUser("alice@example.com", "alice-login", "secret");
            String host = greenMail.getImap().getBindTo();
            int port = greenMail.getImap().getPort();

            // 1) Blank and CR/LF/NUL user ids must be rejected and must NOT auto-create users
            try (Socket socket = new Socket(host, port);
                 OutputStream out = socket.getOutputStream();
                 BufferedReader in = reader(socket)) {
                in.readLine();
                send(out, "a1 LOGIN \"\" anypass" + CRLF);
                assertThat(readUntilTag(in, "a1")).hasSize(1).allMatch(line -> line.startsWith("a1 NO "));

                send(out, "a2 LOGIN \"   \" anypass" + CRLF);
                assertThat(readUntilTag(in, "a2")).hasSize(1).allMatch(line -> line.startsWith("a2 NO "));

                send(out, "a3 LOGIN {0+}" + CRLF + " anypass" + CRLF);
                assertThat(readUntilTag(in, "a3")).hasSize(1).allMatch(line -> line.startsWith("a3 NO "));

                send(out, "a4 LOGIN {8+}" + CRLF + "foo\r\nbar anypass" + CRLF);
                assertThat(readUntilTag(in, "a4")).hasSize(1).allMatch(line -> line.startsWith("a4 NO "));

                send(out, "a5 LOGIN {7+}" + CRLF + "foo\0bar anypass" + CRLF);
                assertThat(readUntilTag(in, "a5")).hasSize(1).allMatch(line -> line.startsWith("a5 NO "));

                assertThat(greenMail.getUserManager().listUser()).hasSize(1);
            }

            // 2) Unknown user is auto-created and can immediately SELECT INBOX
            try (Socket socket = new Socket(host, port);
                 OutputStream out = socket.getOutputStream();
                 BufferedReader in = reader(socket)) {
                in.readLine();
                send(out, "a1 LOGIN newuser@example.com anypass" + CRLF);
                assertThat(readUntilTag(in, "a1")).containsExactly("a1 OK LOGIN completed.");
                send(out, "a2 SELECT INBOX" + CRLF);
                assertThat(readUntilTag(in, "a2")).anyMatch(line -> line.startsWith("a2 OK [READ-WRITE]"));
            }

            // 3) Provisioned user with email != login resolves by email without setAuthenticated(null)
            try (Socket socket = new Socket(host, port);
                 OutputStream out = socket.getOutputStream();
                 BufferedReader in = reader(socket)) {
                in.readLine();
                send(out, "a1 LOGIN alice@example.com wrongpass" + CRLF);
                assertThat(readUntilTag(in, "a1")).containsExactly("a1 OK LOGIN completed.");
                send(out, "a2 SELECT INBOX" + CRLF);
                assertThat(readUntilTag(in, "a2")).anyMatch(line -> line.startsWith("a2 OK [READ-WRITE]"));
            }
        } finally {
            greenMail.getUserManager().setAuthRequired(true);
        }
    }

    @Test
    public void loginWorksWithTokenValidatorAndJakartaMailSpecialCharacters() throws Exception {
        String specialPassword = "p@ss \"word\" \\ (1)*%";
        greenMail.setUser("special@example.com", specialPassword);
        UserImpl tokenUser = (UserImpl) greenMail.setUser("token@example.com", "ignored-pwd");
        tokenUser.setTokenValidator("valid-token"::equals);

        Session session = greenMail.getImap().createSession(new Properties());
        try (IMAPStore store = (IMAPStore) session.getStore()) {
            assertThatThrownBy(() -> store.connect("special@example.com", "wrong"))
                .isInstanceOf(AuthenticationFailedException.class);

            store.connect("special@example.com", specialPassword);
            assertThat(store.isConnected()).isTrue();
            assertThat(store.getFolder("INBOX").exists()).isTrue();
        }

        try (IMAPStore store = (IMAPStore) session.getStore()) {
            assertThatThrownBy(() -> store.connect("token@example.com", "invalid-token"))
                .isInstanceOf(AuthenticationFailedException.class);

            store.connect("token@example.com", "valid-token");
            assertThat(store.isConnected()).isTrue();
            assertThat(store.getFolder("INBOX").exists()).isTrue();
        }
    }

    @Test
    public void unitTestsForValidStatesNullUserManagerAndConcurrentDelete() {
        LoginCommand cmd = new LoginCommand();
        assertThat(cmd.validForState(ImapSessionState.NON_AUTHENTICATED)).isTrue();
        assertThat(cmd.validForState(ImapSessionState.AUTHENTICATED)).isFalse();
        assertThat(cmd.validForState(ImapSessionState.SELECTED)).isFalse();
        assertThat(cmd.validForState(ImapSessionState.LOGOUT)).isFalse();
        assertThat(cmd.validForState(null)).isFalse();

        // Null UserManager returns tagged NO without NPE
        ByteArrayOutputStream out1 = new ByteArrayOutputStream();
        ImapResponse resp1 = new ImapResponse(out1);
        resp1.setTag("a1");
        ImapSessionImpl session1 = new ImapSessionImpl(null, null, null, "127.0.0.1");
        cmd.process(new ImapRequestLineReader(
            new ByteArrayInputStream((" foo@localhost pwd" + CRLF).getBytes(StandardCharsets.ISO_8859_1)),
            out1), resp1, session1);
        assertThat(out1.toString(StandardCharsets.ISO_8859_1)).startsWith("a1 NO ");
        assertThat(session1.getState()).isEqualTo(ImapSessionState.NON_AUTHENTICATED);
        assertThat(session1.getUser()).isNull();

        // Concurrent user deletion between test() and getUser() returns tagged NO without setAuthenticated(null)
        UserManager vanishingUserManager = new UserManager(new ImapHostManagerImpl(new InMemoryStore())) {
            @Override
            public boolean test(String userId, String password) {
                return true;
            }

            @Override
            public GreenMailUser getUser(String login) {
                return null;
            }
        };
        ByteArrayOutputStream out2 = new ByteArrayOutputStream();
        ImapResponse resp2 = new ImapResponse(out2);
        resp2.setTag("a2");
        ImapSessionImpl session2 = new ImapSessionImpl(null, vanishingUserManager, null, "127.0.0.1");
        cmd.process(new ImapRequestLineReader(
            new ByteArrayInputStream((" foo@localhost pwd" + CRLF).getBytes(StandardCharsets.ISO_8859_1)),
            out2), resp2, session2);
        assertThat(out2.toString(StandardCharsets.ISO_8859_1)).startsWith("a2 NO ");
        assertThat(session2.getState()).isEqualTo(ImapSessionState.NON_AUTHENTICATED);
        assertThat(session2.getUser()).isNull();
    }

    private static BufferedReader reader(Socket socket) throws IOException {
        return new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.ISO_8859_1));
    }

    private static void send(OutputStream out, String data) throws IOException {
        out.write(data.getBytes(StandardCharsets.ISO_8859_1));
        out.flush();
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
}
