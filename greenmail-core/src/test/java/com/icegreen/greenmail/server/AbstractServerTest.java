package com.icegreen.greenmail.server;

import com.icegreen.greenmail.Managers;
import com.icegreen.greenmail.pop3.Pop3Server;
import com.icegreen.greenmail.util.ServerSetupTest;
import org.junit.Test;

import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;

import static org.assertj.core.api.Assertions.assertThat;

public class AbstractServerTest {
    // Nagle's algorithm with delayed ACK stalls every response written in more than one piece
    @Test
    public void testClientSocketHasNagleDisabled() throws Exception {
        InetAddress loopback = InetAddress.getLoopbackAddress();
        try (ServerSocket serverSocket = new ServerSocket(0, 1, loopback);
             Socket client = new Socket(loopback, serverSocket.getLocalPort());
             Socket accepted = serverSocket.accept()) {
            Pop3Server server = new Pop3Server(ServerSetupTest.POP3, new Managers());
            try {
                server.handleClientSocket(accepted);
                assertThat(accepted.getTcpNoDelay()).isTrue();
            } finally {
                server.quit();
            }
        }
    }
}
