package com.icegreen.greenmail.server;

import com.icegreen.greenmail.util.DummySSLSocketFactory;
import com.icegreen.greenmail.util.ServerSetup;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.net.ssl.SSLSocket;
import java.io.IOException;
import java.net.Socket;
import java.net.SocketException;

/**
 * Provides shared helpers for handling a client socket connection.
 */
public abstract class AbstractSocketProtocolHandler implements ProtocolHandler {
    protected final Logger log = LoggerFactory.getLogger(getClass());
    protected final ServerSetup setup;
    /**
     * The TCP/IP socket over which the protocol interaction
     * is occurring
     */
    protected volatile Socket socket;
    protected volatile boolean quitting = false; // Signal that shutdown is initiated
    protected final Object closeMonitor = new Object();

    protected AbstractSocketProtocolHandler(Socket socket, ServerSetup setup) {
        this.socket = socket;
        this.setup = setup;
    }

    /**
     * @return true if the current connection is secure (SSL/TLS).
     */
    public boolean isSecure() {
        return socket instanceof SSLSocket;
    }

    /**
     * @return true if STARTTLS is enabled in the server configuration.
     */
    public boolean isStartTlsEnabled() {
        return setup != null && setup.isStartTlsEnabled();
    }

    /**
     * @return true if STARTTLS is enabled and the current connection is not yet secure.
     */
    public boolean isStartTlsAvailable() {
        return isStartTlsEnabled() && !isSecure();
    }

    /**
     * Upgrades the current socket to SSL.
     *
     * @return the new SSL socket.
     * @throws IOException if the upgrade fails.
     */
    public Socket upgradeToSsl() throws IOException {
        synchronized (closeMonitor) {
            if (isQuitting() || socket.isClosed()) {
                throw new SocketException("Socket is closed");
            }
            DummySSLSocketFactory factory = DummySSLSocketFactory.getDefault();
            SSLSocket sslSocket = (SSLSocket) factory.createSocket(
                socket,
                socket.getInetAddress().getHostAddress(),
                socket.getPort(),
                true
            );
            sslSocket.setUseClientMode(false);
            socket = sslSocket;
            return sslSocket;
        }
    }

    /**
     * Preparing for closing handler connection?
     *
     * @return true, if should be closed.
     */
    public boolean isQuitting() {
        return quitting;
    }

    /**
     * Signal for closing handler.
     *
     * @param quitting true, if closing in progress.
     */
    public void setQuitting(boolean quitting) {
        this.quitting = quitting;
    }

    /**
     * Resets the handler data to a basic state.
     */
    @Override
    public void close() {
        setQuitting(true);

        // Use monitor to avoid race between external close, STARTTLS upgrade, and handler thread run()
        synchronized (closeMonitor) {
            final Socket currentSocket = socket;
            if (currentSocket != null) {
                if (log.isTraceEnabled()) {
                    log.trace("Closing handler connection {}:{}",
                        currentSocket.getInetAddress(), currentSocket.getPort());
                }
                // Close and clear streams, sockets etc.
                if (!currentSocket.isClosed()) {
                    try {
                        // Terminates thread blocking on socket read
                        // and automatically closed depending streams
                        currentSocket.close();
                    } catch (IOException e) {
                        log.warn("Can not close socket", e);
                    }
                }
            }
        }
    }

    /**
     * Gets current socket SO_TIMEOUT
     *
     * @return the timeout or -1 if unable to retrieve.
     */
    protected long getSoTimeout() {
        try {
            return socket.getSoTimeout();
        } catch (SocketException e) {
            log.warn("Can not get socket timeout", e);
            return -1;
        }
    }

    public ServerSetup getServerSetup() {
        return setup;
    }
}
