/*
 * Copyright (c) 2014 Wael Chatila / Icegreen Technologies. All Rights Reserved.
 * This software is released under the Apache license 2.0
 * This file has been used and modified.
 * Original file can be found on http://foedus.sourceforge.net
 */
package com.icegreen.greenmail.pop3.commands;

import com.icegreen.greenmail.pop3.Pop3Connection;
import com.icegreen.greenmail.pop3.Pop3State;
import com.icegreen.greenmail.user.GreenMailUser;
import com.icegreen.greenmail.user.UserException;

public class UserCommand
        extends Pop3Command {
    @Override
    public boolean isValidForState(Pop3State state) {

        return !state.isAuthenticated();
    }

    @Override
    public void execute(Pop3Connection conn, Pop3State state,
                        String cmd) {
        state.setUser(null);
        try {
            String[] args = cmd.split(" ", -1);
            if (args.length != 2 || !isValidUsername(args[1])) {
                conn.printlnErr("Required syntax: USER <username>");
                return;
            }

            String username = args[1];
            GreenMailUser user = state.findOrCreateUser(username);
            state.setUser(user);
            conn.println("+OK");
        } catch (UserException nsue) {
            log.debug("USER command failed", nsue);
            conn.printlnErr(errorMessage(nsue));
        }
    }

    /**
     * Validates that a POP3 {@code USER} argument is non-empty and consists solely of printable
     * non-whitespace US-ASCII characters ({@code 0x21}–{@code 0x7E}) per RFC 1939 §3.
     */
    private static boolean isValidUsername(String username) {
        if (username.isEmpty()) {
            return false;
        }
        for (int i = 0; i < username.length(); i++) {
            char c = username.charAt(i);
            if (c < 0x21 || c > 0x7E) {
                return false;
            }
        }
        return true;
    }
}
