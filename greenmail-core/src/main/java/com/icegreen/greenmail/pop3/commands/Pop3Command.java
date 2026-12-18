/*
 * Copyright (c) 2014 Wael Chatila / Icegreen Technologies. All Rights Reserved.
 * This software is released under the Apache license 2.0
 * This file has been used and modified.
 * Original file can be found on http://foedus.sourceforge.net
 */
package com.icegreen.greenmail.pop3.commands;

import com.icegreen.greenmail.pop3.Pop3Connection;
import com.icegreen.greenmail.pop3.Pop3State;
import com.icegreen.greenmail.store.MailFolder;
import com.icegreen.greenmail.store.StoredMessage;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;


public abstract class Pop3Command {
    protected final Logger log = LoggerFactory.getLogger(getClass());

    public abstract boolean isValidForState(Pop3State state);

    public abstract void execute(Pop3Connection conn, Pop3State state,
                                 String cmd) throws java.io.IOException;

    /**
     * Parses a POP3 1-based message number (RFC 1939).
     * Only canonical positive ASCII decimal integers ({@code [1-9][0-9]*}) that fit in {@code int} are accepted.
     *
     * @param arg raw command argument
     * @return positive 1-based message number, or {@code -1} if invalid
     */
    protected static int parseMessageNumber(String arg) {
        if (arg == null || arg.isEmpty()) {
            return -1;
        }
        char first = arg.charAt(0);
        if (first < '1' || first > '9') {
            return -1;
        }
        for (int i = 1; i < arg.length(); i++) {
            char c = arg.charAt(i);
            if (c < '0' || c > '9') {
                return -1;
            }
        }
        try {
            return Integer.parseInt(arg);
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    /**
     * Looks up a message in {@code folder} by its 1-based message number.
     *
     * @param folder the mailbox folder
     * @param msgNum positive 1-based message number
     * @return the matching message, or {@code null} if no message exists at that position
     */
    protected static StoredMessage getMessage(MailFolder folder, int msgNum) {
        if (msgNum < 1) {
            return null;
        }
        List<StoredMessage> messages = folder.getMessages();
        if (msgNum > messages.size()) {
            return null;
        }
        return messages.get(msgNum - 1);
    }

    /**
     * Looks up a non-deleted message for the current POP3 session by its 1-based message number,
     * replying with {@code -ERR} on {@code conn} if it does not exist or is marked as deleted
     * in this session (RFC 1939 §§5, 7).
     *
     * @param state  the POP3 session state
     * @param msgNum positive 1-based message number
     * @param conn   the POP3 connection
     * @return the matching non-deleted message, or {@code null} after writing {@code -ERR}
     */
    protected static StoredMessage getNonDeletedMessage(Pop3State state, int msgNum, Pop3Connection conn) {
        StoredMessage msg = getMessage(state.getFolder(), msgNum);
        if (msg == null) {
            conn.println("-ERR no such message");
            return null;
        }
        if (state.isDeleted(msg)) {
            conn.println("-ERR message deleted");
            return null;
        }
        return msg;
    }
}