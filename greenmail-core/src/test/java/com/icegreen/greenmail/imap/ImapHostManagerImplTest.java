package com.icegreen.greenmail.imap;

import com.icegreen.greenmail.store.FolderException;
import com.icegreen.greenmail.store.FolderListener;
import com.icegreen.greenmail.store.InMemoryStore;
import com.icegreen.greenmail.store.MailFolder;
import com.icegreen.greenmail.user.GreenMailUser;
import com.icegreen.greenmail.user.UserImpl;
import com.icegreen.greenmail.util.GreenMailUtil;
import jakarta.mail.Flags;
import org.junit.Before;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

public class ImapHostManagerImplTest {

    private ImapHostManagerImpl host;
    private GreenMailUser alice;
    private GreenMailUser bob;

    @Before
    public void setUp() throws FolderException {
        host = new ImapHostManagerImpl(new InMemoryStore());
        alice = new UserImpl("alice@localhost", "alice", "pwd", host);
        bob = new UserImpl("bob@localhost", "bob", "pwd", host);
        host.createPrivateMailAccount(alice);
        host.createPrivateMailAccount(bob);
    }

    @Test
    public void namespaceRootsAndAccountRootsAreNotAccessibleAsMailboxes() throws Exception {
        String aliceNs = ImapConstants.USER_NAMESPACE + "." + alice.getQualifiedMailboxName();
        String bobNs = ImapConstants.USER_NAMESPACE + "." + bob.getQualifiedMailboxName();
        host.createMailbox(alice, "Work");
        host.subscribe(alice, "Work");

        String[] inaccessible = {
            null,
            "",
            ".",
            "..",
            "#mail",
            "#MAIL",
            "#mail.",
            aliceNs,
            aliceNs.toUpperCase(),
            aliceNs + ".",
            "#other",
            "#other." + alice.getQualifiedMailboxName() + ".INBOX",
            bobNs,
            bobNs + ".INBOX"
        };

        for (String name : inaccessible) {
            assertThat(host.getFolder(alice, name)).as("getFolder(%s)", name).isNull();
            assertThatThrownBy(() -> host.getFolder(alice, name, true))
                .as("getFolder(%s, mustExist=true)", name)
                .isInstanceOf(FolderException.class);
            assertThatThrownBy(() -> host.createMailbox(alice, name))
                .as("createMailbox(%s)", name)
                .isInstanceOf(FolderException.class);
            assertThatThrownBy(() -> host.deleteMailbox(alice, name))
                .as("deleteMailbox(%s)", name)
                .isInstanceOf(FolderException.class);
            assertThatThrownBy(() -> host.subscribe(alice, name))
                .as("subscribe(%s)", name)
                .isInstanceOf(FolderException.class);
            assertThatThrownBy(() -> host.unsubscribe(alice, name))
                .as("unsubscribe(%s)", name)
                .isInstanceOf(FolderException.class);
            assertThatThrownBy(() -> host.renameMailbox(alice, name, "Renamed"))
                .as("renameMailbox(%s -> Renamed)", name)
                .isInstanceOf(FolderException.class);
            assertThatThrownBy(() -> host.renameMailbox(alice, "Work", name))
                .as("renameMailbox(Work -> %s)", name)
                .isInstanceOf(FolderException.class);
            assertThat(host.listMailboxes(alice, name)).as("listMailboxes(%s)", name).isEmpty();
            assertThat(host.listSubscribedMailboxes(alice, name))
                .as("listSubscribedMailboxes(%s)", name).isEmpty();
        }

        for (String pattern : new String[]{"#mail.*", "#mail.%", bobNs + ".*", "#other.*"}) {
            assertThat(host.listMailboxes(alice, pattern)).as("listMailboxes(%s)", pattern).isEmpty();
            assertThat(host.listSubscribedMailboxes(alice, pattern))
                .as("listSubscribedMailboxes(%s)", pattern).isEmpty();
        }

        // Alice's account and Bob's account remain untouched
        assertThat(host.getInbox(alice)).isNotNull();
        assertThat(host.getFolder(alice, "Work")).isNotNull();
        assertThat(host.getInbox(bob)).isNotNull();
    }

    @Test
    public void nullUserIsSafelyRejected() throws Exception {
        assertThat(host.getFolder(null, "INBOX")).isNull();
        assertThat(host.listMailboxes(null, "*")).isEmpty();
        assertThat(host.listSubscribedMailboxes(null, "*")).isEmpty();
        assertThatThrownBy(() -> host.createMailbox(null, "Work")).isInstanceOf(FolderException.class);
        assertThatThrownBy(() -> host.deleteMailbox(null, "Work")).isInstanceOf(FolderException.class);
        assertThatThrownBy(() -> host.renameMailbox(null, "Work", "Other")).isInstanceOf(FolderException.class);
        assertThatThrownBy(() -> host.subscribe(null, "INBOX")).isInstanceOf(FolderException.class);
        assertThatThrownBy(() -> host.unsubscribe(null, "INBOX")).isInstanceOf(FolderException.class);
    }

    @Test
    public void nulCharacterInMailboxNamesIsRejected() throws Exception {
        MailFolder work = host.createMailbox(alice, "Work");
        for (String bad : new String[]{"foo\0bar", "\0", "Work.\0"}) {
            assertThat(host.getFolder(alice, bad)).isNull();
            assertThat(host.listMailboxes(alice, bad)).isEmpty();
            assertThatThrownBy(() -> host.createMailbox(alice, bad))
                .as("createMailbox(%s)", bad)
                .isInstanceOf(FolderException.class)
                .hasMessageContaining("Invalid mailbox name");
            assertThatThrownBy(() -> host.renameMailbox(alice, "Work", bad))
                .as("renameMailbox(Work -> %s)", bad)
                .isInstanceOf(FolderException.class)
                .hasMessageContaining("Invalid target mailbox name");
        }
        // Direct Store API callers are also protected against null, empty, and NUL names
        for (String badDirect : new String[]{null, "", "foo\0bar", "\0"}) {
            assertThatThrownBy(() -> host.getStore().createMailbox(work, badDirect, true))
                .as("store.createMailbox(%s)", badDirect)
                .isInstanceOf(FolderException.class)
                .hasMessageContaining("Invalid mailbox name");
            assertThatThrownBy(() -> host.getStore().renameMailbox(work, badDirect))
                .as("store.renameMailbox(%s)", badDirect)
                .isInstanceOf(FolderException.class)
                .hasMessageContaining("Invalid target mailbox name");
        }
        // Foreign namespace rejection still reports namespace error rather than invalid name
        assertThatThrownBy(() -> host.createMailbox(alice, "#other.Box"))
            .isInstanceOf(FolderException.class)
            .hasMessageContaining("outside of the namespace");
        assertThat(host.getFolder(alice, "Work")).isNotNull();
    }

    @Test
    public void createMailboxDoesNotResurrectDeletedAccount() {
        host.deletePrivateMailAccount(alice);
        assertThatThrownBy(() -> host.createMailbox(alice, "Work"))
            .isInstanceOf(FolderException.class);
        assertThat(host.getFolder(alice, "Work")).isNull();
        assertThat(host.getInbox(alice)).isNull();
    }

    @Test
    public void uidValidityStrictlyIncreasesAcrossDeleteCreateAndRename() throws Exception {
        // 1. DELETE + CREATE in same second yields strictly greater UIDVALIDITY (RFC 3501 §§6.3.3-6.3.4)
        MailFolder first = host.createMailbox(alice, "Cycle");
        long uv1 = first.getUidValidity();
        host.deleteMailbox(alice, "Cycle");

        MailFolder second = host.createMailbox(alice, "Cycle");
        long uv2 = second.getUidValidity();
        assertThat(uv2).isGreaterThan(uv1);

        // 2. RENAME + CREATE of old name yields strictly greater UIDVALIDITY (RFC 3501 §6.3.5)
        host.renameMailbox(alice, "Cycle", "CycleMoved");
        MailFolder third = host.createMailbox(alice, "Cycle");
        assertThat(third.getUidValidity()).isGreaterThan(uv2);

        // 3. RENAME of an older folder (and descendant) onto a retired name advances UIDVALIDITY
        MailFolder older = host.createMailbox(alice, "Older");
        MailFolder olderChild = host.createMailbox(alice, "Older.Sub");
        long olderUv = older.getUidValidity();
        long olderChildUv = olderChild.getUidValidity();

        MailFolder newer = host.createMailbox(alice, "Newer");
        MailFolder newerChild = host.createMailbox(alice, "Newer.Sub");
        long newerUv = newer.getUidValidity();
        long newerChildUv = newerChild.getUidValidity();
        assertThat(newerUv).isGreaterThan(olderUv);
        assertThat(newerChildUv).isGreaterThan(olderChildUv);

        host.deleteMailbox(alice, "Newer.Sub");
        host.deleteMailbox(alice, "Newer");

        host.renameMailbox(alice, "Older", "Newer");
        assertThat(host.getFolder(alice, "Newer").getUidValidity()).isGreaterThan(newerUv);
        assertThat(host.getFolder(alice, "Newer.Sub").getUidValidity()).isGreaterThan(newerChildUv);
    }

    @Test
    public void concurrentDeleteAndRenameMaintainHierarchyIntegrity() throws Exception {
        int rounds = 20;

        // 1. Concurrent DELETE of the same leaf mailbox: exactly one succeeds
        for (int r = 0; r < rounds; r++) {
            String name = "LeafDel" + r;
            host.createMailbox(alice, name);
            List<Exception> failures = Collections.synchronizedList(new ArrayList<>());
            CyclicBarrier barrier = new CyclicBarrier(4);
            Thread[] threads = new Thread[4];
            for (int i = 0; i < threads.length; i++) {
                threads[i] = new Thread(() -> {
                    try {
                        barrier.await();
                        host.deleteMailbox(alice, name);
                    } catch (Exception e) {
                        failures.add(e);
                    }
                });
                threads[i].start();
            }
            for (Thread t : threads) {
                t.join();
            }
            assertThat(failures).hasSize(3)
                .allSatisfy(e -> assertThat(e).isInstanceOf(FolderException.class));
            assertThat(host.getFolder(alice, name)).isNull();
        }

        // 2. Concurrent DELETE of a selectable parent with children: exactly one transitions to \Noselect
        for (int r = 0; r < rounds; r++) {
            String parent = "ParentDel" + r;
            host.createMailbox(alice, parent);
            host.createMailbox(alice, parent + ".Child");
            List<Exception> failures = Collections.synchronizedList(new ArrayList<>());
            CyclicBarrier barrier = new CyclicBarrier(4);
            Thread[] threads = new Thread[4];
            for (int i = 0; i < threads.length; i++) {
                threads[i] = new Thread(() -> {
                    try {
                        barrier.await();
                        host.deleteMailbox(alice, parent);
                    } catch (Exception e) {
                        failures.add(e);
                    }
                });
                threads[i].start();
            }
            for (Thread t : threads) {
                t.join();
            }
            assertThat(failures).hasSize(3)
                .allSatisfy(e -> assertThat(e).isInstanceOf(FolderException.class));
            assertThat(host.getFolder(alice, parent).isSelectable()).isFalse();
            assertThat(host.getFolder(alice, parent + ".Child")).isNotNull();
        }

        // 3. Concurrent opposing RENAME (a -> b.x vs b -> a.y): never creates cycles
        for (int r = 0; r < rounds; r++) {
            String a = "CycleA" + r;
            String b = "CycleB" + r;
            host.createMailbox(alice, a);
            host.createMailbox(alice, b);
            List<Exception> failures = Collections.synchronizedList(new ArrayList<>());
            CyclicBarrier barrier = new CyclicBarrier(2);
            Thread t1 = new Thread(() -> {
                try {
                    barrier.await();
                    host.renameMailbox(alice, a, b + ".x");
                } catch (Exception e) {
                    failures.add(e);
                }
            });
            Thread t2 = new Thread(() -> {
                try {
                    barrier.await();
                    host.renameMailbox(alice, b, a + ".y");
                } catch (Exception e) {
                    failures.add(e);
                }
            });
            t1.start();
            t2.start();
            t1.join();
            t2.join();

            // Exactly one succeeds and the other fails; listing must not stack-overflow
            assertThat(failures).hasSize(1);
            assertThat(failures.get(0)).isInstanceOf(FolderException.class);
            Collection<MailFolder> listed = host.listMailboxes(alice, "*");
            assertThat(listed).isNotEmpty();
        }

        // 4. Concurrent RENAME to the same target name: exactly one wins, no duplicate siblings
        for (int r = 0; r < rounds; r++) {
            String src1 = "DupSrcA" + r;
            String src2 = "DupSrcB" + r;
            String target = "DupTarget" + r;
            host.createMailbox(alice, src1);
            host.createMailbox(alice, src2);
            List<Exception> failures = Collections.synchronizedList(new ArrayList<>());
            CyclicBarrier barrier = new CyclicBarrier(2);
            Thread t1 = new Thread(() -> {
                try {
                    barrier.await();
                    host.renameMailbox(alice, src1, target);
                } catch (Exception e) {
                    failures.add(e);
                }
            });
            Thread t2 = new Thread(() -> {
                try {
                    barrier.await();
                    host.renameMailbox(alice, src2, target);
                } catch (Exception e) {
                    failures.add(e);
                }
            });
            t1.start();
            t2.start();
            t1.join();
            t2.join();

            assertThat(failures).hasSize(1);
            assertThat(failures.get(0)).isInstanceOf(FolderException.class);
            assertThat(host.getFolder(alice, target)).isNotNull();
            assertThat(host.listMailboxes(alice, target)).hasSize(1);
        }
    }

    @Test
    public void inboxCaseNormalizationAcrossRelativeAndQualifiedNames() throws Exception {
        String aliceNs = ImapConstants.USER_NAMESPACE + "." + alice.getQualifiedMailboxName();
        MailFolder inbox = host.getInbox(alice);
        assertThat(inbox).isNotNull();

        for (String variant : new String[]{
            "INBOX", "inbox", "InBoX",
            aliceNs + ".INBOX", aliceNs + ".inbox", aliceNs.toUpperCase() + ".InBoX"
        }) {
            assertThat(host.getFolder(alice, variant)).as("getFolder(%s)", variant).isSameAs(inbox);
            assertThatThrownBy(() -> host.createMailbox(alice, variant))
                .as("createMailbox(%s)", variant)
                .isInstanceOf(FolderException.class);
            assertThatThrownBy(() -> host.deleteMailbox(alice, variant))
                .as("deleteMailbox(%s)", variant)
                .isInstanceOf(FolderException.class);
        }

        // Inferior under lowercase inbox resolves under canonical INBOX
        MailFolder sub = host.createMailbox(alice, "inbox.Sub");
        assertThat(sub.getFullName()).isEqualTo(aliceNs + ".INBOX.Sub");
        assertThat(host.getFolder(alice, "INBOX.Sub")).isSameAs(sub);
        assertThat(host.getFolder(alice, "inbox.sub")).isSameAs(sub);
        assertThat(host.getFolder(alice, aliceNs + ".inbox.Sub")).isSameAs(sub);

        // Renaming lowercase / qualified INBOX triggers special RFC 3501 §6.3.5 behavior
        inbox.store(GreenMailUtil.newMimeMessage("From: a@localhost\r\nSubject: Hi\r\n\r\nBody"));
        host.renameMailbox(alice, aliceNs + ".inbox", "Archive");
        assertThat(inbox.getMessageCount()).isZero();
        assertThat(host.getFolder(alice, "Archive").getMessageCount()).isEqualTo(1);
        assertThat(host.getFolder(alice, "INBOX.Sub")).isSameAs(sub);
    }

    @Test
    public void hierarchyDelimiterEdgeCases() throws Exception {
        String aliceNs = ImapConstants.USER_NAMESPACE + "." + alice.getQualifiedMailboxName();

        // RFC 3501 §6.3.3: CREATE ignores a single trailing hierarchy delimiter
        MailFolder single = host.createMailbox(alice, "Trail.");
        assertThat(single.getFullName()).isEqualTo(aliceNs + ".Trail");
        assertThat(single.isSelectable()).isTrue();

        MailFolder nested = host.createMailbox(alice, "Parent.Child.");
        assertThat(nested.getFullName()).isEqualTo(aliceNs + ".Parent.Child");
        assertThat(nested.isSelectable()).isTrue();

        MailFolder qualified = host.createMailbox(alice, aliceNs + ".Qualified.");
        assertThat(qualified.getFullName()).isEqualTo(aliceNs + ".Qualified");
        assertThat(qualified.isSelectable()).isTrue();

        // Double trailing, leading, or consecutive delimiters are rejected even in CREATE
        for (String invalidCreate : new String[]{
            "INBOX.", "inbox.", "Double..", ".Leading", "A..B",
            aliceNs + "..Bad", "#mail.." + alice.getQualifiedMailboxName() + ".Bad",
            aliceNs + ".Bad.."
        }) {
            assertThatThrownBy(() -> host.createMailbox(alice, invalidCreate))
                .as("createMailbox(%s)", invalidCreate)
                .isInstanceOf(FolderException.class);
        }

        // Non-CREATE operations reject trailing, leading, and consecutive delimiters
        host.subscribe(alice, "Trail");
        for (String invalidName : new String[]{
            "Trail.", "Trail..", ".Trail", "Parent..Child", "INBOX.", ".INBOX", "INBOX..",
            aliceNs + ".Trail.", aliceNs + "..Trail"
        }) {
            assertThat(host.getFolder(alice, invalidName)).as("getFolder(%s)", invalidName).isNull();
            assertThatThrownBy(() -> host.deleteMailbox(alice, invalidName))
                .as("deleteMailbox(%s)", invalidName)
                .isInstanceOf(FolderException.class);
            assertThatThrownBy(() -> host.subscribe(alice, invalidName))
                .as("subscribe(%s)", invalidName)
                .isInstanceOf(FolderException.class);
            assertThatThrownBy(() -> host.unsubscribe(alice, invalidName))
                .as("unsubscribe(%s)", invalidName)
                .isInstanceOf(FolderException.class);
            assertThatThrownBy(() -> host.renameMailbox(alice, invalidName, "Target"))
                .as("renameMailbox(%s -> Target)", invalidName)
                .isInstanceOf(FolderException.class);
            assertThatThrownBy(() -> host.renameMailbox(alice, "Trail", invalidName))
                .as("renameMailbox(Trail -> %s)", invalidName)
                .isInstanceOf(FolderException.class);
            assertThat(host.listMailboxes(alice, invalidName)).as("listMailboxes(%s)", invalidName).isEmpty();
            assertThat(host.listSubscribedMailboxes(alice, invalidName))
                .as("listSubscribedMailboxes(%s)", invalidName).isEmpty();
        }

        assertThat(host.listMailboxes(alice, ".*")).isEmpty();
        assertThat(host.listSubscribedMailboxes(alice, ".*")).isEmpty();
        assertThat(host.listSubscribedMailboxes(alice, "*")).containsExactly(single);
    }

    @Test
    public void deletePrivateMailAccountIsIdempotent() {
        host.deletePrivateMailAccount(alice);
        assertThat(host.getInbox(alice)).isNull();

        // Calling a second time must not fail with NullPointerException
        host.deletePrivateMailAccount(alice);
        assertThat(host.getInbox(alice)).isNull();
        assertThat(host.getInbox(bob)).isNotNull();
    }

    @Test
    public void renameNestedHierarchyCrossBranchPromotionCollisionAndQualifiedTarget() throws Exception {
        String aliceNs = ImapConstants.USER_NAMESPACE + "." + alice.getQualifiedMailboxName();
        host.createMailbox(alice, "a.b.c");
        host.createMailbox(alice, "other");

        // 1. Multi-level same-parent rename outside INBOX (a.b.c -> a.b.d)
        host.renameMailbox(alice, "a.b.c", "a.b.d");
        assertThat(host.getFolder(alice, "a.b.c")).isNull();
        assertThat(host.getFolder(alice, "a.b.d")).isNotNull();

        // 2. Cross-branch move preserving descendants (a.b -> other.moved)
        host.renameMailbox(alice, "a.b", "other.moved");
        assertThat(host.getFolder(alice, "a.b")).isNull();
        assertThat(host.getFolder(alice, "other.moved")).isNotNull();
        assertThat(host.getFolder(alice, "other.moved.d")).isNotNull();

        // 3. Promotion from nested hierarchy to top-level (other.moved -> TopLevel)
        host.renameMailbox(alice, "other.moved", "TopLevel");
        assertThat(host.getFolder(alice, "other.moved")).isNull();
        assertThat(host.getFolder(alice, "TopLevel")).isNotNull();
        assertThat(host.getFolder(alice, "TopLevel.d")).isNotNull();
        assertThat(host.getFolder(alice, "TopLevel").getFullName()).isEqualTo(aliceNs + ".TopLevel");

        // 4. Same-basename parent collision: x.foo.bar -> foo.baz moves to top-level foo, not x.foo
        host.createMailbox(alice, "x.foo.bar");
        host.createMailbox(alice, "foo");
        host.renameMailbox(alice, "x.foo.bar", "foo.baz");
        assertThat(host.getFolder(alice, "x.foo.bar")).isNull();
        assertThat(host.getFolder(alice, "x.foo.baz")).isNull();
        assertThat(host.getFolder(alice, "foo.baz")).isNotNull();

        // 5. Qualified target within user's own namespace
        host.renameMailbox(alice, "TopLevel", aliceNs + ".QualifiedTarget");
        assertThat(host.getFolder(alice, "TopLevel")).isNull();
        assertThat(host.getFolder(alice, "QualifiedTarget.d")).isNotNull();

        // 6. Moving under lowercase inbox resolves under canonical INBOX
        host.renameMailbox(alice, "QualifiedTarget", "inbox.MovedUnderInbox");
        MailFolder movedUnderInbox = host.getFolder(alice, "INBOX.MovedUnderInbox");
        assertThat(movedUnderInbox).isNotNull();
        assertThat(movedUnderInbox.getFullName()).isEqualTo(aliceNs + ".INBOX.MovedUnderInbox");
        assertThat(host.getFolder(alice, "INBOX.MovedUnderInbox.d")).isNotNull();

        // 7. Nested self-descendant and missing-parent renames fail without mutating hierarchy
        assertThatThrownBy(() -> host.renameMailbox(alice, "foo", "foo.baz.loop"))
            .isInstanceOf(FolderException.class);
        assertThatThrownBy(() -> host.renameMailbox(alice, "foo", "missing.child"))
            .isInstanceOf(FolderException.class);
        assertThat(host.getFolder(alice, "foo")).isNotNull();
        assertThat(host.getFolder(alice, "foo.baz")).isNotNull();
    }

    @Test
    public void createUpgradesExistingNoSelectFolderAndPreservesUidState() throws Exception {
        host.createMailbox(alice, "Parent.Child");
        MailFolder parent = host.getFolder(alice, "Parent");
        assertThat(parent).isNotNull();
        assertThat(parent.isSelectable()).isFalse();

        // Explicit CREATE upgrades the \Noselect intermediate folder to selectable
        MailFolder upgraded = host.createMailbox(alice, "Parent");
        assertThat(upgraded).isSameAs(parent);
        assertThat(upgraded.isSelectable()).isTrue();

        // Second CREATE on now-selectable folder fails
        assertThatThrownBy(() -> host.createMailbox(alice, "Parent"))
            .isInstanceOf(FolderException.class);

        // Append a message, delete Parent (keeps \Noselect due to Parent.Child), then re-create
        long uid1 = upgraded.appendMessage(
            GreenMailUtil.newMimeMessage("From: a@localhost\r\nSubject: S1\r\n\r\nB1"),
            new Flags(), new java.util.Date());
        assertThat(uid1).isEqualTo(1L);
        long uidNextBeforeDelete = upgraded.getUIDNext();

        host.deleteMailbox(alice, "Parent");
        assertThat(parent.isSelectable()).isFalse();
        assertThat(parent.getMessageCount()).isZero();

        MailFolder recreated = host.createMailbox(alice, "Parent");
        assertThat(recreated).isSameAs(parent);
        assertThat(recreated.isSelectable()).isTrue();
        assertThat(recreated.getUIDNext()).isEqualTo(uidNextBeforeDelete);
        long uid2 = recreated.appendMessage(
            GreenMailUtil.newMimeMessage("From: a@localhost\r\nSubject: S2\r\n\r\nB2"),
            new Flags(), new java.util.Date());
        assertThat(uid2).isGreaterThan(uid1);
    }

    @Test
    public void deleteSelectableParentWithChildrenSignalsDeletionToListeners() throws Exception {
        MailFolder parent = host.createMailbox(alice, "Parent");
        host.createMailbox(alice, "Parent.Child");
        parent.store(GreenMailUtil.newMimeMessage("From: a@localhost\r\nSubject: Hi\r\n\r\nBody"));

        AtomicBoolean deletionSignaled = new AtomicBoolean(false);
        parent.addListener(new FolderListener() {
            @Override
            public void expunged(int msn) {
            }

            @Override
            public void added(int msn) {
            }

            @Override
            public void flagsUpdated(int msn, Flags flags, Long uid) {
            }

            @Override
            public void mailboxDeleted() {
                deletionSignaled.set(true);
            }
        });

        host.deleteMailbox(alice, "Parent");

        assertThat(deletionSignaled).isTrue();
        assertThat(parent.isSelectable()).isFalse();
        assertThat(parent.getMessageCount()).isZero();
        assertThat(host.getFolder(alice, "Parent.Child")).isNotNull();
    }

    @Test
    public void concurrentCreateOfCaseVariantsAndSharedIntermediateParent() throws Exception {
        int rounds = 25;

        // 1. Concurrent creation of case-variant sibling names creates only one folder
        String[] variantPrefixes = {"CaseBox", "casebox", "CASEBOX", "Casebox", "cAsEbOx", "CASEbox"};
        for (int round = 0; round < rounds; round++) {
            List<MailFolder> created = Collections.synchronizedList(new ArrayList<>());
            List<Exception> failures = Collections.synchronizedList(new ArrayList<>());
            CyclicBarrier barrier = new CyclicBarrier(variantPrefixes.length);
            Thread[] threads = new Thread[variantPrefixes.length];
            for (int i = 0; i < variantPrefixes.length; i++) {
                final String name = variantPrefixes[i] + round;
                threads[i] = new Thread(() -> {
                    try {
                        barrier.await();
                        created.add(host.createMailbox(alice, name));
                    } catch (Exception e) {
                        failures.add(e);
                    }
                });
                threads[i].start();
            }
            for (Thread t : threads) {
                t.join();
            }
            assertThat(created).hasSize(1);
            assertThat(created.get(0).isSelectable()).isTrue();
            assertThat(failures).hasSize(variantPrefixes.length - 1)
                .allSatisfy(e -> assertThat(e).isInstanceOf(FolderException.class));
        }

        // 2. Concurrent creation of siblings under a not-yet-existing shared parent all succeed
        int siblingCount = 8;
        for (int round = 0; round < rounds; round++) {
            final String parentName = "SharedParent" + round;
            List<MailFolder> siblings = Collections.synchronizedList(new ArrayList<>());
            List<Exception> siblingFailures = Collections.synchronizedList(new ArrayList<>());
            CyclicBarrier siblingBarrier = new CyclicBarrier(siblingCount);
            Thread[] siblingThreads = new Thread[siblingCount];
            for (int i = 0; i < siblingCount; i++) {
                final String name = parentName + ".Child" + i;
                siblingThreads[i] = new Thread(() -> {
                    try {
                        siblingBarrier.await();
                        siblings.add(host.createMailbox(alice, name));
                    } catch (Exception e) {
                        siblingFailures.add(e);
                    }
                });
                siblingThreads[i].start();
            }
            for (Thread t : siblingThreads) {
                t.join();
            }
            assertThat(siblingFailures).isEmpty();
            assertThat(siblings).hasSize(siblingCount);
            assertThat(host.getFolder(alice, parentName).isSelectable()).isFalse();
        }

        // 3. Concurrent creation of a parent (with case variants) racing against child creation:
        // exactly one parent CREATE succeeds (selectable) and child CREATE always succeeds
        String[] upgradePrefixes = {"RaceParent", "raceparent", "RACEPARENT"};
        for (int round = 0; round < rounds; round++) {
            final String childName = "RaceParent" + round + ".Child";
            List<MailFolder> parentCreated = Collections.synchronizedList(new ArrayList<>());
            List<Exception> parentFailures = Collections.synchronizedList(new ArrayList<>());
            List<MailFolder> childCreated = Collections.synchronizedList(new ArrayList<>());
            List<Exception> childFailures = Collections.synchronizedList(new ArrayList<>());
            CyclicBarrier raceBarrier = new CyclicBarrier(upgradePrefixes.length + 1);
            Thread[] raceThreads = new Thread[upgradePrefixes.length + 1];
            for (int i = 0; i < upgradePrefixes.length; i++) {
                final String name = upgradePrefixes[i] + round;
                raceThreads[i] = new Thread(() -> {
                    try {
                        raceBarrier.await();
                        parentCreated.add(host.createMailbox(alice, name));
                    } catch (Exception e) {
                        parentFailures.add(e);
                    }
                });
                raceThreads[i].start();
            }
            raceThreads[upgradePrefixes.length] = new Thread(() -> {
                try {
                    raceBarrier.await();
                    childCreated.add(host.createMailbox(alice, childName));
                } catch (Exception e) {
                    childFailures.add(e);
                }
            });
            raceThreads[upgradePrefixes.length].start();
            for (Thread t : raceThreads) {
                t.join();
            }
            assertThat(parentCreated).hasSize(1);
            assertThat(parentCreated.get(0).isSelectable()).isTrue();
            assertThat(parentFailures).hasSize(upgradePrefixes.length - 1)
                .allSatisfy(e -> assertThat(e).isInstanceOf(FolderException.class));
            assertThat(childFailures).isEmpty();
            assertThat(childCreated).hasSize(1);
            assertThat(host.getFolder(alice, "RaceParent" + round).isSelectable()).isTrue();
            assertThat(host.getFolder(alice, childName)).isNotNull();
        }
    }

    @Test
    public void listMailboxesSupportsWildcardsAnywhereAndCaseInsensitiveMatching() throws Exception {
        String alicePrefix = ImapConstants.USER_NAMESPACE + "." + alice.getQualifiedMailboxName() + ".";
        host.createMailbox(alice, "Foo.Bar");
        host.createMailbox(alice, "Foo.Bar.Baz");
        host.createMailbox(alice, "FooBar");
        host.createMailbox(alice, "Alpha.Bar");

        assertThat(host.listMailboxes(alice, "*.Bar"))
            .extracting(MailFolder::getFullName)
            .containsExactlyInAnyOrder(alicePrefix + "Foo.Bar", alicePrefix + "Alpha.Bar");
        assertThat(host.listMailboxes(alice, "%.Bar"))
            .extracting(MailFolder::getFullName)
            .containsExactlyInAnyOrder(alicePrefix + "Foo.Bar", alicePrefix + "Alpha.Bar");
        assertThat(host.listMailboxes(alice, "%.%.Baz"))
            .extracting(MailFolder::getFullName)
            .containsExactly(alicePrefix + "Foo.Bar.Baz");
        assertThat(host.listMailboxes(alice, "%.Baz")).isEmpty();
        assertThat(host.listMailboxes(alice, "*.Baz"))
            .extracting(MailFolder::getFullName)
            .containsExactly(alicePrefix + "Foo.Bar.Baz");

        // Case-insensitive mid-pattern '*' vs '%'
        assertThat(host.listMailboxes(alice, "f*r"))
            .extracting(MailFolder::getFullName)
            .containsExactlyInAnyOrder(alicePrefix + "Foo.Bar", alicePrefix + "FooBar");
        assertThat(host.listMailboxes(alice, "f%r"))
            .extracting(MailFolder::getFullName)
            .containsExactly(alicePrefix + "FooBar");

        // Case-insensitive INBOX wildcard variants
        for (String inboxPattern : new String[]{"inb*", "INB*X", "i%x", "inbox", "*box"}) {
            assertThat(host.listMailboxes(alice, inboxPattern))
                .as("listMailboxes(%s)", inboxPattern)
                .extracting(MailFolder::getFullName)
                .containsExactly(alicePrefix + "INBOX");
        }

        // Consecutive wildcards and qualified wildcard pattern
        assertThat(host.listMailboxes(alice, "**"))
            .extracting(MailFolder::getFullName)
            .containsExactlyInAnyOrder(
                alicePrefix + "INBOX",
                alicePrefix + "Foo",
                alicePrefix + "Foo.Bar",
                alicePrefix + "Foo.Bar.Baz",
                alicePrefix + "FooBar",
                alicePrefix + "Alpha",
                alicePrefix + "Alpha.Bar");
        assertThat(host.listMailboxes(alice, "%%"))
            .extracting(MailFolder::getFullName)
            .containsExactlyInAnyOrder(
                alicePrefix + "INBOX",
                alicePrefix + "Foo",
                alicePrefix + "FooBar",
                alicePrefix + "Alpha");
        assertThat(host.listMailboxes(alice, alicePrefix + "*.Bar"))
            .extracting(MailFolder::getFullName)
            .containsExactlyInAnyOrder(alicePrefix + "Foo.Bar", alicePrefix + "Alpha.Bar");

        // Store-level listMailboxes("*") still spans all users for getAllMessages()
        host.getInbox(alice).store(GreenMailUtil.newMimeMessage("From: a@localhost\r\nSubject: A\r\n\r\n1"));
        host.getInbox(bob).store(GreenMailUtil.newMimeMessage("From: b@localhost\r\nSubject: B\r\n\r\n2"));
        assertThat(host.getAllMessages()).hasSize(2);

        // Unknown namespace or empty segments on store.listMailboxes return empty safely
        assertThat(host.getStore().listMailboxes("#other.*")).isEmpty();
        assertThat(host.getStore().listMailboxes("#other.foo")).isEmpty();
        assertThat(host.getStore().listMailboxes(alicePrefix + ".INBOX")).isEmpty();
    }

    @Test
    public void subscriptionsPersistAcrossRenameAndSupportWildcardsAndCaseInsensitiveUserKey() throws Exception {
        String alicePrefix = ImapConstants.USER_NAMESPACE + "." + alice.getQualifiedMailboxName() + ".";
        host.createMailbox(alice, "Foo.Bar");
        host.createMailbox(alice, "Archive");

        // Subscribing via uppercase login alias shares the same subscription set
        GreenMailUser aliceUpper = new UserImpl("alice@localhost", " ALICE ", "pwd", host);
        host.subscribe(aliceUpper, "Foo.Bar");
        host.subscribe(alice, "Archive");

        assertThat(host.listSubscribedMailboxes(alice, "*.Bar"))
            .extracting(MailFolder::getFullName)
            .containsExactly(alicePrefix + "Foo.Bar");
        assertThat(host.listSubscribedMailboxes(alice, "a*e"))
            .extracting(MailFolder::getFullName)
            .containsExactly(alicePrefix + "Archive");

        // RFC 3501 §§6.3.5, 6.3.9: RENAME must not unilaterally remove subscriptions
        host.renameMailbox(alice, "Archive", "Archive2");
        Collection<MailFolder> afterRename = host.listSubscribedMailboxes(alice, "Archive*");
        assertThat(afterRename).hasSize(1);
        MailFolder oldArchiveSub = afterRename.iterator().next();
        assertThat(oldArchiveSub.getFullName()).isEqualTo(alicePrefix + "Archive");
        assertThat(oldArchiveSub.isSelectable()).isFalse();

        // Unsubscribing the old renamed name succeeds
        host.unsubscribe(alice, "Archive");
        assertThat(host.listSubscribedMailboxes(alice, "Archive*")).isEmpty();

        // Deleting Foo.Bar retains subscription as \Noselect and '%' yields \Noselect Foo
        host.deleteMailbox(alice, "Foo.Bar");
        Collection<MailFolder> starMatch = host.listSubscribedMailboxes(alice, "*.Bar");
        assertThat(starMatch).hasSize(1);
        assertThat(starMatch.iterator().next().isSelectable()).isFalse();

        Collection<MailFolder> percentMatch = host.listSubscribedMailboxes(alice, "%");
        assertThat(percentMatch).hasSize(1);
        MailFolder parentPlaceholder = percentMatch.iterator().next();
        assertThat(parentPlaceholder.getFullName()).isEqualTo(alicePrefix + "Foo");
        assertThat(parentPlaceholder.isSelectable()).isFalse();
    }

    @Test
    public void subscriptionsAreKeyedByAccountNamespaceNotLogin() throws Exception {
        String alicePrefix = ImapConstants.USER_NAMESPACE + "." + alice.getQualifiedMailboxName() + ".";
        String bobPrefix = ImapConstants.USER_NAMESPACE + "." + bob.getQualifiedMailboxName() + ".";
        host.createMailbox(alice, "SharedAliasBox");
        host.createMailbox(bob, "BobBox");

        // Same account (identical normalized email / qualifiedMailboxName) with different login alias shares subscriptions
        GreenMailUser aliceEmailOnly = new UserImpl(" ALICE@LOCALHOST ", null, "pwd", host);
        host.subscribe(alice, "SharedAliasBox");
        assertThat(host.listSubscribedMailboxes(aliceEmailOnly, "*"))
            .extracting(MailFolder::getFullName)
            .containsExactly(alicePrefix + "SharedAliasBox");
        host.unsubscribe(aliceEmailOnly, "SharedAliasBox");
        assertThat(host.listSubscribedMailboxes(alice, "*")).isEmpty();

        // Distinct accounts whose GreenMailUser instances share the same or blank login stay isolated
        GreenMailUser aliceSharedLogin = new UserImpl("alice@localhost", "   ", "pwd", host);
        GreenMailUser bobSharedLogin = new UserImpl("bob@localhost", "   ", "pwd", host);
        host.subscribe(aliceSharedLogin, "SharedAliasBox");
        host.subscribe(bobSharedLogin, "BobBox");

        // Deleting Bob's account must NOT clear Alice's subscriptions
        host.deletePrivateMailAccount(bobSharedLogin);
        assertThat(host.listSubscribedMailboxes(alice, "*"))
            .extracting(MailFolder::getFullName)
            .containsExactly(alicePrefix + "SharedAliasBox");
        assertThat(host.listSubscribedMailboxes(bob, "*")).isEmpty();

        // Deleting Alice's account via email-only alias DOES clear Alice's subscriptions
        host.deletePrivateMailAccount(aliceEmailOnly);
        assertThat(host.listSubscribedMailboxes(alice, "*")).isEmpty();
        assertThat(bobPrefix).isNotEqualTo(alicePrefix);
    }
}
