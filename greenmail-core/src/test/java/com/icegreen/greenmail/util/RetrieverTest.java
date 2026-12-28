package com.icegreen.greenmail.util;

import org.junit.Test;

import static org.assertj.core.api.Assertions.fail;

public class RetrieverTest {
    @Test
    public void testCreateRetriever() {
        GreenMail greenMail = new GreenMail(ServerSetupTest.ALL);
        try (
            Retriever imap = new Retriever(greenMail.getImap());
            Retriever imaps = new Retriever(greenMail.getImaps());
            Retriever pop3 = new Retriever(greenMail.getPop3());
            Retriever pop3s = new Retriever(greenMail.getPop3s())
        ) { /* Auto-close retrievers */ }
        try (Retriever r = new Retriever(greenMail.getSmtp())) {
            fail("Expected IAE");
        } catch (IllegalArgumentException e) {
            // expected
        }
        try (Retriever r = new Retriever(greenMail.getSmtps())) {
            fail("Expected IAE");
        } catch (IllegalArgumentException e) {
            // expected
        }
    }

    @Test(expected = IllegalArgumentException.class)
    public void testConstructorWithNullArg() {
        try (Retriever retriever = new Retriever(null)) {
            // Nothing
        }
    }
}
