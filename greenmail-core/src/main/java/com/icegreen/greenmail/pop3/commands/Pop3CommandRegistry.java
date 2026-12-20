/*
 * Copyright (c) 2014 Wael Chatila / Icegreen Technologies. All Rights Reserved.
 * This software is released under the Apache license 2.0
 * This file has been used and modified.
 * Original file can be found on http://foedus.sourceforge.net
 */
package com.icegreen.greenmail.pop3.commands;

import java.util.Collections;
import java.util.HashMap;
import java.util.Map;


public class Pop3CommandRegistry {
    private static final Map<String, Pop3Command> COMMANDS;

    static {
        Map<String, Pop3Command> map = new HashMap<>();
        map.put("QUIT", new QuitCommand());
        map.put("STAT", new StatCommand());
        map.put("APOP", new ApopCommand());
        map.put("USER", new UserCommand());
        map.put("PASS", new PassCommand());
        map.put("LIST", new ListCommand());
        map.put("UIDL", new UidlCommand());
        map.put("TOP", new TopCommand());
        map.put("RETR", new RetrCommand());
        map.put("DELE", new DeleCommand());
        map.put("NOOP", new NoopCommand());
        map.put("RSET", new RsetCommand());
        map.put("CAPA", new CapaCommand());
        map.put("AUTH", new AuthCommand());
        map.put("STLS", new StlsCommand());
        COMMANDS = Collections.unmodifiableMap(map);
    }

    public Pop3Command getCommand(String name) {
        return COMMANDS.get(name);
    }
}
