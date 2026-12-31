/*
 * Copyright (c) 2014 Wael Chatila / Icegreen Technologies. All Rights Reserved.
 * This software is released under the Apache license 2.0
 * This file has been modified by the copyright holder.
 * Original file can be found at http://james.apache.org
 */
package com.icegreen.greenmail.imap;

import com.icegreen.greenmail.imap.commands.ImapCommand;
import com.icegreen.greenmail.server.AbstractSocketProtocolHandler;
import com.icegreen.greenmail.server.BuildInfo;
import com.icegreen.greenmail.user.UserManager;
import com.icegreen.greenmail.util.LoggingInputStream;
import com.icegreen.greenmail.util.LoggingOutputStream;
import com.icegreen.greenmail.util.ServerSetup;

import javax.net.ssl.SSLException;
import javax.net.ssl.SSLSocket;
import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.net.SocketException;

/**
 * The handler class for IMAP connections.
 *
 * @author Federico Barbieri &lt;scoobie@systemy.it&gt;
 * @author Peter M. Goldstein &lt;farsight@alum.mit.edu&gt;
 */
public class ImapHandler extends AbstractSocketProtocolHandler implements ImapConstants {
    private final ImapRequestHandler requestHandler = new ImapRequestHandler();
    private volatile ImapSessionImpl session;

    private volatile ImapResponse response;

    private final UserManager userManager;
    private final ImapHostManager imapHost;

    private InputStream ins;
    private OutputStream outs;

    public ImapHandler(UserManager userManager, ImapHostManager imapHost, Socket socket, ServerSetup setup) {
        super(socket, setup);
        this.userManager = userManager;
        this.imapHost = imapHost;
    }

    public void forceConnectionClose(final String message) {
        final ImapSessionImpl currentSession;
        synchronized (closeMonitor) {
            if (isQuitting()) {
                return;
            }
            // response is null before run() starts and after close() clears handler state.
            // deleteUser can still notify selected folders on a closed session (GH-902).
            final ImapResponse currentResponse = response;
            final OutputStream currentOuts = outs;
            if (currentResponse != null && currentOuts != null) {
                // Close the socket before releasing the output monitor so no concurrent writer
                // can flush a response line onto the wire after * BYE.
                synchronized (currentOuts) {
                    currentResponse.byeResponse(message);
                    currentSession = closeUnderLock();
                }
            } else {
                if (currentResponse != null) {
                    currentResponse.byeResponse(message);
                }
                currentSession = closeUnderLock();
            }
        }
        if (currentSession != null) {
            currentSession.logout();
        }
    }

    /**
     * Completes a client-initiated {@code LOGOUT} response sequence atomically with respect to
     * {@link #forceConnectionClose(String)} and {@link #close()}, ensuring {@code * BYE} and
     * the tagged {@code OK} are flushed before the socket is closed and preventing duplicate
     * {@code * BYE} lines from concurrent forced shutdowns (RFC 3501 §6.1.3).
     *
     * @param logoutResponse the active request's response (carrying the client command tag)
     * @param command        the {@code LOGOUT} command
     * @param byeMessage     the {@code BYE} message text
     */
    public void sendLogoutResponse(ImapResponse logoutResponse, ImapCommand command, String byeMessage) {
        synchronized (closeMonitor) {
            if (isQuitting()) {
                return;
            }
            setQuitting(true);
            if (logoutResponse != null) {
                logoutResponse.byeResponse(byeMessage);
                logoutResponse.commandComplete(command);
            }
        }
    }

    public void upgradeConnectionToSsl() throws IOException {
        final SSLSocket sslSocket;
        synchronized (closeMonitor) {
            sslSocket = (SSLSocket) super.upgradeToSsl(); // AbstractSocketProtocolHandler.upgradeToSsl
            // Clear stream/response references while the TLS handshake runs so concurrent
            // forced closes close the socket instead of writing * BYE before handshake completes.
            ins = null;
            outs = null;
            response = null;
        }
        // Perform the TLS handshake outside closeMonitor so close()/shutdown can interrupt it.
        sslSocket.startHandshake();
        synchronized (closeMonitor) {
            if (isQuitting() || socket != sslSocket || sslSocket.isClosed()) {
                throw new SocketException("Socket is closed");
            }
            ins = prepareInputStream();
            outs = prepareOutputStream();
            response = new ImapResponse(outs);
        }
    }

    @Override
    public void run() {
        try {
            final ImapResponse greetingResponse;
            final ImapSessionImpl currentSession;
            synchronized (closeMonitor) {
                if (isQuitting()) {
                    return;
                }
                ins = prepareInputStream();
                outs = prepareOutputStream();
                greetingResponse = new ImapResponse(outs);
                response = greetingResponse;
                currentSession = new ImapSessionImpl(imapHost,
                        userManager,
                        this,
                        socket.getInetAddress().getHostAddress());
                session = currentSession;
            }

            // Write welcome message
            String responseBuffer = VERSION + " Server GreenMail v" +
                    BuildInfo.INSTANCE.getProjectVersion() + " ready";
            greetingResponse.okResponse(null, responseBuffer);
            if (greetingResponse.checkError()) {
                if (!isQuitting()) {
                    log.debug("Failed to write IMAP greeting, closing connection");
                }
                return;
            }

            boolean active = true;
            while (!isQuitting() && active) {
                active = requestHandler.handleRequest(ins, outs, currentSession);
            }
        } catch (SSLException e) {
            if (!isQuitting()) {
                log.debug("TLS handshake or transport failed for IMAP connection", e);
            }
        } catch (SocketException e) {
            if (!isQuitting()) {
                log.debug("Client disconnected abruptly from IMAP connection", e);
            }
        } catch (IOException e) {
            if (!isQuitting()) {
                log.debug("I/O error on IMAP connection", e);
            }
        } catch (Exception e) {
            if (!isQuitting()) {
                log.error("Can not handle IMAP connection", e);
            }
        } finally {
            close();
        }
    }

    private InputStream prepareInputStream() throws IOException {
        InputStream is = new BufferedInputStream(socket.getInputStream());
        if (log.isDebugEnabled()) {
            is = new LoggingInputStream(is, "C: ");
        }
        return is;
    }

    private OutputStream prepareOutputStream() throws IOException {
        OutputStream outputStream = socket.getOutputStream();
        if (log.isDebugEnabled()) {
            outputStream = new LoggingOutputStream(outputStream, "S: ");
        }
        return outputStream;
    }

    /**
     * Resets the handler data to a basic state.
     */
    @Override
    public void close() {
        final ImapSessionImpl currentSession;
        synchronized (closeMonitor) {
            currentSession = closeUnderLock();
        }
        if (currentSession != null) {
            currentSession.logout();
        }
    }

    private ImapSessionImpl closeUnderLock() {
        super.close();
        final ImapSessionImpl currentSession = session;
        // Clear user data
        session = null;
        response = null;
        return currentSession;
    }
}
