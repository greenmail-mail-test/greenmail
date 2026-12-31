/* -------------------------------------------------------------------
 * This software is released under the Apache license 2.0
 * -------------------------------------------------------------------
 */
package com.icegreen.greenmail.store;

import com.icegreen.greenmail.foedus.util.MsgRangeFilter;
import com.icegreen.greenmail.imap.ImapConstants;
import com.icegreen.greenmail.imap.commands.IdRange;
import com.icegreen.greenmail.mail.MovingMessage;
import jakarta.mail.Flags;
import jakarta.mail.Message;
import jakarta.mail.MessagingException;
import jakarta.mail.UIDFolder;
import jakarta.mail.internet.MimeMessage;
import jakarta.mail.search.SearchTerm;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;

/**
 * In-memory mailbox node implementing {@link MailFolder} and {@link UIDFolder}.
 * <p>
 * Lock hierarchy (outermost to innermost):
 * {@code InMemoryStore.hierarchyLock} &rarr; {@code mailMessages} (ordered by {@code folderId}
 * for two-folder moves) &rarr; inner collection monitor &rarr; {@code mailboxListeners} &rarr;
 * listener locks (e.g. {@code ImapSessionFolder.pendingUpdatesLock}).
 * {@code permanentFlags} is a leaf lock that never acquires any other monitor.
 *
 * @author Raimund Klein <raimund.klein@gmx.de>
 */
class HierarchicalFolder implements MailFolder, UIDFolder {
    private static final Flags DEFAULT_FLAGS = new Flags();
    static {
        DEFAULT_FLAGS.add(Flags.Flag.ANSWERED);
        DEFAULT_FLAGS.add(Flags.Flag.DELETED);
        DEFAULT_FLAGS.add(Flags.Flag.DRAFT);
        DEFAULT_FLAGS.add(Flags.Flag.FLAGGED);
        DEFAULT_FLAGS.add(Flags.Flag.SEEN);
    }
    private final Flags permanentFlags = new Flags();

    private static final long MAX_UID = 0xFFFFFFFFL;
    private static final long MAX_UID_VALIDITY = 0xFFFFFFFFL;
    private static final AtomicLong LAST_UID_VALIDITY = new AtomicLong(0);
    private static final AtomicLong NEXT_FOLDER_ID = new AtomicLong(1);

    private static final class HierarchyPosition {
        final HierarchicalFolder parent;
        final String name;

        HierarchyPosition(HierarchicalFolder parent, String name) {
            this.parent = parent;
            this.name = name;
        }
    }

    private final long folderId = NEXT_FOLDER_ID.getAndIncrement();
    private final StoredMessageCollection mailMessages = new ListBasedStoredMessageCollection();
    private final CopyOnWriteArrayList<FolderListener> mailboxListeners = new CopyOnWriteArrayList<>();
    private final Collection<HierarchicalFolder> children = new CopyOnWriteArrayList<>();
    private volatile HierarchyPosition position;
    private volatile boolean isSelectable;
    private final AtomicLong nextUid = new AtomicLong(1);
    private volatile long uidValidity;

    protected HierarchicalFolder(HierarchicalFolder parent, String name) {
        this(parent, name, false);
    }

    protected HierarchicalFolder(HierarchicalFolder parent, String name, boolean selectable) {
        this.position = new HierarchyPosition(parent, name);
        this.isSelectable = selectable;
        this.uidValidity = nextUidValidity();

        // Initialize permanent flags with defaults and indicate support for user flags
        permanentFlags.add(DEFAULT_FLAGS);
        permanentFlags.add(Flags.Flag.USER);
    }

    /**
     * Generates a strictly ascending unsigned 32-bit {@code UIDVALIDITY} value seeded from
     * wall-clock epoch seconds (RFC 3501 §§2.3.1.1, 6.3.3–6.3.5), ensuring deleted/renamed
     * and recreated mailboxes within the same second always receive a strictly greater
     * {@code UIDVALIDITY}.
     */
    static long nextUidValidity() {
        long nowSeconds = Math.max(1L, System.currentTimeMillis() / 1000L);
        long next = LAST_UID_VALIDITY.updateAndGet(prev -> Math.max(nowSeconds, prev + 1));
        if (next > MAX_UID_VALIDITY) {
            throw new IllegalStateException(
                    "UIDVALIDITY value " + next + " does not fit as unsigned 32 bit int " + MAX_UID_VALIDITY);
        }
        return next;
    }

    /**
     * An unmodifiable view of this folder's direct children.
     *
     * @return the children.
     */
    public Collection<HierarchicalFolder> getChildren() {
        return Collections.unmodifiableCollection(children);
    }

    public HierarchicalFolder getParent() {
        return position.parent;
    }

    void moveToNewParent(HierarchicalFolder newParent, String newName) {
        this.position = new HierarchyPosition(newParent, newName);
        if (!newParent.children.contains(this)) {
            newParent.children.add(this);
        }
    }

    HierarchicalFolder getChild(String name) {
        for (HierarchicalFolder child : children) {
            if (child.getName().equalsIgnoreCase(name)) {
                return child;
            }
        }
        return null;
    }


    synchronized HierarchicalFolder createChild(String mailboxName, boolean selectable) throws FolderException {
        if (children.stream().anyMatch(it -> mailboxName.equalsIgnoreCase(it.getName()))) {
            throw new FolderException("Mailbox " + mailboxName + " already exists in " + getName());
        }
        HierarchicalFolder child = new HierarchicalFolder(this, mailboxName, selectable);
        children.add(child);
        return child;
    }

    boolean removeChild(HierarchicalFolder toDelete) {
        return children.remove(toDelete);
    }

    boolean hasChildren() {
        return !children.isEmpty();
    }

    @Override
    public String getName() {
        return position.name;
    }

    public void setName(String name) {
        this.position = new HierarchyPosition(this.position.parent, name);
    }

    @Override
    public String getFullName() {
        HierarchyPosition current = this.position;
        return current.parent == null
                ? current.name
                : current.parent.getFullName() + ImapConstants.HIERARCHY_DELIMITER_CHAR + current.name;
    }

    @Override
    public Flags getAvailableFlags() {
        // RFC 3501 §§6.3.1, 7.2.6: FLAGS includes system flags and defined user keywords,
        // excluding the \* permanent-flags wildcard (Flags.Flag.USER).
        synchronized (permanentFlags) {
            Flags available = new Flags(permanentFlags);
            available.remove(Flags.Flag.USER);
            return available;
        }
    }

    @Override
    public Flags getPermanentFlags() {
        synchronized (permanentFlags) {
            return new Flags(permanentFlags);
        }
    }

    @Override
    public int getMessageCount() {
        synchronized (mailMessages) {
            return mailMessages.size();
        }
    }

    @Override
    public long getUidValidity() {
        return uidValidity;
    }

    void setUidValidity(long uidValidity) {
        if (uidValidity < 1L || uidValidity > MAX_UID_VALIDITY) {
            throw new IllegalArgumentException(
                    "UIDVALIDITY value " + uidValidity + " must be in range 1.." + MAX_UID_VALIDITY);
        }
        this.uidValidity = uidValidity;
    }

    @Override
    public long getUIDNext() {
        synchronized (mailMessages) {
            return nextUid.get();
        }
    }

    @Override
    public int getUnseenCount() {
        int count = 0;
        synchronized (mailMessages) {
            for (StoredMessage message : mailMessages) {
                if (!message.isSet(Flags.Flag.SEEN)) {
                    count++;
                }
            }
        }
        return count;
    }

    /**
     * Returns the 1-based index of the first unseen message. Unless there are outstanding
     * expunge responses in the ImapSessionMailbox, this will correspond to the MSN for
     * the first unseen.
     */
    @Override
    public int getFirstUnseen() {
        synchronized (mailMessages) {
            return mailMessages.getFirstUnseen();
        }
    }

    @Override
    public int getRecentCount(boolean reset) {
        int count = 0;
        synchronized (mailMessages) {
            for (StoredMessage message : mailMessages) {
                if (message.isSet(Flags.Flag.RECENT)) {
                    count++;
                    if (reset) {
                        message.setFlag(Flags.Flag.RECENT, false);
                    }
                }
            }
        }
        return count;
    }

    @Override
    public int getMsn(long uid) throws FolderException {
        synchronized (mailMessages) {
            return mailMessages.getMsn(uid);
        }
    }

    @Override
    public void signalDeletion() {
        // CopyOnWriteArrayList iterates a point-in-time snapshot without holding mailboxListeners,
        // so callbacks can safely detach or perform socket I/O without deadlock or CME.
        for (FolderListener listener : mailboxListeners) {
            listener.mailboxDeleted();
        }
    }

    @Override
    public List<StoredMessage> getMessages(MsgRangeFilter range) {
        if (range == null) {
            return Collections.emptyList();
        }
        synchronized (mailMessages) {
            return mailMessages.getMessages(range);
        }
    }

    @Override
    public List<StoredMessage> getMessages() {
        synchronized (mailMessages) {
            return mailMessages.getMessages();
        }
    }

    @Override
    public List<StoredMessage> getNonDeletedMessages() {
        List<StoredMessage> ret = new ArrayList<>();

        synchronized (mailMessages) {
            for (StoredMessage mailMessage : mailMessages) {
                if (!mailMessage.isSet(Flags.Flag.DELETED)) {
                    ret.add(mailMessage);
                }
            }
        }

        return ret;
    }

    @Override
    public boolean isSelectable() {
        return isSelectable;
    }

    public void setSelectable(boolean selectable) {
        isSelectable = selectable;
    }

    @Override
    public long appendMessage(MimeMessage message,
                              Flags flags,
                              Date receivedDate) {
        Objects.requireNonNull(message, "message must not be null");
        try {
            if (flags != null) {
                message.setFlags(flags, true);
            }
            message.setFlag(Flags.Flag.RECENT, true);
        } catch (MessagingException e) {
            throw new IllegalStateException("Can not set flags", e);
        }
        Date effectiveReceivedDate = receivedDate != null ? new Date(receivedDate.getTime()) : new Date();
        StoredMessage storedMessage = new StoredMessage(message,
                effectiveReceivedDate, 0L);
        return assignUidStoreAndNotifyListeners(storedMessage);
    }

    private void recordUserFlags(Flags flags) {
        if (flags != null) {
            final String[] userFlags = flags.getUserFlags();
            if (userFlags != null && userFlags.length > 0) {
                synchronized (permanentFlags) {
                    for (String userFlag : userFlags) {
                        if (userFlag != null && !userFlag.isEmpty() && !permanentFlags.contains(userFlag)) {
                            permanentFlags.add(userFlag);
                        }
                    }
                }
            }
        }
    }

    private long allocateUidUnderLock() {
        long uid = nextUid.get();
        if (uid > MAX_UID) {
            throw new IllegalStateException(
                    "UID value " + uid + " exceeds unsigned 32-bit maximum " + MAX_UID);
        }
        nextUid.set(uid + 1);
        return uid;
    }

    private long assignUidStoreAndNotifyListeners(StoredMessage storedMessage) {
        // Record any new user keywords before making the message visible so concurrent
        // SELECT/FETCH observers see both the message and its defined keywords.
        recordUserFlags(storedMessage.getFlags());

        synchronized (mailMessages) {
            // Allocate UID, append, and notify listeners atomically under mailMessages so UIDs are
            // strictly ascending with MSNs, UIDNEXT never advances ahead of visible messages, and
            // EXISTS/EXPUNGE listener events remain strictly linearized (RFC 3501 §§2.3.1.1, 5.2).
            return appendPreparedUnderLock(storedMessage);
        }
    }

    private long appendPreparedUnderLock(StoredMessage storedMessage) {
        long uid = allocateUidUnderLock();
        storedMessage.setUid(uid);
        mailMessages.add(storedMessage);
        int newMsn = mailMessages.size();
        notifyAdded(newMsn);
        return uid;
    }

    private void notifyAdded(int newMsn) {
        synchronized (mailboxListeners) {
            for (FolderListener listener : mailboxListeners) {
                listener.added(newMsn);
            }
        }
    }

    private void notifyExpunged(int msn) {
        synchronized (mailboxListeners) {
            for (FolderListener listener : mailboxListeners) {
                listener.expunged(msn);
            }
        }
    }

    private static Flags sanitizeClientMutableFlags(Flags flags) {
        if (flags == null) {
            return new Flags();
        }
        Flags sanitized = new Flags(flags);
        // RFC 3501 §2.3.2: \Recent cannot be altered by clients; \* (USER) is only a PERMANENTFLAGS indicator.
        sanitized.remove(Flags.Flag.RECENT);
        sanitized.remove(Flags.Flag.USER);
        return sanitized;
    }

    @Override
    public void setFlags(Flags flags, boolean value, long uid, FolderListener silentListener, boolean addUid) throws FolderException {
        Flags effectiveFlags = sanitizeClientMutableFlags(flags);
        synchronized (mailMessages) {
            int msn = getMsn(uid);
            StoredMessage message = mailMessages.get(msn - 1);

            message.setFlags(effectiveFlags, value);

            if (value) {
                recordUserFlags(effectiveFlags);
            }

            Long uidNotification = addUid ? uid : null;
            notifyFlagUpdate(msn, message.getFlags(), uidNotification, silentListener);
        }
    }

    @Override
    public void replaceFlags(Flags flags, long uid, FolderListener silentListener, boolean addUid) throws FolderException {
        Flags effectiveFlags = sanitizeClientMutableFlags(flags);
        synchronized (mailMessages) {
            int msn = getMsn(uid);
            StoredMessage message = mailMessages.get(msn - 1);
            // Clear every currently set flag, not only the system flags in ALL_FLAGS, so the
            // replace form of STORE also drops user keywords. getFlags() returns a copy, so
            // clearing from it while mutating the message is safe. Preserve \Recent because
            // RFC 3501 §2.3.2 forbids clients from altering it.
            Flags flagsToClear = message.getFlags();
            flagsToClear.remove(Flags.Flag.RECENT);
            message.setFlags(flagsToClear, false);
            message.setFlags(effectiveFlags, true);

            recordUserFlags(effectiveFlags);

            Long uidNotification = addUid ? uid : null;
            notifyFlagUpdate(msn, message.getFlags(), uidNotification, silentListener);
        }
    }

    private void notifyFlagUpdate(int msn, Flags flags, Long uidNotification, FolderListener silentListener) {
        synchronized (mailboxListeners) {
            for (FolderListener listener : mailboxListeners) {
                Flags listenerCopy = new Flags(flags);
                if (listener == silentListener) {
                    listener.flagsUpdatedSilently(msn, listenerCopy, uidNotification);
                } else {
                    listener.flagsUpdated(msn, listenerCopy, uidNotification);
                }
            }
        }
    }

    @Override
    public void deleteAllMessages() {
        synchronized (mailMessages) {
            mailMessages.clear();
        }
    }

    @Override
    public void store(MovingMessage mail) {
        Objects.requireNonNull(mail, "mail must not be null");
        store(mail.getMessage());
    }


    @Override
    public void store(MimeMessage message) {
        Date receivedDate = new Date();
        Flags flags = new Flags();
        appendMessage(message, flags, receivedDate);
    }

    @Override
    public StoredMessage getMessage(long uid) {
        synchronized (mailMessages) {
            for (StoredMessage mailMessage : mailMessages) {
                if (mailMessage.getUid() == uid) {
                    return mailMessage;
                }
            }
        }
        return null;
    }

    @Override
    public long[] getMessageUids() {
        synchronized (mailMessages) {
            return mailMessages.getMessageUids();
        }
    }

    @Override
    public long[] search(SearchTerm searchTerm) {
        if (searchTerm == null) {
            return new long[0];
        }
        List<StoredMessage> matchedMessages = new ArrayList<>();

        synchronized (mailMessages) {
            for (int i = 0; i < mailMessages.size(); i++) {
                StoredMessage mailMessage = mailMessages.get(i);
                // Evaluate with thread-local MSN and last-message state so concurrent sessions
                // do not clobber shared StoredMessage instances (RFC 3501 §2.3.1.2 / §9).
                if (mailMessage.match(searchTerm, i + 1, i == mailMessages.size() - 1)) {
                    matchedMessages.add(mailMessage);
                }
            }
        }

        long[] matchedUids = new long[matchedMessages.size()];
        for (int i = 0; i < matchedUids.length; i++) {
            StoredMessage storedMessage = matchedMessages.get(i);
            long uid = storedMessage.getUid();
            matchedUids[i] = uid;
        }
        return matchedUids;
    }

    @Override
    public long copyMessage(long uid, MailFolder toFolder)
            throws FolderException {
        if (toFolder == null) {
            throw new FolderException("Destination folder is null");
        }
        final MimeMessage newMime;
        final Flags copiedFlags;
        final Date copiedDate;
        // Snapshot the source message, flags, and received date under mailMessages so concurrent
        // flag updates or expunges cannot race with MimeMessage copying; release mailMessages
        // before appending to toFolder to avoid AB-BA deadlocks across bidirectional COPY.
        synchronized (mailMessages) {
            StoredMessage originalMessage = getMessage(uid);
            if (originalMessage == null) {
                throw new FolderException("No such message with uid " + uid + " in folder " + getName());
            }
            copiedFlags = originalMessage.getFlags();
            Date originalDate = originalMessage.getReceivedDate();
            copiedDate = originalDate != null ? new Date(originalDate.getTime()) : null;
            try {
                newMime = new MimeMessage(originalMessage.getMimeMessage());
            } catch (MessagingException e) {
                throw new FolderException("Can not copy message " + uid + " to folder " + toFolder.getName(), e);
            }
        }

        try {
            return toFolder.appendMessage(newMime, copiedFlags, copiedDate);
        } catch (IllegalStateException e) {
            throw new FolderException("Can not copy message " + uid + " to folder " + toFolder.getName(), e);
        }
    }

    @Override
    public long moveMessage(long uid, MailFolder toFolder) throws FolderException {
        if (toFolder == null) {
            throw new FolderException("Destination folder is null");
        }
        final MimeMessage newMime;
        final Flags copiedFlags;
        final Date copiedDate;
        synchronized (mailMessages) {
            StoredMessage originalMessage = getMessage(uid);
            if (originalMessage == null) {
                throw new FolderException("No such message with uid " + uid + " in folder " + getName());
            }
            copiedFlags = originalMessage.getFlags();
            Date originalDate = originalMessage.getReceivedDate();
            copiedDate = originalDate != null ? new Date(originalDate.getTime()) : new Date();
            try {
                newMime = new MimeMessage(originalMessage.getMimeMessage());
            } catch (MessagingException e) {
                throw new FolderException("Can not move message " + uid + " to folder " + toFolder.getName(), e);
            }
        }

        if (toFolder instanceof HierarchicalFolder) {
            return moveMessageToHierarchicalFolder(uid, (HierarchicalFolder) toFolder, newMime, copiedFlags, copiedDate);
        }

        // Fallback for non-HierarchicalFolder MailFolder implementations: copy to destination
        // before expunging from source so a failed append never loses the message (RFC 6851 §3.3).
        final long targetUid;
        try {
            targetUid = toFolder.appendMessage(newMime, copiedFlags, copiedDate);
        } catch (IllegalStateException e) {
            throw new FolderException("Can not move message " + uid + " to folder " + toFolder.getName(), e);
        }
        synchronized (mailMessages) {
            if (getMessage(uid) != null) {
                int oldMsn = mailMessages.getMsn(uid);
                mailMessages.remove(uid);
                notifyExpunged(oldMsn);
            }
        }
        return targetUid;
    }

    private long moveMessageToHierarchicalFolder(long uid,
                                                 HierarchicalFolder targetFolder,
                                                 MimeMessage newMime,
                                                 Flags copiedFlags,
                                                 Date copiedDate) throws FolderException {
        // Prepare the destination StoredMessage (flags, \Recent, and MIME attributes) before
        // mutating either folder so any parsing/flag failure leaves both folders untouched (RFC 6851 §3.3).
        final StoredMessage newStoredMessage;
        try {
            if (copiedFlags != null) {
                newMime.setFlags(copiedFlags, true);
            }
            newMime.setFlag(Flags.Flag.RECENT, true);
            newStoredMessage = new StoredMessage(newMime, copiedDate, 0L);
        } catch (MessagingException | IllegalStateException e) {
            throw new FolderException("Can not move message " + uid + " to folder " + targetFolder.getName(), e);
        }

        if (targetFolder == this) {
            synchronized (mailMessages) {
                return completeAtomicMoveUnderLocks(uid, this, newStoredMessage, copiedFlags);
            }
        }

        // Acquire both mailMessages monitors in deterministic folderId order so concurrent
        // bidirectional moves cannot deadlock while preventing concurrent-MOVE duplicates and message loss.
        final Object firstLock = this.folderId < targetFolder.folderId ? this.mailMessages : targetFolder.mailMessages;
        final Object secondLock = this.folderId < targetFolder.folderId ? targetFolder.mailMessages : this.mailMessages;
        synchronized (firstLock) {
            synchronized (secondLock) {
                return completeAtomicMoveUnderLocks(uid, targetFolder, newStoredMessage, copiedFlags);
            }
        }
    }

    private long completeAtomicMoveUnderLocks(long uid,
                                              HierarchicalFolder targetFolder,
                                              StoredMessage newStoredMessage,
                                              Flags snapshottedFlags) throws FolderException {
        StoredMessage current = getMessage(uid);
        if (current == null) {
            throw new FolderException("No such message with uid " + uid + " in folder " + getName());
        }
        Flags latestFlags = current.getFlags();
        if (!latestFlags.equals(snapshottedFlags)) {
            Flags currentNewFlags = newStoredMessage.getFlags();
            currentNewFlags.remove(Flags.Flag.RECENT);
            newStoredMessage.setFlags(currentNewFlags, false);
            newStoredMessage.setFlags(latestFlags, true);
            newStoredMessage.setFlag(Flags.Flag.RECENT, true);
        }
        targetFolder.recordUserFlags(latestFlags);
        long targetUid = targetFolder.appendPreparedUnderLock(newStoredMessage);
        int oldMsn = mailMessages.getMsn(uid);
        mailMessages.remove(uid);
        notifyExpunged(oldMsn);
        return targetUid;
    }

    @Override
    public void expunge() {
        synchronized (mailMessages) {
            mailMessages.expunge(mailboxListeners);
        }
    }

    @Override
    public void expunge(IdRange[] idRanges) {
        synchronized (mailMessages) {
            mailMessages.expunge(mailboxListeners, idRanges);
        }
    }

    @Override
    public void addListener(FolderListener listener) {
        if (listener == null) {
            return;
        }
        synchronized (mailboxListeners) {
            mailboxListeners.addIfAbsent(listener);
        }
    }

    @Override
    public void removeListener(FolderListener listener) {
        if (listener == null) {
            return;
        }
        synchronized (mailboxListeners) {
            mailboxListeners.remove(listener);
        }
    }

    @Override
    public String toString() {
        HierarchyPosition current = this.position;
        return "HierarchicalFolder{" +
                "name='" + current.name + '\'' +
                ", parent=" + current.parent +
                ", isSelectable=" + isSelectable +
                '}';
    }

    @Override
    public long getUIDValidity() {
        return getUidValidity();
    }

    @Override
    public Message getMessageByUID(long uid) {
        StoredMessage storedMessage = getMessage(uid);
        return storedMessage != null ? storedMessage.getMimeMessage() : null;
    }

    @Override
    public Message[] getMessagesByUID(long start, long end) {
        long effectiveEnd = end == UIDFolder.LASTUID ? Long.MAX_VALUE : end;
        synchronized (mailMessages) {
            List<Message> messages = new ArrayList<>();
            for (StoredMessage mailMessage : mailMessages) {
                final long uid = mailMessage.getUid();
                if (uid >= start && uid <= effectiveEnd) {
                    messages.add(mailMessage.getMimeMessage());
                }
            }
            return messages.toArray(new Message[0]);
        }
    }

    @Override
    public Message[] getMessagesByUID(long[] uids) {
        if (uids == null) {
            return new Message[0];
        }
        synchronized (mailMessages) {
            Message[] messages = new Message[uids.length];
            Map<Long, StoredMessage> uid2Msg = new HashMap<>(mailMessages.size());
            for (StoredMessage mailMessage : mailMessages) {
                uid2Msg.put(mailMessage.getUid(), mailMessage);
            }
            for (int i = 0; i < uids.length; i++) {
                final StoredMessage storedMessage = uid2Msg.get(uids[i]);
                if (storedMessage != null) {
                    messages[i] = storedMessage.getMimeMessage();
                }
            }
            return messages;
        }
    }


    @Override
    public long getUID(Message message) {
        // Check if we have a message with same object reference ... otherwise, not supported.
        synchronized (mailMessages) {
            for (StoredMessage mailMessage : mailMessages) {
                if (mailMessage.getMimeMessage() == message) {
                    return mailMessage.getUid();
                }
            }
        }
        throw new IllegalStateException("No match found for " + message);
    }

}
