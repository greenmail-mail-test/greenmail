package com.icegreen.greenmail.test;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.Charset;

/**
 * Factory methods for fault-injecting {@link InputStream} and {@link OutputStream} test doubles.
 */
public final class TestStreams {

    private TestStreams() {
    }

    /**
     * Returns an {@link InputStream} that yields {@code prefix} byte-by-byte and then throws {@code failure}.
     */
    public static InputStream prefixThenThrow(byte[] prefix, IOException failure) {
        return new InputStream() {
            private int pos = 0;

            @Override
            public int read() throws IOException {
                if (pos < prefix.length) {
                    return prefix[pos++] & 0xFF;
                }
                throw failure;
            }
        };
    }

    /**
     * Returns an {@link InputStream} that yields {@code prefix} encoded with {@code charset}
     * and then throws {@code failure}.
     */
    public static InputStream prefixThenThrow(String prefix, Charset charset, IOException failure) {
        return prefixThenThrow(prefix.getBytes(charset), failure);
    }

    /**
     * Returns an {@link OutputStream} that throws {@code failure} on the first write.
     */
    public static OutputStream failingOutputStream(IOException failure) {
        return failingAfterBytes(0, failure);
    }

    /**
     * Returns an {@link OutputStream} that accepts {@code maxBytes} bytes and throws {@code failure}
     * on the next byte written.
     */
    public static OutputStream failingAfterBytes(int maxBytes, IOException failure) {
        return new OutputStream() {
            private int written = 0;

            @Override
            public void write(int b) throws IOException {
                if (written >= maxBytes) {
                    throw failure;
                }
                written++;
            }
        };
    }

    /**
     * Returns an {@link OutputStream} that accepts {@code maxLines} newline-terminated lines
     * ({@code '\n'}) and throws {@code failure} on any subsequent byte written.
     */
    public static OutputStream failingAfterLines(int maxLines, IOException failure) {
        return new OutputStream() {
            private int lineCount = 0;

            @Override
            public void write(int b) throws IOException {
                if (lineCount >= maxLines) {
                    throw failure;
                }
                if (b == '\n') {
                    lineCount++;
                }
            }
        };
    }
}
