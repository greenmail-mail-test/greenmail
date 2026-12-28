package com.icegreen.greenmail.server;

import com.icegreen.greenmail.util.ServerSetupTest;
import org.junit.Test;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

public class AbstractSocketProtocolHandlerTest {

    private static final class TestHandler extends AbstractSocketProtocolHandler {
        TestHandler(Socket socket) {
            super(socket, ServerSetupTest.SMTP);
        }

        @Override
        public void run() {
            // unused in unit tests
        }
    }

    @Test
    public void upgradeToSslAfterCloseThrowsSocketException() throws Exception {
        try (ServerSocket serverSocket = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
             Socket client = new Socket(InetAddress.getLoopbackAddress(), serverSocket.getLocalPort());
             Socket accepted = serverSocket.accept()) {
            TestHandler handler = new TestHandler(accepted);

            handler.close();

            assertThat(handler.isQuitting()).isTrue();
            assertThat(accepted.isClosed()).isTrue();
            assertThatThrownBy(handler::upgradeToSsl)
                .isInstanceOf(SocketException.class);
            assertThat(handler.isSecure()).isFalse();
        }
    }

    @Test
    public void concurrentUpgradeToSslAndCloseLeavesSocketsClosed() throws Exception {
        try (ServerSocket serverSocket = new ServerSocket(0, 50, InetAddress.getLoopbackAddress())) {
            for (int i = 0; i < 50; i++) {
                try (Socket client = new Socket(InetAddress.getLoopbackAddress(), serverSocket.getLocalPort())) {
                    Socket accepted = serverSocket.accept();
                    TestHandler handler = new TestHandler(accepted);

                    CountDownLatch ready = new CountDownLatch(2);
                    CountDownLatch start = new CountDownLatch(1);
                    AtomicReference<Socket> upgradedSocket = new AtomicReference<>();
                    AtomicReference<Throwable> unexpectedError = new AtomicReference<>();

                    Thread upgradeThread = new Thread(() -> {
                        ready.countDown();
                        try {
                            start.await();
                            upgradedSocket.set(handler.upgradeToSsl());
                        } catch (IOException expectedWhenCloseWins) {
                            // Expected if close() runs before upgradeToSsl()
                        } catch (Throwable t) {
                            unexpectedError.set(t);
                        }
                    });
                    Thread closeThread = new Thread(() -> {
                        ready.countDown();
                        try {
                            start.await();
                            handler.close();
                        } catch (Throwable t) {
                            unexpectedError.set(t);
                        }
                    });

                    upgradeThread.start();
                    closeThread.start();
                    assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
                    start.countDown();
                    upgradeThread.join(5000);
                    closeThread.join(5000);

                    assertThat(upgradeThread.isAlive()).isFalse();
                    assertThat(closeThread.isAlive()).isFalse();
                    assertThat(unexpectedError.get()).isNull();
                    assertThat(handler.isQuitting()).isTrue();
                    assertThat(handler.socket.isClosed()).isTrue();
                    assertThat(accepted.isClosed()).isTrue();
                    if (upgradedSocket.get() != null) {
                        assertThat(upgradedSocket.get().isClosed()).isTrue();
                    }
                }
            }
        }
    }
}
