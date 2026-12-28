package com.icegreen.greenmail.test;

import com.icegreen.greenmail.base.GreenMailOperations;
import com.icegreen.greenmail.server.AbstractServer;
import com.icegreen.greenmail.util.GreenMailUtil;
import com.icegreen.greenmail.util.Retriever;
import com.icegreen.greenmail.util.UserUtil;
import jakarta.mail.Address;
import jakarta.mail.Message;
import jakarta.mail.MessagingException;
import jakarta.mail.Part;
import jakarta.mail.Session;
import jakarta.mail.Transport;
import jakarta.mail.internet.InternetAddress;
import jakarta.mail.internet.MimeBodyPart;
import jakarta.mail.internet.MimeMessage;
import jakarta.mail.internet.MimeMultipart;

import java.io.UnsupportedEncodingException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Properties;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Shared Jakarta Mail, {@link Retriever}, STARTTLS session, and {@link MimeMessage} test helpers.
 */
public final class MailTestSupport {

    private static final MultiRecipientFixture DEFAULT_MULTI_RECIPIENT_FIXTURE = new MultiRecipientFixture(
        new InternetAddress[]{
            internetAddress("to1@localhost", "To 1"),
            internetAddress("to2@localhost", "To 2")
        },
        new InternetAddress[]{
            internetAddress("cc1@localhost", "Cc 1"),
            internetAddress("cc2@localhost", "Cc 2")
        },
        new InternetAddress[]{
            internetAddress("bcc1@localhost", "Bcc 1"),
            internetAddress("bcc2@localhost", "Bcc 2")
        },
        internetAddress("from@localhost", "From")
    );

    private MailTestSupport() {
    }

    @FunctionalInterface
    public interface ThrowingConsumer<T, E extends Exception> {
        void accept(T value) throws E;
    }

    /**
     * Retrieves all messages for {@code account} (using {@code account} as password) from {@code server},
     * invokes {@code consumer} while the underlying {@link Retriever} store is open, and closes it afterwards.
     */
    public static <E extends Exception> void withRetrievedMessages(
            AbstractServer server, String account, ThrowingConsumer<Message[], E> consumer) throws E {
        withRetrievedMessages(server, account, account, consumer);
    }

    /**
     * Retrieves all messages for {@code account} from {@code server}, invokes {@code consumer}
     * while the underlying {@link Retriever} store is open, and closes it afterwards.
     */
    public static <E extends Exception> void withRetrievedMessages(
            AbstractServer server, String account, String password, ThrowingConsumer<Message[], E> consumer) throws E {
        try (Retriever retriever = new Retriever(server)) {
            consumer.accept(retriever.getMessages(account, password));
        }
    }

    /**
     * Retrieves messages for {@code account} (using {@code account} as password) from {@code server},
     * asserts that exactly one message was returned, and invokes {@code consumer} while the store is open.
     */
    public static <E extends Exception> void withSingleRetrievedMessage(
            AbstractServer server, String account, ThrowingConsumer<Message, E> consumer) throws E {
        withSingleRetrievedMessage(server, account, account, consumer);
    }

    /**
     * Retrieves messages for {@code account} from {@code server}, asserts that exactly one message
     * was returned, and invokes {@code consumer} while the store is open.
     */
    public static <E extends Exception> void withSingleRetrievedMessage(
            AbstractServer server, String account, String password, ThrowingConsumer<Message, E> consumer) throws E {
        withRetrievedMessages(server, account, password, messages -> {
            assertThat(messages).hasSize(1);
            consumer.accept(messages[0]);
        });
    }

    /**
     * Creates a Jakarta Mail {@link Session} requiring STARTTLS against {@code server}, trusting
     * GreenMail's test certificate and reading host/port from the running server instance.
     */
    public static Session createStartTlsSession(AbstractServer server) {
        String protocol = server.getProtocol();
        Properties props = new Properties();
        props.setProperty("mail." + protocol + ".host", server.getBindTo());
        props.setProperty("mail." + protocol + ".port", String.valueOf(server.getPort()));
        props.setProperty("mail." + protocol + ".starttls.enable", "true");
        props.setProperty("mail." + protocol + ".starttls.required", "true");
        props.setProperty("mail." + protocol + ".ssl.trust", "*");
        props.setProperty("mail." + protocol + ".ssl.checkserveridentity", "false");
        return Session.getInstance(props);
    }

    /**
     * Creates an {@link InternetAddress} with a personal name, wrapping {@link UnsupportedEncodingException}.
     */
    public static InternetAddress internetAddress(String address, String personal) {
        try {
            return new InternetAddress(address, personal);
        } catch (UnsupportedEncodingException e) {
            throw new IllegalArgumentException(
                "Cannot create internet address for <" + address + "> and personal <" + personal + ">", e);
        }
    }

    /**
     * Casts an {@link Address} array to {@link InternetAddress}es, preserving {@code null}.
     */
    public static InternetAddress[] toInternetAddresses(Address[] addresses) {
        if (addresses == null) {
            return null;
        }
        InternetAddress[] result = new InternetAddress[addresses.length];
        for (int i = 0; i < addresses.length; i++) {
            result[i] = (InternetAddress) addresses[i];
        }
        return result;
    }

    /**
     * Returns the default TO/CC/BCC/FROM multi-recipient test fixture.
     */
    public static MultiRecipientFixture defaultMultiRecipientFixture() {
        return DEFAULT_MULTI_RECIPIENT_FIXTURE;
    }

    /**
     * Builds and sends a {@code multipart/mixed} message containing a text body part and the given attachments.
     */
    public static void sendMultipartMessageWithAttachments(
            Session session, String from, String to, String subject, String bodyText,
            AttachmentSpec... attachments) throws MessagingException {
        MimeMessage message = new MimeMessage(session);
        message.setFrom(new InternetAddress(from));
        message.setRecipient(Message.RecipientType.TO, new InternetAddress(to));
        message.setSubject(subject);

        MimeBodyPart textPart = new MimeBodyPart();
        textPart.setText(bodyText);

        MimeMultipart multipart = new MimeMultipart();
        multipart.addBodyPart(textPart);
        for (AttachmentSpec attachment : attachments) {
            MimeBodyPart attachmentPart = new MimeBodyPart();
            attachmentPart.setContent(attachment.content, attachment.contentType);
            attachmentPart.setDisposition(Part.ATTACHMENT);
            attachmentPart.setFileName(attachment.fileName);
            multipart.addBodyPart(attachmentPart);
        }
        message.setContent(multipart);

        Transport.send(message);
    }

    /**
     * Specification for a MIME attachment part sent by {@link #sendMultipartMessageWithAttachments}.
     */
    public static final class AttachmentSpec {
        private final String fileName;
        private final String contentType;
        private final Object content;

        private AttachmentSpec(String fileName, String contentType, Object content) {
            this.fileName = fileName;
            this.contentType = contentType;
            this.content = content;
        }

        public static AttachmentSpec of(String fileName, String contentType, Object content) {
            return new AttachmentSpec(fileName, contentType, content);
        }
    }

    /**
     * Shared fixture for tests sending a message to TO, CC, and BCC recipients and verifying delivery
     * over both POP3 and IMAP.
     */
    public static final class MultiRecipientFixture {
        private final InternetAddress[] toAddresses;
        private final InternetAddress[] ccAddresses;
        private final InternetAddress[] bccAddresses;
        private final InternetAddress fromAddress;
        private final List<InternetAddress> allRecipients;

        private MultiRecipientFixture(InternetAddress[] toAddresses, InternetAddress[] ccAddresses,
                                      InternetAddress[] bccAddresses, InternetAddress fromAddress) {
            this.toAddresses = toAddresses;
            this.ccAddresses = ccAddresses;
            this.bccAddresses = bccAddresses;
            this.fromAddress = fromAddress;
            List<InternetAddress> combined = new ArrayList<>(
                toAddresses.length + ccAddresses.length + bccAddresses.length);
            Collections.addAll(combined, toAddresses);
            Collections.addAll(combined, ccAddresses);
            Collections.addAll(combined, bccAddresses);
            this.allRecipients = Collections.unmodifiableList(combined);
        }

        public InternetAddress[] toAddresses() {
            return toAddresses.clone();
        }

        public InternetAddress[] ccAddresses() {
            return ccAddresses.clone();
        }

        public InternetAddress[] bccAddresses() {
            return bccAddresses.clone();
        }

        public InternetAddress fromAddress() {
            return fromAddress;
        }

        public void createUsers(GreenMailOperations greenMail) {
            UserUtil.createUsers(greenMail, toAddresses);
            UserUtil.createUsers(greenMail, ccAddresses);
            UserUtil.createUsers(greenMail, bccAddresses);
        }

        public MimeMessage createMessage(Session session) throws MessagingException {
            MimeMessage msg = new MimeMessage(session);
            msg.setRecipients(Message.RecipientType.TO, toAddresses);
            msg.setRecipients(Message.RecipientType.CC, ccAddresses);
            msg.setRecipients(Message.RecipientType.BCC, bccAddresses);
            msg.setFrom(fromAddress);
            msg.setSubject("Subject");
            msg.setText("text");
            return msg;
        }

        public void sendAndWait(GreenMailOperations greenMail, MimeMessage msg) {
            GreenMailUtil.sendMimeMessage(msg);
            assertThat(greenMail.waitForIncomingEmail(5000, allRecipients.size())).isTrue();
        }

        public <E extends Exception> void forEachRecipientOnPop3AndImap(
                GreenMailOperations greenMail, ThrowingConsumer<Message, E> check) throws E {
            for (InternetAddress recipient : allRecipients) {
                String login = recipient.getAddress();
                withSingleRetrievedMessage(greenMail.getPop3(), login, check);
                withSingleRetrievedMessage(greenMail.getImap(), login, check);
            }
        }
    }
}
