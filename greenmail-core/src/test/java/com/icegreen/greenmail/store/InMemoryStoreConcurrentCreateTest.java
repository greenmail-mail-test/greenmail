package com.icegreen.greenmail.store;

import com.icegreen.greenmail.imap.ImapConstants;
import com.icegreen.greenmail.test.ConcurrencyTestSupport;
import com.icegreen.greenmail.test.ConcurrencyTestSupport.ThrowingRunnable;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

public class InMemoryStoreConcurrentCreateTest {
    private static final int THREADS = 8;

    @Test
    public void concurrentCreateOfSameMailboxCreatesSingleFolder() throws Exception {
        for (int round = 0; round < 20; round++) {
            InMemoryStore store = new InMemoryStore();
            MailFolder parent = store.getMailbox(ImapConstants.USER_NAMESPACE);

            List<MailFolder> created = Collections.synchronizedList(new ArrayList<>());
            List<Throwable> failures = ConcurrencyTestSupport.runConcurrentlyCollectingFailures(
                THREADS, () -> created.add(store.createMailbox(parent, "foo", true)));

            // Exactly one thread creates the mailbox, the others are told it already exists
            assertThat(created).hasSize(1);
            assertThat(failures).hasSize(THREADS - 1)
                .allSatisfy(e -> assertThat(e).isInstanceOf(FolderException.class)
                    .hasMessageContaining("already exists"));
            assertThat(store.getChildren(parent)).hasSize(1);
            assertThat(store.getMailbox(parent, "foo")).isEqualTo(created.get(0));
        }
    }

    @Test
    public void concurrentCreateOfCaseVariantMailboxCreatesSingleFolder() throws Exception {
        String[] variants = {"foo", "FOO", "Foo", "fOo", "foO", "FOo", "fOO", "FoO"};
        for (int round = 0; round < 20; round++) {
            InMemoryStore store = new InMemoryStore();
            MailFolder parent = store.getMailbox(ImapConstants.USER_NAMESPACE);

            List<MailFolder> created = Collections.synchronizedList(new ArrayList<>());
            List<ThrowingRunnable> tasks = new ArrayList<>();
            for (String name : variants) {
                tasks.add(() -> created.add(store.createMailbox(parent, name, true)));
            }
            List<Throwable> failures = ConcurrencyTestSupport.runConcurrentlyCollectingFailures(tasks);

            assertThat(created).hasSize(1);
            assertThat(failures).hasSize(variants.length - 1)
                .allSatisfy(e -> assertThat(e).isInstanceOf(FolderException.class)
                    .hasMessageContaining("already exists"));
            assertThat(store.getChildren(parent)).hasSize(1);
            assertThat(store.getMailbox(parent, "foo")).isEqualTo(created.get(0));
        }
    }
}
