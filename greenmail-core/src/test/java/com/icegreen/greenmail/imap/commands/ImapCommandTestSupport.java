package com.icegreen.greenmail.imap.commands;

import com.icegreen.greenmail.imap.ImapHostManagerImpl;
import com.icegreen.greenmail.imap.ImapRequestLineReader;
import com.icegreen.greenmail.imap.ImapResponse;
import com.icegreen.greenmail.imap.ImapSession;
import com.icegreen.greenmail.imap.ImapSessionState;
import com.icegreen.greenmail.store.InMemoryStore;
import com.icegreen.greenmail.user.GreenMailUser;
import com.icegreen.greenmail.user.UserManager;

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
 * Shared unit-test helpers for direct IMAP command execution, parser readers,
 * state-matrix assertions, and test doubles.
 */
public final class ImapCommandTestSupport {
    public static final String CRLF = "\r\n";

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
}
