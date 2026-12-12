/*
 * Copyright (c) 2014 Wael Chatila / Icegreen Technologies. All Rights Reserved.
 * This software is released under the Apache license 2.0
 * This file has been used and modified.
 * Original file can be found on http://foedus.sourceforge.net
 */
package com.icegreen.greenmail.smtp.commands;

import com.icegreen.greenmail.smtp.SmtpConnection;
import com.icegreen.greenmail.smtp.SmtpManager;
import com.icegreen.greenmail.smtp.SmtpState;


/**
 * EHLO/HELO command.
 * <p>
 * <a href="https://www.rfc-editor.org/rfc/rfc5321#section-4.1.1.1">RFC 5321 (HELO/EHLO)</a>,
 * <a href="https://www.rfc-editor.org/rfc/rfc1870">RFC 1870 (SIZE)</a>,
 * <a href="https://www.rfc-editor.org/rfc/rfc4954">RFC 4954 (AUTH)</a>,
 * <a href="https://www.rfc-editor.org/rfc/rfc3207">RFC 3207 (STARTTLS)</a>,
 * <a href="https://www.rfc-editor.org/rfc/rfc6152">RFC 6152 (8BITMIME)</a>,
 * <a href="https://www.rfc-editor.org/rfc/rfc3461">RFC 3461 (DSN)</a>,
 * <a href="https://www.rfc-editor.org/rfc/rfc6531">RFC 6531 (SMTPUTF8)</a>
 */
public class HeloCommand
        extends SmtpCommand {
    @Override
    public void execute(SmtpConnection conn, SmtpState state,
                        SmtpManager manager, String commandLine) {
        boolean isEhlo = commandLine.regionMatches(true, 0, "EHLO", 0, 4);
        String heloName = extractHeloName(commandLine);
        if (heloName == null) {
            conn.send("501 Syntax: " + (isEhlo ? "EHLO" : "HELO") + " hostname");
            return;
        }

        state.setHeloName(heloName);
        state.setEhlo(isEhlo);
        state.clearMessage();

        if (isEhlo) {
            conn.send("250-" + conn.getServerGreetingsName());
            if (conn.isStartTlsAvailable()) {
                conn.send("250-STARTTLS");
            }
            conn.send("250-AUTH " + AuthCommand.SUPPORTED_AUTH_MECHANISM);
            if (conn.getMaxDataSize() > 0) {
                conn.send("250-SIZE " + conn.getMaxDataSize());
            }
            conn.send("250-8BITMIME");
            conn.send("250-DSN");
            conn.send("250 SMTPUTF8");
        } else {
            conn.send("250 " + conn.getServerGreetingsName());
        }
    }

    private String extractHeloName(String commandLine) {
        if (commandLine.length() <= 5 || commandLine.charAt(4) != ' ') {
            return null;
        }
        String heloName = commandLine.substring(5).trim();
        return heloName.isEmpty() ? null : heloName;
    }
}
