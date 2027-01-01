package com.icegreen.greenmail.store;

import com.icegreen.greenmail.foedus.util.MsgRangeFilter;
import com.icegreen.greenmail.imap.commands.IdRange;
import com.icegreen.greenmail.test.ConcurrencyTestSupport;
import jakarta.mail.Flags;
import jakarta.mail.internet.MimeMessage;
import org.junit.Test;
import org.junit.experimental.runners.Enclosed;
import org.junit.runner.RunWith;
import org.junit.runners.Parameterized;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Date;
import java.util.Iterator;
import java.util.List;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Contract and implementation-specific tests for {@link StoredMessageCollection}
 * implementations ({@link ListBasedStoredMessageCollection} and {@link MapBasedStoredMessageCollection}).
 */
@RunWith(Enclosed.class)
public class StoredMessageCollectionTest {

    private static StoredMessage message(long uid) throws Exception {
        String raw = "From: a@b.com\r\nSubject: m" + uid + "\r\n\r\nbody\r\n";
        MimeMessage msg = SimpleMessageAttributesTestSupport.mimeMessage(raw, StandardCharsets.US_ASCII);
        return new StoredMessage(msg, new Date(), uid);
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

    @RunWith(Parameterized.class)
    public static class Contract {

        private final Supplier<StoredMessageCollection> factory;
        private final Class<? extends RuntimeException> expectedOutOfBoundsException;

        public Contract(String ignoredName,
                        Supplier<StoredMessageCollection> factory,
                        Class<? extends RuntimeException> expectedOutOfBoundsException) {
            this.factory = factory;
            this.expectedOutOfBoundsException = expectedOutOfBoundsException;
        }

        @Parameterized.Parameters(name = "{0}")
        public static Collection<Object[]> implementations() {
            return List.of(
                    new Object[]{
                            "ListBased",
                            (Supplier<StoredMessageCollection>) ListBasedStoredMessageCollection::new,
                            IndexOutOfBoundsException.class
                    },
                    new Object[]{
                            "MapBased",
                            (Supplier<StoredMessageCollection>) () -> new MapBasedStoredMessageCollection(100),
                            IllegalArgumentException.class
                    }
            );
        }

        /**
         * {@link StoredMessageCollection#getMessages()} must return a snapshot across all
         * implementations. A live view over the shared backing structure lets a message added by
         * another session (a folder is shared across sessions in the #user namespace) surface
         * mid-iteration and raise a ConcurrentModificationException in unsynchronized callers
         * (for example InMemoryStore.updateQuota).
         */
        @Test
        public void getMessagesReturnsSnapshotSafeForConcurrentAdd() throws Exception {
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

        @Test
        public void iteratorReturnsUnmodifiableSnapshotSafeForConcurrentMutation() throws Exception {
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

        @Test
        public void expungeReportsSingleDeletionUnchanged() throws Exception {
            StoredMessageCollection collection = factory.get();
            for (long uid = 1; uid <= 3; uid++) {
                collection.add(message(uid));
            }
            collection.get(1).setFlag(Flags.Flag.DELETED, true);

            RecordingListener listener = new RecordingListener();
            collection.expunge(Collections.singletonList(listener));

            assertThat(listener.expunged).containsExactly(2);
            assertThat(collection.size()).isEqualTo(2);
        }

        @Test
        public void expungeWithWildcardRangeMatchesOnlyLastDeletedMessage() throws Exception {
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

        @Test
        public void expungeEmitsAscendingDecrementedMsnsAndHandlesNullListenersAndRanges() throws Exception {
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

            // Full expunge emits [2, 3]: after MSN 2 is expunged remaining messages shift down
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

        @Test
        public void expungeAllMessagesReportsRepeatedMsnOne() throws Exception {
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

        @Test
        public void getMessagesResolvesMessageNumbersOneBased() throws Exception {
            // Message numbers are 1-based (e.g., POP3 "RETR 1" resolves to the first message).
            StoredMessageCollection collection = factory.get();
            collection.add(message(10)); // position 1
            collection.add(message(11)); // position 2
            collection.add(message(12)); // position 3

            List<StoredMessage> first = collection.getMessages(new MsgRangeFilter("1", false));
            assertThat(first).extracting(StoredMessage::getUid).containsExactly(10L);

            List<StoredMessage> last = collection.getMessages(new MsgRangeFilter("3", false));
            assertThat(last).extracting(StoredMessage::getUid).containsExactly(12L);

            List<StoredMessage> outOfRange = collection.getMessages(new MsgRangeFilter("4", false));
            assertThat(outOfRange).isEmpty();
        }

        @Test
        public void lookupRangeRemoveAndNullGuards() throws Exception {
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

        @Test
        public void getOutOfBoundsThrowsExpectedException() throws Exception {
            StoredMessageCollection collection = factory.get();
            collection.add(message(1));

            assertThatThrownBy(() -> collection.get(-1)).isInstanceOf(expectedOutOfBoundsException);
            assertThatThrownBy(() -> collection.get(1)).isInstanceOf(expectedOutOfBoundsException);
        }

        @Test
        public void concurrentAddExpungeAndIterationNeverThrowCme() throws Exception {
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

    public static class BoundedMapCapacity {

        @Test
        public void rejectsNonPositiveMaxSize() {
            assertThatThrownBy(() -> new MapBasedStoredMessageCollection(0))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> new MapBasedStoredMessageCollection(-5))
                    .isInstanceOf(IllegalArgumentException.class);
        }

        @Test
        public void evictsEldestMessageWhenMaxSizeExceeded() throws Exception {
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
    }
}
