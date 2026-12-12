/*
 * Copyright (c) 2014 Wael Chatila / Icegreen Technologies. All Rights Reserved.
 * This software is released under the Apache license 2.0
 * This file has been used and modified.
 * Original file can be found on http://foedus.sourceforge.net
 */
package com.icegreen.greenmail.smtp.commands;

import com.icegreen.greenmail.mail.DsnRet;
import com.icegreen.greenmail.mail.MailAddress;
import com.icegreen.greenmail.mail.MovingMessage;
import com.icegreen.greenmail.smtp.SmtpConnection;
import com.icegreen.greenmail.smtp.SmtpManager;
import com.icegreen.greenmail.smtp.SmtpState;

import java.util.HashSet;
import java.util.Locale;
import java.util.Set;


/**
 * MAIL command.
 * <p>
 * <a href="https://www.rfc-editor.org/rfc/rfc5321#section-4.1.1.2">
 * RFC 5321 Section 4.1.1.2</a>,
 * <a href="https://www.rfc-editor.org/rfc/rfc1870">RFC 1870 (SIZE)</a>,
 * <a href="https://www.rfc-editor.org/rfc/rfc6152">RFC 6152 (8BITMIME)</a>,
 * <a href="https://www.rfc-editor.org/rfc/rfc6531">RFC 6531 (SMTPUTF8)</a>,
 * <a href="https://www.rfc-editor.org/rfc/rfc3461">RFC 3461 (DSN)</a>,
 * <a href="https://www.rfc-editor.org/rfc/rfc4954#section-5">RFC 4954 Section 5 (AUTH)</a>.
 */
public class MailCommand
        extends SmtpCommand {

    @Override
    public String checkState(SmtpState state) {
        if (!state.isGreeted()) {
            return "503 Send HELO/EHLO first";
        }
        if (state.isMailTransactionActive()) {
            return "503 Nested MAIL command";
        }
        return null;
    }

    @Override
    public void execute(SmtpConnection conn, SmtpState state,
                        SmtpManager manager, String commandLine) {
        String stateError = checkState(state);
        if (stateError != null) {
            conn.send(stateError);
            return;
        }

        SmtpPathParser.ParsedPath parsed = SmtpPathParser.parse(commandLine, "MAIL FROM:");
        if (parsed == null) {
            conn.send("501 Required syntax: 'MAIL FROM:<email@host>'");
            return;
        }

        String from = parsed.getAddress();
        if (!from.isEmpty() && from.trim().isEmpty()) {
            conn.send("501 Required syntax: 'MAIL FROM:<email@host>'");
            return;
        }

        boolean smtpUtf8 = false;
        DsnRet dsnRet = null;
        String dsnEnvid = null;
        String parameters = parsed.getParameters();
        if (!parameters.isEmpty()) {
            String[] tokens = parameters.split(" ", -1);
            Set<String> seenKeywords = new HashSet<>();
            for (int i = 0; i < tokens.length; i++) {
                String token = tokens[i];
                if (token.isEmpty()) {
                    conn.send("501 5.5.4 Syntax error in MAIL parameters");
                    return;
                }
                // Legacy compatibility for "AUTH <...>" (space instead of '=')
                if ("AUTH".equalsIgnoreCase(token)
                        && i + 1 < tokens.length
                        && tokens[i + 1].startsWith("<")
                        && tokens[i + 1].endsWith(">")) {
                    if (!state.isEhlo()) {
                        conn.send("555 5.5.4 Unsupported MAIL parameter");
                        return;
                    }
                    if (!seenKeywords.add("AUTH")) {
                        conn.send("501 5.5.4 Duplicate MAIL parameter");
                        return;
                    }
                    i++;
                    continue;
                }

                int eq = token.indexOf('=');
                String keyword = (eq < 0 ? token : token.substring(0, eq)).toUpperCase(Locale.ROOT);
                String value = eq < 0 ? null : token.substring(eq + 1);
                if (!SmtpPathParser.isValidEsmtpKeyword(keyword)
                        || (value != null && !SmtpPathParser.isValidEsmtpValue(value))) {
                    conn.send("501 5.5.4 Syntax error in MAIL parameters");
                    return;
                }
                if (!seenKeywords.add(keyword)) {
                    conn.send("501 5.5.4 Duplicate MAIL parameter");
                    return;
                }
                if (!state.isEhlo()) {
                    conn.send("555 5.5.4 Unsupported MAIL parameter");
                    return;
                }

                if ("SMTPUTF8".equals(keyword)) {
                    if (value != null) {
                        conn.send("501 5.5.4 SMTPUTF8 parameter does not take a value");
                        return;
                    }
                    smtpUtf8 = true;
                } else if ("BODY".equals(keyword)) {
                    if (value == null || (!"7BIT".equalsIgnoreCase(value) && !"8BITMIME".equalsIgnoreCase(value))) {
                        conn.send("501 5.5.4 Invalid BODY parameter value");
                        return;
                    }
                } else if ("AUTH".equals(keyword)) {
                    if (value == null) {
                        conn.send("501 5.5.4 AUTH parameter requires a value");
                        return;
                    }
                } else if ("SIZE".equals(keyword) && conn.getMaxDataSize() > 0) {
                    if (!isValidSizeValue(value)) {
                        conn.send("501 5.5.4 Invalid SIZE parameter value");
                        return;
                    }
                    if (exceedsMaxDataSize(value, conn.getMaxDataSize())) {
                        conn.send("552 5.3.4 Message size exceeds fixed maximum message size");
                        return;
                    }
                } else if ("RET".equals(keyword)) {
                    dsnRet = DsnParameterParser.parseRet(value);
                    if (dsnRet == null) {
                        conn.send("501 5.5.4 Invalid RET parameter value");
                        return;
                    }
                } else if ("ENVID".equals(keyword)) {
                    if (!DsnParameterParser.isValidEnvid(value)) {
                        conn.send("501 5.5.4 Invalid ENVID parameter value");
                        return;
                    }
                    dsnEnvid = value;
                } else {
                    conn.send("555 5.5.4 Unsupported MAIL parameter");
                    return;
                }
            }
        }

        MailAddress fromAddr = from.isEmpty() ? null : new MailAddress(from);
        String err = manager.checkSender(state, fromAddr);
        if (err != null) {
            conn.send(err);
            return;
        }

        state.clearMessage();
        state.startMailTransaction();
        MovingMessage msg = state.getMessage();
        if (fromAddr != null) {
            msg.setReturnPath(fromAddr);
        }
        if (smtpUtf8) {
            msg.setSmtpUtf8(true);
        }
        if (dsnRet != null) {
            msg.setDsnRet(dsnRet);
        }
        if (dsnEnvid != null) {
            msg.setDsnEnvid(dsnEnvid);
        }

        conn.send("250 OK");
    }

    /**
     * Checks RFC 1870 §3 {@code size-value ::= 1*20DIGIT}.
     */
    private static boolean isValidSizeValue(String value) {
        if (value == null || value.isEmpty() || value.length() > 20) {
            return false;
        }
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c < '0' || c > '9') {
                return false;
            }
        }
        return true;
    }

    private static boolean exceedsMaxDataSize(String value, int maxDataSize) {
        try {
            return Long.parseLong(value) > maxDataSize;
        } catch (NumberFormatException ex) {
            // Valid 1..20 digit decimal string that overflows long (> Long.MAX_VALUE > maxDataSize)
            return true;
        }
    }
}
