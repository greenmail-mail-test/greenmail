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

import jakarta.mail.Flags;


public class RetrCommand
        extends Pop3Command {
    @Override
    public boolean isValidForState(Pop3State state) {

        return state.isAuthenticated();
    }

    @Override
    public void execute(Pop3Connection conn, Pop3State state,
                        String cmd) {
        final StoredMessage msg;
        final String email;
        try {
            String[] cmdLine = cmd.split(" ", -1);
            if (cmdLine.length != 2) {
                conn.printlnErr("Required syntax: RETR <msg>");
                return;
            }

            int msgNum = parseMessageNumber(cmdLine[1]);
            if (msgNum < 1) {
                conn.printlnErr("invalid message number");
                return;
            }

            msg = getNonDeletedMessage(state, msgNum, conn);
            if (msg == null) {
                return;
            }

            // RFC 1939 §§3, 11: every line in a POP3 multi-line response must be terminated
            // by CRLF, and any line beginning with '.' must be byte-stuffed with an extra '.'.
            email = normalizeAndByteStuff(getRawMessage(msg.getMimeMessage()));
        } catch (Exception e) {
            log.warn("RETR command failed", e);
            conn.printlnErr(errorMessage(e));
            return;
        }

        conn.printlnOk();
        if (!conn.checkError() && !email.isEmpty()) {
            conn.print(email);
        }
        if (!conn.checkError()) {
            conn.println(".");
        }
        if (conn.checkError()) {
            log.debug("Write error while sending message {} for RETR, leaving message UNSEEN", msg.getUid());
            return;
        }
        try {
            msg.setFlag(Flags.Flag.SEEN, true);
        } catch (RuntimeException e) {
            log.warn("Could not mark message {} as SEEN after RETR", msg.getUid(), e);
        }
    }

    /**
     * Normalizes all line endings ({@code \r\n}, bare {@code \n}, bare {@code \r}) to {@code \r\n}
     * and byte-stuffs any line beginning with {@code '.'} per RFC 1939 §§3, 11.
     * Any non-empty result ends with {@code \r\n}.
     */
    static String normalizeAndByteStuff(String raw) {
        if (raw.isEmpty()) {
            return "";
        }
        StringBuilder out = new StringBuilder(raw.length() + 16);
        boolean atLineStart = true;
        int len = raw.length();
        for (int i = 0; i < len; i++) {
            char c = raw.charAt(i);
            if (c == '\r') {
                if (i + 1 < len && raw.charAt(i + 1) == '\n') {
                    i++;
                }
                out.append("\r\n");
                atLineStart = true;
            } else if (c == '\n') {
                out.append("\r\n");
                atLineStart = true;
            } else {
                if (atLineStart && c == '.') {
                    out.append('.');
                }
                out.append(c);
                atLineStart = false;
            }
        }
        if (!atLineStart) {
            out.append("\r\n");
        }
        return out.toString();
    }
}
