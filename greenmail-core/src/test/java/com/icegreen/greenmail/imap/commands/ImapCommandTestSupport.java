package com.icegreen.greenmail.imap.commands;

import com.icegreen.greenmail.imap.ImapHostManagerImpl;
import com.icegreen.greenmail.imap.ImapRequestLineReader;
import com.icegreen.greenmail.imap.ImapResponse;
import com.icegreen.greenmail.imap.ImapServer;
import com.icegreen.greenmail.imap.ImapSession;
import com.icegreen.greenmail.imap.ImapSessionState;
import com.icegreen.greenmail.store.InMemoryStore;
import com.icegreen.greenmail.user.GreenMailUser;
import com.icegreen.greenmail.user.UserManager;
import com.icegreen.greenmail.util.GreenMailUtil;
import com.icegreen.greenmail.util.ServerSetup;
import jakarta.mail.MessagingException;
import org.eclipse.angus.mail.iap.Response;
import org.eclipse.angus.mail.imap.IMAPFolder;
import org.eclipse.angus.mail.imap.IMAPStore;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Shared unit-test and Angus Mail protocol helpers for IMAP command tests.
 */
public final class ImapCommandTestSupport {
    public static final String CRLF = "\r\n";

    @FunctionalInterface
    public interface FolderAction {
        void execute(IMAPFolder folder) throws Exception;
    }

    @FunctionalInterface
    public interface StoreFolderAction {
        void execute(IMAPStore store, IMAPFolder folder) throws Exception;
    }

    private static final List<ImapSessionState> ALL_STATES = Arrays.asList(
        ImapSessionState.NON_AUTHENTICATED,
        ImapSessionState.AUTHENTICATED,
        ImapSessionState.SELECTED,
        ImapSessionState.LOGOUT
    );

    private ImapCommandTestSupport() {
    }

    public static ImapRequestLineReader readerOf(String line) {
        return readerOf(line, null);
    }

    public static ImapRequestLineReader readerOf(String line, OutputStream out) {
        return new ImapRequestLineReader(
            new ByteArrayInputStream(line.getBytes(StandardCharsets.ISO_8859_1)), out);
    }

    public static String executeCommand(ImapCommand cmd, String tag, String args, ImapSession session) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        executeCommand(cmd, tag, args, session, out);
        return out.toString(StandardCharsets.ISO_8859_1);
    }

    public static void executeCommand(ImapCommand cmd, String tag, String args,
                                      ImapSession session, OutputStream out) {
        String line = args.endsWith("\n") ? args : args + CRLF;
        ImapRequestLineReader request = readerOf(line, out);
        ImapResponse response = new ImapResponse(out);
        response.setTag(tag);
        cmd.process(request, response, session);
    }

    public static void assertValidStates(ImapCommand cmd, ImapSessionState... expectedValid) {
        assertThat(cmd).isNotNull();
        Set<ImapSessionState> expected = new HashSet<>();
        Collections.addAll(expected, expectedValid);
        for (ImapSessionState state : ALL_STATES) {
            assertThat(cmd.validForState(state))
                .as("%s.validForState(%s)", cmd.getName(), state)
                .isEqualTo(expected.contains(state));
        }
    }

    /**
     * Returns a {@link UserManager} whose {@link UserManager#test(String, String)} succeeds
     * while {@link UserManager#getUser(String)} returns {@code null}, simulating concurrent user deletion.
     */
    public static UserManager vanishingUserManager() {
        return new UserManager(new ImapHostManagerImpl(new InMemoryStore())) {
            @Override
            public boolean test(String userId, String password) {
                return true;
            }

            @Override
            public GreenMailUser getUser(String login) {
                return null;
            }
        };
    }

    /**
     * Delivers a single synthetic text message directly to {@code user} without SMTP.
     */
    public static void deliverTextMessage(GreenMailUser user, String subject, String body, ServerSetup setup) {
        user.deliver(GreenMailUtil.createTextEmail(user.getEmail(), "sender@localhost", subject, body, setup));
    }

    /**
     * Delivers {@code count} synthetic text messages directly to {@code user} (subjects
     * {@code "Test search 0"} .. {@code "Test search <count-1>"}, bodies
     * {@code "Test message content0"} .. {@code "Test message content<count-1>"}) without SMTP.
     */
    public static void deliverTextMessages(GreenMailUser user, int count, ServerSetup setup) {
        deliverTextMessages(user, "bar@localhost", count, "Test search ", "Test message content", 0, setup);
    }

    /**
     * Delivers {@code count} synthetic text messages directly to {@code user} with custom subject/body
     * prefixes starting at {@code startIndex} without SMTP.
     */
    public static void deliverTextMessages(GreenMailUser user, int count,
                                           String subjectPrefix, String bodyPrefix,
                                           int startIndex, ServerSetup setup) {
        deliverTextMessages(user, "sender@localhost", count, subjectPrefix, bodyPrefix, startIndex, setup);
    }

    private static void deliverTextMessages(GreenMailUser user, String from, int count,
                                            String subjectPrefix, String bodyPrefix,
                                            int startIndex, ServerSetup setup) {
        for (int i = 0; i < count; i++) {
            int index = startIndex + i;
            user.deliver(GreenMailUtil.createTextEmail(
                user.getEmail(), from,
                subjectPrefix + index, bodyPrefix + index, setup));
        }
    }

    /**
     * Connects to {@code imapServer}, opens {@code INBOX} in {@code mode}, runs {@code action},
     * and closes both folder and store safely.
     */
    public static void withOpenInbox(ImapServer imapServer, String user, String password,
                                     int mode, FolderAction action) throws Exception {
        withOpenFolder(imapServer, user, password, "INBOX", mode, (store, folder) -> action.execute(folder));
    }

    /**
     * Connects to {@code imapServer}, opens {@code folderName} in {@code mode}, runs {@code action},
     * and closes both folder and store safely.
     */
    public static void withOpenFolder(ImapServer imapServer, String user, String password,
                                      String folderName, int mode, StoreFolderAction action) throws Exception {
        try (IMAPStore store = imapServer.createStore()) {
            store.connect(user, password);
            IMAPFolder folder = (IMAPFolder) store.getFolder(folderName);
            folder.open(mode);
            try {
                action.execute(store, folder);
            } finally {
                if (folder.isOpen()) {
                    folder.close(false);
                }
            }
        }
    }

    /**
     * Executes a raw IMAP command string on an open Angus Mail {@link IMAPFolder}.
     */
    public static Response[] doCommand(IMAPFolder folder, String command) throws MessagingException {
        return (Response[]) folder.doCommand(protocol -> protocol.command(command, null));
    }

    /**
     * Executes a raw IMAP command string on an open Angus Mail {@link IMAPFolder} and asserts
     * that the tagged completion response is {@code OK}.
     */
    public static Response[] doOkCommand(IMAPFolder folder, String command) throws MessagingException {
        Response[] ret = doCommand(folder, command);
        assertThat(ret[ret.length - 1].isOK()).as(command).isTrue();
        return ret;
    }
}
