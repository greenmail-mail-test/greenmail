/*
 * Copyright (c) 2014 Wael Chatila / Icegreen Technologies. All Rights Reserved.
 * This software is released under the Apache license 2.0
 */
package com.icegreen.greenmail.pop3.commands;

import com.icegreen.greenmail.pop3.Pop3Connection;
import com.icegreen.greenmail.pop3.Pop3State;

import java.io.IOException;

/**
 * STLS command.
 * <p>
 * <a href="https://tools.ietf.org/html/rfc2595">RFC2595</a>
 */
public class StlsCommand extends Pop3Command {
    @Override
    public boolean isValidForState(Pop3State state) {
        return !state.isAuthenticated();
    }

    @Override
    public void execute(Pop3Connection conn, Pop3State state, String cmd) throws IOException {
        if (conn.isSecure()) {
            conn.println("-ERR TLS already active");
            return;
        }
        if (!conn.getHandler().getServerSetup().isStartTlsEnabled()) {
            conn.println("-ERR STLS not available");
            return;
        }
        conn.println("+OK");
        conn.upgradeToSsl();
        state.setUser(null);
    }
}
