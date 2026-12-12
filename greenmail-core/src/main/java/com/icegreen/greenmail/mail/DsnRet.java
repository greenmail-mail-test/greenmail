/*
 * Copyright (c) 2014 Wael Chatila / Icegreen Technologies. All Rights Reserved.
 * This software is released under the Apache license 2.0
 */
package com.icegreen.greenmail.mail;

/**
 * RFC 3461 §4.3 {@code RET} parameter values for SMTP Delivery Status Notifications.
 */
public enum DsnRet {
    /** Return the full message in the DSN. */
    FULL,
    /** Return only the message headers in the DSN. */
    HDRS
}
