/*
 * Copyright (c) 2014 Wael Chatila / Icegreen Technologies. All Rights Reserved.
 * This software is released under the Apache license 2.0
 */
package com.icegreen.greenmail.smtp;

import com.icegreen.greenmail.mail.DsnRecipientParameters;
import com.icegreen.greenmail.mail.DsnRet;
import com.icegreen.greenmail.mail.MailAddress;
import com.icegreen.greenmail.mail.MovingMessage;
import com.icegreen.greenmail.util.GreenMailUtil;
import jakarta.mail.MessagingException;
import jakarta.mail.internet.MimeMessage;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Enumeration;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

/**
 * Generates RFC 3464 Delivery Status Notification (DSN) {@code multipart/report} messages
 * for RFC 3461 SMTP DSN requests.
 */
final class DsnGenerator {
    private static final DateTimeFormatter RFC_5322_DATE_TIME =
        DateTimeFormatter.ofPattern("EEE, d MMM yyyy HH:mm:ss Z", Locale.US);

    static final class RecipientStatus {
        private final MailAddress recipient;
        private final DsnRecipientParameters parameters;
        private final boolean delivered;
        private final String diagnostic;

        private RecipientStatus(MailAddress recipient, DsnRecipientParameters parameters,
                                boolean delivered, String diagnostic) {
            this.recipient = recipient;
            this.parameters = parameters;
            this.delivered = delivered;
            this.diagnostic = diagnostic;
        }

        static RecipientStatus delivered(MailAddress recipient, DsnRecipientParameters parameters) {
            return new RecipientStatus(recipient, parameters, true, null);
        }

        static RecipientStatus failed(MailAddress recipient, DsnRecipientParameters parameters, String diagnostic) {
            return new RecipientStatus(recipient, parameters, false, diagnostic);
        }

        MailAddress getRecipient() {
            return recipient;
        }

        DsnRecipientParameters getParameters() {
            return parameters;
        }

        boolean isDelivered() {
            return delivered;
        }

        String getDiagnostic() {
            return diagnostic;
        }
    }

    private DsnGenerator() {
    }

    /**
     * Builds an RFC 3464 DSN {@link MovingMessage} addressed to {@code originalMsg.getReturnPath()}
     * with a null reverse-path ({@code <>}) to prevent bounce loops (RFC 3461 §6.1).
     *
     * @param originalMsg the original message that triggered the DSN
     * @param statuses    the non-empty list of per-recipient delivery statuses to report
     * @return a ready-to-deliver DSN {@link MovingMessage}
     * @throws IOException        if serializing the original message fails
     * @throws MessagingException if reading headers/content from the original message fails
     */
    static MovingMessage createDsnMessage(MovingMessage originalMsg, List<RecipientStatus> statuses)
            throws IOException, MessagingException {
        MailAddress returnPath = originalMsg.getReturnPath();
        String boundary = "----=_GreenMail_DSN_" + UUID.randomUUID().toString();
        String now = RFC_5322_DATE_TIME.format(ZonedDateTime.now());
        String subject = buildSubject(statuses);

        ByteArrayOutputStream raw = new ByteArrayOutputStream(1024);
        // Top-level RFC 5322 + RFC 3464 headers
        writeAscii(raw, "Return-Path: <>\r\n");
        writeAscii(raw, "From: Mail Delivery Subsystem <postmaster@localhost>\r\n");
        writeUtf8(raw, "To: <" + sanitizeHeaderValue(returnPath.getEmail()) + ">\r\n");
        writeAscii(raw, "Subject: " + subject + "\r\n");
        writeAscii(raw, "Date: " + now + "\r\n");
        writeAscii(raw, "Auto-Submitted: auto-replied\r\n");
        writeAscii(raw, "MIME-Version: 1.0\r\n");
        writeAscii(raw, "Content-Type: multipart/report; report-type=delivery-status; boundary=\"" + boundary + "\"\r\n");
        writeAscii(raw, "\r\n");

        // Part 1: Human-readable explanation (RFC 3464 §2)
        writeAscii(raw, "--" + boundary + "\r\n");
        writeAscii(raw, "Content-Type: text/plain; charset=UTF-8\r\n");
        writeAscii(raw, "\r\n");
        writeUtf8(raw, buildHumanReadablePart(statuses));
        writeAscii(raw, "\r\n");

        // Part 2: Machine-readable delivery-status (RFC 3464 §2.1 - §2.3)
        writeAscii(raw, "--" + boundary + "\r\n");
        writeAscii(raw, "Content-Type: message/delivery-status\r\n");
        writeAscii(raw, "\r\n");
        writeUtf8(raw, buildDeliveryStatusPart(originalMsg, statuses, now));

        // Part 3: Returned original message or headers (RFC 3464 §2, RFC 3461 §4.3)
        MimeMessage originalMime = originalMsg.getMessage();
        if (originalMime != null) {
            writeAscii(raw, "--" + boundary + "\r\n");
            if (originalMsg.getDsnRet() == DsnRet.FULL) {
                writeAscii(raw, "Content-Type: message/rfc822\r\n");
                writeAscii(raw, "\r\n");
                originalMime.writeTo(raw);
                writeAscii(raw, "\r\n");
            } else {
                writeAscii(raw, "Content-Type: text/rfc822-headers\r\n");
                writeAscii(raw, "\r\n");
                Enumeration<String> headerLines = originalMime.getAllHeaderLines();
                while (headerLines.hasMoreElements()) {
                    writeUtf8(raw, headerLines.nextElement() + "\r\n");
                }
            }
        }

        writeAscii(raw, "--" + boundary + "--\r\n");

        MovingMessage dsnMsg = new MovingMessage();
        // Null reverse-path (<>) per RFC 3461 §6.1 / RFC 5321 §4.5.5
        dsnMsg.setReturnPath(null);
        dsnMsg.addRecipient(returnPath);
        dsnMsg.setMimeMessage(GreenMailUtil.newMimeMessage(new ByteArrayInputStream(raw.toByteArray())));
        return dsnMsg;
    }

    private static String buildSubject(List<RecipientStatus> statuses) {
        boolean hasDelivered = false;
        boolean hasFailed = false;
        for (RecipientStatus status : statuses) {
            if (status.isDelivered()) {
                hasDelivered = true;
            } else {
                hasFailed = true;
            }
        }
        if (hasDelivered && hasFailed) {
            return "Delivery Status Notification (Partial Delivery)";
        }
        if (hasFailed) {
            return "Delivery Status Notification (Failure)";
        }
        return "Delivery Status Notification (Success)";
    }

    private static String buildHumanReadablePart(List<RecipientStatus> statuses) {
        StringBuilder sb = new StringBuilder();
        sb.append("This is a Delivery Status Notification.\r\n\r\n");
        for (RecipientStatus status : statuses) {
            sb.append("Recipient: ").append(sanitizeHeaderValue(status.getRecipient().getEmail())).append("\r\n");
            if (status.isDelivered()) {
                sb.append("Action: delivered\r\n");
                sb.append("Status: 2.0.0\r\n");
            } else {
                sb.append("Action: failed\r\n");
                sb.append("Status: 5.0.0\r\n");
                if (status.getDiagnostic() != null && !status.getDiagnostic().isEmpty()) {
                    sb.append("Diagnostic: ").append(sanitizeHeaderValue(status.getDiagnostic())).append("\r\n");
                }
            }
            sb.append("\r\n");
        }
        return sb.toString();
    }

    private static String buildDeliveryStatusPart(MovingMessage originalMsg,
                                                  List<RecipientStatus> statuses,
                                                  String arrivalDate) {
        StringBuilder sb = new StringBuilder();
        // Per-message DSN fields (RFC 3464 §2.2)
        if (originalMsg.getDsnEnvid() != null) {
            sb.append("Original-Envelope-Id: ")
                .append(sanitizeHeaderValue(originalMsg.getDsnEnvid()))
                .append("\r\n");
        }
        sb.append("Reporting-MTA: dns; localhost\r\n");
        sb.append("Arrival-Date: ").append(arrivalDate).append("\r\n");
        sb.append("\r\n");

        // Per-recipient DSN fields (RFC 3464 §2.3)
        for (RecipientStatus status : statuses) {
            DsnRecipientParameters params = status.getParameters();
            if (params != null && params.getOrcpt() != null) {
                sb.append("Original-Recipient: ")
                    .append(sanitizeHeaderValue(params.getOrcpt()))
                    .append("\r\n");
            }
            sb.append("Final-Recipient: rfc822; ")
                .append(sanitizeHeaderValue(status.getRecipient().getEmail()))
                .append("\r\n");
            if (status.isDelivered()) {
                sb.append("Action: delivered\r\n");
                sb.append("Status: 2.0.0\r\n");
            } else {
                sb.append("Action: failed\r\n");
                sb.append("Status: 5.0.0\r\n");
                if (status.getDiagnostic() != null && !status.getDiagnostic().isEmpty()) {
                    sb.append("Diagnostic-Code: smtp; ")
                        .append(sanitizeHeaderValue(status.getDiagnostic()))
                        .append("\r\n");
                }
            }
            sb.append("\r\n");
        }
        return sb.toString();
    }

    private static String sanitizeHeaderValue(String value) {
        if (value == null) {
            return "";
        }
        return value.replace("\r", " ").replace("\n", " ");
    }

    private static void writeAscii(ByteArrayOutputStream out, String text) throws IOException {
        out.write(text.getBytes(StandardCharsets.US_ASCII));
    }

    private static void writeUtf8(ByteArrayOutputStream out, String text) throws IOException {
        out.write(text.getBytes(StandardCharsets.UTF_8));
    }
}
