/*
 * Copyright (c) 2014 Wael Chatila / Icegreen Technologies. All Rights Reserved.
 * This software is released under the Apache license 2.0
 * This file has been modified by the copyright holder.
 * Original file can be found at http://james.apache.org
 */
package com.icegreen.greenmail.store;

import jakarta.mail.Flags;
import jakarta.mail.MessagingException;
import jakarta.mail.internet.MimeMessage;
import jakarta.mail.search.SearchTerm;

import java.util.Date;
import java.util.Objects;

/**
 * A stored mail message paired with its IMAP UID, internal received date, and parsed
 * {@link MailMessageAttributes} (RFC 3501 §§2.3.1–2.3.2).
 *
 * @author Darrell DeBoer &lt;darrell@apache.org&gt;
 */
public class StoredMessage {
    private static final ThreadLocal<SearchContext> SEARCH_CONTEXT = new ThreadLocal<>();

    private final UidAwareMimeMessage mimeMessage;
    private final Date receivedDate;
    private volatile long uid;
    private final SimpleMessageAttributes attributes;

    private static final class SearchContext {
        final UidAwareMimeMessage target;
        final int messageNumber;
        final boolean lastMsn;
        final boolean lastUid;
        final int size;

        SearchContext(UidAwareMimeMessage target, int messageNumber, boolean lastMsn, boolean lastUid, int size) {
            this.target = target;
            this.messageNumber = messageNumber;
            this.lastMsn = lastMsn;
            this.lastUid = lastUid;
            this.size = size;
        }
    }

    /**
     * Wraps a mime message and provides support for uid.
     * Required for searching.
     *
     * @see com.icegreen.greenmail.imap.commands.SearchTermBuilder.UidSearchTerm
     */
    public static class UidAwareMimeMessage extends MimeMessage {
        private volatile long uid;
        private final Date receivedDate;
        private volatile boolean lastMessage;

        public UidAwareMimeMessage(MimeMessage source, long uid, Date receivedDate) throws MessagingException {
            super(source);
            this.uid = uid;
            this.receivedDate = copyDate(receivedDate);
        }

        @Override
        public Date getReceivedDate() {
            return copyDate(receivedDate);
        }

        /**
         * @return the UID.
         */
        public long getUid() {
            return uid;
        }

        void setUid(long uid) {
            this.uid = uid;
        }

        /**
         * Updates the MSN.
         *
         * @param messageNumber the MSN.
         */
        public void updateMessageNumber(int messageNumber) {
            setMessageNumber(messageNumber);
        }

        /**
         * @return the message sequence number, using the active thread-local search view when present.
         */
        @Override
        public int getMessageNumber() {
            SearchContext ctx = SEARCH_CONTEXT.get();
            if (ctx != null && ctx.target == this) {
                return ctx.messageNumber;
            }
            return super.getMessageNumber();
        }

        /**
         * @return the size of the body, or the full RFC822.SIZE while a search evaluates LARGER and SMALLER.
         */
        @Override
        public int getSize() throws MessagingException {
            SearchContext ctx = SEARCH_CONTEXT.get();
            if (ctx != null && ctx.target == this) {
                return ctx.size;
            }
            return super.getSize();
        }

        /**
         * @return true, if this message represents the largest client-visible MSN ({@code *})
         *         when the folder was last searched.
         */
        public boolean isLastMessage() {
            SearchContext ctx = SEARCH_CONTEXT.get();
            if (ctx != null && ctx.target == this) {
                return ctx.lastMsn;
            }
            return lastMessage;
        }

        /**
         * @return true, if this message represents the largest UID ({@code *}) in the folder
         *         when the folder was last searched.
         */
        public boolean isLastUid() {
            SearchContext ctx = SEARCH_CONTEXT.get();
            if (ctx != null && ctx.target == this) {
                return ctx.lastUid;
            }
            return lastMessage;
        }

        void setLastMessage(boolean lastMessage) {
            this.lastMessage = lastMessage;
        }
    }

    StoredMessage(MimeMessage mimeMessage,
            Date receivedDate, long uid) {
        Objects.requireNonNull(mimeMessage, "mimeMessage must not be null");
        Date copiedReceivedDate = copyDate(receivedDate);
        this.receivedDate = copiedReceivedDate;
        this.uid = uid;
        try {
            // Preserve any explicit Message-ID on both source and copy: MimeMessage(source) calls
            // saveChanges() on unsaved messages, which otherwise regenerates the Message-ID header.
            String messageId = mimeMessage.getMessageID();
            this.mimeMessage = new UidAwareMimeMessage(mimeMessage, uid, copiedReceivedDate);
            if (messageId != null) {
                mimeMessage.setHeader("Message-ID", messageId);
                this.mimeMessage.setHeader("Message-ID", messageId);
            }
            this.attributes = new SimpleMessageAttributes(this.mimeMessage, copiedReceivedDate);
        } catch (MessagingException e) {
            throw new IllegalStateException("Could not parse mime message " + mimeMessage + " with uid " + uid, e);
        }
    }

    private static Date copyDate(Date date) {
        return date != null ? new Date(date.getTime()) : null;
    }

    public MimeMessage getMimeMessage() {
        return mimeMessage;
    }

    public Flags getFlags() {
        try {
            return getMimeMessage().getFlags();
        } catch (MessagingException e) {
            throw new IllegalStateException("Can not access flags", e);
        }
    }

    public boolean isSet(Flags.Flag flag) {
        if (flag == null) {
            return false;
        }
        try {
            return getMimeMessage().isSet(flag);
        } catch (MessagingException e) {
            throw new IllegalStateException("Can not access flag " + flag, e);
        }
    }

    public void setFlag(Flags.Flag flag, boolean value) {
        if (flag == null) {
            return;
        }
        try {
            getMimeMessage().setFlag(flag, value);
        } catch (MessagingException e) {
            throw new IllegalStateException("Can not set flag " + flag + " to " + value, e);
        }
    }

    public void setFlags(Flags flags, boolean value) {
        if (flags == null) {
            return;
        }
        try {
            getMimeMessage().setFlags(flags, value);
        } catch (MessagingException e) {
            throw new IllegalStateException("Can not set flags " + flags + " to " + value, e);
        }
    }

    public Date getReceivedDate() {
        return copyDate(receivedDate);
    }

    public long getUid() {
        return uid;
    }

    /**
     * Assigns the folder-local UID before the message is published in the folder collection.
     */
    void setUid(long uid) {
        this.uid = uid;
        this.mimeMessage.setUid(uid);
    }

    public MailMessageAttributes getAttributes() {
        return attributes;
    }

    /**
     * Evaluates {@code searchTerm} against this message using a thread-local MSN and last-message
     * view, avoiding shared-state mutations across concurrent sessions.
     */
    public boolean match(SearchTerm searchTerm, int messageNumber, boolean lastMessage) {
        return match(searchTerm, messageNumber, lastMessage, lastMessage);
    }

    /**
     * Evaluates {@code searchTerm} against this message using a thread-local MSN and separate
     * MSN vs UID wildcard ({@code *}) flags so unnotified tail expunges do not cause MSN {@code *}
     * to match a preceding surviving message (RFC 3501 §§6.4.4, 7.4.1, 9).
     */
    public boolean match(SearchTerm searchTerm, int messageNumber, boolean lastMsn, boolean lastUid) {
        if (searchTerm == null) {
            return false;
        }
        SearchContext previous = SEARCH_CONTEXT.get();
        SEARCH_CONTEXT.set(new SearchContext(mimeMessage, messageNumber, lastMsn, lastUid, attributes.getSize()));
        try {
            return searchTerm.match(mimeMessage);
        } finally {
            if (previous != null) {
                SEARCH_CONTEXT.set(previous);
            } else {
                SEARCH_CONTEXT.remove();
            }
        }
    }

    /**
     * Updates the MSN.
     *
     * @param messageNumber the MSN.
     */
    public void updateMessageNumber(int messageNumber) {
        mimeMessage.updateMessageNumber(messageNumber);
    }

    void setLastMessage(boolean lastMessage) {
        mimeMessage.setLastMessage(lastMessage);
    }
}
