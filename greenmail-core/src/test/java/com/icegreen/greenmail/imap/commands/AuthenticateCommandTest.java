package com.icegreen.greenmail.imap.commands;

import com.icegreen.greenmail.imap.ImapHostManagerImpl;
import com.icegreen.greenmail.imap.ImapRequestLineReader;
import com.icegreen.greenmail.imap.ImapResponse;
import com.icegreen.greenmail.imap.ImapSessionImpl;
import com.icegreen.greenmail.imap.ImapSessionState;
import com.icegreen.greenmail.junit.GreenMailRule;
import com.icegreen.greenmail.store.InMemoryStore;
import com.icegreen.greenmail.test.ImapTestClient;
import com.icegreen.greenmail.test.SaslTestUtil;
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
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Properties;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

public class AuthenticateCommandTest {
    private static final String CRLF = "\r\n";

    @Rule
    public final GreenMailRule greenMail = new GreenMailRule(ServerSetupTest.IMAP);

    @Test
    public void malformedXoauth2InitialResponseReturnsNoAndKeepsConnection() throws IOException {
        greenMail.setUser("foo@localhost", "pwd");
        try (ImapTestClient client = ImapTestClient.connect(greenMail.getImap())) {
            client.readGreeting();

            // base64("user=x"): a decoded XOAUTH2 message without the ^A separator, so
            // SaslXoauth2Message.parse rejects it. The server must answer with a tagged
            // NO instead of closing the connection.
            List<String> authLines = client.command("a1", "AUTHENTICATE XOAUTH2 " + SaslTestUtil.base64("user=x"));
            assertThat(authLines).anyMatch(line ->
                line.startsWith("a1 NO ") && line.contains("Invalid XOAUTH2 authentication string"));

            // The connection must survive the failed attempt so the client can fall back to LOGIN.
            List<String> loginLines = client.command("a2", "LOGIN foo@localhost pwd");
            assertThat(loginLines).anyMatch(line -> line.startsWith("a2 OK "));
        }
    }

    @Test
    public void xoauth2SupportsContinuationAndCancel() throws IOException {
        greenMail.setUser("foo@localhost", "pwd");
        String validPayload = SaslTestUtil.xoauth2("foo@localhost", "pwd");

        try (ImapTestClient client = ImapTestClient.connect(greenMail.getImap())) {
            client.readGreeting();

            // Bare AUTHENTICATE XOAUTH2 -> "+ " continuation -> "*" cancel -> tagged BAD (RFC 3501 §6.2.2)
            client.sendLine("a1 AUTHENTICATE XOAUTH2");
            assertThat(client.readLine()).isEqualTo("+ ");
            client.sendLine("*");
            assertThat(client.readUntilTag("a1")).anyMatch(line -> line.startsWith("a1 BAD "));

            // Bare AUTHENTICATE XOAUTH2 -> "+ " continuation -> valid base64 -> tagged OK
            client.sendLine("a2 AUTHENTICATE XOAUTH2");
            assertThat(client.readLine()).isEqualTo("+ ");
            client.sendLine(validPayload);
            assertThat(client.readUntilTag("a2")).anyMatch(line -> line.startsWith("a2 OK "));
        }
    }

    @Test
    public void xoauth2EqualsInitialResponseFailsImmediatelyWithoutContinuation() throws IOException {
        greenMail.setUser("foo@localhost", "pwd");

        try (ImapTestClient client = ImapTestClient.connect(greenMail.getImap())) {
            client.readGreeting();

            // RFC 4959 §3: "=" is an empty initial-response, must NOT emit "+ " or wait for another line
            List<String> authLines = client.command("a1", "AUTHENTICATE XOAUTH2 =");
            assertThat(authLines).noneMatch(line -> line.startsWith("+ "));
            assertThat(authLines).anyMatch(line -> line.startsWith("a1 NO "));

            // Session remains synchronized for subsequent LOGIN
            assertThat(client.command("a2", "LOGIN foo@localhost pwd")).anyMatch(line -> line.startsWith("a2 OK "));
        }
    }

    @Test
    public void unsupportedMechanismDoesNotEchoMechanismAndAcceptsInitialResponse() throws IOException {
        greenMail.setUser("foo@localhost", "pwd");

        try (ImapTestClient client = ImapTestClient.connect(greenMail.getImap())) {
            client.readGreeting();

            // Unsupported mechanism with SASL-IR initial-response returns tagged NO without echoing input
            List<String> lines = client.command("a1", "AUTHENTICATE CRAM-MD5 dGVzdA==");
            assertThat(lines).noneMatch(line -> line.startsWith("+ "));
            assertThat(lines).anyMatch(line ->
                line.startsWith("a1 NO ") && !line.contains("CRAM-MD5"));

            // Bare unsupported mechanism and "=" empty initial-response return tagged NO without continuation
            List<String> bareLines = client.command("a2", "AUTHENTICATE PLAIN");
            assertThat(bareLines).noneMatch(line -> line.startsWith("+ "));
            assertThat(bareLines).anyMatch(line -> line.startsWith("a2 NO ") && !line.contains("PLAIN"));

            List<String> emptyIrLines = client.command("a3", "AUTHENTICATE CRAM-MD5 =");
            assertThat(emptyIrLines).noneMatch(line -> line.startsWith("+ "));
            assertThat(emptyIrLines).anyMatch(line -> line.startsWith("a3 NO "));

            // Session remains synchronized
            assertThat(client.command("a4", "LOGIN foo@localhost pwd")).anyMatch(line -> line.startsWith("a4 OK "));
        }
    }

    @Test
    public void xoauth2ContinuationRejectsOversizedLineAndKeepsSessionSynced() throws IOException {
        greenMail.setUser("foo@localhost", "pwd");
        String oversized = "A".repeat(20000);

        try (ImapTestClient client = ImapTestClient.connect(greenMail.getImap())) {
            client.readGreeting();

            client.sendLine("a1 AUTHENTICATE XOAUTH2");
            assertThat(client.readLine()).isEqualTo("+ ");
            client.sendLine(oversized);
            assertThat(client.readUntilTag("a1")).anyMatch(line -> line.startsWith("a1 BAD "));

            // Session must stay synchronized for subsequent LOGIN
            assertThat(client.command("a2", "LOGIN foo@localhost pwd")).anyMatch(line -> line.startsWith("a2 OK "));
        }
    }

    @Test
    public void xoauth2InitialResponseCaseInsensitiveAndPipelinedSucceeds() throws IOException {
        greenMail.setUser("foo@localhost", "pwd");
        String validPayload = SaslTestUtil.xoauth2("foo@localhost", "pwd");

        try (ImapTestClient client = ImapTestClient.connect(greenMail.getImap())) {
            client.readGreeting();

            // Case-insensitive command and mechanism with pipelined SELECT INBOX
            client.sendRaw("a1 authenticate xoauth2 " + validPayload + CRLF + "a2 SELECT INBOX" + CRLF);

            assertThat(client.readUntilTag("a1")).containsExactly("a1 OK AUTHENTICATE completed.");
            assertThat(client.readUntilTag("a2")).anyMatch(line -> line.startsWith("a2 OK "));
        }
    }

    @Test
    public void xoauth2CredentialAndPayloadFailuresReturnNoAndStayNonAuthenticated() throws IOException {
        greenMail.setUser("foo@localhost", "pwd");

        String wrongToken = SaslTestUtil.xoauth2("foo@localhost", "wrong");
        String unknownUser = SaslTestUtil.xoauth2("nobody@localhost", "pwd");
        String blankUser = SaslTestUtil.xoauth2("   ", "pwd");
        String invalidUtf8 = SaslTestUtil.base64(new byte[]{(byte) 0xFF, (byte) 0xFE});
        String crlfInjection = SaslTestUtil.xoauth2("foo\r\n* OK injected", "pwd");
        String validPayload = SaslTestUtil.xoauth2("foo@localhost", "pwd");

        try (ImapTestClient client = ImapTestClient.connect(greenMail.getImap())) {
            client.readGreeting();

            String[] failingPayloads = {wrongToken, unknownUser, blankUser, invalidUtf8, crlfInjection};
            for (int i = 0; i < failingPayloads.length; i++) {
                String tag = "f" + i;
                List<String> lines = client.command(tag, "AUTHENTICATE XOAUTH2 " + failingPayloads[i]);
                assertThat(lines).hasSize(1);
                assertThat(lines.get(0)).startsWith(tag + " NO ");
            }

            // Still NON_AUTHENTICATED: SELECT must return tagged BAD
            assertThat(client.command("s1", "SELECT INBOX"))
                .containsExactly("s1 BAD Command SELECT not valid in this state");

            // Valid XOAUTH2 attempt still succeeds on the same connection
            assertThat(client.command("ok1", "AUTHENTICATE XOAUTH2 " + validPayload))
                .containsExactly("ok1 OK AUTHENTICATE completed.");
        }
    }

    @Test
    public void rejectsMalformedAuthTypeAndInitialResponseSyntaxWithBad() throws IOException {
        greenMail.setUser("foo@localhost", "pwd");
        String validPayload = SaslTestUtil.xoauth2("foo@localhost", "pwd");

        String[] malformedCommands = {
            // Missing auth-type
            "AUTHENTICATE",
            "AUTHENTICATE ",
            // Non-atom auth-type (RFC 3501 §9: auth-type = atom)
            "AUTHENTICATE \"XOAUTH2\"",
            "AUTHENTICATE {7}",
            "AUTHENTICATE XOAUTH2]",
            "AUTHENTICATE *",
            "AUTHENTICATE (XOAUTH2)",
            // Trailing/extra spaces and extra arguments
            "AUTHENTICATE XOAUTH2 ",
            "AUTHENTICATE XOAUTH2  " + validPayload,
            "AUTHENTICATE XOAUTH2 " + validPayload + " ",
            "AUTHENTICATE XOAUTH2 " + validPayload + " extra",
            "AUTHENTICATE XOAUTH2 =\t",
            "AUTHENTICATE XOAUTH2\rfoo",
            // Invalid SASL-IR initial-response (RFC 4959 §4: base64 / "=")
            "AUTHENTICATE XOAUTH2 \"" + validPayload + "\"",
            "AUTHENTICATE XOAUTH2 {8}",
            "AUTHENTICATE XOAUTH2 *",
            "AUTHENTICATE XOAUTH2 not_base64!",
            "AUTHENTICATE XOAUTH2 YQ",
            "AUTHENTICATE XOAUTH2 ==",
            "AUTHENTICATE XOAUTH2 ====",
            "AUTHENTICATE XOAUTH2 A===",
            "AUTHENTICATE XOAUTH2 AA=A",
            "AUTHENTICATE XOAUTH2 " + "A".repeat(20000),
            // Unsupported mechanisms with invalid command-line syntax must return BAD, not NO
            "AUTHENTICATE CRAM-MD5 ",
            "AUTHENTICATE CRAM-MD5 dGVzdA== extra",
            "AUTHENTICATE CRAM-MD5 \"dGVzdA==\"",
            "AUTHENTICATE CRAM-MD5 not!base64",
            "AUTHENTICATE CRAM-MD5 {8}"
        };

        try (ImapTestClient client = ImapTestClient.connect(greenMail.getImap())) {
            client.readGreeting();

            for (int i = 0; i < malformedCommands.length; i++) {
                String tag = "b" + i;
                List<String> lines = client.command(tag, malformedCommands[i]);
                assertThat(lines)
                    .as("Command '%s' should return tagged BAD without continuation", malformedCommands[i])
                    .hasSize(1)
                    .allMatch(line -> line.startsWith(tag + " BAD "));
            }

            // Session must remain synchronized and usable
            assertThat(client.command("ok1", "LOGIN foo@localhost pwd")).anyMatch(line -> line.startsWith("ok1 OK "));
        }
    }

    @Test
    public void xoauth2ContinuationEdgeCasesEmptyInvalidBase64StrayCrAndBareLf() throws IOException {
        greenMail.setUser("foo@localhost", "pwd");
        String validPayload = SaslTestUtil.xoauth2("foo@localhost", "pwd");

        try (ImapTestClient client = ImapTestClient.connect(greenMail.getImap())) {
            client.readGreeting();

            // Empty continuation line is valid base64 (0 bytes) -> malformed XOAUTH2 payload -> tagged NO
            client.sendLine("c1 AUTHENTICATE XOAUTH2");
            assertThat(client.readLine()).isEqualTo("+ ");
            client.sendRaw(CRLF);
            assertThat(client.readUntilTag("c1"))
                .anyMatch(line -> line.startsWith("c1 NO ") && line.contains("Invalid XOAUTH2 authentication string"));

            // Invalid base64 in continuation (including "=" which is only valid in SASL-IR, not continuations)
            String[] invalidContinuations = {
                "=",
                "not!base64",
                "YQ",
                "====",
                "\"" + validPayload + "\"",
                "* ",
                "dGVzdA==\rfoo"
            };
            for (int i = 0; i < invalidContinuations.length; i++) {
                String tag = "cb" + i;
                client.sendLine(tag + " AUTHENTICATE XOAUTH2");
                assertThat(client.readLine()).isEqualTo("+ ");
                client.sendLine(invalidContinuations[i]);
                assertThat(client.readUntilTag(tag))
                    .as("Continuation '%s' should return tagged BAD", invalidContinuations[i])
                    .anyMatch(line -> line.startsWith(tag + " BAD "));
            }

            // Bare LF tolerance on both command and continuation line
            client.sendRaw("c_lf AUTHENTICATE XOAUTH2\n");
            assertThat(client.readLine()).isEqualTo("+ ");
            client.sendRaw(validPayload + "\n");
            assertThat(client.readUntilTag("c_lf")).containsExactly("c_lf OK AUTHENTICATE completed.");
        }
    }

    @Test
    public void xoauth2UnboundedContinuationFloodClosesWithBye() throws IOException {
        // Exceed MAX_CONTINUATION_LINE_LENGTH (12288) + ImapRequestHandler.MAX_DRAIN_LINE_LENGTH (65536)
        // without a trailing newline so the server stops draining and closes with * BYE.
        String flood = "A".repeat(AuthenticateCommand.MAX_CONTINUATION_LINE_LENGTH + 65536 + 1);

        try (ImapTestClient client = ImapTestClient.connect(greenMail.getImap())) {
            client.readGreeting();

            client.sendLine("a1 AUTHENTICATE XOAUTH2");
            assertThat(client.readLine()).isEqualTo("+ ");
            client.sendRaw(flood);

            assertThat(client.readLine()).startsWith("a1 BAD ");
            assertThat(client.readLine()).startsWith("* BYE Command line too long");
            assertThat(client.readLine()).isNull();
        }
    }

    @Test
    public void xoauth2ContinuationClientEofClosesCleanly() throws IOException {
        try (ImapTestClient client = ImapTestClient.connect(greenMail.getImap())) {
            client.readGreeting();

            client.sendLine("a1 AUTHENTICATE XOAUTH2");
            assertThat(client.readLine()).isEqualTo("+ ");
            client.shutdownOutput();

            // Server should close cleanly on EOF without emitting a spurious BAD
            assertThat(client.readLine()).isNull();
        }
    }

    @Test
    public void authenticateRejectedInAuthenticatedSelectedExamineAndViaUid() throws IOException {
        greenMail.setUser("foo@localhost", "pwd");
        String validPayload = SaslTestUtil.xoauth2("foo@localhost", "pwd");

        try (ImapTestClient client = ImapTestClient.connect(greenMail.getImap())) {
            client.readGreeting();

            // UID AUTHENTICATE in NON_AUTHENTICATED -> tagged BAD (UID is selected-state only)
            assertThat(client.command("u0", "UID AUTHENTICATE XOAUTH2 " + validPayload))
                .anyMatch(line -> line.startsWith("u0 BAD "));

            // Authenticate to enter AUTHENTICATED state
            assertThat(client.command("a1", "AUTHENTICATE XOAUTH2 " + validPayload))
                .containsExactly("a1 OK AUTHENTICATE completed.");

            // AUTHENTICATE rejected in AUTHENTICATED state without dropping auth
            assertThat(client.command("a2", "AUTHENTICATE XOAUTH2 " + validPayload))
                .containsExactly("a2 BAD Command AUTHENTICATE not valid in this state");

            // SELECT INBOX -> SELECTED (read-write)
            assertThat(client.command("a3", "SELECT INBOX")).anyMatch(line -> line.startsWith("a3 OK [READ-WRITE]"));

            // AUTHENTICATE and UID AUTHENTICATE rejected in SELECTED state
            assertThat(client.command("a4", "AUTHENTICATE XOAUTH2"))
                .containsExactly("a4 BAD Command AUTHENTICATE not valid in this state");
            assertThat(client.command("u1", "UID AUTHENTICATE XOAUTH2"))
                .anyMatch(line -> line.startsWith("u1 BAD "));

            // EXAMINE INBOX -> SELECTED (read-only)
            assertThat(client.command("a5", "EXAMINE INBOX")).anyMatch(line -> line.startsWith("a5 OK [READ-ONLY]"));

            // AUTHENTICATE rejected in EXAMINE state without dropping selection
            assertThat(client.command("a6", "AUTHENTICATE XOAUTH2"))
                .containsExactly("a6 BAD Command AUTHENTICATE not valid in this state");
            assertThat(client.command("a7", "NOOP")).containsExactly("a7 OK NOOP completed.");
        }
    }

    @Test
    public void xoauth2WithAuthDisabledAutoCreatesUserResolvesEmailVsLoginAndRejectsBlankUsername() throws IOException {
        greenMail.getUserManager().setAuthRequired(false);
        try {
            // Provision a user whose login differs from email
            greenMail.setUser("alice@example.com", "alice-login", "secret");

            // 1) Blank username must still be rejected and must NOT auto-create a user
            try (ImapTestClient client = ImapTestClient.connect(greenMail.getImap())) {
                client.readGreeting();
                assertThat(client.command("a1", "AUTHENTICATE XOAUTH2 " + SaslTestUtil.xoauth2("   ", "anytoken")))
                    .anyMatch(line -> line.startsWith("a1 NO "));
                assertThat(greenMail.getUserManager().listUser()).hasSize(1);
            }

            // 2) Unknown user is auto-created and can immediately SELECT INBOX
            try (ImapTestClient client = ImapTestClient.connect(greenMail.getImap())) {
                client.readGreeting();
                assertThat(client.command("a1", "AUTHENTICATE XOAUTH2 " + SaslTestUtil.xoauth2("newuser@example.com", "anytoken")))
                    .containsExactly("a1 OK AUTHENTICATE completed.");
                assertThat(client.command("a2", "SELECT INBOX")).anyMatch(line -> line.startsWith("a2 OK "));
            }

            // 3) Authenticating by email for a user with a different login resolves the existing user (non-null)
            try (ImapTestClient client = ImapTestClient.connect(greenMail.getImap())) {
                client.readGreeting();
                assertThat(client.command("a1", "AUTHENTICATE XOAUTH2 " + SaslTestUtil.xoauth2("alice@example.com", "anytoken")))
                    .containsExactly("a1 OK AUTHENTICATE completed.");
                assertThat(client.command("a2", "SELECT INBOX")).anyMatch(line -> line.startsWith("a2 OK "));
            }
        } finally {
            greenMail.getUserManager().setAuthRequired(true);
        }
    }

    @Test
    public void xoauth2WorksWithTokenValidatorAndJakartaMailSaslClient() throws Exception {
        UserImpl user = (UserImpl) greenMail.setUser("oauth@example.com", "ignored-pwd");
        user.setTokenValidator("expected-bearer-token"::equals);

        Properties props = new Properties();
        props.put("mail.imap.sasl.enable", "true");
        props.put("mail.imap.sasl.mechanisms", "XOAUTH2");
        Session session = greenMail.getImap().createSession(props);

        try (IMAPStore store = (IMAPStore) session.getStore()) {
            assertThatThrownBy(() -> store.connect("oauth@example.com", "wrong-token"))
                .isInstanceOf(AuthenticationFailedException.class);

            store.connect("oauth@example.com", "expected-bearer-token");
            assertThat(store.isConnected()).isTrue();
            assertThat(store.getFolder("INBOX").exists()).isTrue();
        }
    }

    @Test
    public void unitTestsForValidStatesNullUserManagerConcurrentDeleteAndBrokenOutput() {
        AuthenticateCommand cmd = new AuthenticateCommand();
        assertThat(cmd.validForState(ImapSessionState.NON_AUTHENTICATED)).isTrue();
        assertThat(cmd.validForState(ImapSessionState.AUTHENTICATED)).isFalse();
        assertThat(cmd.validForState(ImapSessionState.SELECTED)).isFalse();
        assertThat(cmd.validForState(ImapSessionState.LOGOUT)).isFalse();
        assertThat(cmd.validForState(null)).isFalse();

        String validPayload = SaslTestUtil.xoauth2("foo@localhost", "pwd");

        // Null UserManager returns tagged NO without NPE
        ByteArrayOutputStream out1 = new ByteArrayOutputStream();
        ImapResponse resp1 = new ImapResponse(out1);
        resp1.setTag("a1");
        ImapSessionImpl session1 = new ImapSessionImpl(null, null, null, "127.0.0.1");
        cmd.process(new ImapRequestLineReader(
            new ByteArrayInputStream((" XOAUTH2 " + validPayload + CRLF).getBytes(StandardCharsets.ISO_8859_1)),
            out1), resp1, session1);
        assertThat(out1.toString(StandardCharsets.ISO_8859_1)).startsWith("a1 NO ");
        assertThat(session1.getState()).isEqualTo(ImapSessionState.NON_AUTHENTICATED);

        // Concurrent user deletion between test() and getUser() returns tagged NO and does not set null user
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
            new ByteArrayInputStream((" XOAUTH2 " + validPayload + CRLF).getBytes(StandardCharsets.ISO_8859_1)),
            out2), resp2, session2);
        assertThat(out2.toString(StandardCharsets.ISO_8859_1)).startsWith("a2 NO ");
        assertThat(session2.getState()).isEqualTo(ImapSessionState.NON_AUTHENTICATED);
        assertThat(session2.getUser()).isNull();

        // Broken output stream when writing "+ " closes session cleanly without blocking on input
        OutputStream failingOut = new OutputStream() {
            @Override
            public void write(int b) throws IOException {
                throw new IOException("broken pipe");
            }
        };
        ImapResponse resp3 = new ImapResponse(failingOut);
        resp3.setTag("a3");
        ImapSessionImpl session3 = new ImapSessionImpl(null, vanishingUserManager, null, "127.0.0.1");
        cmd.process(new ImapRequestLineReader(
            new ByteArrayInputStream((" XOAUTH2" + CRLF).getBytes(StandardCharsets.ISO_8859_1)),
            failingOut), resp3, session3);
        assertThat(session3.getState()).isEqualTo(ImapSessionState.LOGOUT);
    }
}
