package com.icegreen.greenmail.util;

import org.junit.Test;

import java.nio.charset.StandardCharsets;
import java.util.Base64;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

public class SaslOAuthBearerMessageTest {

    @Test
    public void testValidFullMessage() {
        // RFC 7628 §3.1.2 example
        String raw = "n,a=user@example.com,\u0001host=server.example.com\u0001port=587\u0001auth=Bearer mF_9.B5f-4.1JqM\u0001\u0001";
        String encoded = Base64.getEncoder().encodeToString(raw.getBytes(StandardCharsets.UTF_8));

        SaslOAuthBearerMessage message = SaslOAuthBearerMessage.parseBase64Encoded(encoded);
        assertThat(message.getUsername()).isEqualTo("user@example.com");
        assertThat(message.getAccessToken()).isEqualTo("mF_9.B5f-4.1JqM");
        assertThat(message.getHost()).isEqualTo("server.example.com");
        assertThat(message.getPort()).isEqualTo(587);
    }

    @Test
    public void testValidMinimalAndOmittedAuthzid() {
        SaslOAuthBearerMessage withUser = SaslOAuthBearerMessage.parse(
            "n,a=alice@example.com,\u0001auth=Bearer tok123\u0001\u0001");
        assertThat(withUser.getUsername()).isEqualTo("alice@example.com");
        assertThat(withUser.getAccessToken()).isEqualTo("tok123");
        assertThat(withUser.getHost()).isNull();
        assertThat(withUser.getPort()).isNull();

        SaslOAuthBearerMessage withoutUser = SaslOAuthBearerMessage.parse(
            "n,,\u0001auth=bearer tok456\u0001\u0001");
        assertThat(withoutUser.getUsername()).isNull();
        assertThat(withoutUser.getAccessToken()).isEqualTo("tok456");

        // RFC 7628 §3.1: auth-value = "Bearer" 1*SP b64token
        SaslOAuthBearerMessage multiSpace = SaslOAuthBearerMessage.parse(
            "n,a=alice@example.com,\u0001auth=Bearer   tok789\u0001\u0001");
        assertThat(multiSpace.getUsername()).isEqualTo("alice@example.com");
        assertThat(multiSpace.getAccessToken()).isEqualTo("tok789");
    }

    @Test
    public void testUnescapesGs2SaslName() {
        // RFC 5801 §4: =2C -> ',', =3D -> '='
        SaslOAuthBearerMessage message = SaslOAuthBearerMessage.parse(
            "n,a=user=2Cname=3D1@example.com,\u0001auth=Bearer tok\u0001\u0001");
        assertThat(message.getUsername()).isEqualTo("user,name=1@example.com");
        assertThat(message.getAccessToken()).isEqualTo("tok");
    }

    @Test
    public void testIgnoresUnknownAlphaExtensionKeys() {
        SaslOAuthBearerMessage message = SaslOAuthBearerMessage.parse(
            "n,a=user@example.com,\u0001custom=val\u0001auth=Bearer tok\u0001\u0001");
        assertThat(message.getUsername()).isEqualTo("user@example.com");
        assertThat(message.getAccessToken()).isEqualTo("tok");
    }

    @Test
    public void testRejectsInvalidInputs() {
        assertThatThrownBy(() -> SaslOAuthBearerMessage.parse(null))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> SaslOAuthBearerMessage.parseBase64Encoded(null))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> SaslOAuthBearerMessage.parseBase64Encoded("!!!not-base64!!!"))
            .isInstanceOf(IllegalArgumentException.class);
        // Invalid UTF-8 byte sequence inside valid Base64
        String invalidUtf8 = Base64.getEncoder().encodeToString(new byte[]{(byte) 0xFF, (byte) 0xFE});
        assertThatThrownBy(() -> SaslOAuthBearerMessage.parseBase64Encoded(invalidUtf8))
            .isInstanceOf(IllegalArgumentException.class);
        // Dummy/discovery response (single %x01) has no auth token
        assertThatThrownBy(() -> SaslOAuthBearerMessage.parse("\u0001"))
            .isInstanceOf(IllegalArgumentException.class);
        // Missing auth attribute or empty Bearer token
        assertThatThrownBy(() -> SaslOAuthBearerMessage.parse("n,a=u,\u0001host=h\u0001\u0001"))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> SaslOAuthBearerMessage.parse("n,a=u,\u0001auth=\u0001\u0001"))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> SaslOAuthBearerMessage.parse("n,a=u,\u0001auth=Bearer \u0001\u0001"))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> SaslOAuthBearerMessage.parse("n,a=u,\u0001auth=Bearer   \u0001\u0001"))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> SaslOAuthBearerMessage.parse("n,a=u,\u0001auth=Basic abc\u0001\u0001"))
            .isInstanceOf(IllegalArgumentException.class);
        // Invalid GS2 headers
        assertThatThrownBy(() -> SaslOAuthBearerMessage.parse("y,,\u0001auth=Bearer tok\u0001\u0001"))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> SaslOAuthBearerMessage.parse("p=tls-unique,,\u0001auth=Bearer tok\u0001\u0001"))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> SaslOAuthBearerMessage.parse("n,a=,\u0001auth=Bearer tok\u0001\u0001"))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> SaslOAuthBearerMessage.parse("n,a=bad=20esc,\u0001auth=Bearer tok\u0001\u0001"))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> SaslOAuthBearerMessage.parse("n,a=bad,comma,\u0001auth=Bearer tok\u0001\u0001"))
            .isInstanceOf(IllegalArgumentException.class);
        // Duplicate key or non-alpha key
        assertThatThrownBy(() -> SaslOAuthBearerMessage.parse(
            "n,a=u,\u0001auth=Bearer t1\u0001auth=Bearer t2\u0001\u0001"))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> SaslOAuthBearerMessage.parse(
            "n,a=u,\u0001key1=val\u0001auth=Bearer t1\u0001\u0001"))
            .isInstanceOf(IllegalArgumentException.class);
        // Invalid ports
        assertThatThrownBy(() -> SaslOAuthBearerMessage.parse(
            "n,a=u,\u0001port=0\u0001auth=Bearer t1\u0001\u0001"))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> SaslOAuthBearerMessage.parse(
            "n,a=u,\u0001port=0587\u0001auth=Bearer t1\u0001\u0001"))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> SaslOAuthBearerMessage.parse(
            "n,a=u,\u0001port=70000\u0001auth=Bearer t1\u0001\u0001"))
            .isInstanceOf(IllegalArgumentException.class);
        // CR/LF injection
        assertThatThrownBy(() -> SaslOAuthBearerMessage.parse(
            "n,a=u\r\n235 ok,\u0001auth=Bearer t1\u0001\u0001"))
            .isInstanceOf(IllegalArgumentException.class);
        // Missing or extra trailing ^A
        assertThatThrownBy(() -> SaslOAuthBearerMessage.parse(
            "n,a=u,\u0001auth=Bearer t1\u0001"))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> SaslOAuthBearerMessage.parse(
            "n,a=u,\u0001auth=Bearer t1\u0001\u0001\u0001"))
            .isInstanceOf(IllegalArgumentException.class);
    }
}
