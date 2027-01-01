package com.icegreen.greenmail.pop3;

import com.icegreen.greenmail.junit.GreenMailRule;
import com.icegreen.greenmail.pop3.commands.AuthCommand;
import com.icegreen.greenmail.test.Pop3TestClient;
import com.icegreen.greenmail.test.SaslTestUtil;
import com.icegreen.greenmail.user.UserException;
import com.icegreen.greenmail.util.ServerSetupTest;
import org.junit.Rule;
import org.junit.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;

public class Pop3AuthCommandTest {

    @Rule
    public final GreenMailRule greenMail = new GreenMailRule(ServerSetupTest.POP3);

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
        String validPayload = SaslTestUtil.oauthBearer(
            "bearer@localhost", "localhost", greenMail.getPop3().getPort(), "valid-token");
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
}
