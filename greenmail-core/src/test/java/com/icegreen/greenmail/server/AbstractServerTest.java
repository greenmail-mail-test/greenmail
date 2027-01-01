package com.icegreen.greenmail.server;

import com.icegreen.greenmail.util.ServerSetup;
import org.junit.Test;

import java.io.IOException;
import java.net.Socket;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

public class AbstractServerTest {
    // Nagle's algorithm with delayed ACK stalls every response written in more than one piece
    @Test
    public void testClientSocketHasNagleDisabled() throws Exception {
        assertClientSocketHasNagleDisabled(ServerSetup.SMTP.dynamicPort());
    }

    @Test
    public void testSecureClientSocketHasNagleDisabled() throws Exception {
        assertClientSocketHasNagleDisabled(ServerSetup.SMTPS.dynamicPort());
    }

    @Test
    public void testConstructorDefensivelyCopiesServerSetup() {
        ServerSetup original = ServerSetup.IMAP.dynamicPort();
        assertThat(original.isStartTlsEnabled()).isTrue();

        AbstractServer server = new AbstractServer(original, null) {
            @Override
            protected ProtocolHandler createProtocolHandler(Socket clientSocket) {
                throw new UnsupportedOperationException();
            }
        };

        assertThat(server.getServerSetup()).isNotSameAs(original);
        server.getServerSetup().setStartTlsEnabled(false);
        assertThat(original.isStartTlsEnabled()).isTrue();
    }

    private void assertClientSocketHasNagleDisabled(ServerSetup setup) throws Exception {
        CountDownLatch handlerFinished = new CountDownLatch(1);
        AtomicReference<Boolean> tcpNoDelay = new AtomicReference<>();
        AtomicReference<Throwable> handlerError = new AtomicReference<>();

        AbstractServer server = new AbstractServer(setup, null) {
            @Override
            protected ProtocolHandler createProtocolHandler(Socket clientSocket) {
                try {
                    tcpNoDelay.set(clientSocket.getTcpNoDelay());
                } catch (Throwable t) {
                    handlerError.set(t);
                }
                return new ProtocolHandler() {
                    @Override
                    public void run() {
                        try {
                            close();
                        } finally {
                            handlerFinished.countDown();
                        }
                    }

                    @Override
                    public void close() {
                        try {
                            clientSocket.close();
                        } catch (IOException ignored) {
                            // Best-effort cleanup
                        }
                    }
                };
            }
        };

        server.startService();
        try {
            assertThat(server.waitTillRunning(5000)).isTrue();
            try (Socket client = new Socket(server.getBindTo(), server.getPort())) {
                assertThat(client.isConnected()).isTrue();
                assertThat(handlerFinished.await(5, TimeUnit.SECONDS)).isTrue();
            }
            assertThat(handlerError.get()).isNull();
            assertThat(tcpNoDelay.get()).isTrue();
        } finally {
            server.stopService();
        }
    }
}
