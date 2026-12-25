/*
 * Copyright (c) 2014 Wael Chatila / Icegreen Technologies. All Rights Reserved.
 * This software is released under the Apache license 2.0
 * This file has been used and modified.
 * Original file can be found on http://foedus.sourceforge.net
 */
package com.icegreen.greenmail.pop3;

import com.icegreen.greenmail.foedus.util.StreamUtils;
import com.icegreen.greenmail.util.EncodingUtil;
import com.icegreen.greenmail.util.InternetPrintWriter;
import com.icegreen.greenmail.util.LoggingInputStream;
import com.icegreen.greenmail.util.LoggingOutputStream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.net.ssl.SSLSocket;
import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.Reader;
import java.net.InetAddress;
import java.net.Socket;

public class Pop3Connection {
    /**
     * Maximum length of a POP3 single-line status or protocol response excluding the terminating CRLF
     * (RFC 1939 §3, RFC 2449 §§4–5: 512 octets including CRLF).
     */
    public static final int MAX_STATUS_LINE_LENGTH = 510;

    /**
     * Hard ceiling on total characters drained per unterminated command line before aborting
     * the connection to prevent unbounded loops on continuous non-LF streams.
     */
    public static final int MAX_DRAIN_LINE_LENGTH = 65536;

    /**
     * Thrown when a client streams more than {@link #MAX_DRAIN_LINE_LENGTH} characters without a
     * line terminator.
     */
    public static final class LineDrainLimitExceededException extends IOException {
        private static final long serialVersionUID = 1L;

        public LineDrainLimitExceededException(String message) {
            super(message);
        }
    }

    private static final String OK_PREFIX = "+OK";
    private static final String ERR_PREFIX = "-ERR";

    // Logger.
    protected final Logger log = LoggerFactory.getLogger(getClass());
    // protocol stuff
    Pop3Handler handler;

    // networking stuff
    Socket socket;
    InetAddress clientAddress;

    // IO stuff
    BufferedReader in;
    InternetPrintWriter out;
    OutputStream rawOut;
    private boolean writeError;

    public Pop3Connection(Pop3Handler handler, Socket socket)
            throws IOException {
        this.handler = handler;
        configureSocket(socket);
        configureStreams();
    }

    private void configureStreams()
            throws IOException {
        // Output
        OutputStream o = socket.getOutputStream();
        if (log.isDebugEnabled()) {
            o = new LoggingOutputStream(o, "S: ");
        }
        rawOut = o;
        out = InternetPrintWriter.createForEncoding(o, true, EncodingUtil.CHARSET_EIGHT_BIT_ENCODING);
        writeError = false;

        // Input
        InputStream i = socket.getInputStream();
        if (log.isDebugEnabled()) {
            i = new LoggingInputStream(i, "C: ");
        }
        in = new BufferedReader(new InputStreamReader(i, EncodingUtil.CHARSET_EIGHT_BIT_ENCODING));
    }

    private void configureSocket(Socket socket) {
        this.socket = socket;
        clientAddress = this.socket.getInetAddress();
    }

    /**
     * @deprecated Use {@link #quit()} to close the connection through the handler lifecycle.
     */
    @Deprecated
    public void close() throws IOException {
        if (handler != null) {
            handler.close();
        } else {
            socket.close();
        }
    }

    public void quit() {
        handler.close();
    }

    public boolean isSecure() {
        return socket instanceof SSLSocket;
    }

    public boolean isStartTlsEnabled() {
        return handler != null && handler.isStartTlsEnabled();
    }

    public boolean isStartTlsAvailable() {
        return isStartTlsEnabled() && !isSecure();
    }

    public void upgradeToSsl() throws IOException {
        socket = handler.upgradeToSsl();
        configureStreams();
    }

    /**
     * Writes a raw CRLF-terminated line without length capping or character filtering.
     * <p>
     * Use this for multi-line message data (e.g., {@code TOP}) or termination markers;
     * use {@link #printlnOk()}, {@link #printlnOk(String)}, {@link #printlnErr(String)}, or
     * {@link #printlnResponseLine(String)} for POP3 protocol response lines bounded to
     * {@link #MAX_STATUS_LINE_LENGTH} octets (RFC 1939 §3, RFC 2449 §§4–5).
     *
     * @param line raw line without trailing CRLF
     */
    public void println(String line) {
        out.println(line);
        checkWriteError();
    }

    /**
     * Writes a POP3 {@code +OK} status response.
     */
    public void printlnOk() {
        println(OK_PREFIX);
    }

    /**
     * Writes a sanitized single-line POP3 {@code +OK} response capped to
     * {@link #MAX_STATUS_LINE_LENGTH} octets before the terminating CRLF (RFC 1939 §3, RFC 2449 §4).
     *
     * @param message optional human-readable status detail (non-printable-ASCII characters are stripped)
     */
    public void printlnOk(String message) {
        println(formatOkResponse(message));
    }

    /**
     * Writes a sanitized single-line POP3 {@code -ERR} response capped to
     * {@link #MAX_STATUS_LINE_LENGTH} octets before the terminating CRLF (RFC 1939 §3, RFC 2449 §4).
     *
     * @param message optional human-readable error detail (non-printable-ASCII characters are stripped)
     */
    public void printlnErr(String message) {
        println(formatErrResponse(message));
    }

    /**
     * Writes a sanitized single-line POP3 protocol response line (such as a {@code CAPA} capability,
     * {@code LIST}/{@code UIDL} scan line, or SASL continuation challenge) capped to
     * {@link #MAX_STATUS_LINE_LENGTH} octets before the terminating CRLF (RFC 1939 §3, RFC 2449 §§4–5).
     *
     * @param line protocol response line without trailing CRLF (non-printable-ASCII characters are stripped)
     */
    public void printlnResponseLine(String line) {
        println(formatResponseLine(line));
    }

    /**
     * Formats a single-line POP3 {@code +OK} response by keeping only printable US-ASCII characters
     * ({@code 0x20}–{@code 0x7E}, stripping CR/LF, NUL, TAB, and other control/non-ASCII characters)
     * and truncating to {@link #MAX_STATUS_LINE_LENGTH} octets (512 octets including CRLF per
     * RFC 1939 §3 and RFC 2449 §4).
     *
     * @param message optional human-readable status detail
     * @return sanitized {@code +OK} response line without trailing CRLF
     */
    static String formatOkResponse(String message) {
        return formatStatusResponse(OK_PREFIX, message);
    }

    /**
     * Formats a single-line POP3 {@code -ERR} response by keeping only printable US-ASCII characters
     * ({@code 0x20}–{@code 0x7E}, stripping CR/LF, NUL, TAB, and other control/non-ASCII characters)
     * and truncating to {@link #MAX_STATUS_LINE_LENGTH} octets (512 octets including CRLF per
     * RFC 1939 §3 and RFC 2449 §4).
     *
     * @param message optional human-readable error detail
     * @return sanitized {@code -ERR} response line without trailing CRLF
     */
    static String formatErrResponse(String message) {
        return formatStatusResponse(ERR_PREFIX, message);
    }

    /**
     * Formats a single-line POP3 protocol response line by keeping only printable US-ASCII characters
     * ({@code 0x20}–{@code 0x7E}) and truncating to {@link #MAX_STATUS_LINE_LENGTH} octets
     * (512 octets including CRLF per RFC 1939 §3 and RFC 2449 §§4–5).
     *
     * @param line protocol response line without trailing CRLF
     * @return sanitized response line without trailing CRLF (empty string if {@code null})
     */
    static String formatResponseLine(String line) {
        if (line == null || line.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder(Math.min(line.length(), MAX_STATUS_LINE_LENGTH));
        for (int i = 0; i < line.length() && sb.length() < MAX_STATUS_LINE_LENGTH; i++) {
            char c = line.charAt(i);
            if (c >= 0x20 && c <= 0x7E) {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    private static String formatStatusResponse(String prefix, String message) {
        if (message == null || message.isEmpty()) {
            return prefix;
        }
        int maxDetailLength = MAX_STATUS_LINE_LENGTH - prefix.length() - 1;
        StringBuilder sb = new StringBuilder(
            Math.min(prefix.length() + 1 + message.length(), MAX_STATUS_LINE_LENGTH));
        sb.append(prefix);
        boolean hasDetail = false;
        int detailLen = 0;
        for (int i = 0; i < message.length() && detailLen < maxDetailLength; i++) {
            char c = message.charAt(i);
            if (c >= 0x20 && c <= 0x7E) {
                if (!hasDetail) {
                    sb.append(' ');
                    hasDetail = true;
                }
                sb.append(c);
                detailLen++;
            }
        }
        return sb.toString();
    }

    /**
     * Flushes the underlying output writer and reports whether a write error has occurred.
     *
     * @return {@code true} if the output stream encountered an error
     */
    public boolean checkError() {
        return writeError || out.checkError();
    }

    /**
     * Writes raw 8-bit octets directly to the underlying socket output stream after flushing any
     * buffered writer output, avoiding intermediate {@code String} copies for large message bodies.
     * On write error, marks the connection failed and closes the handler.
     *
     * @param buffer pre-formatted wire bytes to write without copying
     */
    public void writeRaw(ByteArrayOutputStream buffer) {
        if (checkError() || buffer == null || buffer.size() == 0) {
            return;
        }
        out.flush();
        if (out.checkError()) {
            checkWriteError();
            return;
        }
        try {
            buffer.writeTo(rawOut);
            rawOut.flush();
        } catch (IOException e) {
            writeError = true;
            log.debug("Write error on POP3 connection, closing handler", e);
            if (handler != null) {
                handler.close();
            }
        }
    }

    private void checkWriteError() {
        if (out.checkError()) {
            writeError = true;
            log.debug("Write error on POP3 connection, closing handler");
            if (handler != null) {
                handler.close();
            }
        }
    }

    /**
     * @deprecated Unused legacy method; use {@link #println(String)}.
     */
    @Deprecated
    public void println() {
        out.println();
        checkWriteError();
    }

    public void print(String line) {
        out.print(line);
        checkWriteError();
    }

    /**
     * @deprecated Unused legacy method; use {@link #print(String)}.
     */
    @Deprecated
    public void print(Reader in) throws IOException {
        StreamUtils.copy(in, out);
        out.flush();
        checkWriteError();
    }

    /**
     * @deprecated Unused legacy method; use {@link #println(String)}.
     */
    @Deprecated
    public void println(Reader in) throws IOException {
        StreamUtils.copy(in, out);
        out.println();
        checkWriteError();
    }

    /**
     * @deprecated Unbounded line read; use {@link #readLine(int)} instead.
     */
    @Deprecated
    public String readLine() throws IOException {
        return in.readLine();
    }

    /**
     * Reads a single terminated line ({@code CRLF}, or bare {@code LF}) while buffering at most
     * {@code maxLength + 1} characters and draining any remaining characters through the line
     * terminator (up to {@code Math.max(MAX_DRAIN_LINE_LENGTH, maxLength + 1)} characters).
     * Bare {@code CR} octets not followed by {@code LF} are preserved as data rather
     * than splitting the command line.
     * Returns {@code null} on EOF before a line terminator is reached so a truncated command on
     * abrupt disconnect is never executed (RFC 1939 §3).
     *
     * @param maxLength maximum expected line length
     * @return the line (truncated to {@code maxLength + 1} characters if longer), or {@code null} on EOF
     * @throws LineDrainLimitExceededException if the line exceeds the maximum drain limit without a terminator
     * @throws IOException if reading fails
     */
    public String readLine(int maxLength) throws IOException {
        StringBuilder sb = new StringBuilder();
        boolean prevCr = false;
        int maxDrain = Math.max(MAX_DRAIN_LINE_LENGTH, maxLength + 1);
        int drained = 0;
        while (true) {
            int c = in.read();
            if (c < 0) {
                return null;
            }
            if (c == '\n') {
                return sb.toString();
            }
            if (prevCr) {
                if (sb.length() <= maxLength) {
                    sb.append('\r');
                }
                prevCr = false;
            }
            if (++drained > maxDrain) {
                throw new LineDrainLimitExceededException(
                    "Command line exceeded maximum drain limit of " + maxDrain + " characters");
            }
            if (c == '\r') {
                prevCr = true;
            } else if (sb.length() <= maxLength) {
                sb.append((char) c);
            }
        }
    }

    /**
     * @deprecated Unused legacy accessor.
     */
    @Deprecated
    public String getClientAddress() {
        return clientAddress.toString();
    }
}
