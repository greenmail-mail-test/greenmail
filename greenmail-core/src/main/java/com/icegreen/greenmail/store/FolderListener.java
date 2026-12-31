/*
 * Copyright (c) 2014 Wael Chatila / Icegreen Technologies. All Rights Reserved.
 * This software is released under the Apache license 2.0
 * This file has been modified by the copyright holder.
 * Original file can be found at http://james.apache.org
 */
package com.icegreen.greenmail.store;

import jakarta.mail.Flags;


public interface FolderListener {
    void expunged(int msn);

    void added(int msn);

    void flagsUpdated(int msn, Flags flags, Long uid);

    /**
     * Notifies the silent listener (typically the session executing a {@code .SILENT} {@code STORE})
     * of the updated flags so it can refresh an already-pending external flag update without
     * introducing a new unsolicited {@code FETCH} (RFC 3501 §6.4.6).
     */
    default void flagsUpdatedSilently(int msn, Flags flags, Long uid) {
        // By default, silent listeners ignore their own updates.
    }

    void mailboxDeleted();
}
