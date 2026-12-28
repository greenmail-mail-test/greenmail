package com.icegreen.greenmail.test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.Socket;

/**
 * Factory methods for lightweight in-memory {@link Socket} test doubles backed by custom streams.
 */
public final class TestSockets {

    private TestSockets() {
    }

    /**
     * Creates a loopback {@link Socket} backed by the given input and output streams.
     */
    public static Socket withStreams(InputStream in, OutputStream out) {
        return new Socket() {
            @Override
            public InputStream getInputStream() {
                return in;
            }

            @Override
            public OutputStream getOutputStream() {
                return out;
            }

            @Override
            public InetAddress getInetAddress() {
                return InetAddress.getLoopbackAddress();
            }
        };
    }

    /**
     * Creates a loopback {@link Socket} reading from {@code in} and writing to an in-memory buffer.
     */
    public static Socket withInput(InputStream in) {
        return withStreams(in, new ByteArrayOutputStream());
    }

    /**
     * Creates a loopback {@link Socket} with an empty input stream and writing to {@code out}.
     */
    public static Socket withOutput(OutputStream out) {
        return withStreams(new ByteArrayInputStream(new byte[0]), out);
    }

    /**
     * Creates a loopback {@link Socket} whose input stream yields {@code prefix} and then throws {@code failure}.
     */
    public static Socket withPrefixThenThrow(byte[] prefix, IOException failure) {
        return withInput(TestStreams.prefixThenThrow(prefix, failure));
    }
}
