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

import java.util.ArrayList;
import java.util.List;


public class ListCommand
        extends Pop3Command {
    @Override
    public boolean isValidForState(Pop3State state) {
        return state.isAuthenticated();
    }

    @Override
    public void execute(Pop3Connection conn, Pop3State state,
                        String cmd) {
        try {
            String[] cmdLine = cmd.split(" ", -1);
            if (cmdLine.length == 2) {
                int msgNum = parseMessageNumber(cmdLine[1]);
                if (msgNum < 1) {
                    conn.println("-ERR invalid message number");
                    return;
                }

                StoredMessage msg = getNonDeletedMessage(state, msgNum, conn);
                if (msg == null) {
                    return;
                }

                conn.println("+OK " + msgNum + " " + msg.getAttributes().getSize());
            } else if (cmdLine.length == 1) {
                List<StoredMessage> messages = state.getMessages();
                List<String> lines = new ArrayList<>();
                for (int i = 0; i < messages.size(); i++) {
                    StoredMessage msg = messages.get(i);
                    if (!state.isDeleted(msg)) {
                        lines.add((i + 1) + " " + msg.getAttributes().getSize());
                    }
                }
                conn.println("+OK");
                for (String line : lines) {
                    conn.println(line);
                }
                conn.println(".");
            } else {
                conn.println("-ERR Required syntax: LIST [msg]");
            }
        } catch (Exception me) {
            log.warn("LIST command failed", me);
            conn.println("-ERR " + errorMessage(me));
        }
    }
}
