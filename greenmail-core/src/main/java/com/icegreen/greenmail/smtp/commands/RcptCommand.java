/*
 * Copyright (c) 2014 Wael Chatila / Icegreen Technologies. All Rights Reserved.
 * This software is released under the Apache license 2.0
 * This file has been used and modified.
 * Original file can be found on http://foedus.sourceforge.net
 */
package com.icegreen.greenmail.smtp.commands;

import com.icegreen.greenmail.mail.MailAddress;
import com.icegreen.greenmail.smtp.SmtpConnection;
import com.icegreen.greenmail.smtp.SmtpManager;
import com.icegreen.greenmail.smtp.SmtpState;

import java.util.HashSet;
import java.util.Locale;
import java.util.Set;

/**
 * RCPT command.
 * <p>
 * <a href="https://www.rfc-editor.org/rfc/rfc5321#section-4.1.1.3">
 * RFC 5321 Section 4.1.1.3</a>
 * <pre>
 * "RCPT TO:" ("&lt;Postmaster@" domain "&gt;" / "&lt;Postmaster&gt;" / Forward-Path)
 *            [SP Rcpt-parameters] CRLF
 * </pre>
 */
public class RcptCommand
        extends SmtpCommand {

    @Override
    public String checkState(SmtpState state) {
        if (!state.isMailTransactionActive()) {
            return "503 MAIL must come before RCPT";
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

        SmtpPathParser.ParsedPath parsed = SmtpPathParser.parse(commandLine, "RCPT TO:");
        if (parsed == null || parsed.getAddress().trim().isEmpty()) {
            conn.send("501 Required syntax: 'RCPT TO:<email@host>'");
            return;
        }

        String parameters = parsed.getParameters();
        if (!parameters.isEmpty()) {
            String[] tokens = parameters.split(" ", -1);
            Set<String> seenKeywords = new HashSet<>();
            for (String token : tokens) {
                if (token.isEmpty()) {
                    conn.send("501 5.5.4 Syntax error in RCPT parameters");
                    return;
                }
                int eq = token.indexOf('=');
                String keyword = (eq < 0 ? token : token.substring(0, eq)).toUpperCase(Locale.ROOT);
                String value = eq < 0 ? null : token.substring(eq + 1);
                if (!SmtpPathParser.isValidEsmtpKeyword(keyword)
                        || (value != null && !SmtpPathParser.isValidEsmtpValue(value))) {
                    conn.send("501 5.5.4 Syntax error in RCPT parameters");
                    return;
                }
                if (!seenKeywords.add(keyword)) {
                    conn.send("501 5.5.4 Duplicate RCPT parameter");
                    return;
                }
                if ("NOTIFY".equals(keyword) || "ORCPT".equals(keyword)) {
                    if (value == null) {
                        conn.send("501 5.5.4 " + keyword + " parameter requires a value");
                        return;
                    }
                } else {
                    conn.send("555 5.5.4 Unsupported RCPT parameter");
                    return;
                }
            }
        }

        MailAddress toAddr = new MailAddress(parsed.getAddress());

        String err = manager.checkRecipient(state, toAddr);
        if (err != null) {
            conn.send(err);
            return;
        }

        state.getMessage().addRecipient(toAddr);
        conn.send("250 OK");
    }
}
