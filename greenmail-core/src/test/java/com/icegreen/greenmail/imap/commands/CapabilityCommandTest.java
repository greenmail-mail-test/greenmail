package com.icegreen.greenmail.imap.commands;

import com.icegreen.greenmail.imap.ImapRequestLineReader;
import com.icegreen.greenmail.imap.ImapResponse;
import com.icegreen.greenmail.imap.ImapSessionImpl;
import com.icegreen.greenmail.imap.ImapSessionState;
import com.icegreen.greenmail.junit.GreenMailRule;
import com.icegreen.greenmail.util.GreenMailUtil;
import com.icegreen.greenmail.util.ServerSetupTest;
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
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Protocol tests for IMAP CAPABILITY command (RFC 3501 §§6.1.1, 7.2.1, 7.4.1, 9; RFC 2595; RFC 2087; RFC 4959).
 */
public class CapabilityCommandTest {
    private static final String CRLF = "\r\n";

    @Rule
    public final GreenMailRule greenMail = new GreenMailRule(ServerSetupTest.SMTP_IMAP);

    @Test
    public void capabilityListsExactSupportedTokensAcrossSessionStates() throws Exception {
        greenMail.setUser("foo@localhost", "pwd");

        try (Socket socket = connect();
             OutputStream out = socket.getOutputStream();
             BufferedReader in = reader(socket)) {
            assertThat(in.readLine()).startsWith("* OK");

            // NON_AUTHENTICATED (plaintext, STARTTLS enabled, QUOTA enabled)
            send(out, "a1 CAPABILITY" + CRLF);
            List<String> preAuth = readUntilTag(in, "a1");
            assertThat(preAuth).hasSize(2);
            List<String> preAuthTokens = parseCapabilityTokens(preAuth.get(0));
            assertThat(preAuthTokens).containsExactly(
                "IMAP4rev1", "LITERAL+", "UIDPLUS", "SORT", "IDLE", "MOVE",
                "SASL-IR", "AUTH=XOAUTH2", "QUOTA", "STARTTLS");
            assertValidCapabilityTokens(preAuthTokens);
            assertThat(preAuth.get(1)).isEqualTo("a1 OK CAPABILITY completed.");

            // Authenticate -> AUTHENTICATED state
            send(out, "a2 LOGIN foo@localhost pwd" + CRLF);
            assertThat(lastLine(in, "a2")).startsWith("a2 OK");

            // AUTHENTICATED: STARTTLS omitted (RFC 3501 §6.2.1), AUTH=XOAUTH2 & SASL-IR retained (RFC 3501 §6.1.1 / RFC 4959 §3)
            send(out, "a3 capability" + CRLF);
            List<String> auth = readUntilTag(in, "a3");
            assertThat(auth).hasSize(2);
            List<String> authTokens = parseCapabilityTokens(auth.get(0));
            assertThat(authTokens).containsExactly(
                "IMAP4rev1", "LITERAL+", "UIDPLUS", "SORT", "IDLE", "MOVE",
                "SASL-IR", "AUTH=XOAUTH2", "QUOTA");
            assertThat(authTokens).doesNotContain("STARTTLS", "AUTH=PLAIN", "LOGINDISABLED");
            assertThat(auth.get(1)).isEqualTo("a3 OK CAPABILITY completed.");

            // Select -> SELECTED state
            send(out, "a4 SELECT INBOX" + CRLF);
            assertThat(lastLine(in, "a4")).startsWith("a4 OK");

            // SELECTED: mixed-case command name, same capabilities, state remains SELECTED
            send(out, "a5 CaPaBiLiTy" + CRLF);
            List<String> selected = readUntilTag(in, "a5");
            assertThat(selected).hasSize(2);
            assertThat(parseCapabilityTokens(selected.get(0))).containsExactlyElementsOf(authTokens);
            assertThat(selected.get(1)).isEqualTo("a5 OK CAPABILITY completed.");

            // Confirm state was not altered (CLOSE is only valid in SELECTED state)
            send(out, "a6 CLOSE" + CRLF);
            assertThat(lastLine(in, "a6")).startsWith("a6 OK");
        }
    }

    @Test
    public void capabilityReflectsDynamicQuotaToggleAndJakartaMailClient() throws Exception {
        greenMail.setUser("foo@localhost", "pwd");

        try (Socket socket = connect();
             OutputStream out = socket.getOutputStream();
             BufferedReader in = reader(socket)) {
            assertThat(in.readLine()).startsWith("* OK");

            // Default: QUOTA enabled
            send(out, "a1 CAPABILITY" + CRLF);
            List<String> withQuota = readUntilTag(in, "a1");
            assertThat(parseCapabilityTokens(withQuota.get(0))).contains("QUOTA");

            // Disable QUOTA dynamically -> omitted immediately
            greenMail.setQuotaSupported(false);
            send(out, "a2 CAPABILITY" + CRLF);
            List<String> withoutQuota = readUntilTag(in, "a2");
            assertThat(parseCapabilityTokens(withoutQuota.get(0))).doesNotContain("QUOTA");

            // Re-enable QUOTA dynamically -> advertised again
            greenMail.setQuotaSupported(true);
            send(out, "a3 CAPABILITY" + CRLF);
            List<String> restoredQuota = readUntilTag(in, "a3");
            assertThat(parseCapabilityTokens(restoredQuota.get(0))).contains("QUOTA");
        }

        // Verify Jakarta Mail / Angus Mail client sees advertised capabilities consistently
        try (IMAPStore store = greenMail.getImap().createStore()) {
            store.connect("foo@localhost", "pwd");
            assertThat(store.hasCapability("IMAP4rev1")).isTrue();
            assertThat(store.hasCapability("LITERAL+")).isTrue();
            assertThat(store.hasCapability("UIDPLUS")).isTrue();
            assertThat(store.hasCapability("SORT")).isTrue();
            assertThat(store.hasCapability("IDLE")).isTrue();
            assertThat(store.hasCapability("MOVE")).isTrue();
            assertThat(store.hasCapability("SASL-IR")).isTrue();
            assertThat(store.hasCapability("AUTH=XOAUTH2")).isTrue();
            assertThat(store.hasCapability("QUOTA")).isTrue();
            assertThat(store.hasCapability("STARTTLS")).isFalse();
        }
    }

    @Test
    public void capabilityRejectsUnexpectedArgumentsAndMalformedLineEndingsWithoutDesync() throws Exception {
        try (Socket socket = connect();
             OutputStream out = socket.getOutputStream();
             BufferedReader in = reader(socket)) {
            assertThat(in.readLine()).startsWith("* OK");

            String[][] badRequests = {
                {"b1", "b1 CAPABILITY extra" + CRLF},
                {"b2", "b2 CAPABILITY IMAP4rev1" + CRLF},
                {"b3", "b3 CAPABILITY " + CRLF},
                {"b4", "b4 CAPABILITY\t" + CRLF},
                {"b5", "b5 CAPABILITY\rextra\n"}
            };
            for (String[] tc : badRequests) {
                send(out, tc[1]);
                List<String> lines = readUntilTag(in, tc[0]);
                assertThat(lines).as("no untagged CAPABILITY on syntax error for %s", tc[0]).hasSize(1);
                assertThat(lines.get(0)).startsWith(tc[0] + " BAD ");
            }

            // Bare LF tolerance and synchronization check
            send(out, "c1 CAPABILITY\n");
            List<String> ok = readUntilTag(in, "c1");
            assertThat(ok).hasSize(2);
            assertThat(ok.get(0)).startsWith("* CAPABILITY IMAP4rev1 ");
            assertThat(ok.get(1)).isEqualTo("c1 OK CAPABILITY completed.");
        }
    }

    @Test
    public void capabilityDeliversPendingUnsolicitedUpdatesIncludingExpungeInSelectedState() throws Exception {
        greenMail.setUser("foo@localhost", "pwd");
        GreenMailUtil.sendTextEmail("foo@localhost", "bar@localhost", "msg1", "body1",
            greenMail.getSmtp().getServerSetup());
        assertThat(greenMail.waitForIncomingEmail(1)).isTrue();

        try (Socket s1 = connect();
             OutputStream out1 = s1.getOutputStream();
             BufferedReader in1 = reader(s1);
             Socket s2 = connect();
             OutputStream out2 = s2.getOutputStream();
             BufferedReader in2 = reader(s2)) {
            assertThat(in1.readLine()).startsWith("* OK");
            assertThat(in2.readLine()).startsWith("* OK");

            // Session 1 selects INBOX
            send(out1, "a1 LOGIN foo@localhost pwd" + CRLF);
            assertThat(lastLine(in1, "a1")).startsWith("a1 OK");
            send(out1, "a2 SELECT INBOX" + CRLF);
            assertThat(lastLine(in1, "a2")).startsWith("a2 OK");

            // Session 2 selects INBOX, flags message 1 as \Deleted, expunges it, and appends a new message
            send(out2, "b1 LOGIN foo@localhost pwd" + CRLF);
            assertThat(lastLine(in2, "b1")).startsWith("b1 OK");
            send(out2, "b2 SELECT INBOX" + CRLF);
            assertThat(lastLine(in2, "b2")).startsWith("b2 OK");
            send(out2, "b3 STORE 1 +FLAGS (\\Deleted)" + CRLF);
            assertThat(lastLine(in2, "b3")).startsWith("b3 OK");
            send(out2, "b4 EXPUNGE" + CRLF);
            assertThat(lastLine(in2, "b4")).startsWith("b4 OK");
            GreenMailUtil.sendTextEmail("foo@localhost", "bar@localhost", "msg2", "body2",
                greenMail.getSmtp().getServerSetup());
            assertThat(greenMail.waitForIncomingEmail(1)).isTrue();

            // Invalid CAPABILITY syntax must not flush unsolicited updates or emit * CAPABILITY
            send(out1, "a3 CAPABILITY unexpected" + CRLF);
            List<String> bad = readUntilTag(in1, "a3");
            assertThat(bad).hasSize(1);
            assertThat(bad.get(0)).startsWith("a3 BAD ");

            // Valid CAPABILITY emits * CAPABILITY plus pending EXISTS/RECENT/FETCH/EXPUNGE (RFC 3501 §7.4.1)
            send(out1, "a4 CAPABILITY" + CRLF);
            List<String> cap = readUntilTag(in1, "a4");
            assertThat(cap.get(0)).startsWith("* CAPABILITY IMAP4rev1 ");
            assertThat(cap).anyMatch(line -> line.endsWith(" EXISTS"));
            assertThat(cap).anyMatch(line -> line.endsWith(" RECENT"));
            assertThat(cap).anyMatch(line -> line.equals("* 1 EXPUNGE"));
            assertThat(cap.get(cap.size() - 1)).isEqualTo("a4 OK CAPABILITY completed.");
        }
    }

    @Test
    public void capabilityInExaminePreservesRecentFlag() throws Exception {
        greenMail.setUser("foo@localhost", "pwd");

        try (Socket socket = connect();
             OutputStream out = socket.getOutputStream();
             BufferedReader in = reader(socket)) {
            assertThat(in.readLine()).startsWith("* OK");

            send(out, "a1 LOGIN foo@localhost pwd" + CRLF);
            assertThat(lastLine(in, "a1")).startsWith("a1 OK");
            send(out, "a2 EXAMINE INBOX" + CRLF);
            assertThat(lastLine(in, "a2")).startsWith("a2 OK [READ-ONLY]");

            // Deliver a message while INBOX is EXAMINEd
            GreenMailUtil.sendTextEmail("foo@localhost", "bar@localhost", "recent", "body",
                greenMail.getSmtp().getServerSetup());
            assertThat(greenMail.waitForIncomingEmail(1)).isTrue();

            // CAPABILITY reports 1 EXISTS and 1 RECENT without clearing \Recent (RFC 3501 §6.3.2)
            send(out, "a3 CAPABILITY" + CRLF);
            List<String> cap = readUntilTag(in, "a3");
            assertThat(cap).anyMatch(line -> line.equals("* 1 EXISTS"));
            assertThat(cap).anyMatch(line -> line.equals("* 1 RECENT"));
            assertThat(cap.get(cap.size() - 1)).isEqualTo("a3 OK CAPABILITY completed.");

            // Subsequent SELECT still observes 1 RECENT
            send(out, "a4 SELECT INBOX" + CRLF);
            List<String> select = readUntilTag(in, "a4");
            assertThat(select).anyMatch(line -> line.equals("* 1 RECENT"));
            assertThat(select.get(select.size() - 1)).startsWith("a4 OK [READ-WRITE]");
        }
    }

    @Test
    public void capabilityHandlesNullHandlerAndNullHostWithoutThrowing() {
        ImapSessionImpl session = new ImapSessionImpl(null, null, null, "127.0.0.1");
        assertThat(session.getState()).isEqualTo(ImapSessionState.NON_AUTHENTICATED);

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ImapRequestLineReader request = new ImapRequestLineReader(
            new ByteArrayInputStream(CRLF.getBytes(StandardCharsets.US_ASCII)), out);
        ImapResponse response = new ImapResponse(out);
        response.setTag("a1");

        new CapabilityCommand().process(request, response, session);

        String[] lines = out.toString(StandardCharsets.US_ASCII).split("\r\n");
        assertThat(lines).hasSize(2);
        assertThat(parseCapabilityTokens(lines[0])).containsExactly(
            "IMAP4rev1", "LITERAL+", "UIDPLUS", "SORT", "IDLE", "MOVE", "SASL-IR", "AUTH=XOAUTH2");
        assertThat(lines[1]).isEqualTo("a1 OK CAPABILITY completed.");
    }

    private static List<String> parseCapabilityTokens(String line) {
        assertThat(line).startsWith("* CAPABILITY ");
        return Arrays.asList(line.substring("* CAPABILITY ".length()).split(" "));
    }

    private static void assertValidCapabilityTokens(List<String> tokens) {
        Set<String> unique = new LinkedHashSet<>(tokens);
        assertThat(unique).as("capability tokens must not contain duplicates").hasSameSizeAs(tokens);
        for (String token : tokens) {
            assertThat(token).isNotEmpty();
            // RFC 3501 §9: capability = ("AUTH=" auth-type) / atom; atom excludes atom-specials
            String atom = token.startsWith("AUTH=") ? token.substring("AUTH=".length()) : token;
            assertThat(atom).isNotEmpty();
            for (int i = 0; i < atom.length(); i++) {
                char c = atom.charAt(i);
                assertThat(c).as("valid ATOM-CHAR in capability '%s'", token)
                    .isGreaterThan((char) 0x20)
                    .isLessThan((char) 0x7f);
                assertThat("(){%*\"\\]").doesNotContain(String.valueOf(c));
            }
        }
    }

    private Socket connect() throws IOException {
        Socket socket = new Socket(greenMail.getImap().getBindTo(), greenMail.getImap().getPort());
        socket.setSoTimeout(5000);
        return socket;
    }

    private static BufferedReader reader(Socket socket) throws IOException {
        return new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.US_ASCII));
    }

    private static void send(OutputStream out, String data) throws IOException {
        out.write(data.getBytes(StandardCharsets.US_ASCII));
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

    private static String lastLine(BufferedReader in, String tag) throws IOException {
        List<String> lines = readUntilTag(in, tag);
        assertThat(lines).isNotEmpty();
        return lines.get(lines.size() - 1);
    }
}
