/*
 * Copyright (c) 2014 Wael Chatila / Icegreen Technologies. All Rights Reserved.
 * This software is released under the Apache license 2.0
 */
package com.icegreen.greenmail.imap;

import com.icegreen.greenmail.imap.commands.SearchKey;
import com.icegreen.greenmail.junit.GreenMailRule;
import com.icegreen.greenmail.store.MailFolder;
import com.icegreen.greenmail.user.GreenMailUser;
import com.icegreen.greenmail.util.ServerSetupTest;
import jakarta.mail.Flags;
import jakarta.mail.Folder;
import jakarta.mail.Message;
import jakarta.mail.MessagingException;
import jakarta.mail.Session;
import jakarta.mail.Store;
import jakarta.mail.internet.InternetAddress;
import jakarta.mail.internet.MimeMessage;
import jakarta.mail.search.*;
import org.assertj.core.api.SoftAssertions;
import org.eclipse.angus.mail.iap.Response;
import org.eclipse.angus.mail.imap.IMAPFolder;
import org.junit.Rule;
import org.junit.Test;

import java.text.ParseException;
import java.text.SimpleDateFormat;
import java.util.Date;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * @author Wael Chatila
 * @since Jan 28, 2006
 */
public class ImapSearchTest {
    @Rule
    public final GreenMailRule greenMail = new GreenMailRule(ServerSetupTest.IMAP);

    @FunctionalInterface
    private interface SearchFixtureAction {
        void run(Folder imapFolder, Message[] messages, Flags fooFlags) throws Exception;
    }

    private void withSearchFixture(SearchFixtureAction action) throws Exception {
        GreenMailUser user = greenMail.setUser("to1@localhost", "pwd");
        assertThat(greenMail.getImap()).isNotNull();

        MailFolder folder = greenMail.getManagers().getImapHostManager().getFolder(user, "INBOX");
        Flags fooFlags = new Flags();
        fooFlags.add("foo");
        ImapSearchTestSupport.storeSearchTestMessages(
            greenMail.getImap().createSession(), folder, fooFlags, getSampleDate());

        try (final Store store = greenMail.getImap().createStore()) {
            store.connect("to1@localhost", "pwd");
            try (Folder imapFolder = store.getFolder("INBOX")) {
                imapFolder.open(Folder.READ_WRITE);

                Message[] allImapMessages = imapFolder.getMessages();
                assertThat(allImapMessages).hasSize(6);
                assertThat(allImapMessages[0].getFlags().contains(Flags.Flag.ANSWERED)).isTrue();
                for (int i = 0; i < allImapMessages.length; i++) {
                    assertThat(allImapMessages[i].getSubject()).startsWith("#" + i);
                }

                action.run(imapFolder, allImapMessages, fooFlags);
            }
        }
    }

    @Test
    public void testSearchBody() throws Exception {
        withSearchFixture((imapFolder, m, fooFlags) -> {
            Message[] imapMessages = imapFolder.search(new BodyTerm("tent"));
            assertThat(imapMessages).hasSize(m.length);

            imapMessages = imapFolder.search(new BodyTerm("tent#2"));
            assertThat(imapMessages).containsExactly(m[2]);

            imapMessages = imapFolder.search(new BodyTerm("from"));
            assertThat(imapMessages).isEmpty();
        });
    }

    @Test
    public void testSearchFlags() throws Exception {
        withSearchFixture((imapFolder, m, fooFlags) -> {
            Message[] imapMessages = imapFolder.search(new FlagTerm(new Flags(Flags.Flag.ANSWERED), true));
            assertThat(imapMessages).containsExactly(m[0]);

            imapMessages = imapFolder.search(new FlagTerm(fooFlags, true));
            assertThat(imapMessages).hasSize(1);
            assertThat(imapMessages[0].getFlags().contains("foo")).isTrue();

            imapMessages = imapFolder.search(new FlagTerm(fooFlags, false));
            assertThat(imapMessages).hasSize(5);
            assertThat(imapMessages[0].getFlags().contains(fooFlags)).isFalse();
            assertThat(imapMessages[1].getFlags().contains(fooFlags)).isFalse();
            assertThat(imapMessages[2].getFlags().contains(fooFlags)).isFalse();

            imapMessages = imapFolder.search(new NotTerm(new FlagTerm(fooFlags, true)));
            assertThat(imapMessages).hasSize(5);
            assertThat(imapMessages[0].getFlags().contains(fooFlags)).isFalse();
            assertThat(imapMessages[1].getFlags().contains(fooFlags)).isFalse();
            assertThat(imapMessages[2].getFlags().contains(fooFlags)).isFalse();
        });
    }

    @Test
    public void testSearchHeaderMessageId() throws Exception {
        withSearchFixture((imapFolder, m, fooFlags) -> {
            String id = m[0].getHeader("Message-ID")[0];
            assertThat(imapFolder.search(new HeaderTerm("Message-ID", id))).containsExactly(m[0]);

            id = m[1].getHeader("Message-ID")[0];
            assertThat(imapFolder.search(new HeaderTerm("Message-ID", id))).containsExactly(m[1]);
        });
    }

    @Test
    public void testSearchFromAndTo() throws Exception {
        withSearchFixture((imapFolder, m, fooFlags) -> {
            assertThat(imapFolder.search(new FromTerm(new InternetAddress("from2@localhost")))).containsExactly(m[0]);
            assertThat(imapFolder.search(new FromTerm(new InternetAddress("from3@localhost")))).containsExactly(m[1]);

            assertThat(imapFolder.search(new RecipientTerm(Message.RecipientType.TO, new InternetAddress("to2@localhost"))))
                .containsExactly(m[0]);

            Message[] to3 = imapFolder.search(new RecipientTerm(Message.RecipientType.TO, new InternetAddress("to3@localhost")));
            assertThat(to3).hasSize(3);
            assertThat(to3[0]).isEqualTo(m[1]);
        });
    }

    @Test
    public void testSearchSubjectAndUnicode() throws Exception {
        withSearchFixture((imapFolder, m, fooFlags) -> {
            Message[] imapMessages = imapFolder.search(new SubjectTerm("test0Search"));
            assertThat(imapMessages).hasSize(2);
            assertThat(imapMessages[0]).isSameAs(m[0]);

            imapMessages = imapFolder.search(new SubjectTerm("TeSt0Search")); // Case insensitive
            assertThat(imapMessages).hasSize(2);
            assertThat(imapMessages[0]).isSameAs(m[0]);

            imapMessages = imapFolder.search(new SubjectTerm("0S"));
            assertThat(imapMessages).hasSize(2);
            assertThat(imapMessages[0]).isSameAs(m[0]);

            assertThat(imapFolder.search(new SubjectTerm("not found"))).isEmpty();
            assertThat(imapFolder.search(new SubjectTerm("test"))).hasSize(2);

            final String pattern = "\u00e4\u03A0";
            imapMessages = imapFolder.search(new SubjectTerm(pattern));
            assertThat(imapMessages).hasSize(1);
            assertThat(imapMessages[0].getSubject()).contains(pattern);
        });
    }

    @Test
    public void testSearchOrAndAndTerms() throws Exception {
        withSearchFixture((imapFolder, m, fooFlags) -> {
            // OrTerm - Search Subject which contains test0Search OR nonexistent
            Message[] imapMessages = imapFolder.search(new OrTerm(new SubjectTerm("test0Search"), new SubjectTerm("nonexistent")));
            assertThat(imapMessages).hasSize(2);
            assertThat(imapMessages[0]).isSameAs(m[0]);

            // OrTerm : two matching sub terms
            imapMessages = imapFolder.search(new OrTerm(new SubjectTerm("foo"), new SubjectTerm("bar")));
            assertThat(imapMessages).hasSize(2);
            assertThat(imapMessages[0]).isSameAs(m[2]);
            assertThat(imapMessages[1]).isSameAs(m[3]);

            // OrTerm : no matching
            assertThat(imapFolder.search(new OrTerm(new SubjectTerm("nothing"), new SubjectTerm("nil")))).isEmpty();

            // AndTerm - Search Subject which contains test0Search AND test1Search
            imapMessages = imapFolder.search(new AndTerm(new SubjectTerm("test0Search"), new SubjectTerm("test1Search")));
            assertThat(imapMessages).hasSize(1);
            assertThat(imapMessages[0]).isSameAs(m[1]);
        });
    }

    @Test
    public void testSearchReceivedAndSentDateTerms() throws Exception {
        withSearchFixture((imapFolder, m, fooFlags) -> {
            testReceivedDateTerms(imapFolder, m);
            testSentDateTerms(imapFolder, m);
        });
    }

    @Test
    public void testSearchAddressFields() throws Exception {
        GreenMailUser user = greenMail.setUser("to@localhost", "pwd");
        MailFolder folder = greenMail.getManagers().getImapHostManager().getFolder(user, "INBOX");
        MimeMessage message = new MimeMessage(greenMail.getImap().createSession());
        message.setFrom(new InternetAddress("john.smith@example.com", "John Smith"));
        message.setRecipient(Message.RecipientType.TO, new InternetAddress("to@localhost", "To Name"));
        message.setRecipient(Message.RecipientType.CC, new InternetAddress("cc@localhost", "Copy Name"));
        message.setRecipient(Message.RecipientType.BCC, new InternetAddress("bcc@localhost", "Blind Copy"));
        message.setText("Hello");
        folder.store(message);

        try (final Store store = greenMail.getImap().createStore()) {
            store.connect("to@localhost", "pwd");
            IMAPFolder inbox = (IMAPFolder) store.getFolder("INBOX");
            inbox.open(Folder.READ_ONLY);

            SoftAssertions softly = new SoftAssertions();
            for (String criteria : new String[]{
                "FROM \"john.smith@example.com\"", "FROM \"smith\"", "FROM \"example.com\"",
                "FROM \"John Smith\"", "FROM \"SMITH\"",
                "TO \"to@localhost\"", "TO \"to\"", "TO \"localhost\"", "TO \"To Name\"", "TO \"TO@\"",
                "CC \"cc@localhost\"", "CC \"cc\"", "CC \"localhost\"", "CC \"Copy Name\"", "CC \"CC@\"",
                "BCC \"bcc@localhost\"", "BCC \"bcc\"", "BCC \"localhost\"", "BCC \"Blind Copy\"", "BCC \"BCC@\"",
                "TEXT \"smith\"", "HEADER From \"smith\""
            }) {
                assertSearchResponse(softly, inbox, criteria, "* SEARCH 1");
            }
            for (String criteria : new String[]{
                "FROM \"to@localhost\"", "TO \"smith\"", "CC \"bcc@localhost\"", "BCC \"to@localhost\""
            }) {
                assertSearchResponse(softly, inbox, criteria, "* SEARCH");
            }
            softly.assertAll();
        }
    }

    @Test
    public void testSearchFormattedAndEncodedAddressFields() throws Exception {
        GreenMailUser user = greenMail.setUser("to@localhost", "pwd");
        Session session = greenMail.getImap().createSession();
        MailFolder folder = greenMail.getManagers().getImapHostManager().getFolder(user, "INBOX");

        // 1: Non-ASCII RFC 2047 display name on From and To
        MimeMessage encoded = new MimeMessage(session);
        InternetAddress encodedFrom = new InternetAddress("mueller@example.com", "Müller", "UTF-8");
        InternetAddress encodedTo = new InternetAddress("to@localhost", "Empfänger", "UTF-8");
        encoded.setFrom(encodedFrom);
        encoded.setRecipient(Message.RecipientType.TO, encodedTo);
        encoded.setText("Hello");
        folder.store(encoded);

        // 2: Non-ASCII display name containing '.' (quoted encoded-word in InternetAddress.toString())
        MimeMessage encodedWithDot = new MimeMessage(session);
        InternetAddress dotFrom = new InternetAddress("dr.mueller@example.com", "Dr. Müller", "UTF-8");
        encodedWithDot.setFrom(dotFrom);
        encodedWithDot.setRecipient(Message.RecipientType.TO, new InternetAddress("to@localhost"));
        encodedWithDot.setText("Hello");
        folder.store(encodedWithDot);

        // 3: Bare address without display name and quoted display name on CC
        MimeMessage bareAndQuoted = new MimeMessage(session);
        bareAndQuoted.setHeader("From", "bare@example.com");
        bareAndQuoted.setHeader("To", "<angle@example.com>");
        bareAndQuoted.setHeader("Cc", "\"John Smith\" <john.smith@example.com>");
        bareAndQuoted.setText("Hello");
        folder.store(bareAndQuoted);

        // 4: Sender header only, no From header
        MimeMessage senderOnly = new MimeMessage(session);
        senderOnly.setHeader("Sender", "sender-only@example.com");
        senderOnly.setHeader("To", "to@localhost");
        senderOnly.setText("Hello");
        folder.store(senderOnly);

        try (final Store store = greenMail.getImap().createStore()) {
            store.connect("to@localhost", "pwd");
            IMAPFolder inbox = (IMAPFolder) store.getFolder("INBOX");
            inbox.open(Folder.READ_ONLY);
            Message[] m = inbox.getMessages();

            SoftAssertions softly = new SoftAssertions();
            softly.assertThat(inbox.search(new FromTerm(encodedFrom))).as("FromTerm non-ASCII").containsExactly(m[0]);
            softly.assertThat(inbox.search(new FromTerm(dotFrom))).as("FromTerm non-ASCII with dot").containsExactly(m[1]);
            softly.assertThat(inbox.search(new RecipientTerm(Message.RecipientType.TO, encodedTo)))
                .as("RecipientTerm non-ASCII").containsExactly(m[0]);
            softly.assertThat(inbox.search(new FromStringTerm("Müller <mueller@example.com>")))
                .as("FromStringTerm decoded display+addr").containsExactly(m[0]);
            softly.assertThat(inbox.search(new FromStringTerm("MÜLLER")))
                .as("FromStringTerm Unicode case-insensitive").containsExactly(m[0], m[1]);
            softly.assertThat(inbox.search(new FromStringTerm("Dr. Müller <dr.mueller@example.com>")))
                .as("FromStringTerm decoded display+addr with dot").containsExactly(m[1]);
            softly.assertThat(inbox.search(new FromStringTerm("<bare@example.com>")))
                .as("FromStringTerm angle-bracketed bare addr").containsExactly(m[2]);
            softly.assertThat(inbox.search(new RecipientStringTerm(Message.RecipientType.TO, "<angle@example.com>")))
                .as("RecipientStringTerm angle-bracketed header").containsExactly(m[2]);
            softly.assertThat(inbox.search(new RecipientStringTerm(Message.RecipientType.CC, "\"John Smith\" <john.smith@example.com>")))
                .as("RecipientStringTerm quoted display name").containsExactly(m[2]);
            softly.assertThat(inbox.search(new FromStringTerm("sender-only@example.com")))
                .as("FromStringTerm must not match Sender header").isEmpty();
            softly.assertAll();
        }
    }

    private void assertSearchResponse(SoftAssertions softly, IMAPFolder folder, String criteria, String expected)
            throws MessagingException {
        String command = "SEARCH " + criteria;
        Response[] responses = (Response[]) folder.doCommand(protocol -> protocol.command(command, null));
        Response completion = responses[responses.length - 1];
        softly.assertThat(completion.isOK()).as("%s returned %s", command, completion).isTrue();
        softly.assertThat(responses).as(command).extracting(response -> response.toString().trim()).contains(expected);
    }

    @Test
    public void testSearchLargerAndSmallerUseFetchedSize() throws Exception {
        GreenMailUser user = greenMail.setUser("to1@localhost", "pwd");
        Session session = greenMail.getImap().createSession();
        MailFolder folder = greenMail.getManagers().getImapHostManager().getFolder(user, "INBOX");
        ImapSearchTestSupport.storeMessage(session, folder, "to1@localhost", "from@localhost", "small", "content");
        ImapSearchTestSupport.storeMessage(session, folder, "to1@localhost", "from@localhost", "large", "content".repeat(100));

        try (final Store store = greenMail.getImap().createStore()) {
            store.connect("to1@localhost", "pwd");
            Folder inbox = store.getFolder("INBOX");
            inbox.open(Folder.READ_ONLY);
            Message[] m = inbox.getMessages();
            int small = m[0].getSize(); // FETCH RFC822.SIZE
            int large = m[1].getSize();

            assertThat(inbox.search(new SizeTerm(ComparisonTerm.GT, small - 1))).containsExactly(m[0], m[1]);
            assertThat(inbox.search(new SizeTerm(ComparisonTerm.GT, small))).containsExactly(m[1]);
            assertThat(inbox.search(new SizeTerm(ComparisonTerm.GT, large))).isEmpty();
            assertThat(inbox.search(new SizeTerm(ComparisonTerm.LT, small))).isEmpty();
            assertThat(inbox.search(new SizeTerm(ComparisonTerm.LT, large))).containsExactly(m[0]);
            assertThat(inbox.search(new SizeTerm(ComparisonTerm.LT, large + 1))).containsExactly(m[0], m[1]);
        }
    }

    @Test
    public void testSearchIssue319() throws Exception {
        String from = "from@localhost";
        String to = from;
        String subject = "Greenmail";
        String content = "Hello";

        // Setup test emails
        GreenMailUser user = greenMail.setUser(to, "pwd");
        Session session = greenMail.getImap().createSession();
        MailFolder folder = greenMail.getManagers().getImapHostManager().getFolder(user, "INBOX");
        ImapSearchTestSupport.storeMessage(session, folder, to, from, subject, content); // Match
        ImapSearchTestSupport.storeMessage(session, folder, to, from, subject, content); // Match
        ImapSearchTestSupport.storeMessage(session, folder, to, from, "No-match", content); // No match
        ImapSearchTestSupport.storeMessage(session, folder, "otheraddress@localhost", "otheraddress@localhost", subject, content); // No match
        assertThat(folder.getMessageCount()).isEqualTo(4);

        // Run search test
        try (final Store store = greenMail.getImap().createStore()) {
            store.connect(to, "pwd");
            Folder inbox = store.getFolder("INBOX");
            inbox.open(Folder.READ_ONLY);

            SearchTerm fromTerm = new FromStringTerm(from);
            SearchTerm toTerm = new RecipientStringTerm(Message.RecipientType.TO, from);

            AndTerm and = new AndTerm(new SubjectTerm(subject),
                new OrTerm(toTerm, fromTerm));

            Message[] messages = inbox.search(and);
            assertThat(messages).hasSize(2);
        }
    }

    @Test
    public void testSearchUsesSenderCalendarDate() throws Exception {
        GreenMailUser user = greenMail.setUser("to1@localhost", "pwd");
        Session session = greenMail.getImap().createSession();
        MailFolder folder = greenMail.getManagers().getImapHostManager().getFolder(user, "INBOX");
        String[] dates = {
            "Tue, 5 Jan 2010 00:30:00 +0700",
            "Mon, 4 Jan 2010 23:30:00 -0800",
            "Tue, 5 Jan 2010 12:00:00 +0000"
        };
        for (String date : dates) {
            MimeMessage message = new MimeMessage(session);
            message.setHeader("Date", date);
            message.setText("content");
            folder.store(message);
        }

        try (Store store = greenMail.getImap().createStore()) {
            store.connect("to1@localhost", "pwd");
            IMAPFolder inbox = (IMAPFolder) store.getFolder("INBOX");
            inbox.open(Folder.READ_ONLY);
            Message[] m = inbox.getMessages();
            Date day = getSampleDate(5);
            SoftAssertions softly = new SoftAssertions();
            softly.assertThat(inbox.search(new SentDateTerm(ComparisonTerm.EQ, day)))
                .as("SENTON").containsExactlyInAnyOrder(m[0], m[2]);
            softly.assertThat(inbox.search(new SentDateTerm(ComparisonTerm.GE, day)))
                .as("SENTSINCE").containsExactlyInAnyOrder(m[0], m[2]);
            softly.assertThat(inbox.search(new SentDateTerm(ComparisonTerm.LT, day)))
                .as("SENTBEFORE").containsExactly(m[1]);
            assertSearchResponse(softly, inbox, "SENTON 5-Jan-2010", "* SEARCH 1 3");
            assertSearchResponse(softly, inbox, "SENTSINCE 5-Jan-2010", "* SEARCH 1 3");
            assertSearchResponse(softly, inbox, "SENTBEFORE 5-Jan-2010", "* SEARCH 2");
            assertSearchResponse(softly, inbox, "NOT SENTON 5-Jan-2010", "* SEARCH 2");
            softly.assertAll();
        }
    }

    @Test
    public void testSearchOnMatchesWholeDay() throws Exception {
        GreenMailUser user = greenMail.setUser("to1@localhost", "pwd");
        Session session = greenMail.getImap().createSession();
        MailFolder folder = greenMail.getManagers().getImapHostManager().getFolder(user, "INBOX");

        SimpleDateFormat format = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss");
        // Use distinct days for receivedDate (around Jan 2) and sentDate (around Jan 5)
        // so ON and SENTON are verified independently for non-midnight timestamps.
        String[][] dates = {
            {"2010-01-01 23:59:59", "2010-01-04 23:59:59"},
            {"2010-01-02 00:00:00", "2010-01-05 00:00:00"},
            {"2010-01-02 15:30:00", "2010-01-05 15:30:00"},
            {"2010-01-02 23:59:59", "2010-01-05 23:59:59"},
            {"2010-01-03 00:00:00", "2010-01-06 00:00:00"}
        };
        for (String[] pair : dates) {
            MimeMessage message = new MimeMessage(session);
            message.setSubject(pair[0] + " / " + pair[1]);
            message.setText("content");
            message.setSentDate(format.parse(pair[1]));
            folder.appendMessage(message, new Flags(), format.parse(pair[0]));
        }

        try (final Store store = greenMail.getImap().createStore()) {
            store.connect("to1@localhost", "pwd");
            IMAPFolder inbox = (IMAPFolder) store.getFolder("INBOX");
            inbox.open(Folder.READ_ONLY);
            Message[] m = inbox.getMessages();

            // SEARCH ON and SEARCH SENTON (including cross-checks against the other key's day)
            testDateTerm(inbox, new ReceivedDateTerm(ComparisonTerm.EQ, getSampleDate(2)), m[1], m[2], m[3]);
            testDateTerm(inbox, new ReceivedDateTerm(ComparisonTerm.EQ, getSampleDate(5)));
            testDateTerm(inbox, new SentDateTerm(ComparisonTerm.EQ, getSampleDate(5)), m[1], m[2], m[3]);
            testDateTerm(inbox, new SentDateTerm(ComparisonTerm.EQ, getSampleDate(2)));

            // SEARCH NOT ON and SEARCH NOT SENTON
            testDateTerm(inbox, new ReceivedDateTerm(ComparisonTerm.NE, getSampleDate(2)), m[0], m[4]);
            testDateTerm(inbox, new SentDateTerm(ComparisonTerm.NE, getSampleDate(5)), m[0], m[4]);

            // GT and LE (translated by Jakarta Mail using ON / SENTON)
            testDateTerm(inbox, new ReceivedDateTerm(ComparisonTerm.GT, getSampleDate(2)), m[4]);
            testDateTerm(inbox, new ReceivedDateTerm(ComparisonTerm.LE, getSampleDate(2)), m[0], m[1], m[2], m[3]);
            testDateTerm(inbox, new SentDateTerm(ComparisonTerm.GT, getSampleDate(5)), m[4]);
            testDateTerm(inbox, new SentDateTerm(ComparisonTerm.LE, getSampleDate(5)), m[0], m[1], m[2], m[3]);

            // Direct protocol-level SEARCH commands
            SoftAssertions softly = new SoftAssertions();
            assertSearchResponse(softly, inbox, "ON 2-Jan-2010", "* SEARCH 2 3 4");
            assertSearchResponse(softly, inbox, "ON 5-Jan-2010", "* SEARCH");
            assertSearchResponse(softly, inbox, "NOT ON 2-Jan-2010", "* SEARCH 1 5");
            assertSearchResponse(softly, inbox, "SENTON 5-Jan-2010", "* SEARCH 2 3 4");
            assertSearchResponse(softly, inbox, "SENTON 2-Jan-2010", "* SEARCH");
            assertSearchResponse(softly, inbox, "NOT SENTON 5-Jan-2010", "* SEARCH 1 5");
            softly.assertAll();
        }
    }

    private void testSentDateTerms(Folder imapFolder, Message... m) throws Exception {
        // m0.sentDate : now()
        // m1.sentDate : now()
        // m2.sentDate : now()
        // m3.sentDate : now()
        // m4.sentDate : now()
        // m5.sentDate : Fri Jan 01 00:00:00 CET 2010

        final Date sampleDate = getSampleDate(); // Fri Jan 01 00:00:00 CET 2010

        //greater equals, returns all
        testDateTerm(imapFolder, new SentDateTerm(ComparisonTerm.GE, sampleDate), m);
        //greater than, does not return sample sent mail m5
        testDateTerm(imapFolder, new SentDateTerm(ComparisonTerm.GT, sampleDate), m[0], m[1],m[2],m[3],m[4]);
        //equals, only returns sample mail
        testDateTerm(imapFolder, new SentDateTerm(ComparisonTerm.EQ, sampleDate), m[5]);
        //not equals, does not return sample mail, but all other mails
        testDateTerm(imapFolder, new SentDateTerm(ComparisonTerm.NE, sampleDate), m[0], m[1], m[2], m[3], m[4]);
        //less than (sample mail + 1 day), only returns sample mail
        testDateTerm(imapFolder, new SentDateTerm(ComparisonTerm.LT, getSampleDate(2)), m[5]);
        //less equal
        testDateTerm(imapFolder, new SentDateTerm(ComparisonTerm.LE, getSampleDate(2)), m[5]);
    }

    private void testReceivedDateTerms(Folder imapFolder, Message... m) throws Exception {
        //greater equals, returns all
        testDateTerm(imapFolder, new ReceivedDateTerm(ComparisonTerm.GE, getSampleDate()), m[0], m[1], m[2], m[3], m[4], m[5]);
        //greater than, does not return received sample mail
        testDateTerm(imapFolder, new ReceivedDateTerm(ComparisonTerm.GT, getSampleDate()), m[0], m[1], m[2], m[3], m[5]);
        //equals, only returns sample mail
        testDateTerm(imapFolder, new ReceivedDateTerm(ComparisonTerm.EQ, getSampleDate()), m[4]);
        //not equals, does not return sample mail
        testDateTerm(imapFolder, new ReceivedDateTerm(ComparisonTerm.NE, getSampleDate()), m[0], m[1], m[2], m[3], m[5]);
        //less than (sample mail + 1 day), only returns sample mail
        testDateTerm(imapFolder, new ReceivedDateTerm(ComparisonTerm.LT, getSampleDate(2)), m[4]);
        //less equal
        testDateTerm(imapFolder, new ReceivedDateTerm(ComparisonTerm.LE, getSampleDate(2)), m[4]);
    }

    @Test
    public void testUnsupportedSearchThrowsIllegalArgumentException() {
        assertThatThrownBy(() -> SearchKey.valueOf("SENTDATE"))
            .isInstanceOf(IllegalArgumentException.class);
    }

    private Date getSampleDate(int day) {
        try {
            return new SimpleDateFormat("yyyy-MM-dd").parse("2010-01-" + day);
        } catch (ParseException e) {
            throw new IllegalStateException("Can not parse date", e);
        }
    }

    private Date getSampleDate() {
        return getSampleDate(1);
    }

    private void testDateTerm(Folder imapFolder, DateTerm term, Message... expectedResults) throws Exception {
        Message[] imapMessages = imapFolder.search(term);
        assertThat(imapMessages).hasSameSizeAs(expectedResults);
        for (int i = 0; i < expectedResults.length; i++) {
            assertThat(imapMessages[i]).isSameAs(expectedResults[i]);
        }
    }
}
