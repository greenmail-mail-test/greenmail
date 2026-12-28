package com.icegreen.greenmail.util;

import org.junit.Test;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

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
        assertThatThrownBy(() -> {
            try (Retriever ignored = new Retriever(greenMail.getSmtp())) {
                // Expected to fail in constructor
            }
        }).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> {
            try (Retriever ignored = new Retriever(greenMail.getSmtps())) {
                // Expected to fail in constructor
            }
        }).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    public void testConstructorWithNullArg() {
        assertThatThrownBy(() -> {
            try (Retriever ignored = new Retriever(null)) {
                // Expected to fail in constructor
            }
        }).isInstanceOf(IllegalArgumentException.class);
    }
}
