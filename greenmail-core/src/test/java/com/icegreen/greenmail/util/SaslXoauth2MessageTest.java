package com.icegreen.greenmail.util;

import org.junit.Test;

import java.nio.charset.StandardCharsets;
import java.util.Base64;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

public class SaslXoauth2MessageTest {
    @Test
    public void testValidAuthenticationString() {
        String user = "testUser";
        String token = "sampleToken123";
        String rawInput = "user=" + user + "\u0001auth=Bearer " + token + "\u0001\u0001";
        String encodedInput = Base64.getEncoder().encodeToString(rawInput.getBytes(StandardCharsets.UTF_8));

        SaslXoauth2Message message = SaslXoauth2Message.parseBase64Encoded(encodedInput);
        assertThat(message.getUsername()).isEqualTo(user);
        assertThat(message.getAccessToken()).isEqualTo(token);
    }

    @Test
    public void testInvalidBase64Input() {
        assertThatThrownBy(() -> SaslXoauth2Message.parseBase64Encoded("invalid_base64_string"))
            .isInstanceOf(IllegalArgumentException.class);
        String invalidUtf8 = Base64.getEncoder().encodeToString(new byte[]{(byte) 0xFF, (byte) 0xFE});
        assertThatThrownBy(() -> SaslXoauth2Message.parseBase64Encoded(invalidUtf8))
            .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    public void testParseRejectsMessageWithoutSeparator() {
        // "user=x" with no ^A separator splits into a single part. Before validating the part
        // count, parts[1] was read and threw ArrayIndexOutOfBoundsException, which is not the
        // documented IllegalArgumentException and escaped the callers' catch blocks.
        String encoded = Base64.getEncoder().encodeToString("user=x".getBytes(StandardCharsets.UTF_8));
        assertThatThrownBy(() -> SaslXoauth2Message.parseBase64Encoded(encoded))
            .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    public void testParseRejectsCrlfInUsername() {
        String ctrlA = String.valueOf((char) 1);
        String crlf = "" + (char) 13 + (char) 10;
        String rawInput = "user=victim" + crlf + "+OK injected" + ctrlA + "auth=Bearer t" + ctrlA + ctrlA;
        String encoded = Base64.getEncoder().encodeToString(rawInput.getBytes(StandardCharsets.UTF_8));
        assertThatThrownBy(() -> SaslXoauth2Message.parseBase64Encoded(encoded))
            .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    public void testParseRejectsNullEmptyUsernameAndEmptyToken() {
        assertThatThrownBy(() -> SaslXoauth2Message.parse(null))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> SaslXoauth2Message.parseBase64Encoded(null))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> SaslXoauth2Message.parse("user=\u0001auth=Bearer token\u0001\u0001"))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> SaslXoauth2Message.parse("user=testUser\u0001auth=Bearer \u0001\u0001"))
            .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    public void testParseDoesNotDoubleWrapExceptionMessage() {
        String encoded = Base64.getEncoder().encodeToString("user=x".getBytes(StandardCharsets.UTF_8));
        assertThatThrownBy(() -> SaslXoauth2Message.parseBase64Encoded(encoded))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("Invalid authentication string format");
    }

    @Test
    public void testParseRequiresExactTrailingCtrlATerminator() {
        // Missing trailing ^A^A
        assertThatThrownBy(() -> SaslXoauth2Message.parse("user=testUser\u0001auth=Bearer token"))
            .isInstanceOf(IllegalArgumentException.class);
        // Only single trailing ^A
        assertThatThrownBy(() -> SaslXoauth2Message.parse("user=testUser\u0001auth=Bearer token\u0001"))
            .isInstanceOf(IllegalArgumentException.class);
        // Extra trailing ^A
        assertThatThrownBy(() -> SaslXoauth2Message.parse("user=testUser\u0001auth=Bearer token\u0001\u0001\u0001"))
            .isInstanceOf(IllegalArgumentException.class);
        // Extra field between separators
        assertThatThrownBy(() -> SaslXoauth2Message.parse("user=testUser\u0001auth=Bearer token\u0001extra\u0001"))
            .isInstanceOf(IllegalArgumentException.class);
    }
}
