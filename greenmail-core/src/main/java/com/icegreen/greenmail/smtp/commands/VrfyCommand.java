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
 * VRFY command.
 * <p>
 * <a href="https://www.rfc-editor.org/rfc/rfc5321#section-4.1.1.6">
 * RFC 5321 Section 4.1.1.6</a>.
 */
public class VrfyCommand
        extends SmtpCommand {
    @Override
    public void execute(SmtpConnection conn, SmtpState state,
                        SmtpManager manager, String commandLine) {
        if (commandLine == null || commandLine.length() <= 5
                || commandLine.charAt(4) != ' '
                || commandLine.substring(5).trim().isEmpty()) {
            conn.send("501 Syntax: VRFY address");
            return;
        }
        conn.send("252 Cannot VRFY user, but will accept message and attempt delivery");
    }
}
