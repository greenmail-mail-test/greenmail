package com.icegreen.greenmail.store;

import jakarta.mail.Flags;

import java.util.ArrayList;
import java.util.List;

/**
 * Recording {@link FolderListener} test double for verifying folder notifications.
 */
final class RecordingFolderListener implements FolderListener {
    final List<Integer> added = new ArrayList<>();
    final List<Integer> expunged = new ArrayList<>();
    final List<FlagsUpdate> flagsUpdated = new ArrayList<>();
    final List<FlagsUpdate> flagsUpdatedSilently = new ArrayList<>();
    int mailboxDeletedCount;

    static final class FlagsUpdate {
        final int msn;
        final Flags flags;
        final Long uid;

        FlagsUpdate(int msn, Flags flags, Long uid) {
            this.msn = msn;
            this.flags = flags;
            this.uid = uid;
        }
    }

    @Override
    public void expunged(int msn) {
        expunged.add(msn);
    }

    @Override
    public void added(int msn) {
        added.add(msn);
    }

    @Override
    public void flagsUpdated(int msn, Flags flags, Long uid) {
        flagsUpdated.add(new FlagsUpdate(msn, flags, uid));
    }

    @Override
    public void flagsUpdatedSilently(int msn, Flags flags, Long uid) {
        flagsUpdatedSilently.add(new FlagsUpdate(msn, flags, uid));
    }

    @Override
    public void mailboxDeleted() {
        mailboxDeletedCount++;
    }
}
