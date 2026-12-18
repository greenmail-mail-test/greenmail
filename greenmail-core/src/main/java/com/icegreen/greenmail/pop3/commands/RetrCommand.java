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
import com.icegreen.greenmail.util.GreenMailUtil;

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
        try {
            MailFolder inbox = state.getFolder();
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

            StoredMessage msg = getNonDeletedMessage(inbox, msgNum, conn);
            if (msg == null) {
                return;
            }

            // RFC 1939 §3: every line of the message that begins with the termination
            // octet must be byte-stuffed with an extra '.'. Anchoring only on CRLF misses
            // lines that a stored message ends with a bare LF or CR, so stuff a leading
            // '.' after any line boundary (and at the start of the message).
            String email = GreenMailUtil.getWholeMessage(msg.getMimeMessage())
                .replaceAll("(^|\r\n|\r|\n)\\.", "$1..");
            conn.println("+OK");
            conn.println(email);
            conn.println(".");
            msg.setFlag(Flags.Flag.SEEN, true);
        } catch (Exception e) {
            conn.println("-ERR " + e);
        }
    }
}
