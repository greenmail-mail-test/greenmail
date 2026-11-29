package com.icegreen.greenmail.util;

import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.Logger;
import org.apache.logging.log4j.core.LoggerContext;
import org.apache.logging.log4j.core.appender.AbstractAppender;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

public class LoggingStreamsTest {
    private Logger logger;
    private Level originalLevel;
    private CapturingAppender appender;

    @Before
    public void setUp() {
        LoggerContext context = (LoggerContext) LogManager.getContext(false);
        logger = context.getLogger(LineLoggingBuffer.class.getName());
        originalLevel = logger.getLevel();
        appender = new CapturingAppender();
        appender.start();
        logger.addAppender(appender);
        logger.setLevel(Level.DEBUG);
    }

    @After
    public void tearDown() {
        logger.removeAppender(appender);
        logger.setLevel(originalLevel);
        appender.stop();
    }

    @Test
    public void testHighBitBulkBytesDoNotFlushLogLine() throws Exception {
        OutputStream output = new LoggingOutputStream(new ByteArrayOutputStream(), "S: ");
        output.write(new byte[]{'A', (byte) 0xFF, 'B', '\n'});

        assertThat(appender.events).hasSize(1);
    }

    @Test
    public void testSingleByteWriteUsesUnsignedValue() throws Exception {
        OutputStream output = new LoggingOutputStream(new ByteArrayOutputStream(), "S: ");
        output.write('A');
        output.write(-1);
        output.write('B');
        output.write('\n');

        assertThat(appender.events).hasSize(1);
    }

    @Test
    public void testBulkReadFlushesPendingBytesAtEof() throws Exception {
        InputStream input = new LoggingInputStream(new ByteArrayInputStream(new byte[]{'H', 'I'}), "C: ");
        byte[] buffer = new byte[8];

        assertThat(input.read(buffer)).isEqualTo(2);
        assertThat(appender.events).isEmpty();
        assertThat(input.read(buffer)).isEqualTo(-1);
        assertThat(appender.events).hasSize(1);
    }

    private static class CapturingAppender extends AbstractAppender {
        private final List<LogEvent> events = new ArrayList<>();

        private CapturingAppender() {
            super("logging-streams-test", null, null);
        }

        @Override
        public void append(LogEvent event) {
            events.add(event.toImmutable());
        }
    }
}
