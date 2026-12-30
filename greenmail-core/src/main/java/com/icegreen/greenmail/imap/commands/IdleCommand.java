package com.icegreen.greenmail.imap.commands;

import com.icegreen.greenmail.imap.*;
import com.icegreen.greenmail.store.FolderException;
import com.icegreen.greenmail.store.FolderListener;
import com.icegreen.greenmail.store.MailFolder;
import jakarta.mail.Flags;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.SocketTimeoutException;

/**
 * Handles processing for the IMAP {@code IDLE} command (RFC 2177 §§3–4; RFC 3501 §§5.2, 5.4, 7.5).
 * Valid in {@link ImapSessionState#AUTHENTICATED} and {@link ImapSessionState#SELECTED} states.
 */
class IdleCommand extends AuthenticatedStateCommand {
    public static final String NAME = "IDLE";
    public static final String ARGS = null;
    public static final String CAPABILITY = "IDLE";
    static final int MAX_DONE_LINE_LENGTH = 1024;
    private static final int END_OF_STREAM = -1;

    IdleCommand() {
        super(NAME, ARGS);
    }

    @Override
    protected void doProcess(ImapRequestLineReader request, ImapResponse response, ImapSession session)
            throws ProtocolException, FolderException, AuthorizationException {
        parser.endLine(request);
        request.consume(); // consume '\n' of the IDLE command line so reading starts at the continuation line

        // RFC 2177 §3: Enter active IDLE state by sending the '+' continuation before pushing
        // unsolicited mailbox updates, so clients receive '+ idling' first and immediately see
        // any queued updates during the active IDLE window.
        response.continuationResponse("idling");
        if (response.checkError()) {
            if (!isQuitting(session)) {
                session.closeConnection();
            }
            return;
        }

        ImapSessionFolder folder = session.getSelected();
        MailFolder underlyingFolder = folder != null ? folder.getUnderlyingFolder() : null;
        IdleNotifier notifier = null;
        try {
            if (underlyingFolder != null) {
                notifier = new IdleNotifier(underlyingFolder, session, response);
                notifier.start();
            }
            ContinuationResult result = readContinuationLine(request, session);
            if (notifier != null) {
                notifier.stopAndJoin();
                notifier = null;
            }
            if (result.eof) {
                if (!isQuitting(session)) {
                    session.closeConnection();
                }
                return;
            }
            if (isQuitting(session)) {
                return;
            }
            if (result.errorMessage != null) {
                response.commandError(result.errorMessage);
                return;
            }
            if (!"DONE".equalsIgnoreCase(result.line)) {
                response.commandError("Expected 'DONE' to terminate IDLE.");
                return;
            }
            session.unsolicitedResponses(response);
            response.commandComplete(this);
        } finally {
            if (notifier != null) {
                notifier.stopAndJoin();
            }
        }
    }

    private ContinuationResult readContinuationLine(ImapRequestLineReader request, ImapSession session) {
        StringBuilder line = new StringBuilder();
        int next = nextCharIgnoringTimeout(request, session);
        if (next == END_OF_STREAM) {
            return ContinuationResult.eof();
        }
        while (next != '\r' && next != '\n') {
            if (line.length() >= MAX_DONE_LINE_LENGTH) {
                // Stop reading immediately and leave remaining bytes unconsumed so
                // ImapRequestHandler.consumeLine(MAX_DRAIN_LINE_LENGTH) drains boundedly or
                // closes the connection with "* BYE Command line too long".
                return ContinuationResult.error("IDLE continuation line exceeds maximum length of "
                        + MAX_DONE_LINE_LENGTH + " characters.");
            }
            line.append((char) next);
            if (!consumeSafe(request)) {
                return ContinuationResult.eof();
            }
            next = nextCharIgnoringTimeout(request, session);
            if (next == END_OF_STREAM) {
                return ContinuationResult.eof();
            }
        }
        if (next == '\r') {
            if (!consumeSafe(request)) {
                return ContinuationResult.eof();
            }
            next = nextCharIgnoringTimeout(request, session);
            if (next == END_OF_STREAM) {
                return ContinuationResult.eof();
            }
        }
        if (next != '\n') {
            // Leave the unexpected character unconsumed so ImapRequestHandler.consumeLine() discards the line.
            return ContinuationResult.error("Expected end-of-line after IDLE continuation, found: "
                    + formatUnexpectedChar(next));
        }
        // Leave '\n' unconsumed for ImapRequestHandler.handleRequest() -> request.consumeLine().
        return ContinuationResult.line(line.toString());
    }

    private static String formatUnexpectedChar(int ch) {
        if (ch >= 0x20 && ch <= 0x7E) {
            return "'" + (char) ch + '\'';
        }
        return String.format("0x%02x", ch & 0xFF);
    }

    private int nextCharIgnoringTimeout(ImapRequestLineReader request, ImapSession session) {
        while (true) {
            if (isQuitting(session) || Thread.currentThread().isInterrupted()) {
                return END_OF_STREAM;
            }
            try {
                return request.nextChar();
            } catch (ProtocolException e) {
                if (e.getCause() instanceof SocketTimeoutException) {
                    continue;
                }
                log.debug("IMAP connection closed while idling: {}", e.getMessage());
                return END_OF_STREAM;
            }
        }
    }

    private boolean consumeSafe(ImapRequestLineReader request) {
        try {
            request.consume();
            return true;
        } catch (ProtocolException e) {
            log.debug("IMAP connection closed while consuming IDLE continuation: {}", e.getMessage());
            return false;
        }
    }

    private static boolean isQuitting(ImapSession session) {
        if (session.getState() == ImapSessionState.LOGOUT) {
            return true;
        }
        ImapHandler handler = session.getHandler();
        return handler != null && handler.isQuitting();
    }

    private static final class ContinuationResult {
        private final boolean eof;
        private final String line;
        private final String errorMessage;

        private ContinuationResult(boolean eof, String line, String errorMessage) {
            this.eof = eof;
            this.line = line;
            this.errorMessage = errorMessage;
        }

        static ContinuationResult eof() {
            return new ContinuationResult(true, null, null);
        }

        static ContinuationResult line(String line) {
            return new ContinuationResult(false, line, null);
        }

        static ContinuationResult error(String errorMessage) {
            return new ContinuationResult(false, null, errorMessage);
        }
    }

    /**
     * Decouples folder notification callbacks from socket I/O so notifying threads (SMTP delivery or
     * other IMAP sessions) never block on an idling client's socket while holding folder locks.
     */
    private static final class IdleNotifier implements FolderListener, Runnable {
        private static final Logger LOG = LoggerFactory.getLogger(IdleNotifier.class);
        private final MailFolder underlyingFolder;
        private final ImapSession session;
        private final ImapResponse response;
        private final Object monitor = new Object();
        private boolean pendingUpdate = false;
        private boolean stopped = false;
        private Thread thread;

        private IdleNotifier(MailFolder underlyingFolder, ImapSession session, ImapResponse response) {
            this.underlyingFolder = underlyingFolder;
            this.session = session;
            this.response = response;
        }

        void start() {
            underlyingFolder.addListener(this);
            // Flush any mailbox updates that arrived before or while entering IDLE.
            notifyUpdate();
            thread = new Thread(this, Thread.currentThread().getName() + "-idle");
            thread.setDaemon(true);
            thread.start();
        }

        void stopAndJoin() {
            try {
                underlyingFolder.removeListener(this);
            } finally {
                synchronized (monitor) {
                    stopped = true;
                    monitor.notifyAll();
                }
                joinThread();
            }
        }

        private void joinThread() {
            if (thread != null) {
                boolean interrupted = false;
                while (thread.isAlive()) {
                    try {
                        thread.join();
                    } catch (InterruptedException e) {
                        interrupted = true;
                    }
                }
                if (interrupted) {
                    Thread.currentThread().interrupt();
                }
            }
        }

        private void notifyUpdate() {
            synchronized (monitor) {
                if (!stopped) {
                    pendingUpdate = true;
                    monitor.notifyAll();
                }
            }
        }

        @Override
        public void run() {
            while (true) {
                synchronized (monitor) {
                    while (!pendingUpdate && !stopped) {
                        try {
                            monitor.wait();
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                            return;
                        }
                    }
                    if (stopped) {
                        return;
                    }
                    pendingUpdate = false;
                }
                if (isQuitting(session) || response.checkError()) {
                    return;
                }
                try {
                    session.unsolicitedResponses(response);
                } catch (FolderException e) {
                    LOG.warn("Error sending IDLE unsolicited responses", e);
                }
            }
        }

        @Override
        public void mailboxDeleted() {
            synchronized (monitor) {
                stopped = true;
                monitor.notifyAll();
            }
        }

        @Override
        public void flagsUpdated(int msn, Flags flags, Long uid) {
            notifyUpdate();
        }

        @Override
        public void expunged(int msn) {
            notifyUpdate();
        }

        @Override
        public void added(int msn) {
            notifyUpdate();
        }
    }
}
