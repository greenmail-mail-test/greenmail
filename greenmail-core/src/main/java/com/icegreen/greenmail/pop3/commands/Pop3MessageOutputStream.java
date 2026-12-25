/*
 * Copyright (c) 2014 Wael Chatila / Icegreen Technologies. All Rights Reserved.
 * This software is released under the Apache license 2.0
 */
package com.icegreen.greenmail.pop3.commands;

import java.io.IOException;
import java.io.OutputStream;

/**
 * Streaming {@link OutputStream} that normalizes all line endings ({@code \r\n}, bare {@code \n},
 * bare {@code \r}) to {@code \r\n} and byte-stuffs lines starting with {@code '.'} per RFC 1939 §§3, 11.
 * <p>
 * When configured with a non-negative {@code maxBodyLines} limit (for {@code TOP}), stops writing
 * as soon as all headers, the separating blank line, and {@code maxBodyLines} body lines have been
 * emitted by throwing {@link LimitReachedException}, avoiding buffering the remainder of large
 * message bodies.
 */
final class Pop3MessageOutputStream extends OutputStream {
    private static final LimitReachedException LIMIT_REACHED = new LimitReachedException();

    private final OutputStream target;
    private final int maxBodyLines;
    private boolean pendingCr;
    private boolean atLineStart = true;
    private boolean anyByteWritten;
    private boolean inBody;
    private int bodyLinesWritten;
    private boolean limitReached;

    Pop3MessageOutputStream(OutputStream target) {
        this(target, -1);
    }

    Pop3MessageOutputStream(OutputStream target, int maxBodyLines) {
        this.target = target;
        this.maxBodyLines = maxBodyLines;
    }

    @Override
    public void write(int b) throws IOException {
        if (limitReached) {
            throw LIMIT_REACHED;
        }
        int octet = b & 0xFF;
        anyByteWritten = true;
        if (pendingCr) {
            if (octet == '\n') {
                pendingCr = false;
                endLine();
                return;
            }
            // Bare CR followed by non-LF terminates the previous line.
            pendingCr = false;
            endLine();
        }
        if (octet == '\r') {
            pendingCr = true;
        } else if (octet == '\n') {
            endLine();
        } else {
            if (atLineStart && octet == '.') {
                target.write('.');
            }
            target.write(octet);
            atLineStart = false;
        }
    }

    @Override
    public void write(byte[] b, int off, int len) throws IOException {
        if (b == null) {
            throw new NullPointerException();
        }
        if (off < 0 || len < 0 || off > b.length - len) {
            throw new IndexOutOfBoundsException();
        }
        int end = off + len;
        int i = off;
        while (i < end) {
            if (limitReached) {
                throw LIMIT_REACHED;
            }
            if (!pendingCr && !atLineStart) {
                int runStart = i;
                while (i < end && b[i] != '\r' && b[i] != '\n') {
                    i++;
                }
                if (i > runStart) {
                    target.write(b, runStart, i - runStart);
                    anyByteWritten = true;
                    continue;
                }
            }
            write(b[i++]);
        }
    }

    private void endLine() throws IOException {
        boolean blankLine = atLineStart;
        target.write('\r');
        target.write('\n');
        atLineStart = true;

        if (maxBodyLines >= 0) {
            if (!inBody) {
                if (blankLine) {
                    inBody = true;
                    if (maxBodyLines == 0) {
                        limitReached = true;
                        throw LIMIT_REACHED;
                    }
                }
            } else {
                bodyLinesWritten++;
                if (bodyLinesWritten >= maxBodyLines) {
                    limitReached = true;
                    throw LIMIT_REACHED;
                }
            }
        }
    }

    /**
     * Completes any pending line ending at EOF and, for {@code TOP} mode ({@code maxBodyLines >= 0}),
     * ensures the RFC 1939 §7 blank line separating headers from body is emitted.
     */
    void finish() throws IOException {
        if (limitReached) {
            return;
        }
        if (pendingCr) {
            pendingCr = false;
            try {
                endLine();
            } catch (LimitReachedException ignored) {
                return;
            }
        } else if (anyByteWritten && !atLineStart) {
            try {
                endLine();
            } catch (LimitReachedException ignored) {
                return;
            }
        }
        if (maxBodyLines >= 0 && !inBody) {
            // RFC 1939 §7: TOP always sends the blank line separating headers from body.
            target.write('\r');
            target.write('\n');
            inBody = true;
        }
    }

    boolean isLimitReached() {
        return limitReached;
    }

    static boolean isLimitReachedCause(Throwable t) {
        for (Throwable cur = t; cur != null; cur = cur.getCause()) {
            if (cur instanceof LimitReachedException) {
                return true;
            }
        }
        return false;
    }

    static final class LimitReachedException extends IOException {
        private static final long serialVersionUID = 1L;

        private LimitReachedException() {
            super("TOP line limit reached");
        }

        @Override
        public Throwable fillInStackTrace() {
            return this;
        }
    }
}
