/*
 * Copyright (c) 2014 Wael Chatila / Icegreen Technologies. All Rights Reserved.
 * This software is released under the Apache license 2.0
 */
package com.icegreen.greenmail.pop3.commands;

import com.icegreen.greenmail.pop3.Pop3Connection;
import com.icegreen.greenmail.pop3.Pop3State;

/**
 * Handles the RSET command.
 * <p>
 * See <a href="https://www.rfc-editor.org/rfc/rfc1939">RFC 1939</a>:
 * <p>
 * Arguments: none
 * <p>
 * Restrictions:
 *   May only be given in the TRANSACTION state.
 * <p>
 * Discussion:
 *   If any messages have been marked as deleted by the POP3
 *   server, they are unmarked.  The POP3 server then replies
 *   with a positive response.
 * <p>
 * Possible Responses:
 *   +OK
 * <p>
 * Examples:
 *   C: RSET
 *   S: +OK maildrop has 2 messages (320 octets)
 *
 * @author Marcel May
 * @since Dec 21, 2006
 */
public class RsetCommand extends Pop3Command {
    @Override
    public boolean isValidForState(Pop3State state) {
        return state.isAuthenticated();
    }

    @Override
    public void execute(Pop3Connection conn, Pop3State state, String cmd) {
        if (!requireNoArguments(cmd, "RSET", conn)) {
            return;
        }
        try {
            int count = state.resetDeleted();

            conn.println("+OK maildrop has " + count + " messages undeleted.");
        } catch (Exception e) {
            log.warn("RSET command failed", e);
            conn.println("-ERR " + errorMessage(e));
        }
    }
}
