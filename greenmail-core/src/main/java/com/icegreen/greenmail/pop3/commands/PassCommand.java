/*
 * Copyright (c) 2014 Wael Chatila / Icegreen Technologies. All Rights Reserved.
 * This software is released under the Apache license 2.0
 * This file has been used and modified.
 * Original file can be found on http://foedus.sourceforge.net
 */
package com.icegreen.greenmail.pop3.commands;

import com.icegreen.greenmail.pop3.MaildropLockedException;
import com.icegreen.greenmail.pop3.Pop3Connection;
import com.icegreen.greenmail.pop3.Pop3State;
import com.icegreen.greenmail.user.GreenMailUser;


public class PassCommand
        extends Pop3Command {
    @Override
    public boolean isValidForState(Pop3State state) {

        return !state.isAuthenticated();
    }

    @Override
    public void execute(Pop3Connection conn, Pop3State state,
                        String cmd) {
        GreenMailUser user = state.getUser();
        if (user == null) {
            conn.println("-ERR USER required");

            return;
        }

        int spaceIndex = cmd.indexOf(' ');
        if (spaceIndex < 0 || spaceIndex == cmd.length() - 1) {
            state.setUser(null);
            conn.println("-ERR Required syntax: PASS <password>");

            return;
        }

        try {
            String pass = cmd.substring(spaceIndex + 1);
            state.authenticate(pass);
            conn.println("+OK");
        } catch (MaildropLockedException e) {
            state.setUser(null);
            conn.println("-ERR [IN-USE] " + e.getMessage());
        } catch (Exception e) {
            state.setUser(null);
            log.debug("PASS authentication failed for user <{}>", user.getLogin(), e);
            conn.println("-ERR Authentication failed: " + errorMessage(e));
        }
    }
}
