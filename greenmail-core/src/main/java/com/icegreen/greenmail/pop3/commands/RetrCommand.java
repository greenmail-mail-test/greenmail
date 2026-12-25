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

import java.io.ByteArrayOutputStream;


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
        final ByteArrayOutputStream wireBuffer;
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

            // RFC 1939 §§3, 11: serialize directly into a single CRLF-normalized, dot-stuffed
            // byte buffer so serialization errors still return -ERR before "+OK" without creating
            // intermediate String/StringBuilder copies.
            wireBuffer = new ByteArrayOutputStream();
            Pop3MessageOutputStream stuffOut = new Pop3MessageOutputStream(wireBuffer);
            msg.getMimeMessage().writeTo(stuffOut);
            stuffOut.finish();
        } catch (Exception e) {
            log.warn("RETR command failed", e);
            conn.printlnErr(errorMessage(e));
            return;
        }

        conn.printlnOk();
        if (!conn.checkError() && wireBuffer.size() > 0) {
            conn.writeRaw(wireBuffer);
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
}
