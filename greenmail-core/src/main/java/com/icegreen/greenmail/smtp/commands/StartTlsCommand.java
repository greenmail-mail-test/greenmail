/*
 * Copyright (c) 2014 Wael Chatila / Icegreen Technologies. All Rights Reserved.
 * This software is released under the Apache license 2.0
 */
package com.icegreen.greenmail.smtp.commands;

import com.icegreen.greenmail.smtp.SmtpConnection;
import com.icegreen.greenmail.smtp.SmtpManager;
import com.icegreen.greenmail.smtp.SmtpState;

import java.io.IOException;

/**
 * STARTTLS command.
 * <p>
 * <a href="https://tools.ietf.org/html/rfc3207">RFC3207</a>
 */
public class StartTlsCommand extends SmtpCommand {
    @Override
    public void execute(SmtpConnection conn, SmtpState state, SmtpManager manager, String commandLine) throws IOException {
        if (conn.isSecure()) {
            conn.send("554 TLS already active");
            return;
        }
        if (!conn.getHandler().getServerSetup().isStartTlsEnabled()) {
            conn.send("454 TLS not available");
            return;
        }
        conn.send("220 2.0.0 Ready to start TLS");
        conn.upgradeToSsl();
        state.clearMessage();
        conn.setHeloName(null);
        conn.setAuthenticated(false);
    }
}
