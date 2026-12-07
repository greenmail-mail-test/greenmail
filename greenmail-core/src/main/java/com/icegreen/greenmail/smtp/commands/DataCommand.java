/*
 * Copyright (c) 2014 Wael Chatila / Icegreen Technologies. All Rights Reserved.
 * This software is released under the Apache license 2.0
 * This file has been used and modified.
 * Original file can be found on http://foedus.sourceforge.net
 */
package com.icegreen.greenmail.smtp.commands;

import com.icegreen.greenmail.mail.MovingMessage;
import com.icegreen.greenmail.smtp.SmtpConnection;
import com.icegreen.greenmail.smtp.SmtpManager;
import com.icegreen.greenmail.smtp.SmtpState;
import com.icegreen.greenmail.util.GreenMailUtil;
import jakarta.mail.internet.MimeMessage;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Locale;

/**
 * DATA command.
 * <p>
 * <a href="https://tools.ietf.org/html/rfc2821.html#section-4.1.1.4">
 * https://tools.ietf.org/html/rfc2821.html#section-4.1.1.4</a>.
 */
public class DataCommand extends SmtpCommand {
    private static final DateTimeFormatter RFC_5322_DATE_TIME =
        DateTimeFormatter.ofPattern("EEE, d MMM yyyy HH:mm:ss Z", Locale.US);

    @Override
    public String checkState(SmtpState state) {
        if (!state.isMailTransactionActive()) {
            return "503 MAIL command required";
        }

        if (!state.hasRecipients()) {
            return "503 RCPT command(s) required";
        }

        return null;
    }

    @Override
    public void execute(SmtpConnection conn, SmtpState state,
                        SmtpManager manager, String commandLine)
        throws IOException {
        String stateError = checkState(state);
        if (stateError != null) {
            conn.send(stateError);
            return;
        }
        if (!"DATA".equalsIgnoreCase(commandLine)) {
            conn.send("501 Syntax error (no parameters allowed)");
            return;
        }

        MovingMessage msg = state.getMessage();

        conn.send("354 Start mail input; end with <CRLF>.<CRLF>");

        try {
            // The HELO argument and the MAIL FROM return path are client-supplied and must not
            // carry CR or LF; otherwise they split this trace header block and inject extra
            // header lines into the stored message.
            String returnPath = msg.getReturnPath() != null
                ? stripLineBreaks(String.valueOf(msg.getReturnPath()))
                : "";
            String heloName = stripLineBreaks(state.getHeloName());
            String initialContent = "Return-Path: <" + returnPath +
                ">\r\n" + "Received: from " +
                conn.getClientAddressLiteral() + " (HELO " +
                heloName + ") by " +
                conn.getServerGreetingsName() + "; " +
                RFC_5322_DATE_TIME.format(ZonedDateTime.now()) + "\r\n";

            try (final InputStream messageIs = conn.readData(initialContent.getBytes(StandardCharsets.UTF_8))) {
                if (messageIs == null) {
                    conn.quit();
                    return;
                }
                msg.setMimeMessage(parseMimeMessage(messageIs));
            } catch (SmtpConnection.DataSizeLimitExceededException ex) {
                log.warn("Rejecting oversized DATA message: {}", ex.getMessage());
                conn.send("552 5.3.4 Message size exceeds fixed maximum message size");
                return;
            } catch (IllegalArgumentException ex) {
                log.error("Can not parse DATA message, aborted.", ex);
                conn.send("451 Requested action aborted: local error in processing");
                return;
            }

            String err = manager.checkData(state);
            if (err != null) {
                conn.send(err);
                return;
            }

            try {
                manager.send(state);
                conn.send("250 OK");
            } catch (Exception je) {
                log.error("Can not deliver message, aborted.", je);
                conn.send("451 Requested action aborted: local error in processing");
            }
        } finally {
            state.clearMessage();
        }
    }

    protected MimeMessage parseMimeMessage(InputStream messageIs) {
        return GreenMailUtil.newMimeMessage(messageIs);
    }

    private static String stripLineBreaks(String value) {
        if (value == null) {
            return null;
        }
        return value.replace("\r", "").replace("\n", "");
    }
}
