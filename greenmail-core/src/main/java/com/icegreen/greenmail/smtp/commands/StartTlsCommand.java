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
 * <a href="https://www.rfc-editor.org/rfc/rfc3207">RFC 3207</a>
 */
public class StartTlsCommand extends SmtpCommand {
    @Override
    public String checkState(SmtpState state) {
        if (state.isMailTransactionActive()) {
            return "503 STARTTLS not permitted during mail transaction";
        }
        return null;
    }

    @Override
    public void execute(SmtpConnection conn, SmtpState state, SmtpManager manager, String commandLine) throws IOException {
        String stateError = checkState(state);
        if (stateError != null) {
            conn.send(stateError);
            return;
        }
        if (!"STARTTLS".equalsIgnoreCase(commandLine)) {
            conn.send("501 Syntax error (no parameters allowed)");
            return;
        }
        if (conn.isSecure()) {
            conn.send("554 TLS already active");
            return;
        }
        if (!conn.isStartTlsEnabled()) {
            conn.send("454 TLS not available");
            return;
        }
        conn.send("220 2.0.0 Ready to start TLS");
        conn.upgradeToSsl();
        state.resetSession();
    }
}
