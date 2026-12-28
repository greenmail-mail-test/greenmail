package com.icegreen.greenmail.pop3;

import com.icegreen.greenmail.imap.ImapHostManager;
import com.icegreen.greenmail.imap.ImapHostManagerImpl;
import com.icegreen.greenmail.imap.commands.IdRange;
import com.icegreen.greenmail.store.InMemoryStore;
import com.icegreen.greenmail.store.MailFolder;
import com.icegreen.greenmail.store.StoredMessage;
import com.icegreen.greenmail.user.GreenMailUser;
import com.icegreen.greenmail.user.UserException;
import com.icegreen.greenmail.user.UserImpl;
import com.icegreen.greenmail.user.UserManager;
import com.icegreen.greenmail.util.GreenMailUtil;
import jakarta.mail.Flags;
import org.junit.Test;

import java.lang.reflect.Proxy;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Unit tests for {@link Pop3State} maildrop locking, re-authentication guards, and expunge rollback.
 */
public class Pop3StateTest {

    @Test
    public void reAuthenticationIsRejectedWithoutLeakingExistingLock() throws Exception {
        UserManager userManager = new UserManager(new ImapHostManagerImpl(new InMemoryStore()));
        GreenMailUser user1 = userManager.createUser("user1@localhost", "user1", "pwd1");
        GreenMailUser user2 = userManager.createUser("user2@localhost", "user2", "pwd2");

        Pop3State session1 = new Pop3State(userManager);
        session1.setUser(user1);
        session1.authenticate("pwd1");
        assertThat(session1.isAuthenticated()).isTrue();

        // Attempting to re-authenticate an already authenticated Pop3State must fail
        // without releasing user1's lock or acquiring user2's lock.
        session1.setUser(user2);
        assertThatThrownBy(() -> session1.authenticate("pwd2"))
            .isInstanceOf(UserException.class)
            .hasMessageContaining("Already authenticated");

        // user1 remains locked by session1.
        Pop3State contendingUser1 = new Pop3State(userManager);
        contendingUser1.setUser(user1);
        assertThatThrownBy(() -> contendingUser1.authenticate("pwd1"))
            .isInstanceOf(MaildropLockedException.class);

        // user2 was never locked and can authenticate normally.
        Pop3State session2 = new Pop3State(userManager);
        session2.setUser(user2);
        session2.authenticate("pwd2");
        assertThat(session2.isAuthenticated()).isTrue();
        session2.releaseLock();

        // Releasing session1 frees user1's lock cleanly.
        session1.releaseLock();
        contendingUser1.authenticate("pwd1");
        assertThat(contendingUser1.isAuthenticated()).isTrue();
        contendingUser1.releaseLock();
    }

    @Test
    public void failedSnapshotReadReleasesMaildropLock() throws Exception {
        ImapHostManagerImpl baseHostManager = new ImapHostManagerImpl(new InMemoryStore());
        AtomicBoolean failGetMessages = new AtomicBoolean(true);

        ImapHostManager wrappingHostManager = wrapGetInbox(baseHostManager, realInbox ->
            (MailFolder) Proxy.newProxyInstance(
                MailFolder.class.getClassLoader(),
                new Class<?>[]{MailFolder.class},
                (proxy, method, args) -> {
                    if ("getMessages".equals(method.getName()) && (args == null || args.length == 0)
                        && failGetMessages.getAndSet(false)) {
                        throw new IllegalStateException("simulated snapshot read failure");
                    }
                    return method.invoke(realInbox, args);
                }
            )
        );

        UserManager userManager = new UserManager(wrappingHostManager);
        GreenMailUser user = userManager.createUser("user@localhost", "user", "pwd");

        Pop3State failingSession = new Pop3State(userManager);
        failingSession.setUser(user);
        assertThatThrownBy(() -> failingSession.authenticate("pwd"))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("simulated snapshot read failure");
        assertThat(failingSession.isAuthenticated()).isFalse();

        // Lock must have been released so a subsequent session can authenticate.
        Pop3State nextSession = new Pop3State(userManager);
        nextSession.setUser(user);
        nextSession.authenticate("pwd");
        assertThat(nextSession.isAuthenticated()).isTrue();
        nextSession.releaseLock();
    }

    @Test
    public void expungeDeletedFailureRollsBackNewlySetDeletedFlagsAndPreservesPreexistingFlags() throws Exception {
        ImapHostManagerImpl baseHostManager = new ImapHostManagerImpl(new InMemoryStore());
        ImapHostManager failingExpungeHostManager = wrapGetInbox(baseHostManager, realInbox ->
            (MailFolder) Proxy.newProxyInstance(
                MailFolder.class.getClassLoader(),
                new Class<?>[]{MailFolder.class},
                (proxy, method, args) -> {
                    if ("expunge".equals(method.getName()) && args != null && args.length == 1
                        && args[0] instanceof IdRange[]) {
                        throw new IllegalStateException("simulated expunge failure");
                    }
                    return method.invoke(realInbox, args);
                }
            )
        );

        UserManager userManager = new UserManager(failingExpungeHostManager);
        GreenMailUser user = userManager.createUser("user@localhost", "user", "pwd");
        MailFolder realInbox = baseHostManager.getInbox(user);
        realInbox.store(GreenMailUtil.newMimeMessage("Subject: m1\r\nFrom: f@localhost\r\n\r\nbody1\r\n"));
        realInbox.store(GreenMailUtil.newMimeMessage("Subject: m2\r\nFrom: f@localhost\r\n\r\nbody2\r\n"));

        List<StoredMessage> stored = realInbox.getMessages();
        StoredMessage msg1 = stored.get(0);
        StoredMessage msg2 = stored.get(1);
        // Simulate an IMAP client having already marked msg2 as \Deleted before POP3 QUIT.
        msg2.setFlag(Flags.Flag.DELETED, true);

        Pop3State state = new Pop3State(userManager);
        state.setUser(user);
        state.authenticate("pwd");
        try {
            assertThat(state.markDeleted(msg1)).isTrue();
            assertThat(state.markDeleted(msg2)).isTrue();

            assertThatThrownBy(state::expungeDeleted)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("simulated expunge failure");

            // msg1's \Deleted flag set by POP3 must be rolled back; msg2's pre-existing IMAP flag must be preserved.
            assertThat(msg1.isSet(Flags.Flag.DELETED)).isFalse();
            assertThat(msg2.isSet(Flags.Flag.DELETED)).isTrue();
            // Session deletion marks remain intact because expunge did not succeed.
            assertThat(state.isDeleted(msg1)).isTrue();
            assertThat(state.isDeleted(msg2)).isTrue();
        } finally {
            state.releaseLock();
        }
    }

    @Test
    public void locksAreScopedPerUserManagerAndSharedAcrossSessions() throws Exception {
        UserManager userManagerA = new UserManager(new ImapHostManagerImpl(new InMemoryStore()));
        UserManager userManagerB = new UserManager(new ImapHostManagerImpl(new InMemoryStore()));
        GreenMailUser userA = userManagerA.createUser("user@localhost", "user", "pwd");
        GreenMailUser userB = userManagerB.createUser("user@localhost", "user", "pwd");

        Pop3State sessionA1 = new Pop3State(userManagerA);
        Pop3State sessionA2 = new Pop3State(userManagerA);
        Pop3State sessionB = new Pop3State(userManagerB);

        sessionA1.setUser(userA);
        sessionA1.authenticate("pwd");
        try {
            // Another session on the same UserManager is rejected.
            sessionA2.setUser(userA);
            assertThatThrownBy(() -> sessionA2.authenticate("pwd"))
                .isInstanceOf(MaildropLockedException.class);

            // An independent UserManager with the same username is unaffected.
            sessionB.setUser(userB);
            sessionB.authenticate("pwd");
            assertThat(sessionB.isAuthenticated()).isTrue();
            sessionB.releaseLock();
        } finally {
            sessionA1.releaseLock();
        }

        // After sessionA1 releases its lock, sessionA2 can acquire it.
        sessionA2.authenticate("pwd");
        assertThat(sessionA2.isAuthenticated()).isTrue();
        sessionA2.releaseLock();
    }

    @Test
    public void authenticateSucceedsWithWrongPasswordWhenAuthNotRequired() throws Exception {
        UserManager userManager = new UserManager(new ImapHostManagerImpl(new InMemoryStore()));
        Pop3State state = new Pop3State(userManager);
        userManager.setAuthRequired(false);

        state.setUser(userManager.createUser("email@example.com", "user", "pwd"));
        state.authenticate("pass");
        try {
            assertThat(state.isAuthenticated()).isTrue();
        } finally {
            state.releaseLock();
        }
    }

    @Test
    public void authenticateFailsWithWrongPasswordWhenAuthRequired() {
        UserManager userManager = new UserManager(new ImapHostManagerImpl(new InMemoryStore()));
        Pop3State state = new Pop3State(userManager);
        userManager.setAuthRequired(true);

        UserImpl user = new UserImpl("email@example.com", "user", "pwd", null);
        state.setUser(user);
        assertThatThrownBy(() -> state.authenticate("pass"))
            .isInstanceOf(UserException.class);
    }

    @FunctionalInterface
    private interface FolderWrapper {
        MailFolder wrap(MailFolder realInbox);
    }

    private static ImapHostManager wrapGetInbox(ImapHostManager delegate, FolderWrapper wrapper) {
        Map<MailFolder, MailFolder> wrapped = new IdentityHashMap<>();
        return (ImapHostManager) Proxy.newProxyInstance(
            ImapHostManager.class.getClassLoader(),
            new Class<?>[]{ImapHostManager.class},
            (proxy, method, args) -> {
                Object result = method.invoke(delegate, args);
                if ("getInbox".equals(method.getName()) && result instanceof MailFolder) {
                    return wrapped.computeIfAbsent((MailFolder) result, wrapper::wrap);
                }
                return result;
            }
        );
    }
}
