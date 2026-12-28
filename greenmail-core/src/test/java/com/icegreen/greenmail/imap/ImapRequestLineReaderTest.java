package com.icegreen.greenmail.imap;

import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

public class ImapRequestLineReaderTest {

    @Test
    public void readPreservesBufferedLookaheadByte() throws ProtocolException {
        ImapRequestLineReader reader = readerOf("hello!");
        assertThat(reader.nextChar()).isEqualTo('h');

        byte[] buf = new byte[5];
        reader.read(buf);

        assertThat(new String(buf, StandardCharsets.ISO_8859_1)).isEqualTo("hello");
        assertThat(reader.nextChar()).isEqualTo('!');
    }

    @Test
    public void readZeroLengthPreservesBufferedLookaheadByte() throws ProtocolException {
        ImapRequestLineReader reader = readerOf("ab");
        assertThat(reader.nextChar()).isEqualTo('a');

        reader.read(new byte[0]);

        assertThat(reader.nextChar()).isEqualTo('a');
        assertThat(reader.consume()).isEqualTo('a');
        assertThat(reader.nextChar()).isEqualTo('b');
    }

    @Test
    public void eofThrowsProtocolExceptionWithEofExceptionCause() {
        ImapRequestLineReader empty = readerOf("");
        assertThatThrownBy(empty::nextChar)
            .isInstanceOf(ProtocolException.class)
            .hasCauseInstanceOf(EOFException.class);

        ImapRequestLineReader truncated = readerOf("ab");
        assertThatThrownBy(() -> truncated.read(new byte[5]))
            .isInstanceOf(ProtocolException.class)
            .hasCauseInstanceOf(EOFException.class);
    }

    @Test
    public void eolAcceptsCrlfAndBareLfAndLeavesLfBuffered() throws ProtocolException {
        ImapRequestLineReader crlf = readerOf("\r\nNEXT");
        crlf.eol();
        assertThat(crlf.nextChar()).isEqualTo('\n');
        crlf.consumeLine();
        assertThat(crlf.nextChar()).isEqualTo('N');

        ImapRequestLineReader bareLf = readerOf("\nNEXT");
        bareLf.eol();
        assertThat(bareLf.nextChar()).isEqualTo('\n');
        bareLf.consumeLine();
        assertThat(bareLf.nextChar()).isEqualTo('N');
    }

    @Test
    public void eolRejectsTrailingSpacesStrayCrAndExtraCharacters() throws ProtocolException {
        ImapRequestLineReader trailingSpace = readerOf(" \r\nNEXT");
        assertThatThrownBy(trailingSpace::eol).isInstanceOf(ProtocolException.class);
        trailingSpace.consumeLine();
        assertThat(trailingSpace.nextChar()).isEqualTo('N');

        ImapRequestLineReader strayCr = readerOf("\rX\nNEXT");
        assertThatThrownBy(strayCr::eol).isInstanceOf(ProtocolException.class);
        strayCr.consumeLine();
        assertThat(strayCr.nextChar()).isEqualTo('N');

        ImapRequestLineReader extra = readerOf("x\r\nNEXT");
        assertThatThrownBy(extra::eol).isInstanceOf(ProtocolException.class);
        extra.consumeLine();
        assertThat(extra.nextChar()).isEqualTo('N');
    }

    @Test
    public void commandContinuationRequestWritesPlusOkCrlf() throws ProtocolException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ImapRequestLineReader reader = new ImapRequestLineReader(
            new ByteArrayInputStream(new byte[0]), out);

        reader.commandContinuationRequest();

        assertThat(out.toString(StandardCharsets.US_ASCII)).isEqualTo("+ OK\r\n");
    }

    @Test
    public void commandContinuationRequestRejectsNullOutput() {
        ImapRequestLineReader reader = readerOf("");
        assertThatThrownBy(reader::commandContinuationRequest)
            .isInstanceOf(ProtocolException.class);
    }

    @Test
    public void consumeLineRespectsMaxLengthBoundary() throws ProtocolException {
        ImapRequestLineReader exact = readerOf("1234\nNEXT");
        assertThat(exact.consumeLine(4)).isTrue();
        assertThat(exact.nextChar()).isEqualTo('N');

        ImapRequestLineReader over = readerOf("12345\nNEXT");
        assertThat(over.consumeLine(4)).isFalse();
    }

    @Test
    public void hasBufferedInputDetectsUnreadBytesBeyondLookahead() throws ProtocolException {
        ImapRequestLineReader crlfOnly = readerOf("\r\n");
        crlfOnly.eol();
        assertThat(crlfOnly.hasBufferedInput()).isFalse();

        ImapRequestLineReader bareLfOnly = readerOf("\n");
        bareLfOnly.eol();
        assertThat(bareLfOnly.hasBufferedInput()).isFalse();

        ImapRequestLineReader pipelined = readerOf("\r\nA2 NOOP\r\n");
        pipelined.eol();
        assertThat(pipelined.hasBufferedInput()).isTrue();

        InputStream failing = new InputStream() {
            @Override
            public int read() {
                return -1;
            }

            @Override
            public int available() throws IOException {
                throw new IOException("Simulated stream error");
            }
        };
        ImapRequestLineReader failingReader = new ImapRequestLineReader(failing, null);
        assertThatThrownBy(failingReader::hasBufferedInput)
            .isInstanceOf(ProtocolException.class)
            .hasCauseInstanceOf(IOException.class);
    }

    private static ImapRequestLineReader readerOf(String s) {
        return new ImapRequestLineReader(
            new ByteArrayInputStream(s.getBytes(StandardCharsets.ISO_8859_1)), null);
    }
}
