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
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.Reader;
import java.net.InetAddress;
import java.net.Socket;

public class Pop3Connection {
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
        out = InternetPrintWriter.createForEncoding(o, true, EncodingUtil.CHARSET_EIGHT_BIT_ENCODING);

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

    public void close() throws IOException {
        socket.close();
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

    public void println(String line) {
        out.println(line);
    }

    /**
     * @deprecated Unused legacy method; use {@link #println(String)}.
     */
    @Deprecated
    public void println() {
        out.println();
    }

    public void print(String line) {
        out.print(line);
    }

    /**
     * @deprecated Unused legacy method; use {@link #print(String)}.
     */
    @Deprecated
    public void print(Reader in) throws IOException {
        StreamUtils.copy(in, out);
        out.flush();
    }

    /**
     * @deprecated Unused legacy method; use {@link #println(String)}.
     */
    @Deprecated
    public void println(Reader in) throws IOException {
        StreamUtils.copy(in, out);
        out.println();
    }

    /**
     * @deprecated Unbounded line read; use {@link #readLine(int)} instead.
     */
    @Deprecated
    public String readLine() throws IOException {
        return in.readLine();
    }

    /**
     * Reads a single terminated line while buffering at most {@code maxLength + 1} characters and
     * draining any remaining characters through the line terminator.
     * Returns {@code null} on EOF before a line terminator is reached so a truncated command on
     * abrupt disconnect is never executed (RFC 1939 §3).
     *
     * @param maxLength maximum expected line length
     * @return the line (truncated to {@code maxLength + 1} characters if longer), or {@code null} on EOF
     * @throws IOException if reading fails
     */
    public String readLine(int maxLength) throws IOException {
        StringBuilder sb = new StringBuilder();
        while (true) {
            int c = in.read();
            if (c < 0) {
                return null;
            }
            if (c == '\n') {
                return sb.toString();
            }
            if (c == '\r') {
                in.mark(1);
                int next = in.read();
                if (next < 0) {
                    return null;
                }
                if (next != '\n') {
                    in.reset();
                }
                return sb.toString();
            }
            if (sb.length() <= maxLength) {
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
