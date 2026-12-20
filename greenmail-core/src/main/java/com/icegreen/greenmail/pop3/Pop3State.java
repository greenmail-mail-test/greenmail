/*
 * Copyright (c) 2014 Wael Chatila / Icegreen Technologies. All Rights Reserved.
 * This software is released under the Apache license 2.0
 * This file has been used and modified.
 * Original file can be found on http://foedus.sourceforge.net
 */
package com.icegreen.greenmail.pop3;

import com.icegreen.greenmail.imap.ImapHostManager;
import com.icegreen.greenmail.imap.commands.IdRange;
import com.icegreen.greenmail.store.FolderException;
import com.icegreen.greenmail.store.MailFolder;
import com.icegreen.greenmail.store.StoredMessage;
import com.icegreen.greenmail.user.GreenMailUser;
import com.icegreen.greenmail.user.NoSuchUserException;
import com.icegreen.greenmail.user.UserException;
import com.icegreen.greenmail.user.UserManager;
import jakarta.mail.Flags;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;


public class Pop3State {
    private static final Set<MailFolder> LOCKED_MAILDROPS =
        Collections.synchronizedSet(Collections.newSetFromMap(new IdentityHashMap<>()));

    private final UserManager manager;
    private GreenMailUser user;
    private MailFolder inbox;
    private MailFolder lockedInbox;
    private final ImapHostManager imapHostManager;
    private List<StoredMessage> sessionMessages = Collections.emptyList();
    private final Set<Long> deletedMessageUids = new HashSet<>();

    public Pop3State(UserManager manager) {
        this.manager = manager;
        this.imapHostManager = manager.getImapHostManager();
    }

    public GreenMailUser getUser() {
        return user;
    }

    public GreenMailUser getUser(String username) throws UserException {
        GreenMailUser foundUser = manager.getUser(username);
        if (null == foundUser) {
            throw new NoSuchUserException("User <" + username + "> doesn't exist");
        }
        return foundUser;
    }

    public void setUser(GreenMailUser user) {
        this.user = user;
    }

    public boolean isAuthenticated() {
        return inbox != null;
    }

    public boolean isAuthRequired() {
        return manager.isAuthRequired();
    }

    public void authenticate(String pass)
            throws UserException, FolderException {
        if (user == null) {
            throw new UserException("No user selected");
        }

        if (manager.isAuthRequired()) {
            user.authenticate(pass);
        }
        MailFolder userInbox = imapHostManager.getInbox(user);
        if (userInbox != null) {
            if (!LOCKED_MAILDROPS.add(userInbox)) {
                throw new MaildropLockedException("Maildrop already locked");
            }
            try {
                synchronized (this) {
                    lockedInbox = userInbox;
                }
                sessionMessages = Collections.unmodifiableList(userInbox.getMessages());
            } catch (RuntimeException e) {
                releaseLock();
                throw e;
            }
        } else {
            sessionMessages = Collections.emptyList();
        }
        inbox = userInbox;
    }

    /**
     * Releases the exclusive maildrop lock held by this session, if any (RFC 1939 §§4, 6).
     */
    public synchronized void releaseLock() {
        if (lockedInbox != null) {
            LOCKED_MAILDROPS.remove(lockedInbox);
            lockedInbox = null;
        }
    }

    public MailFolder getFolder() {
        return inbox;
    }

    /**
     * Returns the immutable snapshot of messages captured when this session entered TRANSACTION state
     * (RFC 1939 §§5, 8).
     *
     * @return immutable list of messages in 1-based MSN order for this session
     */
    public List<StoredMessage> getMessages() {
        return sessionMessages;
    }

    /**
     * Checks whether the given message has been marked as deleted in this POP3 session.
     *
     * @param message the stored message
     * @return {@code true} if marked for deletion in this session
     */
    public boolean isDeleted(StoredMessage message) {
        return message != null && deletedMessageUids.contains(message.getUid());
    }

    /**
     * Marks the given message for deletion in this POP3 session without modifying shared folder flags.
     *
     * @param message the stored message
     * @return {@code true} if newly marked, or {@code false} if already marked in this session
     */
    public boolean markDeleted(StoredMessage message) {
        return deletedMessageUids.add(message.getUid());
    }

    /**
     * Unmarks all messages marked as deleted in this POP3 session (RFC 1939 §5 RSET).
     *
     * @return number of messages unmarked
     */
    public int resetDeleted() {
        int count = deletedMessageUids.size();
        deletedMessageUids.clear();
        return count;
    }

    /**
     * Returns the messages in this session's snapshot that have not been marked as deleted.
     *
     * @return non-deleted messages for this session
     */
    public List<StoredMessage> getNonDeletedMessages() {
        List<StoredMessage> nonDeleted = new ArrayList<>();
        for (StoredMessage msg : sessionMessages) {
            if (!isDeleted(msg)) {
                nonDeleted.add(msg);
            }
        }
        return nonDeleted;
    }

    /**
     * Permanently removes only the messages marked as deleted in this POP3 session (RFC 1939 §6 UPDATE state).
     */
    public void expungeDeleted() {
        if (inbox == null || deletedMessageUids.isEmpty()) {
            return;
        }
        List<IdRange> ranges = new ArrayList<>(deletedMessageUids.size());
        for (Long uid : deletedMessageUids) {
            StoredMessage msg = inbox.getMessage(uid);
            if (msg != null) {
                msg.setFlag(Flags.Flag.DELETED, true);
                ranges.add(new IdRange(uid));
            }
        }
        deletedMessageUids.clear();
        if (!ranges.isEmpty()) {
            inbox.expunge(ranges.toArray(new IdRange[0]));
        }
    }

    public GreenMailUser findOrCreateUser(String username) throws UserException {
        GreenMailUser existing = manager.getUser(username);
        if (existing != null) {
            return existing;
        }
        if (!manager.isAuthRequired()) {
            return manager.getOrCreateUser(username, username, username);
        }
        throw new UserException("Unable to find or create user '" + username + "'");
    }

}
