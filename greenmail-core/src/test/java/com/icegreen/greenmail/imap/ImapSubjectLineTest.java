/*
 * Copyright (c) 2014 Wael Chatila / Icegreen Technologies. All Rights Reserved.
 * This software is released under the Apache license 2.0
 */
package com.icegreen.greenmail.imap;

import com.icegreen.greenmail.junit.GreenMailRule;
import com.icegreen.greenmail.store.MailFolder;
import com.icegreen.greenmail.user.GreenMailUser;
import com.icegreen.greenmail.util.ServerSetupTest;
import org.junit.Rule;
import org.junit.Test;

import jakarta.mail.Folder;
import jakarta.mail.Message;
import jakarta.mail.Store;

import static org.assertj.core.api.Assertions.assertThat;

public class ImapSubjectLineTest {

    @Rule
    public final GreenMailRule greenMail = new GreenMailRule(ServerSetupTest.IMAP);

    @Test
    public void testLongSubjectLine() throws Exception {
        String longSubjectLine = "test subject line jumped over the lazy lorem ipsum looking dog, after which the subject line became long enough to trigger some folding.               it was a dark and stormy night, after all.  pretty sure the initial trigger " +
                "for this test case did not have a subject line longer than 1000 chars, but there you go.  not sure what exactly what wouldve caused the folding, but maybe it happened on a somewhat shorter subject line.  whatever.";

        testSubject(longSubjectLine);
    }

    @Test
    public void testSubjectWithEmbeddedSpaces() throws Exception {
        String subjectWithEmbeddedSpaces = "test subject line jumped over the lazy lorem ipsum looking dog, after which the subject line became long enough to trigger some folding.               it was a dark and stormy night, after all.  pretty sure the initial trigger " +
                "for this test case did not have a subject line longer than 1000 chars, but there you go.  not sure what exactly what would've caused the folding, but maybe it happened on a somewhat shorter subject line.  whatever.";

        testSubject(subjectWithEmbeddedSpaces);
    }

    @Test
    public void testSubjectWithSingleQuote() throws Exception {
        String subjectWithSingleQuote = "This is'nt a bad subject";

        testSubject(subjectWithSingleQuote);
    }

    @Test
    public void testSubjectWithDoubleQuote() throws Exception {
        String subjectWithDoubleQuote = "This is\"nt a bad subject";

        testSubject(subjectWithDoubleQuote);
    }

    @Test
    public void testSubjectWithTabCharacter() throws Exception {
        String subjectWithTabCharacter = "The tab\t was there.";

        testSubject(subjectWithTabCharacter);
    }

    @Test
    public void testSubjectWithBackslashCharacter() throws Exception {
        String subjectWithBackslashCharacter = "With \\back slash.";

        testSubject(subjectWithBackslashCharacter);
    }

    private void testSubject(String subject) throws Exception {
        GreenMailUser user = greenMail.setUser("to1@localhost", "pwd");
        assertThat(greenMail.getImap()).isNotNull();

        MailFolder folder = greenMail.getManagers().getImapHostManager().getFolder(user, "INBOX");
        ImapSearchTestSupport.storeMessageWithStandardRecipients(
            greenMail.getImap().createSession(), folder, subject, "content");

        try (final Store store = greenMail.getImap().createStore()) {
            store.connect("to1@localhost", "pwd");
            Folder imapFolder = store.getFolder("INBOX");
            imapFolder.open(Folder.READ_ONLY);

            Message[] imapMessages = imapFolder.getMessages();
            assertThat(imapMessages).hasSize(1);
            Message imapMessage = imapMessages[0];
            assertThat(imapMessage.getSubject().replaceAll("\\s+", "")).isEqualTo(subject.replaceAll("\\s+", ""));
        }
    }
}
