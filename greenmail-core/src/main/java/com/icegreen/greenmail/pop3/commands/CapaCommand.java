/*
 * Copyright (c) 2014 Wael Chatila / Icegreen Technologies. All Rights Reserved.
 * This software is released under the Apache license 2.0
 */
package com.icegreen.greenmail.pop3.commands;

import com.icegreen.greenmail.pop3.Pop3Connection;
import com.icegreen.greenmail.pop3.Pop3State;
import com.icegreen.greenmail.server.BuildInfo;

/**
 * Handles the CAPA command.
 * <p>
 * See <a href="https://www.rfc-editor.org/rfc/rfc2449">RFC 2449</a>
 * <p>
 * Arguments: none
 * <p>
 * Restrictions:
 *   None
 * <p>
 * Discussion:
 * <p>
 *
 * Possible Responses:
 *   +OK
 *   List of capabilities
 * <p>
 * Examples:
 *   C: CAPA
 *   S: +OK
 *   S: UIDL
 *   S: .
 */
public class CapaCommand extends Pop3Command {
    @Override
    public boolean isValidForState(Pop3State state) {
        return true;
    }

    @Override
    public void execute(Pop3Connection conn, Pop3State state, String cmd) {
        if (!requireNoArguments(cmd, "CAPA", conn)) {
            return;
        }
        conn.printlnOk();
        // RFC 2449 §6.9: single-token IMPLEMENTATION value (no internal spaces).
        String version = BuildInfo.INSTANCE.getProjectVersion().replace(' ', '-');
        conn.printlnResponseLine("IMPLEMENTATION GreenMail-" + version);
        conn.printlnResponseLine("UIDL");
        conn.printlnResponseLine("TOP");
        conn.printlnResponseLine("USER");
        conn.printlnResponseLine("RESP-CODES");
        conn.printlnResponseLine("SASL " + AuthCommand.Pop3SaslAuthMechanism.list());
        if (!state.isAuthenticated() && conn.isStartTlsAvailable()) {
            conn.printlnResponseLine("STLS");
        }
        conn.println(".");
    }
}
