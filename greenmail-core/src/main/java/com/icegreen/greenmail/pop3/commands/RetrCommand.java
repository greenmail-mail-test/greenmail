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
                conn.println("-ERR Required syntax: RETR <msg>");
                return;
            }

            int msgNum = parseMessageNumber(cmdLine[1]);
            if (msgNum < 1) {
                conn.println("-ERR invalid message number");
                return;
            }

            msg = getNonDeletedMessage(state, msgNum, conn);
            if (msg == null) {
                return;
            }

            // RFC 1939 §3: every line of the message that begins with the termination
            // octet must be byte-stuffed with an extra '.'. Anchoring only on CRLF misses
            // lines that a stored message ends with a bare LF or CR, so stuff a leading
            // '.' after any line boundary (and at the start of the message).
            email = getRawMessage(msg.getMimeMessage())
                .replaceAll("(^|\r\n|\r|\n)\\.", "$1..");
        } catch (Exception e) {
            conn.println("-ERR " + e);
            return;
        }

        conn.println("+OK");
        if (email.endsWith("\r\n")) {
            conn.print(email);
        } else if (email.endsWith("\n") || email.endsWith("\r")) {
            conn.println(email.substring(0, email.length() - 1));
        } else if (!email.isEmpty()) {
            conn.println(email);
        }
        conn.println(".");
        try {
            msg.setFlag(Flags.Flag.SEEN, true);
        } catch (RuntimeException e) {
            log.warn("Could not mark message {} as SEEN after RETR", msg.getUid(), e);
        }
    }
}
