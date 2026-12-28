package com.icegreen.greenmail.util;

import com.icegreen.greenmail.imap.ImapConstants;
import com.icegreen.greenmail.imap.ImapServer;
import com.icegreen.greenmail.junit.GreenMailRule;
import com.icegreen.greenmail.store.FolderException;
import com.icegreen.greenmail.user.GreenMailUser;
import jakarta.mail.Folder;
import jakarta.mail.Message;
import jakarta.mail.MessagingException;
import org.eclipse.angus.mail.iap.Response;
import org.eclipse.angus.mail.imap.IMAPFolder;
import org.eclipse.angus.mail.imap.IMAPStore;
import org.eclipse.angus.mail.imap.protocol.BODY;
import org.eclipse.angus.mail.imap.protocol.FetchResponse;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

public class PreLoadEmailsTest {
    @Rule
    public final GreenMailRule greenMail = new GreenMailRule(ServerSetupTest.SMTP_IMAP);
    @Rule
    public final TemporaryFolder temporaryFolder = new TemporaryFolder();

    @Test
    public void testPreloadFromDirectory() throws IOException, MessagingException, FolderException {
        /* Expected structure:
            preload
            ├── bar@localhost
            │   └── INBOX
            │       └── test-5.eml
            ├── foo-bar@localhost
            │   └── INBOX # Auto-created
            ├── drafts@localhost
            |   ├── Drafts
            │   └── INBOX # Auto-created
            └── foo@localhost
                ├── Drafts
                │   └── draft.eml
                └── INBOX
                    ├── f1
                    │   ├── f2
                    │   │   ├── test-3.eml
                    │   │   └── test-4.eml
                    │   └── test-2.eml
                    └── test-1.eml
         */
        final GreenMailUser existingUser = greenMail.setUser("bar@localhost", "bar@localhost", "bar");
        final var preloadDirectory = Optional.ofNullable(
                getClass().getClassLoader().getResource("preload"))
            .map(resource -> {
                try {
                    return Paths.get(resource.toURI());
                } catch (final URISyntaxException e) {
                    throw new IllegalStateException(
                        "Invalid preload resource URL: " + resource, e);
                }
            })
            .orElseThrow(() ->
                new IllegalStateException("Missing test resource directory: preload"));
        greenMail.loadEmails(preloadDirectory);
        final ImapServer imap = greenMail.getImap();
        try (IMAPStore store = imap.createStore()) {
            store.connect("foo@localhost", "foo@localhost");

            try (Folder inbox = store.getFolder(ImapConstants.INBOX_NAME)) {
                inbox.open(Folder.READ_ONLY);
                final Message[] messages = inbox.getMessages();
                assertThat(messages).hasSize(1);
                assertThat(messages[0].getSubject()).isEqualTo("test-1");

                try (Folder f1 = inbox.getFolder("f1")) {
                    f1.open(Folder.READ_ONLY);
                    final Message[] f1Messages = f1.getMessages();
                    assertThat(f1Messages).hasSize(1);
                    assertThat(f1Messages[0].getSubject()).isEqualTo("test-2");

                    try (Folder f2 = f1.getFolder("f2")) {
                        f2.open(Folder.READ_ONLY);
                        final Message[] f2Messages = f2.getMessages();
                        assertThat(f2Messages).hasSize(2);
                        assertThat(List.of(f2Messages[0].getSubject(), f2Messages[1].getSubject()))
                            .containsExactlyInAnyOrder("test-3", "test-4");
                    }
                }
            }
            try (Folder inbox = store.getFolder("Drafts")) {
                inbox.open(Folder.READ_ONLY);
                final Message[] messages = inbox.getMessages();
                assertThat(messages).hasSize(1);
                assertThat(messages[0].getSubject()).isEqualTo("Draft-1");
            }
        }

        // Empty folder for user 'foo-bar'
        try (IMAPStore store = imap.createStore()) {
            store.connect("foo-bar@localhost", "foo-bar@localhost");
            try (Folder inbox = store.getFolder(ImapConstants.INBOX_NAME)) {
                inbox.open(Folder.READ_ONLY);
                assertThat(inbox.getMessages()).isEmpty();
            }
        }

        // Only Drafts folder
        try (IMAPStore store = imap.createStore()) {
            store.connect("drafts@localhost", "drafts@localhost");
            try (Folder inbox = store.getFolder(ImapConstants.INBOX_NAME)) { // Auto-created
                inbox.open(Folder.READ_ONLY);
                assertThat(inbox.getMessages()).isEmpty();
            }
            try (Folder drafts = store.getFolder("Drafts")) { // From filesystem structure
                drafts.open(Folder.READ_ONLY);
                assertThat(drafts.getMessages()).isEmpty();
            }
        }

        // Pre-created user 'bar'
        try (IMAPStore store = imap.createStore()) {
            store.connect(existingUser.getLogin(), existingUser.getPassword());
            try (Folder inbox = store.getFolder(ImapConstants.INBOX_NAME)) {
                inbox.open(Folder.READ_ONLY);
                final Message[] messages = inbox.getMessages();
                assertThat(messages).hasSize(1);
                assertThat(messages[0].getSubject()).isEqualTo("test-5");
            }
        }
    }

    @Test
    public void testPreloadPreservesRawUtf8HeaderOctetsInImapFetch()
        throws IOException, MessagingException, FolderException {
        Path inboxDir = temporaryFolder.getRoot().toPath()
            .resolve("user@localhost")
            .resolve(ImapConstants.INBOX_NAME);
        Files.createDirectories(inboxDir);

        String rawHeaders =
            "From: sender@example.com\r\n" +
            "To: test@\u0420aypal.com\r\n" +
            "Subject: ümläut\r\n" +
            "Message-ID: <utf8-test@example.com>\r\n" +
            "MIME-Version: 1.0\r\n" +
            "Content-Type: text/plain; charset=UTF-8\r\n";
        byte[] rawEml = (rawHeaders + "\r\nBody\r\n").getBytes(StandardCharsets.UTF_8);
        Files.write(inboxDir.resolve("utf8.eml"), rawEml);

        greenMail.loadEmails(temporaryFolder.getRoot().toPath());

        final ImapServer imap = greenMail.getImap();
        try (IMAPStore store = imap.createStore()) {
            store.connect("user@localhost", "user@localhost");
            try (IMAPFolder inbox = (IMAPFolder) store.getFolder(ImapConstants.INBOX_NAME)) {
                inbox.open(Folder.READ_ONLY);

                assertThat(fetchBodySectionBytes(inbox, "BODY.PEEK[HEADER.FIELDS (TO SUBJECT)]"))
                    .isEqualTo(("To: test@\u0420aypal.com\r\nSubject: ümläut\r\n\r\n")
                        .getBytes(StandardCharsets.UTF_8));
                assertThat(fetchBodySectionBytes(inbox, "BODY.PEEK[HEADER]"))
                    .isEqualTo((rawHeaders + "\r\n").getBytes(StandardCharsets.UTF_8));
                assertThat(fetchBodySectionBytes(inbox, "BODY.PEEK[]"))
                    .isEqualTo(rawEml);
            }
        }
    }

    private static byte[] fetchBodySectionBytes(IMAPFolder folder, String section) throws MessagingException {
        Response[] responses = (Response[]) folder.doCommand(
            protocol -> protocol.command("FETCH 1 (" + section + ")", null));
        assertThat(responses).isNotEmpty();
        assertThat(responses[responses.length - 1].isOK()).isTrue();
        FetchResponse fetchResponse = (FetchResponse) responses[0];
        BODY body = fetchResponse.getItem(BODY.class);
        assertThat(body).isNotNull();
        return body.getByteArray().getNewBytes();
    }
}
