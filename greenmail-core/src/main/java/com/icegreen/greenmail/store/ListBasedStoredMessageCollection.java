/* -------------------------------------------------------------------
 * This software is released under the Apache license 2.0
 * -------------------------------------------------------------------
 */
package com.icegreen.greenmail.store;

import com.icegreen.greenmail.foedus.util.MsgRangeFilter;
import com.icegreen.greenmail.imap.commands.IdRange;
import jakarta.mail.Flags;

import java.util.*;

/**
 * {@link List}-backed {@link StoredMessageCollection}.
 *
 * @author Raimund Klein &lt;raimund.klein@gmx.de&gt;
 */
public class ListBasedStoredMessageCollection implements StoredMessageCollection {
    private final List<StoredMessage> mailMessages = Collections.synchronizedList(new ArrayList<>());

    @Override
    public int size() {
        return mailMessages.size();
    }

    @Override
    public void add(StoredMessage storedMessage) {
        Objects.requireNonNull(storedMessage, "storedMessage must not be null");
        mailMessages.add(storedMessage);
    }

    @Override
    public StoredMessage remove(long uid) {
        synchronized (mailMessages) {
            for (int i = 0; i < mailMessages.size(); i++) {
                StoredMessage message = mailMessages.get(i);
                if (message.getUid() == uid) {
                    mailMessages.remove(i);
                    return message;
                }
            }
        }
        throw new IllegalArgumentException("No message for uid " + uid + " exists");
    }

    @Override
    public void clear() {
        mailMessages.clear();
    }

    @Override
    public int getFirstUnseen() {
        synchronized (mailMessages) {
            for (int i = 0; i < mailMessages.size(); i++) {
                StoredMessage message = mailMessages.get(i);
                if (!message.isSet(Flags.Flag.SEEN)) {
                    return i + 1;
                }
            }
        }
        return -1;
    }

    @Override
    public int getMsn(long uid) throws FolderException {
        synchronized (mailMessages) {
            for (int i = 0; i < mailMessages.size(); i++) {
                StoredMessage message = mailMessages.get(i);
                if (message.getUid() == uid) {
                    return i + 1;
                }
            }
        }
        throw new FolderException("No such message of uid " + uid + ".");
    }

    @Override
    public StoredMessage getMessage(long uid) {
        synchronized (mailMessages) {
            for (int i = 0; i < mailMessages.size(); i++) {
                StoredMessage message = mailMessages.get(i);
                if (message.getUid() == uid) {
                    return message;
                }
            }
        }
        return null;
    }

    @Override
    public List<StoredMessage> getMessages(MsgRangeFilter range) {
        if (range == null) {
            return Collections.emptyList();
        }
        List<StoredMessage> ret = new ArrayList<>();

        synchronized (mailMessages) {
            for (int i = 0; i < mailMessages.size(); i++) {
                if (range.includes(i + 1)) {
                    ret.add(mailMessages.get(i));
                }
            }
        }

        return ret;
    }

    @Override
    public List<StoredMessage> getMessages() {
        synchronized (mailMessages) {
            return new ArrayList<>(mailMessages);
        }
    }

    @Override
    public long[] getMessageUids() {
        synchronized (mailMessages) {
            long[] uids = new long[mailMessages.size()];
            for (int i = 0; i < mailMessages.size(); i++) {
                StoredMessage message = mailMessages.get(i);
                uids[i] = message.getUid();
            }
            return uids;
        }
    }

    @Override
    public void expunge(List<FolderListener> folderListeners) {
        expunge(folderListeners, null);
    }

    @Override
    public void expunge(List<FolderListener> folderListeners, IdRange[] idRanges) {
        synchronized (mailMessages) {
            final int initialSize = mailMessages.size();
            if (initialSize == 0) {
                return;
            }
            // Capture the initial last index so removing the tail does not make earlier
            // messages match '*' (IdRange.VALUE_WILDCARD). Compact surviving messages in a
            // single forward O(n) pass and report ascending decremented 1-based MSNs
            // (RFC 3501 §6.4.3), matching MapBasedStoredMessageCollection.
            final int lastIndex = initialSize - 1;
            int writeIndex = 0;
            List<Integer> expungedMsns = null;
            for (int readIndex = 0; readIndex < initialSize; readIndex++) {
                StoredMessage message = mailMessages.get(readIndex);
                if (message.isSet(Flags.Flag.DELETED) &&
                    (idRanges == null || IdRange.containsUid(idRanges, message.getUid(), readIndex == lastIndex))) {
                    if (expungedMsns == null) {
                        expungedMsns = new ArrayList<>();
                    }
                    // Prior expunges already shifted subsequent messages down, so the removed
                    // message currently occupies 1-based MSN (writeIndex + 1).
                    expungedMsns.add(writeIndex + 1);
                } else {
                    if (writeIndex != readIndex) {
                        mailMessages.set(writeIndex, message);
                    }
                    writeIndex++;
                }
            }
            if (writeIndex < initialSize) {
                mailMessages.subList(writeIndex, initialSize).clear();
            }
            if (expungedMsns != null && folderListeners != null && !folderListeners.isEmpty()) {
                synchronized (folderListeners) {
                    for (Integer msn : expungedMsns) {
                        for (FolderListener expungeListener : folderListeners) {
                            expungeListener.expunged(msn);
                        }
                    }
                }
            }
        }
    }

    @Override
    public StoredMessage get(int i) {
        return mailMessages.get(i);
    }

    @Override
    public Iterator<StoredMessage> iterator() {
        return Collections.unmodifiableList(getMessages()).iterator();
    }
}
