/*
 * Copyright (c) 2014 Wael Chatila / Icegreen Technologies. All Rights Reserved.
 * This software is released under the Apache license 2.0
 */
package com.icegreen.greenmail;

import com.icegreen.greenmail.imap.ImapHostManager;
import com.icegreen.greenmail.imap.ImapHostManagerImpl;
import com.icegreen.greenmail.smtp.SmtpManager;
import com.icegreen.greenmail.store.InMemoryStore;
import com.icegreen.greenmail.user.UserManager;

/**
 * Container holding the shared protocol managers (IMAP host, user, and SMTP managers) for a GreenMail instance.
 *
 * @author Wael Chatila
 * @since Jan 27, 2006
 */
public class Managers {
    private final ImapHostManager imapHostManager = new ImapHostManagerImpl(new InMemoryStore());
    private final UserManager userManager = new UserManager(imapHostManager);
    private final SmtpManager smtpManager = new SmtpManager(imapHostManager, userManager);

    /**
     * Creates a new set of protocol managers backed by an {@link InMemoryStore}.
     */
    public Managers() {
    }

    /**
     * Gets the SMTP manager.
     *
     * @return the SMTP manager
     */
    public SmtpManager getSmtpManager() {
        return smtpManager;
    }

    /**
     * Gets the user manager.
     *
     * @return the user manager
     */
    public UserManager getUserManager() {
        return userManager;
    }

    /**
     * Gets the IMAP host manager.
     *
     * @return the IMAP host manager
     */
    public ImapHostManager getImapHostManager() {
        return imapHostManager;
    }
}
