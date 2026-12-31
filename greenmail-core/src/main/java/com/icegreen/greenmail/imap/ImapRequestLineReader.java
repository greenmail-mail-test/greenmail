/*
 * Copyright (c) 2014 Wael Chatila / Icegreen Technologies. All Rights Reserved.
 * This software is released under the Apache license 2.0
 * This file has been modified by the copyright holder.
 * Original file can be found at http://james.apache.org
 */
package com.icegreen.greenmail.imap;

import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;

/**
 * Wraps the client input reader with a bunch of convenience methods, allowing lookahead=1
 * on the underlying character stream.
 * TODO need to look at encoding, and whether we should be wrapping an InputStream instead.
 *
 * @author Darrell DeBoer &lt;darrell@apache.org&gt;
 */
public class ImapRequestLineReader {
    private final InputStream input;
    private final OutputStream output;

    private boolean nextSeen = false;
    private char nextChar; // unknown

    public ImapRequestLineReader(InputStream input, OutputStream output) {
        this.input = input;
        this.output = output;
    }

    /**
     * Reads the next regular, non-space character in the current line. Spaces are skipped
     * over, but end-of-line characters will cause a {@link ProtocolException} to be thrown.
     * This method will continue to return
     * the same character until the {@link #consume()} method is called.
     *
     * @return The next non-space character.
     * @throws ProtocolException If the end-of-line or end-of-stream is reached.
     */
    public char nextWordChar() throws ProtocolException {
        char next = nextChar();
        while (next == ' ') {
            consume();
            next = nextChar();
        }

        if (next == '\r' || next == '\n') {
            throw new ProtocolException("Missing argument.");
        }

        return next;
    }

    /**
     * Reads the next character in the current line. This method will continue to return
     * the same character until the {@link #consume()} method is called.
     *
     * @return The next character.
     * @throws ProtocolException If the end-of-stream is reached.
     */
    public char nextChar() throws ProtocolException {
        if (!nextSeen) {
            try {
                final int read = input.read();
                final char c = (char) read;
                if (read == -1) {
                    throw new ProtocolException("End of stream", new EOFException("End of stream"));
                }
                nextChar = c;
                nextSeen = true;
            } catch (IOException e) {
                throw new ProtocolException("Error reading from stream.", e);
            }
        }
        return nextChar;
    }

    /**
     * Checks that the request line reader is positioned at the end of the line
     * (CRLF per RFC 3501 §9, or bare LF for tolerance with Unix/test clients).
     * Trailing spaces before the line terminator and stray CR characters are rejected.
     *
     * @throws ProtocolException If any extra characters (including trailing spaces or stray CR)
     *                           are found before LF, or the end-of-file is reached.
     */
    public void eol() throws ProtocolException {
        char next = nextChar();

        // Accept CRLF (RFC 3501 §9) and bare LF (tolerance for Unix/test clients),
        // while rejecting trailing spaces and stray CR not followed by LF.
        if (next == '\r') {
            consume();
            next = nextChar();
        }

        // Check if we found extra characters.
        if (next != '\n') {
            throw new ProtocolException("Expected end-of-line, found more character(s): " + next);
        }
    }

    /**
     * Consumes the current character in the reader, so that subsequent calls to the request will
     * provide a new character. This method does *not* read the new character, or check if
     * such a character exists. If no current character has been seen, the method moves to
     * the next character, consumes it, and moves on to the subsequent one.
     *
     * @throws ProtocolException if the current character can't be obtained (e.g. we're at
     *                           end-of-file).
     */
    public char consume() throws ProtocolException {
        char current = nextChar();
        nextSeen = false;
        nextChar = 0;
        return current;
    }


    /**
     * Reads and consumes a number of characters from the underlying reader,
     * filling the byte array provided.
     *
     * @param holder A byte array which will be filled with bytes read from the underlying reader.
     * @throws ProtocolException If a char can't be read into each array element.
     */
    public void read(byte[] holder) throws ProtocolException {
        if (holder.length == 0) {
            return;
        }
        int readTotal = 0;
        if (nextSeen) {
            holder[readTotal++] = (byte) nextChar;
            nextSeen = false;
            nextChar = 0;
        }
        try {
            while (readTotal < holder.length) {
                int count = input.read(holder, readTotal, holder.length - readTotal);
                if (count == -1) {
                    throw new ProtocolException("Unexpected end of stream.",
                            new EOFException("Unexpected end of stream."));
                }
                readTotal += count;
            }
        } catch (IOException e) {
            throw new ProtocolException("Error reading from stream.", e);
        }
    }

    /**
     * Sends a server command continuation request '+' back to the client,
     * requesting more data to be sent.
     */
    public void commandContinuationRequest()
            throws ProtocolException {
        if (output == null) {
            throw new ProtocolException("Cannot send command continuation request: output stream is null.");
        }
        try {
            synchronized (output) {
                output.write('+');
                output.write(' ');
                output.write('O');
                output.write('K');
                output.write('\r');
                output.write('\n');
                output.flush();
            }
        } catch (IOException e) {
            throw new ProtocolException("Unexpected exception in sending command continuation request.", e);
        }
    }

    /**
     * Returns {@code true} if unread bytes are already available in the underlying input stream
     * (beyond any single lookahead character currently buffered in this reader).
     *
     * @return {@code true} if unread input bytes are immediately available
     * @throws ProtocolException if checking stream availability fails
     */
    public boolean hasBufferedInput() throws ProtocolException {
        try {
            return input.available() > 0;
        } catch (IOException e) {
            throw new ProtocolException("Error checking stream availability.", e);
        }
    }

    /**
     * Consumes whole line till newline.
     *
     * @throws ProtocolException on error.
     */
    public void consumeLine()
            throws ProtocolException {
        char next = nextChar();
        while (next != '\n') {
            consume();
            next = nextChar();
        }
        consume();
    }

    /**
     * Consumes the remainder of the current line through {@code '\n'}, discarding at most
     * {@code maxLength} characters before {@code '\n'}.
     *
     * @param maxLength maximum number of characters to discard before {@code '\n'}
     * @return {@code true} if the line terminator was consumed, or {@code false} if more than
     *         {@code maxLength} characters were encountered without a newline
     * @throws ProtocolException on end-of-stream or I/O error
     */
    public boolean consumeLine(int maxLength)
            throws ProtocolException {
        int discarded = 0;
        char next = nextChar();
        while (next != '\n') {
            if (discarded >= maxLength) {
                return false;
            }
            consume();
            discarded++;
            next = nextChar();
        }
        consume();
        return true;
    }

    /**
     * Consumes all given chars.
     *
     * @throws ProtocolException on error.
     * @return next char
     */
    public char consumeAll(char c)
            throws ProtocolException {
        char next = nextChar();
        while(next == c) {
            consume();
            next = nextChar();
        }
        return next;
    }
}
