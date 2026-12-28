package com.icegreen.greenmail.user;

import com.icegreen.greenmail.imap.ImapConstants;
import com.icegreen.greenmail.imap.ImapHostManager;
import com.icegreen.greenmail.imap.ImapHostManagerImpl;
import com.icegreen.greenmail.mail.MailAddress;
import com.icegreen.greenmail.mail.MovingMessage;
import com.icegreen.greenmail.store.FolderException;
import com.icegreen.greenmail.store.InMemoryStore;
import com.icegreen.greenmail.store.MailFolder;
import com.icegreen.greenmail.test.ConcurrencyTestSupport;
import com.icegreen.greenmail.util.GreenMailUtil;
import com.icegreen.greenmail.util.ServerSetup;
import com.icegreen.greenmail.util.ServerSetupTest;
import jakarta.mail.internet.MimeMessage;
import org.junit.Before;
import org.junit.Test;

import static org.assertj.core.api.Assertions.assertThat;


public class UserManagerTest {
    private static final int CONCURRENCY_THREADS = 5;
    private static final int ACCOUNTS_PER_THREAD = 20;

    private ImapHostManager imapHostManager;
    private UserManager userManager;

    @Before
    public void setUp() {
        imapHostManager = new ImapHostManagerImpl(new InMemoryStore());
        userManager = new UserManager(imapHostManager);
    }

    @Test
    public void testListUsers() throws UserException {
        assertThat(userManager.listUser()).isEmpty();

        GreenMailUser u1 = userManager.createUser("foo@bar.com", "foo", "pwd");

        assertThat(userManager.listUser()).hasSize(1);
        assertThat(userManager.listUser()).contains(u1);

        GreenMailUser u2 = userManager.createUser("foo2@bar.com", "foo2", "pwd");
        assertThat(userManager.listUser()).hasSize(2);
        assertThat(userManager.listUser()).contains(u1);
        assertThat(userManager.listUser()).contains(u2);
    }

    @Test
    public void testFindByEmailAndLogin() throws UserException {
        GreenMailUser u1 = userManager.createUser("foo@bar.com", "foo", "pwd");

        assertThat(userManager.getUserByEmail(u1.getEmail())).isEqualTo(u1);
        assertThat(userManager.getUser(u1.getLogin())).isEqualTo(u1);

        GreenMailUser u2 = userManager.createUser("foo2@bar.com", "foo2", "pwd");
        assertThat(userManager.getUserByEmail(u1.getEmail())).isEqualTo(u1);
        assertThat(userManager.getUserByEmail(u2.getEmail())).isEqualTo(u2);
        assertThat(userManager.getUser(u1.getLogin())).isEqualTo(u1);
        assertThat(userManager.getUser(u2.getLogin())).isEqualTo(u2);

        assertThat(userManager.findUsers(u -> u.getEmail().equalsIgnoreCase(u1.getEmail())))
            .hasSize(1).contains(u1);
        assertThat(userManager.findUsers(u -> u.getEmail().equalsIgnoreCase(u2.getEmail())))
            .hasSize(1).contains(u2);
        assertThat(userManager.findUsers(
            u -> u.getEmail().equalsIgnoreCase(u1.getEmail()) || u.getEmail().equalsIgnoreCase(u2.getEmail()))
        )
            .hasSize(2)
            .contains(u1)
            .contains(u2);
    }

    @Test
    public void testCreateAndDeleteUser() throws UserException {
        assertThat(userManager.listUser()).isEmpty();

        GreenMailUser user = userManager.createUser("foo@bar.com", "foo", "pwd");
        assertThat(userManager.listUser()).hasSize(1);

        userManager.deleteUser(user);
        assertThat(userManager.listUser()).isEmpty();
    }

    @Test
    public void testDeleteUserShouldDeleteMail() throws Exception {
        GreenMailUser user = userManager.createUser("foo@bar.com", "foo", "pwd");
        assertThat(userManager.listUser()).hasSize(1);

        MailFolder otherFolder = imapHostManager.createMailbox(user, "otherFolder");
        MailFolder inbox = imapHostManager.getFolder(user, ImapConstants.INBOX_NAME);

        ServerSetup ss = ServerSetupTest.IMAP;
        MimeMessage m1 = GreenMailUtil.createTextEmail("there@localhost", "here@localhost", "sub1", "msg1", ss);
        MimeMessage m2 = GreenMailUtil.createTextEmail("there@localhost", "here@localhost", "sub1", "msg1", ss);

        inbox.store(m1);
        otherFolder.store(m2);

        userManager.deleteUser(user);
        assertThat(imapHostManager.getAllMessages()).isEmpty();
        assertThat(imapHostManager.getFolder(user, ImapConstants.INBOX_NAME)).isNull();
        assertThat(imapHostManager.getInbox(user)).isNull();
    }

    @Test
    public void testDeleteUserWithNestedMailboxes() throws Exception {
        GreenMailUser user = userManager.createUser("foo@bar.com", "foo", "pwd");
        imapHostManager.createMailbox(user, "parent");
        imapHostManager.createMailbox(user, "parent.child");
        imapHostManager.createMailbox(user, "parent.child.grandchild");
        MailFolder leaf = imapHostManager.getFolder(user, "parent.child.grandchild");
        ServerSetup ss = ServerSetupTest.IMAP;
        MimeMessage m = GreenMailUtil.createTextEmail(
            "there@localhost", "here@localhost", "sub", "msg", ss);
        leaf.store(m);

        userManager.deleteUser(user);

        assertThat(userManager.listUser()).isEmpty();
        assertThat(imapHostManager.getFolder(user, ImapConstants.INBOX_NAME)).isNull();
        assertThat(imapHostManager.getFolder(user, "parent")).isNull();
        assertThat(imapHostManager.getFolder(user, "parent.child")).isNull();
        assertThat(imapHostManager.getFolder(user, "parent.child.grandchild")).isNull();
        assertThat(imapHostManager.getAllMessages()).isEmpty();
    }

    @Test
    public void testNoAuthRequired() {
        userManager.setAuthRequired(false);

        assertThat(userManager.test("foo@localhost", null)).isTrue();
        assertThat(userManager.listUser()).hasSize(1);
    }

    @Test
    public void testNoAuthRequiredWithExistingUser() throws UserException {
        userManager.setAuthRequired(false);

        userManager.createUser("foo@example.com", "foo", null);
        assertThat(userManager.listUser()).isNotEmpty();
        assertThat(userManager.test("foo", null)).isTrue();
    }

    @Test
    public void testAuthRequired() {
        userManager.setAuthRequired(true);

        assertThat(userManager.test("foo@localhost", null)).isFalse();
        assertThat(userManager.listUser()).isEmpty();
    }

    @Test
    public void testAuthRequiredWithExistingUser() throws UserException {
        userManager.setAuthRequired(true);
        userManager.createUser("foo@example.com", "foo", "bar");

        assertThat(userManager.listUser()).isNotEmpty();
        assertThat(userManager.test("foo", "bar")).isTrue();
    }

    @Test
    public void autoCreateOfSameUserIsAtomic() throws Exception {
        final int threads = 8;
        for (int round = 0; round < 20; round++) {
            ImapHostManager host = new ImapHostManagerImpl(new InMemoryStore());
            UserManager users = new UserManager(host);
            users.setAuthRequired(false);

            ConcurrencyTestSupport.runConcurrently(threads,
                () -> users.test("foo@localhost", "foo@localhost"));

            assertThat(users.listUser()).hasSize(1);
            assertThat(host.getInbox(users.getUserByEmail("foo@localhost"))).isNotNull();
        }
    }

    @Test
    public void deliveryToSameNewRecipientIsAtomic() throws Exception {
        final int threads = 8;
        for (int round = 0; round < 20; round++) {
            ImapHostManager host = new ImapHostManagerImpl(new InMemoryStore());
            UserManager users = new UserManager(host);
            MessageDeliveryHandler handler = users.getMessageDeliveryHandler();

            ConcurrencyTestSupport.runConcurrently(threads,
                () -> handler.handle(new MovingMessage(), new MailAddress("foo@localhost")));

            assertThat(users.listUser()).hasSize(1);
        }
    }

    @Test
    public void testMultithreadedUserCreationAndDeletionWithSync() throws Exception {
        runMultithreadedUserCreationAndDeletion(true);
    }

    @Test
    public void testMultithreadedUserCreationAndDeletion() throws Exception {
        runMultithreadedUserCreationAndDeletion(false);
    }

    private void runMultithreadedUserCreationAndDeletion(boolean creationSynchronized) throws Exception {
        Object creationLock = new Object();
        ConcurrencyTestSupport.runConcurrently(CONCURRENCY_THREADS, () -> {
            for (int counter = 0; counter < ACCOUNTS_PER_THREAD; counter++) {
                String email = "email_" + Thread.currentThread().getName() + "_" + counter;
                if (creationSynchronized) {
                    synchronized (creationLock) {
                        userManager.createUser(email, email, email);
                    }
                } else {
                    userManager.createUser(email, email, email);
                }
                deleteMailbox(email);
            }
        });
    }

    private void deleteMailbox(String email) throws FolderException {
        GreenMailUser user = userManager.getUserByEmail(email);
        MailFolder inbox = imapHostManager.getInbox(user);
        inbox.deleteAllMessages();
        userManager.deleteUser(user);
    }
}
