package com.icegreen.greenmail.imap;

import com.icegreen.greenmail.store.InMemoryStore;
import com.icegreen.greenmail.store.MailFolder;
import com.icegreen.greenmail.user.GreenMailUser;
import com.icegreen.greenmail.user.UserManager;
import com.icegreen.greenmail.util.GreenMailUtil;
import com.icegreen.greenmail.util.ServerSetupTest;
import jakarta.mail.Flags;
import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Unit tests for {@link ImapSessionImpl} state/listener lifecycle and {@link ImapSessionFolder}
 * MSN snapshot integrity across expunges, flag updates, and concurrent deselection.
 */
public class ImapSessionFolderTest {

    @Test
    public void adjustMsnForExpungedHandlesReverseOrderAndChainedMultiExpunges() throws Exception {
        ImapHostManager host = new ImapHostManagerImpl(new InMemoryStore());
        UserManager users = new UserManager(host);
        GreenMailUser user = users.createUser("u@localhost", "u", "pwd");
        MailFolder inbox = host.getInbox(user);
        ImapSessionImpl session = new ImapSessionImpl(host, users, null, "127.0.0.1");
        ImapSessionFolder sessionFolder = new ImapSessionFolder(inbox, session, false);

        // Folder [A(1), B(2), C(3), D(4)]: expunge C (MSN 3), then A (MSN 1).
        // Remaining in folder: B at 1, D at 2 -> client-visible MSNs must be B=2, D=4.
        sessionFolder.expunged(3);
        sessionFolder.expunged(1);
        assertThat(sessionFolder.adjustMsnForExpunged(1)).isEqualTo(2);
        assertThat(sessionFolder.adjustMsnForExpunged(2)).isEqualTo(4);
        assertThat(sessionFolder.adjustMsnForExpunged(-1)).isEqualTo(-1);
        assertThat(sessionFolder.adjustMsnForExpunged(0)).isEqualTo(0);

        // Additional chained reverse expunges on [A(1), B(2), C(3), D(4), E(5)]:
        // expunge 4, 3, 2, 1 -> E at folder MSN 1 maps back to client-visible MSN 5.
        ImapSessionFolder sessionFolder2 = new ImapSessionFolder(inbox, session, false);
        sessionFolder2.expunged(4);
        sessionFolder2.expunged(3);
        sessionFolder2.expunged(2);
        sessionFolder2.expunged(1);
        assertThat(sessionFolder2.adjustMsnForExpunged(1)).isEqualTo(5);

        sessionFolder.deselect();
        sessionFolder2.deselect();
    }

    @Test
    public void flagsUpdatedTranslatesPostExpungeMsnAndCoalescesByClientMsn() throws Exception {
        ImapHostManager host = new ImapHostManagerImpl(new InMemoryStore());
        UserManager users = new UserManager(host);
        GreenMailUser user = users.createUser("u@localhost", "u", "pwd");
        MailFolder inbox = host.getInbox(user);
        ImapSessionImpl session = new ImapSessionImpl(host, users, null, "127.0.0.1");
        ImapSessionFolder sessionFolder = new ImapSessionFolder(inbox, session, false);

        // Pre-expunge flag update on D (MSN 4)
        Flags seen = new Flags(Flags.Flag.SEEN);
        sessionFolder.flagsUpdated(4, seen, 4L);

        // Expunge C (MSN 3) then A (MSN 1); D is now at folder MSN 2
        sessionFolder.expunged(3);
        sessionFolder.expunged(1);

        // Post-expunge flag update on D (folder MSN 2) must map to client-visible MSN 4 and coalesce
        Flags seenFlagged = new Flags(Flags.Flag.SEEN);
        seenFlagged.add(Flags.Flag.FLAGGED);
        sessionFolder.flagsUpdated(2, seenFlagged, 4L);

        List<ImapSessionFolder.FlagUpdate> updates = sessionFolder.getFlagUpdates();
        assertThat(updates).hasSize(1);
        assertThat(updates.get(0).getMsn()).isEqualTo(4);
        assertThat(updates.get(0).getUid()).isEqualTo(4L);
        assertThat(updates.get(0).getFlags().contains(Flags.Flag.FLAGGED)).isTrue();

        sessionFolder.deselect();
    }

    @Test
    public void getExpungedRenumbersRemainingFlagUpdatesWithoutThrowing() throws Exception {
        ImapHostManager host = new ImapHostManagerImpl(new InMemoryStore());
        UserManager users = new UserManager(host);
        GreenMailUser user = users.createUser("u@localhost", "u", "pwd");
        MailFolder inbox = host.getInbox(user);
        ImapSessionImpl session = new ImapSessionImpl(host, users, null, "127.0.0.1");
        ImapSessionFolder sessionFolder = new ImapSessionFolder(inbox, session, false);

        // Pre-expunge updates on A(1), B(2), D(4)
        sessionFolder.flagsUpdated(1, new Flags(Flags.Flag.SEEN), 1L);
        sessionFolder.flagsUpdated(2, new Flags(Flags.Flag.FLAGGED), 2L);
        sessionFolder.flagsUpdated(4, new Flags(Flags.Flag.ANSWERED), 4L);

        // Expunge C(3), then A(1)
        sessionFolder.expunged(3);
        sessionFolder.expunged(1);

        int[] expunged = sessionFolder.getExpunged();
        assertThat(expunged).containsExactly(3, 1);

        // A(1) was expunged; B(2) shifted to 1; D(4) shifted to 2
        List<ImapSessionFolder.FlagUpdate> remaining = sessionFolder.getFlagUpdates();
        assertThat(remaining).hasSize(2);
        assertThat(remaining.get(0).getMsn()).isEqualTo(1);
        assertThat(remaining.get(0).getUid()).isEqualTo(2L);
        assertThat(remaining.get(1).getMsn()).isEqualTo(2);
        assertThat(remaining.get(1).getUid()).isEqualTo(4L);

        sessionFolder.deselect();
    }

    @Test
    public void expungedResponsesResetsPendingExistsCountForSubsequentUnsolicitedResponses() throws Exception {
        ImapHostManager host = new ImapHostManagerImpl(new InMemoryStore());
        UserManager users = new UserManager(host);
        GreenMailUser user = users.createUser("u@localhost", "u", "pwd");
        MailFolder inbox = host.getInbox(user);
        inbox.store(GreenMailUtil.createTextEmail("u@localhost", "s@localhost", "m1", "b1", ServerSetupTest.SMTP));
        inbox.store(GreenMailUtil.createTextEmail("u@localhost", "s@localhost", "m2", "b2", ServerSetupTest.SMTP));

        ImapSessionImpl session = new ImapSessionImpl(host, users, null, "127.0.0.1");
        session.setAuthenticated(user);
        session.setSelected(inbox, false);
        // Clear initial \Recent flags
        inbox.getRecentCount(true);

        // Expunge message 1 and add message 3 (actual count = 2, pre-expunge EXISTS = 3)
        long firstUid = inbox.getMessageUids()[0];
        inbox.setFlags(new Flags(Flags.Flag.DELETED), true, firstUid, null, false);
        inbox.expunge();
        inbox.store(GreenMailUtil.createTextEmail("u@localhost", "s@localhost", "m3", "b3", ServerSetupTest.SMTP));

        // Drain expunges first via expungedResponses()
        ByteArrayOutputStream expungeOut = new ByteArrayOutputStream();
        session.expungedResponses(new ImapResponse(expungeOut));
        assertThat(expungeOut.toString(StandardCharsets.US_ASCII)).contains("* 1 EXPUNGE\r\n");

        // Subsequent unsolicitedResponses() must report actual post-expunge EXISTS (2), not stale 3
        ByteArrayOutputStream existsOut = new ByteArrayOutputStream();
        session.unsolicitedResponses(new ImapResponse(existsOut));
        assertThat(existsOut.toString(StandardCharsets.US_ASCII))
            .isEqualTo("* 2 EXISTS\r\n* 1 RECENT\r\n");

        session.deselect();
    }

    @Test
    public void setSelectedDetachesPreviousListenerAndLogoutStateCannotBeResurrected() throws Exception {
        ImapHostManager host = new ImapHostManagerImpl(new InMemoryStore());
        UserManager users = new UserManager(host);
        GreenMailUser user = users.createUser("u@localhost", "u", "pwd");
        MailFolder folder1 = host.createMailbox(user, "box1");
        MailFolder folder2 = host.createMailbox(user, "box2");

        AtomicInteger forceCloseCalls = new AtomicInteger();
        ImapHandler handler = new ImapHandler(users, host, new Socket(), ServerSetupTest.IMAP) {
            @Override
            public void forceConnectionClose(String message) {
                forceCloseCalls.incrementAndGet();
                super.forceConnectionClose(message);
            }
        };

        ImapSessionImpl session = new ImapSessionImpl(host, users, handler, "127.0.0.1");
        // Calling deselect() before authentication must not promote state to AUTHENTICATED
        session.deselect();
        assertThat(session.getState()).isEqualTo(ImapSessionState.NON_AUTHENTICATED);

        session.setAuthenticated(user);
        session.setSelected(folder1, false);
        // Switching directly to folder2 must detach folder1's listener
        session.setSelected(folder2, false);
        folder1.signalDeletion();
        assertThat(forceCloseCalls.get()).isZero();

        // resetState() detaches selected folder and returns to NON_AUTHENTICATED
        session.resetState();
        assertThat(session.getState()).isEqualTo(ImapSessionState.NON_AUTHENTICATED);
        assertThat(session.getUser()).isNull();
        assertThat(session.getSelected()).isNull();
        folder2.signalDeletion();
        assertThat(forceCloseCalls.get()).isZero();

        // Once logged out, state transitions cannot resurrect the session or leak listeners
        session.logout();
        session.setAuthenticated(user);
        session.setSelected(folder2, false);
        session.deselect();
        session.resetState();
        assertThat(session.getState()).isEqualTo(ImapSessionState.LOGOUT);
        assertThat(session.getSelected()).isNull();
        assertThat(session.getUser()).isNull();
        folder2.signalDeletion();
        assertThat(forceCloseCalls.get()).isZero();
    }

    @Test
    public void unsolicitedResponsesHandlesConcurrentDeselectWithoutNpe() throws Exception {
        ImapHostManager host = new ImapHostManagerImpl(new InMemoryStore());
        UserManager users = new UserManager(host);
        GreenMailUser user = users.createUser("u@localhost", "u", "pwd");
        MailFolder inbox = host.getInbox(user);

        ImapSessionImpl session = new ImapSessionImpl(host, users, null, "127.0.0.1");
        session.setAuthenticated(user);
        session.setSelected(inbox, false);
        ImapSessionFolder selected = session.getSelected();

        selected.added(1);
        selected.flagsUpdated(1, new Flags(Flags.Flag.SEEN), 1L);
        selected.expunged(1);
        // Simulate concurrent deselect() clearing the underlying folder reference
        selected.deselect();

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        session.unsolicitedResponses(new ImapResponse(out));
        assertThat(out.toString(StandardCharsets.US_ASCII)).isEmpty();
        assertThat(selected.getVisibleMessageCount()).isZero();

        // Also verify expungedResponses() suppresses stale FETCH/EXPUNGE after concurrent deselect()
        selected.flagsUpdated(1, new Flags(Flags.Flag.FLAGGED), 2L);
        selected.expunged(1);
        ByteArrayOutputStream expungeOut = new ByteArrayOutputStream();
        session.expungedResponses(new ImapResponse(expungeOut));
        assertThat(expungeOut.toString(StandardCharsets.US_ASCII)).isEmpty();
    }
}
