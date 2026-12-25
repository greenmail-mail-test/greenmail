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

import java.io.BufferedReader;
import java.io.IOException;
import java.io.StringReader;
import java.util.ArrayList;
import java.util.List;


public class TopCommand
        extends Pop3Command {
    @Override
    public boolean isValidForState(Pop3State state) {
        return state.isAuthenticated();
    }

    @Override
    public void execute(Pop3Connection conn, Pop3State state,
                        String cmd) {
        final List<String> responseLines;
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

            responseLines = new ArrayList<>();
            try (BufferedReader in = new BufferedReader(
                    new StringReader(getRawMessage(msg.getMimeMessage())))) {
                collectHeaders(in, responseLines);
                collectLines(in, responseLines, numLines);
            }
        } catch (Exception e) {
            log.warn("TOP command failed", e);
            conn.printlnErr(errorMessage(e));
            return;
        }

        conn.printlnOk();
        for (String line : responseLines) {
            writeLine(conn, line);
        }
        conn.println(".");
    }

    private static void collectHeaders(BufferedReader in, List<String> out)
            throws IOException {
        boolean sawBlankLine = false;
        String line;
        while ((line = in.readLine()) != null) {
            out.add(line);
            if (line.isEmpty()) {
                sawBlankLine = true;
                break;
            }
        }
        // RFC 1939 §7: TOP always sends the blank line separating headers from body.
        if (!sawBlankLine) {
            out.add("");
        }
    }

    private static void collectLines(BufferedReader in, List<String> out,
                                     int numLines)
            throws IOException {
        int count = 0;
        String line;
        while (count < numLines && (line = in.readLine()) != null) {
            out.add(line);
            count++;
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

    // RFC 1939 §3: any line of a multi-line response that begins with the
    // termination octet must be byte-stuffed with an extra '.'.
    private static void writeLine(Pop3Connection conn, String line) {
        if (line.startsWith(".")) {
            conn.println("." + line);
        } else {
            conn.println(line);
        }
    }
}
