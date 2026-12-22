package com.icegreen.greenmail.imap;

import com.icegreen.greenmail.junit.GreenMailRule;
import com.icegreen.greenmail.util.ServerSetupTest;
import jakarta.mail.Folder;
import jakarta.mail.Session;
import jakarta.mail.Store;
import org.junit.Rule;
import org.junit.Test;

import java.util.Properties;

import static org.assertj.core.api.Assertions.assertThat;

public class ImapStartTlsIT {
    @Rule
    public final GreenMailRule greenMail = new GreenMailRule(ServerSetupTest.IMAP);

    @Test
    public void testStartTls() throws Exception {
        greenMail.setUser("foo@localhost", "foo@localhost", "password");

        Properties props = new Properties();
        props.setProperty("mail.imap.host", "127.0.0.1");
        props.setProperty("mail.imap.port", String.valueOf(greenMail.getImap().getPort()));
        props.setProperty("mail.imap.starttls.enable", "true");
        props.setProperty("mail.imap.starttls.required", "true");
        props.setProperty("mail.imap.ssl.trust", "*");
        props.setProperty("mail.imap.ssl.checkserveridentity", "false");

        Session session = Session.getInstance(props);

        try (final  Store store = session.getStore("imap")) {
            store.connect("foo@localhost", "password");
            Folder folder = store.getFolder("INBOX");
            folder.open(Folder.READ_ONLY);
            assertThat(folder.exists()).isTrue();
            folder.close(false);
        }
    }
}
