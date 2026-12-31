package com.icegreen.greenmail.store;

import com.icegreen.greenmail.foedus.util.MsgRangeFilter;
import com.icegreen.greenmail.imap.ImapConstants;
import com.icegreen.greenmail.imap.ImapSession;
import com.icegreen.greenmail.imap.ImapSessionFolder;
import com.icegreen.greenmail.mail.MovingMessage;
import com.icegreen.greenmail.test.ConcurrencyTestSupport;
import com.icegreen.greenmail.test.ConcurrencyTestSupport.ThrowingRunnable;
import com.icegreen.greenmail.util.GreenMailUtil;
import jakarta.mail.Flags;
import jakarta.mail.Message;
import jakarta.mail.UIDFolder;
import jakarta.mail.internet.MimeMessage;
import jakarta.mail.search.FlagTerm;
import org.junit.Test;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

public class HierarchicalFolderTest {

    private static MimeMessage sampleMessage(String subject) {
        return GreenMailUtil.newMimeMessage(
                "From: from@test.com\r\nTo: to@test.com\r\nSubject: " + subject + "\r\n\r\nbody-" + subject);
    }

    private static ImapSession dummySession() {
        return (ImapSession) Proxy.newProxyInstance(
                ImapSession.class.getClassLoader(),
                new Class<?>[]{ImapSession.class},
                (proxy, method, args) -> null);
    }

    @Test
    public void uidAndUidValidityContractsAndDefensiveDateCopy() throws Exception {
        RootFolder root = new RootFolder();
        assertThat(root.getFullName()).isEqualTo(ImapConstants.USER_NAMESPACE);

        HierarchicalFolder standalone = new HierarchicalFolder(null, "Solo", true);
        assertThat(standalone.getFullName()).isEqualTo("Solo");
        assertThat(standalone.getUidValidity()).isBetween(1L, 0xFFFFFFFFL);

        assertThatThrownBy(() -> standalone.setUidValidity(0L))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> standalone.setUidValidity(0x100000000L))
                .isInstanceOf(IllegalArgumentException.class);

        // UIDNEXT starts at 1 and remains strictly ascending across append, expunge, deleteAllMessages
        assertThat(standalone.getUIDNext()).isEqualTo(1L);
        Date originalDate = new Date(1_700_000_000_000L);
        long uid1 = standalone.appendMessage(sampleMessage("m1"), new Flags(Flags.Flag.DELETED), originalDate);
        originalDate.setTime(0L); // External mutation must not alter stored INTERNALDATE

        assertThat(uid1).isEqualTo(1L);
        assertThat(standalone.getUIDNext()).isEqualTo(2L);
        assertThat(standalone.getMessage(uid1).getReceivedDate().getTime()).isEqualTo(1_700_000_000_000L);

        standalone.expunge();
        assertThat(standalone.getMessageCount()).isZero();
        assertThat(standalone.getUIDNext()).isEqualTo(2L);

        long uid2 = standalone.appendMessage(sampleMessage("m2"), null, null);
        assertThat(uid2).isEqualTo(2L);
        assertThat(standalone.getMessage(uid2).getReceivedDate()).isNotNull();

        standalone.deleteAllMessages();
        assertThat(standalone.getMessageCount()).isZero();
        assertThat(standalone.getUIDNext()).isEqualTo(3L);

        // Null guards
        assertThatThrownBy(() -> standalone.appendMessage(null, new Flags(), new Date()))
                .isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> standalone.store((MovingMessage) null))
                .isInstanceOf(NullPointerException.class);
        assertThat(standalone.search(null)).isEmpty();
        assertThat(standalone.getMessages((MsgRangeFilter) null)).isEmpty();
    }

    @Test
    public void flagsRespectRecentAndUserWildcardAndIsolateListeners() throws Exception {
        HierarchicalFolder folder = new HierarchicalFolder(null, "INBOX", true);
        long uid = folder.appendMessage(sampleMessage("m1"), new Flags("InitKey"), new Date());

        assertThat(folder.getAvailableFlags().contains(Flags.Flag.USER)).isFalse();
        assertThat(folder.getAvailableFlags().contains("InitKey")).isTrue();
        assertThat(folder.getPermanentFlags().contains(Flags.Flag.USER)).isTrue();
        assertThat(folder.getRecentCount(false)).isEqualTo(1);

        // setFlags and replaceFlags must not allow clients to clear \Recent or add \* (USER)
        Flags attempt = new Flags();
        attempt.add(Flags.Flag.RECENT);
        attempt.add(Flags.Flag.USER);
        attempt.add(Flags.Flag.SEEN);
        attempt.add("CustomKey");
        folder.setFlags(attempt, true, uid, null, false);
        assertThat(folder.getMessage(uid).isSet(Flags.Flag.SEEN)).isTrue();
        assertThat(folder.getMessage(uid).isSet(Flags.Flag.USER)).isFalse();
        assertThat(folder.getMessage(uid).getFlags().contains("CustomKey")).isTrue();

        folder.setFlags(new Flags(Flags.Flag.RECENT), false, uid, null, false);
        assertThat(folder.getMessage(uid).isSet(Flags.Flag.RECENT)).isTrue();

        // replaceFlags clears user keywords, preserves \Recent, and tolerates null flags
        folder.replaceFlags(null, uid, null, false);
        assertThat(folder.getMessage(uid).isSet(Flags.Flag.SEEN)).isFalse();
        assertThat(folder.getMessage(uid).getFlags().contains("CustomKey")).isFalse();
        assertThat(folder.getMessage(uid).isSet(Flags.Flag.RECENT)).isTrue();

        // Resetting recent clears \Recent
        assertThat(folder.getRecentCount(true)).isEqualTo(1);
        assertThat(folder.getRecentCount(false)).isZero();

        // Attempting to re-add \Recent via replaceFlags must be ignored
        Flags recentOnly = new Flags(Flags.Flag.RECENT);
        recentOnly.add(Flags.Flag.DELETED);
        folder.replaceFlags(recentOnly, uid, null, false);
        assertThat(folder.getMessage(uid).isSet(Flags.Flag.RECENT)).isFalse();
        assertThat(folder.getNonDeletedMessages()).isEmpty();

        // Listener isolation: mutating Flags in listener 1 must not corrupt listener 2
        List<Flags> listener2Flags = new ArrayList<>();
        AtomicInteger silentCalls = new AtomicInteger();
        FolderListener mutatingListener = new FolderListener() {
            @Override public void expunged(int msn) {}
            @Override public void added(int msn) {}
            @Override public void flagsUpdated(int msn, Flags flags, Long u) {
                flags.add(Flags.Flag.DRAFT);
            }
            @Override public void mailboxDeleted() {}
        };
        FolderListener observingListener = new FolderListener() {
            @Override public void expunged(int msn) {}
            @Override public void added(int msn) {}
            @Override public void flagsUpdated(int msn, Flags flags, Long u) {
                listener2Flags.add(flags);
            }
            @Override public void flagsUpdatedSilently(int msn, Flags flags, Long u) {
                silentCalls.incrementAndGet();
            }
            @Override public void mailboxDeleted() {}
        };

        folder.addListener(null);
        folder.addListener(mutatingListener);
        folder.addListener(mutatingListener); // duplicate ignored
        folder.addListener(observingListener);

        folder.setFlags(new Flags(Flags.Flag.FLAGGED), true, uid, null, true);
        assertThat(listener2Flags).hasSize(1);
        assertThat(listener2Flags.get(0).contains(Flags.Flag.FLAGGED)).isTrue();
        assertThat(listener2Flags.get(0).contains(Flags.Flag.DRAFT)).isFalse();

        // Silent listener receives flagsUpdatedSilently rather than flagsUpdated
        folder.setFlags(new Flags(Flags.Flag.ANSWERED), true, uid, observingListener, true);
        assertThat(listener2Flags).hasSize(1);
        assertThat(silentCalls.get()).isEqualTo(1);
    }

    @Test
    public void listenerSelfRemovalDuringCallbacksNeverThrowsCme() throws Exception {
        HierarchicalFolder folder = new HierarchicalFolder(null, "INBOX", true);
        AtomicInteger addedCount = new AtomicInteger();
        AtomicInteger flagCount = new AtomicInteger();
        AtomicInteger expungedCount = new AtomicInteger();
        AtomicInteger deletedCount = new AtomicInteger();

        folder.addListener(new FolderListener() {
            @Override public void added(int msn) {
                addedCount.incrementAndGet();
                folder.removeListener(this);
            }
            @Override public void expunged(int msn) {}
            @Override public void flagsUpdated(int msn, Flags flags, Long uid) {}
            @Override public void mailboxDeleted() {}
        });
        folder.addListener(new FolderListener() {
            @Override public void added(int msn) {}
            @Override public void expunged(int msn) {}
            @Override public void flagsUpdated(int msn, Flags flags, Long uid) {
                flagCount.incrementAndGet();
                folder.removeListener(this);
            }
            @Override public void mailboxDeleted() {}
        });
        folder.addListener(new FolderListener() {
            @Override public void added(int msn) {}
            @Override public void expunged(int msn) {
                expungedCount.incrementAndGet();
                folder.removeListener(this);
            }
            @Override public void flagsUpdated(int msn, Flags flags, Long uid) {}
            @Override public void mailboxDeleted() {}
        });
        folder.addListener(new FolderListener() {
            @Override public void added(int msn) {}
            @Override public void expunged(int msn) {}
            @Override public void flagsUpdated(int msn, Flags flags, Long uid) {}
            @Override public void mailboxDeleted() {
                deletedCount.incrementAndGet();
                folder.removeListener(this);
            }
        });

        long uid = folder.appendMessage(sampleMessage("m1"), new Flags(), new Date());
        folder.setFlags(new Flags(Flags.Flag.DELETED), true, uid, null, false);
        folder.expunge();
        folder.signalDeletion();

        // Second round should not re-invoke any detached listeners
        long uid2 = folder.appendMessage(sampleMessage("m2"), new Flags(Flags.Flag.DELETED), new Date());
        folder.setFlags(new Flags(Flags.Flag.SEEN), true, uid2, null, false);
        folder.expunge();
        folder.signalDeletion();

        assertThat(addedCount.get()).isEqualTo(1);
        assertThat(flagCount.get()).isEqualTo(1);
        assertThat(expungedCount.get()).isEqualTo(1);
        assertThat(deletedCount.get()).isEqualTo(1);
    }

    @Test
    public void uidFolderMethodsHonorJakartaMailContract() throws Exception {
        HierarchicalFolder folder = new HierarchicalFolder(null, "INBOX", true);
        long uid1 = folder.appendMessage(sampleMessage("m1"), new Flags(), new Date());
        long uid2 = folder.appendMessage(sampleMessage("m2"), new Flags(), new Date());
        long uid3 = folder.appendMessage(sampleMessage("m3"), new Flags(), new Date());

        assertThat(folder.getUIDValidity()).isEqualTo(folder.getUidValidity());
        assertThat(folder.getMessageByUID(uid2)).isSameAs(folder.getMessage(uid2).getMimeMessage());
        assertThat(folder.getMessageByUID(999L)).isNull();

        // LASTUID (-1) selects through the highest UID in the folder
        Message[] fromUid2 = folder.getMessagesByUID(uid2, UIDFolder.LASTUID);
        assertThat(fromUid2).containsExactly(
                folder.getMessage(uid2).getMimeMessage(),
                folder.getMessage(uid3).getMimeMessage());

        // Specific array lookup preserves length and order with null slots for missing UIDs
        assertThat(folder.getMessagesByUID(null)).isEmpty();
        Message[] byArray = folder.getMessagesByUID(new long[]{uid3, 999L, uid1});
        assertThat(byArray).hasSize(3);
        assertThat(byArray[0]).isSameAs(folder.getMessage(uid3).getMimeMessage());
        assertThat(byArray[1]).isNull();
        assertThat(byArray[2]).isSameAs(folder.getMessage(uid1).getMimeMessage());

        assertThat(folder.getUID(folder.getMessage(uid1).getMimeMessage())).isEqualTo(uid1);
        assertThatThrownBy(() -> folder.getUID(null)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> folder.getUID(sampleMessage("other"))).isInstanceOf(IllegalStateException.class);

        // Search respects FlagTerm
        folder.setFlags(new Flags(Flags.Flag.FLAGGED), true, uid2, null, false);
        assertThat(folder.search(new FlagTerm(new Flags(Flags.Flag.FLAGGED), true))).containsExactly(uid2);
    }

    @Test
    public void concurrentAppendAndExpungeKeepListenerExistsLinearized() throws Exception {
        for (int round = 0; round < 30; round++) {
            HierarchicalFolder folder = new HierarchicalFolder(null, "INBOX", true);
            folder.appendMessage(sampleMessage("seed"), new Flags(Flags.Flag.DELETED), new Date());

            // Verify the exact client-visible EXISTS invariant: added(msn) and expunged(msn)
            // arrive in strictly linearized order so (msn + pendingExpunges) never exceeds
            // total messages created (3) and never decreases before EXPUNGE is flushed.
            AtomicInteger pendingExpunges = new AtomicInteger(0);
            AtomicInteger highestVisibleExists = new AtomicInteger(1);
            List<String> violations = java.util.Collections.synchronizedList(new ArrayList<>());
            FolderListener invariantListener = new FolderListener() {
                @Override
                public synchronized void added(int msn) {
                    int visible = msn + pendingExpunges.get();
                    if (visible > 3 || visible < highestVisibleExists.get()) {
                        violations.add("Invalid EXISTS visible=" + visible
                                + " (msn=" + msn + ", pendingExpunges=" + pendingExpunges.get()
                                + ", prevMax=" + highestVisibleExists.get() + ")");
                    }
                    highestVisibleExists.set(Math.max(highestVisibleExists.get(), visible));
                }

                @Override
                public synchronized void expunged(int msn) {
                    pendingExpunges.incrementAndGet();
                }

                @Override public void flagsUpdated(int msn, Flags flags, Long uid) {}
                @Override public void mailboxDeleted() {}
            };
            folder.addListener(invariantListener);

            ImapSessionFolder sessionFolder = new ImapSessionFolder(folder, dummySession(), false);
            try {
                List<ThrowingRunnable> tasks = new ArrayList<>();
                tasks.add(() -> folder.appendMessage(sampleMessage("new1"), new Flags(), new Date()));
                tasks.add(() -> folder.appendMessage(sampleMessage("new2"), new Flags(), new Date()));
                tasks.add(folder::expunge);
                ConcurrencyTestSupport.runConcurrently(tasks);

                assertThat(violations).isEmpty();
                assertThat(highestVisibleExists.get()).isEqualTo(3);
                assertThat(sessionFolder.getVisibleMessageCount()).isEqualTo(3);
                int[] expunged = sessionFolder.getExpunged();
                assertThat(expunged).containsExactly(1);
                assertThat(sessionFolder.getVisibleMessageCount()).isEqualTo(2);
                assertThat(folder.getMessageCount()).isEqualTo(2);
                assertThat(folder.getMessageUids()).containsExactly(2L, 3L);
            } finally {
                sessionFolder.deselect();
                folder.removeListener(invariantListener);
            }
        }
    }

    @Test
    public void concurrentReplaceFlagsNeverExposesTransientUnseenToGetFirstUnseen() throws Exception {
        HierarchicalFolder folder = new HierarchicalFolder(null, "INBOX", true);
        long uid = folder.appendMessage(sampleMessage("seen"), new Flags(Flags.Flag.SEEN), new Date());
        Flags seenFlagged = new Flags(Flags.Flag.SEEN);
        seenFlagged.add(Flags.Flag.FLAGGED);
        Flags seenAnswered = new Flags(Flags.Flag.SEEN);
        seenAnswered.add(Flags.Flag.ANSWERED);

        AtomicBoolean stop = new AtomicBoolean(false);
        List<ThrowingRunnable> tasks = new ArrayList<>();
        tasks.add(() -> {
            try {
                for (int i = 0; i < 400; i++) {
                    folder.replaceFlags((i & 1) == 0 ? seenFlagged : seenAnswered, uid, null, false);
                }
            } finally {
                stop.set(true);
            }
        });
        for (int r = 0; r < 3; r++) {
            tasks.add(() -> {
                while (!stop.get()) {
                    assertThat(folder.getFirstUnseen()).isEqualTo(-1);
                    assertThat(folder.getUnseenCount()).isZero();
                }
            });
        }
        ConcurrencyTestSupport.runConcurrently(tasks);
    }

    @Test
    public void concurrentSelfMoveNeverExposesTransientDuplicateToReaders() throws Exception {
        HierarchicalFolder folder = new HierarchicalFolder(null, "INBOX", true);
        long initialUid = folder.appendMessage(sampleMessage("only"), new Flags(), new Date());

        AtomicBoolean stop = new AtomicBoolean(false);
        List<ThrowingRunnable> tasks = new ArrayList<>();
        tasks.add(() -> {
            long currentUid = initialUid;
            try {
                for (int i = 0; i < 150; i++) {
                    currentUid = folder.moveMessage(currentUid, folder);
                }
            } finally {
                stop.set(true);
            }
        });
        for (int r = 0; r < 3; r++) {
            tasks.add(() -> {
                while (!stop.get()) {
                    assertThat(folder.getMessages()).hasSize(1);
                    assertThat(folder.getMessageUids()).hasSize(1);
                }
            });
        }
        ConcurrencyTestSupport.runConcurrently(tasks);
    }
}
