package com.icegreen.greenmail.store;

import com.icegreen.greenmail.test.ConcurrencyTestSupport;
import jakarta.mail.Flags;
import jakarta.mail.Message;
import jakarta.mail.MessagingException;
import jakarta.mail.Session;
import jakarta.mail.internet.MimeMessage;
import jakarta.mail.search.SearchTerm;
import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.Date;
import java.util.Properties;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Unit tests for {@link StoredMessage} and {@link StoredMessage.UidAwareMimeMessage}.
 */
public class StoredMessageTest {

    private static MimeMessage rawMimeMessage(String subject, String body) throws Exception {
        Session session = Session.getInstance(new Properties());
        String raw = "From: sender@example.com\r\n"
                + "To: recipient@example.com\r\n"
                + "Subject: " + subject + "\r\n"
                + "\r\n"
                + body + "\r\n";
        return new MimeMessage(session, new ByteArrayInputStream(raw.getBytes(StandardCharsets.US_ASCII)));
    }

    @Test
    public void constructorValidatesMimeMessageAndDefensivelyCopiesReceivedDate() throws Exception {
        assertThatThrownBy(() -> new StoredMessage(null, new Date(), 1L))
                .isInstanceOf(NullPointerException.class)
                .hasMessageContaining("mimeMessage");

        Date mutableInput = new Date(1_700_000_000_000L);
        StoredMessage stored = new StoredMessage(rawMimeMessage("hello", "world"), mutableInput, 7L);

        // Mutating the caller's Date must not affect the stored message or its wrapped MimeMessage.
        mutableInput.setTime(0L);
        assertThat(stored.getReceivedDate().getTime()).isEqualTo(1_700_000_000_000L);
        assertThat(stored.getMimeMessage().getReceivedDate().getTime()).isEqualTo(1_700_000_000_000L);

        // Mutating the Date returned by either getter must not affect subsequent reads.
        stored.getReceivedDate().setTime(123L);
        stored.getMimeMessage().getReceivedDate().setTime(456L);
        assertThat(stored.getReceivedDate().getTime()).isEqualTo(1_700_000_000_000L);
        assertThat(stored.getMimeMessage().getReceivedDate().getTime()).isEqualTo(1_700_000_000_000L);

        // Null receivedDate is accepted and returns null cleanly.
        StoredMessage withoutDate = new StoredMessage(rawMimeMessage("no-date", "body"), null, 8L);
        assertThat(withoutDate.getReceivedDate()).isNull();
        assertThat(withoutDate.getMimeMessage().getReceivedDate()).isNull();
    }

    @Test
    public void flagOperationsHandleNullsAndReturnDefensiveCopies() throws Exception {
        StoredMessage stored = new StoredMessage(rawMimeMessage("flags", "body"), new Date(), 1L);

        assertThat(stored.isSet(null)).isFalse();
        assertThatCode(() -> stored.setFlag(null, true)).doesNotThrowAnyException();
        assertThatCode(() -> stored.setFlag(null, false)).doesNotThrowAnyException();
        assertThatCode(() -> stored.setFlags(null, true)).doesNotThrowAnyException();
        assertThatCode(() -> stored.setFlags(null, false)).doesNotThrowAnyException();

        stored.setFlag(Flags.Flag.SEEN, true);
        Flags extra = new Flags(Flags.Flag.FLAGGED);
        extra.add("$Important");
        stored.setFlags(extra, true);

        assertThat(stored.isSet(Flags.Flag.SEEN)).isTrue();
        assertThat(stored.isSet(Flags.Flag.FLAGGED)).isTrue();
        assertThat(stored.getFlags().contains("$Important")).isTrue();

        // Mutating the Flags returned by getFlags() must not mutate the stored message.
        Flags copy = stored.getFlags();
        copy.add(Flags.Flag.DELETED);
        copy.remove(Flags.Flag.SEEN);
        assertThat(stored.isSet(Flags.Flag.DELETED)).isFalse();
        assertThat(stored.isSet(Flags.Flag.SEEN)).isTrue();
    }

    @Test
    public void setUidUpdatesBothStoredMessageAndUidAwareMimeMessage() throws Exception {
        StoredMessage stored = new StoredMessage(rawMimeMessage("uid", "body"), new Date(), 0L);
        StoredMessage.UidAwareMimeMessage wrapped = (StoredMessage.UidAwareMimeMessage) stored.getMimeMessage();

        assertThat(stored.getUid()).isZero();
        assertThat(wrapped.getUid()).isZero();

        stored.setUid(42L);
        assertThat(stored.getUid()).isEqualTo(42L);
        assertThat(wrapped.getUid()).isEqualTo(42L);
    }

    @Test
    public void matchIsolatesThreadLocalSearchContextHandlesNestingExceptionsAndConcurrency() throws Exception {
        StoredMessage stored = new StoredMessage(rawMimeMessage("search", "hello body"), new Date(), 5L);
        StoredMessage.UidAwareMimeMessage wrapped = (StoredMessage.UidAwareMimeMessage) stored.getMimeMessage();

        assertThat(stored.match(null, 1, true)).isFalse();
        assertThat(stored.match(null, 1, false, true)).isFalse();

        // Outside match(), getSize() returns body size, which is smaller than full RFC822.SIZE.
        int bodySize = wrapped.getSize();
        int rfc822Size = stored.getAttributes().getSize();
        assertThat(rfc822Size).isGreaterThan(bodySize);

        // Separate lastMsn vs lastUid + nested match() restores outer context.
        SearchTerm nestedVerifier = new SearchTerm() {
            private static final long serialVersionUID = 1L;

            @Override
            public boolean match(Message msg) {
                StoredMessage.UidAwareMimeMessage m = (StoredMessage.UidAwareMimeMessage) msg;
                assertThat(m.getMessageNumber()).isEqualTo(3);
                assertThat(m.isLastMessage()).isFalse();
                assertThat(m.isLastUid()).isTrue();
                try {
                    assertThat(m.getSize()).isEqualTo(rfc822Size);
                } catch (MessagingException e) {
                    throw new AssertionError(e);
                }

                // Nested match with different context must not clobber outer context on return.
                boolean innerResult = stored.match(new SearchTerm() {
                    private static final long serialVersionUID = 1L;

                    @Override
                    public boolean match(Message innerMsg) {
                        StoredMessage.UidAwareMimeMessage im = (StoredMessage.UidAwareMimeMessage) innerMsg;
                        assertThat(im.getMessageNumber()).isEqualTo(9);
                        assertThat(im.isLastMessage()).isTrue();
                        assertThat(im.isLastUid()).isFalse();
                        return true;
                    }
                }, 9, true, false);
                assertThat(innerResult).isTrue();

                // Outer context restored
                assertThat(m.getMessageNumber()).isEqualTo(3);
                assertThat(m.isLastMessage()).isFalse();
                assertThat(m.isLastUid()).isTrue();
                return true;
            }
        };
        assertThat(stored.match(nestedVerifier, 3, false, true)).isTrue();

        // After match() returns, thread-local context is cleared.
        assertThat(wrapped.getMessageNumber()).isZero();
        assertThat(wrapped.getSize()).isEqualTo(bodySize);
        assertThat(wrapped.isLastMessage()).isFalse();
        assertThat(wrapped.isLastUid()).isFalse();

        // Exception thrown inside SearchTerm still cleans up ThreadLocal context.
        SearchTerm throwingTerm = new SearchTerm() {
            private static final long serialVersionUID = 1L;

            @Override
            public boolean match(Message msg) {
                throw new IllegalStateException("boom");
            }
        };
        assertThatThrownBy(() -> stored.match(throwingTerm, 7, true, true))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("boom");
        assertThat(wrapped.getMessageNumber()).isZero();
        assertThat(wrapped.isLastMessage()).isFalse();
        assertThat(wrapped.isLastUid()).isFalse();

        // Concurrent threads observe completely isolated MSN / wildcard views on the same StoredMessage.
        ConcurrencyTestSupport.runConcurrently(
                () -> {
                    for (int i = 1; i <= 50; i++) {
                        int expectedMsn = i;
                        boolean matched = stored.match(new SearchTerm() {
                            private static final long serialVersionUID = 1L;

                            @Override
                            public boolean match(Message msg) {
                                StoredMessage.UidAwareMimeMessage m = (StoredMessage.UidAwareMimeMessage) msg;
                                return m.getMessageNumber() == expectedMsn
                                        && !m.isLastMessage()
                                        && m.isLastUid();
                            }
                        }, expectedMsn, false, true);
                        assertThat(matched).isTrue();
                    }
                },
                () -> {
                    for (int i = 101; i <= 150; i++) {
                        int expectedMsn = i;
                        boolean matched = stored.match(new SearchTerm() {
                            private static final long serialVersionUID = 1L;

                            @Override
                            public boolean match(Message msg) {
                                StoredMessage.UidAwareMimeMessage m = (StoredMessage.UidAwareMimeMessage) msg;
                                return m.getMessageNumber() == expectedMsn
                                        && m.isLastMessage()
                                        && !m.isLastUid();
                            }
                        }, expectedMsn, true, false);
                        assertThat(matched).isTrue();
                    }
                }
        );
    }
}
