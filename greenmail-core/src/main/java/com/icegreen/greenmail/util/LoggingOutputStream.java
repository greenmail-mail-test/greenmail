package com.icegreen.greenmail.util;

import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.OutputStream;

/**
 * Logs stream for debugging purpose on DEBUG level.
 */
public class LoggingOutputStream extends FilterOutputStream {
    protected final LineLoggingBuffer loggingBuffer;

    /**
     * Creates an output stream filter built on top of the specified
     * underlying output stream.
     *
     * @param out    the underlying output stream to be assigned to
     *               the field {@link #out} for later use, or
     *               <code>null</code> if this instance is to be
     *               created without an underlying stream.
     * @param prefix a log message prefix, eg 's: ' for server side protocol trace output.
     */
    public LoggingOutputStream(OutputStream out, String prefix) {
        super(out);
        loggingBuffer = new LineLoggingBuffer(prefix);
    }

    @Override
    public void write(int b) throws IOException {
        loggingBuffer.append(b & 0xFF);
        super.write(b);
    }

    @Override
    public void write(byte[] b, int off, int len) throws IOException {
        loggingBuffer.append(b, off, len);
        out.write(b, off, len);
    }

    @Override
    public void flush() throws IOException {
        loggingBuffer.logLine();
        super.flush();
    }

    @Override
    public void close() throws IOException {
        loggingBuffer.logLine();
        super.close();
    }
}
