package com.icegreen.greenmail.store;

import jakarta.mail.Session;
import jakarta.mail.internet.MimeMessage;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.Date;
import java.util.Properties;

/**
 * Shared test helper for building {@link MimeMessage} and {@link SimpleMessageAttributes}
 * instances from raw RFC 5322 message strings in {@code com.icegreen.greenmail.store} tests.
 */
final class SimpleMessageAttributesTestSupport {
    private SimpleMessageAttributesTestSupport() {
    }

    static MimeMessage mimeMessage(String raw) throws Exception {
        return mimeMessage(raw, StandardCharsets.UTF_8);
    }

    static MimeMessage mimeMessage(String raw, Charset charset) throws Exception {
        Session session = Session.getInstance(new Properties());
        return new MimeMessage(session, new ByteArrayInputStream(raw.getBytes(charset)));
    }

    static SimpleMessageAttributes attributes(String raw) throws Exception {
        return attributes(raw, StandardCharsets.UTF_8, new Date());
    }

    static SimpleMessageAttributes attributes(String raw, Charset charset) throws Exception {
        return attributes(raw, charset, new Date());
    }

    static SimpleMessageAttributes attributes(String raw, Date receivedDate) throws Exception {
        return attributes(raw, StandardCharsets.ISO_8859_1, receivedDate);
    }

    static SimpleMessageAttributes attributes(String raw, Charset charset, Date receivedDate) throws Exception {
        return new SimpleMessageAttributes(mimeMessage(raw, charset), receivedDate);
    }

    static String bodyStructure(String raw, boolean includeExtension) throws Exception {
        return attributes(raw).getBodyStructure(includeExtension);
    }

    static byte[] serialize(String raw, Charset charset) throws Exception {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        mimeMessage(raw, charset).writeTo(baos);
        return baos.toByteArray();
    }
}
