/*
 * Copyright (c) 2014 Wael Chatila / Icegreen Technologies. All Rights Reserved.
 * This software is released under the Apache license 2.0
 */
package com.icegreen.greenmail.pop3;

import com.icegreen.greenmail.store.FolderException;

/**
 * Thrown when a POP3 maildrop is already locked by another active POP3 session (RFC 1939 §4).
 */
public class MaildropLockedException extends FolderException {
    private static final long serialVersionUID = 1L;

    public MaildropLockedException(String message) {
        super(message);
    }
}
