package com.icegreen.greenmail.imap.commands;

import com.icegreen.greenmail.imap.ImapHostManagerImpl;
import com.icegreen.greenmail.imap.ImapRequestLineReader;
import com.icegreen.greenmail.imap.ImapResponse;
import com.icegreen.greenmail.imap.ImapSessionImpl;
import com.icegreen.greenmail.imap.ImapSessionState;
import com.icegreen.greenmail.junit.GreenMailRule;
import com.icegreen.greenmail.store.InMemoryStore;
import com.icegreen.greenmail.test.ImapTestClient;
import com.icegreen.greenmail.user.GreenMailUser;
import com.icegreen.greenmail.user.UserImpl;
import com.icegreen.greenmail.user.UserManager;
import com.icegreen.greenmail.util.ServerSetupTest;
import jakarta.mail.AuthenticationFailedException;
import jakarta.mail.Session;
import org.eclipse.angus.mail.imap.IMAPStore;
import org.junit.Rule;
import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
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

        // 1) Atom + case-insensitive command and username + bare LF tolerance
        try (ImapTestClient client = ImapTestClient.connect(greenMail.getImap())) {
            client.readGreeting();
            client.sendRaw("a1 login FOO@LOCALHOST pwd\n");
            assertThat(client.readUntilTag("a1")).containsExactly("a1 OK LOGIN completed.");
        }

        // 2) ASTRING-CHAR ']' (RFC 3501 §9 resp-specials allowed unquoted in astring)
        try (ImapTestClient client = ImapTestClient.connect(greenMail.getImap())) {
            client.readGreeting();
            assertThat(client.command("a1", "LOGIN user]1@localhost pass]1"))
                .containsExactly("a1 OK LOGIN completed.");
        }

        // 3) Quoted strings with spaces, escaped quotes/backslashes, and atom-specials
        try (ImapTestClient client = ImapTestClient.connect(greenMail.getImap())) {
            client.readGreeting();
            assertThat(client.command("a1", "LOGIN \"user name@localhost\" \"p@ss \\\"word\\\" \\\\ (1)*%{}\""))
                .containsExactly("a1 OK LOGIN completed.");
        }

        // 4) Empty password via quoted string and LITERAL+
        try (ImapTestClient client = ImapTestClient.connect(greenMail.getImap())) {
            client.readGreeting();
            assertThat(client.command("a1", "LOGIN emptypass@localhost \"\""))
                .containsExactly("a1 OK LOGIN completed.");
        }
        try (ImapTestClient client = ImapTestClient.connect(greenMail.getImap())) {
            client.readGreeting();
            client.sendRaw("a1 LOGIN emptypass@localhost {0+}" + CRLF + CRLF);
            assertThat(client.readUntilTag("a1")).containsExactly("a1 OK LOGIN completed.");
        }

        // 5) Synchronizing literals ({n}) for both userid and password with spaces/specials
        String specialUser = "user name@localhost";
        String specialPass = "p@ss \"word\" \\ (1)*%{}";
        try (ImapTestClient client = ImapTestClient.connect(greenMail.getImap())) {
            client.readGreeting();
            client.sendLine("a1 LOGIN {" + specialUser.length() + "}");
            assertThat(client.readLine()).isEqualTo("+ OK");
            client.sendLine(specialUser + " {" + specialPass.length() + "}");
            assertThat(client.readLine()).isEqualTo("+ OK");
            client.sendLine(specialPass);
            assertThat(client.readUntilTag("a1")).containsExactly("a1 OK LOGIN completed.");
        }

        // 6) Non-synchronizing literals (LITERAL+) with pipelined SELECT INBOX
        try (ImapTestClient client = ImapTestClient.connect(greenMail.getImap())) {
            client.readGreeting();
            client.sendRaw("a1 LOGIN {" + specialUser.length() + "+}" + CRLF + specialUser
                + " {" + specialPass.length() + "+}" + CRLF + specialPass + CRLF
                + "a2 SELECT INBOX" + CRLF);
            assertThat(client.readUntilTag("a1")).containsExactly("a1 OK LOGIN completed.");
            assertThat(client.readUntilTag("a2")).anyMatch(line -> line.startsWith("a2 OK [READ-WRITE]"));
        }
    }

    @Test
    public void loginFailuresReturnNoWithoutLeakingPasswordOrInjectingLinesAndStayNonAuthenticated() throws IOException {
        greenMail.setUser("alice@example.com", "alice-login", "SecretPass");

        try (ImapTestClient client = ImapTestClient.connect(greenMail.getImap())) {
            client.readGreeting();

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
                client.sendRaw(tag + " " + tc[1]);
                List<String> lines = client.readUntilTag(tag);
                assertThat(lines)
                    .as("Command '%s' should produce a single tagged NO line", tc[1].trim())
                    .hasSize(1);
                assertThat(lines.get(0))
                    .startsWith(tag + " NO ")
                    .doesNotContain("WrongSecretPass")
                    .doesNotContain("SecretPass");
            }

            // Failed pipelined LOGIN must leave session NON_AUTHENTICATED so subsequent SELECT returns BAD
            client.sendRaw("p1 LOGIN alice-login wrong" + CRLF + "p2 SELECT INBOX" + CRLF);
            assertThat(client.readUntilTag("p1")).hasSize(1).allMatch(line -> line.startsWith("p1 NO "));
            assertThat(client.readUntilTag("p2")).containsExactly("p2 BAD Command SELECT not valid in this state");

            // Connection remains usable and valid credentials succeed
            assertThat(client.command("ok1", "LOGIN alice-login SecretPass"))
                .containsExactly("ok1 OK LOGIN completed.");
            assertThat(client.command("ok2", "SELECT INBOX")).anyMatch(line -> line.startsWith("ok2 OK [READ-WRITE]"));
        }
    }

    @Test
    public void rejectsMalformedSyntaxWithBadAndKeepsSessionSynchronized() throws IOException {
        greenMail.setUser("foo@localhost", "pwd");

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

        try (ImapTestClient client = ImapTestClient.connect(greenMail.getImap())) {
            client.readGreeting();

            for (int i = 0; i < malformedCommands.length; i++) {
                String tag = "b" + i;
                List<String> lines = client.command(tag, malformedCommands[i]);
                assertThat(lines)
                    .as("Malformed command '%s' should return single tagged BAD without continuation",
                        malformedCommands[i])
                    .hasSize(1)
                    .allMatch(line -> line.startsWith(tag + " BAD "));
            }

            // Synchronizing literal userid followed by missing password returns BAD and stays synchronized
            client.sendLine("s1 LOGIN {13}");
            assertThat(client.readLine()).isEqualTo("+ OK");
            client.sendLine("foo@localhost");
            assertThat(client.readUntilTag("s1")).hasSize(1).allMatch(line -> line.startsWith("s1 BAD "));

            // Session remains synchronized for valid LOGIN
            assertThat(client.command("ok1", "LOGIN foo@localhost pwd")).containsExactly("ok1 OK LOGIN completed.");
        }
    }

    @Test
    public void oversizedNonSynchronizingLiteralClosesWithByeAndMidLiteralEofClosesCleanly() throws IOException {
        // RFC 2088 §4: oversized LITERAL+ returns BAD, emits * BYE, and closes connection
        try (ImapTestClient client = ImapTestClient.connect(greenMail.getImap())) {
            client.readGreeting();
            client.sendRaw("a1 LOGIN {70000+}" + CRLF + "not-a-command" + CRLF);
            assertThat(client.readLine()).startsWith("a1 BAD ");
            assertThat(client.readLine()).startsWith("* BYE ");
            assertThat(client.readLine()).isNull();
        }

        // Client EOF while server awaits synchronizing literal closes cleanly without spurious BAD
        try (ImapTestClient client = ImapTestClient.connect(greenMail.getImap())) {
            client.readGreeting();
            client.sendLine("a1 LOGIN {13}");
            assertThat(client.readLine()).isEqualTo("+ OK");
            client.shutdownOutput();
            assertThat(client.readLine()).isNull();
        }
    }

    @Test
    public void loginRejectedInAuthenticatedSelectedExamineAndViaUid() throws IOException {
        greenMail.setUser("foo@localhost", "pwd");

        try (ImapTestClient client = ImapTestClient.connect(greenMail.getImap())) {
            client.readGreeting();

            // UID LOGIN in NON_AUTHENTICATED -> tagged BAD
            assertThat(client.command("u0", "UID LOGIN foo@localhost pwd"))
                .anyMatch(line -> line.startsWith("u0 BAD "));

            // Authenticate to enter AUTHENTICATED state
            assertThat(client.command("a1", "LOGIN foo@localhost pwd")).containsExactly("a1 OK LOGIN completed.");

            // LOGIN rejected in AUTHENTICATED state without dropping auth
            assertThat(client.command("a2", "LOGIN foo@localhost pwd"))
                .containsExactly("a2 BAD Command LOGIN not valid in this state");

            // SELECT INBOX -> SELECTED (read-write)
            assertThat(client.command("a3", "SELECT INBOX")).anyMatch(line -> line.startsWith("a3 OK [READ-WRITE]"));

            // LOGIN and UID LOGIN rejected in SELECTED state
            assertThat(client.command("a4", "LOGIN foo@localhost pwd"))
                .containsExactly("a4 BAD Command LOGIN not valid in this state");
            assertThat(client.command("u1", "UID LOGIN foo@localhost pwd"))
                .anyMatch(line -> line.startsWith("u1 BAD "));

            // EXAMINE INBOX -> SELECTED (read-only)
            assertThat(client.command("a5", "EXAMINE INBOX")).anyMatch(line -> line.startsWith("a5 OK [READ-ONLY]"));

            // LOGIN rejected in EXAMINE state without dropping selection
            assertThat(client.command("a6", "LOGIN foo@localhost pwd"))
                .containsExactly("a6 BAD Command LOGIN not valid in this state");
            assertThat(client.command("a7", "NOOP")).containsExactly("a7 OK NOOP completed.");
        }
    }

    @Test
    public void loginWithAuthDisabledAutoCreatesUserResolvesEmailVsLoginAndRejectsInvalidUserIds() throws IOException {
        greenMail.getUserManager().setAuthRequired(false);
        try {
            greenMail.setUser("alice@example.com", "alice-login", "secret");

            // 1) Blank and CR/LF/NUL user ids must be rejected and must NOT auto-create users
            try (ImapTestClient client = ImapTestClient.connect(greenMail.getImap())) {
                client.readGreeting();
                assertThat(client.command("a1", "LOGIN \"\" anypass"))
                    .hasSize(1).allMatch(line -> line.startsWith("a1 NO "));

                assertThat(client.command("a2", "LOGIN \"   \" anypass"))
                    .hasSize(1).allMatch(line -> line.startsWith("a2 NO "));

                client.sendRaw("a3 LOGIN {0+}" + CRLF + " anypass" + CRLF);
                assertThat(client.readUntilTag("a3")).hasSize(1).allMatch(line -> line.startsWith("a3 NO "));

                client.sendRaw("a4 LOGIN {8+}" + CRLF + "foo\r\nbar anypass" + CRLF);
                assertThat(client.readUntilTag("a4")).hasSize(1).allMatch(line -> line.startsWith("a4 NO "));

                client.sendRaw("a5 LOGIN {7+}" + CRLF + "foo\0bar anypass" + CRLF);
                assertThat(client.readUntilTag("a5")).hasSize(1).allMatch(line -> line.startsWith("a5 NO "));

                assertThat(greenMail.getUserManager().listUser()).hasSize(1);
            }

            // 2) Unknown user is auto-created and can immediately SELECT INBOX
            try (ImapTestClient client = ImapTestClient.connect(greenMail.getImap())) {
                client.readGreeting();
                assertThat(client.command("a1", "LOGIN newuser@example.com anypass"))
                    .containsExactly("a1 OK LOGIN completed.");
                assertThat(client.command("a2", "SELECT INBOX"))
                    .anyMatch(line -> line.startsWith("a2 OK [READ-WRITE]"));
            }

            // 3) Provisioned user with email != login resolves by email without setAuthenticated(null)
            try (ImapTestClient client = ImapTestClient.connect(greenMail.getImap())) {
                client.readGreeting();
                assertThat(client.command("a1", "LOGIN alice@example.com wrongpass"))
                    .containsExactly("a1 OK LOGIN completed.");
                assertThat(client.command("a2", "SELECT INBOX"))
                    .anyMatch(line -> line.startsWith("a2 OK [READ-WRITE]"));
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
}
