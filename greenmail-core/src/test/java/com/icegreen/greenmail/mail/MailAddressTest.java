package com.icegreen.greenmail.mail;

import org.junit.Test;

import static org.assertj.core.api.Assertions.assertThat;

public class MailAddressTest {
    @Test
    public void testHashCodeIgnoresCaseLikeEquals() {
        // equalsIgnoreCase treats the dotless ı as I, while String.toLowerCase does not
        MailAddress a = new MailAddress("I@localhost");
        MailAddress b = new MailAddress("ı@localhost");

        assertThat(a).isEqualTo(b).hasSameHashCodeAs(b);
    }
}
