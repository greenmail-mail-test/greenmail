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
import jakarta.mail.MessagingException;
import jakarta.mail.internet.MimeMessage;

import java.io.IOException;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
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
    // Per-session POP3 octet size cache for sessionMessages; kept across DELE/RSET and cleared on
    // re-authentication (not cleared in expungeDeleted/releaseLock, as Pop3State is discarded on quit/disconnect).
    private final Map<StoredMessage, Long> messageOctetSizes = new IdentityHashMap<>();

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
        if (userInbox == null) {
            throw new FolderException("No inbox found for user '" + user.getLogin() + "'");
        }
        if (!LOCKED_MAILDROPS.add(userInbox)) {
            throw new MaildropLockedException("Maildrop already locked");
        }
        try {
            synchronized (this) {
                lockedInbox = userInbox;
            }
            sessionMessages = Collections.unmodifiableList(userInbox.getMessages());
            messageOctetSizes.clear();
        } catch (RuntimeException e) {
            releaseLock();
            throw e;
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
        for (StoredMessage msg : getMessages()) {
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

    /**
     * Returns the exact POP3 octet size of the given message as transmitted by {@code RETR} after
     * CRLF normalization and excluding byte-stuffed termination octets (RFC 1939 §§5, 11).
     * Results are cached per session snapshot.
     *
     * @param message the stored message
     * @return exact POP3 message size in octets
     * @throws IOException        if serializing the message fails
     * @throws MessagingException if serializing the message fails
     */
    public long getMessageSize(StoredMessage message) throws IOException, MessagingException {
        Long cached = messageOctetSizes.get(message);
        if (cached != null) {
            return cached;
        }
        long size = computeMessageOctetSize(message.getMimeMessage());
        messageOctetSizes.put(message, size);
        return size;
    }

    /**
     * Computes the exact POP3 octet size of a {@link MimeMessage} per RFC 1939 §11:
     * every line break ({@code \r\n}, bare {@code \n}, bare {@code \r}) is counted as 2 octets
     * ({@code CRLF}), a non-empty message without a trailing line break includes the trailing
     * {@code CRLF} appended before the terminating {@code .} line, and byte-stuffed leading
     * {@code '.'} octets are not counted twice.
     *
     * @param message the MIME message
     * @return exact POP3 message size in octets
     * @throws IOException        if writing the message fails
     * @throws MessagingException if serializing the message fails
     */
    public static long computeMessageOctetSize(MimeMessage message) throws IOException, MessagingException {
        Pop3OctetCountOutputStream out = new Pop3OctetCountOutputStream();
        message.writeTo(out);
        return out.getOctetCount();
    }

    private static final class Pop3OctetCountOutputStream extends OutputStream {
        private long octets;
        private boolean pendingCr;
        private boolean atLineStart = true;
        private boolean anyByteWritten;

        @Override
        public void write(int b) {
            int octet = b & 0xFF;
            anyByteWritten = true;
            if (pendingCr) {
                if (octet == '\n') {
                    // CRLF pair counts as 2 octets.
                    octets += 2;
                    pendingCr = false;
                    atLineStart = true;
                    return;
                }
                // Bare CR followed by non-LF is normalized to CRLF (2 octets).
                octets += 2;
                pendingCr = false;
                atLineStart = true;
            }
            if (octet == '\r') {
                pendingCr = true;
            } else if (octet == '\n') {
                // Bare LF is normalized to CRLF (2 octets).
                octets += 2;
                atLineStart = true;
            } else {
                // RFC 1939 §11: byte-stuffed leading '.' is stripped by the client and not counted twice.
                octets++;
                atLineStart = false;
            }
        }

        @Override
        public void write(byte[] b, int off, int len) {
            if (b == null) {
                throw new NullPointerException();
            }
            if (off < 0 || len < 0 || off > b.length - len) {
                throw new IndexOutOfBoundsException();
            }
            for (int i = off; i < off + len; i++) {
                write(b[i]);
            }
        }

        long getOctetCount() {
            long total = octets;
            if (pendingCr) {
                // Trailing bare CR is normalized to CRLF (2 octets).
                total += 2;
            } else if (anyByteWritten && !atLineStart) {
                // Non-empty message without trailing EOL gets CRLF appended by RETR (2 octets).
                total += 2;
            }
            return total;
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
