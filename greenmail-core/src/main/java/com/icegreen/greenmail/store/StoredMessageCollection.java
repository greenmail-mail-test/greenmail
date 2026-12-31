/* -------------------------------------------------------------------
* This software is released under the Apache license 2.0
* -------------------------------------------------------------------
*/
package com.icegreen.greenmail.store;

import com.icegreen.greenmail.foedus.util.MsgRangeFilter;
import com.icegreen.greenmail.imap.commands.IdRange;

import java.util.List;

/**
 * Ordered collection of {@link StoredMessage} instances backing a {@link MailFolder}.
 * <p>
 * Methods using message sequence numbers ({@link #getFirstUnseen()}, {@link #getMsn(long)},
 * {@link #getMessages(MsgRangeFilter)}, and {@link #expunge(List, IdRange[])} listener notifications)
 * follow 1-based IMAP/POP3 numbering, whereas {@link #get(int)} uses a 0-based index.
 *
 * @author Raimund Klein &lt;raimund.klein@gmx.de&gt;
 */
public interface StoredMessageCollection extends Iterable<StoredMessage> {
    int size();

    void add(StoredMessage storedMessage);

    StoredMessage remove(long uid);

    void clear();

    /**
     * Returns the 1-based MSN of the first message without {@code \Seen}, or {@code -1} if all messages are seen.
     */
    int getFirstUnseen();

    /**
     * Returns the 1-based MSN of the message with the given UID.
     *
     * @throws FolderException if no message with {@code uid} exists in this collection.
     */
    int getMsn(long uid) throws FolderException;

    /**
     * Returns the message with the given UID, or {@code null} if not present.
     */
    default StoredMessage getMessage(long uid) {
        for (StoredMessage message : this) {
            if (message.getUid() == uid) {
                return message;
            }
        }
        return null;
    }

    /**
     * Returns messages whose 1-based MSN matches {@code range}, or an empty list if {@code range} is {@code null}.
     */
    List<StoredMessage> getMessages(MsgRangeFilter range);

    /**
     * Returns a point-in-time snapshot of all messages in order.
     */
    List<StoredMessage> getMessages();

    long[] getMessageUids();

    /**
     * Expunges all messages flagged {@code \Deleted}, notifying {@code folderListeners} (if non-null)
     * in ascending decremented 1-based MSN order (RFC 3501 §6.4.3).
     */
    void expunge(List<FolderListener> folderListeners);

    /**
     * Expunges all messages flagged {@code \Deleted} and with UID in given ranges (or all {@code \Deleted}
     * messages when {@code idRanges} is {@code null}), notifying {@code mailboxListeners} (if non-null)
     * in ascending decremented 1-based MSN order (RFC 3501 §6.4.3, RFC 4315 §2.1).
     *
     * @param mailboxListeners folders to notify (may be {@code null}).
     * @param idRanges the UID message set ranges (may be {@code null} to match all deleted messages).
     */
    void expunge(List<FolderListener> mailboxListeners, IdRange[] idRanges);

    /**
     * Returns the message at the given 0-based index.
     */
    StoredMessage get(int i);

}
