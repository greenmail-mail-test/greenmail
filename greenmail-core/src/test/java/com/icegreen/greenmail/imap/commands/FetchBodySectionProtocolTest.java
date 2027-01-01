package com.icegreen.greenmail.imap.commands;

import com.icegreen.greenmail.junit.GreenMailRule;
import com.icegreen.greenmail.user.GreenMailUser;
import com.icegreen.greenmail.util.GreenMailUtil;
import com.icegreen.greenmail.util.ServerSetupTest;
import jakarta.mail.Flags;
import jakarta.mail.Folder;
import jakarta.mail.Message;
import jakarta.mail.MessagingException;
import jakarta.mail.Session;
import jakarta.mail.internet.MimeBodyPart;
import jakarta.mail.internet.MimeMessage;
import jakarta.mail.internet.MimeMultipart;
import org.eclipse.angus.mail.iap.ByteArray;
import org.eclipse.angus.mail.iap.Response;
import org.eclipse.angus.mail.imap.IMAPFolder;
import org.eclipse.angus.mail.imap.protocol.BODY;
import org.eclipse.angus.mail.imap.protocol.FLAGS;
import org.eclipse.angus.mail.imap.protocol.FetchResponse;
import org.eclipse.angus.mail.imap.protocol.IMAPResponse;
import org.eclipse.angus.mail.imap.protocol.INTERNALDATE;
import org.eclipse.angus.mail.imap.protocol.RFC822DATA;
import org.eclipse.angus.mail.imap.protocol.RFC822SIZE;
import org.eclipse.angus.mail.imap.protocol.UID;
import org.junit.Rule;
import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Properties;

import static com.icegreen.greenmail.imap.commands.ImapCommandTestSupport.deliverTextMessages;
import static com.icegreen.greenmail.imap.commands.ImapCommandTestSupport.doCommand;
import static com.icegreen.greenmail.imap.commands.ImapCommandTestSupport.doOkCommand;
import static com.icegreen.greenmail.imap.commands.ImapCommandTestSupport.withOpenInbox;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Angus Mail protocol-level tests for IMAP {@code FETCH} / {@code UID FETCH} body sections,
 * partials, header-field filtering, UTF-8 octet preservation, transfer-encoding preservation,
 * nested multipart/{@code message/rfc822} addressing, and MSN/UID divergence (RFC 3501 §6.4.5).
 */
public class FetchBodySectionProtocolTest {
    private static final String USER = "foo@localhost";
    private static final String PASSWORD = "pwd";

    @Rule
    public final GreenMailRule greenMail = new GreenMailRule(ServerSetupTest.IMAP);

    @Test
    public void testFetchUidsAndSize() throws Exception {
        GreenMailUser user = greenMail.setUser(USER, PASSWORD);
        deliverTextMessages(user, 2, greenMail.getImap().getServerSetup());

        withOpenInbox(greenMail.getImap(), USER, PASSWORD, Folder.READ_ONLY, folder -> {
            Response[] ret = doCommand(folder, "UID FETCH 1:* RFC822.SIZE");

            FetchResponse fetchResponse = (FetchResponse) ret[0];
            assertThat(fetchResponse.isBAD()).isFalse();
            assertThat(fetchResponse.getItemCount()).isEqualTo(2); // UID and SIZE

            RFC822SIZE size = fetchResponse.getItem(RFC822SIZE.class);
            assertThat(size).isNotNull();
            assertThat(size.size).isPositive();

            UID uid = fetchResponse.getItem(UID.class);
            assertThat(uid.uid).isEqualTo(folder.getUID(folder.getMessage(1)));
        });
    }

    @Test
    public void testFetchSpaceBeforeSize() throws Exception {
        GreenMailUser user = greenMail.setUser(USER, PASSWORD);
        deliverTextMessages(user, 1, greenMail.getImap().getServerSetup());

        // Read-write so the first non-peek BODY[HEADER] fetch sets \Seen and returns FLAGS.
        withOpenInbox(greenMail.getImap(), USER, PASSWORD, Folder.READ_WRITE, folder -> {
            // Fetch without partial as reference
            Response[] ret = doCommand(folder, "UID FETCH 1 (BODY[HEADER])");
            FetchResponse fetchResponse = (FetchResponse) ret[0];
            assertThat(fetchResponse.isBAD()).isFalse();
            assertThat(fetchResponse.getItemCount()).isEqualTo(3); // UID, BODY, FLAGS

            BODY body = fetchResponse.getItem(BODY.class);
            assertThat(body.isHeader()).isTrue();
            final String content = new String(body.getByteArray().getNewBytes(), StandardCharsets.US_ASCII);

            UID uid = fetchResponse.getItem(UID.class);
            assertThat(uid.uid).isEqualTo(folder.getUID(folder.getMessage(1)));

            // partial size only (legacy GreenMail shorthand for <0.50>)
            ret = doCommand(folder, "UID FETCH 1 (BODY[HEADER]<50>)");
            fetchResponse = (FetchResponse) ret[0];
            assertThat(fetchResponse.isBAD()).isFalse();
            assertThat(fetchResponse.getItemCount()).isEqualTo(2); // UID, BODY

            body = fetchResponse.getItem(BODY.class);
            assertThat(body.isHeader()).isTrue();
            assertThat(body.getByteArray().getCount()).isEqualTo(50);

            uid = fetchResponse.getItem(UID.class);
            assertThat(uid.uid).isEqualTo(folder.getUID(folder.getMessage(1)));

            // partial size and zero offset
            ret = doCommand(folder, "UID FETCH 1 (BODY[HEADER]<0.30>)");
            fetchResponse = (FetchResponse) ret[0];
            assertThat(fetchResponse.isBAD()).isFalse();
            assertThat(fetchResponse.getItemCount()).isEqualTo(2); // UID, BODY

            body = fetchResponse.getItem(BODY.class);
            assertThat(body.isHeader()).isTrue();
            assertThat(body.getByteArray().getCount()).isEqualTo(30);

            uid = fetchResponse.getItem(UID.class);
            assertThat(uid.uid).isEqualTo(folder.getUID(folder.getMessage(1)));

            // partial size and non-zero offset
            ret = doCommand(folder, "UID FETCH 1 (BODY[HEADER]<10.30>)");
            fetchResponse = (FetchResponse) ret[0];
            assertThat(fetchResponse.isBAD()).isFalse();
            assertThat(fetchResponse.getItemCount()).isEqualTo(2); // UID, BODY

            body = fetchResponse.getItem(BODY.class);
            assertThat(body.isHeader()).isTrue();
            final ByteArray byteArray = body.getByteArray();
            assertThat(byteArray.getCount()).isEqualTo(30);
            assertThat(new String(byteArray.getNewBytes(), StandardCharsets.US_ASCII))
                .isEqualTo(content.substring(10, 10 + 30));

            uid = fetchResponse.getItem(UID.class);
            assertThat(uid.uid).isEqualTo(folder.getUID(folder.getMessage(1)));
        });
    }

    @Test
    public void testFetchPartialBodyHasSpaceBeforeLiteral() throws Exception {
        GreenMailUser user = greenMail.setUser(USER, PASSWORD);
        deliverTextMessages(user, 1, greenMail.getImap().getServerSetup());

        withOpenInbox(greenMail.getImap(), USER, PASSWORD, Folder.READ_ONLY, folder -> {
            // RFC 3501: msg-att-static = "BODY" section ["<" number ">"] SP nstring
            for (final String section : new String[]{"BODY.PEEK[]<0.20>", "BODY.PEEK[TEXT]<0.10>"}) {
                Response[] ret = doOkCommand(folder, "UID FETCH 1 (" + section + ")");
                assertThat(ret[0].toString()).containsPattern("BODY\\[[A-Z]*\\]<0> \\{\\d+}");
            }
        });
    }

    @Test
    public void testFetchPartialOffsetBeyondContent() throws Exception {
        GreenMailUser user = greenMail.setUser(USER, PASSWORD);
        deliverTextMessages(user, 1, greenMail.getImap().getServerSetup());

        withOpenInbox(greenMail.getImap(), USER, PASSWORD, Folder.READ_ONLY, folder -> {
            // A partial origin octet at or beyond the content length must return an
            // empty result instead of failing, see https://www.rfc-editor.org/rfc/rfc3501#section-6.4.5
            Response[] ret = doOkCommand(folder, "UID FETCH 1 (BODY[HEADER]<100000.30>)");

            FetchResponse fetchResponse = (FetchResponse) ret[0];
            BODY body = fetchResponse.getItem(BODY.class);
            assertThat(body.isHeader()).isTrue();
            assertThat(body.getByteArray().getCount()).isEqualTo(0);
        });
    }

    @Test
    public void testFetchPartialValidationAndUnsigned32BitBounds() throws Exception {
        GreenMailUser user = greenMail.setUser(USER, PASSWORD);
        deliverTextMessages(user, 1, greenMail.getImap().getServerSetup());

        withOpenInbox(greenMail.getImap(), USER, PASSWORD, Folder.READ_ONLY, folder -> {
            // RFC 3501 §9: partial count is nz-number (1..4294967295), start is number (0..4294967295)
            for (final String cmd : new String[]{
                "UID FETCH 1 (BODY.PEEK[]<0.0>)",
                "UID FETCH 1 (BODY.PEEK[HEADER]<10.0>)",
                "UID FETCH 1 (BODY.PEEK[TEXT]<0>)",
                "UID FETCH 1 (BODY.PEEK[]<4294967296.10>)",
                "UID FETCH 1 (BODY.PEEK[]<0.4294967296>)"
            }) {
                Response[] ret = doCommand(folder, cmd);
                assertThat(ret[ret.length - 1].isBAD()).as("expected BAD for '%s'", cmd).isTrue();
            }

            // Unsigned 32-bit start >= 2^31 must not overflow to a negative int (returns empty with positive origin)
            for (final String origin : new String[]{"2147483648", "4294967295"}) {
                Response[] ret = doOkCommand(folder, "UID FETCH 1 (BODY.PEEK[TEXT]<" + origin + ".10>)");
                assertThat(ret[0].toString()).contains("BODY[TEXT]<" + origin + "> {0}");
                BODY body = ((FetchResponse) ret[0]).getItem(BODY.class);
                assertThat(body.getByteArray().getCount()).isEqualTo(0);
            }

            // Unsigned 32-bit size >= 2^31 must not overflow to negative/small int (returns full content)
            for (final String size : new String[]{"2147483648", "4294967295"}) {
                Response[] ret = doOkCommand(folder, "UID FETCH 1 (BODY.PEEK[TEXT]<0." + size + ">)");
                BODY body = ((FetchResponse) ret[0]).getItem(BODY.class);
                assertThat(new String(body.getByteArray().getNewBytes(), StandardCharsets.US_ASCII))
                    .isEqualTo("Test message content0");
            }
        });
    }

    @Test
    public void testFetchHeaderFieldsAndHeaderFieldsNot() throws Exception {
        GreenMailUser user = greenMail.setUser(USER, PASSWORD);
        deliverTextMessages(user, 1, greenMail.getImap().getServerSetup());

        withOpenInbox(greenMail.getImap(), USER, PASSWORD, Folder.READ_ONLY, folder -> {
            // Single excluded field (regression: HEADER.FIELDS.NOT previously kept '(' in the first field name)
            String singleNot = fetchBodySection(folder, 1L, "BODY.PEEK[HEADER.FIELDS.NOT (From)]");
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
                String headers = fetchBodySection(folder, 1L, section);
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
                String headers = fetchBodySection(folder, 1L, section);
                assertThat(headers)
                    .as("headers for %s", section)
                    .contains("From:")
                    .contains("Subject:")
                    .doesNotContain("To:");
            }
        });
    }

    @Test
    public void testFetchHeadersIncludeTrailingBlankLineAndUtf8Bytes() throws Exception {
        GreenMailUser user = greenMail.setUser(USER, PASSWORD);
        byte[] rawUtf8Msg = (
            "From: bar@localhost\r\n" +
            "To: foo@localhost\r\n" +
            "Subject: Schön 日本語 €\r\n" +
            "Content-Type: text/plain; charset=UTF-8\r\n" +
            "\r\n" +
            "Body text").getBytes(StandardCharsets.UTF_8);
        user.deliver(GreenMailUtil.newMimeMessage(new ByteArrayInputStream(rawUtf8Msg)));

        withOpenInbox(greenMail.getImap(), USER, PASSWORD, Folder.READ_ONLY, folder -> {
            long uid = folder.getUID(folder.getMessage(1));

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
            Response[] rfc822HeaderRet = doOkCommand(folder, "UID FETCH " + uid + " (RFC822.HEADER)");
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
        });
    }

    @Test
    public void testFetchHeadersPreserveRawUtf8OctetsWhenAllowUtf8Disabled() throws Exception {
        GreenMailUser user = greenMail.setUser(USER, PASSWORD);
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

        withOpenInbox(greenMail.getImap(), USER, PASSWORD, Folder.READ_ONLY, folder -> {
            long uid = folder.getUID(folder.getMessage(1));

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

            Response[] rfc822HeaderRet = doOkCommand(folder, "UID FETCH " + uid + " (RFC822.HEADER)");
            RFC822DATA rfc822Header = ((FetchResponse) rfc822HeaderRet[0]).getItem(RFC822DATA.class);
            assertThat(rfc822Header.getByteArray().getNewBytes()).isEqualTo(expectedFullHeaders);

            assertThat(fetchBodySectionBytes(folder, uid, "BODY.PEEK[]")).isEqualTo(rawUtf8Msg);
        });
    }

    @Test
    public void testMalformedFetchHeaderFieldsReturnsBadWithoutClosingConnection() throws Exception {
        GreenMailUser user = greenMail.setUser(USER, PASSWORD);
        deliverTextMessages(user, 1, greenMail.getImap().getServerSetup());

        withOpenInbox(greenMail.getImap(), USER, PASSWORD, Folder.READ_ONLY, folder -> {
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
                Response[] ret = doCommand(folder, cmd);
                IMAPResponse last = (IMAPResponse) ret[ret.length - 1];
                assertThat(last.isBAD()).as("expected BAD for '%s'", cmd).isTrue();

                // Connection must remain usable after a rejected FETCH.
                doOkCommand(folder, "UID FETCH 1 (BODY.PEEK[HEADER.FIELDS (From)])");
            }
        });
    }

    @Test
    public void testFetchWildcardWhenMsnsAndUidsDiverge() throws Exception {
        GreenMailUser user = greenMail.setUser(USER, PASSWORD);
        deliverTextMessages(user, 6, greenMail.getImap().getServerSetup());

        withOpenInbox(greenMail.getImap(), USER, PASSWORD, Folder.READ_WRITE, folder -> {
            // Expunge messages 1..4 so remaining messages have MSNs 1, 2 and UIDs 5, 6.
            for (int msn = 1; msn <= 4; msn++) {
                folder.getMessage(msn).setFlag(Flags.Flag.DELETED, true);
            }
            folder.expunge();
            assertThat(folder.getMessageCount()).isEqualTo(2);
            long uid1 = folder.getUID(folder.getMessage(1));
            long uid2 = folder.getUID(folder.getMessage(2));
            assertThat(uid1).isGreaterThan(2L);
            assertThat(uid2).isGreaterThan(uid1);

            // Non-UID FETCH with MSN range + '*' must not duplicate the last message
            Response[] ret = doOkCommand(folder, "FETCH 1:2,* (UID)");
            assertThat(ret).hasSize(3); // 2 FETCH responses + tagged OK
            assertThat(((FetchResponse) ret[0]).getNumber()).isEqualTo(1);
            assertThat(((FetchResponse) ret[0]).getItem(UID.class).uid).isEqualTo(uid1);
            assertThat(((FetchResponse) ret[1]).getNumber()).isEqualTo(2);
            assertThat(((FetchResponse) ret[1]).getItem(UID.class).uid).isEqualTo(uid2);

            // Non-UID FETCH with lower bound above MSN count (even when below last UID) must return BAD (RFC 3501 §9)
            ret = doCommand(folder, "FETCH 5:* (UID)");
            assertThat(ret[ret.length - 1].isBAD()).isTrue();

            // Non-UID FETCH with valid in-range lower bound + '*' returns the last message
            ret = doOkCommand(folder, "FETCH 2:* (UID)");
            assertThat(ret).hasSize(2); // 1 FETCH response + tagged OK
            assertThat(((FetchResponse) ret[0]).getNumber()).isEqualTo(2);
            assertThat(((FetchResponse) ret[0]).getItem(UID.class).uid).isEqualTo(uid2);

            // Non-UID FETCH '*' returns the last message once
            ret = doOkCommand(folder, "FETCH * (UID)");
            assertThat(ret).hasSize(2);
            assertThat(((FetchResponse) ret[0]).getNumber()).isEqualTo(2);
            assertThat(((FetchResponse) ret[0]).getItem(UID.class).uid).isEqualTo(uid2);

            // UID FETCH with UID range + '*' must not duplicate the last message
            ret = doOkCommand(folder, "UID FETCH " + uid1 + ":" + uid2 + ",* (FLAGS)");
            assertThat(ret).hasSize(3);
            assertThat(((FetchResponse) ret[0]).getItem(UID.class).uid).isEqualTo(uid1);
            assertThat(((FetchResponse) ret[1]).getItem(UID.class).uid).isEqualTo(uid2);

            // UID FETCH with lower bound above last UID + '*' must return the last message (RFC 3501 §6.4.8)
            ret = doOkCommand(folder, "UID FETCH " + (uid2 + 100) + ":* (FLAGS)");
            assertThat(ret).hasSize(2);
            assertThat(((FetchResponse) ret[0]).getItem(UID.class).uid).isEqualTo(uid2);
        });
    }

    @Test
    public void testFetchNestedMultipartRfc822AndMimeSections() throws Exception {
        GreenMailUser user = greenMail.setUser(USER, PASSWORD);
        deliverTextMessages(user, 1, greenMail.getImap().getServerSetup());
        Session session = greenMail.getImap().createSession();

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

        MimeMessage embeddedMessage = new MimeMessage(session);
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

        MimeMessage complexMessage = new MimeMessage(session);
        complexMessage.setFrom("bar@localhost");
        complexMessage.setRecipients(Message.RecipientType.TO, USER);
        complexMessage.setSubject("Outer Complex Subject");
        complexMessage.setContent(outerMixed);
        complexMessage.saveChanges();
        user.deliver(complexMessage);

        withOpenInbox(greenMail.getImap(), USER, PASSWORD, Folder.READ_ONLY, folder -> {
            long singlePartUid = folder.getUID(folder.getMessage(1));
            long complexUid = folder.getUID(folder.getMessage(2));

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
                Response[] ret = doCommand(folder, cmd);
                assertThat(ret[ret.length - 1].isBAD()).as("expected BAD for '%s'", cmd).isTrue();
            }

            // Bogus *MIME suffix must not be treated as MIME
            Response[] bogusMime = doCommand(folder, "UID FETCH " + complexUid + " (BODY.PEEK[1.FOOMIME])");
            assertThat(bogusMime[bogusMime.length - 1].isBAD()).isTrue();
        });
    }

    @Test
    public void testFetchSinglePartPreservesTransferEncodingAndTrailingBytes() throws Exception {
        GreenMailUser user = greenMail.setUser(USER, PASSWORD);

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

        withOpenInbox(greenMail.getImap(), USER, PASSWORD, Folder.READ_ONLY, folder -> {
            // Message 1: 8bit binary must not be Base64-encoded and must preserve trailing 0x00
            Message msg8bit = folder.getMessage(1);
            long uid8bit = folder.getUID(msg8bit);
            assertThat(fetchBodySectionBytes(folder, uid8bit, "BODY.PEEK[1]")).isEqualTo(rawBinaryPayload);
            assertThat(msg8bit.getInputStream().readAllBytes()).isEqualTo(rawBinaryPayload);

            // Message 2: quoted-printable must be returned in its original transfer encoding
            Message msgQp = folder.getMessage(2);
            long uidQp = folder.getUID(msgQp);
            assertThat(fetchBodySection(folder, uidQp, "BODY.PEEK[1]")).isEqualTo("hello=20world=3D1");
            assertThat(new String(msgQp.getInputStream().readAllBytes(), StandardCharsets.US_ASCII))
                .isEqualTo("hello world=1");

            // Message 3: base64 must preserve original transfer-encoded octets and decode cleanly
            Message msgB64 = folder.getMessage(3);
            long uidB64 = folder.getUID(msgB64);
            assertThat(fetchBodySection(folder, uidB64, "BODY.PEEK[1]")).isEqualTo("AAEC\r\n");
            assertThat(msgB64.getInputStream().readAllBytes()).isEqualTo(new byte[]{0, 1, 2});

            // Message 4: text/plain trailing whitespace and CRLF must not be trimmed
            long uidWs = folder.getUID(folder.getMessage(4));
            assertThat(fetchBodySection(folder, uidWs, "BODY.PEEK[TEXT]")).isEqualTo("trailing spaces   \r\n");
            assertThat(fetchBodySection(folder, uidWs, "BODY.PEEK[1]")).isEqualTo("trailing spaces   \r\n");
        });
    }

    @Test
    public void testFetchSinglePartValidatesSectionSpecifiers() throws Exception {
        GreenMailUser user = greenMail.setUser(USER, PASSWORD);
        deliverTextMessages(user, 1, greenMail.getImap().getServerSetup());

        withOpenInbox(greenMail.getImap(), USER, PASSWORD, Folder.READ_ONLY, folder -> {
            long uid = folder.getUID(folder.getMessage(1));

            // Valid-syntax non-existent parts on a single-part message must return NIL (RFC 3501 §7.4.2)
            for (final String section : new String[]{
                "BODY.PEEK[2]",
                "BODY.PEEK[99]",
                "BODY.PEEK[1.1]",
                "BODY.PEEK[2]<0.10>"
            }) {
                Response[] ret = doOkCommand(folder, "UID FETCH " + uid + " (" + section + ")");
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
                Response[] ret = doCommand(folder, cmd);
                assertThat(ret[ret.length - 1].isBAD()).as("expected BAD for '%s'", cmd).isTrue();

                // Connection must remain usable after rejected FETCH
                assertThat(fetchBodySection(folder, uid, "BODY.PEEK[1]")).isEqualTo("Test message content0");
            }
        });
    }

    @Test
    public void testFetchParserValidationAndMacros() throws Exception {
        GreenMailUser user = greenMail.setUser(USER, PASSWORD);
        deliverTextMessages(user, 1, greenMail.getImap().getServerSetup());

        withOpenInbox(greenMail.getImap(), USER, PASSWORD, Folder.READ_ONLY, folder -> {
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
                Response[] ret = doCommand(folder, cmd);
                assertThat(ret[ret.length - 1].isBAD()).as("expected BAD for '%s'", cmd).isTrue();
            }

            // Unparenthesized macros ALL, FAST, FULL remain valid per RFC 3501 §9
            for (final String macro : new String[]{"ALL", "FAST", "FULL"}) {
                Response[] ret = doOkCommand(folder, "FETCH 1 " + macro);
                FetchResponse fetchResponse = (FetchResponse) ret[0];
                assertThat(fetchResponse.getItem(FLAGS.class)).isNotNull();
                assertThat(fetchResponse.getItem(INTERNALDATE.class)).isNotNull();
                assertThat(fetchResponse.getItem(RFC822SIZE.class)).isNotNull();
            }
        });
    }

    @Test
    public void testFetchNonExistentMultipartSectionsReturnNil() throws Exception {
        GreenMailUser user = greenMail.setUser(USER, PASSWORD);
        Session session = greenMail.getImap().createSession();

        // Message 1: 2-part multipart
        MimeMultipart mp2 = new MimeMultipart("mixed");
        MimeBodyPart mp2Part1 = new MimeBodyPart();
        mp2Part1.setText("mp2 part 1");
        MimeBodyPart mp2Part2 = new MimeBodyPart();
        mp2Part2.setText("mp2 part 2");
        mp2.addBodyPart(mp2Part1);
        mp2.addBodyPart(mp2Part2);

        MimeMessage msg1 = new MimeMessage(session);
        msg1.setFrom("bar@localhost");
        msg1.setRecipients(Message.RecipientType.TO, USER);
        msg1.setSubject("Two parts");
        msg1.setContent(mp2);
        msg1.saveChanges();
        user.deliver(msg1);

        // Message 2: 3-part multipart
        MimeMultipart mp3 = new MimeMultipart("mixed");
        for (int i = 1; i <= 3; i++) {
            MimeBodyPart part = new MimeBodyPart();
            part.setText("mp3 part " + i);
            mp3.addBodyPart(part);
        }
        MimeMessage msg2 = new MimeMessage(session);
        msg2.setFrom("bar@localhost");
        msg2.setRecipients(Message.RecipientType.TO, USER);
        msg2.setSubject("Three parts");
        msg2.setContent(mp3);
        msg2.saveChanges();
        user.deliver(msg2);

        withOpenInbox(greenMail.getImap(), USER, PASSWORD, Folder.READ_ONLY, folder -> {
            long uid1 = folder.getUID(folder.getMessage(1));

            // Out-of-range part numbers, nested index into leaf part, and rfc822-only specifiers
            // on non-rfc822 parts must return NIL rather than failing with NO
            for (final String section : new String[]{
                "BODY.PEEK[99]",
                "BODY.PEEK[99.MIME]",
                "BODY.PEEK[1.1]",
                "BODY.PEEK[1.HEADER]",
                "BODY.PEEK[99]<0.10>"
            }) {
                Response[] ret = doOkCommand(folder, "UID FETCH " + uid1 + " (" + section + ")");
                BODY body = ((FetchResponse) ret[0]).getItem(BODY.class);
                assertThat(body).as("expected BODY item for %s", section).isNotNull();
                assertThat(body.getByteArray()).as("expected NIL for %s", section).isNull();
            }

            // Multi-message FETCH 1:2 (BODY.PEEK[3]) must not abort on msg 1;
            // msg 1 gets NIL and msg 2 returns part 3.
            Response[] multi = doOkCommand(folder, "FETCH 1:2 (BODY.PEEK[3])");
            assertThat(multi).hasSize(3); // 2 FETCH responses + tagged OK
            assertThat(((FetchResponse) multi[0]).getItem(BODY.class).getByteArray()).isNull();
            assertThat(new String(
                ((FetchResponse) multi[1]).getItem(BODY.class).getByteArray().getNewBytes(),
                StandardCharsets.US_ASCII))
                .isEqualTo("mp3 part 3");
        });
    }

    @Test
    public void testMsnBoundsRespectPendingUnnotifiedExpunges() throws Exception {
        GreenMailUser user = greenMail.setUser(USER, PASSWORD);
        deliverTextMessages(user, 2, greenMail.getImap().getServerSetup());

        withOpenInbox(greenMail.getImap(), USER, PASSWORD, Folder.READ_WRITE, folderA -> {
            assertThat(folderA.getMessageCount()).isEqualTo(2);

            // Session B expunges message 1 while Session A still sees 2 messages
            withOpenInbox(greenMail.getImap(), USER, PASSWORD, Folder.READ_WRITE, folderB -> {
                folderB.setFlags(new int[]{1}, new Flags(Flags.Flag.DELETED), true);
                folderB.expunge();
            });

            // Session A has not received * 1 EXPUNGE yet: MSN 2 is still valid, MSN 3 is out of range
            Response[] fetch2 = doOkCommand(folderA, "FETCH 2 (FLAGS)");
            assertThat(((FetchResponse) fetch2[0]).getNumber()).isEqualTo(2);
            assertThat(fetch2).noneMatch(r -> r instanceof IMAPResponse && ((IMAPResponse) r).keyEquals("EXPUNGE"));

            Response[] fetch3 = doCommand(folderA, "FETCH 3 (FLAGS)");
            assertThat(fetch3[fetch3.length - 1].isBAD()).isTrue();

            // NOOP delivers * 1 EXPUNGE; now client-visible count is 1, so MSN 2 is out of range
            Response[] noop = doOkCommand(folderA, "NOOP");
            assertThat(noop).anyMatch(r -> r instanceof IMAPResponse && ((IMAPResponse) r).keyEquals("EXPUNGE"));
            Response[] fetch2AfterNoop = doCommand(folderA, "FETCH 2 (FLAGS)");
            assertThat(fetch2AfterNoop[fetch2AfterNoop.length - 1].isBAD()).isTrue();

            Response[] fetch1AfterNoop = doOkCommand(folderA, "FETCH 1 (FLAGS)");
            assertThat(fetch1AfterNoop).hasSize(2);
            assertThat(((FetchResponse) fetch1AfterNoop[0]).getNumber()).isEqualTo(1);
        });
    }

    @Test
    public void testGetMessageByUnknownUidInEmptyInbox() throws Exception {
        greenMail.setUser(USER, PASSWORD);

        withOpenInbox(greenMail.getImap(), USER, PASSWORD, Folder.READ_ONLY, folder -> {
            Message message = folder.getMessageByUID(666);
            assertThat(message).isNull();
        });
    }

    private String fetchBodySection(IMAPFolder folder, long uid, String section) throws MessagingException {
        return new String(fetchBodySectionBytes(folder, uid, section), StandardCharsets.US_ASCII);
    }

    private byte[] fetchBodySectionBytes(IMAPFolder folder, long uid, String section) throws MessagingException {
        Response[] ret = doOkCommand(folder, "UID FETCH " + uid + " (" + section + ")");
        BODY body = ((FetchResponse) ret[0]).getItem(BODY.class);
        assertThat(body).as("expected BODY item for %s", section).isNotNull();
        return body.getByteArray().getNewBytes();
    }
}
