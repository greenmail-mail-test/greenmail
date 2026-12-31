package com.icegreen.greenmail.store;

import com.icegreen.greenmail.foedus.util.MsgRangeFilter;
import com.icegreen.greenmail.imap.commands.IdRange;
import com.icegreen.greenmail.test.ConcurrencyTestSupport;
import jakarta.mail.Flags;
import jakarta.mail.Session;
import jakarta.mail.internet.MimeMessage;
import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Date;
import java.util.Iterator;
import java.util.List;
import java.util.Properties;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

public class ListBasedStoredMessageCollectionTest {

    private static StoredMessage message(long uid) throws Exception {
        Session session = Session.getInstance(new Properties());
        String raw = "From: a@b.com\r\nSubject: m" + uid + "\r\n\r\nbody\r\n";
        MimeMessage msg = new MimeMessage(session,
                new ByteArrayInputStream(raw.getBytes(StandardCharsets.US_ASCII)));
        return new StoredMessage(msg, new Date(), uid);
    }

    private static List<Supplier<StoredMessageCollection>> bothCollections() {
        return Arrays.asList(
                ListBasedStoredMessageCollection::new,
                () -> new MapBasedStoredMessageCollection(100)
        );
    }

    private static final class RecordingListener implements FolderListener {
        final List<Integer> expunged = new ArrayList<>();

        @Override
        public void expunged(int msn) {
            expunged.add(msn);
        }

        @Override
        public void added(int msn) {
        }

        @Override
        public void flagsUpdated(int msn, Flags flags, Long uid) {
        }

        @Override
        public void mailboxDeleted() {
        }
    }

    /**
     * {@link ListBasedStoredMessageCollection#getMessages()} must return a snapshot, matching
     * {@link MapBasedStoredMessageCollection#getMessages()}. A live view over the shared backing
     * list lets a message added by another session (a folder is shared across sessions in the
     * #user namespace) surface mid-iteration and raise a ConcurrentModificationException in the
     * unsynchronized callers that iterate the result (for example InMemoryStore.updateQuota).
     */
    @Test
    public void getMessagesReturnsSnapshotSafeForConcurrentAdd() throws Exception {
        for (Supplier<StoredMessageCollection> factory : bothCollections()) {
            StoredMessageCollection collection = factory.get();
            collection.add(message(1));
            collection.add(message(2));

            List<StoredMessage> messages = collection.getMessages();

            // Structurally modify the backing collection while iterating the returned list, the way a
            // concurrent delivery/APPEND would. A live view raises ConcurrentModificationException here.
            int seen = 0;
            for (StoredMessage ignored : messages) {
                if (seen == 0) {
                    collection.add(message(3));
                }
                seen++;
            }

            assertThat(seen).isEqualTo(2);
            assertThat(messages).hasSize(2);
            assertThat(collection.size()).isEqualTo(3);
        }
    }

    @Test
    public void iteratorReturnsUnmodifiableSnapshotSafeForConcurrentMutation() throws Exception {
        for (Supplier<StoredMessageCollection> factory : bothCollections()) {
            StoredMessageCollection collection = factory.get();
            collection.add(message(10));
            collection.add(message(20));

            Iterator<StoredMessage> it = collection.iterator();
            assertThat(it.hasNext()).isTrue();
            assertThat(it.next().getUid()).isEqualTo(10L);
            assertThatThrownBy(it::remove).isInstanceOf(UnsupportedOperationException.class);

            // Mutate collection mid-iteration; snapshot iterator must not throw CME.
            collection.add(message(30));
            collection.remove(20L);

            assertThat(it.hasNext()).isTrue();
            assertThat(it.next().getUid()).isEqualTo(20L);
            assertThat(it.hasNext()).isFalse();
        }
    }

    @Test
    public void expungeWithWildcardRangeMatchesOnlyLastDeletedMessage() throws Exception {
        for (Supplier<StoredMessageCollection> factory : bothCollections()) {
            StoredMessageCollection collection = factory.get();
            for (long uid = 1; uid <= 3; uid++) {
                StoredMessage msg = message(uid);
                msg.setFlag(Flags.Flag.DELETED, true);
                collection.add(msg);
            }

            RecordingListener listener = new RecordingListener();
            collection.expunge(Collections.singletonList(listener), new IdRange[]{IdRange.parseRange("999:*")});

            assertThat(listener.expunged).containsExactly(3);
            assertThat(collection.getMessageUids()).containsExactly(1L, 2L);
        }
    }

    @Test
    public void expungeParityEmitsAscendingDecrementedMsnsAndHandlesNullListenersAndRanges() throws Exception {
        for (Supplier<StoredMessageCollection> factory : bothCollections()) {
            StoredMessageCollection collection = factory.get();
            for (long uid = 1; uid <= 5; uid++) {
                collection.add(message(uid));
            }
            // Mark MSN 2 and MSN 4 as \Deleted -> RFC 3501 §6.4.3 canonical notifications: 2, then 3
            collection.get(1).setFlag(Flags.Flag.DELETED, true);
            collection.get(3).setFlag(Flags.Flag.DELETED, true);

            // Empty IdRange array matches nothing
            RecordingListener emptyRangeListener = new RecordingListener();
            collection.expunge(Collections.singletonList(emptyRangeListener), new IdRange[0]);
            assertThat(emptyRangeListener.expunged).isEmpty();
            assertThat(collection.size()).isEqualTo(5);

            // Full expunge emits [2, 3] in both collections
            RecordingListener listener = new RecordingListener();
            collection.expunge(Collections.singletonList(listener));
            assertThat(listener.expunged).containsExactly(2, 3);
            assertThat(collection.getMessageUids()).containsExactly(1L, 3L, 5L);

            // Mark all remaining deleted; expunge with reverse/overlapping UID range (5:3,3) and null listeners
            for (StoredMessage msg : collection) {
                msg.setFlag(Flags.Flag.DELETED, true);
            }
            collection.expunge(null, IdRange.parseRangeSequence("5:3,3").toArray(new IdRange[0]));
            assertThat(collection.getMessageUids()).containsExactly(1L);

            // Expunge last remaining message with null listeners -> empty
            collection.expunge(null);
            assertThat(collection.size()).isZero();

            // Expunge on empty collection is a clean no-op
            RecordingListener emptyListener = new RecordingListener();
            collection.expunge(Collections.singletonList(emptyListener));
            assertThat(emptyListener.expunged).isEmpty();
        }
    }

    @Test
    public void expungeAllMessagesReportsRepeatedMsnOne() throws Exception {
        for (Supplier<StoredMessageCollection> factory : bothCollections()) {
            StoredMessageCollection collection = factory.get();
            for (long uid = 10; uid <= 12; uid++) {
                StoredMessage msg = message(uid);
                msg.setFlag(Flags.Flag.DELETED, true);
                collection.add(msg);
            }

            RecordingListener listener = new RecordingListener();
            collection.expunge(Collections.singletonList(listener));

            assertThat(listener.expunged).containsExactly(1, 1, 1);
            assertThat(collection.size()).isZero();
        }
    }

    @Test
    public void lookupRangeRemoveAndNullGuardsMatchAcrossBothCollections() throws Exception {
        for (Supplier<StoredMessageCollection> factory : bothCollections()) {
            StoredMessageCollection collection = factory.get();
            assertThatThrownBy(() -> collection.add(null))
                    .isInstanceOf(NullPointerException.class);
            assertThat(collection.getFirstUnseen()).isEqualTo(-1);
            assertThat(collection.getMessage(1L)).isNull();
            assertThat(collection.getMessages(null)).isEmpty();

            StoredMessage m1 = message(10);
            StoredMessage m2 = message(20);
            StoredMessage m3 = message(30);
            m1.setFlag(Flags.Flag.SEEN, true);
            collection.add(m1);
            collection.add(m2);
            collection.add(m3);

            assertThat(collection.size()).isEqualTo(3);
            assertThat(collection.getFirstUnseen()).isEqualTo(2);
            assertThat(collection.getMsn(10L)).isEqualTo(1);
            assertThat(collection.getMsn(20L)).isEqualTo(2);
            assertThat(collection.getMsn(30L)).isEqualTo(3);
            assertThatThrownBy(() -> collection.getMsn(999L))
                    .isInstanceOf(FolderException.class)
                    .hasMessage("No such message of uid 999.");

            assertThat(collection.getMessage(20L)).isSameAs(m2);
            assertThat(collection.getMessage(999L)).isNull();
            assertThat(collection.get(0)).isSameAs(m1);
            assertThat(collection.get(2)).isSameAs(m3);
            assertThat(collection.getMessageUids()).containsExactly(10L, 20L, 30L);

            assertThat(collection.getMessages(null)).isEmpty();
            assertThat(collection.getMessages(new MsgRangeFilter("2:3", false)))
                    .extracting(StoredMessage::getUid)
                    .containsExactly(20L, 30L);
            assertThat(collection.getMessages(new MsgRangeFilter("2:*", false)))
                    .extracting(StoredMessage::getUid)
                    .containsExactly(20L, 30L);
            assertThat(collection.getMessages(new MsgRangeFilter("4:5", false))).isEmpty();

            // Remove middle message -> remaining shift cleanly
            assertThat(collection.remove(20L)).isSameAs(m2);
            assertThat(collection.getMsn(30L)).isEqualTo(2);
            assertThat(collection.getFirstUnseen()).isEqualTo(2);
            assertThatThrownBy(() -> collection.remove(20L))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessage("No message for uid 20 exists");

            m3.setFlag(Flags.Flag.SEEN, true);
            assertThat(collection.getFirstUnseen()).isEqualTo(-1);

            collection.clear();
            assertThat(collection.size()).isZero();
            assertThat(collection.getMessages()).isEmpty();
        }
    }

    @Test
    public void boundsAndCapacityEdgeCasesForListAndMapCollections() throws Exception {
        ListBasedStoredMessageCollection listCollection = new ListBasedStoredMessageCollection();
        listCollection.add(message(1));
        assertThatThrownBy(() -> listCollection.get(-1)).isInstanceOf(IndexOutOfBoundsException.class);
        assertThatThrownBy(() -> listCollection.get(1)).isInstanceOf(IndexOutOfBoundsException.class);

        assertThatThrownBy(() -> new MapBasedStoredMessageCollection(0))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new MapBasedStoredMessageCollection(-5))
                .isInstanceOf(IllegalArgumentException.class);

        MapBasedStoredMessageCollection bounded = new MapBasedStoredMessageCollection(2);
        bounded.add(message(1));
        bounded.add(message(2));
        bounded.add(message(3)); // evicts eldest UID 1

        assertThat(bounded.size()).isEqualTo(2);
        assertThat(bounded.getMessageUids()).containsExactly(2L, 3L);
        assertThat(bounded.getMessage(1L)).isNull();
        assertThat(bounded.getMsn(2L)).isEqualTo(1);
        assertThat(bounded.getMsn(3L)).isEqualTo(2);
        assertThatThrownBy(() -> bounded.getMsn(1L)).isInstanceOf(FolderException.class);
        assertThatThrownBy(() -> bounded.get(-1)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> bounded.get(2)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    public void concurrentAddExpungeAndIterationNeverThrowCme() throws Exception {
        for (Supplier<StoredMessageCollection> factory : bothCollections()) {
            StoredMessageCollection collection = factory.get();
            for (long uid = 1; uid <= 20; uid++) {
                StoredMessage msg = message(uid);
                if (uid % 2 == 0) {
                    msg.setFlag(Flags.Flag.DELETED, true);
                }
                collection.add(msg);
            }

            ConcurrencyTestSupport.runConcurrently(
                    () -> {
                        for (long uid = 21; uid <= 60; uid++) {
                            StoredMessage msg = message(uid);
                            if (uid % 2 == 0) {
                                msg.setFlag(Flags.Flag.DELETED, true);
                            }
                            collection.add(msg);
                        }
                    },
                    () -> {
                        for (int i = 0; i < 25; i++) {
                            collection.expunge(Collections.emptyList());
                        }
                    },
                    () -> {
                        for (int i = 0; i < 50; i++) {
                            for (StoredMessage msg : collection) {
                                assertThat(msg.getUid()).isPositive();
                            }
                            collection.getMessages();
                            collection.getMessageUids();
                            collection.getFirstUnseen();
                            collection.getMessage(1L);
                        }
                    }
            );

            // All odd UIDs 1..59 must survive
            long[] remaining = collection.getMessageUids();
            assertThat(remaining).contains(1L, 3L, 19L, 21L, 59L);
        }
    }
}
