package com.icegreen.greenmail.imap.commands;

import com.icegreen.greenmail.imap.ImapHostManagerImpl;
import com.icegreen.greenmail.imap.ImapSessionFolder;
import com.icegreen.greenmail.imap.ImapSessionImpl;
import com.icegreen.greenmail.imap.ImapSessionState;
import com.icegreen.greenmail.imap.RecordingImapHandler;
import com.icegreen.greenmail.junit.GreenMailRule;
import com.icegreen.greenmail.store.InMemoryStore;
import com.icegreen.greenmail.store.MailFolder;
import com.icegreen.greenmail.store.SimpleMessageAttributes;
import com.icegreen.greenmail.store.StoredMessage;
import com.icegreen.greenmail.test.ConcurrencyTestSupport;
import com.icegreen.greenmail.test.ImapTestClient;
import com.icegreen.greenmail.user.GreenMailUser;
import com.icegreen.greenmail.user.UserManager;
import com.icegreen.greenmail.util.GreenMailUtil;
import com.icegreen.greenmail.util.ServerSetupTest;
import jakarta.mail.FetchProfile;
import jakarta.mail.Flags;
import jakarta.mail.Folder;
import jakarta.mail.Message;
import jakarta.mail.MessagingException;
import jakarta.mail.UIDFolder;
import jakarta.mail.internet.MimeBodyPart;
import jakarta.mail.internet.MimeMessage;
import jakarta.mail.internet.MimeMultipart;
import org.eclipse.angus.mail.iap.Response;
import org.eclipse.angus.mail.imap.IMAPFolder;
import org.eclipse.angus.mail.imap.IMAPStore;
import org.eclipse.angus.mail.imap.protocol.BODY;
import org.eclipse.angus.mail.imap.protocol.FetchResponse;
import org.eclipse.angus.mail.imap.protocol.IMAPResponse;
import org.junit.Rule;
import org.junit.Test;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.Month;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.TimeZone;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import static com.icegreen.greenmail.imap.commands.ImapCommandTestSupport.CRLF;
import static com.icegreen.greenmail.imap.commands.ImapCommandTestSupport.assertValidStates;
import static com.icegreen.greenmail.imap.commands.ImapCommandTestSupport.executeCommand;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Protocol, parsing, metadata, concurrency, and Jakarta Mail tests for IMAP {@code FETCH}
 * and {@code UID FETCH} (RFC 3501 §§6.4.5, 6.4.8, 7.4.1, 7.4.2, 9).
 */
public class FetchCommandTest {
    private static final Pattern INTERNALDATE_WIRE_PATTERN = Pattern.compile(
        "INTERNALDATE \"(\\d{2}-(?:Jan|Feb|Mar|Apr|May|Jun|Jul|Aug|Sep|Oct|Nov|Dec)-\\d{4} "
            + "\\d{2}:\\d{2}:\\d{2} [+-]\\d{4})\"");
    private static final DateTimeFormatter RFC3501_INTERNALDATE_PARSER =
        DateTimeFormatter.ofPattern("dd-MMM-yyyy HH:mm:ss Z", Locale.US);

    @Rule
    public final GreenMailRule greenMail = new GreenMailRule(ServerSetupTest.SMTP_IMAP);

    private void deliverTwentyPartMessage() throws MessagingException {
        greenMail.setUser("foo@localhost", "pwd");

        MimeMultipart alternative = new MimeMultipart("alternative");
        MimeBodyPart alt1 = new MimeBodyPart();
        alternative.addBodyPart(alt1);
        MimeMultipart mixed = new MimeMultipart("mixed");
        alt1.setContent(mixed);

        for (int i = 1; i <= 20; i++) {
            MimeBodyPart textPart = new MimeBodyPart();
            textPart.setContent("Part " + i, "text/plain");
            mixed.addBodyPart(textPart);
        }
        GreenMailUtil.sendMessageBody("foo@localhost", "from@localhost",
            "Muxed multiparts", alternative, null, greenMail.getSmtp().getServerSetup());

        assertThat(greenMail.waitForIncomingEmail(1)).isTrue();
    }

    private void deliverTextMessages(GreenMailUser user, int count) throws Exception {
        for (int i = 1; i <= count; i++) {
            user.deliver(GreenMailUtil.createTextEmail(
                user.getEmail(), "sender@localhost", "subject-" + i, "body-" + i,
                greenMail.getSmtp().getServerSetup()));
        }
    }

    @Test
    public void testFetchBodyPeekSection() throws Exception {
        deliverTwentyPartMessage();
        try (IMAPStore store = greenMail.getImap().createStore()) {
            store.connect("foo@localhost", "pwd");
            IMAPFolder folder = (IMAPFolder) store.getFolder("INBOX");
            folder.open(Folder.READ_ONLY);

            String cmd = "UID FETCH 1 (BODY.PEEK[1.1] BODY.PEEK[1.9] BODY.PEEK[1.15] BODY.PEEK[1.20])";
            Response[] ret = (Response[]) folder.doCommand(protocol -> protocol.command(cmd, null));

            IMAPResponse okResponse = (IMAPResponse) ret[1];
            assertThat(okResponse.isOK()).isTrue();

            List<String> received = FetchResponse
                .getItems(ret, 1, BODY.class).stream()
                .map(item -> new String(item.getByteArray().getNewBytes(), StandardCharsets.US_ASCII))
                .collect(Collectors.toList());

            List<String> expected = new ArrayList<>();
            expected.add("Part 1");
            expected.add("Part 9");
            expected.add("Part 15");
            expected.add("Part 20");
            assertThat(received).containsExactlyElementsOf(expected);
        }
    }

    @Test
    public void testFetchBodyElementsPreserveOrderAndDeduplicate() throws Exception {
        deliverTwentyPartMessage();
        try (IMAPStore store = greenMail.getImap().createStore()) {
            store.connect("foo@localhost", "pwd");
            IMAPFolder folder = (IMAPFolder) store.getFolder("INBOX");
            folder.open(Folder.READ_ONLY);

            String cmd = "UID FETCH 1 ("
                + "BODY.PEEK[1.3] "
                + "BODY.PEEK[1.1] "
                + "BODY.PEEK[1.3] "
                + "BODY.PEEK[1.2]<0.4> "
                + "BODY.PEEK[1.2]<0.4> "
                + "BODY.PEEK[1.2]<5.1>)";
            Response[] ret = (Response[]) folder.doCommand(protocol -> protocol.command(cmd, null));

            IMAPResponse okResponse = (IMAPResponse) ret[1];
            assertThat(okResponse.isOK()).isTrue();

            List<String> received = FetchResponse
                .getItems(ret, 1, BODY.class).stream()
                .map(item -> new String(item.getByteArray().getNewBytes(), StandardCharsets.US_ASCII))
                .collect(Collectors.toList());

            assertThat(received).containsExactly("Part 3", "Part 1", "Part", "2");
        }
    }

    @Test
    public void selectedStateMatrixAndReadOnlyExamineBehavior() throws Exception {
        ImapCommandFactory factory = new ImapCommandFactory();
        ImapCommand cmd = factory.getCommand("FETCH");
        assertValidStates(cmd, ImapSessionState.SELECTED);
        assertThat(cmd.validForState(null)).isFalse();

        GreenMailUser user = greenMail.setUser("u@localhost", "u", "pwd");
        deliverTextMessages(user, 1);

        try (ImapTestClient client = ImapTestClient.connect(greenMail.getImap())) {
            assertThat(client.readGreeting()).startsWith("* OK");

            // NON_AUTHENTICATED state: FETCH and UID FETCH rejected with tagged BAD
            assertThat(client.command("n1", "FETCH 1 FLAGS"))
                .singleElement().asString().startsWith("n1 BAD ");
            assertThat(client.command("n2", "UID FETCH 1 FLAGS"))
                .singleElement().asString().startsWith("n2 BAD ");

            // AUTHENTICATED state: still rejected with tagged BAD
            assertThat(client.lastLine("l1", "LOGIN u pwd")).startsWith("l1 OK ");
            assertThat(client.command("a1", "FETCH 1 FLAGS"))
                .singleElement().asString().startsWith("a1 BAD ");
            assertThat(client.command("a2", "UID FETCH 1 FLAGS"))
                .singleElement().asString().startsWith("a2 BAD ");

            // EXAMINE (read-only) allows FETCH and UID FETCH metadata & macros without mutating flags
            // and preserves \Recent on unsolicited arrivals
            assertThat(client.lastLine("e1", "EXAMINE INBOX")).startsWith("e1 OK [READ-ONLY]");
            List<String> examineFetch = client.command("f1", "FETCH 1 (FLAGS UID)");
            assertThat(examineFetch).containsExactly(
                "* 1 FETCH (FLAGS (\\Recent) UID 1)",
                "f1 OK FETCH completed.");

            // Deliver a second message while examined; unsolicited RECENT must not reset \Recent
            deliverTextMessages(user, 1);
            List<String> fetchAfterArrival = client.command("f2", "FETCH 1 FLAGS");
            assertThat(fetchAfterArrival).contains(
                "* 1 FETCH (FLAGS (\\Recent))",
                "* 2 EXISTS",
                "* 2 RECENT",
                "f2 OK FETCH completed.");

            // Re-SELECT read-write to confirm \Recent was preserved on both messages
            List<String> selectLines = client.command("s1", "SELECT INBOX");
            assertThat(selectLines).contains("* 2 EXISTS", "* 2 RECENT");
            assertThat(selectLines.get(selectLines.size() - 1)).startsWith("s1 OK [READ-WRITE]");
        }
    }

    @Test
    public void macrosAndMetadataItemsForFetchAndUidFetch() throws Exception {
        GreenMailUser user = greenMail.setUser("u@localhost", "u", "pwd");
        MimeMessage msg = GreenMailUtil.createTextEmail(
            user.getEmail(), "sender@localhost", "Metadata Check", "Hello metadata body",
            greenMail.getSmtp().getServerSetup());
        msg.setHeader("Content-Disposition", "inline; filename=\"note.txt\"");
        msg.saveChanges();
        user.deliver(msg);

        MailFolder inbox = greenMail.getManagers().getImapHostManager().getFolder(user, "INBOX");
        StoredMessage stored = inbox.getMessages().get(0);
        int expectedSize = stored.getAttributes().getSize();
        assertThat(expectedSize).isGreaterThan(0);

        try (ImapTestClient client = ImapTestClient.connect(greenMail.getImap())) {
            assertThat(client.readGreeting()).startsWith("* OK");
            assertThat(client.lastLine("l1", "LOGIN u pwd")).startsWith("l1 OK ");
            assertThat(client.lastLine("s1", "SELECT INBOX")).startsWith("s1 OK [READ-WRITE]");

            // Add system flag + custom keyword so FLAGS output covers both
            assertThat(client.lastLine("st1", "STORE 1 +FLAGS.SILENT (\\Flagged $CustomKey)"))
                .startsWith("st1 OK ");

            // FAST = (FLAGS INTERNALDATE RFC822.SIZE) — no ENVELOPE, BODY, BODYSTRUCTURE, or UID
            List<String> fast = client.command("m1", "fetch 1 fAsT");
            assertThat(fast).hasSize(2);
            assertThat(fast.get(0))
                .startsWith("* 1 FETCH (FLAGS (\\Flagged $CustomKey) INTERNALDATE \"")
                .contains(" RFC822.SIZE " + expectedSize + ")")
                .doesNotContain("ENVELOPE")
                .doesNotContain("BODY")
                .doesNotContain("UID ");
            assertThat(fast.get(1)).isEqualTo("m1 OK FETCH completed.");

            // ALL = (FLAGS INTERNALDATE RFC822.SIZE ENVELOPE) — no BODY, BODYSTRUCTURE, or UID
            List<String> all = client.command("m2", "FETCH 1 all");
            assertThat(all).hasSize(2);
            assertThat(all.get(0))
                .startsWith("* 1 FETCH (FLAGS (\\Flagged $CustomKey) INTERNALDATE \"")
                .contains(" RFC822.SIZE " + expectedSize + " ENVELOPE (")
                .contains("\"Metadata Check\"")
                .doesNotContain(" BODY ")
                .doesNotContain("BODYSTRUCTURE")
                .doesNotContain("UID ");
            assertThat(all.get(1)).isEqualTo("m2 OK FETCH completed.");

            // FULL = (FLAGS INTERNALDATE RFC822.SIZE ENVELOPE BODY) — non-extensible BODY, no BODYSTRUCTURE or UID
            List<String> full = client.command("m3", "FETCH 1 Full");
            assertThat(full).hasSize(2);
            assertThat(full.get(0))
                .contains("FLAGS (\\Flagged $CustomKey)")
                .contains("INTERNALDATE \"")
                .contains("RFC822.SIZE " + expectedSize)
                .contains("ENVELOPE (")
                .contains(" BODY (")
                .doesNotContain("BODYSTRUCTURE")
                .doesNotContain("UID ")
                .doesNotContain("\"inline\"");
            assertThat(full.get(1)).isEqualTo("m3 OK FETCH completed.");

            // UID FETCH with macros MUST implicitly include UID (RFC 3501 §6.4.8)
            for (String macro : Arrays.asList("ALL", "FAST", "FULL")) {
                List<String> uidMacro = client.command("um_" + macro, "UID FETCH 1 " + macro);
                assertThat(uidMacro).hasSize(2);
                assertThat(uidMacro.get(0)).as("UID FETCH %s includes UID", macro).contains(" UID 1)");
                assertThat(uidMacro.get(1)).isEqualTo("um_" + macro + " OK UID FETCH completed.");
            }

            // Single unparenthesized items (case-insensitive)
            assertThat(client.command("i1", "FETCH 1 flags")).containsExactly(
                "* 1 FETCH (FLAGS (\\Flagged $CustomKey))",
                "i1 OK FETCH completed.");
            assertThat(client.command("i2", "FETCH 1 uid")).containsExactly(
                "* 1 FETCH (UID 1)",
                "i2 OK FETCH completed.");
            assertThat(client.command("i3", "FETCH 1 rfc822.size")).containsExactly(
                "* 1 FETCH (RFC822.SIZE " + expectedSize + ")",
                "i3 OK FETCH completed.");
            List<String> dateLines = client.command("i4", "FETCH 1 InternalDate");
            assertThat(dateLines).hasSize(2);
            assertThat(INTERNALDATE_WIRE_PATTERN.matcher(dateLines.get(0)).find()).isTrue();
            assertThat(dateLines.get(1)).isEqualTo("i4 OK FETCH completed.");

            // BODY (non-extensible) vs BODYSTRUCTURE (extensible, includes Content-Disposition)
            List<String> bodyVsStruct = client.command("i5", "FETCH 1 (body bodystructure)");
            assertThat(bodyVsStruct).hasSize(2);
            String line = bodyVsStruct.get(0);
            int bodyIdx = line.indexOf("BODY (");
            int structIdx = line.indexOf("BODYSTRUCTURE (");
            assertThat(bodyIdx).isGreaterThan(0);
            assertThat(structIdx).isGreaterThan(bodyIdx);
            String bodyPart = line.substring(bodyIdx, structIdx);
            String structPart = line.substring(structIdx);
            assertThat(bodyPart).doesNotContain("\"inline\"");
            assertThat(structPart).contains("\"inline\"").contains("\"note.txt\"");

            // Duplicate metadata items deduplicated; UID FETCH without UID still emits UID once
            assertThat(client.command("d1", "FETCH 1 (FLAGS FLAGS UID UID)")).containsExactly(
                "* 1 FETCH (FLAGS (\\Flagged $CustomKey) UID 1)",
                "d1 OK FETCH completed.");
            assertThat(client.command("d2", "UID FETCH 1 FLAGS")).containsExactly(
                "* 1 FETCH (FLAGS (\\Flagged $CustomKey) UID 1)",
                "d2 OK UID FETCH completed.");
            assertThat(client.command("d3", "UID FETCH 1 (UID)")).containsExactly(
                "* 1 FETCH (UID 1)",
                "d3 OK UID FETCH completed.");

            // Clear all flags -> empty FLAGS ()
            assertThat(client.lastLine("st2", "STORE 1 FLAGS.SILENT ()")).startsWith("st2 OK ");
            assertThat(client.command("i6", "FETCH 1 FLAGS")).containsExactly(
                "* 1 FETCH (FLAGS ())",
                "i6 OK FETCH completed.");
        }
    }

    @Test
    public void parserValidationRejectsMalformedSyntaxWithoutDesyncOrFlushingExpunge() throws Exception {
        GreenMailUser user = greenMail.setUser("u@localhost", "u", "pwd");
        deliverTextMessages(user, 2);

        try (ImapTestClient clientA = ImapTestClient.connect(greenMail.getImap());
             ImapTestClient clientB = ImapTestClient.connect(greenMail.getImap())) {
            assertThat(clientA.readGreeting()).startsWith("* OK");
            assertThat(clientA.lastLine("l1", "LOGIN u pwd")).startsWith("l1 OK ");
            assertThat(clientA.lastLine("s1", "SELECT INBOX")).startsWith("s1 OK [READ-WRITE]");

            // Session B expunges message 1 so Session A has a pending EXPUNGE that rejected
            // FETCH commands must NOT flush.
            assertThat(clientB.readGreeting()).startsWith("* OK");
            assertThat(clientB.lastLine("b1", "LOGIN u pwd")).startsWith("b1 OK ");
            assertThat(clientB.lastLine("b2", "SELECT INBOX")).startsWith("b2 OK [READ-WRITE]");
            assertThat(clientB.lastLine("b3", "STORE 1 +FLAGS.SILENT (\\Deleted)")).startsWith("b3 OK ");
            assertThat(clientB.lastLine("b4", "EXPUNGE")).startsWith("b4 OK ");

            List<String> invalidCommands = Arrays.asList(
                // Missing arguments
                "FETCH",
                "FETCH 1",
                "FETCH 1 ",
                "UID FETCH",
                "UID FETCH 1",
                // Empty, padded, consecutive-space, unclosed, nested, or trailing-paren lists
                "FETCH 1 ()",
                "FETCH 1 ( )",
                "FETCH 1 ( FLAGS)",
                "FETCH 1 (FLAGS )",
                "FETCH 1 (FLAGS  UID)",
                "FETCH 1 (FLAGS",
                "FETCH 1 (",
                "FETCH 1 (FLAGS))",
                "FETCH 1 (FLAGS)EXTRA",
                "FETCH 1 ((FLAGS))",
                "FETCH 1 (FLAGS(UID))",
                "FETCH 1 FLAGS)",
                // Macros inside parenthesized list (RFC 3501 §§6.4.5, 9)
                "FETCH 1 (ALL)",
                "FETCH 1 (FAST)",
                "FETCH 1 (FULL)",
                "FETCH 1 (all)",
                "FETCH 1 (Fast)",
                "FETCH 1 (fUlL)",
                "FETCH 1 (FLAGS ALL)",
                "FETCH 1 (FAST UID)",
                "UID FETCH 1 (FULL)",
                // Multiple unparenthesized items or trailing space
                "FETCH 1 ALL FLAGS",
                "FETCH 1 FLAGS UID",
                "FETCH 1 FLAGS ",
                "FETCH 1 (FLAGS) ",
                // Unknown items, invalid section/partial targets, TAB, quotes
                "FETCH 1 BOGUS",
                "FETCH 1 BODY.PEEK",
                "FETCH 1 FLAGS.SILENT",
                "FETCH 1 FLAGS[]",
                "FETCH 1 ALL[]",
                "FETCH 1 BODYSTRUCTURE[]",
                "FETCH 1 [HEADER]",
                "FETCH 1 FLAGS<0.5>",
                "FETCH 1 BODY<0.5>",
                "FETCH 1 \"FLAGS\"",
                "FETCH 1\tFLAGS",
                "FETCH 1 (FLAGS\tUID)"
            );

            int idx = 0;
            for (String badCmd : invalidCommands) {
                String tag = "bad" + (++idx);
                List<String> lines = clientA.command(tag, badCmd);
                assertThat(lines).as("command '%s'", badCmd).hasSize(1);
                assertThat(lines.get(0)).as("command '%s'", badCmd).startsWith(tag + " BAD ");
                assertThat(lines).noneMatch(l -> l.contains("EXPUNGE"));
            }

            // Synchronizing literal in place of fetch-att MUST return BAD without sending "+ OK"
            clientA.sendRaw("lit1 FETCH 1 {5}\r\n");
            String litLine = clientA.readLine();
            assertThat(litLine).startsWith("lit1 BAD ");

            // Non-synchronizing LITERAL+ syntax is also rejected as invalid fetch-att token
            List<String> litPlus = clientA.command("lit2", "FETCH 1 {5+}");
            assertThat(litPlus).singleElement().asString().startsWith("lit2 BAD ");

            // Connection stays synchronized: none of the BAD FETCH commands flushed the pending
            // unsolicited updates, and valid FETCH still suppresses EXPUNGE while delivering the
            // pending flag update from Session B's STORE.
            List<String> validFetch = clientA.command("ok1", "FETCH 2 (UID)");
            assertThat(validFetch).containsExactly(
                "* 2 FETCH (UID 2)",
                "* 1 FETCH (FLAGS (\\Deleted))",
                "ok1 OK FETCH completed.");
        }
    }

    @Test
    public void overlongFetchAttributeAndSectionAreBounded() throws Exception {
        ImapHostManagerImpl host = new ImapHostManagerImpl(new InMemoryStore());
        UserManager userManager = new UserManager(host);
        GreenMailUser user = userManager.createUser("u@localhost", "u", "pwd");
        ImapSessionImpl session = new ImapSessionImpl(host, userManager, null, null);
        session.setAuthenticated(user);
        session.setSelected(host.getInbox(user), false);

        char[] overlong = new char[CommandParser.MAX_TOKEN_LENGTH + 16];
        Arrays.fill(overlong, 'A');
        String overlongToken = new String(overlong);

        FetchCommand fetchCmd = new FetchCommand();
        String attrOut = executeCommand(fetchCmd, "t1", "1 " + overlongToken, session);
        assertThat(attrOut).startsWith("t1 BAD ").contains("exceeds maximum length");

        String sectionOut = executeCommand(fetchCmd, "t2", "1 BODY[" + overlongToken + "]", session);
        assertThat(sectionOut).startsWith("t2 BAD ").contains("exceeds maximum length");
    }

    @Test
    public void sequenceSetRangesOutOfRangeEmptyMailboxAndWildcardSemantics() throws Exception {
        GreenMailUser user = greenMail.setUser("u@localhost", "u", "pwd");

        try (ImapTestClient client = ImapTestClient.connect(greenMail.getImap())) {
            assertThat(client.readGreeting()).startsWith("* OK");
            assertThat(client.lastLine("l1", "LOGIN u pwd")).startsWith("l1 OK ");
            assertThat(client.lastLine("s1", "SELECT INBOX")).startsWith("s1 OK [READ-WRITE]");

            // Empty mailbox: non-UID FETCH sequence sets (including '*') are BAD
            for (String cmd : Arrays.asList("FETCH * (FLAGS)", "FETCH 1 (FLAGS)", "FETCH 1:* (FLAGS)")) {
                assertThat(client.command("em", cmd)).as(cmd).singleElement().asString().startsWith("em BAD ");
            }
            // Empty mailbox: UID FETCH returns OK with zero FETCH responses
            for (String cmd : Arrays.asList("UID FETCH * (FLAGS)", "UID FETCH 1:* (FLAGS)", "UID FETCH 1 (FLAGS)")) {
                assertThat(client.command("eu", cmd)).as(cmd).containsExactly("eu OK UID FETCH completed.");
            }

            deliverTextMessages(user, 3);
            assertThat(client.lastLine("n1", "NOOP")).startsWith("n1 OK ");

            // Reverse range and overlapping ranges coalesced in ascending order
            assertThat(client.command("r1", "FETCH 3:1 (UID)")).containsExactly(
                "* 1 FETCH (UID 1)",
                "* 2 FETCH (UID 2)",
                "* 3 FETCH (UID 3)",
                "r1 OK FETCH completed.");
            assertThat(client.command("r2", "FETCH 2,1:3,2 (UID)")).containsExactly(
                "* 1 FETCH (UID 1)",
                "* 2 FETCH (UID 2)",
                "* 3 FETCH (UID 3)",
                "r2 OK FETCH completed.");

            // Non-UID out-of-range MSNs -> BAD
            for (String cmd : Arrays.asList(
                "FETCH 0 (UID)",
                "FETCH 01 (UID)",
                "FETCH 4 (UID)",
                "FETCH 1:4 (UID)",
                "FETCH 4:* (UID)",
                "FETCH 4294967296 (UID)"
            )) {
                assertThat(client.command("oor", cmd)).as(cmd).singleElement().asString().startsWith("oor BAD ");
            }

            // UID FETCH: invalid nz-numbers -> BAD; valid non-matching UIDs -> OK with 0 FETCH
            for (String cmd : Arrays.asList(
                "UID FETCH 0 (FLAGS)",
                "UID FETCH 01 (FLAGS)",
                "UID FETCH 4294967296 (FLAGS)"
            )) {
                assertThat(client.command("ubad", cmd)).as(cmd).singleElement().asString().startsWith("ubad BAD ");
            }
            assertThat(client.command("u1", "UID FETCH 999 (FLAGS)")).containsExactly("u1 OK UID FETCH completed.");
            assertThat(client.command("u2", "UID FETCH 4294967295 (FLAGS)")).containsExactly("u2 OK UID FETCH completed.");

            // RFC 3501 §§6.4.8, 9: 999:* and *:999 include the highest UID in a non-empty mailbox
            assertThat(client.command("u3", "UID FETCH 999:* (UID)")).containsExactly(
                "* 3 FETCH (UID 3)",
                "u3 OK UID FETCH completed.");
            assertThat(client.command("u4", "UID FETCH *:999 (UID)")).containsExactly(
                "* 3 FETCH (UID 3)",
                "u4 OK UID FETCH completed.");
        }
    }

    @Test
    public void expungeSuppressionAndUnnotifiedTailExpungeWildcardSemantics() throws Exception {
        GreenMailUser user = greenMail.setUser("u@localhost", "u", "pwd");
        deliverTextMessages(user, 3);

        try (ImapTestClient clientA = ImapTestClient.connect(greenMail.getImap());
             ImapTestClient clientB = ImapTestClient.connect(greenMail.getImap())) {
            assertThat(clientA.readGreeting()).startsWith("* OK");
            assertThat(clientA.lastLine("a1", "LOGIN u pwd")).startsWith("a1 OK ");
            assertThat(clientA.lastLine("a2", "SELECT INBOX")).startsWith("a2 OK [READ-WRITE]");

            assertThat(clientB.readGreeting()).startsWith("* OK");
            assertThat(clientB.lastLine("b1", "LOGIN u pwd")).startsWith("b1 OK ");
            assertThat(clientB.lastLine("b2", "SELECT INBOX")).startsWith("b2 OK [READ-WRITE]");

            // Session B expunges the tail message (MSN 3 / UID 3); Session A is unnotified
            assertThat(clientB.lastLine("b3", "STORE 3 +FLAGS.SILENT (\\Deleted)")).startsWith("b3 OK ");
            assertThat(clientB.lastLine("b4", "EXPUNGE")).startsWith("b4 OK ");

            // Non-UID FETCH * and 3:* MUST NOT match surviving MSN 2, and MUST suppress EXPUNGE
            // (Session B's earlier STORE queued an unsolicited FETCH for MSN 3 delivered on a3).
            assertThat(clientA.command("a3", "FETCH * (UID)")).containsExactly(
                "* 3 FETCH (FLAGS (\\Deleted))",
                "a3 OK FETCH completed.");
            assertThat(clientA.command("a4", "FETCH 3:* (UID)")).containsExactly("a4 OK FETCH completed.");

            // Non-UID FETCH 2:* matches surviving MSN 2 only (never MSN 3, no EXPUNGE)
            assertThat(clientA.command("a5", "FETCH 2:* (UID)")).containsExactly(
                "* 2 FETCH (UID 2)",
                "a5 OK FETCH completed.");

            // Non-UID FETCH 1:3 returns surviving MSNs 1 and 2 and still suppresses EXPUNGE
            assertThat(clientA.command("a6", "FETCH 1:3 (UID)")).containsExactly(
                "* 1 FETCH (UID 1)",
                "* 2 FETCH (UID 2)",
                "a6 OK FETCH completed.");

            // UID FETCH * DOES match the highest surviving UID (UID 2) using pre-EXPUNGE MSN 2,
            // followed by the pending * 3 EXPUNGE (RFC 3501 §§6.4.8, 7.4.1).
            assertThat(clientA.command("a7", "UID FETCH * (UID)")).containsExactly(
                "* 2 FETCH (UID 2)",
                "* 3 EXPUNGE",
                "a7 OK UID FETCH completed.");
        }
    }

    @Test
    public void internalDateFormattingIsLocaleSafeTimezoneConsistentAndNullSafe() throws Exception {
        Locale originalLocale = Locale.getDefault();
        TimeZone originalTimeZone = TimeZone.getDefault();
        try {
            // Non-US locale whose month names differ (e.g. Mrz, Mai, Okt, Dez)
            Locale.setDefault(Locale.GERMANY);

            // Verify all 12 months match RFC 3501 §9 English abbreviations and exact instant
            // across multiple JVM default timezones (including after TimeZone.setDefault changes).
            for (String tzId : Arrays.asList("UTC", "Asia/Tokyo", "America/Los_Angeles", "Asia/Kolkata")) {
                TimeZone.setDefault(TimeZone.getTimeZone(tzId));
                for (Month month : Month.values()) {
                    Instant instant = LocalDateTime.of(2026, month, 7, 9, 5, 3)
                        .toInstant(ZoneOffset.UTC);
                    String formatted = SimpleMessageAttributes.formatInternalDate(Date.from(instant));
                    assertThat(formatted)
                        .as("tz=%s month=%s", tzId, month)
                        .matches("\\d{2}-(?:Jan|Feb|Mar|Apr|May|Jun|Jul|Aug|Sep|Oct|Nov|Dec)-2026 \\d{2}:\\d{2}:\\d{2} [+-]\\d{4}");
                    Instant roundTripped = OffsetDateTime.parse(formatted, RFC3501_INTERNALDATE_PARSER).toInstant();
                    assertThat(roundTripped).as("round-trip tz=%s month=%s", tzId, month).isEqualTo(instant);
                }
            }

            // Verify wire FETCH INTERNALDATE under non-US locale and null receivedDate append
            TimeZone.setDefault(TimeZone.getTimeZone("Asia/Tokyo"));
            GreenMailUser user = greenMail.setUser("u@localhost", "u", "pwd");
            MailFolder inbox = greenMail.getManagers().getImapHostManager().getFolder(user, "INBOX");
            MimeMessage msg1 = GreenMailUtil.createTextEmail(
                user.getEmail(), "sender@localhost", "TZ Check", "body",
                greenMail.getSmtp().getServerSetup());
            Instant expectedInstant = Instant.parse("2026-12-07T01:02:03Z");
            inbox.appendMessage(msg1, new Flags(), Date.from(expectedInstant));

            MimeMessage msg2 = GreenMailUtil.createTextEmail(
                user.getEmail(), "sender@localhost", "Null Date Check", "body2",
                greenMail.getSmtp().getServerSetup());
            inbox.appendMessage(msg2, new Flags(), null);

            try (ImapTestClient client = ImapTestClient.connect(greenMail.getImap())) {
                assertThat(client.readGreeting()).startsWith("* OK");
                assertThat(client.lastLine("l1", "LOGIN u pwd")).startsWith("l1 OK ");
                assertThat(client.lastLine("s1", "SELECT INBOX")).startsWith("s1 OK [READ-WRITE]");

                List<String> lines = client.command("f1", "FETCH 1:2 (INTERNALDATE)");
                assertThat(lines).hasSize(3);
                assertThat(lines.get(0)).isEqualTo("* 1 FETCH (INTERNALDATE \"07-Dec-2026 10:02:03 +0900\")");

                Matcher matcher = INTERNALDATE_WIRE_PATTERN.matcher(lines.get(1));
                assertThat(matcher.find()).as("null receivedDate must still produce valid INTERNALDATE").isTrue();
                assertThat(lines.get(1)).doesNotContain("\"null\"");
                assertThat(lines.get(2)).isEqualTo("f1 OK FETCH completed.");
            }
        } finally {
            Locale.setDefault(originalLocale);
            TimeZone.setDefault(originalTimeZone);
        }
    }

    @Test
    public void envelopeMessageIdRepeatedAndConcurrentFetchDoesNotDoubleEscape() throws Exception {
        GreenMailUser user = greenMail.setUser("u@localhost", "u", "pwd");
        MimeMessage msg = GreenMailUtil.createTextEmail(
            user.getEmail(), "sender@localhost", "Quoted MsgId", "body",
            greenMail.getSmtp().getServerSetup());
        msg.setHeader("Message-ID", "<\"quoted\\\\id\"@example.com>");
        user.deliver(msg);

        try (ImapTestClient client = ImapTestClient.connect(greenMail.getImap())) {
            assertThat(client.readGreeting()).startsWith("* OK");
            assertThat(client.lastLine("l1", "LOGIN u pwd")).startsWith("l1 OK ");
            assertThat(client.lastLine("s1", "SELECT INBOX")).startsWith("s1 OK [READ-WRITE]");

            List<String> first = client.command("e1", "FETCH 1 ENVELOPE");
            List<String> second = client.command("e2", "FETCH 1 ENVELOPE");
            List<String> third = client.command("e3", "FETCH 1 ENVELOPE");

            assertThat(first).hasSize(2);
            assertThat(second).hasSize(2);
            assertThat(third).hasSize(2);
            assertThat(first.get(0)).isEqualTo(second.get(0)).isEqualTo(third.get(0));
            assertThat(first.get(0)).contains("<\\\"quoted\\\\\\\\id\\\"@example.com>");
        }
    }

    @Test
    public void nullSelectedFolderDetachedFolderAndClosingSessionSafety() throws Exception {
        ImapHostManagerImpl host = new ImapHostManagerImpl(new InMemoryStore());
        UserManager userManager = new UserManager(host);
        GreenMailUser user = userManager.createUser("u@localhost", "u", "pwd");

        ImapCommandFactory factory = new ImapCommandFactory();
        ImapCommand fetchCmd = factory.getCommand("FETCH");
        ImapCommand uidCmd = factory.getCommand("UID");

        // Null selected folder -> tagged NO (never NPE)
        ImapSessionImpl nullSelectedSession = new ImapSessionImpl(host, userManager, null, null);
        nullSelectedSession.setAuthenticated(user);
        assertThat(executeCommand(fetchCmd, "t1", "1 FLAGS", nullSelectedSession))
            .isEqualTo("t1 NO FETCH failed. No mailbox selected." + CRLF);
        assertThat(executeCommand(uidCmd, "t2", "FETCH 1 FLAGS", nullSelectedSession))
            .isEqualTo("t2 NO UID FETCH failed. No mailbox selected." + CRLF);

        // Detached ImapSessionFolder (simulating concurrent mailboxDeleted/deselect) -> tagged NO
        ImapSessionImpl detachedSession = new ImapSessionImpl(host, userManager, null, null);
        detachedSession.setAuthenticated(user);
        detachedSession.setSelected(host.getInbox(user), false);
        detachedSession.getSelected().deselect();
        assertThat(executeCommand(fetchCmd, "t3", "1 FLAGS", detachedSession))
            .isEqualTo("t3 NO FETCH failed. No mailbox selected." + CRLF);

        // Closing handler -> no output written after * BYE
        RecordingImapHandler quittingHandler = new RecordingImapHandler();
        quittingHandler.setQuitting(true);
        ImapSessionImpl closingSession = new ImapSessionImpl(host, userManager, quittingHandler, null);
        closingSession.setAuthenticated(user);
        closingSession.setSelected(host.getInbox(user), false);
        assertThat(executeCommand(fetchCmd, "t4", "1 FLAGS", closingSession)).isEmpty();
        assertThat(executeCommand(uidCmd, "t5", "FETCH 1 FLAGS", closingSession)).isEmpty();
    }

    @Test
    public void concurrentFetchStoreAndExpungeStayConsistent() throws Exception {
        GreenMailUser user = greenMail.setUser("u@localhost", "u", "pwd");
        deliverTextMessages(user, 10);

        CyclicBarrier barrier = new CyclicBarrier(3);
        ConcurrencyTestSupport.runConcurrently(1, 15_000L,
            () -> {
                try (ImapTestClient client = ImapTestClient.connect(greenMail.getImap())) {
                    assertThat(client.readGreeting()).startsWith("* OK");
                    assertThat(client.lastLine("l1", "LOGIN u pwd")).startsWith("l1 OK ");
                    assertThat(client.lastLine("s1", "SELECT INBOX")).startsWith("s1 OK [READ-WRITE]");
                    barrier.await(10, TimeUnit.SECONDS);

                    for (int i = 0; i < 15; i++) {
                        List<String> lines = client.command("f" + i,
                            "FETCH 1:* (FLAGS INTERNALDATE RFC822.SIZE ENVELOPE UID)");
                        assertThat(lines.get(lines.size() - 1)).isEqualTo("f" + i + " OK FETCH completed.");
                        assertThat(lines).noneMatch(l -> l.contains("EXPUNGE"));
                    }
                }
            },
            () -> {
                try (ImapTestClient client = ImapTestClient.connect(greenMail.getImap())) {
                    assertThat(client.readGreeting()).startsWith("* OK");
                    assertThat(client.lastLine("l1", "LOGIN u pwd")).startsWith("l1 OK ");
                    assertThat(client.lastLine("s1", "SELECT INBOX")).startsWith("s1 OK [READ-WRITE]");
                    barrier.await(10, TimeUnit.SECONDS);

                    for (int i = 0; i < 15; i++) {
                        List<String> lines = client.command("u" + i, "UID FETCH 1:* FULL");
                        assertThat(lines.get(lines.size() - 1)).isEqualTo("u" + i + " OK UID FETCH completed.");
                    }
                }
            },
            () -> {
                try (ImapTestClient client = ImapTestClient.connect(greenMail.getImap())) {
                    assertThat(client.readGreeting()).startsWith("* OK");
                    assertThat(client.lastLine("l1", "LOGIN u pwd")).startsWith("l1 OK ");
                    assertThat(client.lastLine("s1", "SELECT INBOX")).startsWith("s1 OK [READ-WRITE]");
                    barrier.await(10, TimeUnit.SECONDS);

                    // Concurrently toggle flags and expunge half the messages
                    assertThat(client.lastLine("st1", "UID STORE 2,4,6,8,10 +FLAGS.SILENT (\\Deleted \\Flagged)"))
                        .startsWith("st1 OK ");
                    assertThat(client.lastLine("ex1", "EXPUNGE")).startsWith("ex1 OK ");
                    for (int i = 0; i < 10; i++) {
                        assertThat(client.lastLine("st" + i, "UID STORE 1,3,5 +FLAGS.SILENT (\\Seen)"))
                            .startsWith("st" + i + " OK ");
                    }
                }
            });
    }

    @Test
    public void jakartaMailFetchProfileMetadataInteroperability() throws Exception {
        GreenMailUser user = greenMail.setUser("u@localhost", "u", "pwd");
        MimeMessage msg = GreenMailUtil.createTextEmail(
            user.getEmail(), "sender@localhost", "Jakarta FetchProfile", "Body text",
            greenMail.getSmtp().getServerSetup());
        user.deliver(msg);

        try (IMAPStore store = greenMail.getImap().createStore()) {
            store.connect("u", "pwd");
            IMAPFolder folder = (IMAPFolder) store.getFolder("INBOX");
            folder.open(Folder.READ_ONLY);

            Message[] messages = folder.getMessages();
            FetchProfile fp = new FetchProfile();
            fp.add(FetchProfile.Item.ENVELOPE);
            fp.add(FetchProfile.Item.FLAGS);
            fp.add(FetchProfile.Item.CONTENT_INFO);
            fp.add(FetchProfile.Item.SIZE);
            fp.add(UIDFolder.FetchProfileItem.UID);
            folder.fetch(messages, fp);

            assertThat(messages).hasSize(1);
            assertThat(messages[0].getSubject()).isEqualTo("Jakarta FetchProfile");
            assertThat(messages[0].getFrom()[0].toString()).contains("sender@localhost");
            assertThat(messages[0].getReceivedDate()).isNotNull();
            assertThat(messages[0].getSize()).isGreaterThan(0);
            assertThat(folder.getUID(messages[0])).isEqualTo(1L);
            assertThat(messages[0].getFlags().contains(Flags.Flag.RECENT)).isTrue();
            assertThat(messages[0].getFlags().contains(Flags.Flag.SEEN)).isFalse();
        }
    }
}
