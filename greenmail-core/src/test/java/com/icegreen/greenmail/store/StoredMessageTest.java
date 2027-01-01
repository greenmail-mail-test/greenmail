package com.icegreen.greenmail.store;

import com.icegreen.greenmail.imap.ImapHostManager;
import com.icegreen.greenmail.imap.ImapHostManagerImpl;
import com.icegreen.greenmail.test.ConcurrencyTestSupport;
import com.icegreen.greenmail.user.UserManager;
import jakarta.mail.Flags;
import jakarta.mail.Message;
import jakarta.mail.MessagingException;
import jakarta.mail.Session;
import jakarta.mail.internet.MimeMessage;
import jakarta.mail.search.SearchTerm;
import org.junit.Test;

import java.nio.charset.StandardCharsets;
import java.util.Date;
import java.util.Properties;

import static com.icegreen.greenmail.store.StoreTestSupport.mimeMessage;
import static com.icegreen.greenmail.store.StoreTestSupport.rawMimeMessage;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Unit tests for {@link StoredMessage} and {@link StoredMessage.UidAwareMimeMessage}.
 */
public class StoredMessageTest {
    private static final String CUSTOM_MESSAGE_ID = "<custom@example.com>";

    private static MimeMessage unsavedMessage() throws Exception {
        MimeMessage message = new MimeMessage(Session.getInstance(new Properties()));
        message.setFrom("sender@example.com");
        message.setText("hello");
        return message;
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

    @Test
    public void preservesCustomIdDuringDelivery() throws Exception {
        ImapHostManager hostManager = new ImapHostManagerImpl(new InMemoryStore());
        UserManager userManager = new UserManager(hostManager);
        MimeMessage message = unsavedMessage();
        message.setHeader("Message-ID", CUSTOM_MESSAGE_ID);

        userManager.createUser("recipient@example.com", "recipient@example.com", "password").deliver(message);

        assertThat(hostManager.getAllMessages()).hasSize(1);
        assertThat(hostManager.getAllMessages().get(0).getMimeMessage().getMessageID()).isEqualTo(CUSTOM_MESSAGE_ID);
    }

    @Test
    public void preservesCustomIdAcrossDeliveries() throws Exception {
        ImapHostManager hostManager = new ImapHostManagerImpl(new InMemoryStore());
        UserManager userManager = new UserManager(hostManager);
        MimeMessage message = unsavedMessage();
        message.setHeader("Message-ID", CUSTOM_MESSAGE_ID);

        userManager.createUser("first@example.com", "first@example.com", "password").deliver(message);
        userManager.createUser("second@example.com", "second@example.com", "password").deliver(message);

        assertThat(message.getMessageID()).isEqualTo(CUSTOM_MESSAGE_ID);
        assertThat(hostManager.getAllMessages()).hasSize(2);
        for (StoredMessage stored : hostManager.getAllMessages()) {
            assertThat(stored.getMimeMessage().getMessageID()).isEqualTo(CUSTOM_MESSAGE_ID);
        }
    }

    @Test
    public void preservesCustomIdInEnvelope() throws Exception {
        MimeMessage message = unsavedMessage();
        message.setHeader("Message-ID", CUSTOM_MESSAGE_ID);
        StoredMessage stored = new StoredMessage(message, new Date(), 1);
        assertThat(stored.getAttributes().getEnvelope()).endsWith("\"" + CUSTOM_MESSAGE_ID + "\")");
    }

    @Test
    public void generatesIdWhenAbsent() throws Exception {
        StoredMessage stored = new StoredMessage(unsavedMessage(), new Date(), 1);
        String id = stored.getMimeMessage().getMessageID();
        assertThat(id).isNotNull();
        assertThat(stored.getAttributes().getEnvelope()).endsWith("\"" + id + "\")");
    }

    @Test
    public void preservesSavedId() throws Exception {
        MimeMessage message = unsavedMessage();
        message.saveChanges();
        String id = message.getMessageID();
        StoredMessage stored = new StoredMessage(message, new Date(), 1);
        assertThat(stored.getMimeMessage().getMessageID()).isEqualTo(id);
    }

    @Test
    public void preservesReceivedId() throws Exception {
        MimeMessage message = mimeMessage(
                "Message-ID: " + CUSTOM_MESSAGE_ID + "\r\nFrom: sender@example.com\r\n\r\nhello",
                StandardCharsets.US_ASCII);
        StoredMessage stored = new StoredMessage(message, new Date(), 1);
        assertThat(stored.getMimeMessage().getMessageID()).isEqualTo(CUSTOM_MESSAGE_ID);
    }

    @Test
    public void retainsContentAndMetadata() throws Exception {
        MimeMessage message = unsavedMessage();
        message.setHeader("Message-ID", CUSTOM_MESSAGE_ID);
        Date received = new Date(123456789L);
        StoredMessage stored = new StoredMessage(message, received, 42);
        assertThat(stored.getMimeMessage().getContent().toString().trim()).isEqualTo("hello");
        assertThat(stored.getMimeMessage().getReceivedDate()).isEqualTo(received);
        assertThat(stored.getUid()).isEqualTo(42);
        assertThat(stored.getMimeMessage().getFrom()[0].toString()).isEqualTo("sender@example.com");
    }
}
