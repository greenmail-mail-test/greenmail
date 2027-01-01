/*
 * Copyright (c) 2014 Wael Chatila / Icegreen Technologies. All Rights Reserved.
 * This software is released under the Apache license 2.0
 * This file has been used and modified.
 * Original file can be found on http://foedus.sourceforge.net
 */
package com.icegreen.greenmail.pop3.commands;

import com.icegreen.greenmail.pop3.Pop3Connection;
import com.icegreen.greenmail.pop3.Pop3State;
import com.icegreen.greenmail.store.StoredMessage;
import com.icegreen.greenmail.util.EncodingUtil;
import jakarta.mail.MessagingException;
import jakarta.mail.internet.MimeMessage;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;


public abstract class Pop3Command {
    protected final Logger log = LoggerFactory.getLogger(getClass());

    public abstract boolean isValidForState(Pop3State state);

    public abstract void execute(Pop3Connection conn, Pop3State state,
                                 String cmd) throws IOException;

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
     * Extracts a single per-message metric (e.g. octet size or UID) for POP3 listing commands.
     */
    @FunctionalInterface
    protected interface MessageMetricExtractor {
        /**
         * Extracts the metric string for the given message.
         *
         * @param state the POP3 session state
         * @param msg   the message
         * @return formatted metric string
         * @throws Exception if extracting the metric fails
         */
        String extract(Pop3State state, StoredMessage msg) throws Exception;
    }

    /**
     * Parses a 1-based POP3 message number argument, replying with {@code -ERR invalid message number}
     * and returning {@code -1} if invalid.
     *
     * @param arg  raw command argument
     * @param conn the POP3 connection
     * @return positive 1-based message number, or {@code -1} after writing {@code -ERR}
     */
    protected static int parseMessageNumberOrErr(String arg, Pop3Connection conn) {
        int msgNum = parseMessageNumber(arg);
        if (msgNum < 1) {
            conn.printlnErr("invalid message number");
            return -1;
        }
        return msgNum;
    }

    /**
     * Parses a 1-based POP3 message number argument and resolves the corresponding non-deleted
     * message in the current session, replying with {@code -ERR} if invalid, missing, or deleted.
     *
     * @param arg   raw command argument
     * @param state the POP3 session state
     * @param conn  the POP3 connection
     * @return the matching non-deleted message, or {@code null} after writing {@code -ERR}
     */
    protected static StoredMessage resolveNonDeletedMessage(String arg, Pop3State state, Pop3Connection conn) {
        int msgNum = parseMessageNumberOrErr(arg, conn);
        if (msgNum < 1) {
            return null;
        }
        return getNonDeletedMessage(state, msgNum, conn);
    }

    /**
     * Executes a single- or multi-line POP3 message listing command ({@code LIST} / {@code UIDL}).
     *
     * @param commandName canonical uppercase command name
     * @param cmd         the raw command line
     * @param conn        the POP3 connection
     * @param state       the POP3 session state
     * @param metric      extractor producing the per-message metric value
     */
    protected void executeMessageListing(String commandName,
                                         String cmd,
                                         Pop3Connection conn,
                                         Pop3State state,
                                         MessageMetricExtractor metric) {
        try {
            String[] cmdLine = cmd.split(" ", -1);
            if (cmdLine.length == 2) {
                int msgNum = parseMessageNumberOrErr(cmdLine[1], conn);
                if (msgNum < 1) {
                    return;
                }
                StoredMessage msg = getNonDeletedMessage(state, msgNum, conn);
                if (msg == null) {
                    return;
                }
                conn.printlnOk(msgNum + " " + metric.extract(state, msg));
            } else if (cmdLine.length == 1) {
                List<StoredMessage> messages = state.getMessages();
                List<String> lines = new ArrayList<>();
                for (int i = 0; i < messages.size(); i++) {
                    StoredMessage msg = messages.get(i);
                    if (!state.isDeleted(msg)) {
                        lines.add((i + 1) + " " + metric.extract(state, msg));
                    }
                }
                conn.printlnOk();
                for (String line : lines) {
                    conn.printlnResponseLine(line);
                }
                conn.println(".");
            } else {
                conn.printlnErr("Required syntax: " + commandName + " [msg]");
            }
        } catch (Exception me) {
            log.warn("{} command failed", commandName, me);
            conn.printlnErr(errorMessage(me));
        }
    }

    /**
     * Looks up a message in the current POP3 session snapshot by its 1-based message number.
     *
     * @param state  the POP3 session state
     * @param msgNum positive 1-based message number
     * @return the matching message, or {@code null} if no message exists at that position
     */
    protected static StoredMessage getMessage(Pop3State state, int msgNum) {
        if (msgNum < 1) {
            return null;
        }
        List<StoredMessage> messages = state.getMessages();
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
        StoredMessage msg = getMessage(state, msgNum);
        if (msg == null) {
            conn.printlnErr("no such message");
            return null;
        }
        if (state.isDeleted(msg)) {
            conn.printlnErr("message deleted");
            return null;
        }
        return msg;
    }

    /**
     * Serializes a {@link MimeMessage} to its raw 8-bit RFC 5322 representation without trimming
     * leading or trailing whitespace or blank lines (RFC 1939 §§5, 7, 11).
     *
     * @param message the MIME message
     * @return raw message text in 8-bit encoding
     * @throws IOException        if writing fails
     * @throws MessagingException if serializing the message fails
     */
    protected static String getRawMessage(MimeMessage message) throws IOException, MessagingException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        message.writeTo(out);
        return out.toString(EncodingUtil.EIGHT_BIT_ENCODING);
    }

    /**
     * Validates that a no-argument POP3 command line has no trailing arguments or spaces.
     *
     * @param cmd         the raw command line
     * @param commandName canonical uppercase command name for the syntax error
     * @param conn        the POP3 connection
     * @return {@code true} if no arguments are present, or {@code false} after writing {@code -ERR}
     */
    protected static boolean requireNoArguments(String cmd, String commandName, Pop3Connection conn) {
        if (cmd.indexOf(' ') >= 0) {
            conn.printlnErr("Required syntax: " + commandName);
            return false;
        }
        return true;
    }

    /**
     * Formats an exception for a POP3 {@code -ERR} response without exposing the Java class FQN
     * and without allowing an arbitrary leading {@code '['} to be misinterpreted as an RFC 2449 §8
     * extended response code when passed directly to {@link Pop3Connection#printlnErr(String)}.
     *
     * @param e the exception
     * @return the exception message if non-empty, or the simple class name
     */
    protected static String errorMessage(Exception e) {
        String message = e.getMessage();
        if (message == null || message.isEmpty()) {
            return e.getClass().getSimpleName();
        }
        for (int i = 0; i < message.length(); i++) {
            char c = message.charAt(i);
            if (c > 0x20 && c <= 0x7E) {
                if (c == '[') {
                    return "Error: " + message;
                }
                break;
            }
        }
        return message;
    }
}
