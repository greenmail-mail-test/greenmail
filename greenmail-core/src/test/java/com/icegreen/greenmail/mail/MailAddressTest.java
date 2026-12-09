package com.icegreen.greenmail.mail;

import org.junit.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

public class MailAddressTest {
    @Test
    public void testStandardAddress() {
        MailAddress address = new MailAddress("user@example.com");

        assertThat(address.getEmail()).isEqualTo("user@example.com");
        assertThat(address.getUser()).isEqualTo("user");
        assertThat(address.getHost()).isEqualTo("example.com");
        assertThat(address.toString()).isEqualTo("user@example.com");
    }

    @Test
    public void testQuotedLocalPartWithAtSign() {
        MailAddress address = new MailAddress("\"a@b\"@example.com");

        assertThat(address.getEmail()).isEqualTo("\"a@b\"@example.com");
        assertThat(address.getUser()).isEqualTo("\"a@b\"");
        assertThat(address.getHost()).isEqualTo("example.com");
    }

    @Test
    public void testAddressWithoutAtSign() {
        MailAddress address = new MailAddress("postmaster");

        assertThat(address.getEmail()).isEqualTo("postmaster");
        assertThat(address.getUser()).isEqualTo("postmaster");
        assertThat(address.getHost()).isEmpty();
    }

    @Test
    public void testEmptyAddress() {
        MailAddress address = new MailAddress("");

        assertThat(address.getEmail()).isEmpty();
        assertThat(address.getUser()).isEmpty();
        assertThat(address.getHost()).isEmpty();
    }

    @Test
    public void testRfc2047EncodedAddress() {
        MailAddress address = new MailAddress("=?UTF-8?Q?j=C3=B6rg?=@example.com");

        assertThat(address.getEmail()).isEqualTo("jörg@example.com");
        assertThat(address.getUser()).isEqualTo("jörg");
        assertThat(address.getHost()).isEqualTo("example.com");
    }

    @Test
    public void testNullAddressThrowsNullPointerException() {
        assertThatThrownBy(() -> new MailAddress(null))
            .isInstanceOf(NullPointerException.class)
            .hasMessage("Mail address must not be null");
    }

    @Test
    public void testEqualsAndHashCode() {
        MailAddress lower = new MailAddress("user@example.com");
        MailAddress mixed = new MailAddress("User@Example.COM");
        MailAddress other = new MailAddress("other@example.com");

        assertThat(lower).isEqualTo(lower);
        assertThat(lower).isEqualTo(mixed).hasSameHashCodeAs(mixed);
        assertThat(lower).isNotEqualTo(other);
        assertThat(lower).isNotEqualTo(null);
        assertThat(lower).isNotEqualTo("user@example.com");
    }

    @Test
    public void testHashCodeIgnoresCaseLikeEquals() {
        // equalsIgnoreCase treats the dotless ı as I, while String.toLowerCase does not
        MailAddress a = new MailAddress("I@localhost");
        MailAddress b = new MailAddress("ı@localhost");

        assertThat(a).isEqualTo(b).hasSameHashCodeAs(b);
    }
}
