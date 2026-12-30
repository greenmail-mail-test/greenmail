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

/**
 * A mail message with all the extra stuff that IMAP requires.
 * This is just a placeholder object, while I work out what's really required. A common
 * way of handling *all* messages needs to be available for James (maybe MovingMessage?)
 *
 * @author Darrell DeBoer <darrell@apache.org>
 */
public class StoredMessage {
    private static final ThreadLocal<SearchContext> SEARCH_CONTEXT = new ThreadLocal<>();

    private UidAwareMimeMessage mimeMessage;
    private Date receivedDate;
    private volatile long uid;
    private SimpleMessageAttributes attributes;

    private static final class SearchContext {
        final UidAwareMimeMessage target;
        final int messageNumber;
        final boolean lastMessage;
        final int size;

        SearchContext(UidAwareMimeMessage target, int messageNumber, boolean lastMessage, int size) {
            this.target = target;
            this.messageNumber = messageNumber;
            this.lastMessage = lastMessage;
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
        private Date receivedDate;
        private boolean lastMessage;

        public UidAwareMimeMessage(MimeMessage source, long uid, Date receivedDate) throws MessagingException {
            super(source);
            this.uid = uid;
            this.receivedDate = receivedDate;
        }

        @Override
        public Date getReceivedDate() {
            return receivedDate;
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
         * @return true, if this was the last message of its folder when the folder was last searched.
         */
        public boolean isLastMessage() {
            SearchContext ctx = SEARCH_CONTEXT.get();
            if (ctx != null && ctx.target == this) {
                return ctx.lastMessage;
            }
            return lastMessage;
        }

        void setLastMessage(boolean lastMessage) {
            this.lastMessage = lastMessage;
        }
    }

    StoredMessage(MimeMessage mimeMessage,
            Date receivedDate, long uid) {
        this.receivedDate = receivedDate;
        this.uid = uid;
        try {
            String messageId = mimeMessage.getMessageID();
            this.mimeMessage = new UidAwareMimeMessage(mimeMessage, uid, receivedDate);
            if (messageId != null) {
                mimeMessage.setHeader("Message-ID", messageId);
                this.mimeMessage.setHeader("Message-ID", messageId);
            }
            this.attributes = new SimpleMessageAttributes(this.mimeMessage, receivedDate);
        } catch (MessagingException e) {
            throw new IllegalStateException("Could not parse mime message " + mimeMessage + " with uid " + uid, e);
        }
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
        try {
            return getMimeMessage().isSet(flag);
        } catch (MessagingException e) {
            throw new IllegalStateException("Can not access flag " + flag, e);
        }
    }

    public void setFlag(Flags.Flag flag, boolean value) {
        try {
            getMimeMessage().setFlag(flag, value);
        } catch (MessagingException e) {
            throw new IllegalStateException("Can not set flag " + flag + " to " + value, e);
        }
    }

    public void setFlags(Flags flags, boolean value) {
        try {
            getMimeMessage().setFlags(flags, value);
        } catch (MessagingException e) {
            throw new IllegalStateException("Can not set flags " + flags + " to " + value, e);
        }
    }

    public Date getReceivedDate() {
        return receivedDate;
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
        SearchContext previous = SEARCH_CONTEXT.get();
        SEARCH_CONTEXT.set(new SearchContext(mimeMessage, messageNumber, lastMessage, attributes.getSize()));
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
