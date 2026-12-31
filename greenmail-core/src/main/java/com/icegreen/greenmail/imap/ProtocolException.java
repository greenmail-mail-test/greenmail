/*
 * Copyright (c) 2014 Wael Chatila / Icegreen Technologies. All Rights Reserved.
 * This software is released under the Apache license 2.0
 * This file has been modified by the copyright holder.
 * Original file can be found at http://james.apache.org
 */
package com.icegreen.greenmail.imap;

/**
 * @author Darrell DeBoer &lt;darrell@apache.org&gt;
 */
public class ProtocolException extends Exception {
    static final long serialVersionUID = -8903976326699432941L;
    private final boolean closeConnection;

    public ProtocolException(String s) {
        this(s, false);
    }

    public ProtocolException(String s, boolean closeConnection) {
        super(s);
        this.closeConnection = closeConnection;
    }

    public ProtocolException(String s, Throwable cause) {
        super(s, cause);
        this.closeConnection = false;
    }

    /**
     * Returns {@code true} if the protocol error left the command stream unsynchronizable
     * (for example, an oversized non-synchronizing {@code LITERAL+} whose payload cannot be
     * safely skipped) and the server must close the connection after reporting the error.
     */
    public boolean isCloseConnection() {
        return closeConnection;
    }
}
