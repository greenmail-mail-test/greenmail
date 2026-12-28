package com.icegreen.greenmail.imap;

import com.icegreen.greenmail.junit.GreenMailRule;
import com.icegreen.greenmail.store.MailFolder;
import com.icegreen.greenmail.user.GreenMailUser;
import com.icegreen.greenmail.util.ServerSetupTest;
import org.eclipse.angus.mail.imap.IMAPFolder;
import org.eclipse.angus.mail.imap.SortTerm;
import org.junit.Rule;
import org.junit.Test;

import jakarta.mail.*;
import jakarta.mail.internet.MimeMessage;
import jakarta.mail.search.*;

import static org.assertj.core.api.Assertions.*;

/**
 * Created on 10/03/2016.
 *
 * @author Reda.Housni-Alaoui
 */
public class ImapSortTest {

    @Rule
    public final GreenMailRule greenMail = new GreenMailRule(ServerSetupTest.IMAP);

    @Test
    public void testSort() throws Exception {
        GreenMailUser user = greenMail.setUser("to1@localhost", "pwd");
        assertThat(greenMail.getImap()).isNotNull();

        MailFolder folder = greenMail.getManagers().getImapHostManager().getFolder(user, "INBOX");
        Flags fooFlags = new Flags();
        fooFlags.add("foo");
        ImapSearchTestSupport.storeSortTestMessages(greenMail.getImap().createSession(), folder, fooFlags);

        try (final Store store = greenMail.getImap().createStore()) {
            store.connect("to1@localhost", "pwd");
            IMAPFolder imapFolder = (IMAPFolder) store.getFolder("INBOX");
            imapFolder.open(Folder.READ_WRITE);

            Message[] imapMessages = imapFolder.getMessages();
            assertThat(null != imapMessages && imapMessages.length == 2).isTrue();
            Message m0 = imapMessages[0];
            Message m1 = imapMessages[1];
            assertThat(m0.getFlags().contains(Flags.Flag.ANSWERED)).isTrue();

            imapMessages = imapFolder.getSortedMessages(new SortTerm[]{SortTerm.TO});
            assertThat(imapMessages).hasSize(2);
            assertThat(m0).isSameAs(imapMessages[0]);
            assertThat(m1).isSameAs(imapMessages[1]);

            imapMessages = imapFolder.getSortedMessages(new SortTerm[]{SortTerm.REVERSE, SortTerm.TO});
            assertThat(imapMessages).hasSize(2);
            assertThat(m1).isSameAs(imapMessages[0]);
            assertThat(m0).isSameAs(imapMessages[1]);

            imapMessages = imapFolder.getSortedMessages(new SortTerm[]{SortTerm.TO}, new FlagTerm(new Flags(Flags.Flag.ANSWERED), true));
            assertThat(imapMessages).hasSize(1);
            assertThat(m0).isSameAs(imapMessages[0]);

        }
    }

    @Test
    public void testSortBySubjectBaseSubject() throws Exception {
        GreenMailUser user = greenMail.setUser("to2@localhost", "pwd");
        MailFolder folder = greenMail.getManagers().getImapHostManager().getFolder(user, "INBOX");
        Session session = greenMail.getImap().createSession();

        MimeMessage msgA = new MimeMessage(session);
        msgA.setSubject("Subject A");
        msgA.setText("content");
        folder.store(msgA);

        MimeMessage msgB = new MimeMessage(session);
        msgB.setSubject("Re: Subject B");
        msgB.setText("content");
        folder.store(msgB);

        MimeMessage msgC = new MimeMessage(session);
        msgC.setSubject("[fwd: Subject C]");
        msgC.setText("content");
        folder.store(msgC);

        MimeMessage msgD = new MimeMessage(session);
        msgD.setSubject("Subject D (fwd)");
        msgD.setText("content");
        folder.store(msgD);

        MimeMessage msgE = new MimeMessage(session);
        msgE.setSubject("[list] Fwd: Subject E");
        msgE.setText("content");
        folder.store(msgE);

        try (final Store store = greenMail.getImap().createStore()) {
            store.connect("to2@localhost", "pwd");
            IMAPFolder imapFolder = (IMAPFolder) store.getFolder("INBOX");
            imapFolder.open(Folder.READ_WRITE);

            Message[] imapMessages = imapFolder.getSortedMessages(new SortTerm[]{SortTerm.SUBJECT});
            assertThat(imapMessages).hasSize(5);

            assertThat(imapMessages[0].getSubject()).isEqualTo("Subject A");
            assertThat(imapMessages[1].getSubject()).isEqualTo("Re: Subject B");
            assertThat(imapMessages[2].getSubject()).isEqualTo("[fwd: Subject C]");
            assertThat(imapMessages[3].getSubject()).isEqualTo("Subject D (fwd)");
            assertThat(imapMessages[4].getSubject()).isEqualTo("[list] Fwd: Subject E");
        }
    }

    @Test
    public void testSortByWholeMessageSize() throws Exception {
        GreenMailUser user = greenMail.setUser("to3@localhost", "pwd");
        MailFolder folder = greenMail.getManagers().getImapHostManager().getFolder(user, "INBOX");
        Session session = greenMail.getImap().createSession();

        MimeMessage largerHeaders = new MimeMessage(session);
        largerHeaders.setSubject("larger headers");
        largerHeaders.setText("x");
        largerHeaders.setHeader("X-Padding", "x".repeat(200));
        folder.store(largerHeaders);

        MimeMessage largerBody = new MimeMessage(session);
        largerBody.setSubject("larger body");
        largerBody.setText("0123456789");
        folder.store(largerBody);

        try (final Store store = greenMail.getImap().createStore()) {
            store.connect("to3@localhost", "pwd");
            IMAPFolder imapFolder = (IMAPFolder) store.getFolder("INBOX");
            imapFolder.open(Folder.READ_WRITE);

            Message[] sortedMessages = imapFolder.getSortedMessages(new SortTerm[]{SortTerm.SIZE});
            assertThat(sortedMessages).hasSize(2);
            assertThat(sortedMessages[0].getSubject()).isEqualTo("larger body");
            assertThat(sortedMessages[1].getSubject()).isEqualTo("larger headers");
        }
    }
}
