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
 * RSET command.
 * <p>
 * <a href="https://tools.ietf.org/html/rfc2821.html#section-4.1.1.5">
 * https://tools.ietf.org/html/rfc2821.html#section-4.1.1.5</a>
 */
public class RsetCommand
        extends SmtpCommand {
    @Override
    public void execute(SmtpConnection conn, SmtpState state,
                        SmtpManager manager, String commandLine) {
        if (!"RSET".equalsIgnoreCase(commandLine)) {
            conn.send("501 Syntax error (no parameters allowed)");
            return;
        }
        state.clearMessage();
        conn.send("250 OK");
    }
}
