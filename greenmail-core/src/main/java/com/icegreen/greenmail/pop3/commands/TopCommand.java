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

import java.io.ByteArrayOutputStream;


public class TopCommand
        extends Pop3Command {
    @Override
    public boolean isValidForState(Pop3State state) {
        return state.isAuthenticated();
    }

    @Override
    public void execute(Pop3Connection conn, Pop3State state,
                        String cmd) {
        final ByteArrayOutputStream wireBuffer;
        try {
            String[] cmdLine = cmd.split(" ", -1);
            if (cmdLine.length != 3) {
                conn.printlnErr("Required syntax: TOP <msg> <lines>");
                return;
            }

            int msgNum = parseMessageNumber(cmdLine[1]);
            if (msgNum < 1) {
                conn.printlnErr("invalid message number");
                return;
            }

            int numLines = parseLineCount(cmdLine[2]);
            if (numLines < 0) {
                conn.printlnErr("invalid line count");
                return;
            }

            StoredMessage msg = getNonDeletedMessage(state, msgNum, conn);
            if (msg == null) {
                return;
            }

            // Stream directly into a CRLF-normalized, dot-stuffed byte buffer and abort
            // serialization as soon as headers + blank line + numLines body lines are collected,
            // avoiding buffering large message bodies (e.g. TOP <msg> 0).
            wireBuffer = new ByteArrayOutputStream();
            Pop3MessageOutputStream topOut = new Pop3MessageOutputStream(wireBuffer, numLines);
            try {
                msg.getMimeMessage().writeTo(topOut);
                topOut.finish();
            } catch (Exception e) {
                if (!topOut.isLimitReached() || !Pop3MessageOutputStream.isLimitReachedCause(e)) {
                    throw e;
                }
            }
        } catch (Exception e) {
            log.warn("TOP command failed", e);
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
    }

    /**
     * Parses a POP3 TOP non-negative line count (RFC 1939 §7): {@code 0} or a canonical positive ASCII integer.
     */
    private static int parseLineCount(String arg) {
        if ("0".equals(arg)) {
            return 0;
        }
        return parseMessageNumber(arg);
    }
}
