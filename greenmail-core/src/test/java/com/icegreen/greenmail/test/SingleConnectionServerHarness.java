package com.icegreen.greenmail.test;

import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Runs a single accepted loopback connection against a custom protocol handler on a background thread,
 * ensuring clean shutdown, bounded join, and propagation of handler exceptions.
 */
public final class SingleConnectionServerHarness {
    private static final long DEFAULT_JOIN_TIMEOUT_MS = 5000L;

    @FunctionalInterface
    public interface HandlerFactory {
        Runnable create(Socket accepted) throws Exception;
    }

    @FunctionalInterface
    public interface ClientAction {
        void run(String host, int port) throws Exception;
    }

    private SingleConnectionServerHarness() {
    }

    public static void run(HandlerFactory handlerFactory, ClientAction clientAction) throws Exception {
        run(handlerFactory, clientAction, DEFAULT_JOIN_TIMEOUT_MS);
    }

    public static void run(HandlerFactory handlerFactory, ClientAction clientAction, long joinTimeoutMs)
        throws Exception {
        AtomicReference<Throwable> handlerError = new AtomicReference<>();
        InetAddress loopback = InetAddress.getLoopbackAddress();

        try (ServerSocket serverSocket = new ServerSocket(0, 1, loopback)) {
            Thread handlerThread = new Thread(() -> {
                try (Socket accepted = serverSocket.accept()) {
                    handlerFactory.create(accepted).run();
                } catch (Throwable t) {
                    handlerError.set(t);
                }
            }, "single-connection-harness");
            handlerThread.setDaemon(true);
            handlerThread.start();

            Throwable clientFailure = null;
            try {
                clientAction.run(loopback.getHostAddress(), serverSocket.getLocalPort());
            } catch (Throwable t) {
                clientFailure = t;
                serverSocket.close();
                throw t;
            } finally {
                handlerThread.join(joinTimeoutMs);
                if (clientFailure == null) {
                    assertThat(handlerThread.isAlive())
                        .as("Server handler thread did not terminate within %d ms", joinTimeoutMs)
                        .isFalse();
                }
            }
        }

        assertThat(handlerError.get()).isNull();
    }
}
