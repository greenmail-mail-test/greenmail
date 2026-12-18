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

import jakarta.mail.Flags;


public class DeleCommand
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
                conn.println("-ERR Required syntax: DELE <msg>");
                return;
            }

            int msgNum = parseMessageNumber(cmdLine[1]);
            if (msgNum < 1) {
                conn.println("-ERR invalid message number");
                return;
            }

            StoredMessage msg = getMessage(inbox, msgNum);
            if (msg == null) {
                conn.println("-ERR no such message");
                return;
            }

            if (msg.isSet(Flags.Flag.DELETED)) {
                conn.println("-ERR message already deleted");
                return;
            }

            msg.setFlag(Flags.Flag.DELETED, true);

            conn.println("+OK message scheduled for deletion");
        } catch (Exception e) {
            conn.println("-ERR " + e);
        }
    }
}
