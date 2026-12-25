package com.icegreen.greenmail.util;

import org.junit.Test;

import java.util.Base64;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;

public class SaslXoauth2MessageTest {
    @Test
    public void testValidAuthenticationString() {
        String user = "testUser";
        String token = "sampleToken123";
        String rawInput = "user=" + user + "\u0001auth=Bearer " + token + "\u0001\u0001";
        String encodedInput = Base64.getEncoder().encodeToString(rawInput.getBytes());

        SaslXoauth2Message message = SaslXoauth2Message.parseBase64Encoded(encodedInput);
        assertEquals(user, message.getUsername());
        assertEquals(token, message.getAccessToken());
    }

    @Test
    public void testInvalidBase64Input() {
        assertThrows(IllegalArgumentException.class, () -> SaslXoauth2Message.parseBase64Encoded("invalid_base64_string"));
        String invalidUtf8 = Base64.getEncoder().encodeToString(new byte[]{(byte) 0xFF, (byte) 0xFE});
        assertThrows(IllegalArgumentException.class, () -> SaslXoauth2Message.parseBase64Encoded(invalidUtf8));
    }

    @Test
    public void testParseRejectsMessageWithoutSeparator() {
        // "user=x" with no ^A separator splits into a single part. Before validating the part
        // count, parts[1] was read and threw ArrayIndexOutOfBoundsException, which is not the
        // documented IllegalArgumentException and escaped the callers' catch blocks.
        String encoded = Base64.getEncoder().encodeToString("user=x".getBytes());
        assertThrows(IllegalArgumentException.class, () -> SaslXoauth2Message.parseBase64Encoded(encoded));
    }

    @Test
    public void testParseRejectsCrlfInUsername() {
        String ctrlA = String.valueOf((char) 1);
        String crlf = "" + (char) 13 + (char) 10;
        String rawInput = "user=victim" + crlf + "+OK injected" + ctrlA + "auth=Bearer t" + ctrlA + ctrlA;
        String encoded = Base64.getEncoder().encodeToString(rawInput.getBytes());
        assertThrows(IllegalArgumentException.class, () -> SaslXoauth2Message.parseBase64Encoded(encoded));
    }

    @Test
    public void testParseRejectsNullEmptyUsernameAndEmptyToken() {
        assertThrows(IllegalArgumentException.class, () -> SaslXoauth2Message.parse(null));
        assertThrows(IllegalArgumentException.class, () -> SaslXoauth2Message.parseBase64Encoded(null));
        assertThrows(IllegalArgumentException.class,
            () -> SaslXoauth2Message.parse("user=\u0001auth=Bearer token\u0001\u0001"));
        assertThrows(IllegalArgumentException.class,
            () -> SaslXoauth2Message.parse("user=testUser\u0001auth=Bearer \u0001\u0001"));
    }

    @Test
    public void testParseDoesNotDoubleWrapExceptionMessage() {
        String encoded = Base64.getEncoder().encodeToString("user=x".getBytes());
        IllegalArgumentException ex = assertThrows(
            IllegalArgumentException.class,
            () -> SaslXoauth2Message.parseBase64Encoded(encoded));
        assertEquals("Invalid authentication string format", ex.getMessage());
    }

    @Test
    public void testParseRequiresExactTrailingCtrlATerminator() {
        // Missing trailing ^A^A
        assertThrows(IllegalArgumentException.class,
            () -> SaslXoauth2Message.parse("user=testUser\u0001auth=Bearer token"));
        // Only single trailing ^A
        assertThrows(IllegalArgumentException.class,
            () -> SaslXoauth2Message.parse("user=testUser\u0001auth=Bearer token\u0001"));
        // Extra trailing ^A
        assertThrows(IllegalArgumentException.class,
            () -> SaslXoauth2Message.parse("user=testUser\u0001auth=Bearer token\u0001\u0001\u0001"));
        // Extra field between separators
        assertThrows(IllegalArgumentException.class,
            () -> SaslXoauth2Message.parse("user=testUser\u0001auth=Bearer token\u0001extra\u0001"));
    }
}
