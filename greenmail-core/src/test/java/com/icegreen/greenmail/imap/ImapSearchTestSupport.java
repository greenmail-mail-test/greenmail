package com.icegreen.greenmail.imap;

import com.icegreen.greenmail.store.MailFolder;
import jakarta.mail.Address;
import jakarta.mail.Flags;
import jakarta.mail.Message;
import jakarta.mail.MessagingException;
import jakarta.mail.Session;
import jakarta.mail.internet.InternetAddress;
import jakarta.mail.internet.MimeMessage;

import java.util.Date;

/**
 * Shared fixture helpers for seeding IMAP messages in search, sort, and subject tests.
 */
final class ImapSearchTestSupport {

    private ImapSearchTestSupport() {
    }

    /**
     * Stores a single text message with the given headers directly into {@code folder}.
     */
    static void storeMessage(Session session, MailFolder folder, String to, String from,
                             String subject, String content) throws Exception {
        MimeMessage message = new MimeMessage(session);
        message.setSubject(subject);
        message.setText(content);
        message.setFrom(new InternetAddress(from));
        message.setRecipient(Message.RecipientType.TO, new InternetAddress(to));
        folder.store(message);
    }

    /**
     * Stores a single message with the standard {@code to1/to2}, {@code cc1/cc2}, {@code bcc1/bcc2}
     * recipients and {@code from2@localhost} sender.
     */
    static void storeMessageWithStandardRecipients(Session session, MailFolder folder,
                                                   String subject, String text) throws Exception {
        MimeMessage message = new MimeMessage(session);
        message.setSubject(subject);
        message.setText(text);
        setRecipients(message, Message.RecipientType.TO, "to", 1, 2);
        setRecipients(message, Message.RecipientType.CC, "cc", 1, 2);
        setRecipients(message, Message.RecipientType.BCC, "bcc", 1, 2);
        message.setFrom(new InternetAddress("from2@localhost"));
        folder.store(message);
    }

    /**
     * Stores the standard 6-message IMAP search test dataset into {@code folder}.
     */
    static void storeSearchTestMessages(Session session, MailFolder folder, Flags flags,
                                        Date sampleDate) throws Exception {
        MimeMessage message0 = new MimeMessage(session);
        message0.setSubject("#0 test0Search");
        message0.setText("content#0");
        setRecipients(message0, Message.RecipientType.TO, "to", 1, 2);
        setRecipients(message0, Message.RecipientType.CC, "cc", 1, 2);
        setRecipients(message0, Message.RecipientType.BCC, "bcc", 1, 2);
        message0.setFrom(new InternetAddress("from2@localhost"));
        message0.setFlag(Flags.Flag.ANSWERED, true);
        message0.setFlags(flags, true);
        folder.store(message0);

        MimeMessage message1 = new MimeMessage(session);
        message1.setSubject("#1 test0Search test1Search \u00c4\u00e4\u03A0", "UTF-8");
        message1.setText("content#1 \u00c4\u00e4\u03A0", "UTF-8");
        setRecipients(message1, Message.RecipientType.TO, "to", 1, 3);
        setRecipients(message1, Message.RecipientType.CC, "cc", 1, 3);
        setRecipients(message1, Message.RecipientType.BCC, "bcc", 1, 3);
        message1.setFrom(new InternetAddress("from3@localhost"));
        message1.setFlag(Flags.Flag.ANSWERED, false);
        folder.store(message1);

        MimeMessage message2 = new MimeMessage(session);
        message2.setSubject("#2 OR search : foo");
        message2.setText("content#2 foo");
        setRecipients(message2, Message.RecipientType.TO, "to", 3);
        setRecipients(message2, Message.RecipientType.CC, "cc", 4);
        setRecipients(message2, Message.RecipientType.BCC, "bcc", 5);
        message2.setFrom(new InternetAddress("from4@localhost"));
        message2.setFlag(Flags.Flag.ANSWERED, false);
        message2.setFlags(flags, false);
        folder.store(message2);

        MimeMessage message3 = new MimeMessage(session);
        message3.setSubject("#3 OR search : bar");
        message3.setText("content#3 bar");
        setRecipients(message3, Message.RecipientType.TO, "to", 3);
        setRecipients(message3, Message.RecipientType.CC, "cc", 4);
        setRecipients(message3, Message.RecipientType.BCC, "bcc", 5);
        message3.setFrom(new InternetAddress("from5@localhost"));
        message3.setFlag(Flags.Flag.ANSWERED, false);
        message3.setFlags(flags, false);
        folder.store(message3);

        MimeMessage message4 = new MimeMessage(session);
        message4.setSubject("#4 with received date");
        message4.setText("content#4 received date");
        folder.appendMessage(message4, new Flags(), sampleDate);

        MimeMessage message5 = new MimeMessage(session);
        message5.setSubject("#5 with sent date");
        message5.setText("content#5 sent date");
        message5.setSentDate(sampleDate);
        folder.store(message5);
    }

    /**
     * Stores the standard 2-message IMAP sort test dataset into {@code folder}.
     */
    static void storeSortTestMessages(Session session, MailFolder folder, Flags flags) throws Exception {
        MimeMessage message1 = new MimeMessage(session);
        message1.setSubject("Re: testB");
        message1.setText("content");
        setRecipients(message1, Message.RecipientType.TO, "to", 1, 2);
        setRecipients(message1, Message.RecipientType.CC, "cc", 1, 2);
        setRecipients(message1, Message.RecipientType.BCC, "bcc", 1, 2);
        message1.setFrom(new InternetAddress("from2@localhost"));
        message1.setFlag(Flags.Flag.ANSWERED, true);
        message1.setFlags(flags, true);
        folder.store(message1);

        MimeMessage message2 = new MimeMessage(session);
        message2.setSubject("testA");
        message2.setText("content");
        setRecipients(message2, Message.RecipientType.TO, "to", 2, 3);
        setRecipients(message2, Message.RecipientType.CC, "cc", 2, 3);
        setRecipients(message2, Message.RecipientType.BCC, "bcc", 2, 3);
        message2.setFrom(new InternetAddress("from3@localhost"));
        message2.setFlag(Flags.Flag.ANSWERED, false);
        folder.store(message2);
    }

    /**
     * Sets recipients of the given type using addresses {@code <prefix><index>@localhost}.
     */
    static void setRecipients(MimeMessage message, Message.RecipientType recipientType,
                              String prefix, int... indexes) throws MessagingException {
        Address[] addresses = new InternetAddress[indexes.length];
        for (int i = 0; i < indexes.length; i++) {
            addresses[i] = new InternetAddress(prefix + indexes[i] + "@localhost");
        }
        message.setRecipients(recipientType, addresses);
    }
}
