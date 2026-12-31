/* -------------------------------------------------------------------
* This software is released under the Apache license 2.0
* -------------------------------------------------------------------
*/
package com.icegreen.greenmail.store;

import com.icegreen.greenmail.foedus.util.MsgRangeFilter;
import com.icegreen.greenmail.imap.commands.IdRange;
import com.icegreen.greenmail.util.MaxSizeLinkedHashMap;
import jakarta.mail.Flags;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import static java.lang.String.format;

/**
 * Bounded {@link MaxSizeLinkedHashMap}-backed {@link StoredMessageCollection} keyed by message UID.
 *
 * @author Raimund Klein &lt;raimund.klein@gmx.de&gt;
 */
public class MapBasedStoredMessageCollection implements StoredMessageCollection {
    private final Map<Long, StoredMessage> mailMessages;

    public MapBasedStoredMessageCollection(final int maximumMapSize) {
        mailMessages = Collections.synchronizedMap(new MaxSizeLinkedHashMap<>(maximumMapSize));
    }

    @Override
    public int size() {
        return mailMessages.size();
    }

    @Override
    public void add(StoredMessage storedMessage) {
        Objects.requireNonNull(storedMessage, "storedMessage must not be null");
        mailMessages.put(storedMessage.getUid(), storedMessage);
    }

    @Override
    public StoredMessage remove(long uid) {
        final StoredMessage msg = mailMessages.remove(uid);
        if (null == msg) {
            throw new IllegalArgumentException("No message for uid " + uid + " exists");
        }
        return msg;
    }

    @Override
    public void clear() {
        mailMessages.clear();
    }

    @Override
    public int getFirstUnseen() {
        synchronized (mailMessages) {
            int i = 1;
            for (StoredMessage message : mailMessages.values()) {
                if (!message.isSet(Flags.Flag.SEEN)) {
                    return i;
                }
                i++;
            }
        }
        return -1;
    }

    @Override
    public int getMsn(long uid) throws FolderException {
        synchronized (mailMessages) {
            if (mailMessages.containsKey(uid)) {
                int i = 1;
                for (Long messageUid : mailMessages.keySet()) {
                    if (messageUid.equals(uid)) {
                        return i;
                    }
                    i++;
                }
            }
            throw new FolderException("No such message of uid " + uid + ".");
        }
    }

    @Override
    public StoredMessage getMessage(long uid) {
        return mailMessages.get(uid);
    }

    @Override
    public List<StoredMessage> getMessages(MsgRangeFilter range) {
        if (range == null) {
            return Collections.emptyList();
        }
        final List<StoredMessage> messagesInRange = new ArrayList<>();
        // Message numbers are 1-based, so the first message is position 1.
        int i = 1;
        synchronized (mailMessages) {
            for (final StoredMessage message : mailMessages.values()) {
                if (range.includes(i)) {
                    messagesInRange.add(message);
                }
                i++;
            }
        }
        return messagesInRange;
    }

    @Override
    public List<StoredMessage> getMessages() {
        synchronized (mailMessages) {
            return new ArrayList<>(mailMessages.values());
        }
    }

    @Override
    public long[] getMessageUids() {
        synchronized (mailMessages) {
            final long[] uids = new long[mailMessages.size()];
            int i = 0;
            for (final Long uid : mailMessages.keySet()) {
                uids[i] = uid;
                i++;
            }
            return uids;
        }
    }

    @Override
    public void expunge(List<FolderListener> mailboxListeners) {
        expunge(mailboxListeners, null);
    }

    @Override
    public void expunge(List<FolderListener> mailboxListeners, IdRange[] idRanges) {
        int i = 1;
        synchronized (mailMessages) {
            for (final Iterator<Map.Entry<Long, StoredMessage>> messageEntryIt = mailMessages.entrySet().iterator(); messageEntryIt.hasNext(); ) {
                final Map.Entry<Long, StoredMessage> messageEntry = messageEntryIt.next();
                final boolean isLastMessage = !messageEntryIt.hasNext();
                if (messageEntry.getValue().isSet(Flags.Flag.DELETED) &&
                        (idRanges == null || IdRange.containsUid(idRanges, messageEntry.getValue().getUid(), isLastMessage))) {
                    messageEntryIt.remove();
                    // Notify all listeners of the expunge
                    if (mailboxListeners != null && !mailboxListeners.isEmpty()) {
                        synchronized (mailboxListeners) {
                            for (FolderListener expungeListener : mailboxListeners) {
                                expungeListener.expunged(i);
                            }
                        }
                    }
                    // Removing this message shifts the following messages down one MSN,
                    // so the next surviving message takes the slot just vacated. Keep i.
                } else {
                    i++;
                }
            }
        }
    }

    @Override
    public StoredMessage get(final int messageIndex) {
        synchronized (mailMessages) {
            if (messageIndex >= 0 && messageIndex < mailMessages.size()) {
                int i = 0;
                for (final StoredMessage message : mailMessages.values()) {
                    if (messageIndex == i) {
                        return message;
                    }
                    i++;
                }
            }
        }
        throw new IllegalArgumentException(format("No message with index %d found", messageIndex));
    }

    @Override
    public Iterator<StoredMessage> iterator() {
        return Collections.unmodifiableList(getMessages()).iterator();
    }
}
