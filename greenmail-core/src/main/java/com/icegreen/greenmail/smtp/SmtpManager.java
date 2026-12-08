/*
 * Copyright (c) 2014 Wael Chatila / Icegreen Technologies. All Rights Reserved.
 * This software is released under the Apache license 2.0
 * This file has been used and modified.
 * Original file can be found on http://foedus.sourceforge.net
 */
package com.icegreen.greenmail.smtp;


import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;
import java.util.concurrent.CountDownLatch;

import com.icegreen.greenmail.imap.ImapHostManager;
import com.icegreen.greenmail.mail.MailAddress;
import com.icegreen.greenmail.mail.MovingMessage;
import com.icegreen.greenmail.user.UserManager;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;


public class SmtpManager {
    protected static final Logger log = LoggerFactory.getLogger(SmtpManager.class);

    final Incoming incomingQueue;
    final UserManager userManager;
    private final ImapHostManager imapHostManager;
    final List<CountDownLatch> notifyList;

    public SmtpManager(ImapHostManager imapHostManager, UserManager userManager) {
        this.imapHostManager = imapHostManager;
        this.userManager = userManager;
        incomingQueue = new Incoming();
        notifyList = Collections.synchronizedList(new ArrayList<>());
    }


    /**
     * Checks whether the given reverse-path sender is acceptable.
     *
     * @param state  the current SMTP session state
     * @param sender the reverse-path address, or {@code null} for the null reverse-path ({@code MAIL FROM:<>})
     * @return {@code null} if accepted, or an SMTP error reply line
     */
    public String checkSender(SmtpState state, MailAddress sender) {
        //always ok
        return null;
    }

    public String checkRecipient(SmtpState state, MailAddress rcpt) {
        // todo?
//        MailAddress sender = state.getMessage().getReturnPath();
        return null;
    }

    public String checkData(SmtpState state) {
        return null;
    }

    public synchronized void send(SmtpState state) {
        int delivered = 0;
        IllegalStateException firstFailure = null;
        MovingMessage msg = state.getMessage();
        try {
            for (MailAddress address : msg.getToAddresses()) {
                try {
                    incomingQueue.handle(msg, address);
                    delivered++;
                } catch (IllegalStateException e) {
                    log.error("Can not deliver message {} to {}", msg, address, e);
                    if (firstFailure == null) {
                        firstFailure = e;
                    } else {
                        firstFailure.addSuppressed(e);
                    }
                }
            }
        } finally {
            if (delivered > 0) {
                notifyWaiters(delivered);
            }
        }
        if (delivered == 0 && firstFailure != null) {
            throw firstFailure;
        }
    }

    private void notifyWaiters(int deliveredCount) {
        Iterator<CountDownLatch> it = notifyList.iterator();
        while (it.hasNext()) {
            CountDownLatch latch = it.next();
            for (int i = 0; i < deliveredCount && latch.getCount() > 0; i++) {
                latch.countDown();
            }
            if (latch.getCount() == 0) {
                it.remove();
            }
        }
    }

    /**
     * Creates a latch that counts down to zero once at least {@code emailCount} messages
     * have been stored.
     *
     * @param emailCount the total number of stored emails to wait for
     * @return a {@link CountDownLatch} (already at {@code 0} if enough emails have arrived)
     */
    public synchronized CountDownLatch createAndAddNewWaitObject(int emailCount) {
        final int existingCount = imapHostManager.getAllMessages().size();
        if (existingCount >= emailCount) {
            return new CountDownLatch(0); // Requires no count down, therefore not added to notification list
        }
        CountDownLatch latch = new CountDownLatch(emailCount - existingCount);
        notifyList.add(latch);
        return latch;
    }

    /**
     * Removes a previously registered wait latch (for example after a wait times out).
     *
     * @param latch the latch to remove
     */
    public synchronized void removeWaitObject(CountDownLatch latch) {
        if (latch != null) {
            notifyList.remove(latch);
        }
    }

    //~----------------------------------------------------------------------------------------------------------------


    private class Incoming {
        public void enqueue(MovingMessage msg) {
            for (MailAddress address : msg.getToAddresses()) {
                handle(msg, address);
            }
        }

        void handle(MovingMessage msg, MailAddress mailAddress) {
            try {
                userManager.deliver(msg, mailAddress);
            } catch (Exception e) {
                throw new IllegalStateException("Can not deliver message " + msg + " to " + mailAddress, e);
            }
        }
    }

    public UserManager getUserManager() {
        return userManager;
    }
}
