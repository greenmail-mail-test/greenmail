/*
 * Copyright (c) 2014 Wael Chatila / Icegreen Technologies. All Rights Reserved.
 * This software is released under the Apache license 2.0
 * This file has been used and modified.
 * Original file can be found on http://foedus.sourceforge.net
 */
package com.icegreen.greenmail.pop3.commands;

import com.icegreen.greenmail.pop3.Pop3Connection;
import com.icegreen.greenmail.pop3.Pop3State;


public class QuitCommand
        extends Pop3Command {
    @Override
    public boolean isValidForState(Pop3State state) {

        return true;
    }

    @Override
    public void execute(Pop3Connection conn, Pop3State state,
                        String cmd) {
        if (!requireNoArguments(cmd, "QUIT", conn)) {
            return;
        }
        try {
            state.expungeDeleted();
            state.releaseLock();

            conn.println("+OK bye see you soon");
            conn.quit();
        } catch (Exception me) {
            state.releaseLock();
            log.warn("QUIT command failed to expunge deleted messages", me);
            conn.println("-ERR Signing off, but message deletion failed");
            conn.quit();
        }
    }
}
