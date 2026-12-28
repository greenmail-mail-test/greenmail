package com.icegreen.greenmail.imap;

import com.icegreen.greenmail.junit.GreenMailRule;
import com.icegreen.greenmail.test.MailTestSupport;
import com.icegreen.greenmail.util.ServerSetupTest;
import jakarta.mail.Folder;
import jakarta.mail.Session;
import jakarta.mail.Store;
import org.junit.Rule;
import org.junit.Test;

import static org.assertj.core.api.Assertions.assertThat;

public class ImapStartTlsIT {
    @Rule
    public final GreenMailRule greenMail = new GreenMailRule(ServerSetupTest.IMAP);

    @Test
    public void testStartTls() throws Exception {
        greenMail.setUser("foo@localhost", "foo@localhost", "password");

        Session session = MailTestSupport.createStartTlsSession(greenMail.getImap());

        try (final Store store = session.getStore("imap")) {
            store.connect("foo@localhost", "password");
            try (Folder folder = store.getFolder("INBOX")) {
                folder.open(Folder.READ_ONLY);
                assertThat(folder.exists()).isTrue();
            }
        }
    }
}
