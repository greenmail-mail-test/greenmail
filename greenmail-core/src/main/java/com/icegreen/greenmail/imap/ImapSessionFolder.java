/*
 * Copyright (c) 2014 Wael Chatila / Icegreen Technologies. All Rights Reserved.
 * This software is released under the Apache license 2.0
 * This file has been modified by the copyright holder.
 * Original file can be found at http://james.apache.org
 */
package com.icegreen.greenmail.imap;

import com.icegreen.greenmail.foedus.util.MsgRangeFilter;
import com.icegreen.greenmail.imap.commands.IdRange;
import com.icegreen.greenmail.mail.MovingMessage;
import com.icegreen.greenmail.store.FolderException;
import com.icegreen.greenmail.store.FolderListener;
import com.icegreen.greenmail.store.MailFolder;
import com.icegreen.greenmail.store.StoredMessage;
import jakarta.mail.Flags;
import jakarta.mail.Message;
import jakarta.mail.MessagingException;
import jakarta.mail.UIDFolder;
import jakarta.mail.internet.MimeMessage;
import jakarta.mail.search.SearchTerm;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

public final class ImapSessionFolder implements MailFolder, FolderListener, UIDFolder {
    private static final int[] EMPTY_EXPUNGED = new int[0];

    private volatile MailFolder folder;
    private ImapSession session;
    private boolean readonly;
    private final Object pendingUpdatesLock = new Object();
    private boolean sizeChanged;
    private int pendingExistsCount = -1;
    private long expungeRevision;
    private final List<Integer> expungedMsns = new LinkedList<>();
    private final Map<Integer, FlagUpdate> modifiedFlags = new TreeMap<>();

    public ImapSessionFolder(MailFolder folder, ImapSession session, boolean readonly) {
        this.folder = folder;
        this.session = session;
        this.readonly = readonly;
        // TODO make this a weak reference (or make sure deselect() is *always* called).
        this.folder.addListener(this);
    }

    public void deselect() {
        final MailFolder currentFolder;
        synchronized (pendingUpdatesLock) {
            currentFolder = folder;
            folder = null;
        }
        if (currentFolder != null) {
            currentFolder.removeListener(this);
        }
    }

    @Override
    public int getMsn(long uid) throws FolderException {
        MailFolder currentFolder = folder;
        if (currentFolder == null) {
            throw new FolderException("No mailbox selected.");
        }
        long[] uids = currentFolder.getMessageUids();
        for (int i = 0; i < uids.length; i++) {
            long messageUid = uids[i];
            if (uid == messageUid) {
                return adjustMsnForExpunged(i + 1);
            }
        }
        throw new FolderException("No such message with uid " + uid + " in folder " + currentFolder.getName());
    }

    @Override
    public void signalDeletion() {
        folder.signalDeletion();
    }

    @Override
    public List<StoredMessage> getMessages(MsgRangeFilter msgRangeFilter) {
        return folder.getMessages(msgRangeFilter);
    }

    @Override
    public List<StoredMessage> getMessages() {
        return folder.getMessages();
    }

    @Override
    public List<StoredMessage> getNonDeletedMessages() {
        return folder.getNonDeletedMessages();
    }

    public boolean isReadonly() {
        return readonly;
    }

    /**
     * Returns the underlying backing {@link MailFolder}, or {@code null} if this session folder
     * has been deselected.
     */
    public MailFolder getUnderlyingFolder() {
        return folder;
    }

    public int[] getExpunged() {
        synchronized (pendingUpdatesLock) {
            int[] expungedMsnsArray = new int[this.expungedMsns.size()];
            for (int i = 0; i < expungedMsnsArray.length; i++) {
                int msn = this.expungedMsns.get(i);
                expungedMsnsArray[i] = msn;
            }
            this.expungedMsns.clear();
            if (expungedMsnsArray.length > 0) {
                this.expungeRevision++;
                this.pendingExistsCount = -1;
                if (!modifiedFlags.isEmpty()) {
                    renumberModifiedFlagsAfterExpunges(expungedMsnsArray);
                }
            }
            return expungedMsnsArray;
        }
    }

    private void renumberModifiedFlagsAfterExpunges(int[] expungedMsnsArray) {
        Map<Integer, FlagUpdate> current = new TreeMap<>(modifiedFlags);
        for (int expungedMsn : expungedMsnsArray) {
            Map<Integer, FlagUpdate> next = new TreeMap<>();
            for (FlagUpdate update : current.values()) {
                int msn = update.getMsn();
                if (msn < expungedMsn) {
                    next.put(msn, update);
                } else if (msn > expungedMsn) {
                    int shifted = msn - 1;
                    next.put(shifted, new FlagUpdate(shifted, update.getUid(), update.getFlags()));
                }
            }
            current = next;
        }
        modifiedFlags.clear();
        modifiedFlags.putAll(current);
    }

    public List<ImapSessionFolder.FlagUpdate> getFlagUpdates() {
        synchronized (pendingUpdatesLock) {
            if (modifiedFlags.isEmpty()) {
                return Collections.emptyList();
            }

            List<FlagUpdate> retVal = new ArrayList<>(modifiedFlags.values());
            modifiedFlags.clear();
            return retVal;
        }
    }

    /**
     * Atomically drains pending mailbox updates for unsolicited responses.
     */
    PendingUpdates drainPendingUpdates(boolean omitExpunged) {
        synchronized (pendingUpdatesLock) {
            boolean hadSizeChange = this.sizeChanged;
            int existsCount = this.pendingExistsCount;
            this.sizeChanged = false;
            this.pendingExistsCount = -1;

            List<FlagUpdate> flagUpdates = this.modifiedFlags.isEmpty()
                    ? Collections.emptyList()
                    : new ArrayList<>(this.modifiedFlags.values());
            this.modifiedFlags.clear();

            int[] expunged;
            int remainingExpungedCount;
            if (omitExpunged || this.expungedMsns.isEmpty()) {
                expunged = EMPTY_EXPUNGED;
                remainingExpungedCount = this.expungedMsns.size();
            } else {
                expunged = new int[this.expungedMsns.size()];
                for (int i = 0; i < expunged.length; i++) {
                    expunged[i] = this.expungedMsns.get(i);
                }
                this.expungedMsns.clear();
                this.expungeRevision++;
                remainingExpungedCount = 0;
            }
            return new PendingUpdates(hadSizeChange, existsCount, flagUpdates, expunged, remainingExpungedCount);
        }
    }

    /**
     * Atomically drains pending flag and expunge updates without clearing any pending size change.
     */
    PendingUpdates drainFlagAndExpungedUpdates() {
        synchronized (pendingUpdatesLock) {
            List<FlagUpdate> flagUpdates = this.modifiedFlags.isEmpty()
                    ? Collections.emptyList()
                    : new ArrayList<>(this.modifiedFlags.values());
            this.modifiedFlags.clear();

            int[] expunged;
            if (this.expungedMsns.isEmpty()) {
                expunged = EMPTY_EXPUNGED;
            } else {
                expunged = new int[this.expungedMsns.size()];
                for (int i = 0; i < expunged.length; i++) {
                    expunged[i] = this.expungedMsns.get(i);
                }
                this.expungedMsns.clear();
                this.expungeRevision++;
                // Reset cached pre-expunge EXISTS count so a later unsolicitedResponses()
                // recomputes EXISTS against the post-expunge mailbox size.
                this.pendingExistsCount = -1;
            }
            return new PendingUpdates(false, -1, flagUpdates, expunged, 0);
        }
    }

    @Override
    public void expunged(int msn) {
        synchronized (pendingUpdatesLock) {
            expungedMsns.add(msn);
            expungeRevision++;
        }
    }

    @Override
    public void added(int msn) {
        synchronized (pendingUpdatesLock) {
            sizeChanged = true;
            // Account for any expunges not yet reported to the client so EXISTS reflects
            // the pre-EXPUNGE client-visible mailbox size.
            int clientVisibleCount = msn + expungedMsns.size();
            if (clientVisibleCount > pendingExistsCount) {
                pendingExistsCount = clientVisibleCount;
            }
        }
    }

    @Override
    public void flagsUpdated(int msn, Flags flags, Long uid) {
        synchronized (pendingUpdatesLock) {
            // Translate the folder's current post-expunge MSN into this session's client-visible
            // MSN because unsolicited FETCH (FLAGS ...) responses are emitted before EXPUNGE
            // (and EXPUNGE is suppressed during FETCH/STORE/SEARCH per RFC 3501 §7.4.1).
            int clientMsn = adjustMsnForExpunged(msn);
            // This will overwrite any earlier changes
            modifiedFlags.put(clientMsn, new FlagUpdate(clientMsn, uid, flags));
        }
    }

    @Override
    public void flagsUpdatedSilently(int msn, Flags flags, Long uid) {
        synchronized (pendingUpdatesLock) {
            int clientMsn = adjustMsnForExpunged(msn);
            FlagUpdate existing = modifiedFlags.get(clientMsn);
            if (existing != null) {
                // RFC 3501 §6.4.6: An external flag change was already pending for this message;
                // refresh it with the post-STORE flags so the client does not receive stale flags.
                Long effectiveUid = uid != null ? uid : existing.getUid();
                modifiedFlags.put(clientMsn, new FlagUpdate(clientMsn, effectiveUid, flags));
            }
        }
    }

    @Override
    public void mailboxDeleted() {
        MailFolder currentFolder = folder;
        String folderName = currentFolder != null ? currentFolder.getName() : "";
        session.closeConnection("Mailbox " + folderName + " has been deleted");
    }

    @Override
    public String getName() {
        return folder.getName();
    }

    @Override
    public String getFullName() {
        MailFolder currentFolder = folder;
        return currentFolder != null ? currentFolder.getFullName() : null;
    }

    @Override
    public Flags getAvailableFlags() {
        return folder.getAvailableFlags();
    }

    @Override
    public Flags getPermanentFlags() {
        // RFC 3501 §§6.3.2, 7.1: No permanent flag changes are permitted on a read-only (EXAMINE) selection.
        if (readonly) {
            return new Flags();
        }
        MailFolder currentFolder = folder;
        return currentFolder != null ? currentFolder.getPermanentFlags() : new Flags();
    }

    @Override
    public int getMessageCount() {
        return folder.getMessageCount();
    }

    /**
     * Returns the client-visible message count for this session, accounting for expunges
     * that have not yet been reported via untagged {@code EXPUNGE} responses (RFC 3501 §7.4.1).
     */
    public int getVisibleMessageCount() {
        MailFolder currentFolder = folder;
        if (currentFolder == null) {
            return 0;
        }
        // Read message count outside pendingUpdatesLock to match HierarchicalFolder lock ordering
        // (mailMessages -> mailboxListeners -> pendingUpdatesLock) and avoid deadlock.
        int currentCount = currentFolder.getMessageCount();
        synchronized (pendingUpdatesLock) {
            return currentCount + expungedMsns.size();
        }
    }

    @Override
    public int getRecentCount(boolean reset) {
        return folder.getRecentCount(reset);
    }

    @Override
    public long getUidValidity() {
        return folder.getUidValidity();
    }

    @Override
    public int getFirstUnseen() {
        return adjustMsnForExpunged(folder.getFirstUnseen());
    }

    /**
     * Adjust an actual mailbox msn for the expunged messages in this mailbox that have not
     * yet been notified.
     */
    public int adjustMsnForExpunged(int absoluteMsn) {
        if (absoluteMsn <= 0) {
            return absoluteMsn;
        }
        synchronized (pendingUpdatesLock) {
            return adjustMsnForExpunged(absoluteMsn, expungedMsns);
        }
    }

    private static int adjustMsnForExpunged(int absoluteMsn, List<Integer> expungedSnapshot) {
        if (absoluteMsn <= 0 || expungedSnapshot.isEmpty()) {
            return absoluteMsn;
        }
        int correctedMsn = absoluteMsn;
        // Loop through the expunged list backwards, inverting each expunge in reverse
        // chronological order (m' >= e -> m' + 1).
        for (int i = expungedSnapshot.size() - 1; i >= 0; i--) {
            int expunged = expungedSnapshot.get(i);
            if (expunged <= correctedMsn) {
                correctedMsn++;
            }
        }
        return correctedMsn;
    }

    @Override
    public boolean isSelectable() {
        return folder.isSelectable();
    }

    @Override
    public int getUnseenCount() {
        return folder.getUnseenCount();
    }

    @Override
    public long appendMessage(MimeMessage message, Flags flags, Date receivedDate) {
        return folder.appendMessage(message, flags, receivedDate);
    }

    @Override
    public void store(MovingMessage mail) throws Exception {
        folder.store(mail);
    }

    @Override
    public void store(MimeMessage mail) throws Exception {
        folder.store(mail);
    }

    @Override
    public StoredMessage getMessage(long uid) {
        MailFolder currentFolder = folder;
        return currentFolder != null ? currentFolder.getMessage(uid) : null;
    }

    @Override
    public long[] getMessageUids() {
        MailFolder currentFolder = folder;
        return currentFolder != null ? currentFolder.getMessageUids() : new long[0];
    }

    @Override
    public void expunge() throws FolderException {
        MailFolder currentFolder = folder;
        if (currentFolder != null) {
            currentFolder.expunge();
        }
    }

    @Override
    public void expunge(IdRange[] idRanges) {
        MailFolder currentFolder = folder;
        if (currentFolder != null) {
            currentFolder.expunge(idRanges);
        }
    }

    @Override
    public long[] search(SearchTerm searchTerm) {
        return search(searchTerm, true);
    }

    /**
     * Captures a consistent snapshot of the backing folder's messages and this session's pending
     * expunged MSNs at a matching {@code expungeRevision}, or {@code null} if this session folder
     * has been deselected.
     */
    public MessageSnapshot captureSnapshot() {
        MailFolder currentFolder = folder;
        if (currentFolder == null) {
            return null;
        }

        List<StoredMessage> messages = Collections.emptyList();
        List<Integer> expungedSnapshot = Collections.emptyList();
        // Capture the folder snapshot and pending expunged MSNs at a consistent revision so
        // concurrent expunges cannot shift MSNs out from under the snapshot.
        for (int attempt = 0; attempt < 32; attempt++) {
            long revBefore;
            synchronized (pendingUpdatesLock) {
                if (folder == null) {
                    return null;
                }
                revBefore = expungeRevision;
                expungedSnapshot = expungedMsns.isEmpty() ? Collections.emptyList() : new ArrayList<>(expungedMsns);
            }
            messages = currentFolder.getMessages();
            synchronized (pendingUpdatesLock) {
                if (folder == null) {
                    return null;
                }
                if (revBefore == expungeRevision) {
                    break;
                }
            }
        }
        return new MessageSnapshot(messages, expungedSnapshot);
    }

    /**
     * Evaluates {@code searchTerm} against a consistent snapshot of the backing folder and this
     * session's pending expunges, returning either UIDs ({@code useUids == true}) or client-visible
     * pre-EXPUNGE MSNs ({@code useUids == false}) in a single pass so concurrent expunges cannot
     * invalidate matched UID-to-MSN lookups.
     */
    public long[] search(SearchTerm searchTerm, boolean useUids) {
        MessageSnapshot snapshot = captureSnapshot();
        if (snapshot == null) {
            return new long[0];
        }
        return search(snapshot, searchTerm, useUids);
    }

    /**
     * Evaluates {@code searchTerm} against a pre-captured {@link MessageSnapshot}, returning each
     * matched {@link StoredMessage} paired with its pre-EXPUNGE client-visible MSN in ascending
     * mailbox order.
     */
    public static List<MatchedMessage> matchMessages(MessageSnapshot snapshot, SearchTerm searchTerm) {
        List<StoredMessage> messages = snapshot.getMessages();
        int visibleCount = snapshot.getVisibleMessageCount();
        List<MatchedMessage> matched = new ArrayList<>();
        for (int i = 0; i < messages.size(); i++) {
            StoredMessage mailMessage = messages.get(i);
            int adjustedMsn = snapshot.getClientMsn(i);
            boolean isLastMsn = adjustedMsn == visibleCount;
            boolean isLastUid = i == messages.size() - 1;
            if (mailMessage.match(searchTerm, adjustedMsn, isLastMsn, isLastUid)) {
                matched.add(new MatchedMessage(mailMessage, adjustedMsn));
            }
        }
        return matched;
    }

    /**
     * Evaluates {@code searchTerm} against a pre-captured {@link MessageSnapshot}.
     */
    public static long[] search(MessageSnapshot snapshot, SearchTerm searchTerm, boolean useUids) {
        List<MatchedMessage> matched = matchMessages(snapshot, searchTerm);
        long[] result = new long[matched.size()];
        for (int i = 0; i < result.length; i++) {
            MatchedMessage entry = matched.get(i);
            result[i] = useUids ? entry.getMessage().getUid() : (long) entry.getClientMsn();
        }
        return result;
    }

    @Override
    public long copyMessage(long uid, MailFolder toFolder) throws FolderException {
        MailFolder currentFolder = folder;
        if (currentFolder == null) {
            throw new FolderException("No mailbox selected.");
        }
        return currentFolder.copyMessage(uid, toFolder);
    }

    @Override
    public long moveMessage(long uid, MailFolder toFolder) throws FolderException {
        MailFolder currentFolder = folder;
        if (currentFolder == null) {
            throw new FolderException("No mailbox selected.");
        }
        return currentFolder.moveMessage(uid, toFolder);
    }

    @Override
    public void addListener(FolderListener listener) {
        MailFolder currentFolder = folder;
        if (currentFolder != null) {
            currentFolder.addListener(listener);
        }
    }

    @Override
    public void removeListener(FolderListener listener) {
        MailFolder currentFolder = folder;
        if (currentFolder != null) {
            currentFolder.removeListener(listener);
        }
    }

    @Override
    public void setFlags(Flags flags, boolean value, long uid, FolderListener silentListener, boolean addUid) throws FolderException {
        MailFolder currentFolder = folder;
        if (currentFolder == null) {
            throw new FolderException("No mailbox selected.");
        }
        currentFolder.setFlags(flags, value, uid, silentListener, addUid);
    }

    @Override
    public void replaceFlags(Flags flags, long uid, FolderListener silentListener, boolean addUid) throws FolderException {
        MailFolder currentFolder = folder;
        if (currentFolder == null) {
            throw new FolderException("No mailbox selected.");
        }
        currentFolder.replaceFlags(flags, uid, silentListener, addUid);
    }

    @Override
    public void deleteAllMessages() {
        folder.deleteAllMessages();
    }

    public boolean isSizeChanged() {
        synchronized (pendingUpdatesLock) {
            return sizeChanged;
        }
    }

    public void setSizeChanged(boolean sizeChanged) {
        synchronized (pendingUpdatesLock) {
            this.sizeChanged = sizeChanged;
            if (!sizeChanged) {
                this.pendingExistsCount = -1;
            }
        }
    }

    private UIDFolder unwrapUIDFolder() {
        if (folder instanceof UIDFolder) {
            return (UIDFolder) folder;
        }
        throw new IllegalStateException("No UIDFolder supported by "+ folder.getClass());
    }

    @Override
    public long getUIDValidity() throws MessagingException {
        return unwrapUIDFolder().getUIDValidity();
    }

    @Override
    public Message getMessageByUID(long uid) throws MessagingException {
        return unwrapUIDFolder().getMessageByUID(uid);
    }

    @Override
    public Message[] getMessagesByUID(long start, long end) throws MessagingException {
        return unwrapUIDFolder().getMessagesByUID(start, end);
    }

    @Override
    public Message[] getMessagesByUID(long[] uids) throws MessagingException {
        return unwrapUIDFolder().getMessagesByUID(uids);
    }

    @Override
    public long getUID(Message message) throws MessagingException {
        return unwrapUIDFolder().getUID(message);
    }

    @Override
    public long getUIDNext() {
        return folder.getUIDNext();
    }

    /**
     * Consistent point-in-time snapshot of a selected mailbox's surviving messages alongside this
     * session's pending unnotified expunged MSNs.
     */
    public static final class MessageSnapshot {
        private final List<StoredMessage> messages;
        private final List<Integer> expungedMsns;

        MessageSnapshot(List<StoredMessage> messages, List<Integer> expungedMsns) {
            this.messages = messages;
            this.expungedMsns = expungedMsns;
        }

        public List<StoredMessage> getMessages() {
            return messages;
        }

        public int getVisibleMessageCount() {
            return messages.size() + expungedMsns.size();
        }

        public int getClientMsn(int index) {
            return adjustMsnForExpunged(index + 1, expungedMsns);
        }
    }

    /**
     * A {@link StoredMessage} matched against a {@link MessageSnapshot}, paired with its
     * session-consistent pre-EXPUNGE message sequence number.
     */
    public static final class MatchedMessage {
        private final StoredMessage message;
        private final int clientMsn;

        MatchedMessage(StoredMessage message, int clientMsn) {
            this.message = message;
            this.clientMsn = clientMsn;
        }

        public StoredMessage getMessage() {
            return message;
        }

        public int getClientMsn() {
            return clientMsn;
        }
    }

    static final class PendingUpdates {
        private final boolean sizeChanged;
        private final int existsCount;
        private final List<FlagUpdate> flagUpdates;
        private final int[] expunged;
        private final int pendingExpungedCount;

        PendingUpdates(boolean sizeChanged, int existsCount, List<FlagUpdate> flagUpdates,
                       int[] expunged, int pendingExpungedCount) {
            this.sizeChanged = sizeChanged;
            this.existsCount = existsCount;
            this.flagUpdates = flagUpdates;
            this.expunged = expunged;
            this.pendingExpungedCount = pendingExpungedCount;
        }

        boolean isSizeChanged() {
            return sizeChanged;
        }

        int getExistsCount() {
            return existsCount;
        }

        List<FlagUpdate> getFlagUpdates() {
            return flagUpdates;
        }

        int[] getExpunged() {
            return expunged;
        }

        int getPendingExpungedCount() {
            return pendingExpungedCount;
        }
    }

    static final class FlagUpdate {
        private int msn;
        private Long uid;
        private Flags flags;

        public FlagUpdate(int msn, Long uid, Flags flags) {
            this.msn = msn;
            this.uid = uid;
            this.flags = flags;
        }

        public int getMsn() {
            return msn;
        }

        public Long getUid() {
            return uid;
        }

        public Flags getFlags() {
            return flags;
        }
    }

}
