package com.icegreen.greenmail.store;

import com.icegreen.greenmail.imap.ImapConstants;
import com.icegreen.greenmail.test.ConcurrencyTestSupport;
import com.icegreen.greenmail.test.ConcurrencyTestSupport.ThrowingRunnable;
import com.icegreen.greenmail.util.GreenMailUtil;
import jakarta.mail.Flags;
import jakarta.mail.Quota;
import jakarta.mail.internet.MimeMessage;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Date;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

public class InMemoryStoreTest {

    @Test
    public void getMailboxResolvesStrictlyAndRejectsInvalidRootsOrEmptySegments() throws Exception {
        InMemoryStore store = new InMemoryStore();
        MailFolder root = store.getMailbox(ImapConstants.USER_NAMESPACE);
        assertThat(root).isNotNull();
        assertThat(root.getFullName()).isEqualTo(ImapConstants.USER_NAMESPACE);
        assertThat(store.getMailbox("#MAIL")).isSameAs(root);

        MailFolder userRoot = store.createMailbox(root, "alice", false);
        MailFolder inbox = store.createMailbox(userRoot, "INBOX", true);
        MailFolder sub = store.createMailbox(inbox, "Work", true);

        assertThat(store.getMailbox("#mail.alice.INBOX")).isSameAs(inbox);
        assertThat(store.getMailbox("#MAIL.ALICE.inbox.work")).isSameAs(sub);

        // Missing or invalid namespace root throws IllegalStateException
        assertThatThrownBy(() -> store.getMailbox(null)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> store.getMailbox("")).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> store.getMailbox("INBOX")).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> store.getMailbox("#other.alice.INBOX")).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> store.getMailbox(".#mail.alice.INBOX")).isInstanceOf(IllegalStateException.class);

        // Empty hierarchy segments must never silently collapse to an existing mailbox
        assertThat(store.getMailbox("#mail.")).isNull();
        assertThat(store.getMailbox("#mail..alice.INBOX")).isNull();
        assertThat(store.getMailbox("#mail.alice..INBOX")).isNull();
        assertThat(store.getMailbox("#mail.alice.INBOX.")).isNull();
        assertThat(store.getMailbox("#mail.alice.INBOX..Work")).isNull();

        // getMailbox(parent, name) null & foreign folder guards
        assertThat(store.getMailbox(userRoot, "inbox")).isSameAs(inbox);
        assertThat(store.getMailbox(userRoot, null)).isNull();
        assertThat(store.getMailbox((MailFolder) null, "INBOX")).isNull();
    }

    @Test
    public void createDeleteAndSetSelectableEnforceHierarchyInvariants() throws Exception {
        InMemoryStore store = new InMemoryStore();
        MailFolder root = store.getMailbox(ImapConstants.USER_NAMESPACE);
        MailFolder userRoot = store.createMailbox(root, "alice", false);
        MailFolder parent = store.createMailbox(userRoot, "Parent", true);

        // Invalid create arguments
        assertThatThrownBy(() -> store.createMailbox(null, "Child", true))
                .isInstanceOf(FolderException.class);
        assertThatThrownBy(() -> store.createMailbox(userRoot, null, true))
                .isInstanceOf(FolderException.class);
        assertThatThrownBy(() -> store.createMailbox(userRoot, "", true))
                .isInstanceOf(FolderException.class);
        assertThatThrownBy(() -> store.createMailbox(userRoot, "a.b", true))
                .isInstanceOf(FolderException.class);
        assertThatThrownBy(() -> store.createMailbox(userRoot, "a\0b", true))
                .isInstanceOf(FolderException.class);

        // Duplicate error message must not leak internal object graph / sibling lists
        assertThatThrownBy(() -> store.createMailbox(userRoot, "PARENT", true))
                .isInstanceOf(FolderException.class)
                .hasMessageContaining("already exists")
                .hasMessageNotContaining("HierarchicalFolder{");

        // setSelectable guards
        assertThatThrownBy(() -> store.setSelectable(null, true))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> store.setSelectable(root, true))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(root.isSelectable()).isFalse();

        // Root cannot be deleted
        assertThatThrownBy(() -> store.deleteMailbox(root))
                .isInstanceOf(FolderException.class)
                .hasMessageContaining("root");
        assertThatThrownBy(() -> store.deleteMailbox(null))
                .isInstanceOf(FolderException.class);

        // Mailbox with children cannot be deleted
        MailFolder child = store.createMailbox(parent, "Child", true);
        assertThatThrownBy(() -> store.deleteMailbox(parent))
                .isInstanceOf(FolderException.class)
                .hasMessageContaining("children");

        // Non-empty mailbox cannot be deleted
        child.store(GreenMailUtil.newMimeMessage("From: b@test.com\r\nTo: a@test.com\r\nSubject: sub\r\n\r\nbody"));
        assertThatThrownBy(() -> store.deleteMailbox(child))
                .isInstanceOf(FolderException.class)
                .hasMessageContaining("non-empty");

        // Deleting empty child succeeds; deleting it again fails as non-existent
        child.deleteAllMessages();
        store.deleteMailbox(child);
        assertThatThrownBy(() -> store.deleteMailbox(child))
                .isInstanceOf(FolderException.class)
                .hasMessageContaining("does not exist");

        // Cannot create under detached folder
        assertThatThrownBy(() -> store.createMailbox(child, "GrandChild", true))
                .isInstanceOf(FolderException.class)
                .hasMessageContaining("does not exist");

        // getChildren returns unmodifiable view and handles null parent safely
        assertThat(store.getChildren(null)).isEmpty();
        Collection<MailFolder> userChildren = store.getChildren(userRoot);
        assertThatThrownBy(() -> userChildren.add(parent))
                .isInstanceOf(UnsupportedOperationException.class);
    }

    @Test
    public void renameEnforcesValidationDetachedCheckAndRetiredUidValidity() throws Exception {
        InMemoryStore store = new InMemoryStore();
        MailFolder root = store.getMailbox(ImapConstants.USER_NAMESPACE);
        MailFolder userRoot = store.createMailbox(root, "alice", false);

        MailFolder folderA = store.createMailbox(userRoot, "A", true);
        MailFolder subA = store.createMailbox(folderA, "Sub", true);
        MailFolder folderB = store.createMailbox(userRoot, "B", true);
        MailFolder subB = store.createMailbox(folderB, "Sub", true);
        long bUidValidity = folderB.getUidValidity();
        long subBUidValidity = subB.getUidValidity();
        assertThat(bUidValidity).isGreaterThan(folderA.getUidValidity());
        assertThat(subBUidValidity).isGreaterThan(subA.getUidValidity());

        // Invalid targets leave hierarchy untouched
        assertThatThrownBy(() -> store.renameMailbox(null, "C")).isInstanceOf(FolderException.class);
        assertThatThrownBy(() -> store.renameMailbox(root, "C")).isInstanceOf(FolderException.class);
        assertThatThrownBy(() -> store.renameMailbox(userRoot, "C")).isInstanceOf(FolderException.class);
        assertThatThrownBy(() -> store.renameMailbox(folderA, null)).isInstanceOf(FolderException.class);
        assertThatThrownBy(() -> store.renameMailbox(folderA, "")).isInstanceOf(FolderException.class);
        assertThatThrownBy(() -> store.renameMailbox(folderA, ".C")).isInstanceOf(FolderException.class);
        assertThatThrownBy(() -> store.renameMailbox(folderA, "C.")).isInstanceOf(FolderException.class);
        assertThatThrownBy(() -> store.renameMailbox(folderA, "C..D")).isInstanceOf(FolderException.class);
        assertThatThrownBy(() -> store.renameMailbox(folderA, "C\0D")).isInstanceOf(FolderException.class);
        assertThatThrownBy(() -> store.renameMailbox(folderA, "Missing.Target")).isInstanceOf(FolderException.class);
        assertThatThrownBy(() -> store.renameMailbox(folderA, "A.Sub.Cycle")).isInstanceOf(FolderException.class);
        assertThatThrownBy(() -> store.renameMailbox(folderA, "a")).isInstanceOf(FolderException.class);
        assertThatThrownBy(() -> store.renameMailbox(folderA, "B")).isInstanceOf(FolderException.class);

        // Delete B.Sub and B, then rename older A (with A.Sub) to B:
        // both B and B.Sub must receive strictly greater UIDVALIDITY than the retired values (RFC 3501 §§2.3.1.1, 6.3.5).
        store.deleteMailbox(subB);
        store.deleteMailbox(folderB);
        store.renameMailbox(folderA, "B");

        assertThat(store.getMailbox("#mail.alice.A")).isNull();
        assertThat(store.getMailbox("#mail.alice.B")).isSameAs(folderA);
        assertThat(store.getMailbox("#mail.alice.B.Sub")).isSameAs(subA);
        assertThat(folderA.getFullName()).isEqualTo("#mail.alice.B");
        assertThat(subA.getFullName()).isEqualTo("#mail.alice.B.Sub");
        assertThat(folderA.getUidValidity()).isGreaterThan(bUidValidity);
        assertThat(subA.getUidValidity()).isGreaterThan(subBUidValidity);

        // A folder from a different store (not attached to this store's root) cannot be deleted or renamed
        InMemoryStore otherStore = new InMemoryStore();
        MailFolder otherUser = otherStore.createMailbox(otherStore.getMailbox(ImapConstants.USER_NAMESPACE), "alice", false);
        MailFolder foreignFolder = otherStore.createMailbox(otherUser, "Foreign", true);
        assertThatThrownBy(() -> store.deleteMailbox(foreignFolder))
                .isInstanceOf(FolderException.class)
                .hasMessageContaining("does not exist");
        assertThatThrownBy(() -> store.renameMailbox(foreignFolder, "Moved"))
                .isInstanceOf(FolderException.class)
                .hasMessageContaining("does not exist");
    }

    @Test
    public void listMailboxesReturnsUnmodifiableMatchesAndHandlesEdgePatterns() throws Exception {
        InMemoryStore store = new InMemoryStore();
        MailFolder root = store.getMailbox(ImapConstants.USER_NAMESPACE);
        MailFolder alice = store.createMailbox(root, "alice", false);
        MailFolder inbox = store.createMailbox(alice, "INBOX", true);
        MailFolder work = store.createMailbox(alice, "Work", true);
        MailFolder proj = store.createMailbox(work, "Proj", true);

        assertThat(store.listMailboxes(null)).isEmpty();
        assertThat(store.listMailboxes("")).isEmpty();
        assertThat(store.listMailboxes("#other.*")).isEmpty();
        assertThat(store.listMailboxes("#mail..*")).isEmpty();
        assertThat(store.listMailboxes("#mail.alice..Work")).isEmpty();

        Collection<MailFolder> topLevel = store.listMailboxes("#mail.alice.%");
        assertThat(topLevel).containsExactlyInAnyOrder(inbox, work);
        assertThatThrownBy(() -> topLevel.add(proj)).isInstanceOf(UnsupportedOperationException.class);

        Collection<MailFolder> allAlice = store.listMailboxes("#MAIL.ALICE.*");
        assertThat(allAlice).containsExactlyInAnyOrder(inbox, work, proj);

        Collection<MailFolder> exact = store.listMailboxes("#mail.alice.Work");
        assertThat(exact).containsExactly(work);
        assertThatThrownBy(() -> exact.clear()).isInstanceOf(UnsupportedOperationException.class);
    }

    @Test
    public void quotaStorageCalculationAndPrefixIsolationAreAccurate() throws Exception {
        InMemoryStore store = new InMemoryStore();
        MailFolder root = store.getMailbox(ImapConstants.USER_NAMESPACE);
        MailFolder alice = store.createMailbox(root, "alice", false);
        MailFolder aliceInbox = store.createMailbox(alice, "INBOX", true);
        MailFolder aliceSub = store.createMailbox(aliceInbox, "Sub", true);
        MailFolder bob = store.createMailbox(root, "bob", false);
        MailFolder bobInbox = store.createMailbox(bob, "INBOX", true);

        MimeMessage m1 = GreenMailUtil.newMimeMessage("From: b@test.com\r\nTo: a@test.com\r\nSubject: s1\r\n\r\nhello");
        MimeMessage m2 = GreenMailUtil.newMimeMessage("From: b@test.com\r\nTo: a@test.com\r\nSubject: s2\r\n\r\nworld");
        aliceInbox.appendMessage(m1, new Flags(), new Date());
        aliceSub.appendMessage(m2, new Flags(), new Date());
        bobInbox.appendMessage(m1, new Flags(), new Date());

        long expectedOctets = aliceInbox.getMessages().get(0).getAttributes().getSize()
                + aliceSub.getMessages().get(0).getAttributes().getSize();
        long expectedStorageUnits = ((expectedOctets - 1L) / 1024L) + 1L;

        Quota defaultQuota = new Quota("");
        defaultQuota.setResourceLimit(ImapConstants.STORAGE, 100);
        defaultQuota.setResourceLimit(ImapConstants.MESSAGES, 50);
        store.setQuota(defaultQuota, "alice");

        Quota[] aliceQuotas = store.getQuota("INBOX.Sub", "alice", true);
        assertThat(aliceQuotas).hasSize(1);
        assertThat(aliceQuotas[0].resources).anySatisfy(r -> {
            assertThat(r.name).isEqualTo(ImapConstants.STORAGE);
            assertThat(r.usage).isEqualTo(expectedStorageUnits);
            assertThat(r.limit).isEqualTo(100L);
        }).anySatisfy(r -> {
            assertThat(r.name).isEqualTo(ImapConstants.MESSAGES);
            assertThat(r.usage).isEqualTo(2L);
            assertThat(r.limit).isEqualTo(50L);
        });

        // Empty qualifiedRootPrefix must NEVER resolve to #mail root and leak all users' counts
        store.setQuota(defaultQuota, "");
        Quota[] emptyPrefixQuotas = store.getQuota("", "", false);
        assertThat(emptyPrefixQuotas).hasSize(1);
        assertThat(emptyPrefixQuotas[0].resources).allSatisfy(r -> assertThat(r.usage).isZero());

        // Returned quotas are defensive copies
        aliceQuotas[0].resources[0].usage = 99999L;
        Quota[] fresh = store.getQuota("", "alice", false);
        assertThat(fresh[0].resources[0].usage).isNotEqualTo(99999L);

        // Null / invalid setQuota arguments rejected
        assertThatThrownBy(() -> store.setQuota(null, "alice")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> store.setQuota(defaultQuota, null)).isInstanceOf(IllegalArgumentException.class);
        Quota negative = new Quota("");
        negative.setResourceLimit(ImapConstants.MESSAGES, -1);
        assertThatThrownBy(() -> store.setQuota(negative, "alice")).isInstanceOf(IllegalArgumentException.class);
        Quota unsupported = new Quota("");
        unsupported.setResourceLimit("UNKNOWN", 10);
        assertThatThrownBy(() -> store.setQuota(unsupported, "alice")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    public void concurrentRenameAndListNeverObserveMissingOrTornFolders() throws Exception {
        InMemoryStore store = new InMemoryStore();
        MailFolder root = store.getMailbox(ImapConstants.USER_NAMESPACE);
        MailFolder userRoot = store.createMailbox(root, "alice", false);
        MailFolder branchA = store.createMailbox(userRoot, "BranchA", true);
        MailFolder branchB = store.createMailbox(userRoot, "BranchB", true);
        MailFolder target = store.createMailbox(branchA, "Item1", true);

        AtomicBoolean stop = new AtomicBoolean(false);
        List<ThrowingRunnable> tasks = new ArrayList<>();

        // Writer oscillates target across parents and renames it
        tasks.add(() -> {
            try {
                for (int i = 0; i < 300; i++) {
                    if ((i & 1) == 0) {
                        store.renameMailbox(target, "BranchB.Item2");
                    } else {
                        store.renameMailbox(target, "BranchA.Item1");
                    }
                }
            } finally {
                stop.set(true);
            }
        });

        // Concurrent readers verify listMailboxes and getMailbox always see a consistent hierarchy
        for (int r = 0; r < 4; r++) {
            tasks.add(() -> {
                while (!stop.get()) {
                    Collection<MailFolder> listed = store.listMailboxes("#mail.alice.*");
                    Set<String> names = listed.stream()
                            .map(MailFolder::getFullName)
                            .collect(Collectors.toSet());
                    // Never torn ("BranchB.Item1" or "BranchA.Item2"), never missing, never both
                    assertThat(names).doesNotContain("#mail.alice.BranchB.Item1", "#mail.alice.BranchA.Item2");
                    boolean hasAtA = names.contains("#mail.alice.BranchA.Item1");
                    boolean hasAtB = names.contains("#mail.alice.BranchB.Item2");
                    assertThat(hasAtA ^ hasAtB)
                            .as("Target folder must appear in exactly one valid location, saw: %s", names)
                            .isTrue();

                    // Direct getFullName() must never expose torn (newParent, oldName) state
                    assertThat(target.getFullName())
                            .isIn("#mail.alice.BranchA.Item1", "#mail.alice.BranchB.Item2");
                    // Torn paths must never resolve
                    assertThat(store.getMailbox("#mail.alice.BranchB.Item1")).isNull();
                    assertThat(store.getMailbox("#mail.alice.BranchA.Item2")).isNull();
                }
            });
        }

        ConcurrencyTestSupport.runConcurrently(tasks);
    }

    @Test
    public void folderExceptionIsRemoteHandlesNullStatusSafely() {
        FolderException plain = new FolderException("error");
        assertThat(plain.getStatus()).isNull();
        assertThat(plain.isRemote()).isFalse();
        assertThat(plain.getRemoteServer()).isNull();
        assertThat(plain.getResponseCode()).isNull();

        plain.setResponseCode("TRYCREATE");
        assertThat(plain.getResponseCode()).isEqualTo("TRYCREATE");

        FolderException local = new FolderException("exists", FolderException.ALREADY_EXISTS_LOCALLY);
        assertThat(local.isRemote()).isFalse();

        FolderException remoteExists = new FolderException("remote", FolderException.ALREADY_EXISTS_REMOTELY, "imap://other");
        assertThat(remoteExists.isRemote()).isTrue();
        assertThat(remoteExists.getRemoteServer()).isEqualTo("imap://other");

        FolderException remoteCreated = new FolderException("remote", FolderException.IF_CREATED_REMOTE);
        assertThat(remoteCreated.isRemote()).isTrue();
    }
}
