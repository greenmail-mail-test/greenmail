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
import jakarta.activation.DataHandler;
import jakarta.mail.BodyPart;
import jakarta.mail.FetchProfile;
import jakarta.mail.Flags;
import jakarta.mail.Folder;
import jakarta.mail.Message;
import jakarta.mail.MessagingException;
import jakarta.mail.Multipart;
import jakarta.mail.Session;
import jakarta.mail.UIDFolder;
import jakarta.mail.internet.MimeBodyPart;
import jakarta.mail.internet.MimeMessage;
import jakarta.mail.internet.MimeMultipart;
import jakarta.mail.util.ByteArrayDataSource;
import org.eclipse.angus.mail.iap.Response;
import org.eclipse.angus.mail.imap.IMAPFolder;
import org.eclipse.angus.mail.imap.IMAPStore;
import org.eclipse.angus.mail.imap.protocol.BODY;
import org.eclipse.angus.mail.imap.protocol.FLAGS;
import org.eclipse.angus.mail.imap.protocol.FetchResponse;
import org.eclipse.angus.mail.imap.protocol.IMAPResponse;
import org.eclipse.angus.mail.imap.protocol.RFC822DATA;
import org.junit.Rule;
import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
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

    @Test
    public void rfc822ItemsEquivalenceOctetInvariantAndImplicitSeenInSelectVsExamine() throws Exception {
        GreenMailUser user = greenMail.setUser("u@localhost", "u", "pwd");
        for (int i = 1; i <= 5; i++) {
            String raw = "From: sender@localhost\r\n"
                + "To: u@localhost\r\n"
                + "Subject: Equivalence " + i + "\r\n"
                + "Message-ID: <eq-" + i + "@localhost>\r\n"
                + "Content-Type: text/plain; charset=us-ascii\r\n"
                + "\r\n"
                + "Line one-" + i + "\r\n"
                + "Line two-" + i + "\r\n";
            user.deliver(GreenMailUtil.newMimeMessage(new ByteArrayInputStream(raw.getBytes(StandardCharsets.US_ASCII))));
        }

        MailFolder inbox = greenMail.getManagers().getImapHostManager().getFolder(user, "INBOX");
        int expectedSize1 = inbox.getMessages().get(0).getAttributes().getSize();

        try (IMAPStore store = greenMail.getImap().createStore()) {
            store.connect("u", "pwd");
            IMAPFolder folder = (IMAPFolder) store.getFolder("INBOX");

            // In EXAMINE (READ_ONLY), non-peek BODY[] / BODY[TEXT] / RFC822 / RFC822.TEXT MUST NOT set \Seen
            folder.open(Folder.READ_ONLY);
            for (String item : Arrays.asList(
                "BODY[]", "BODY[HEADER]", "BODY[TEXT]", "BODY.PEEK[]",
                "RFC822", "RFC822.HEADER", "RFC822.TEXT")) {
                Response[] ret = doOkCommand(folder, "FETCH 1 (" + item + ")");
                FetchResponse fr = (FetchResponse) ret[0];
                assertThat(fr.getItem(FLAGS.class)).as("EXAMINE %s must not emit FLAGS", item).isNull();
                assertThat(inbox.getMessages().get(0).isSet(Flags.Flag.SEEN))
                    .as("EXAMINE %s must not set \\Seen", item).isFalse();
            }

            // Exact octet equivalence: BODY[] == RFC822 == RFC822.SIZE; HEADER + TEXT == BODY[]
            byte[] bodyAll = fetchBodyBytes(folder, "FETCH 1 (BODY.PEEK[])");
            byte[] bodyHeader = fetchBodyBytes(folder, "FETCH 1 (BODY.PEEK[HEADER])");
            byte[] bodyText = fetchBodyBytes(folder, "FETCH 1 (BODY.PEEK[TEXT])");
            byte[] rfc822All = fetchRfc822Bytes(folder, "FETCH 1 (RFC822)");
            byte[] rfc822Header = fetchRfc822Bytes(folder, "FETCH 1 (RFC822.HEADER)");
            byte[] rfc822Text = fetchRfc822Bytes(folder, "FETCH 1 (RFC822.TEXT)");

            assertThat(bodyAll).hasSize(expectedSize1).isEqualTo(rfc822All);
            assertThat(bodyHeader).isEqualTo(rfc822Header);
            assertThat(bodyText).isEqualTo(rfc822Text);
            ByteArrayOutputStream combined = new ByteArrayOutputStream();
            combined.write(bodyHeader);
            combined.write(bodyText);
            assertThat(combined.toByteArray()).isEqualTo(bodyAll);
            folder.close(false);
        }

        // In SELECT (READ_WRITE), verify exact implicit \Seen & wire labels across two sessions
        try (ImapTestClient clientA = ImapTestClient.connect(greenMail.getImap());
             ImapTestClient clientB = ImapTestClient.connect(greenMail.getImap())) {
            assertThat(clientA.readGreeting()).startsWith("* OK");
            assertThat(clientA.lastLine("la", "LOGIN u pwd")).startsWith("la OK ");
            assertThat(clientA.lastLine("sa", "SELECT INBOX")).startsWith("sa OK [READ-WRITE]");

            assertThat(clientB.readGreeting()).startsWith("* OK");
            assertThat(clientB.lastLine("lb", "LOGIN u pwd")).startsWith("lb OK ");
            assertThat(clientB.lastLine("sb", "SELECT INBOX")).startsWith("sb OK [READ-WRITE]");

            // BODY.PEEK[...] and RFC822.HEADER do NOT set \Seen; response uses canonical BODY[...] (without .PEEK)
            String peekHeader = readFetchRawResponse(clientA, "p1", "FETCH 1 (body.peek[header])");
            assertThat(peekHeader)
                .startsWith("* 1 FETCH (BODY[HEADER] {")
                .doesNotContain("PEEK")
                .doesNotContain("FLAGS");
            assertThat(inbox.getMessages().get(0).isSet(Flags.Flag.SEEN)).isFalse();

            String rfcHeader = readFetchRawResponse(clientA, "p2", "FETCH 1 (rfc822.header)");
            assertThat(rfcHeader)
                .startsWith("* 1 FETCH (RFC822.HEADER {")
                .doesNotContain("FLAGS");
            assertThat(inbox.getMessages().get(0).isSet(Flags.Flag.SEEN)).isFalse();

            // Case-variant deduplication: BODY.PEEK[header] + BODY.PEEK[HEADER] emits BODY[HEADER] once
            String dedupCase = readFetchRawResponse(clientA, "p3", "FETCH 1 (BODY.PEEK[header] BODY.PEEK[HEADER])");
            assertThat(dedupCase.indexOf("BODY[HEADER]")).isGreaterThan(0);
            assertThat(dedupCase.indexOf("BODY[HEADER]", dedupCase.indexOf("BODY[HEADER]") + 1)).isEqualTo(-1);

            // Msg 1: BODY[TEXT] sets \Seen, emits FLAGS (\Seen), notifies Session B, no duplicate on Session A
            String seenText = readFetchRawResponse(clientA, "s1", "FETCH 1 (BODY[TEXT])");
            assertThat(seenText).startsWith("* 1 FETCH (FLAGS (\\Seen) BODY[TEXT] {");
            assertThat(seenText).doesNotContain("\r\n* 1 FETCH (FLAGS");
            assertThat(inbox.getMessages().get(0).isSet(Flags.Flag.SEEN)).isTrue();
            assertThat(clientB.command("nb1", "NOOP")).contains("* 1 FETCH (FLAGS (\\Seen))");

            // Second BODY[TEXT] on already-seen msg 1 does NOT re-emit FLAGS
            String alreadySeen = readFetchRawResponse(clientA, "s1b", "FETCH 1 (BODY[TEXT])");
            assertThat(alreadySeen).startsWith("* 1 FETCH (BODY[TEXT] {").doesNotContain("FLAGS");

            // Msg 2: RFC822 sets \Seen and returns RFC822 literal
            String seenRfc822 = readFetchRawResponse(clientA, "s2", "FETCH 2 (rfc822)");
            assertThat(seenRfc822).startsWith("* 2 FETCH (FLAGS (\\Seen) RFC822 {");
            assertThat(inbox.getMessages().get(1).isSet(Flags.Flag.SEEN)).isTrue();

            // Msg 3: RFC822.TEXT sets \Seen and returns RFC822.TEXT literal
            String seenRfcText = readFetchRawResponse(clientA, "s3", "FETCH 3 (rfc822.text)");
            assertThat(seenRfcText).startsWith("* 3 FETCH (FLAGS (\\Seen) RFC822.TEXT {");
            assertThat(inbox.getMessages().get(2).isSet(Flags.Flag.SEEN)).isTrue();

            // Msg 4: UID FETCH BODY[] sets \Seen and includes FLAGS and UID
            String seenUidBody = readFetchRawResponse(clientA, "s4", "UID FETCH 4 (BODY[])");
            assertThat(seenUidBody).startsWith("* 4 FETCH (FLAGS (\\Seen) UID 4 BODY[] {");
            assertThat(inbox.getMessages().get(3).isSet(Flags.Flag.SEEN)).isTrue();

            // Msg 5: Combined (BODY.PEEK[TEXT] BODY[TEXT]) deduplicates to one BODY[TEXT] AND sets \Seen
            String combinedPeekAndNonPeek = readFetchRawResponse(
                clientA, "s5", "FETCH 5 (BODY.PEEK[TEXT] BODY[TEXT])");
            assertThat(combinedPeekAndNonPeek).startsWith("* 5 FETCH (FLAGS (\\Seen) BODY[TEXT] {");
            int firstBodyText = combinedPeekAndNonPeek.indexOf("BODY[TEXT]");
            assertThat(combinedPeekAndNonPeek.indexOf("BODY[TEXT]", firstBodyText + 1)).isEqualTo(-1);
            assertThat(inbox.getMessages().get(4).isSet(Flags.Flag.SEEN)).isTrue();
        }
    }

    @Test
    public void sectionSpecifiersTopLevelRfc822NestedMultipartUnknownCharsetAnd32BitParts() throws Exception {
        GreenMailUser user = greenMail.setUser("u@localhost", "u", "pwd");
        Session smtpSession = greenMail.getSmtp().createSession();

        // Message 1: Top-level Content-Type: message/rfc822 encapsulating a 2-part multipart/mixed message
        MimeMultipart innerMp = new MimeMultipart("mixed");
        MimeBodyPart innerPart1 = new MimeBodyPart();
        innerPart1.setText("Embedded part 1.1");
        innerPart1.setHeader("X-Inner", "part-1-1");
        MimeBodyPart innerPart2 = new MimeBodyPart();
        innerPart2.setContent("<b>Embedded part 1.2</b>", "text/html; charset=us-ascii");
        innerMp.addBodyPart(innerPart1);
        innerMp.addBodyPart(innerPart2);

        MimeMessage innerMsg = new MimeMessage(smtpSession);
        innerMsg.setFrom("inner@localhost");
        innerMsg.setRecipients(Message.RecipientType.TO, "dest@localhost");
        innerMsg.setSubject("Inner Top-Level RFC822");
        innerMsg.setContent(innerMp);
        innerMsg.saveChanges();

        MimeMessage topLevelRfc822 = new MimeMessage(smtpSession);
        topLevelRfc822.setFrom("outer@localhost");
        topLevelRfc822.setRecipients(Message.RecipientType.TO, "u@localhost");
        topLevelRfc822.setSubject("Outer Wrapper");
        topLevelRfc822.setHeader("X-Outer", "outer-wrapper");
        topLevelRfc822.setContent(innerMsg, "message/rfc822");
        topLevelRfc822.saveChanges();
        user.deliver(topLevelRfc822);

        // Message 2: Multipart with nested multipart (1 -> 1.1), message/rfc822 with single-part (2),
        // and leaf part with bogus charset & unknown transfer encoding (3)
        String rawMsg2 = "From: sender@localhost\r\n"
            + "To: u@localhost\r\n"
            + "Subject: Complex Sections\r\n"
            + "MIME-Version: 1.0\r\n"
            + "Content-Type: multipart/mixed; boundary=\"OUTER\"\r\n"
            + "\r\n"
            + "--OUTER\r\n"
            + "Content-Type: multipart/mixed; boundary=\"INNER\"\r\n"
            + "X-Part: nested-mp\r\n"
            + "\r\n"
            + "--INNER\r\n"
            + "Content-Type: text/plain; charset=us-ascii\r\n"
            + "X-Part: leaf-1-1\r\n"
            + "\r\n"
            + "Nested leaf 1.1\r\n"
            + "--INNER--\r\n"
            + "--OUTER\r\n"
            + "Content-Type: message/rfc822\r\n"
            + "X-Part: rfc822-single\r\n"
            + "\r\n"
            + "From: inner-single@localhost\r\n"
            + "Subject: Single Embedded\r\n"
            + "Content-Type: text/plain; charset=us-ascii\r\n"
            + "\r\n"
            + "Single embedded body"
            + "\r\n--OUTER\r\n"
            + "Content-Type: text/plain; charset=x-nonexistent-charset\r\n"
            + "Content-Transfer-Encoding: x-unknown-cte\r\n"
            + "X-Part: bogus-charset\r\n"
            + "\r\n"
            + "Raw unknown charset payload"
            + "\r\n--OUTER--\r\n";
        user.deliver(GreenMailUtil.newMimeMessage(new ByteArrayInputStream(rawMsg2.getBytes(StandardCharsets.US_ASCII))));

        // Message 3: Single-part message with bogus charset & unknown transfer encoding
        String rawMsg3 = "From: sender@localhost\r\n"
            + "To: u@localhost\r\n"
            + "Subject: Bogus Single Charset\r\n"
            + "Content-Type: text/plain; charset=x-nonexistent-charset\r\n"
            + "Content-Transfer-Encoding: x-unknown-cte\r\n"
            + "\r\n"
            + "Raw single payload";
        user.deliver(GreenMailUtil.newMimeMessage(new ByteArrayInputStream(rawMsg3.getBytes(StandardCharsets.US_ASCII))));

        try (IMAPStore store = greenMail.getImap().createStore()) {
            store.connect("u", "pwd");
            IMAPFolder folder = (IMAPFolder) store.getFolder("INBOX");
            folder.open(Folder.READ_ONLY);

            // Message 1: Top-level message/rfc822
            assertThat(fetchBodyText(folder, "FETCH 1 (BODY.PEEK[HEADER])"))
                .contains("Subject: Outer Wrapper")
                .contains("X-Outer: outer-wrapper");
            assertThat(fetchBodyText(folder, "FETCH 1 (BODY.PEEK[1.MIME])"))
                .contains("X-Outer: outer-wrapper")
                .doesNotContain("Inner Top-Level RFC822");
            assertThat(fetchBodyText(folder, "FETCH 1 (BODY.PEEK[1])"))
                .contains("Subject: Inner Top-Level RFC822")
                .contains("Embedded part 1.1");
            assertThat(fetchBodyText(folder, "FETCH 1 (BODY.PEEK[1.HEADER])"))
                .contains("Subject: Inner Top-Level RFC822")
                .doesNotContain("X-Outer:");
            assertThat(fetchBodyText(folder, "FETCH 1 (BODY.PEEK[1.HEADER.FIELDS (Subject)])"))
                .isEqualTo("Subject: Inner Top-Level RFC822\r\n\r\n");
            assertThat(fetchBodyText(folder, "FETCH 1 (BODY.PEEK[1.HEADER.FIELDS.NOT (From)])"))
                .contains("Subject: Inner Top-Level RFC822")
                .doesNotContain("From:");
            assertThat(fetchBodyText(folder, "FETCH 1 (BODY.PEEK[1.TEXT])"))
                .contains("Embedded part 1.1")
                .doesNotContain("Subject: Inner Top-Level RFC822");
            assertThat(fetchBodyText(folder, "FETCH 1 (BODY.PEEK[1.1])")).isEqualTo("Embedded part 1.1");
            assertThat(fetchBodyText(folder, "FETCH 1 (BODY.PEEK[1.1.MIME])")).contains("X-Inner: part-1-1");
            assertThat(fetchBodyText(folder, "FETCH 1 (BODY.PEEK[1.2])")).isEqualTo("<b>Embedded part 1.2</b>");
            assertThat(fetchBodyBytesOrNull(folder, "FETCH 1 (BODY.PEEK[2])")).isNull();
            assertThat(fetchBodyBytesOrNull(folder, "FETCH 1 (BODY.PEEK[1.3])")).isNull();

            // Message 2: Nested multipart, single-part message/rfc822, and bogus-charset leaf part
            assertThat(fetchBodyText(folder, "FETCH 2 (BODY.PEEK[1])"))
                .contains("--INNER")
                .contains("Nested leaf 1.1");
            assertThat(fetchBodyText(folder, "FETCH 2 (BODY.PEEK[1.MIME])"))
                .contains("X-Part: nested-mp")
                .doesNotContain("Nested leaf 1.1");
            assertThat(fetchBodyText(folder, "FETCH 2 (BODY.PEEK[1.1])")).isEqualTo("Nested leaf 1.1");
            assertThat(fetchBodyText(folder, "FETCH 2 (BODY.PEEK[1.1.MIME])")).contains("X-Part: leaf-1-1");
            assertThat(fetchBodyBytesOrNull(folder, "FETCH 2 (BODY.PEEK[1.HEADER])")).isNull();

            assertThat(fetchBodyText(folder, "FETCH 2 (BODY.PEEK[2])"))
                .contains("Subject: Single Embedded")
                .contains("Single embedded body");
            assertThat(fetchBodyText(folder, "FETCH 2 (BODY.PEEK[2.MIME])"))
                .contains("X-Part: rfc822-single")
                .doesNotContain("Subject: Single Embedded");
            assertThat(fetchBodyText(folder, "FETCH 2 (BODY.PEEK[2.HEADER])"))
                .contains("Subject: Single Embedded")
                .doesNotContain("X-Part: rfc822-single");
            assertThat(fetchBodyText(folder, "FETCH 2 (BODY.PEEK[2.TEXT])")).isEqualTo("Single embedded body");
            assertThat(fetchBodyText(folder, "FETCH 2 (BODY.PEEK[2.1])")).isEqualTo("Single embedded body");
            assertThat(fetchBodyText(folder, "FETCH 2 (BODY.PEEK[2.1.MIME])")).contains("Subject: Single Embedded");
            assertThat(fetchBodyBytesOrNull(folder, "FETCH 2 (BODY.PEEK[2.2])")).isNull();
            assertThat(fetchBodyBytesOrNull(folder, "FETCH 2 (BODY.PEEK[2.1.HEADER])")).isNull();

            // Leaf part with unknown charset/CTE must not invoke getContent() and fail
            assertThat(fetchBodyText(folder, "FETCH 2 (BODY.PEEK[3])")).isEqualTo("Raw unknown charset payload");
            assertThat(fetchBodyText(folder, "FETCH 2 (BODY.PEEK[3.MIME])")).contains("X-Part: bogus-charset");
            assertThat(fetchBodyBytesOrNull(folder, "FETCH 2 (BODY.PEEK[3.1])")).isNull();

            // Message 3: Single-part with unknown charset/CTE must not fail on BODY[1] / BODY[1.MIME] / BODY[2]
            assertThat(fetchBodyText(folder, "FETCH 3 (BODY.PEEK[1])")).isEqualTo("Raw single payload");
            assertThat(fetchBodyText(folder, "FETCH 3 (BODY.PEEK[1.MIME])")).contains("Subject: Bogus Single Charset");
            assertThat(fetchBodyBytesOrNull(folder, "FETCH 3 (BODY.PEEK[2])")).isNull();
            assertThat(fetchBodyBytesOrNull(folder, "FETCH 3 (BODY.PEEK[1.1])")).isNull();
            assertThat(fetchBodyBytesOrNull(folder, "FETCH 3 (BODY.PEEK[1.HEADER])")).isNull();

            // Unsigned 32-bit part numbers >= 2^31 are syntactically valid nz-numbers -> NIL (not BAD)
            for (String section : Arrays.asList(
                "BODY.PEEK[2147483648]",
                "BODY.PEEK[4294967295]",
                "BODY.PEEK[4294967295]<0.10>",
                "BODY.PEEK[1.4294967295]")) {
                Response[] ret = doOkCommand(folder, "FETCH 2 (" + section + ")");
                BODY body = ((FetchResponse) ret[0]).getItem(BODY.class);
                assertThat(body).as(section).isNotNull();
                assertThat(body.getByteArray()).as("expected NIL for %s", section).isNull();
                if (section.contains("<0.10>")) {
                    assertThat(ret[0].toString()).contains("BODY[4294967295]<0> NIL");
                }
            }
        }
    }

    @Test
    public void headerFieldsQuotedBracketsLiteralsFoldedDuplicateHeadersAndLineInjectionSafety() throws Exception {
        GreenMailUser user = greenMail.setUser("u@localhost", "u", "pwd");
        String raw = "From: sender@localhost\r\n"
            + "To: u@localhost\r\n"
            + "Subject: Folded line one\r\n"
            + " folded line two\r\n"
            + "X-Tag: alpha\r\n"
            + "X-Tag: beta\r\n"
            + "\r\n"
            + "Body";
        user.deliver(GreenMailUtil.newMimeMessage(new ByteArrayInputStream(raw.getBytes(StandardCharsets.US_ASCII))));

        try (ImapTestClient client = ImapTestClient.connect(greenMail.getImap())) {
            assertThat(client.readGreeting()).startsWith("* OK");
            assertThat(client.lastLine("l1", "LOGIN u pwd")).startsWith("l1 OK ");
            assertThat(client.lastLine("s1", "SELECT INBOX")).startsWith("s1 OK [READ-WRITE]");

            // Folded header + duplicate headers + duplicate requested field names + exact match (no trailing ':')
            String foldedAndDup = readFetchRawResponse(
                client, "h1", "FETCH 1 (BODY.PEEK[HEADER.FIELDS (X-Tag x-tag Subject)])");
            assertThat(foldedAndDup)
                .startsWith("* 1 FETCH (BODY[HEADER.FIELDS (X-Tag x-tag Subject)] {")
                .contains("Subject: Folded line one\r\n folded line two\r\n")
                .contains("X-Tag: alpha\r\nX-Tag: beta\r\n\r\n");
            assertThat(foldedAndDup.indexOf("X-Tag: alpha", foldedAndDup.indexOf("X-Tag: alpha") + 1)).isEqualTo(-1);

            // Trailing ':' does not match header name "From" (RFC 3501 §6.4.5 exact match)
            String colonMismatch = readFetchRawResponse(client, "h2", "FETCH 1 (BODY.PEEK[HEADER.FIELDS (From:)])");
            assertThat(colonMismatch).contains("BODY[HEADER.FIELDS (From:)] {2}\r\n\r\n");

            // Quoted header field name containing ']' (previously truncated section at ']')
            String quotedBracket = readFetchRawResponse(
                client, "h3", "FETCH 1 (BODY.PEEK[HEADER.FIELDS (\"X-A]B\" \"From\")])");
            assertThat(quotedBracket)
                .startsWith("* 1 FETCH (BODY[HEADER.FIELDS (\"X-A]B\" From)] {")
                .contains("From: sender@localhost\r\n\r\n");

            // Unquoted ASTRING-CHAR ']' in header-fld-name is accepted and safely quoted in wire response
            String unquotedBracket = readFetchRawResponse(
                client, "h4", "FETCH 1 (BODY.PEEK[HEADER.FIELDS (X-A]B From)])");
            assertThat(unquotedBracket)
                .startsWith("* 1 FETCH (BODY[HEADER.FIELDS (\"X-A]B\" From)] {")
                .contains("From: sender@localhost\r\n\r\n");

            // Synchronizing {n} literal in HEADER.FIELDS (RFC 3501 §9 header-fld-name = astring)
            client.sendRaw("h5 FETCH 1 (BODY.PEEK[HEADER.FIELDS ({4}\r\n");
            assertThat(client.readCrlfLine()).startsWith("+ ");
            client.sendRaw("From)])\r\n");
            String syncLiteralResp = readFetchRawResponseBody(client, "h5");
            assertThat(syncLiteralResp)
                .startsWith("* 1 FETCH (BODY[HEADER.FIELDS (From)] {")
                .contains("From: sender@localhost\r\n\r\n");

            // Non-synchronizing LITERAL+ {n+} in HEADER.FIELDS followed by pipelined NOOP
            client.sendRaw("h6 FETCH 1 (BODY.PEEK[HEADER.FIELDS ({7+}\r\nSubject)])\r\nh7 NOOP\r\n");
            String litPlusResp = readFetchRawResponseBody(client, "h6");
            assertThat(litPlusResp)
                .startsWith("* 1 FETCH (BODY[HEADER.FIELDS (Subject)] {")
                .contains("Subject: Folded line one\r\n folded line two\r\n\r\n");
            assertThat(client.readUntilTag("h7")).containsExactly("h7 OK NOOP completed.");

            // CR/LF literal header field name must be framed as a literal in the response (no line injection)
            client.sendRaw("h8 FETCH 1 (BODY.PEEK[HEADER.FIELDS ({9+}\r\nX-A\r\nFAKE)])\r\nh9 NOOP\r\n");
            String crlfResp = readFetchRawResponseBody(client, "h8");
            assertThat(crlfResp)
                .startsWith("* 1 FETCH (BODY[HEADER.FIELDS ({9}\r\nX-A\r\nFAKE)] {2}\r\n\r\n)");
            assertThat(client.readUntilTag("h9")).containsExactly("h9 OK NOOP completed.");
        }
    }

    @Test
    public void partialFetchOriginTruncationExactEofAndMultiplePartials() throws Exception {
        GreenMailUser user = greenMail.setUser("u@localhost", "u", "pwd");
        String raw = "From: sender@localhost\r\n"
            + "To: u@localhost\r\n"
            + "Subject: Partial\r\n"
            + "\r\n"
            + "0123456789A";
        user.deliver(GreenMailUtil.newMimeMessage(new ByteArrayInputStream(raw.getBytes(StandardCharsets.US_ASCII))));

        try (ImapTestClient client = ImapTestClient.connect(greenMail.getImap())) {
            assertThat(client.readGreeting()).startsWith("* OK");
            assertThat(client.lastLine("l1", "LOGIN u pwd")).startsWith("l1 OK ");
            assertThat(client.lastLine("s1", "SELECT INBOX")).startsWith("s1 OK [READ-WRITE]");

            // RFC 3501 §6.4.5 note: <0.2048> on an 11-byte body MUST still emit BODY[TEXT]<0> {11}
            String truncatedZeroOrigin = readFetchRawResponse(client, "p1", "FETCH 1 (BODY.PEEK[TEXT]<0.2048>)");
            assertThat(truncatedZeroOrigin).isEqualTo("* 1 FETCH (BODY[TEXT]<0> {11}\r\n0123456789A)\r\n");

            // Origin exactly at EOF (11) returns empty literal {0} with <11>
            String exactEof = readFetchRawResponse(client, "p2", "FETCH 1 (BODY.PEEK[TEXT]<11.5>)");
            assertThat(exactEof).isEqualTo("* 1 FETCH (BODY[TEXT]<11> {0}\r\n)\r\n");

            // Multiple distinct partials + full section of the same section preserved in order
            String multi = readFetchRawResponse(
                client, "p3", "FETCH 1 (BODY.PEEK[TEXT]<0.4> BODY.PEEK[TEXT]<0.8> BODY.PEEK[TEXT]<8.10> BODY.PEEK[TEXT])");
            assertThat(multi).isEqualTo(
                "* 1 FETCH (BODY[TEXT]<0> {4}\r\n0123"
                    + " BODY[TEXT]<0> {8}\r\n01234567"
                    + " BODY[TEXT]<8> {3}\r\n89A"
                    + " BODY[TEXT] {11}\r\n0123456789A)\r\n");

            // Partial of HEADER.FIELDS is sliced after subsetting headers (RFC 3501 §6.4.5)
            String partialSubset = readFetchRawResponse(
                client, "p4", "FETCH 1 (BODY.PEEK[HEADER.FIELDS (From)]<6.6>)");
            assertThat(partialSubset).isEqualTo("* 1 FETCH (BODY[HEADER.FIELDS (From)]<6> {6}\r\nsender)\r\n");
        }
    }

    @Test
    public void sectionAndPartialSyntaxValidationAndBareLfSyncSafety() throws Exception {
        GreenMailUser user = greenMail.setUser("u@localhost", "u", "pwd");
        deliverTextMessages(user, 2);

        try (ImapTestClient clientA = ImapTestClient.connect(greenMail.getImap());
             ImapTestClient clientB = ImapTestClient.connect(greenMail.getImap())) {
            assertThat(clientA.readGreeting()).startsWith("* OK");
            assertThat(clientA.lastLine("la", "LOGIN u pwd")).startsWith("la OK ");
            assertThat(clientA.lastLine("sa", "SELECT INBOX")).startsWith("sa OK [READ-WRITE]");

            // Session B expunges message 1 so Session A has a pending EXPUNGE that rejected commands must not flush
            assertThat(clientB.readGreeting()).startsWith("* OK");
            assertThat(clientB.lastLine("lb", "LOGIN u pwd")).startsWith("lb OK ");
            assertThat(clientB.lastLine("sb", "SELECT INBOX")).startsWith("sb OK [READ-WRITE]");
            assertThat(clientB.lastLine("st", "STORE 1 +FLAGS.SILENT (\\Deleted)")).startsWith("st OK ");
            assertThat(clientB.lastLine("ex", "EXPUNGE")).startsWith("ex OK ");

            List<String> invalidCommands = Arrays.asList(
                // Leading-zero and out-of-range section part numbers (RFC 3501 §9 nz-number)
                "FETCH 2 BODY.PEEK[0]",
                "FETCH 2 BODY.PEEK[01]",
                "FETCH 2 BODY.PEEK[1.0]",
                "FETCH 2 BODY.PEEK[1.02]",
                "FETCH 2 BODY.PEEK[01.MIME]",
                "FETCH 2 BODY.PEEK[4294967296]",
                "FETCH 2 BODY.PEEK[1.4294967296]",
                // Malformed section structure and whitespace inside [...]
                "FETCH 2 BODY.PEEK[1.]",
                "FETCH 2 BODY.PEEK[.1]",
                "FETCH 2 BODY.PEEK[1..2]",
                "FETCH 2 BODY.PEEK[MIME]",
                "FETCH 2 BODY.PEEK[1.MIME.HEADER]",
                "FETCH 2 BODY.PEEK[HEADER.1]",
                "FETCH 2 BODY.PEEK[TEXT.1]",
                "FETCH 2 BODY.PEEK[ ]",
                "FETCH 2 BODY.PEEK[ HEADER]",
                "FETCH 2 BODY.PEEK[HEADER ]",
                "FETCH 2 BODY.PEEK[1 ]",
                "FETCH 2 BODY.PEEK[ 1]",
                // Malformed HEADER.FIELDS / HEADER.FIELDS.NOT lists
                "FETCH 2 BODY.PEEK[HEADER.FIELDS]",
                "FETCH 2 BODY.PEEK[HEADER.FIELDS(From)]",
                "FETCH 2 BODY.PEEK[HEADER.FIELDS  (From)]",
                "FETCH 2 BODY.PEEK[HEADER.FIELDS ()]",
                "FETCH 2 BODY.PEEK[HEADER.FIELDS ( )]",
                "FETCH 2 BODY.PEEK[HEADER.FIELDS ( From)]",
                "FETCH 2 BODY.PEEK[HEADER.FIELDS (From )]",
                "FETCH 2 BODY.PEEK[HEADER.FIELDS (From  To)]",
                "FETCH 2 BODY.PEEK[HEADER.FIELDS (From\tTo)]",
                "FETCH 2 BODY.PEEK[HEADER.FIELDS (\"\")]",
                "FETCH 2 BODY.PEEK[HEADER.FIELDS (\"From\\a\")]",
                "FETCH 2 BODY.PEEK[HEADER.FIELDS (\"From\0\")]",
                "FETCH 2 BODY.PEEK[HEADER.FIELDS (From*)]",
                "FETCH 2 BODY.PEEK[HEADER.FIELDS (From%)]",
                "FETCH 2 BODY.PEEK[HEADER.FIELDS (From\\)]",
                "FETCH 2 BODY.PEEK[HEADER.FIELDS (From()]",
                "FETCH 2 BODY.PEEK[HEADER.FIELDS (From{4})]",
                "FETCH 2 BODY.PEEK[HEADER.FIELDS (\"From\"\"To\")]",
                "FETCH 2 BODY.PEEK[HEADER.FIELDS (\"From\"To)]",
                "FETCH 2 BODY.PEEK[HEADER.FIELDS (From\"To\")]",
                "FETCH 2 BODY.PEEK[HEADER.FIELDS (From) extra]",
                "FETCH 2 BODY.PEEK[HEADER.FIELDS (From) ]",
                "FETCH 2 BODY.PEEK[HEADER.FIELDS.NOT]",
                "FETCH 2 BODY.PEEK[HEADER.FIELDS.NOT ()]",
                "FETCH 2 BODY.PEEK[HEADER.FIELDS.NOT ( From)]",
                "FETCH 2 BODY.PEEK[1.HEADER.FIELDS ()]",
                // Malformed partial specifiers (whitespace, leading zeros, bounds, syntax)
                "FETCH 2 BODY.PEEK[]<0.0>",
                "FETCH 2 BODY.PEEK[]<10.0>",
                "FETCH 2 BODY.PEEK[]<0>",
                "FETCH 2 BODY.PEEK[]<050>",
                "FETCH 2 BODY.PEEK[]<0.010>",
                "FETCH 2 BODY.PEEK[]< 0.10>",
                "FETCH 2 BODY.PEEK[]<0. 10>",
                "FETCH 2 BODY.PEEK[]<0 .10>",
                "FETCH 2 BODY.PEEK[]<0.10 >",
                "FETCH 2 BODY.PEEK[]< 50>",
                "FETCH 2 BODY.PEEK[]<50 >",
                "FETCH 2 BODY.PEEK[]<>",
                "FETCH 2 BODY.PEEK[]<.10>",
                "FETCH 2 BODY.PEEK[]<0.>",
                "FETCH 2 BODY.PEEK[]<0.10.20>",
                "FETCH 2 BODY.PEEK[]<-1.10>",
                "FETCH 2 BODY.PEEK[]<0.-5>",
                "FETCH 2 BODY.PEEK[]<4294967296.10>",
                "FETCH 2 BODY.PEEK[]<0.4294967296>",
                "FETCH 2 BODY.PEEK[]<0.10><0.5>",
                // RFC822* does not accept sections or partials
                "FETCH 2 RFC822<0.10>",
                "FETCH 2 RFC822.HEADER<0.10>",
                "FETCH 2 RFC822.TEXT<0.10>",
                "FETCH 2 RFC822[]",
                "FETCH 2 RFC822.HEADER[]",
                "FETCH 2 RFC822.TEXT[]"
            );

            int idx = 0;
            for (String badCmd : invalidCommands) {
                String tag = "b" + (++idx);
                List<String> lines = clientA.command(tag, badCmd);
                assertThat(lines).as("command '%s'", badCmd).hasSize(1);
                assertThat(lines.get(0)).as("command '%s'", badCmd).startsWith(tag + " BAD ");
            }

            // Empty synchronizing literal {0} in HEADER.FIELDS rejects BEFORE sending "+ OK"
            clientA.sendRaw("el1 FETCH 2 BODY.PEEK[HEADER.FIELDS ({0}\r\n");
            assertThat(clientA.readLine()).startsWith("el1 BAD ");

            // Empty non-synchronizing {0+} and NUL-containing {5+} drain payload and stay synchronized
            clientA.sendRaw("el2 FETCH 2 BODY.PEEK[HEADER.FIELDS ({0+}\r\n)]\r\n");
            assertThat(clientA.readUntilTag("el2")).singleElement().asString().startsWith("el2 BAD ");

            clientA.sendRaw("el3 FETCH 2 BODY.PEEK[HEADER.FIELDS ({5+}\r\nFrom\0)]\r\n");
            assertThat(clientA.readUntilTag("el3")).singleElement().asString().startsWith("el3 BAD ");

            // Unclosed '[', '(', '"', '<' terminated by bare LF MUST NOT swallow the next pipelined command
            List<String> bareLfTruncated = Arrays.asList(
                "FETCH 2 BODY.PEEK[",
                "FETCH 2 BODY.PEEK[HEADER",
                "FETCH 2 BODY.PEEK[1",
                "FETCH 2 BODY.PEEK[HEADER.FIELDS (From",
                "FETCH 2 BODY.PEEK[HEADER.FIELDS (\"From",
                "FETCH 2 BODY.PEEK[]<0.10"
            );
            int lfIdx = 0;
            for (String truncated : bareLfTruncated) {
                String badTag = "lf" + (++lfIdx);
                String okTag = "lfok" + lfIdx;
                clientA.sendRaw(badTag + " " + truncated + "\n" + okTag + " FETCH 2 (UID)\r\n");
                assertThat(clientA.readUntilTag(badTag))
                    .as("bare LF '%s'", truncated)
                    .singleElement().asString().startsWith(badTag + " BAD ");
                List<String> followUp = clientA.readUntilTag(okTag);
                assertThat(followUp.get(followUp.size() - 1))
                    .as("follow-up after bare LF '%s'", truncated)
                    .isEqualTo(okTag + " OK FETCH completed.");
                assertThat(followUp).noneMatch(l -> l.contains("EXPUNGE"));
            }

            // Pending EXPUNGE was never flushed by any rejected or non-UID FETCH; NOOP now delivers it
            assertThat(clientA.command("n1", "NOOP")).containsExactly("* 1 EXPUNGE", "n1 OK NOOP completed.");
        }
    }

    @Test
    public void jakartaMailMultipartAndAttachmentRetrievalInteroperability() throws Exception {
        GreenMailUser user = greenMail.setUser("u@localhost", "u", "pwd");
        Session smtpSession = greenMail.getSmtp().createSession();

        byte[] attachmentBytes = new byte[]{0x00, 0x01, 0x7F, (byte) 0x80, (byte) 0xFF, 0x42};
        MimeMultipart mp = new MimeMultipart("mixed");

        MimeBodyPart textPart = new MimeBodyPart();
        textPart.setText("Hello multipart body", "UTF-8");
        mp.addBodyPart(textPart);

        MimeBodyPart binPart = new MimeBodyPart();
        binPart.setFileName("sample.bin");
        binPart.setDataHandler(new DataHandler(new ByteArrayDataSource(attachmentBytes, "application/octet-stream")));
        mp.addBodyPart(binPart);

        MimeMessage msg = new MimeMessage(smtpSession);
        msg.setFrom("sender@localhost");
        msg.setRecipients(Message.RecipientType.TO, "u@localhost");
        msg.setSubject("Attachment Interop");
        msg.setContent(mp);
        msg.saveChanges();
        user.deliver(msg);

        try (IMAPStore store = greenMail.getImap().createStore()) {
            store.connect("u", "pwd");
            IMAPFolder folder = (IMAPFolder) store.getFolder("INBOX");

            // READ_ONLY: reading body + attachment must not set \Seen
            folder.open(Folder.READ_ONLY);
            Message roMsg = folder.getMessage(1);
            Multipart roMp = (Multipart) roMsg.getContent();
            assertThat(roMp.getCount()).isEqualTo(2);
            assertThat(roMp.getBodyPart(0).getContent()).isEqualTo("Hello multipart body");
            BodyPart roAttachment = roMp.getBodyPart(1);
            assertThat(roAttachment.getFileName()).isEqualTo("sample.bin");
            assertThat(roAttachment.getInputStream().readAllBytes()).isEqualTo(attachmentBytes);
            assertThat(roMsg.isSet(Flags.Flag.SEEN)).isFalse();
            folder.close(false);

            // READ_WRITE: reading body sets \Seen
            folder.open(Folder.READ_WRITE);
            Message rwMsg = folder.getMessage(1);
            Multipart rwMp = (Multipart) rwMsg.getContent();
            assertThat(rwMp.getBodyPart(0).getContent()).isEqualTo("Hello multipart body");
            assertThat(rwMp.getBodyPart(1).getInputStream().readAllBytes()).isEqualTo(attachmentBytes);
            assertThat(rwMsg.isSet(Flags.Flag.SEEN)).isTrue();
            folder.close(false);
        }
    }

    @Test
    public void envelopeGroupsPreservedDateAndBodyStructureExtensionsWireAndJakartaMailInterop() throws Exception {
        GreenMailUser user = greenMail.setUser("u@localhost", "u", "pwd");
        String inner = "Date: Thu, 02 Jan 2025 08:30:00 -0700\r\n" +
                "From: inner@example.com\r\n" +
                "Subject: Forwarded Inner\r\n" +
                "Content-Type: text/plain; charset=utf-8\r\n" +
                "Content-Disposition: inline; filename=\"inner.txt\"\r\n" +
                "Content-Language: en\r\n" +
                "Content-Location: cid:inner\r\n" +
                "\r\n" +
                "inner content\r\n";
        String raw = "Date: Fri, 03 Jan 2025 14:00:00 -0500\r\n" +
                "From: Alice <alice@example.com>, Bob <bob@example.com>\r\n" +
                "To: Team: carol@example.com, dave@example.com;\r\n" +
                "Cc: undisclosed-recipients:;\r\n" +
                "Subject: \r\n" +
                "Content-Type: message/rfc822\r\n" +
                "Content-MD5: Q2hlY2s=\r\n" +
                "Content-Disposition: attachment; filename=\"fwd.eml\"\r\n" +
                "Content-Language: en-US, fr\r\n" +
                "Content-Location: https://example.com/fwd\r\n" +
                "\r\n" +
                inner;
        MimeMessage msg = new MimeMessage(greenMail.getSmtp().createSession(),
                new ByteArrayInputStream(raw.getBytes(StandardCharsets.US_ASCII)));
        user.deliver(msg);

        // Raw wire verification
        try (ImapTestClient client = ImapTestClient.connect(greenMail.getImap())) {
            assertThat(client.readGreeting()).startsWith("* OK");
            assertThat(client.lastLine("l1", "LOGIN u pwd")).startsWith("l1 OK ");
            assertThat(client.lastLine("s1", "SELECT INBOX")).startsWith("s1 OK [READ-WRITE]");

            List<String> envLines = client.command("f1", "FETCH 1 (ENVELOPE BODY BODYSTRUCTURE)");
            assertThat(envLines).hasSize(2);
            String line = envLines.get(0);
            assertThat(line)
                    // Preserved Date timezone + empty Subject as "" (not NIL)
                    .contains("ENVELOPE (\"Fri, 03 Jan 2025 14:00:00 -0500\" \"\" ")
                    // Group addresses encoded per RFC 3501 §7.4.2
                    .contains("((NIL NIL \"Team\" NIL)(NIL NIL \"carol\" \"example.com\")(NIL NIL \"dave\" \"example.com\")(NIL NIL NIL NIL))")
                    .contains("((NIL NIL \"undisclosed-recipients\" NIL)(NIL NIL NIL NIL))")
                    // BODYSTRUCTURE includes inner and outer extensions
                    .contains("\"Q2hlY2s=\" (\"attachment\" (\"filename\" \"fwd.eml\")) (\"en-US\" \"fr\") \"https://example.com/fwd\"")
                    .contains("(\"inline\" (\"filename\" \"inner.txt\")) \"en\" \"cid:inner\"");
            int bodyIdx = line.indexOf(" BODY (");
            int bsIdx = line.indexOf(" BODYSTRUCTURE (");
            assertThat(bodyIdx).isGreaterThan(0);
            assertThat(bsIdx).isGreaterThan(bodyIdx);
            assertThat(line.substring(bodyIdx, bsIdx)).doesNotContain("inner.txt").doesNotContain("fwd.eml");
            assertThat(envLines.get(1)).isEqualTo("f1 OK FETCH completed.");
        }

        // Jakarta Mail / Angus Mail ENVELOPE + BODYSTRUCTURE parser interoperability
        try (IMAPStore store = greenMail.getImap().createStore()) {
            store.connect("u", "pwd");
            IMAPFolder folder = (IMAPFolder) store.getFolder("INBOX");
            folder.open(Folder.READ_ONLY);
            Message[] msgs = folder.getMessages();
            FetchProfile fp = new FetchProfile();
            fp.add(FetchProfile.Item.ENVELOPE);
            fp.add(FetchProfile.Item.CONTENT_INFO);
            folder.fetch(msgs, fp);

            Message fetched = msgs[0];
            assertThat(fetched.getSubject()).isEmpty();
            assertThat(fetched.getFrom()).hasSize(2);
            assertThat(fetched.getReplyTo()).hasSize(2);
            assertThat(fetched.getRecipients(Message.RecipientType.TO)).hasSize(1);
            assertThat(fetched.getRecipients(Message.RecipientType.TO)[0].toString())
                    .contains("Team:")
                    .contains("carol@example.com")
                    .contains("dave@example.com");
            assertThat(fetched.getRecipients(Message.RecipientType.CC)).hasSize(1);
            assertThat(fetched.getRecipients(Message.RecipientType.CC)[0].toString())
                    .contains("undisclosed-recipients");
            assertThat(fetched.getFileName()).isEqualTo("fwd.eml");
            folder.close(false);
        }
    }

    private static Response[] doOkCommand(IMAPFolder folder, String command) throws MessagingException {
        Response[] ret = (Response[]) folder.doCommand(protocol -> protocol.command(command, null));
        assertThat(ret[ret.length - 1].isOK()).as(command).isTrue();
        return ret;
    }

    private static byte[] fetchBodyBytes(IMAPFolder folder, String command) throws MessagingException {
        byte[] bytes = fetchBodyBytesOrNull(folder, command);
        assertThat(bytes).as(command).isNotNull();
        return bytes;
    }

    private static byte[] fetchBodyBytesOrNull(IMAPFolder folder, String command) throws MessagingException {
        Response[] ret = doOkCommand(folder, command);
        BODY body = ((FetchResponse) ret[0]).getItem(BODY.class);
        assertThat(body).as(command).isNotNull();
        return body.getByteArray() == null ? null : body.getByteArray().getNewBytes();
    }

    private static String fetchBodyText(IMAPFolder folder, String command) throws MessagingException {
        return new String(fetchBodyBytes(folder, command), StandardCharsets.US_ASCII);
    }

    private static byte[] fetchRfc822Bytes(IMAPFolder folder, String command) throws MessagingException {
        Response[] ret = doOkCommand(folder, command);
        RFC822DATA data = ((FetchResponse) ret[0]).getItem(RFC822DATA.class);
        assertThat(data).as(command).isNotNull();
        return data.getByteArray().getNewBytes();
    }

    /**
     * Sends a FETCH command over {@link ImapTestClient} and reads all untagged lines (preserving
     * exact {@code {n}\r\n<n octets>} literal boundaries) until the tagged {@code OK} line.
     */
    private static String readFetchRawResponse(ImapTestClient client, String tag, String cmd) throws IOException {
        client.sendLine(tag + " " + cmd);
        return readFetchRawResponseBody(client, tag);
    }

    private static String readFetchRawResponseBody(ImapTestClient client, String tag) throws IOException {
        StringBuilder untagged = new StringBuilder();
        while (true) {
            String line = client.readCrlfLine();
            if (line.startsWith(tag + " ")) {
                assertThat(line).as("tagged completion for %s", tag).startsWith(tag + " OK ");
                return untagged.toString();
            }
            untagged.append(line).append("\r\n");
            // While line ends with an IMAP literal count "{n}", read exactly n literal octets
            // and the continuation of the same response line.
            String currentSegment = line;
            while (true) {
                int literalLen = extractTrailingLiteralLength(currentSegment);
                if (literalLen < 0) {
                    break;
                }
                for (int i = 0; i < literalLen; i++) {
                    int b = client.readByte();
                    assertThat(b).as("unexpected EOF inside literal of %d bytes", literalLen).isNotEqualTo(-1);
                    untagged.append((char) (b & 0xFF));
                }
                currentSegment = client.readCrlfLine();
                untagged.append(currentSegment).append("\r\n");
            }
        }
    }

    private static int extractTrailingLiteralLength(String line) {
        if (!line.endsWith("}")) {
            return -1;
        }
        int openBrace = line.lastIndexOf('{');
        if (openBrace < 0 || openBrace + 1 >= line.length() - 1) {
            return -1;
        }
        String digits = line.substring(openBrace + 1, line.length() - 1);
        for (int i = 0; i < digits.length(); i++) {
            char c = digits.charAt(i);
            if (c < '0' || c > '9') {
                return -1;
            }
        }
        return Integer.parseInt(digits);
    }
}
