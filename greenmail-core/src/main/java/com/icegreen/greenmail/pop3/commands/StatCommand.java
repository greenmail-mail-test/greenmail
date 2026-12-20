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
import jakarta.mail.MessagingException;

import java.io.IOException;
import java.util.List;


public class StatCommand
        extends Pop3Command {
    @Override
    public boolean isValidForState(Pop3State state) {
        return state.isAuthenticated();
    }

    @Override
    public void execute(Pop3Connection conn, Pop3State state,
                        String cmd) {
        if (!requireNoArguments(cmd, "STAT", conn)) {
            return;
        }
        try {
            List<StoredMessage> messages = state.getNonDeletedMessages();
            long size = sumMessageSizes(state, messages);
            conn.println("+OK " + messages.size() + " " + size);
        } catch (Exception me) {
            log.warn("STAT command failed", me);
            conn.printlnErr(errorMessage(me));
        }
    }

    long sumMessageSizes(Pop3State state, List<StoredMessage> messages) throws IOException, MessagingException {
        long total = 0;

        for (StoredMessage msg : messages) {
            total += state.getMessageSize(msg);
        }

        return total;
    }
}
