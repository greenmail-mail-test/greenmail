/*
 * Copyright (c) 2014 Wael Chatila / Icegreen Technologies. All Rights Reserved.
 * This software is released under the Apache license 2.0
 */
package com.icegreen.greenmail.mail;

/**
 * RFC 3461 §4.1 {@code NOTIFY} parameter values for SMTP Delivery Status Notifications.
 */
public enum DsnNotify {
    NEVER,
    SUCCESS,
    FAILURE,
    DELAY
}
