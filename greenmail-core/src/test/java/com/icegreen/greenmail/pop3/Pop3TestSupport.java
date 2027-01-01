package com.icegreen.greenmail.pop3;

import com.icegreen.greenmail.imap.ImapHostManagerImpl;
import com.icegreen.greenmail.junit.GreenMailRule;
import com.icegreen.greenmail.store.InMemoryStore;
import com.icegreen.greenmail.store.MailFolder;
import com.icegreen.greenmail.user.GreenMailUser;
import com.icegreen.greenmail.user.UserManager;
import com.icegreen.greenmail.util.GreenMailUtil;

/**
 * Shared test helpers for POP3 protocol and handler tests.
 */
final class Pop3TestSupport {
    private Pop3TestSupport() {
    }

    /**
     * Stores one or more raw RFC 5322 messages directly into {@code user}'s {@code INBOX}
     * and returns the {@link MailFolder}.
     */
    static MailFolder deliverMessages(GreenMailRule greenMail, GreenMailUser user, String... rawMessages)
            throws Exception {
        MailFolder inbox = greenMail.getManagers().getImapHostManager().getFolder(user, "INBOX");
        for (String raw : rawMessages) {
            inbox.store(GreenMailUtil.newMimeMessage(raw));
        }
        return inbox;
    }

    /**
     * Stores {@code count} simple raw RFC 5322 text messages into {@code user}'s {@code INBOX}
     * and returns the {@link MailFolder}.
     */
    static MailFolder deliverTextMessages(GreenMailRule greenMail, GreenMailUser user, int count) throws Exception {
        String[] rawMessages = new String[count];
        for (int i = 1; i <= count; i++) {
            rawMessages[i - 1] = "Subject: msg-" + i + "\r\nFrom: from@localhost\r\n\r\nbody-" + i + "\r\n";
        }
        return deliverMessages(greenMail, user, rawMessages);
    }

    /**
     * Creates a standalone in-memory {@link UserManager} backed by an {@link ImapHostManagerImpl}.
     */
    static UserManager createUserManager() {
        return new UserManager(new ImapHostManagerImpl(new InMemoryStore()));
    }
}
