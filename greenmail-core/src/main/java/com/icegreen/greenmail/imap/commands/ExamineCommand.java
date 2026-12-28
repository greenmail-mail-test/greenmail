/*
 * Copyright (c) 2014 Wael Chatila / Icegreen Technologies. All Rights Reserved.
 * This software is released under the Apache license 2.0
 * This file has been modified by the copyright holder.
 * Original file can be found at http://james.apache.org
 */
package com.icegreen.greenmail.imap.commands;

/**
 * Handles processing for the EXAMINE IMAP command (RFC 3501 §6.3.2).
 *
 * @author Darrell DeBoer <darrell@apache.org>
 */
class ExamineCommand extends SelectCommand {
    public static final String NAME = "EXAMINE";

    ExamineCommand() {
        super(NAME);
    }

    @Override
    protected boolean isReadOnly() {
        return true;
    }
}
