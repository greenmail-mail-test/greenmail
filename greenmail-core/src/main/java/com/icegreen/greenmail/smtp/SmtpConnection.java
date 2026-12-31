/*
 * Copyright (c) 2014 Wael Chatila / Icegreen Technologies. All Rights Reserved.
 * This software is released under the Apache license 2.0
 * This file has been used and modified.
 * Original file can be found on http://foedus.sourceforge.net
 */
package com.icegreen.greenmail.smtp;

import com.icegreen.greenmail.util.InternetPrintWriter;
import com.icegreen.greenmail.util.LoggingInputStream;
import com.icegreen.greenmail.util.LoggingOutputStream;
import com.icegreen.greenmail.util.ServerSetup;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.BufferedInputStream;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;

public class SmtpConnection {
    private static final Logger log = LoggerFactory.getLogger(SmtpConnection.class);

    /**
     * Maximum number of bytes buffered per SMTP command line.
     * Any UTF-8 sequence of more than {@code LINE_LENGHT_LIMIT * 3} bytes decodes to
     * strictly more than {@code LINE_LENGHT_LIMIT} UTF-16 {@code char}s, so buffering
     * past this bound is unnecessary and would waste memory.
     */
    static final int MAX_LINE_BYTES = (SmtpHandler.LINE_LENGHT_LIMIT * 3) + 1;

    /**
     * Default maximum number of bytes accepted in a single {@code DATA} payload (64 MiB).
     */
    public static final int DEFAULT_MAX_DATA_SIZE = ServerSetup.DEFAULT_MAX_DATA_SIZE;

    /**
     * Thrown when an SMTP {@code DATA} payload exceeds the configured maximum size.
     */
    public static class DataSizeLimitExceededException extends IOException {
        private static final long serialVersionUID = 1L;

        public DataSizeLimitExceededException(String message) {
            super(message);
        }
    }

    private enum DataReadState {
        AT_LINE_START,
        AFTER_LEADING_DOT,
        AFTER_LEADING_DOT_CR,
        IN_LINE,
        IN_LINE_CR
    }

    // networking/io stuff
    Socket sock;
    InetAddress clientAddress;
    InternetPrintWriter out;
    BufferedInputStream in;
    SmtpHandler handler;
    private int maxDataSize = DEFAULT_MAX_DATA_SIZE;

    public SmtpConnection(SmtpHandler handler, Socket sock)
        throws IOException {
        this.sock = sock;
        clientAddress = sock.getInetAddress();

        // Output
        OutputStream o = sock.getOutputStream();
        if (log.isDebugEnabled()) {
            o = new LoggingOutputStream(o, "S: ");
        }
        out = InternetPrintWriter.createForEncoding(o, true, StandardCharsets.UTF_8);

        // Input
        InputStream is = sock.getInputStream();
        if (log.isDebugEnabled()) {
            is = new LoggingInputStream(is, "C: ");
        }
        in = new BufferedInputStream(is);

        this.handler = handler;
        if (handler != null && handler.getServerSetup() != null) {
            this.maxDataSize = handler.getServerSetup().getMaxDataSize();
        }
    }

    SmtpConnection(InputStream is, OutputStream os) {
        this(null, is, os);
    }

    SmtpConnection(SmtpHandler handler, InputStream is, OutputStream os) {
        this.handler = handler;
        if (handler != null && handler.getServerSetup() != null) {
            this.maxDataSize = handler.getServerSetup().getMaxDataSize();
        }
        this.in = new BufferedInputStream(is);
        this.out = InternetPrintWriter.createForEncoding(os, true, StandardCharsets.UTF_8);
    }

    public int getMaxDataSize() {
        return maxDataSize;
    }

    public void setMaxDataSize(int maxDataSize) {
        if (maxDataSize < 0) {
            throw new IllegalArgumentException("maxDataSize must not be negative: " + maxDataSize);
        }
        this.maxDataSize = maxDataSize;
    }

    public void send(String line) {
        out.println(line);
        if (out.checkError()) {
            log.debug("Write error on SMTP connection, closing handler");
            if (handler != null) {
                handler.close();
            }
        }
    }

    public String readLine() throws IOException {
        return readLine(MAX_LINE_BYTES);
    }

    String readLine(int maxBytes) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream(256);
        boolean prevCr = false;
        while (true) {
            int b = in.read();
            if (b < 0) { // End of stream before CRLF
                if (log.isDebugEnabled() && (bos.size() > 0 || prevCr)) {
                    log.debug("Unexpected end of stream before CRLF, read {} bytes", bos.size() + (prevCr ? 1 : 0));
                }
                return null;
            }
            if (prevCr) {
                if (b == '\n') {
                    return bos.toString(StandardCharsets.UTF_8.name());
                }
                if (bos.size() < maxBytes) {
                    bos.write('\r');
                }
                prevCr = false;
            }
            if (b == '\r') {
                prevCr = true;
            } else if (bos.size() < maxBytes) {
                bos.write(b);
            }
        }
    }

    /**
     * Reads the contents of the SMTP {@code DATA} stream until
     * {@code <CRLF>.<CRLF>} is encountered, performing RFC 5321 §4.5.2 dot-unstuffing.
     *
     * @param initialContent initial content prepended before the message data
     * @return an input stream of the message bytes, or {@code null} on premature EOF
     * @throws DataSizeLimitExceededException if the message exceeds {@link #getMaxDataSize()}
     * @throws IOException                    if reading from the underlying stream fails (including timeouts)
     */
    public InputStream readData(byte[] initialContent) throws IOException {
        return readData(initialContent, maxDataSize);
    }

    InputStream readData(byte[] initialContent, int maxDataBytes) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream(1024);
        int initialLength = 0;
        if (initialContent != null && initialContent.length > 0) {
            bos.write(initialContent); // Insert initial prefix content
            initialLength = initialContent.length;
        }

        long dataBytes = 0;
        boolean sizeExceeded = false;
        DataReadState state = DataReadState.AT_LINE_START;

        while (true) {
            int b = in.read();
            if (b < 0) {
                if (log.isDebugEnabled()) {
                    log.debug("Unexpected end of stream during DATA after {} bytes", dataBytes);
                }
                return null;
            }

            switch (state) {
                case AT_LINE_START:
                    if (b == '.') {
                        state = DataReadState.AFTER_LEADING_DOT;
                    } else if (b == '\r') {
                        state = DataReadState.IN_LINE_CR;
                    } else {
                        if (!sizeExceeded && dataBytes < maxDataBytes) {
                            bos.write(b);
                        } else {
                            sizeExceeded = true;
                        }
                        dataBytes++;
                        state = DataReadState.IN_LINE;
                    }
                    break;

                case AFTER_LEADING_DOT:
                    if (b == '\r') {
                        state = DataReadState.AFTER_LEADING_DOT_CR;
                    } else {
                        // RFC 5321 §4.5.2:
                        // If the first character is a period and there are other characters
                        // on the line, the first character is deleted.
                        if (!sizeExceeded && dataBytes < maxDataBytes) {
                            bos.write(b);
                        } else {
                            sizeExceeded = true;
                        }
                        dataBytes++;
                        state = DataReadState.IN_LINE;
                    }
                    break;

                case AFTER_LEADING_DOT_CR:
                    if (b == '\n') { // End of DATA: <CRLF>.<CRLF>
                        if (sizeExceeded) {
                            throw new DataSizeLimitExceededException(
                                "DATA exceeds maximum allowed size of " + maxDataBytes + " bytes");
                        }
                        byte[] buf = bos.toByteArray();
                        int len = buf.length;
                        // Strip the <CRLF> immediately preceding the terminating "." line,
                        // without ever truncating initialContent (e.g. on empty DATA ".\r\n").
                        if (len >= initialLength + 2
                            && buf[len - 2] == '\r'
                            && buf[len - 1] == '\n') {
                            len -= 2;
                        }
                        return new ByteArrayInputStream(buf, 0, len);
                    }
                    // Not the end-of-data marker: delete leading '.' per RFC 5321 §4.5.2
                    // and keep the deferred '\r' plus the current byte.
                    if (!sizeExceeded && dataBytes < maxDataBytes) {
                        bos.write('\r');
                    } else {
                        sizeExceeded = true;
                    }
                    dataBytes++;
                    if (b == '\r') {
                        state = DataReadState.IN_LINE_CR;
                    } else {
                        if (!sizeExceeded && dataBytes < maxDataBytes) {
                            bos.write(b);
                        } else {
                            sizeExceeded = true;
                        }
                        dataBytes++;
                        state = DataReadState.IN_LINE;
                    }
                    break;

                case IN_LINE:
                    if (b == '\r') {
                        state = DataReadState.IN_LINE_CR;
                    } else {
                        if (!sizeExceeded && dataBytes < maxDataBytes) {
                            bos.write(b);
                        } else {
                            sizeExceeded = true;
                        }
                        dataBytes++;
                    }
                    break;

                case IN_LINE_CR:
                    if (b == '\n') {
                        if (!sizeExceeded && dataBytes + 2 <= maxDataBytes) {
                            bos.write('\r');
                            bos.write('\n');
                        } else {
                            sizeExceeded = true;
                        }
                        dataBytes += 2;
                        state = DataReadState.AT_LINE_START;
                    } else {
                        if (!sizeExceeded && dataBytes < maxDataBytes) {
                            bos.write('\r');
                        } else {
                            sizeExceeded = true;
                        }
                        dataBytes++;
                        if (b == '\r') {
                            state = DataReadState.IN_LINE_CR;
                        } else {
                            if (!sizeExceeded && dataBytes < maxDataBytes) {
                                bos.write(b);
                            } else {
                                sizeExceeded = true;
                            }
                            dataBytes++;
                            state = DataReadState.IN_LINE;
                        }
                    }
                    break;

                default:
                    throw new IllegalStateException("Unexpected DATA read state: " + state);
            }
        }
    }

    /**
     * Reads the contents of the stream until
     * &lt;CRLF&gt;.&lt;CRLF&gt; is encountered.
     *
     * @param initialContent initial content
     * @return a limited input stream.
     */
    public InputStream dotLimitedInputStream(byte[] initialContent) {
        try {
            InputStream is = readData(initialContent);
            if (is == null) {
                throw new IllegalStateException("Unexpected end of stream during DATA");
            }
            return is;
        } catch (IOException ex) {
            throw new IllegalStateException("Can not read DATA stream", ex);
        }
    }

    public String getClientAddress() {
        return clientAddress.getHostAddress();
    }

    /**
     * Returns the client IP formatted as an RFC 5321 §4.1.3 address literal
     * (e.g. {@code [127.0.0.1]} or {@code [IPv6:::1]}).
     *
     * @return the RFC 5321 address literal, or {@code "localhost"} if no client address is available
     */
    public String getClientAddressLiteral() {
        return formatAddressLiteral(clientAddress);
    }

    public InetAddress getServerAddress() {
        return sock != null ? sock.getLocalAddress() : null;
    }

    public String getServerGreetingsName() {
        return formatAddressLiteral(getServerAddress());
    }

    static String formatAddressLiteral(InetAddress address) {
        if (address == null) {
            return "localhost";
        }
        String hostAddress = address.getHostAddress();
        if (address instanceof Inet6Address) {
            int scopeIdx = hostAddress.indexOf('%');
            if (scopeIdx >= 0) {
                hostAddress = hostAddress.substring(0, scopeIdx);
            }
            return "[IPv6:" + hostAddress + "]";
        }
        return "[" + hostAddress + "]";
    }

    public SmtpHandler getHandler() {
        return handler;
    }

    public boolean isSecure() {
        return sock instanceof javax.net.ssl.SSLSocket;
    }

    public boolean isStartTlsEnabled() {
        return handler != null && handler.isStartTlsEnabled();
    }

    public boolean isStartTlsAvailable() {
        return isStartTlsEnabled() && !isSecure();
    }

    public void quit() {
        handler.close();
    }

    public void upgradeToSsl() throws IOException {
        sock = handler.upgradeToSsl();

        // Output
        OutputStream o = sock.getOutputStream();
        if (log.isDebugEnabled()) {
            o = new LoggingOutputStream(o, "S: ");
        }
        out = InternetPrintWriter.createForEncoding(o, true, StandardCharsets.UTF_8);

        // Input
        InputStream is = sock.getInputStream();
        if (log.isDebugEnabled()) {
            is = new LoggingInputStream(is, "C: ");
        }
        in = new BufferedInputStream(is);
    }
}
