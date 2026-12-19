package com.icegreen.greenmail.store;

import jakarta.mail.internet.MimeMessage;

import java.util.Date;

/**
 * Test-only subclass exposing {@link StoredMessage}'s package-private constructor for cross-package tests.
 */
public class TestStoredMessage extends StoredMessage {
    public TestStoredMessage(MimeMessage mimeMessage, Date receivedDate, long uid) {
        super(mimeMessage, receivedDate, uid);
    }
}
