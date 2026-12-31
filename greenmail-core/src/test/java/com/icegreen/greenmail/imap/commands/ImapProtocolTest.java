package com.icegreen.greenmail.imap.commands;

import com.icegreen.greenmail.imap.ImapConstants;
import com.icegreen.greenmail.imap.ImapHostManager;
import com.icegreen.greenmail.junit.GreenMailRule;
import com.icegreen.greenmail.store.FolderException;
import com.icegreen.greenmail.store.MailFolder;
import com.icegreen.greenmail.user.GreenMailUser;
import com.icegreen.greenmail.util.GreenMailUtil;
import com.icegreen.greenmail.util.ServerSetupTest;
import jakarta.mail.*;
import jakarta.mail.internet.MimeBodyPart;
import jakarta.mail.internet.MimeMessage;
import jakarta.mail.internet.MimeMultipart;
import org.assertj.core.api.SoftAssertions;
import org.eclipse.angus.mail.iap.Argument;
import org.eclipse.angus.mail.iap.ByteArray;
import org.eclipse.angus.mail.iap.Response;
import org.eclipse.angus.mail.imap.IMAPFolder;
import org.eclipse.angus.mail.imap.IMAPStore;
import org.eclipse.angus.mail.imap.protocol.*;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.Properties;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Low level IMAP protocol test cases.
 */
public class ImapProtocolTest {
    @Rule
    public final GreenMailRule greenMail = new GreenMailRule(ServerSetupTest.SMTP_IMAP);
    private GreenMailUser user;
    private IMAPStore store;

    @Before
    public void beforeEachTest() throws NoSuchProviderException {
        user = greenMail.setUser("foo@localhost", "pwd");

        int numberOfMails = 10;
        for (int i = 0; i < numberOfMails; i++) {
            GreenMailUtil.sendTextEmail("foo@localhost", "bar@localhost", "Test search " + i,
                "Test message content" + i,
                greenMail.getSmtp().getServerSetup());
        }
        greenMail.waitForIncomingEmail(numberOfMails);

        store = greenMail.getImap().createStore();
    }

    @Test
    public void testListAndStatusWithNonExistingFolder() throws MessagingException {
        store.connect("foo@localhost", "pwd");
        try {
            IMAPFolder folder = (IMAPFolder) store.getFolder("INBOX");
            folder.open(Folder.READ_ONLY);
            assertThat(folder.getFolder("non existent folder").exists()).isFalse();
            for (final String cmd : new String[]{
                "STATUS \"non existent folder\" (MESSAGES UIDNEXT UIDVALIDITY UNSEEN)",
                "SELECT \"non existent folder\""
            }) {
                Response[] ret = (Response[]) folder.doCommand(protocol -> protocol.command(cmd, null));

                IMAPResponse response = (IMAPResponse) ret[0];
                assertThat(response.isNO()).isTrue();
            }
        } finally {
            store.close();
        }
    }

    @Test
    public void testFetchUidsAndSize() throws MessagingException {
        store.connect("foo@localhost", "pwd");
        try {
            IMAPFolder folder = (IMAPFolder) store.getFolder("INBOX");
            folder.open(Folder.READ_ONLY);
            Response[] ret = (Response[]) folder.doCommand(protocol -> protocol.command("UID FETCH 1:* RFC822.SIZE", null));

            FetchResponse fetchResponse = (FetchResponse) ret[0];
            assertThat(fetchResponse.isBAD()).isFalse();
            assertThat(fetchResponse.getItemCount()).isEqualTo(2); // UID and SIZE

            RFC822SIZE size = fetchResponse.getItem(RFC822SIZE.class);
            assertThat(size).isNotNull();
            assertThat(size.size).isPositive();

            UID uid = fetchResponse.getItem(UID.class);
            assertThat(uid.uid).isEqualTo(folder.getUID(folder.getMessage(1)));
        } finally {
            store.close();
        }
    }

    @Test
    public void testFetchSpaceBeforeSize() throws MessagingException {
        store.connect("foo@localhost", "pwd");
        try {
            IMAPFolder folder = (IMAPFolder) store.getFolder("INBOX");
            // Read-write so the first non-peek BODY[HEADER] fetch sets \Seen and returns FLAGS.
            folder.open(Folder.READ_WRITE);

            // Fetch without partial as reference
            Response[] ret = (Response[]) folder.doCommand(protocol -> protocol.command("UID FETCH 1 (BODY[HEADER])", null));
            FetchResponse fetchResponse = (FetchResponse) ret[0];
            assertThat(fetchResponse.isBAD()).isFalse();
            assertThat(fetchResponse.getItemCount()).isEqualTo(3); // UID, BODY, FLAGS

            BODY body = fetchResponse.getItem(BODY.class);
            assertThat(body.isHeader()).isTrue();
            final String content = new String(body.getByteArray().getNewBytes(), StandardCharsets.US_ASCII);

            UID uid = fetchResponse.getItem(UID.class);
            assertThat(uid.uid).isEqualTo(folder.getUID(folder.getMessage(1)));

            // partial size only
            ret = (Response[]) folder.doCommand(protocol -> protocol.command("UID FETCH 1 (BODY[HEADER]<50>)", null));
            fetchResponse = (FetchResponse) ret[0];
            assertThat(fetchResponse.isBAD()).isFalse();
            assertThat(fetchResponse.getItemCount()).isEqualTo(2); // UID, BODY

            body = fetchResponse.getItem(BODY.class);
            assertThat(body.isHeader()).isTrue();
            assertThat(body.getByteArray().getCount()).isEqualTo(50);

            uid = fetchResponse.getItem(UID.class);
            assertThat(uid.uid).isEqualTo(folder.getUID(folder.getMessage(1)));

            // partial size and zero offset
            ret = (Response[]) folder.doCommand(protocol -> protocol.command("UID FETCH 1 (BODY[HEADER]<0.30>)", null));
            fetchResponse = (FetchResponse) ret[0];
            assertThat(fetchResponse.isBAD()).isFalse();
            assertThat(fetchResponse.getItemCount()).isEqualTo(2); // UID , BODY

            body = fetchResponse.getItem(BODY.class);
            assertThat(body.isHeader()).isTrue();
            assertThat(body.getByteArray().getCount()).isEqualTo(30);

            uid = fetchResponse.getItem(UID.class);
            assertThat(uid.uid).isEqualTo(folder.getUID(folder.getMessage(1)));

            // partial size and non-zero offset
            ret = (Response[]) folder.doCommand(
                protocol -> protocol.command("UID FETCH 1 (BODY[HEADER]<10.30>)", null));
            fetchResponse = (FetchResponse) ret[0];
            assertThat(fetchResponse.isBAD()).isFalse();
            assertThat(fetchResponse.getItemCount()).isEqualTo(2); // UID and SIZE

            body = fetchResponse.getItem(BODY.class);
            assertThat(body.isHeader()).isTrue();
            final ByteArray byteArray = body.getByteArray();
            assertThat(byteArray.getCount()).isEqualTo(30);
            assertThat(new String(byteArray.getNewBytes(), StandardCharsets.US_ASCII))
                .isEqualTo(content.substring(10, 10 + 30));

            uid = fetchResponse.getItem(UID.class);
            assertThat(uid.uid).isEqualTo(folder.getUID(folder.getMessage(1)));
        } finally {
            store.close();
        }
    }

    @Test
    public void testFetchPartialBodyHasSpaceBeforeLiteral() throws MessagingException {
        store.connect("foo@localhost", "pwd");
        try {
            IMAPFolder folder = (IMAPFolder) store.getFolder("INBOX");
            folder.open(Folder.READ_ONLY);

            // RFC 3501: msg-att-static = "BODY" section ["<" number ">"] SP nstring
            for (final String section : new String[]{"BODY.PEEK[]<0.20>", "BODY.PEEK[TEXT]<0.10>"}) {
                Response[] ret = (Response[]) folder.doCommand(
                    protocol -> protocol.command("UID FETCH 1 (" + section + ")", null));
                assertThat(ret[ret.length - 1].isOK()).isTrue();
                assertThat(ret[0].toString()).containsPattern("BODY\\[[A-Z]*\\]<0> \\{\\d+}");
            }
        } finally {
            store.close();
        }
    }

    @Test
    public void testFetchPartialOffsetBeyondContent() throws MessagingException {
        store.connect("foo@localhost", "pwd");
        try {
            IMAPFolder folder = (IMAPFolder) store.getFolder("INBOX");
            folder.open(Folder.READ_ONLY);

            // A partial origin octet at or beyond the content length must return an
            // empty result instead of failing, see https://www.rfc-editor.org/rfc/rfc3501#section-6.4.5
            Response[] ret = (Response[]) folder.doCommand(
                protocol -> protocol.command("UID FETCH 1 (BODY[HEADER]<100000.30>)", null));
            assertThat(ret[ret.length - 1].isOK()).isTrue();

            FetchResponse fetchResponse = (FetchResponse) ret[0];
            BODY body = fetchResponse.getItem(BODY.class);
            assertThat(body.isHeader()).isTrue();
            assertThat(body.getByteArray().getCount()).isEqualTo(0);
        } finally {
            store.close();
        }
    }

    @Test
    public void testFetchPartialValidationAndUnsigned32BitBounds() throws MessagingException {
        store.connect("foo@localhost", "pwd");
        try {
            IMAPFolder folder = (IMAPFolder) store.getFolder("INBOX");
            folder.open(Folder.READ_ONLY);

            // RFC 3501 §9: partial count is nz-number (1..4294967295), start is number (0..4294967295)
            for (final String cmd : new String[]{
                "UID FETCH 1 (BODY.PEEK[]<0.0>)",
                "UID FETCH 1 (BODY.PEEK[HEADER]<10.0>)",
                "UID FETCH 1 (BODY.PEEK[TEXT]<0>)",
                "UID FETCH 1 (BODY.PEEK[]<4294967296.10>)",
                "UID FETCH 1 (BODY.PEEK[]<0.4294967296>)"
            }) {
                Response[] ret = (Response[]) folder.doCommand(protocol -> protocol.command(cmd, null));
                assertThat(ret[ret.length - 1].isBAD()).as("expected BAD for '%s'", cmd).isTrue();
            }

            // Unsigned 32-bit start >= 2^31 must not overflow to a negative int (returns empty with positive origin)
            for (final String origin : new String[]{"2147483648", "4294967295"}) {
                Response[] ret = (Response[]) folder.doCommand(
                    protocol -> protocol.command("UID FETCH 1 (BODY.PEEK[TEXT]<" + origin + ".10>)", null));
                assertThat(ret[ret.length - 1].isOK()).as("expected OK for origin %s", origin).isTrue();
                assertThat(ret[0].toString()).contains("BODY[TEXT]<" + origin + "> {0}");
                BODY body = ((FetchResponse) ret[0]).getItem(BODY.class);
                assertThat(body.getByteArray().getCount()).isEqualTo(0);
            }

            // Unsigned 32-bit size >= 2^31 must not overflow to negative/small int (returns full content)
            for (final String size : new String[]{"2147483648", "4294967295"}) {
                Response[] ret = (Response[]) folder.doCommand(
                    protocol -> protocol.command("UID FETCH 1 (BODY.PEEK[TEXT]<0." + size + ">)", null));
                assertThat(ret[ret.length - 1].isOK()).as("expected OK for size %s", size).isTrue();
                BODY body = ((FetchResponse) ret[0]).getItem(BODY.class);
                assertThat(new String(body.getByteArray().getNewBytes(), StandardCharsets.US_ASCII))
                    .isEqualTo("Test message content0");
            }
        } finally {
            store.close();
        }
    }

    @Test
    public void testFetchHeaderFieldsAndHeaderFieldsNot() throws MessagingException {
        store.connect("foo@localhost", "pwd");
        try {
            IMAPFolder folder = (IMAPFolder) store.getFolder("INBOX");
            folder.open(Folder.READ_ONLY);

            // Single excluded field (regression: HEADER.FIELDS.NOT previously kept '(' in the first field name)
            Response[] ret = (Response[]) folder.doCommand(
                protocol -> protocol.command("UID FETCH 1 (BODY.PEEK[HEADER.FIELDS.NOT (From)])", null));
            assertThat(ret[ret.length - 1].isOK()).isTrue();
            String singleNot = new String(
                ((FetchResponse) ret[0]).getItem(BODY.class).getByteArray().getNewBytes(),
                StandardCharsets.US_ASCII);
            assertThat(singleNot)
                .doesNotContain("From:")
                .contains("Subject:")
                .contains("To:");

            // Multiple excluded fields, case-insensitive section keyword, and quoted astring field names
            for (final String section : new String[]{
                "BODY.PEEK[HEADER.FIELDS.NOT (From Subject)]",
                "BODY.PEEK[header.fields.not (from subject)]",
                "BODY.PEEK[HEADER.FIELDS.NOT (\"From\" \"Subject\")]"
            }) {
                ret = (Response[]) folder.doCommand(
                    protocol -> protocol.command("UID FETCH 1 (" + section + ")", null));
                assertThat(ret[ret.length - 1].isOK()).as("expected OK for %s", section).isTrue();
                String headers = new String(
                    ((FetchResponse) ret[0]).getItem(BODY.class).getByteArray().getNewBytes(),
                    StandardCharsets.US_ASCII);
                assertThat(headers)
                    .as("headers for %s", section)
                    .doesNotContain("From:")
                    .doesNotContain("Subject:")
                    .contains("To:");
            }

            // Matching HEADER.FIELDS with standard, lowercase, and quoted field names
            for (final String section : new String[]{
                "BODY.PEEK[HEADER.FIELDS (From Subject)]",
                "BODY.PEEK[header.fields (from subject)]",
                "BODY.PEEK[HEADER.FIELDS (\"From\" \"Subject\")]"
            }) {
                ret = (Response[]) folder.doCommand(
                    protocol -> protocol.command("UID FETCH 1 (" + section + ")", null));
                assertThat(ret[ret.length - 1].isOK()).as("expected OK for %s", section).isTrue();
                String headers = new String(
                    ((FetchResponse) ret[0]).getItem(BODY.class).getByteArray().getNewBytes(),
                    StandardCharsets.US_ASCII);
                assertThat(headers)
                    .as("headers for %s", section)
                    .contains("From:")
                    .contains("Subject:")
                    .doesNotContain("To:");
            }
        } finally {
            store.close();
        }
    }

    @Test
    public void testFetchHeadersIncludeTrailingBlankLineAndUtf8Bytes() throws MessagingException {
        byte[] rawUtf8Msg = (
            "From: bar@localhost\r\n" +
            "To: foo@localhost\r\n" +
            "Subject: Schön 日本語 €\r\n" +
            "Content-Type: text/plain; charset=UTF-8\r\n" +
            "\r\n" +
            "Body text").getBytes(StandardCharsets.UTF_8);
        user.deliver(GreenMailUtil.newMimeMessage(new ByteArrayInputStream(rawUtf8Msg)));

        store.connect("foo@localhost", "pwd");
        try {
            IMAPFolder folder = (IMAPFolder) store.getFolder("INBOX");
            folder.open(Folder.READ_ONLY);
            long uid = folder.getUID(folder.getMessage(11));

            // RFC 3501 §6.4.5 & §7.4.2: HEADER, HEADER.FIELDS, HEADER.FIELDS.NOT, and MIME
            // responses must always include the terminating blank line (\r\n).
            for (final String section : new String[]{
                "BODY.PEEK[HEADER]",
                "BODY.PEEK[HEADER.FIELDS (Subject)]",
                "BODY.PEEK[HEADER.FIELDS.NOT (From)]",
                "BODY.PEEK[1.MIME]"
            }) {
                byte[] bytes = fetchBodySectionBytes(folder, uid, section);
                assertThat(new String(bytes, StandardCharsets.UTF_8))
                    .as("trailing blank line for %s", section)
                    .endsWith("\r\n\r\n");
            }

            // RFC822.HEADER must also include the terminating blank line
            Response[] rfc822HeaderRet = (Response[]) folder.doCommand(
                protocol -> protocol.command("UID FETCH " + uid + " (RFC822.HEADER)", null));
            assertThat(rfc822HeaderRet[rfc822HeaderRet.length - 1].isOK()).isTrue();
            RFC822DATA rfc822Header = ((FetchResponse) rfc822HeaderRet[0]).getItem(RFC822DATA.class);
            assertThat(new String(rfc822Header.getByteArray().getNewBytes(), StandardCharsets.UTF_8))
                .endsWith("\r\n\r\n")
                .contains("Subject: Schön 日本語 €\r\n");

            // When zero headers match, only the delimiting blank line (\r\n) is returned
            byte[] emptyMatch = fetchBodySectionBytes(folder, uid, "BODY.PEEK[HEADER.FIELDS (X-No-Such-Header)]");
            assertThat(emptyMatch).isEqualTo("\r\n".getBytes(StandardCharsets.US_ASCII));

            // UTF-8 header bytes must be preserved intact (not corrupted to '?') and sliced by octet
            String expectedSubjectHeader = "Subject: Schön 日本語 €\r\n\r\n";
            byte[] expectedUtf8Bytes = expectedSubjectHeader.getBytes(StandardCharsets.UTF_8);
            byte[] subjectHeaderBytes = fetchBodySectionBytes(folder, uid, "BODY.PEEK[HEADER.FIELDS (Subject)]");
            assertThat(subjectHeaderBytes).isEqualTo(expectedUtf8Bytes);

            byte[] partialSubjectBytes = fetchBodySectionBytes(
                folder, uid, "BODY.PEEK[HEADER.FIELDS (Subject)]<0.20>");
            assertThat(partialSubjectBytes).hasSize(20);
            assertThat(partialSubjectBytes).isEqualTo(Arrays.copyOf(expectedUtf8Bytes, 20));
        } finally {
            store.close();
        }
    }

    @Test
    public void testFetchHeadersPreserveRawUtf8OctetsWhenAllowUtf8Disabled() throws MessagingException {
        String rawHeaders =
            "From: sender@example.com\r\n" +
            "To: test@\u0420aypal.com\r\n" +
            "Subject: ümläut\r\n" +
            "Message-ID: <utf8-test@example.com>\r\n" +
            "MIME-Version: 1.0\r\n" +
            "Content-Type: text/plain; charset=UTF-8\r\n";
        byte[] rawUtf8Msg = (rawHeaders + "\r\nBody\r\n").getBytes(StandardCharsets.UTF_8);

        // Parse with a session that does NOT enable mail.mime.allowutf8 (the Jakarta Mail default,
        // as used by GreenMail.loadEmails() and callers creating MimeMessage with default Session).
        Session session = Session.getInstance(new Properties());
        user.deliver(new MimeMessage(session, new ByteArrayInputStream(rawUtf8Msg)));

        store.connect("foo@localhost", "pwd");
        try {
            IMAPFolder folder = (IMAPFolder) store.getFolder("INBOX");
            folder.open(Folder.READ_ONLY);
            long uid = folder.getUID(folder.getMessage(11));

            byte[] expectedFullHeaders = (rawHeaders + "\r\n").getBytes(StandardCharsets.UTF_8);
            assertThat(fetchBodySectionBytes(folder, uid, "BODY.PEEK[HEADER]"))
                .isEqualTo(expectedFullHeaders);

            byte[] expectedToAndSubject = ("To: test@\u0420aypal.com\r\nSubject: ümläut\r\n\r\n")
                .getBytes(StandardCharsets.UTF_8);
            assertThat(fetchBodySectionBytes(folder, uid, "BODY.PEEK[HEADER.FIELDS (TO SUBJECT)]"))
                .isEqualTo(expectedToAndSubject);

            byte[] notFromBytes = fetchBodySectionBytes(folder, uid, "BODY.PEEK[HEADER.FIELDS.NOT (FROM)]");
            assertThat(new String(notFromBytes, StandardCharsets.UTF_8))
                .doesNotContain("From:")
                .contains("To: test@\u0420aypal.com\r\n")
                .contains("Subject: ümläut\r\n")
                .endsWith("\r\n\r\n");

            Response[] rfc822HeaderRet = (Response[]) folder.doCommand(
                protocol -> protocol.command("UID FETCH " + uid + " (RFC822.HEADER)", null));
            assertThat(rfc822HeaderRet[rfc822HeaderRet.length - 1].isOK()).isTrue();
            RFC822DATA rfc822Header = ((FetchResponse) rfc822HeaderRet[0]).getItem(RFC822DATA.class);
            assertThat(rfc822Header.getByteArray().getNewBytes()).isEqualTo(expectedFullHeaders);

            assertThat(fetchBodySectionBytes(folder, uid, "BODY.PEEK[]")).isEqualTo(rawUtf8Msg);
        } finally {
            store.close();
        }
    }

    @Test
    public void testMalformedFetchHeaderFieldsReturnsBadWithoutClosingConnection() throws MessagingException {
        store.connect("foo@localhost", "pwd");
        try {
            IMAPFolder folder = (IMAPFolder) store.getFolder("INBOX");
            folder.open(Folder.READ_ONLY);

            for (final String cmd : new String[]{
                "UID FETCH 1 (BODY.PEEK[HEADER.FIELDS.NOT])",
                "UID FETCH 1 (BODY.PEEK[HEADER.FIELDS])",
                "UID FETCH 1 (BODY.PEEK[HEADER.FIELDS.NOT ()])",
                "UID FETCH 1 (BODY.PEEK[HEADER.FIELDS ()])",
                "UID FETCH 1 (BODY.PEEK[HEADER.FIELDS.NOT(From)])",
                "UID FETCH 1 (BODY.PEEK[HEADER.FIELDS (From])",
                "UID FETCH 1 (BODY.PEEK[HEADER.FIELDS (From) extra])",
                "UID FETCH 1 (BODY.PEEK[HEADER.FIELDS (\"From)])"
            }) {
                Response[] ret = (Response[]) folder.doCommand(protocol -> protocol.command(cmd, null));
                IMAPResponse last = (IMAPResponse) ret[ret.length - 1];
                assertThat(last.isBAD()).as("expected BAD for '%s'", cmd).isTrue();

                // Connection must remain usable after a rejected FETCH.
                Response[] ok = (Response[]) folder.doCommand(
                    protocol -> protocol.command("UID FETCH 1 (BODY.PEEK[HEADER.FIELDS (From)])", null));
                assertThat(ok[ok.length - 1].isOK()).as("valid FETCH after '%s'", cmd).isTrue();
            }
        } finally {
            store.close();
        }
    }

    @Test
    public void testFetchWildcardWhenMsnsAndUidsDiverge() throws MessagingException {
        store.connect("foo@localhost", "pwd");
        try {
            IMAPFolder folder = (IMAPFolder) store.getFolder("INBOX");
            folder.open(Folder.READ_WRITE);

            // Expunge messages 1..8 so remaining messages have MSNs 1, 2 and UIDs 9, 10.
            for (int msn = 1; msn <= 8; msn++) {
                folder.getMessage(msn).setFlag(Flags.Flag.DELETED, true);
            }
            folder.expunge();
            assertThat(folder.getMessageCount()).isEqualTo(2);
            long uid1 = folder.getUID(folder.getMessage(1));
            long uid2 = folder.getUID(folder.getMessage(2));
            assertThat(uid1).isGreaterThan(2L);
            assertThat(uid2).isGreaterThan(uid1);

            // Non-UID FETCH with MSN range + '*' must not duplicate the last message
            Response[] ret = (Response[]) folder.doCommand(
                protocol -> protocol.command("FETCH 1:2,* (UID)", null));
            assertThat(ret).hasSize(3); // 2 FETCH responses + tagged OK
            assertThat(ret[2].isOK()).isTrue();
            assertThat(((FetchResponse) ret[0]).getNumber()).isEqualTo(1);
            assertThat(((FetchResponse) ret[0]).getItem(UID.class).uid).isEqualTo(uid1);
            assertThat(((FetchResponse) ret[1]).getNumber()).isEqualTo(2);
            assertThat(((FetchResponse) ret[1]).getItem(UID.class).uid).isEqualTo(uid2);

            // Non-UID FETCH with lower bound above MSN count (even when below last UID) must return BAD (RFC 3501 §9)
            ret = (Response[]) folder.doCommand(
                protocol -> protocol.command("FETCH 5:* (UID)", null));
            assertThat(ret[ret.length - 1].isBAD()).isTrue();

            // Non-UID FETCH with valid in-range lower bound + '*' returns the last message
            ret = (Response[]) folder.doCommand(
                protocol -> protocol.command("FETCH 2:* (UID)", null));
            assertThat(ret).hasSize(2); // 1 FETCH response + tagged OK
            assertThat(ret[1].isOK()).isTrue();
            assertThat(((FetchResponse) ret[0]).getNumber()).isEqualTo(2);
            assertThat(((FetchResponse) ret[0]).getItem(UID.class).uid).isEqualTo(uid2);

            // Non-UID FETCH '*' returns the last message once
            ret = (Response[]) folder.doCommand(
                protocol -> protocol.command("FETCH * (UID)", null));
            assertThat(ret).hasSize(2);
            assertThat(ret[1].isOK()).isTrue();
            assertThat(((FetchResponse) ret[0]).getNumber()).isEqualTo(2);
            assertThat(((FetchResponse) ret[0]).getItem(UID.class).uid).isEqualTo(uid2);

            // UID FETCH with UID range + '*' must not duplicate the last message
            ret = (Response[]) folder.doCommand(
                protocol -> protocol.command("UID FETCH " + uid1 + ":" + uid2 + ",* (FLAGS)", null));
            assertThat(ret).hasSize(3);
            assertThat(ret[2].isOK()).isTrue();
            assertThat(((FetchResponse) ret[0]).getItem(UID.class).uid).isEqualTo(uid1);
            assertThat(((FetchResponse) ret[1]).getItem(UID.class).uid).isEqualTo(uid2);

            // UID FETCH with lower bound above last UID + '*' must return the last message (RFC 3501 §6.4.8)
            ret = (Response[]) folder.doCommand(
                protocol -> protocol.command("UID FETCH " + (uid2 + 100) + ":* (FLAGS)", null));
            assertThat(ret).hasSize(2);
            assertThat(ret[1].isOK()).isTrue();
            assertThat(((FetchResponse) ret[0]).getItem(UID.class).uid).isEqualTo(uid2);
        } finally {
            store.close();
        }
    }

    @Test
    public void testStoreCopyAndMoveIncludeLastMessageForWildcard() throws Exception {
        final ImapHostManager imapHostManager = greenMail.getManagers().getImapHostManager();
        final MailFolder inbox = imapHostManager.getInbox(user);
        final MailFolder trash = imapHostManager.createMailbox(user, "Trash");

        store.connect("foo@localhost", "pwd");
        try {
            IMAPFolder folder = (IMAPFolder) store.getFolder("INBOX");
            folder.open(Folder.READ_WRITE);

            // Expunge first two messages so MSNs (1..8) and UIDs (3..10) diverge
            folder.setFlags(new int[]{1, 2}, new Flags(Flags.Flag.DELETED), true);
            folder.expunge();
            assertThat(folder.getMessageCount()).isEqualTo(8);
            long uid9 = folder.getUID(folder.getMessage(7));
            long uid10 = folder.getUID(folder.getMessage(8));
            assertThat(uid9).isGreaterThan(8L);
            assertThat(uid10).isGreaterThan(uid9);

            for (String command : new String[]{"STORE *", "STORE 8:*", "UID STORE *", "UID STORE 9999:*", "UID STORE *:9999"}) {
                doOkCommand(folder, "STORE 1:8 -FLAGS (\\Flagged)");
                Response[] ret = doOkCommand(folder, command + " +FLAGS (\\Flagged)");
                assertThat(ret).as(command).hasSize(2); // 1 untagged FETCH + tagged OK
                assertThat(ret[0]).as(command).isInstanceOf(FetchResponse.class);
                assertThat(((FetchResponse) ret[0]).getNumber()).as(command).isEqualTo(8);
                if (command.startsWith("UID ")) {
                    assertThat(((FetchResponse) ret[0]).getItem(UID.class).uid).as(command).isEqualTo(uid10);
                }
                assertThat(inbox.getMessages()).as(command).filteredOn(m -> m.isSet(Flags.Flag.FLAGGED))
                    .extracting(m -> m.getMimeMessage().getSubject()).containsExactly("Test search 9");
            }

            for (String command : new String[]{"COPY *", "COPY 8:*", "UID COPY *", "UID COPY 9999:*", "UID COPY *:9999"}) {
                Response[] ret = doOkCommand(folder, command + " Trash");
                assertThat(ret[ret.length - 1].toString()).as(command)
                    .contains("[COPYUID " + trash.getUidValidity() + " " + uid10 + " ");
                assertThat(trash.getMessages()).as(command)
                    .extracting(m -> m.getMimeMessage().getSubject()).containsExactly("Test search 9");
                trash.deleteAllMessages();
            }

            // UID COPY with divergent UID lower bound (uid9 > max MSN 8) copies both UID 9 and UID 10
            Response[] uidCopyRange = doOkCommand(folder, "UID COPY " + uid9 + ":* Trash");
            assertThat(uidCopyRange[uidCopyRange.length - 1].toString())
                .contains("[COPYUID " + trash.getUidValidity() + " " + uid9 + ":" + uid10 + " ");
            assertThat(trash.getMessages())
                .extracting(m -> m.getMimeMessage().getSubject()).containsExactly("Test search 8", "Test search 9");
            trash.deleteAllMessages();

            // Each MOVE makes the message before it the last one
            int expected = 9;
            for (String command : new String[]{"MOVE *", "MOVE 7:*", "UID MOVE *", "UID MOVE 9999:*"}) {
                long[] currentUids = inbox.getMessageUids();
                long movedUid = currentUids[currentUids.length - 1];
                Response[] ret = doOkCommand(folder, command + " Trash");
                assertThat(ret).as(command).anyMatch(r -> r.toString()
                    .contains("[COPYUID " + trash.getUidValidity() + " " + movedUid + " "));
                assertThat(trash.getMessages()).as(command)
                    .extracting(m -> m.getMimeMessage().getSubject()).containsExactly("Test search " + expected--);
                trash.deleteAllMessages();
            }
            assertThat(inbox.getMessageCount()).isEqualTo(4);

            // The last message is used only once if a number and the wildcard both match it
            doOkCommand(folder, "COPY 3:4,* Trash");
            assertThat(trash.getMessages())
                .extracting(m -> m.getMimeMessage().getSubject()).containsExactly("Test search 4", "Test search 5");
        } finally {
            store.close();
        }
    }

    @Test
    public void testUidExpungeIncludesLastMessageForWildcard() throws Exception {
        final MailFolder inbox = greenMail.getManagers().getImapHostManager().getInbox(user);

        store.connect("foo@localhost", "pwd");
        try {
            IMAPFolder folder = (IMAPFolder) store.getFolder("INBOX");
            folder.open(Folder.READ_WRITE);

            // The last message is not deleted, so the wildcard must not expunge the one before it
            doOkCommand(folder, "STORE 1:9 +FLAGS (\\Deleted)");
            Response[] ret = doOkCommand(folder, "UID EXPUNGE *");
            assertThat(ret).hasSize(1); // Only tagged OK, no EXPUNGE
            assertThat(inbox.getMessageCount()).isEqualTo(10);

            doOkCommand(folder, "STORE 10 +FLAGS (\\Deleted)");
            int expected = 10;
            for (String command : new String[]{"UID EXPUNGE *", "UID EXPUNGE 9999:*", "UID EXPUNGE *:9999"}) {
                ret = doOkCommand(folder, command);
                assertThat(ret).as(command).hasSize(2); // 1 EXPUNGE + tagged OK
                IMAPResponse expungeResponse = (IMAPResponse) ret[0];
                assertThat(expungeResponse.keyEquals("EXPUNGE")).as(command).isTrue();
                assertThat(expungeResponse.getNumber()).as(command).isEqualTo(expected);
                expected--;
                assertThat(inbox.getMessages()).as(command)
                    .extracting(m -> m.getMimeMessage().getSubject())
                    .hasSize(expected).last().isEqualTo("Test search " + (expected - 1));
            }

            // Lower-bound wildcard range expunges from the lower bound through the last message
            long uid5 = inbox.getMessages().get(4).getUid();
            ret = doOkCommand(folder, "UID EXPUNGE " + uid5 + ":*");
            assertThat(ret).hasSize(4); // 3 EXPUNGE (messages 7, 6, 5) + tagged OK
            assertThat(inbox.getMessages())
                .extracting(m -> m.getMimeMessage().getSubject())
                .containsExactly("Test search 0", "Test search 1", "Test search 2", "Test search 3");

            // Overlapping literal UID and wildcard expunges the last message once
            long lastUid = inbox.getMessages().get(3).getUid();
            ret = doOkCommand(folder, "UID EXPUNGE " + lastUid + ",*");
            assertThat(ret).hasSize(2); // 1 EXPUNGE + tagged OK
            assertThat(((IMAPResponse) ret[0]).keyEquals("EXPUNGE")).isTrue();
            assertThat(((IMAPResponse) ret[0]).getNumber()).isEqualTo(4);
            assertThat(inbox.getMessages())
                .extracting(m -> m.getMimeMessage().getSubject())
                .containsExactly("Test search 0", "Test search 1", "Test search 2");

            // Empty mailbox: UID EXPUNGE * must succeed with no EXPUNGE responses
            ret = doOkCommand(folder, "UID EXPUNGE 1:*");
            assertThat(ret).hasSize(4); // 3 EXPUNGE + tagged OK
            assertThat(inbox.getMessageCount()).isZero();

            ret = doOkCommand(folder, "UID EXPUNGE *");
            assertThat(ret).hasSize(1); // Only tagged OK
            assertThat(inbox.getMessageCount()).isZero();
        } finally {
            store.close();
        }
    }

    private static Response[] doOkCommand(IMAPFolder folder, String command) throws MessagingException {
        Response[] ret = (Response[]) folder.doCommand(protocol -> protocol.command(command, null));
        assertThat(ret[ret.length - 1].isOK()).as(command).isTrue();
        return ret;
    }

    @Test
    public void testFetchNestedMultipartRfc822AndMimeSections() throws MessagingException {
        Session smtpSession = greenMail.getSmtp().createSession();

        // Embedded message/rfc822 with nested multipart/mixed -> multipart/alternative
        MimeMultipart innerAlt = new MimeMultipart("alternative");
        MimeBodyPart innerAltPlain = new MimeBodyPart();
        innerAltPlain.setText("inner alt plain 2.2.1");
        innerAltPlain.setHeader("X-Part", "inner-2-2-1");
        innerAlt.addBodyPart(innerAltPlain);

        MimeBodyPart innerAltHtml = new MimeBodyPart();
        innerAltHtml.setContent("<b>inner alt html 2.2.2</b>", "text/html; charset=us-ascii");
        innerAltHtml.setHeader("X-Part", "inner-2-2-2");
        innerAlt.addBodyPart(innerAltHtml);

        MimeBodyPart innerAltContainer = new MimeBodyPart();
        innerAltContainer.setContent(innerAlt);

        MimeMultipart innerMixed = new MimeMultipart("mixed");
        MimeBodyPart innerText = new MimeBodyPart();
        innerText.setText("inner text 2.1");
        innerText.setHeader("X-Part", "inner-2-1");
        innerMixed.addBodyPart(innerText);
        innerMixed.addBodyPart(innerAltContainer);

        MimeMessage embeddedMessage = new MimeMessage(smtpSession);
        embeddedMessage.setFrom("inner-from@localhost");
        embeddedMessage.setRecipients(Message.RecipientType.TO, "inner-to@localhost");
        embeddedMessage.setSubject("Forwarded Subject");
        embeddedMessage.setContent(innerMixed);
        embeddedMessage.saveChanges();

        // Outer multipart/mixed:
        // 1: text/plain
        // 2: message/rfc822; name="forwarded.eml"
        // 3: multipart/mixed -> 3.1: text/plain
        MimeBodyPart outerPart1 = new MimeBodyPart();
        outerPart1.setText("outer text part 1");
        outerPart1.setHeader("X-Part", "outer-1");

        MimeBodyPart outerPart2 = new MimeBodyPart();
        outerPart2.setContent(embeddedMessage, "message/rfc822");
        outerPart2.setHeader("Content-Type", "message/rfc822; name=\"forwarded.eml\"");
        outerPart2.setHeader("X-Part", "rfc822-wrapper");

        MimeMultipart nestedMixed = new MimeMultipart("mixed");
        MimeBodyPart nestedPart31 = new MimeBodyPart();
        nestedPart31.setText("nested part 3.1");
        nestedPart31.setHeader("X-Part", "nested-3-1");
        nestedMixed.addBodyPart(nestedPart31);

        MimeBodyPart outerPart3 = new MimeBodyPart();
        outerPart3.setContent(nestedMixed);
        outerPart3.setHeader("X-Part", "outer-3");

        MimeMultipart outerMixed = new MimeMultipart("mixed");
        outerMixed.addBodyPart(outerPart1);
        outerMixed.addBodyPart(outerPart2);
        outerMixed.addBodyPart(outerPart3);

        MimeMessage complexMessage = new MimeMessage(smtpSession);
        complexMessage.setFrom("bar@localhost");
        complexMessage.setRecipients(Message.RecipientType.TO, "foo@localhost");
        complexMessage.setSubject("Outer Complex Subject");
        complexMessage.setContent(outerMixed);
        complexMessage.saveChanges();

        GreenMailUtil.sendMimeMessage(complexMessage);
        assertThat(greenMail.waitForIncomingEmail(11)).isTrue();

        store.connect("foo@localhost", "pwd");
        try {
            IMAPFolder folder = (IMAPFolder) store.getFolder("INBOX");
            folder.open(Folder.READ_ONLY);
            long complexUid = folder.getUID(folder.getMessage(11));

            // BODY[2] on message/rfc822 returns the entire encapsulated message
            String part2Full = fetchBodySection(folder, complexUid, "BODY.PEEK[2]");
            assertThat(part2Full)
                .contains("Subject: Forwarded Subject")
                .contains("inner text 2.1")
                .contains("<b>inner alt html 2.2.2</b>");

            // BODY[2.HEADER] and BODY[2.HEADER.FIELDS (Subject)] work even with Content-Type parameters
            String part2Header = fetchBodySection(folder, complexUid, "BODY.PEEK[2.HEADER]");
            assertThat(part2Header)
                .contains("Subject: Forwarded Subject")
                .doesNotContain("X-Part: rfc822-wrapper");
            assertThat(fetchBodySection(folder, complexUid, "BODY.PEEK[2.HEADER.FIELDS (Subject)]"))
                .contains("Subject: Forwarded Subject")
                .doesNotContain("From:");

            // BODY[2.MIME] returns MIME headers of part 2 itself, not the encapsulated message's headers
            String part2Mime = fetchBodySection(folder, complexUid, "BODY.PEEK[2.MIME]");
            assertThat(part2Mime)
                .contains("X-Part: rfc822-wrapper")
                .contains("message/rfc822")
                .doesNotContain("Subject: Forwarded Subject");

            // BODY[2.TEXT] returns the encapsulated message's body
            String part2Text = fetchBodySection(folder, complexUid, "BODY.PEEK[2.TEXT]");
            assertThat(part2Text)
                .contains("inner text 2.1")
                .doesNotContain("Subject: Forwarded Subject");

            // Subparts of message/rfc822 (previously failed with ClassCastException)
            assertThat(fetchBodySection(folder, complexUid, "BODY.PEEK[2.1]")).isEqualTo("inner text 2.1");
            assertThat(fetchBodySection(folder, complexUid, "BODY.PEEK[2.1.MIME]")).contains("X-Part: inner-2-1");
            assertThat(fetchBodySection(folder, complexUid, "BODY.PEEK[2.2.1]")).isEqualTo("inner alt plain 2.2.1");
            assertThat(fetchBodySection(folder, complexUid, "BODY.PEEK[2.2.2]")).isEqualTo("<b>inner alt html 2.2.2</b>");
            assertThat(fetchBodySection(folder, complexUid, "BODY.PEEK[2.2.2.MIME]")).contains("X-Part: inner-2-2-2");
            assertThat(fetchBodySection(folder, complexUid, "BODY.PEEK[2.2.2.mime]")).contains("X-Part: inner-2-2-2");

            // Nested multipart MIME headers (previously only looked at strs[0])
            assertThat(fetchBodySection(folder, complexUid, "BODY.PEEK[3.1.MIME]"))
                .contains("X-Part: nested-3-1")
                .doesNotContain("X-Part: outer-3");
            assertThat(fetchBodySection(folder, complexUid, "BODY.PEEK[3.1.mime]"))
                .contains("X-Part: nested-3-1");

            // BODY[1.TEXT] returns part 1's body, not the outer multipart message body
            assertThat(fetchBodySection(folder, complexUid, "BODY.PEEK[1.TEXT]"))
                .isEqualTo("outer text part 1");

            // Single-part message BODY[1.MIME] and BODY[1.mime] (previously threw ClassCastException)
            long singlePartUid = folder.getUID(folder.getMessage(1));
            assertThat(fetchBodySection(folder, singlePartUid, "BODY.PEEK[1.MIME]"))
                .contains("Subject: Test search 0");
            assertThat(fetchBodySection(folder, singlePartUid, "BODY.PEEK[1.mime]"))
                .contains("Subject: Test search 0");

            // Bare MIME and zero part numbers must be rejected with BAD without closing the connection
            for (final String cmd : new String[]{
                "UID FETCH " + complexUid + " (BODY.PEEK[MIME])",
                "UID FETCH " + complexUid + " (BODY.PEEK[mime])",
                "UID FETCH " + complexUid + " (BODY.PEEK[0.MIME])",
                "UID FETCH " + complexUid + " (BODY.PEEK[0])"
            }) {
                Response[] ret = (Response[]) folder.doCommand(protocol -> protocol.command(cmd, null));
                assertThat(ret[ret.length - 1].isBAD()).as("expected BAD for '%s'", cmd).isTrue();
            }

            // Bogus *MIME suffix must not be treated as MIME
            Response[] bogusMime = (Response[]) folder.doCommand(
                protocol -> protocol.command("UID FETCH " + complexUid + " (BODY.PEEK[1.FOOMIME])", null));
            assertThat(bogusMime[bogusMime.length - 1].isBAD()).isTrue();
        } finally {
            store.close();
        }
    }

    @Test
    public void testFetchSinglePartPreservesTransferEncodingAndTrailingBytes() throws MessagingException, IOException {
        // 1) Single-part application/octet-stream with 8bit CTE and trailing NUL byte
        byte[] rawBinaryPayload = new byte[]{0x01, 0x02, 'A', 'B', 0x00};
        ByteArrayOutputStream raw8bitMsg = new ByteArrayOutputStream();
        raw8bitMsg.write((
            "From: bar@localhost\r\n" +
            "To: foo@localhost\r\n" +
            "Subject: Binary 8bit\r\n" +
            "MIME-Version: 1.0\r\n" +
            "Content-Type: application/octet-stream\r\n" +
            "Content-Transfer-Encoding: 8bit\r\n" +
            "\r\n").getBytes(StandardCharsets.US_ASCII));
        raw8bitMsg.write(rawBinaryPayload);
        user.deliver(GreenMailUtil.newMimeMessage(new ByteArrayInputStream(raw8bitMsg.toByteArray())));

        // 2) Single-part application/octet-stream with quoted-printable CTE
        user.deliver(GreenMailUtil.newMimeMessage(
            "From: bar@localhost\r\n" +
            "To: foo@localhost\r\n" +
            "Subject: Binary QP\r\n" +
            "MIME-Version: 1.0\r\n" +
            "Content-Type: application/octet-stream\r\n" +
            "Content-Transfer-Encoding: quoted-printable\r\n" +
            "\r\n" +
            "hello=20world=3D1"));

        // 3) Single-part application/octet-stream with base64 CTE (multiline)
        user.deliver(GreenMailUtil.newMimeMessage(
            "From: bar@localhost\r\n" +
            "To: foo@localhost\r\n" +
            "Subject: Binary Base64\r\n" +
            "MIME-Version: 1.0\r\n" +
            "Content-Type: application/octet-stream\r\n" +
            "Content-Transfer-Encoding: base64\r\n" +
            "\r\n" +
            "AAEC\r\n"));

        // 4) Single-part text/plain with trailing spaces and CRLF
        user.deliver(GreenMailUtil.newMimeMessage(
            "From: bar@localhost\r\n" +
            "To: foo@localhost\r\n" +
            "Subject: Trailing Whitespace\r\n" +
            "Content-Type: text/plain; charset=us-ascii\r\n" +
            "\r\n" +
            "trailing spaces   \r\n"));

        store.connect("foo@localhost", "pwd");
        try {
            IMAPFolder folder = (IMAPFolder) store.getFolder("INBOX");
            folder.open(Folder.READ_ONLY);

            // Message 11: 8bit binary must not be Base64-encoded and must preserve trailing 0x00
            Message msg8bit = folder.getMessage(11);
            long uid8bit = folder.getUID(msg8bit);
            assertThat(fetchBodySectionBytes(folder, uid8bit, "BODY.PEEK[1]")).isEqualTo(rawBinaryPayload);
            assertThat(msg8bit.getInputStream().readAllBytes()).isEqualTo(rawBinaryPayload);

            // Message 12: quoted-printable must be returned in its original transfer encoding
            Message msgQp = folder.getMessage(12);
            long uidQp = folder.getUID(msgQp);
            assertThat(fetchBodySection(folder, uidQp, "BODY.PEEK[1]")).isEqualTo("hello=20world=3D1");
            assertThat(new String(msgQp.getInputStream().readAllBytes(), StandardCharsets.US_ASCII))
                .isEqualTo("hello world=1");

            // Message 13: base64 must preserve original transfer-encoded octets and decode cleanly
            Message msgB64 = folder.getMessage(13);
            long uidB64 = folder.getUID(msgB64);
            assertThat(fetchBodySection(folder, uidB64, "BODY.PEEK[1]")).isEqualTo("AAEC\r\n");
            assertThat(msgB64.getInputStream().readAllBytes()).isEqualTo(new byte[]{0, 1, 2});

            // Message 14: text/plain trailing whitespace and CRLF must not be trimmed
            long uidWs = folder.getUID(folder.getMessage(14));
            assertThat(fetchBodySection(folder, uidWs, "BODY.PEEK[TEXT]")).isEqualTo("trailing spaces   \r\n");
            assertThat(fetchBodySection(folder, uidWs, "BODY.PEEK[1]")).isEqualTo("trailing spaces   \r\n");
        } finally {
            store.close();
        }
    }

    @Test
    public void testFetchSinglePartValidatesSectionSpecifiers() throws MessagingException {
        store.connect("foo@localhost", "pwd");
        try {
            IMAPFolder folder = (IMAPFolder) store.getFolder("INBOX");
            folder.open(Folder.READ_ONLY);
            long uid = folder.getUID(folder.getMessage(1));

            // Valid-syntax non-existent parts on a single-part message must return NIL (RFC 3501 §7.4.2)
            for (final String section : new String[]{
                "BODY.PEEK[2]",
                "BODY.PEEK[99]",
                "BODY.PEEK[1.1]",
                "BODY.PEEK[2]<0.10>"
            }) {
                Response[] ret = (Response[]) folder.doCommand(
                    protocol -> protocol.command("UID FETCH " + uid + " (" + section + ")", null));
                assertThat(ret[ret.length - 1].isOK()).as("expected OK for %s", section).isTrue();
                BODY body = ((FetchResponse) ret[0]).getItem(BODY.class);
                assertThat(body).as("expected BODY item for %s", section).isNotNull();
                assertThat(body.getByteArray()).as("expected NIL for %s", section).isNull();
            }

            // Syntactically invalid section specifiers must return BAD without breaking connection framing
            for (final String cmd : new String[]{
                "UID FETCH " + uid + " (BODY.PEEK[FOO) BAR])",
                "UID FETCH " + uid + " (BODY.PEEK[BOGUS])",
                "UID FETCH " + uid + " (BODY.PEEK[1.])",
                "UID FETCH " + uid + " (BODY.PEEK[.1])",
                "UID FETCH " + uid + " (BODY.PEEK[1..2])"
            }) {
                Response[] ret = (Response[]) folder.doCommand(protocol -> protocol.command(cmd, null));
                assertThat(ret[ret.length - 1].isBAD()).as("expected BAD for '%s'", cmd).isTrue();

                // Connection must remain usable after rejected FETCH
                assertThat(fetchBodySection(folder, uid, "BODY.PEEK[1]")).isEqualTo("Test message content0");
            }
        } finally {
            store.close();
        }
    }

    @Test
    public void testFetchParserValidationAndMacros() throws MessagingException {
        store.connect("foo@localhost", "pwd");
        try {
            IMAPFolder folder = (IMAPFolder) store.getFolder("INBOX");
            folder.open(Folder.READ_ONLY);

            // Empty list, missing space between attributes, macros inside parentheses, and unclosed list must return BAD
            for (final String cmd : new String[]{
                "FETCH 1 ()",
                "FETCH 1 (   )",
                "UID FETCH 1 ()",
                "FETCH 1 (BODY.PEEK[]FLAGS)",
                "FETCH 1 (BODY.PEEK[]<0.10>FLAGS)",
                "FETCH 1 (BODY.PEEK[]BODY.PEEK[HEADER])",
                "FETCH 1 (ALL)",
                "FETCH 1 (FAST)",
                "FETCH 1 (FULL)",
                "FETCH 1 (FLAGS ALL)",
                "FETCH 1 (FLAGS",
                "FETCH 1 ("
            }) {
                Response[] ret = (Response[]) folder.doCommand(protocol -> protocol.command(cmd, null));
                assertThat(ret[ret.length - 1].isBAD()).as("expected BAD for '%s'", cmd).isTrue();
            }

            // Unparenthesized macros ALL, FAST, FULL remain valid per RFC 3501 §9
            for (final String macro : new String[]{"ALL", "FAST", "FULL"}) {
                Response[] ret = (Response[]) folder.doCommand(
                    protocol -> protocol.command("FETCH 1 " + macro, null));
                assertThat(ret[ret.length - 1].isOK()).as("expected OK for macro %s", macro).isTrue();
                FetchResponse fetchResponse = (FetchResponse) ret[0];
                assertThat(fetchResponse.getItem(FLAGS.class)).isNotNull();
                assertThat(fetchResponse.getItem(INTERNALDATE.class)).isNotNull();
                assertThat(fetchResponse.getItem(RFC822SIZE.class)).isNotNull();
            }
        } finally {
            store.close();
        }
    }

    @Test
    public void testFetchNonExistentMultipartSectionsReturnNil() throws MessagingException {
        Session smtpSession = greenMail.getSmtp().createSession();

        // Message 11: 2-part multipart
        MimeMultipart mp2 = new MimeMultipart("mixed");
        MimeBodyPart mp2Part1 = new MimeBodyPart();
        mp2Part1.setText("mp2 part 1");
        MimeBodyPart mp2Part2 = new MimeBodyPart();
        mp2Part2.setText("mp2 part 2");
        mp2.addBodyPart(mp2Part1);
        mp2.addBodyPart(mp2Part2);

        MimeMessage msg11 = new MimeMessage(smtpSession);
        msg11.setFrom("bar@localhost");
        msg11.setRecipients(Message.RecipientType.TO, "foo@localhost");
        msg11.setSubject("Two parts");
        msg11.setContent(mp2);
        msg11.saveChanges();
        user.deliver(msg11);

        // Message 12: 3-part multipart
        MimeMultipart mp3 = new MimeMultipart("mixed");
        for (int i = 1; i <= 3; i++) {
            MimeBodyPart part = new MimeBodyPart();
            part.setText("mp3 part " + i);
            mp3.addBodyPart(part);
        }
        MimeMessage msg12 = new MimeMessage(smtpSession);
        msg12.setFrom("bar@localhost");
        msg12.setRecipients(Message.RecipientType.TO, "foo@localhost");
        msg12.setSubject("Three parts");
        msg12.setContent(mp3);
        msg12.saveChanges();
        user.deliver(msg12);

        store.connect("foo@localhost", "pwd");
        try {
            IMAPFolder folder = (IMAPFolder) store.getFolder("INBOX");
            folder.open(Folder.READ_ONLY);
            long uid11 = folder.getUID(folder.getMessage(11));

            // Out-of-range part numbers, nested index into leaf part, and rfc822-only specifiers
            // on non-rfc822 parts must return NIL rather than failing with NO
            for (final String section : new String[]{
                "BODY.PEEK[99]",
                "BODY.PEEK[99.MIME]",
                "BODY.PEEK[1.1]",
                "BODY.PEEK[1.HEADER]",
                "BODY.PEEK[99]<0.10>"
            }) {
                Response[] ret = (Response[]) folder.doCommand(
                    protocol -> protocol.command("UID FETCH " + uid11 + " (" + section + ")", null));
                assertThat(ret[ret.length - 1].isOK()).as("expected OK for %s", section).isTrue();
                BODY body = ((FetchResponse) ret[0]).getItem(BODY.class);
                assertThat(body).as("expected BODY item for %s", section).isNotNull();
                assertThat(body.getByteArray()).as("expected NIL for %s", section).isNull();
            }

            // Multi-message FETCH 11:12 (BODY.PEEK[3]) must not abort on msg 11;
            // msg 11 gets NIL and msg 12 returns part 3.
            Response[] multi = (Response[]) folder.doCommand(
                protocol -> protocol.command("FETCH 11:12 (BODY.PEEK[3])", null));
            assertThat(multi).hasSize(3); // 2 FETCH responses + tagged OK
            assertThat(multi[2].isOK()).isTrue();
            assertThat(((FetchResponse) multi[0]).getItem(BODY.class).getByteArray()).isNull();
            assertThat(new String(
                ((FetchResponse) multi[1]).getItem(BODY.class).getByteArray().getNewBytes(),
                StandardCharsets.US_ASCII))
                .isEqualTo("mp3 part 3");
        } finally {
            store.close();
        }
    }

    private String fetchBodySection(IMAPFolder folder, long uid, String section) throws MessagingException {
        return new String(fetchBodySectionBytes(folder, uid, section), StandardCharsets.US_ASCII);
    }

    private byte[] fetchBodySectionBytes(IMAPFolder folder, long uid, String section) throws MessagingException {
        Response[] ret = (Response[]) folder.doCommand(
            protocol -> protocol.command("UID FETCH " + uid + " (" + section + ")", null));
        assertThat(ret[ret.length - 1].isOK()).as("expected OK for %s", section).isTrue();
        BODY body = ((FetchResponse) ret[0]).getItem(BODY.class);
        assertThat(body).as("expected BODY item for %s", section).isNotNull();
        return body.getByteArray().getNewBytes();
    }

    @Test
    public void testSearchSequenceSet() throws MessagingException {
        store.connect("foo@localhost", "pwd");
        try {
            IMAPFolder folder = (IMAPFolder) store.getFolder("INBOX");
            folder.open(Folder.READ_ONLY);

            Response[] ret = (Response[]) folder.doCommand(protocol -> protocol.command("SEARCH 1", null));
            IMAPResponse response = (IMAPResponse) ret[0];
            assertThat(response.isBAD()).isFalse();
            assertThat(response.getRest()).isEqualTo("1");

            ret = (Response[]) folder.doCommand(protocol -> protocol.command("SEARCH 2:2", null));
            response = (IMAPResponse) ret[0];
            assertThat(response.isBAD()).isFalse();
            assertThat(ret[1].isOK()).isTrue();
            assertThat(response.getRest()).isEqualTo("2");

            ret = (Response[]) folder.doCommand(protocol -> protocol.command("SEARCH 2:4", null));
            response = (IMAPResponse) ret[0];
            assertThat(response.isBAD()).isFalse();
            assertThat(response.getRest()).isEqualTo("2 3 4");
            assertThat(ret[1].isOK()).isTrue();

            ret = (Response[]) folder.doCommand(protocol -> protocol.command("SEARCH 1,2:4,8", null));
            response = (IMAPResponse) ret[0];
            assertThat(response.isBAD()).isFalse();
            assertThat(response.getRest()).isEqualTo("1 2 3 4 8");
            assertThat(ret[1].isOK()).isTrue();

            ret = (Response[]) folder.doCommand(protocol -> protocol.command("SEARCH 1,2:4 3,8", null));
            response = (IMAPResponse) ret[0];
            assertThat(response.isBAD()).isFalse();
            assertThat(response.getRest()).isEqualTo("3");
            assertThat(ret[1].isOK()).isTrue();
        } finally {
            store.close();
        }
    }

    @Test
    public void testSearchSequenceSetWildcard() throws MessagingException {
        store.connect("foo@localhost", "pwd");
        try {
            IMAPFolder folder = (IMAPFolder) store.getFolder("INBOX");
            folder.open(Folder.READ_WRITE);
            final long lastUid = folder.getUID(folder.getMessage(10));

            // Expunge the first two messages, so that MSNs (1 to 8) and UIDs differ
            folder.setFlags(new int[]{1, 2}, new Flags(Flags.Flag.DELETED), true);
            folder.expunge();
            folder.setFlags(new int[]{3}, new Flags(Flags.Flag.SEEN), true);

            SoftAssertions softly = new SoftAssertions();
            for (final String[] cmdAndExpected : new String[][]{
                {"SEARCH 1:*", "1 2 3 4 5 6 7 8"},
                {"SEARCH 1:* UNSEEN", "1 2 4 5 6 7 8"},
                {"SEARCH UNSEEN 2:*", "2 4 5 6 7 8"},
                {"SEARCH (1:* SEEN)", "3"},
                {"SEARCH (1:*)", "1 2 3 4 5 6 7 8"},
                {"SEARCH (*)", "8"},
                {"SEARCH (SEEN 1:*)", "3"},
                {"SEARCH *:*", "8"},
                {"SEARCH *:7", "7 8"},
                {"SEARCH *:20", "8"},
                {"SEARCH *", "8"},
                {"SEARCH 2,*", "2 8"},
                {"SEARCH 20:*", "8"},
                {"SEARCH NOT *", "1 2 3 4 5 6 7"},
                {"SEARCH UID *", "8"},
                {"UID SEARCH *", String.valueOf(lastUid)},
                {"UID SEARCH UID *", String.valueOf(lastUid)},
                {"UID SEARCH UID " + (lastUid + 1) + ":*", String.valueOf(lastUid)},
                {"UID SEARCH UID *:" + (lastUid + 1), String.valueOf(lastUid)},
                {"SORT (DATE) UTF-8 7:*", "7 8"}
            }) {
                Response[] ret = (Response[]) folder.doCommand(protocol -> protocol.command(cmdAndExpected[0], null));
                softly.assertThat(ret).as(cmdAndExpected[0]).hasSize(2);
                softly.assertThat(ret[ret.length - 1].isOK()).as("%s returned %s", cmdAndExpected[0], ret[ret.length - 1]).isTrue();
                softly.assertThat(ret[0].getRest()).as(cmdAndExpected[0]).isEqualTo(cmdAndExpected[1]);
            }

            // Empty mailbox: SEARCH * and UID SEARCH UID * return empty SEARCH + OK
            folder.setFlags(new int[]{1, 2, 3, 4, 5, 6, 7, 8}, new Flags(Flags.Flag.DELETED), true);
            folder.expunge();
            for (String emptyCmd : new String[]{"SEARCH *", "UID SEARCH UID *"}) {
                Response[] ret = (Response[]) folder.doCommand(protocol -> protocol.command(emptyCmd, null));
                softly.assertThat(ret).as(emptyCmd).hasSize(2);
                softly.assertThat(ret[ret.length - 1].isOK()).as(emptyCmd).isTrue();
                softly.assertThat(ret[0].getRest()).as(emptyCmd).isEmpty();
            }
            softly.assertAll();
        } finally {
            store.close();
        }
    }

    @Test
    public void testMalformedSearchReturnsBadWithoutClosingConnection() throws MessagingException {
        store.connect("foo@localhost", "pwd");
        try {
            IMAPFolder folder = (IMAPFolder) store.getFolder("INBOX");
            folder.open(Folder.READ_ONLY);

            for (final String cmd : new String[]{
                "SEARCH %",
                "SEARCH 1:",
                "SEARCH 1:*x",
                "SEARCH KEYWORD *",
                "SEARCH KEYWORD foo*",
                "SEARCH UNKEYWORD foo*",
                "SEARCH )",
                "SEARCH (",
                "SEARCH OR",
                "SEARCH OR ANSWERED",
                "SEARCH NOT"
            }) {
                Response[] ret = (Response[]) folder.doCommand(protocol -> protocol.command(cmd, null));
                IMAPResponse last = (IMAPResponse) ret[ret.length - 1];
                assertThat(last.isBAD()).as("expected BAD for '%s'", cmd).isTrue();

                // The connection must still be usable after a rejected search.
                Response[] ok = (Response[]) folder.doCommand(protocol -> protocol.command("SEARCH 1", null));
                assertThat(ok[0].isBAD()).isFalse();
                assertThat(ok[0].getRest()).isEqualTo("1");
                assertThat(ok[ok.length - 1].isOK()).isTrue();
            }
        } finally {
            store.close();
        }
    }

    @Test
    public void testMalformedSortReturnsBadWithoutClosingConnection() throws MessagingException {
        store.connect("foo@localhost", "pwd");
        try {
            IMAPFolder folder = (IMAPFolder) store.getFolder("INBOX");
            folder.open(Folder.READ_ONLY);

            for (final String cmd : new String[]{
                "SORT (BOGUS) UTF-8 ALL",
                "SORT () UTF-8 ALL",
                "SORT (DATE) UTF-8 BOGUS",
                "SORT (DATE) UTF-8 OR"
            }) {
                Response[] ret = (Response[]) folder.doCommand(protocol -> protocol.command(cmd, null));
                IMAPResponse last = (IMAPResponse) ret[ret.length - 1];
                assertThat(last.isBAD()).as("expected BAD for '%s'", cmd).isTrue();

                // The connection must still be usable after a rejected sort.
                Response[] ok = (Response[]) folder.doCommand(protocol -> protocol.command("SORT (DATE) UTF-8 ALL", null));
                assertThat(ok[0].isBAD()).as("valid SORT after '%s'", cmd).isFalse();
                assertThat(ok[ok.length - 1].isOK()).isTrue();
            }
        } finally {
            store.close();
        }
    }

    @Test
    public void testUidSearchSequenceSet() throws MessagingException {
        store.connect("foo@localhost", "pwd");
        try {
            IMAPFolder folder = (IMAPFolder) store.getFolder("INBOX");
            folder.open(Folder.READ_ONLY);

            final Message[] messages = folder.getMessages();
            Map<Integer, Long> uids = new HashMap<>();
            for (Message msg : messages) {
                uids.put(msg.getMessageNumber(), folder.getUID(msg));
            }

            Response[] ret = (Response[]) folder.doCommand(protocol -> protocol.command("UID SEARCH UID 3:*", null));
            IMAPResponse response = (IMAPResponse) ret[0];
            assertThat(response.isBAD()).isFalse();
            assertThat(response.getRest()).isEqualTo(msnListToUidString(uids, 3, 4, 5, 6, 7, 8, 9, 10));

            ret = (Response[]) folder.doCommand(protocol -> protocol.command("UID SEARCH 1", null));
            response = (IMAPResponse) ret[0];
            assertThat(response.isBAD()).isFalse();
            assertThat(response.getRest()).isEqualTo(uids.get(1).toString());

            ret = (Response[]) folder.doCommand(protocol -> protocol.command("UID SEARCH 2:2", null));
            response = (IMAPResponse) ret[0];
            assertThat(response.isBAD()).isFalse();
            assertThat(ret[1].isOK()).isTrue();
            assertThat(response.getRest()).isEqualTo(uids.get(2).toString());

            ret = (Response[]) folder.doCommand(protocol -> protocol.command("UID SEARCH 2:4", null));
            response = (IMAPResponse) ret[0];
            assertThat(response.isBAD()).isFalse();
            assertThat(response.getRest()).isEqualTo(msnListToUidString(uids, 2, 3, 4));
            assertThat(ret[1].isOK()).isTrue();

            ret = (Response[]) folder.doCommand(protocol -> protocol.command("UID SEARCH 1,2:4,8", null));
            response = (IMAPResponse) ret[0];
            assertThat(response.isBAD()).isFalse();
            assertThat(response.getRest()).isEqualTo(msnListToUidString(uids, 1, 2, 3, 4, 8));
            assertThat(ret[1].isOK()).isTrue();
        } finally {
            store.close();
        }
    }

    @Test
    public void testSearchNotFlags() throws MessagingException {
        store.connect("foo@localhost", "pwd");
        try {
            IMAPFolder folder = (IMAPFolder) store.getFolder("INBOX");
            folder.open(Folder.READ_WRITE);
            folder.setFlags(new int[]{2, 3}, new Flags(Flags.Flag.ANSWERED), true);
            Response[] ret = (Response[]) folder.doCommand(protocol -> protocol.command(
                "SEARCH NOT (ANSWERED) NOT (DELETED) NOT (SEEN) NOT (FLAGGED) ALL", null));
            IMAPResponse response = (IMAPResponse) ret[0];
            assertThat(response.isBAD()).isFalse();
            assertThat(response.getRest()).isEqualTo("1 4 5 6 7 8 9 10" /* 2 and 3 set to answered */);
        } finally {
            store.close();
        }
    }

    @Test
    public void testSearchAndSortKeysAreCaseInsensitive() throws MessagingException {
        store.connect("foo@localhost", "pwd");
        try {
            IMAPFolder folder = (IMAPFolder) store.getFolder("INBOX");
            folder.open(Folder.READ_WRITE);
            folder.setFlags(new int[]{2, 3}, new Flags(Flags.Flag.ANSWERED), true);
            long uid2 = folder.getUID(folder.getMessage(2));
            long uid3 = folder.getUID(folder.getMessage(3));

            SoftAssertions softly = new SoftAssertions();
            for (final String[] cmdAndExpected : new String[][]{
                {"SEARCH ANSWERED", "2 3"},
                {"SEARCH answered", "2 3"},
                {"SEARCH Not Answered", "1 4 5 6 7 8 9 10"},
                {"SEARCH or answered 5", "2 3 5"},
                {"SEARCH subject \"search 4\"", "5"},
                {"SEARCH charset utf-8 answered", "2 3"},
                {"SORT (DATE) UTF-8 answered", "2 3"},
                {"SORT (date) UTF-8 ANSWERED", "2 3"},
                {"SORT (reverse subject) utf-8 answered", "3 2"},
                {"uid search answered", uid2 + " " + uid3},
                {"uid search uid " + uid2 + ":" + uid3, uid2 + " " + uid3},
                {"uid sort (reverse subject) utf-8 answered", uid3 + " " + uid2}
            }) {
                Response[] ret = (Response[]) folder.doCommand(protocol -> protocol.command(cmdAndExpected[0], null));
                softly.assertThat(ret).as(cmdAndExpected[0]).hasSize(2);
                softly.assertThat(ret[ret.length - 1].isOK()).as("%s returned %s", cmdAndExpected[0], ret[ret.length - 1]).isTrue();
                softly.assertThat(ret[0].getRest()).as(cmdAndExpected[0]).isEqualTo(cmdAndExpected[1]);
            }
            softly.assertAll();
        } finally {
            store.close();
        }
    }


    @Test
    public void testGetMessageByUnknownUidInEmptyINBOX() throws MessagingException, FolderException {
        greenMail.getManagers()
            .getImapHostManager()
            .getInbox(user)
            .deleteAllMessages();
        store.connect("foo@localhost", "pwd");
        try {
            IMAPFolder folder = (IMAPFolder) store.getFolder("INBOX");
            folder.open(Folder.READ_ONLY);
            Message message = folder.getMessageByUID(666);
            assertThat(message).isNull();
        } finally {
            store.close();
        }
    }

    @Test
    public void testUidSearchText() throws MessagingException {
        store.connect("foo@localhost", "pwd");
        try {
            IMAPFolder folder = (IMAPFolder) store.getFolder("INBOX");
            folder.open(Folder.READ_ONLY);

            final Message[] messages = folder.getMessages();
            Map<Integer, String> uids = new HashMap<>();
            for (Message msg : messages) {
                uids.put(msg.getMessageNumber(), Long.toString(folder.getUID(msg)));
            }

            // messages[2] contains content with search text, match must be case-insensitive
            final String searchText1 = "conTEnt2";
            Response[] ret = (Response[]) folder.doCommand(
                protocol -> protocol.command("UID SEARCH TEXT " + searchText1, null));
            IMAPResponse response = (IMAPResponse) ret[0];
            assertThat(response.isBAD()).isFalse();
            assertThat(response.getRest()).isEqualTo(uids.get(messages[2].getMessageNumber()));

            // messages[2] contains search text in CC, with different upper case
            final String searchText2 = "foo@localHOST";
            ret = (Response[]) folder.doCommand(
                protocol -> protocol.command("UID SEARCH TEXT " + searchText2, null));
            response = (IMAPResponse) ret[0];
            assertThat(response.isBAD()).isFalse();
            // Match all
            assertThat(response.getRest().split(" ")).isEqualTo(uids.values().toArray());
        } finally {
            store.close();
        }
    }

    @Test
    public void testRenameFolder() throws MessagingException {
        store.connect("foo@localhost", "pwd");
        try {
            IMAPFolder folder = (IMAPFolder) store.getFolder("INBOX");
            folder.open(Folder.READ_WRITE);
            Response[] ret = (Response[]) folder.doCommand(protocol -> protocol.command("CREATE foo", null));

            IMAPResponse response = (IMAPResponse) ret[0];
            assertThat(response.isBAD()).isFalse();

            ret = (Response[]) folder.doCommand(protocol -> protocol.command("RENAME foo bar", null));

            Response response2 = ret[0];
            assertThat(response2.isOK()).isTrue();

            final Folder bar = store.getFolder("bar");
            bar.open(Folder.READ_ONLY);
            assertThat(bar.exists()).isTrue();
        } finally {
            store.close();
        }
    }

    @Test
    public void testDeleteInbox() throws MessagingException {
        store.connect("foo@localhost", "pwd");
        try {
            IMAPFolder folder = (IMAPFolder) store.getFolder("INBOX");
            folder.open(Folder.READ_WRITE);

            Response[] ret = (Response[]) folder.doCommand(protocol -> protocol.command("DELETE INBOX", null));

            IMAPResponse response = (IMAPResponse) ret[0];
            assertThat(response.isNO()).isTrue();

            final Folder inbox = store.getFolder("INBOX");
            inbox.open(Folder.READ_ONLY);
            assertThat(inbox.exists()).isTrue();

        } finally {
            store.close();
        }
    }

    @Test
    public void testDeleteInboxByAliasedName() throws MessagingException {
        store.connect("foo@localhost", "pwd");
        try {
            IMAPFolder folder = (IMAPFolder) store.getFolder("INBOX");
            folder.open(Folder.READ_ONLY);

            // Each of these resolves to the very same INBOX folder.
            for (final String cmd : new String[]{
                "DELETE \"INBOX.\"",
                "DELETE \".INBOX\"",
                "DELETE \"INBOX..\"",
                "DELETE \"" + ImapConstants.USER_NAMESPACE + ImapConstants.HIERARCHY_DELIMITER
                    + user.getQualifiedMailboxName() + ImapConstants.HIERARCHY_DELIMITER
                    + ImapConstants.INBOX_NAME + "\""
            }) {
                Response[] ret = (Response[]) folder.doCommand(protocol -> protocol.command(cmd, null));
                assertThat(ret[ret.length - 1].isNO()).as(cmd).isTrue();
            }

            final Folder inbox = store.getFolder("INBOX");
            inbox.open(Folder.READ_ONLY);
            assertThat(inbox.exists()).isTrue();
            assertThat(inbox.getMessageCount()).isEqualTo(10);
        } finally {
            store.close();
        }
    }

    @Test
    public void testAbsoluteMailboxNameOfOtherUserIsNotAccessible() throws MessagingException, FolderException {
        final GreenMailUser other = greenMail.setUser("other@localhost", "pwd2");
        GreenMailUtil.sendTextEmail("other@localhost", "bar@localhost", "Test other", "Test other content",
            greenMail.getSmtp().getServerSetup());
        greenMail.waitForIncomingEmail(11);

        final String namespace = ImapConstants.USER_NAMESPACE + ImapConstants.HIERARCHY_DELIMITER;
        final String fooNamespace = namespace + user.getQualifiedMailboxName();
        final String otherInbox = namespace + other.getQualifiedMailboxName()
            + ImapConstants.HIERARCHY_DELIMITER + ImapConstants.INBOX_NAME;

        store.connect("other@localhost", "pwd2");
        try {
            IMAPFolder folder = (IMAPFolder) store.getFolder("INBOX");
            folder.open(Folder.READ_ONLY);

            // Listing must not reveal the mailboxes of foo@localhost
            for (final String cmd : new String[]{
                "LIST \"\" \"" + namespace + "*\"",
                "LIST \"\" \"" + namespace + "%\"",
                "LIST \"\" \"" + fooNamespace + ".*\"",
                "LIST \"" + fooNamespace + "\" \"*\"",
                "LSUB \"\" \"" + fooNamespace + ".*\""
            }) {
                Response[] ret = (Response[]) folder.doCommand(protocol -> protocol.command(cmd, null));
                assertThat(ret).as(cmd).hasSize(1);
                assertThat(ret[0].isOK()).as(cmd).isTrue();
            }

            // Each of these addresses a mailbox of foo@localhost. SELECT deselects, so it comes last.
            for (final String cmd : new String[]{
                "STATUS \"" + fooNamespace + ".INBOX\" (MESSAGES)",
                "STATUS \"" + fooNamespace.toUpperCase() + ".inbox\" (MESSAGES)",
                "STATUS \"" + namespace + "." + user.getQualifiedMailboxName() + "..INBOX\" (MESSAGES)",
                "CREATE \"" + fooNamespace + ".planted\"",
                "SUBSCRIBE \"" + fooNamespace + ".INBOX\"",
                "UNSUBSCRIBE \"" + fooNamespace + ".INBOX\"",
                "COPY 1 \"" + fooNamespace + ".INBOX\"",
                "EXAMINE \"" + fooNamespace + ".INBOX\"",
                "SELECT \"" + fooNamespace + ".INBOX\""
            }) {
                Response[] ret = (Response[]) folder.doCommand(protocol -> protocol.command(cmd, null));
                assertThat(ret[ret.length - 1].isNO()).as(cmd).isTrue();
            }

            // The own namespace stays accessible by absolute name
            Response[] ret = (Response[]) folder.doCommand(protocol ->
                protocol.command("STATUS \"" + otherInbox + "\" (MESSAGES)", null));
            assertThat(ret[ret.length - 1].isOK()).isTrue();
            assertThat(ret[0].toString()).contains("MESSAGES 1");
        } finally {
            store.close();
        }

        final ImapHostManager imapHostManager = greenMail.getManagers().getImapHostManager();
        assertThat(imapHostManager.getInbox(user).getMessageCount()).isEqualTo(10);
        assertThat(imapHostManager.listMailboxes(user, "*")).hasSize(1);
    }

    @Test
    public void testRenameToExistedFolder() throws MessagingException {
        store.connect("foo@localhost", "pwd");
        try {
            IMAPFolder folder = (IMAPFolder) store.getFolder("INBOX");
            folder.open(Folder.READ_WRITE);
            Response[] ret = (Response[]) folder.doCommand(protocol -> protocol.command("CREATE foo", null));

            IMAPResponse response = (IMAPResponse) ret[0];
            assertThat(response.isBAD()).isFalse();

            ret = (Response[]) folder.doCommand(protocol -> protocol.command("CREATE bar", null));

            response = (IMAPResponse) ret[0];
            assertThat(response.isBAD()).isFalse();

            ret = (Response[]) folder.doCommand(protocol -> protocol.command("RENAME foo bar", null));

            Response response2 = ret[0];
            assertThat(response2.isNO()).isTrue();
        } finally {
            store.close();
        }
    }

    @Test
    public void testRenameToUnusableParentKeepsMailbox() throws MessagingException {
        store.connect("foo@localhost", "pwd");
        try {
            IMAPFolder folder = (IMAPFolder) store.getFolder("INBOX");
            folder.open(Folder.READ_WRITE);

            Response[] ret = (Response[]) folder.doCommand(protocol -> protocol.command("CREATE foo", null));
            assertThat(ret[ret.length - 1].isOK()).isTrue();

            ret = (Response[]) folder.doCommand(protocol -> protocol.command("COPY 1 foo", null));
            assertThat(ret[ret.length - 1].isOK()).isTrue();

            // The new parent does not exist, and a mailbox can not become a child of itself.
            for (final String cmd : new String[]{"RENAME foo missing.bar", "RENAME foo foo.bar"}) {
                Response[] renameRet = (Response[]) folder.doCommand(protocol -> protocol.command(cmd, null));
                assertThat(renameRet[renameRet.length - 1].isNO()).isTrue();
            }

            folder.close(false);

            // The rejected renames must not have dropped foo or the message it holds.
            Folder foo = store.getFolder("foo");
            assertThat(foo.exists()).isTrue();
            foo.open(Folder.READ_ONLY);
            assertThat(foo.getMessageCount()).isEqualTo(1);
            foo.close(false);
        } finally {
            store.close();
        }
    }

    @Test
    public void testUidSearchTextWithCharset() throws MessagingException, IOException {
        greenMail.setUser("foo2@localhost", "pwd");
        store.connect("foo2@localhost", "pwd");
        try {
            IMAPFolder folder = (IMAPFolder) store.getFolder("INBOX");
            folder.open(Folder.READ_ONLY);

            final MimeMessage email = GreenMailUtil.createTextEmail("foo2@localhost", "foo@localhost",
                "some subject", "some content",
                greenMail.getSmtp().getServerSetup());

            String[][] s = {
                {"US-ASCII", "ABC", "1"},
                {"ISO-8859-15", "\u00c4\u00e4\u20AC", "2"},
                {"UTF-8", "\u00c4\u00e4\u03A0", "3"}
            };

            for (String[] charsetAndQuery : s) {
                final String charset = charsetAndQuery[0];
                final String search = charsetAndQuery[1];

                email.setSubject("subject " + search, charset);
                GreenMailUtil.sendMimeMessage(email);

                // messages[2] contains content with search text, match must be case-insensitive
                final byte[] searchBytes = search.getBytes(charset);
                final Argument arg = new Argument();
                arg.writeBytes(searchBytes);
                // Try with and without quotes
                searchAndValidateWithCharset(folder, charsetAndQuery[2], charset, arg);
                searchAndValidateWithCharset(folder, charsetAndQuery[2], '"' + charset + '"', arg);
            }
        } finally {
            store.close();
        }
    }

    private void searchAndValidateWithCharset(IMAPFolder folder, String expected, String charset,
                                              Argument arg) throws MessagingException {
        Response[] ret = (Response[]) folder.doCommand
            (protocol -> protocol.command("UID SEARCH CHARSET " + charset + " TEXT", arg));
        IMAPResponse response = (IMAPResponse) ret[0];
        assertThat(response.isBAD()).isFalse();
        String number = response.getRest();
        assertThat(number).as("Failed for charset " + charset).isEqualTo(expected);
    }

    @Test
    public void testUidSearchAllWithEmptyResult() throws MessagingException {
        greenMail.setUser("foo2@localhost", "pwd");
        store.connect("foo2@localhost", "pwd");
        try {
            IMAPFolder folder = (IMAPFolder) store.getFolder("INBOX");
            folder.open(Folder.READ_ONLY);

            final IMAPFolder.ProtocolCommand uid_search_all = protocol -> protocol.command("UID SEARCH ALL", null);

            // Search empty
            Response[] ret = (Response[]) folder.doCommand(uid_search_all);
            IMAPResponse response = (IMAPResponse) ret[0];
            assertThat(response.isBAD()).isFalse();
            assertThat(response).hasToString("* SEARCH");
        } finally {
            store.close();
        }
    }

    @Test
    public void testSelectMailFolder() throws MessagingException {
        greenMail.setUser("foo2@localhost", "pwd");
        store.connect("foo2@localhost", "pwd");
        try {
            IMAPFolder folder = (IMAPFolder) store.getFolder("INBOX");
            folder.open(Folder.READ_WRITE);

            final IMAPFolder.ProtocolCommand selectInbox = protocol -> protocol.command("SELECT INBOX", null);
            Response[] ret = (Response[]) folder.doCommand(selectInbox);
            IMAPResponse response = (IMAPResponse) ret[0];
            assertThat(response.isBAD()).isFalse();
            assertThat(response).hasToString("* FLAGS (\\Answered \\Deleted \\Draft \\Flagged \\Seen)");
            assertThat(ret).satisfiesOnlyOnce(r -> assertThat(r).
                hasToString("* OK [PERMANENTFLAGS (\\Answered \\Deleted \\Draft \\Flagged \\Seen \\*)] Flags permitted.")
            );

            // RFC 3501 §§6.3.2, 7.1: EXAMINE selects read-only, so PERMANENTFLAGS must be empty.
            final IMAPFolder.ProtocolCommand examineInbox = protocol -> protocol.command("EXAMINE INBOX", null);
            Response[] examineRet = (Response[]) folder.doCommand(examineInbox);
            IMAPResponse examineResponse = (IMAPResponse) examineRet[0];
            assertThat(examineResponse.isBAD()).isFalse();
            assertThat(examineResponse).hasToString("* FLAGS (\\Answered \\Deleted \\Draft \\Flagged \\Seen)");
            assertThat(examineRet).satisfiesOnlyOnce(r -> assertThat(r).
                hasToString("* OK [PERMANENTFLAGS ()] No permanent flags permitted.")
            );
        } finally {
            store.close();
        }
    }

    @Test
    public void testStorePermanentFlags() throws MessagingException {
        GreenMailUser user = greenMail.setUser("testStorePermanentFlags@localhost", "pwd");
        GreenMailUtil.sendTextEmail(user.getEmail(), user.getEmail(), "testStorePermanentFlags", "content",
            greenMail.getSmtp().getServerSetup());
        store.connect("testStorePermanentFlags@localhost", "pwd");
        try {
            IMAPFolder folder = (IMAPFolder) store.getFolder("INBOX");
            folder.open(Folder.READ_WRITE);
            Flags permanentFlags = folder.getPermanentFlags();
            assertThat(permanentFlags.contains("MyKeyword")).isFalse();

            IMAPFolder.ProtocolCommand set = protocol -> protocol.command("STORE 1 +FLAGS (MyKeyword)", null);
            Response[] setRet = (Response[]) folder.doCommand(set);
            assertThat(setRet[1].isOK()).isTrue();

            folder.close(true);
            folder.open(Folder.READ_WRITE);

            permanentFlags = folder.getPermanentFlags();
            assertThat(permanentFlags.contains("MyKeyword")).isTrue();
        } finally {
            store.close();
        }
    }

    @Test
    public void testAppendPermanentFlags() throws MessagingException {
        GreenMailUser user = greenMail.setUser("testAppendPermanentFlags@localhost", "pwd");
        store.connect("testAppendPermanentFlags@localhost", "pwd");
        try {
            IMAPFolder folder = (IMAPFolder) store.getFolder("INBOX");
            folder.open(Folder.READ_WRITE);
            Flags permanentFlags = folder.getPermanentFlags();
            assertThat(permanentFlags.contains("MyKeyword")).isFalse();

            MimeMessage message = new MimeMessage((Session) null);
            message.setSubject("testAppendPermanentFlags");
            message.setText("content");
            message.setFlags(new Flags("MyKeyword"), true);

            folder.appendMessages(new Message[]{message});
            folder.close(true);
            folder.open(Folder.READ_WRITE);

            permanentFlags = folder.getPermanentFlags();
            assertThat(permanentFlags.contains("MyKeyword")).isTrue();
        } finally {
            store.close();
        }
    }

    @Test
    public void testRemoveUserFlag() throws MessagingException {
        GreenMailUser user = greenMail.setUser("testRemoveUserFlag@localhost", "pwd");
        GreenMailUtil.sendTextEmail(user.getEmail(), user.getEmail(), "testRemoveUserFlag", "content",
            greenMail.getSmtp().getServerSetup());
        store.connect("testRemoveUserFlag@localhost", "pwd");
        try {
            IMAPFolder folder = (IMAPFolder) store.getFolder("INBOX");
            folder.open(Folder.READ_WRITE);

            // 1. Add user flag
            folder.setFlags(new int[]{1}, new Flags("MyKeyword"), true);
            assertThat(folder.getMessage(1).getFlags().contains("MyKeyword")).isTrue();
            // Requires re-open to refresh folder permanent flags
            folder.close();
            folder.open(Folder.READ_WRITE);
            assertThat(folder.getPermanentFlags().contains("MyKeyword")).isTrue();

            // 2. Remove user flag from the message
            folder.setFlags(new int[]{1}, new Flags("MyKeyword"), false);
            assertThat(folder.getMessage(1).getFlags().contains("MyKeyword")).isFalse();
            // Requires re-open to refresh folder permanent flags
            folder.close();
            folder.open(Folder.READ_WRITE);

            // The folder's permanentFlags should still contain "MyKeyword" even after removal
            assertThat(folder.getPermanentFlags().contains("MyKeyword")).isTrue();
        } finally {
            store.close();
        }
    }

    @Test
    public void testStoreReplaceFlagsClearsUserKeyword() throws MessagingException {
        GreenMailUser user = greenMail.setUser("testStoreReplaceFlags@localhost", "pwd");
        GreenMailUtil.sendTextEmail(user.getEmail(), user.getEmail(), "testStoreReplaceFlags", "content",
            greenMail.getSmtp().getServerSetup());
        store.connect("testStoreReplaceFlags@localhost", "pwd");
        try {
            IMAPFolder folder = (IMAPFolder) store.getFolder("INBOX");
            folder.open(Folder.READ_WRITE);

            // Set a user keyword on the message
            folder.setFlags(new int[]{1}, new Flags("MyKeyword"), true);
            assertThat(folder.getMessage(1).getFlags().contains("MyKeyword")).isTrue();

            // Replace form of STORE (no +/-): the resulting flag set must be exactly the argument
            IMAPFolder.ProtocolCommand replace = protocol -> protocol.command("STORE 1 FLAGS (\\Seen)", null);
            Response[] ret = (Response[]) folder.doCommand(replace);
            assertThat(ret[ret.length - 1].isOK()).isTrue();

            folder.close();
            folder.open(Folder.READ_ONLY);

            Flags flags = folder.getMessage(1).getFlags();
            assertThat(flags.contains(Flags.Flag.SEEN)).isTrue();
            assertThat(flags.contains("MyKeyword")).isFalse();
        } finally {
            store.close();
        }
    }

    @Test
    public void testRecentFlagRejectedInStoreAndAppend() throws MessagingException {
        store.connect("foo@localhost", "pwd");
        try {
            IMAPFolder folder = (IMAPFolder) store.getFolder("INBOX");
            folder.open(Folder.READ_WRITE);
            long uid1 = folder.getUID(folder.getMessage(1));

            for (final String cmd : new String[]{
                "STORE 1 +FLAGS (\\Recent)",
                "STORE 1 -FLAGS (\\Recent)",
                "STORE 1 FLAGS (\\Seen \\recent)",
                "UID STORE " + uid1 + " +FLAGS (\\Recent)",
                "APPEND INBOX (\\Recent) {5}"
            }) {
                Response[] ret = (Response[]) folder.doCommand(protocol -> protocol.command(cmd, null));
                assertThat(ret[ret.length - 1].isBAD()).as(cmd).isTrue();
            }

            // Connection stays usable and message 1 flags are unchanged
            Response[] fetchRet = (Response[]) folder.doCommand(protocol -> protocol.command("FETCH 1 (FLAGS)", null));
            assertThat(fetchRet[fetchRet.length - 1].isOK()).isTrue();
            assertThat(folder.getMessage(1).getFlags().contains(Flags.Flag.RECENT)).isFalse();
        } finally {
            store.close();
        }
    }

    @Test
    public void testStoreReplaceFlagsPreservesRecentFlag() throws Exception {
        GreenMailUser recentUser = greenMail.setUser("testRecentPreserve@localhost", "pwd");
        store.connect("testRecentPreserve@localhost", "pwd");
        try {
            IMAPFolder folder = (IMAPFolder) store.getFolder("INBOX");
            folder.open(Folder.READ_WRITE);

            // Deliver a message while INBOX is selected so \Recent is set and not yet reset
            GreenMailUtil.sendTextEmail(recentUser.getEmail(), recentUser.getEmail(), "recent test", "body",
                greenMail.getSmtp().getServerSetup());
            greenMail.waitForIncomingEmail(1);

            MailFolder mailFolder = greenMail.getManagers().getImapHostManager().getInbox(recentUser);
            assertThat(mailFolder.getMessages()).hasSize(1);
            assertThat(mailFolder.getMessages().get(0).isSet(Flags.Flag.RECENT)).isTrue();

            // Replace flags via STORE FLAGS (\Seen); \Recent must not be cleared before unsolicited RECENT reporting
            Response[] ret = (Response[]) folder.doCommand(protocol -> protocol.command("STORE 1 FLAGS (\\Seen)", null));
            assertThat(ret[ret.length - 1].isOK()).isTrue();
            assertThat(ret)
                .extracting(r -> r.toString().trim())
                .contains("* 1 RECENT");
        } finally {
            store.close();
        }
    }

    @Test
    public void testQuta() throws MessagingException {
        // JavaMail only uses GETQUOTAROOT, not GETQUOTA
        greenMail.setUser("foo2@localhost", "pwd");
        store.connect("foo2@localhost", "pwd");
        try {
            IMAPFolder folder = (IMAPFolder) store.getFolder("INBOX");
            folder.open(Folder.READ_ONLY);

            // 1. Test handling unknown quota root
            IMAPFolder.ProtocolCommand cmd1 = protocol -> protocol.command("GETQUOTA \"unknown\"", null);
            Response[] ret1 = (Response[]) folder.doCommand(cmd1);
            IMAPResponse response1 = (IMAPResponse) ret1[0];
            assertThat(response1.isNO()).isTrue(); // No quota
            assertThat(response1.toString()).contains("NO GETQUOTA failed. No such quota root: unknown");

            // 2. Test set quota (RFC 2087 §4.1 emits untagged QUOTA before tagged OK)
            String quotaRoot = "#user/alice";
            IMAPFolder.ProtocolCommand cmd2 = protocol -> protocol.command("SETQUOTA \"#user/alice\" (STORAGE 510)", null);
            Response[] ret2 = (Response[]) folder.doCommand(cmd2);
            assertThat(ret2).hasSize(2);
            assertThat((IMAPResponse) ret2[0]).hasToString("* QUOTA \"#user/alice\" (STORAGE 0 510)");
            IMAPResponse response2 = (IMAPResponse) ret2[1];
            assertThat(response2.isOK()).isTrue();
            assertThat(response2.toString()).contains("OK SETQUOTA completed.");

            // 3. Test get newly-set quota
            IMAPFolder.ProtocolCommand cmd3 = protocol -> protocol.command("GETQUOTA \""+quotaRoot+"\"", null);
            Response[] ret3 = (Response[]) folder.doCommand(cmd3);
            IMAPResponse response3_0 = (IMAPResponse) ret3[0];
            assertThat(response3_0.isUnTagged()).isTrue();
            assertThat(response3_0).hasToString("* QUOTA \"#user/alice\" (STORAGE 0 510)");
            IMAPResponse response3_1 = (IMAPResponse) ret3[1];
            assertThat(response3_1.isOK()).isTrue();
            assertThat(response3_1.toString()).contains("OK GETQUOTA completed.");
        } finally {
            store.close();
        }
    }

    @Test
    public void testGetQuotaDoesNotFallBackToDefaultRoot() throws MessagingException {
        greenMail.setUser("foo3@localhost", "pwd");
        store.connect("foo3@localhost", "pwd");
        try {
            IMAPFolder folder = (IMAPFolder) store.getFolder("INBOX");
            folder.open(Folder.READ_ONLY);

            // Set a quota on the default (empty) root (RFC 2087 §4.1 emits untagged QUOTA before tagged OK).
            IMAPFolder.ProtocolCommand set = protocol -> protocol.command("SETQUOTA \"\" (STORAGE 111)", null);
            Response[] setRet = (Response[]) folder.doCommand(set);
            assertThat(setRet).hasSize(2);
            assertThat((IMAPResponse) setRet[0]).hasToString("* QUOTA \"\" (STORAGE 0 111)");
            assertThat(setRet[1].isOK()).isTrue();

            // GETQUOTA on an unknown root must be rejected, not answered with the default root's quota.
            IMAPFolder.ProtocolCommand unknown = protocol -> protocol.command("GETQUOTA \"whatever\"", null);
            Response[] unknownRet = (Response[]) folder.doCommand(unknown);
            IMAPResponse unknownResponse = (IMAPResponse) unknownRet[0];
            assertThat(unknownResponse.isNO()).isTrue();
            assertThat(unknownResponse.toString()).contains("No such quota root: whatever");

            // GETQUOTA on the default root itself still returns it.
            IMAPFolder.ProtocolCommand defaultRoot = protocol -> protocol.command("GETQUOTA \"\"", null);
            Response[] defaultRet = (Response[]) folder.doCommand(defaultRoot);
            assertThat((IMAPResponse) defaultRet[0]).hasToString("* QUOTA \"\" (STORAGE 0 111)");
            assertThat(defaultRet[1].isOK()).isTrue();

            // GETQUOTAROOT still reports the default root as applying to the mailbox.
            IMAPFolder.ProtocolCommand quotaRoot = protocol -> protocol.command("GETQUOTAROOT INBOX", null);
            Response[] quotaRootRet = (Response[]) folder.doCommand(quotaRoot);
            assertThat(quotaRootRet[0].toString()).contains("QUOTAROOT \"INBOX\" \"\"");
            assertThat((IMAPResponse) quotaRootRet[1]).hasToString("* QUOTA \"\" (STORAGE 0 111)");
        } finally {
            store.close();
        }
    }

    @Test
    public void testReadOnlyMailboxRejectsMutations() throws MessagingException {
        store.connect("foo@localhost", "pwd");
        try {
            IMAPFolder folder = (IMAPFolder) store.getFolder("INBOX");

            // Mark a message deleted while read-write, then close without expunging.
            folder.open(Folder.READ_WRITE);
            folder.setFlags(new Message[]{folder.getMessage(1)}, new Flags(Flags.Flag.DELETED), true);
            folder.close(false);

            // EXAMINE selects the mailbox read only.
            folder.open(Folder.READ_ONLY);

            Response[] storeRet = (Response[]) folder.doCommand(
                protocol -> protocol.command("STORE 2 +FLAGS (\\Flagged)", null));
            assertThat(storeRet[storeRet.length - 1].isNO()).isTrue();

            Response[] moveRet = (Response[]) folder.doCommand(
                protocol -> protocol.command("MOVE 3 INBOX", null));
            assertThat(moveRet[moveRet.length - 1].isNO()).isTrue();

            Response[] expungeRet = (Response[]) folder.doCommand(
                protocol -> protocol.command("EXPUNGE", null));
            assertThat(expungeRet[expungeRet.length - 1].isNO()).isTrue();

            folder.close(false);

            // Reopen read-write and confirm none of the rejected commands changed state.
            folder.open(Folder.READ_WRITE);
            assertThat(folder.getMessageCount()).isEqualTo(10);
            assertThat(folder.getMessage(2).isSet(Flags.Flag.FLAGGED)).isFalse();
            folder.close(false);
        } finally {
            store.close();
        }
    }

    @Test
    public void testReadOnlyFetchDoesNotSetSeen() throws MessagingException {
        store.connect("foo@localhost", "pwd");
        try {
            IMAPFolder folder = (IMAPFolder) store.getFolder("INBOX");

            // EXAMINE selects the mailbox read only.
            folder.open(Folder.READ_ONLY);

            // A non-peek BODY[] fetch normally sets \Seen implicitly. On a read-only
            // mailbox no permanent state may change, so the flag must stay unset.
            Response[] fetchRet = (Response[]) folder.doCommand(
                protocol -> protocol.command("FETCH 1 BODY[]", null));
            assertThat(fetchRet[fetchRet.length - 1].isOK()).isTrue();

            folder.close(false);

            // Reopen read-write and confirm the fetch did not persist \Seen.
            folder.open(Folder.READ_WRITE);
            assertThat(folder.getMessage(1).isSet(Flags.Flag.SEEN)).isFalse();
            folder.close(false);
        } finally {
            store.close();
        }
    }

    @Test
    public void testLsubRetainsDeletedSubscribedMailboxWithNoselectAndAllowsUnsubscribe() throws MessagingException {
        store.connect("foo@localhost", "pwd");
        try {
            IMAPFolder folder = (IMAPFolder) store.getFolder("INBOX");
            folder.open(Folder.READ_WRITE);

            Response[] ret = (Response[]) folder.doCommand(protocol -> protocol.command("CREATE \"SubFolder\"", null));
            assertThat(ret[ret.length - 1].isOK()).isTrue();

            // Duplicate SUBSCRIBE must not produce duplicate LSUB responses
            ret = (Response[]) folder.doCommand(protocol -> protocol.command("SUBSCRIBE \"SubFolder\"", null));
            assertThat(ret[ret.length - 1].isOK()).isTrue();
            ret = (Response[]) folder.doCommand(protocol -> protocol.command("SUBSCRIBE \"SubFolder\"", null));
            assertThat(ret[ret.length - 1].isOK()).isTrue();

            ret = (Response[]) folder.doCommand(protocol -> protocol.command("LSUB \"\" \"*\"", null));
            assertThat(ret).hasSize(2);
            assertThat(ret[0].toString().trim()).isEqualTo("* LSUB () \".\" \"SubFolder\"");
            assertThat(ret[1].isOK()).isTrue();

            // RFC 3501 §§6.3.4, 6.3.9: DELETE MUST NOT unilaterally remove subscription; LSUB reports \Noselect
            ret = (Response[]) folder.doCommand(protocol -> protocol.command("DELETE \"SubFolder\"", null));
            assertThat(ret[ret.length - 1].isOK()).isTrue();

            for (String lsubCmd : new String[]{"LSUB \"\" \"*\"", "LSUB \"\" \"%\"", "LSUB \"\" \"SubFolder\""}) {
                ret = (Response[]) folder.doCommand(protocol -> protocol.command(lsubCmd, null));
                assertThat(ret).as(lsubCmd).hasSize(2);
                assertThat(ret[0].toString().trim()).as(lsubCmd).isEqualTo("* LSUB (\\Noselect) \".\" \"SubFolder\"");
                assertThat(ret[1].isOK()).as(lsubCmd).isTrue();
            }

            // Recreating the mailbox restores selectable status in LSUB
            ret = (Response[]) folder.doCommand(protocol -> protocol.command("CREATE \"SubFolder\"", null));
            assertThat(ret[ret.length - 1].isOK()).isTrue();
            ret = (Response[]) folder.doCommand(protocol -> protocol.command("LSUB \"\" \"*\"", null));
            assertThat(ret).hasSize(2);
            assertThat(ret[0].toString().trim()).isEqualTo("* LSUB () \".\" \"SubFolder\"");
            assertThat(ret[1].isOK()).isTrue();

            // Delete again and UNSUBSCRIBE the deleted mailbox (RFC 3501 §6.3.7)
            ret = (Response[]) folder.doCommand(protocol -> protocol.command("DELETE \"SubFolder\"", null));
            assertThat(ret[ret.length - 1].isOK()).isTrue();
            ret = (Response[]) folder.doCommand(protocol -> protocol.command("UNSUBSCRIBE \"SubFolder\"", null));
            assertThat(ret[ret.length - 1].isOK()).isTrue();

            ret = (Response[]) folder.doCommand(protocol -> protocol.command("LSUB \"\" \"*\"", null));
            assertThat(ret).hasSize(1);
            assertThat(ret[0].isOK()).isTrue();

            // UNSUBSCRIBE on a non-existent, non-subscribed mailbox returns NO
            ret = (Response[]) folder.doCommand(protocol -> protocol.command("UNSUBSCRIBE \"SubFolder\"", null));
            assertThat(ret[ret.length - 1].isNO()).isTrue();
        } finally {
            store.close();
        }
    }

    @Test
    public void testLsubPercentReturnsNoselectForUnsubscribedParentOfSubscribedChild() throws MessagingException {
        store.connect("foo@localhost", "pwd");
        try {
            IMAPFolder folder = (IMAPFolder) store.getFolder("INBOX");
            folder.open(Folder.READ_WRITE);

            Response[] ret = (Response[]) folder.doCommand(protocol -> protocol.command("CREATE \"Parent.Child\"", null));
            assertThat(ret[ret.length - 1].isOK()).isTrue();
            ret = (Response[]) folder.doCommand(protocol -> protocol.command("SUBSCRIBE \"Parent.Child\"", null));
            assertThat(ret[ret.length - 1].isOK()).isTrue();

            // RFC 3501 §6.3.9: '%' returns unsubscribed hierarchy level with \Noselect
            ret = (Response[]) folder.doCommand(protocol -> protocol.command("LSUB \"\" \"%\"", null));
            assertThat(ret).hasSize(2);
            assertThat(ret[0].toString().trim()).isEqualTo("* LSUB (\\Noselect) \".\" \"Parent\"");
            assertThat(ret[1].isOK()).isTrue();

            ret = (Response[]) folder.doCommand(protocol -> protocol.command("LSUB \"\" \"Parent.%\"", null));
            assertThat(ret).hasSize(2);
            assertThat(ret[0].toString().trim()).isEqualTo("* LSUB () \".\" \"Parent.Child\"");
            assertThat(ret[1].isOK()).isTrue();

            // After deleting Parent.Child, LSUB '*' returns Parent.Child (\Noselect) and '%' returns Parent (\Noselect)
            ret = (Response[]) folder.doCommand(protocol -> protocol.command("DELETE \"Parent.Child\"", null));
            assertThat(ret[ret.length - 1].isOK()).isTrue();

            ret = (Response[]) folder.doCommand(protocol -> protocol.command("LSUB \"\" \"*\"", null));
            assertThat(ret).hasSize(2);
            assertThat(ret[0].toString().trim()).isEqualTo("* LSUB (\\Noselect) \".\" \"Parent.Child\"");
            assertThat(ret[1].isOK()).isTrue();

            ret = (Response[]) folder.doCommand(protocol -> protocol.command("LSUB \"\" \"%\"", null));
            assertThat(ret).hasSize(2);
            assertThat(ret[0].toString().trim()).isEqualTo("* LSUB (\\Noselect) \".\" \"Parent\"");
            assertThat(ret[1].isOK()).isTrue();

            ret = (Response[]) folder.doCommand(protocol -> protocol.command("UNSUBSCRIBE \"Parent.Child\"", null));
            assertThat(ret[ret.length - 1].isOK()).isTrue();

            ret = (Response[]) folder.doCommand(protocol -> protocol.command("LSUB \"\" \"%\"", null));
            assertThat(ret).hasSize(1);
            assertThat(ret[0].isOK()).isTrue();
        } finally {
            store.close();
        }
    }

    @Test
    public void testEmptyMailboxRejectsNonUidSequenceSetAndAllowsUidSequenceSet() throws Exception {
        final ImapHostManager imapHostManager = greenMail.getManagers().getImapHostManager();
        imapHostManager.createMailbox(user, "EmptyBox");
        imapHostManager.createMailbox(user, "TargetBox");

        store.connect("foo@localhost", "pwd");
        try {
            IMAPFolder emptyBox = (IMAPFolder) store.getFolder("EmptyBox");
            emptyBox.open(Folder.READ_WRITE);

            // RFC 3501 §9: '*' and any MSN on an empty mailbox must return tagged BAD
            for (String cmd : new String[]{
                "FETCH * (FLAGS)",
                "FETCH 1 (FLAGS)",
                "FETCH 1:* (FLAGS)",
                "STORE * +FLAGS (\\Seen)",
                "STORE 1 +FLAGS (\\Seen)",
                "COPY * \"TargetBox\"",
                "COPY 1 \"TargetBox\"",
                "MOVE * \"TargetBox\"",
                "MOVE 1 \"TargetBox\""
            }) {
                Response[] ret = (Response[]) emptyBox.doCommand(protocol -> protocol.command(cmd, null));
                assertThat(ret[ret.length - 1].isBAD()).as(cmd).isTrue();
            }

            // RFC 3501 §6.4.8: UID commands on an empty mailbox must still return OK with no data
            // RFC 4315 §3: COPYUID must be omitted when zero messages are copied or moved
            for (String cmd : new String[]{
                "UID FETCH * (FLAGS)",
                "UID FETCH 1:* (FLAGS)",
                "UID STORE * +FLAGS (\\Seen)",
                "UID COPY * \"TargetBox\"",
                "UID MOVE * \"TargetBox\""
            }) {
                Response[] ret = doOkCommand(emptyBox, cmd);
                assertThat(ret).as(cmd).noneMatch(r -> r instanceof FetchResponse);
                assertThat(ret).as(cmd).noneMatch(r -> r.toString().contains("COPYUID"));
            }
        } finally {
            store.close();
        }
    }

    @Test
    public void testOutOfRangeMsnRejectedWithTaggedBadWhileUidAccepted() throws Exception {
        final ImapHostManager imapHostManager = greenMail.getManagers().getImapHostManager();
        final MailFolder inbox = imapHostManager.getInbox(user);
        final MailFolder target = imapHostManager.createMailbox(user, "TargetBox");

        store.connect("foo@localhost", "pwd");
        try {
            IMAPFolder folder = (IMAPFolder) store.getFolder("INBOX");
            folder.open(Folder.READ_WRITE);

            // Leave 2 messages in INBOX (EXISTS = 2)
            folder.setFlags(new int[]{3, 4, 5, 6, 7, 8, 9, 10}, new Flags(Flags.Flag.DELETED), true);
            folder.expunge();
            assertThat(folder.getMessageCount()).isEqualTo(2);

            // RFC 3501 §9: MSNs > EXISTS (including <high>:*, ranges, and 0) return tagged BAD without side effects
            for (String cmd : new String[]{
                "FETCH 0 (FLAGS)",
                "FETCH 99 (FLAGS)",
                "FETCH 1:99 (FLAGS)",
                "FETCH 99:* (FLAGS)",
                "STORE 0 +FLAGS (\\Flagged)",
                "STORE 99 +FLAGS (\\Flagged)",
                "STORE 99:* +FLAGS (\\Flagged)",
                "STORE 1,99 +FLAGS (\\Flagged)",
                "COPY 99 \"TargetBox\"",
                "COPY 99:* \"TargetBox\"",
                "COPY 1,99 \"TargetBox\"",
                "MOVE 99 \"TargetBox\"",
                "MOVE 99:* \"TargetBox\"",
                "MOVE 1,99 \"TargetBox\""
            }) {
                Response[] ret = (Response[]) folder.doCommand(protocol -> protocol.command(cmd, null));
                assertThat(ret[ret.length - 1].isBAD()).as(cmd).isTrue();
            }

            // Atomic validation: rejected 1,99 commands must not have modified message 1 or copied/moved it
            assertThat(inbox.getMessageCount()).isEqualTo(2);
            assertThat(inbox.getMessages().get(0).isSet(Flags.Flag.FLAGGED)).isFalse();
            assertThat(target.getMessageCount()).isZero();

            // RFC 3501 §6.4.8: Non-existent UIDs return tagged OK without error or malformed COPYUID
            for (String cmd : new String[]{
                "UID FETCH 999 (FLAGS)",
                "UID STORE 999 +FLAGS (\\Flagged)",
                "UID COPY 999 \"TargetBox\"",
                "UID MOVE 999 \"TargetBox\""
            }) {
                Response[] ret = doOkCommand(folder, cmd);
                assertThat(ret).as(cmd).noneMatch(r -> r.toString().contains("COPYUID"));
            }
            assertThat(inbox.getMessageCount()).isEqualTo(2);
            assertThat(target.getMessageCount()).isZero();

            // RFC 3501 §9: nz-number rejects 0, leading zeros, and values > 2^32 - 1 even for UID commands
            for (String cmd : new String[]{
                "UID FETCH 0 (FLAGS)",
                "UID FETCH 01 (FLAGS)",
                "UID FETCH 4294967296 (FLAGS)",
                "UID FETCH " + Long.MAX_VALUE + " (FLAGS)",
                "UID STORE 0 +FLAGS (\\Flagged)",
                "UID COPY 0 \"TargetBox\"",
                "UID MOVE 0 \"TargetBox\"",
                "UID EXPUNGE 0"
            }) {
                Response[] ret = (Response[]) folder.doCommand(protocol -> protocol.command(cmd, null));
                assertThat(ret[ret.length - 1].isBAD()).as(cmd).isTrue();
            }
        } finally {
            store.close();
        }
    }

    @Test
    public void testMsnBoundsRespectPendingUnnotifiedExpunges() throws Exception {
        store.connect("foo@localhost", "pwd");
        try (IMAPStore secondStore = greenMail.getImap().createStore()) {
            IMAPFolder folderA = (IMAPFolder) store.getFolder("INBOX");
            folderA.open(Folder.READ_WRITE);

            // Reduce INBOX to 2 messages before opening session B
            folderA.setFlags(new int[]{3, 4, 5, 6, 7, 8, 9, 10}, new Flags(Flags.Flag.DELETED), true);
            folderA.expunge();
            assertThat(folderA.getMessageCount()).isEqualTo(2);

            // Session B expunges message 1 while Session A still sees 2 messages
            secondStore.connect("foo@localhost", "pwd");
            IMAPFolder folderB = (IMAPFolder) secondStore.getFolder("INBOX");
            folderB.open(Folder.READ_WRITE);
            folderB.setFlags(new int[]{1}, new Flags(Flags.Flag.DELETED), true);
            folderB.expunge();
            folderB.close(false);

            // Session A has not received * 1 EXPUNGE yet: MSN 2 is still valid, MSN 3 is out of range
            Response[] fetch2 = doOkCommand(folderA, "FETCH 2 (FLAGS)");
            assertThat(((FetchResponse) fetch2[0]).getNumber()).isEqualTo(2);
            assertThat(fetch2).noneMatch(r -> r instanceof IMAPResponse && ((IMAPResponse) r).keyEquals("EXPUNGE"));

            Response[] fetch3 = (Response[]) folderA.doCommand(protocol -> protocol.command("FETCH 3 (FLAGS)", null));
            assertThat(fetch3[fetch3.length - 1].isBAD()).isTrue();

            // NOOP delivers * 1 EXPUNGE; now client-visible count is 1, so MSN 2 is out of range
            Response[] noop = doOkCommand(folderA, "NOOP");
            assertThat(noop).anyMatch(r -> r instanceof IMAPResponse && ((IMAPResponse) r).keyEquals("EXPUNGE"));
            Response[] fetch2AfterNoop = (Response[]) folderA.doCommand(protocol -> protocol.command("FETCH 2 (FLAGS)", null));
            assertThat(fetch2AfterNoop[fetch2AfterNoop.length - 1].isBAD()).isTrue();

            Response[] fetch1AfterNoop = doOkCommand(folderA, "FETCH 1 (FLAGS)");
            assertThat(fetch1AfterNoop).hasSize(2);
            assertThat(((FetchResponse) fetch1AfterNoop[0]).getNumber()).isEqualTo(1);
        } finally {
            store.close();
        }
    }

    @Test
    public void testParenthesizedSearchKeysAndUidSequenceValidation() throws Exception {
        store.connect("foo@localhost", "pwd");
        try {
            IMAPFolder folder = (IMAPFolder) store.getFolder("INBOX");
            folder.open(Folder.READ_ONLY);
            long uid1 = folder.getUID(folder.getMessage(1));
            long uid2 = folder.getUID(folder.getMessage(2));
            long uid10 = folder.getUID(folder.getMessage(10));

            SoftAssertions softly = new SoftAssertions();
            for (String[] cmdAndExpected : new String[][]{
                {"SEARCH (UID " + uid1 + ")", "1"},
                {"SEARCH (UID *)", "10"},
                {"SEARCH (UID " + uid1 + ":" + uid2 + ")", "1 2"},
                {"UID SEARCH (UID " + uid10 + ")", String.valueOf(uid10)},
                {"SEARCH (LARGER 1)", "1 2 3 4 5 6 7 8 9 10"},
                {"SEARCH (SUBJECT 0)", "1"},
                {"SEARCH (FROM bar@localhost)", "1 2 3 4 5 6 7 8 9 10"},
                {"SEARCH (SINCE 01-Jan-2000)", "1 2 3 4 5 6 7 8 9 10"}
            }) {
                Response[] ret = (Response[]) folder.doCommand(protocol -> protocol.command(cmdAndExpected[0], null));
                softly.assertThat(ret[ret.length - 1].isOK()).as(cmdAndExpected[0]).isTrue();
                softly.assertThat(ret[0].getRest()).as(cmdAndExpected[0]).isEqualTo(cmdAndExpected[1]);
            }

            for (String invalid : new String[]{
                "SEARCH UID \"1:*\"",
                "SEARCH UID ,*",
                "SEARCH UID 1,,*",
                "SEARCH UID 1:*,",
                "SEARCH KEYWORD foo(SEEN)",
                "SEARCH 1(SEEN)",
                "SEARCH 1:*(SEEN)",
                "SEARCH SEEN(UNSEEN)",
                "SEARCH SEQUENCE_SET 1:*",
                "SEARCH sequence_set 1:*",
                "SEARCH SEEN CHARSET UTF-8 ALL",
                "SEARCH (CHARSET UTF-8 ALL)",
                "SEARCH CHARSET UTF-8 CHARSET US-ASCII ALL"
            }) {
                Response[] ret = (Response[]) folder.doCommand(protocol -> protocol.command(invalid, null));
                softly.assertThat(ret[ret.length - 1].isBAD()).as(invalid).isTrue();
            }
            softly.assertAll();
        } finally {
            store.close();
        }
    }

    @Test
    public void testSearchAndSortRespectPendingUnnotifiedExpunges() throws Exception {
        store.connect("foo@localhost", "pwd");
        try (IMAPStore secondStore = greenMail.getImap().createStore()) {
            IMAPFolder folderA = (IMAPFolder) store.getFolder("INBOX");
            folderA.open(Folder.READ_WRITE);

            // Reduce INBOX to 3 messages (MSNs 1, 2, 3) before opening session B
            folderA.setFlags(new int[]{4, 5, 6, 7, 8, 9, 10}, new Flags(Flags.Flag.DELETED), true);
            folderA.expunge();
            assertThat(folderA.getMessageCount()).isEqualTo(3);
            long uid2 = folderA.getUID(folderA.getMessage(2));
            long uid3 = folderA.getUID(folderA.getMessage(3));

            // Session B expunges message 1 while Session A still sees MSNs 1, 2, 3
            secondStore.connect("foo@localhost", "pwd");
            IMAPFolder folderB = (IMAPFolder) secondStore.getFolder("INBOX");
            folderB.open(Folder.READ_WRITE);
            folderB.setFlags(new int[]{1}, new Flags(Flags.Flag.DELETED), true);
            folderB.expunge();
            folderB.close(false);

            // Session A has not received * 1 EXPUNGE yet: MSNs 2 and 3 remain 2 and 3 in SEARCH and SORT
            SoftAssertions softly = new SoftAssertions();
            for (String[] cmdAndExpected : new String[][]{
                {"SEARCH 1", ""},
                {"SEARCH 2", "2"},
                {"SEARCH 3", "3"},
                {"SEARCH 2:3", "2 3"},
                {"SEARCH *", "3"},
                {"SORT (DATE) UTF-8 2", "2"},
                {"SORT (DATE) UTF-8 2:3", "2 3"}
            }) {
                Response[] ret = doOkCommand(folderA, cmdAndExpected[0]);
                softly.assertThat(ret[0].getRest()).as(cmdAndExpected[0]).isEqualTo(cmdAndExpected[1]);
                softly.assertThat(ret)
                    .as("%s must not emit EXPUNGE", cmdAndExpected[0])
                    .noneMatch(r -> r instanceof IMAPResponse && ((IMAPResponse) r).keyEquals("EXPUNGE"));
            }
            softly.assertAll();

            // UID SEARCH evaluates against pre-EXPUNGE MSNs (finding uid2 & uid3) and may then emit * 1 EXPUNGE
            Response[] uidSearch = doOkCommand(folderA, "UID SEARCH 2:3");
            assertThat(uidSearch[0].getRest()).isEqualTo(uid2 + " " + uid3);
            assertThat(uidSearch).anyMatch(r -> r instanceof IMAPResponse && ((IMAPResponse) r).keyEquals("EXPUNGE"));

            // After * 1 EXPUNGE has been delivered, MSNs shift to 1 and 2
            Response[] search1 = doOkCommand(folderA, "SEARCH 1");
            assertThat(search1[0].getRest()).isEqualTo("1");
            Response[] search2 = doOkCommand(folderA, "SEARCH 2");
            assertThat(search2[0].getRest()).isEqualTo("2");
            Response[] search3 = doOkCommand(folderA, "SEARCH 3");
            assertThat(search3[0].getRest()).isEmpty();
        } finally {
            store.close();
        }
    }

    @Test
    public void testSortCharsetQuotedUnsupportedAndLiteralPropagation() throws Exception {
        // Store a message with non-ASCII UTF-8 subject
        MailFolder inbox = greenMail.getManagers().getImapHostManager().getInbox(user);
        MimeMessage utf8Msg = new MimeMessage(greenMail.getImap().createSession());
        utf8Msg.setSubject("UTF8 match \u00e4\u03A0", "UTF-8");
        utf8Msg.setText("body");
        inbox.store(utf8Msg);

        store.connect("foo@localhost", "pwd");
        try {
            IMAPFolder folder = (IMAPFolder) store.getFolder("INBOX");
            folder.open(Folder.READ_ONLY);

            // Quoted charset is valid per RFC 5256 §5
            Response[] quotedCharset = doOkCommand(folder, "SORT (DATE) \"UTF-8\" 1:2");
            assertThat(quotedCharset[0].getRest()).isEqualTo("1 2");

            // Unsupported charset in SORT and SEARCH must return NO [BADCHARSET]
            for (String cmd : new String[]{
                "SORT (DATE) X-UNSUPPORTED-CHARSET ALL",
                "SORT (DATE) \"X-UNSUPPORTED-CHARSET\" ALL",
                "SEARCH CHARSET X-UNSUPPORTED-CHARSET ALL"
            }) {
                Response[] ret = (Response[]) folder.doCommand(protocol -> protocol.command(cmd, null));
                Response completion = ret[ret.length - 1];
                assertThat(completion.isNO()).as(cmd).isTrue();
                assertThat(completion.toString()).as(cmd).contains("[BADCHARSET]");
            }

            // Invalid SORT syntax: CHARSET keyword in SORT search criteria, dangling/duplicate REVERSE, missing search criteria
            for (String cmd : new String[]{
                "SORT (DATE) UTF-8 CHARSET UTF-8 ALL",
                "SORT (REVERSE) UTF-8 ALL",
                "SORT (REVERSE REVERSE DATE) UTF-8 ALL",
                "SORT (DATE) UTF-8",
                "SORT (DATE UTF-8 ALL"
            }) {
                Response[] ret = (Response[]) folder.doCommand(protocol -> protocol.command(cmd, null));
                assertThat(ret[ret.length - 1].isBAD()).as(cmd).isTrue();
            }

            // SORT charset must be propagated to decode non-ASCII literal search strings (RFC 5256 §3)
            Argument args = new Argument();
            Argument criteria = new Argument();
            criteria.writeAtom("DATE");
            args.writeArgument(criteria);
            args.writeAtom("UTF-8");
            args.writeAtom("SUBJECT");
            args.writeBytes("\u00e4\u03A0".getBytes(StandardCharsets.UTF_8));
            Response[] sortLiteral = (Response[]) folder.doCommand(protocol -> protocol.command("SORT", args));
            assertThat(sortLiteral[sortLiteral.length - 1].isOK()).isTrue();
            assertThat(sortLiteral[0].getRest()).isEqualTo("11");
        } finally {
            store.close();
        }
    }

    @Test
    public void testStatusItemsAreCaseInsensitive() throws Exception {
        store.connect("foo@localhost", "pwd");
        try {
            IMAPFolder folder = (IMAPFolder) store.getFolder("INBOX");
            folder.open(Folder.READ_ONLY);

            Response[] ret = doOkCommand(folder, "STATUS INBOX (messages recent uidnext uidvalidity unseen)");
            assertThat(ret[0].toString())
                .contains("MESSAGES 10")
                .contains("RECENT")
                .contains("UIDNEXT")
                .contains("UIDVALIDITY")
                .contains("UNSEEN 10");

            Response[] mixed = doOkCommand(folder, "STATUS INBOX (Messages Unseen)");
            assertThat(mixed[0].toString())
                .contains("MESSAGES 10")
                .contains("UNSEEN 10");
        } finally {
            store.close();
        }
    }

    @Test
    public void testNamespaceRootAndAccountRootRejectedAcrossCommands() throws Exception {
        final GreenMailUser other = greenMail.setUser("other@localhost", "pwd2");
        final String fooNs = ImapConstants.USER_NAMESPACE + ImapConstants.HIERARCHY_DELIMITER
            + user.getQualifiedMailboxName();
        final String otherNs = ImapConstants.USER_NAMESPACE + ImapConstants.HIERARCHY_DELIMITER
            + other.getQualifiedMailboxName();

        store.connect("foo@localhost", "pwd");
        try {
            IMAPFolder folder = (IMAPFolder) store.getFolder("INBOX");
            folder.open(Folder.READ_WRITE);
            doOkCommand(folder, "CREATE \"MyBox\"");

            // Namespace root (#mail) and account root ("" / #mail.<user>) must not be usable as mailboxes
            for (String rootTarget : new String[]{"\"\"", "\"#mail\"", "\"" + fooNs + "\""}) {
                for (String cmd : new String[]{
                    "STATUS " + rootTarget + " (MESSAGES)",
                    "COPY 1 " + rootTarget,
                    "MOVE 1 " + rootTarget,
                    "CREATE " + rootTarget,
                    "DELETE " + rootTarget,
                    "RENAME " + rootTarget + " \"Pwned\"",
                    "RENAME \"MyBox\" " + rootTarget,
                    "SUBSCRIBE " + rootTarget,
                    "UNSUBSCRIBE " + rootTarget
                }) {
                    Response[] ret = (Response[]) folder.doCommand(protocol -> protocol.command(cmd, null));
                    assertThat(ret[ret.length - 1].isNO()).as(cmd).isTrue();
                }

                // GETQUOTAROOT rejects #mail and #mail.<user> ("" is permitted for Jakarta Mail default quota root)
                if (!"\"\"".equals(rootTarget)) {
                    Response[] qrRet = (Response[]) folder.doCommand(
                        protocol -> protocol.command("GETQUOTAROOT " + rootTarget, null));
                    assertThat(qrRet[qrRet.length - 1].isNO()).as("GETQUOTAROOT " + rootTarget).isTrue();
                }

                // APPEND to root targets must be rejected with NO [TRYCREATE]
                Argument appendArgs = new Argument();
                appendArgs.writeString(rootTarget.substring(1, rootTarget.length() - 1));
                appendArgs.writeBytes("Subject: x\r\n\r\nhi".getBytes(StandardCharsets.US_ASCII));
                Response[] appendRet = (Response[]) folder.doCommand(
                    protocol -> protocol.command("APPEND", appendArgs));
                assertThat(appendRet[appendRet.length - 1].isNO()).as("APPEND " + rootTarget).isTrue();
            }

            // RENAME must not allow escaping into another user's or foreign namespace
            for (String cmd : new String[]{
                "RENAME \"MyBox\" \"" + otherNs + ".Stolen\"",
                "RENAME \"MyBox\" \"#other\""
            }) {
                Response[] ret = (Response[]) folder.doCommand(protocol -> protocol.command(cmd, null));
                assertThat(ret[ret.length - 1].isNO()).as(cmd).isTrue();
            }

            // LIST / LSUB on bare #mail or #mail.<user> must not leak namespace roots
            for (String cmd : new String[]{
                "LIST \"\" \"#mail\"",
                "LIST \"\" \"" + fooNs + "\"",
                "LSUB \"\" \"#mail\"",
                "LSUB \"\" \"" + fooNs + "\""
            }) {
                Response[] ret = doOkCommand(folder, cmd);
                assertThat(ret).as(cmd).hasSize(1);
            }

            // Global #mail root must still have zero messages and foo's INBOX must remain selectable
            assertThat(greenMail.getManagers().getImapHostManager().getStore()
                .getMailbox(ImapConstants.USER_NAMESPACE).getMessageCount()).isZero();
            assertThat(greenMail.getManagers().getImapHostManager().getInbox(user).getMessageCount()).isEqualTo(10);
            assertThat(greenMail.getManagers().getImapHostManager().getFolder(user, "MyBox")).isNotNull();
            assertThat(greenMail.getManagers().getImapHostManager().listMailboxes(other, "*")).hasSize(1);
        } finally {
            store.close();
        }
    }

    @Test
    public void testListAndLsubHierarchyDelimiterInquiries() throws Exception {
        store.connect("foo@localhost", "pwd");
        try {
            IMAPFolder folder = (IMAPFolder) store.getFolder("INBOX");
            folder.open(Folder.READ_ONLY);

            for (String[] tc : new String[][]{
                {"LIST \"\" \"\"", "* LIST (\\Noselect) \".\" \"\""},
                {"LIST \"INBOX\" \"\"", "* LIST (\\Noselect) \".\" \"\""},
                {"LIST \"#mail.foo.bar\" \"\"", "* LIST (\\Noselect) \".\" \"#mail\""},
                {"LIST \"#MAIL\" \"\"", "* LIST (\\Noselect) \".\" \"#mail\""},
                {"LIST \"#other.foo\" \"\"", "* LIST (\\Noselect) \".\" \"\""},
                {"LSUB \"\" \"\"", "* LSUB (\\Noselect) \".\" \"\""},
                {"LSUB \"#mail.foo\" \"\"", "* LSUB (\\Noselect) \".\" \"#mail\""}
            }) {
                Response[] ret = doOkCommand(folder, tc[0]);
                assertThat(ret).as(tc[0]).hasSize(2);
                assertThat(ret[0].toString().trim()).as(tc[0]).isEqualTo(tc[1]);
            }
        } finally {
            store.close();
        }
    }

    @Test
    public void testHierarchyDelimiterEdgeCasesOnWire() throws Exception {
        store.connect("foo@localhost", "pwd");
        try {
            IMAPFolder folder = (IMAPFolder) store.getFolder("INBOX");
            folder.open(Folder.READ_WRITE);

            // RFC 3501 §6.3.3: CREATE ignores a single trailing delimiter
            doOkCommand(folder, "CREATE \"Trail.\"");
            doOkCommand(folder, "SUBSCRIBE \"Trail\"");
            Response[] statusOk = doOkCommand(folder, "STATUS \"Trail\" (MESSAGES)");
            assertThat(statusOk[0].toString()).contains("MESSAGES 0");

            // Invalid delimiter positions must be rejected by CREATE and non-CREATE commands
            for (String cmd : new String[]{
                "CREATE \".Lead\"",
                "CREATE \"A..B\"",
                "CREATE \"Double..\"",
                "CREATE \".\"",
                "STATUS \"Trail.\" (MESSAGES)",
                "STATUS \".Trail\" (MESSAGES)",
                "DELETE \"Trail.\"",
                "SUBSCRIBE \"Trail.\"",
                "UNSUBSCRIBE \"Trail.\"",
                "RENAME \"Trail.\" \"Other\"",
                "RENAME \"Trail\" \"Other.\""
            }) {
                Response[] ret = (Response[]) folder.doCommand(protocol -> protocol.command(cmd, null));
                assertThat(ret[ret.length - 1].isNO()).as(cmd).isTrue();
            }

            // Empty-segment patterns must match nothing in LIST and LSUB
            for (String cmd : new String[]{
                "LIST \"\" \".\"",
                "LIST \"\" \".*\"",
                "LIST \"\" \"Trail.\"",
                "LIST \"\" \"INBOX.\"",
                "LSUB \"\" \".\"",
                "LSUB \"\" \".*\"",
                "LSUB \"\" \"Trail.\""
            }) {
                Response[] ret = doOkCommand(folder, cmd);
                assertThat(ret).as(cmd).hasSize(1);
            }
        } finally {
            store.close();
        }
    }

    @Test
    public void testRenameNestedHierarchyQualifiedTargetAndCreateNoSelectUpgrade() throws Exception {
        final String fooNs = ImapConstants.USER_NAMESPACE + ImapConstants.HIERARCHY_DELIMITER
            + user.getQualifiedMailboxName();
        store.connect("foo@localhost", "pwd");
        try {
            IMAPFolder folder = (IMAPFolder) store.getFolder("INBOX");
            folder.open(Folder.READ_WRITE);

            // CREATE a.b.c creates \Noselect intermediate folders a and a.b
            doOkCommand(folder, "CREATE \"a.b.c\"");
            Response[] selectNoselect = (Response[]) folder.doCommand(
                protocol -> protocol.command("SELECT \"a\"", null));
            assertThat(selectNoselect[selectNoselect.length - 1].isNO()).isTrue();

            // Explicit CREATE on \Noselect intermediate folder upgrades it to selectable
            doOkCommand(folder, "CREATE \"a\"");
            Response[] duplicateCreate = (Response[]) folder.doCommand(
                protocol -> protocol.command("CREATE \"a\"", null));
            assertThat(duplicateCreate[duplicateCreate.length - 1].isNO()).isTrue();
            doOkCommand(folder, "SELECT \"a\"");

            // Multi-level rename, cross-branch move, top-level promotion, same-basename collision, qualified target
            doOkCommand(folder, "RENAME \"a.b.c\" \"a.b.d\"");
            doOkCommand(folder, "CREATE \"other\"");
            doOkCommand(folder, "RENAME \"a.b\" \"other.moved\"");
            doOkCommand(folder, "SELECT \"other.moved.d\"");

            doOkCommand(folder, "RENAME \"other.moved\" \"top\"");
            doOkCommand(folder, "SELECT \"top.d\"");

            doOkCommand(folder, "CREATE \"x.foo.bar\"");
            doOkCommand(folder, "CREATE \"foo\"");
            doOkCommand(folder, "RENAME \"x.foo.bar\" \"foo.baz\"");
            doOkCommand(folder, "SELECT \"foo.baz\"");
            Response[] missingOldParent = (Response[]) folder.doCommand(
                protocol -> protocol.command("SELECT \"x.foo.baz\"", null));
            assertThat(missingOldParent[missingOldParent.length - 1].isNO()).isTrue();

            doOkCommand(folder, "RENAME \"top\" \"" + fooNs + ".qualified\"");
            doOkCommand(folder, "SELECT \"qualified.d\"");
        } finally {
            store.close();
        }
    }

    @Test
    public void testListAndLsubWildcardsAnywhereAndSubscriptionAcrossRename() throws Exception {
        store.connect("foo@localhost", "pwd");
        try {
            IMAPFolder folder = (IMAPFolder) store.getFolder("INBOX");
            folder.open(Folder.READ_WRITE);

            doOkCommand(folder, "CREATE \"Foo.Bar\"");
            doOkCommand(folder, "CREATE \"Foo.Bar.Baz\"");
            doOkCommand(folder, "CREATE \"FooBar\"");
            doOkCommand(folder, "CREATE \"Alpha.Bar\"");

            // Wildcards in leading, middle, and multi-segment positions
            Response[] starBar = doOkCommand(folder, "LIST \"\" \"*.Bar\"");
            assertThat(starBar).extracting(r -> r.toString().trim())
                .contains("* LIST () \".\" \"Foo.Bar\"", "* LIST () \".\" \"Alpha.Bar\"")
                .hasSize(3); // 2 LIST + OK

            Response[] pctBaz = doOkCommand(folder, "LIST \"\" \"%.Baz\"");
            assertThat(pctBaz).hasSize(1); // Only OK

            Response[] pctPctBaz = doOkCommand(folder, "LIST \"\" \"%.%.Baz\"");
            assertThat(pctPctBaz).hasSize(2);
            assertThat(pctPctBaz[0].toString().trim()).isEqualTo("* LIST () \".\" \"Foo.Bar.Baz\"");

            Response[] fStarR = doOkCommand(folder, "LIST \"\" \"f*r\"");
            assertThat(fStarR).extracting(r -> r.toString().trim())
                .contains("* LIST () \".\" \"Foo.Bar\"", "* LIST () \".\" \"FooBar\"")
                .hasSize(3);

            Response[] fPctR = doOkCommand(folder, "LIST \"\" \"f%r\"");
            assertThat(fPctR).hasSize(2);
            assertThat(fPctR[0].toString().trim()).isEqualTo("* LIST () \".\" \"FooBar\"");

            // Case-insensitive INBOX wildcard matching
            for (String cmd : new String[]{"LIST \"\" \"inb*\"", "LIST \"\" \"INB*X\""}) {
                Response[] ret = doOkCommand(folder, cmd);
                assertThat(ret).as(cmd).hasSize(2);
                assertThat(ret[0].toString().trim()).as(cmd).isEqualTo("* LIST () \".\" \"INBOX\"");
            }

            // LSUB with wildcards and subscription persistence across RENAME
            doOkCommand(folder, "SUBSCRIBE \"Foo.Bar\"");
            doOkCommand(folder, "SUBSCRIBE \"FooBar\"");
            doOkCommand(folder, "RENAME \"FooBar\" \"RenamedBox\"");

            Response[] lsubStarBar = doOkCommand(folder, "LSUB \"\" \"*.Bar\"");
            assertThat(lsubStarBar).hasSize(2);
            assertThat(lsubStarBar[0].toString().trim()).isEqualTo("* LSUB () \".\" \"Foo.Bar\"");

            Response[] lsubAnyBar = doOkCommand(folder, "LSUB \"\" \"*Bar\"");
            assertThat(lsubAnyBar).extracting(r -> r.toString().trim())
                .contains("* LSUB () \".\" \"Foo.Bar\"", "* LSUB (\\Noselect) \".\" \"FooBar\"")
                .hasSize(3);

            doOkCommand(folder, "UNSUBSCRIBE \"FooBar\"");
            Response[] lsubAfterUnsub = doOkCommand(folder, "LSUB \"\" \"*Bar\"");
            assertThat(lsubAfterUnsub).hasSize(2);
            assertThat(lsubAfterUnsub[0].toString().trim()).isEqualTo("* LSUB () \".\" \"Foo.Bar\"");
        } finally {
            store.close();
        }
    }

    private String msnListToUidString(Map<Integer, Long> uids, int... msnList) {
        StringBuilder buf = new StringBuilder();
        for (int msn : msnList) {
            if (buf.length() > 0) {
                buf.append(' ');
            }
            buf.append(uids.get(msn));
        }
        return buf.toString();
    }
}
