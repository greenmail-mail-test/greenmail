package com.icegreen.greenmail;

import com.icegreen.greenmail.server.AbstractServer;
import com.icegreen.greenmail.smtp.SmtpServer;
import com.icegreen.greenmail.util.GreenMail;
import com.icegreen.greenmail.util.ServerSetup;
import com.icegreen.greenmail.util.ServerSetupTest;
import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.Logger;
import org.apache.logging.log4j.core.LoggerContext;
import org.junit.Test;

import java.io.IOException;
import java.net.BindException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Test that checks if greenmail start, stop and reset works correctly
 */
public class ServerStartStopTest {

    @Test
    public void testStartStop() {
        GreenMail service = new GreenMail(ServerSetupTest.ALL);
        try {
            // Try to stop before start: Nothing happens
            service.stop();
            service.start();
            assertThat(service.isRunning()).isTrue();
            service.stop();
            assertThat(service.isRunning()).isFalse();
            // Now the server is stopped, should be started by reset command
            service.reset();
            assertThat(service.isRunning()).isTrue();
            // Start again
            service.reset();
            assertThat(service.isRunning()).isTrue();
        } finally {
            // And finally stop
            service.stop();
        }
    }

    @Test
    public void testServerStartupTimeout() {
        // Create a few setups
        ServerSetup[] setups = new ServerSetup[ServerSetupTest.ALL.length];

        // Set low startup timeout
        for (int i = 0; i < ServerSetupTest.ALL.length; i++) {
            setups[i] = ServerSetupTest.ALL[i].createCopy();
            setups[i].setServerStartupTimeout(50L);
        }

        // Deterministically delay one server so startup exceeds the timeout
        final CountDownLatch blockSmtpStartup = new CountDownLatch(1);
        GreenMail service = new GreenMail(setups) {
            @Override
            protected Map<String, AbstractServer> createServices(ServerSetup[] config, Managers mgr) {
                Map<String, AbstractServer> created = super.createServices(config, mgr);
                ServerSetup smtpSetup = created.get(ServerSetup.PROTOCOL_SMTP).getServerSetup();
                created.put(ServerSetup.PROTOCOL_SMTP, new SmtpServer(smtpSetup, mgr) {
                    @Override
                    protected ServerSocket openServerSocket() throws IOException {
                        try {
                            if (!blockSmtpStartup.await(5, TimeUnit.SECONDS)) {
                                throw new IOException("Timed out waiting for test latch");
                            }
                        } catch (InterruptedException ex) {
                            Thread.currentThread().interrupt();
                            throw new IOException("Interrupted during simulated slow startup", ex);
                        }
                        return super.openServerSocket();
                    }
                });
                return created;
            }
        };
        try {
            assertThatThrownBy(service::start)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("try to set server startup timeout > 50");
            assertThat(service.isRunning()).isFalse();
        } finally {
            blockSmtpStartup.countDown();
            service.stop();
        }

        // Set large startup timeout and reuse the same ports (also verifies cleanup after failed start)
        for (ServerSetup s : setups) {
            s.setServerStartupTimeout(4000L);
        }
        service = new GreenMail(setups);
        try {
            service.start(); // Should work with large timeout
            assertThat(service.isRunning()).isTrue();
        } finally {
            service.stop();
        }
    }

    @Test
    public void testServerStartupBindFailure() throws IOException {
        // Workaround to avoid java.net.BindException in log output, to avoid confusion
        LoggerContext context = (LoggerContext) LogManager.getContext(false);
        Logger smtpLogger = context.getLogger(SmtpServer.class.getName());
        Level originalLevel = smtpLogger.getLevel();
        smtpLogger.setLevel(Level.OFF);
        try (ServerSocket occupied = new ServerSocket(0, 1, InetAddress.getByName(ServerSetup.getLocalHostAddress()))) {
            ServerSetup[] setups = new ServerSetup[]{
                ServerSetupTest.SMTP.port(occupied.getLocalPort()),
                ServerSetupTest.IMAP.dynamicPort()
            };
            GreenMail service = new GreenMail(setups);
            try {
                assertThatThrownBy(service::start)
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("Could not start mail server")
                    .hasMessageNotContaining("try to set server startup timeout")
                    .hasCauseInstanceOf(BindException.class);
                assertThat(service.isRunning()).isFalse();
            } finally {
                service.stop();
            }
        } finally {
            smtpLogger.setLevel(originalLevel);
        }
    }

    @Test
    public void testNegativeServerStartupTimeout() {
        ServerSetup setup = ServerSetupTest.SMTP.createCopy();
        assertThatIllegalArgumentException()
            .isThrownBy(() -> setup.setServerStartupTimeout(-1L))
            .withMessageContaining(">= 0");
    }
}
