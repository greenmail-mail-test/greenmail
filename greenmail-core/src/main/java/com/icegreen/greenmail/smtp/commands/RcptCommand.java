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

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * RCPT command.
 * <p>
 * <a href="https://tools.ietf.org/html/rfc2821.html#section-4.1.1.3">
 * https://tools.ietf.org/html/rfc2821.html#section-4.1.1.3</a>
 * <pre>
 * "RCPT TO:" ("<Postmaster@" domain ">" / "<Postmaster>" / Forward-Path)
 *            [SP Rcpt-parameters] CRLF
 * </pre>
 */
public class RcptCommand
        extends SmtpCommand {
    static final Pattern param = Pattern.compile("RCPT TO:\\s?<([^>]+)>.*",
            Pattern.CASE_INSENSITIVE);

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

        Matcher m = param.matcher(commandLine);

        if (m.matches()) {
            String to = m.group(1);
            if (to.trim().isEmpty()) {
                conn.send("501 Required syntax: 'RCPT TO:<email@host>'");
                return;
            }

            MailAddress toAddr = new MailAddress(to);

            String err = manager.checkRecipient(state, toAddr);
            if (err != null) {
                conn.send(err);
                return;
            }

            state.getMessage().addRecipient(toAddr);
            conn.send("250 OK");
        } else {
            conn.send("501 Required syntax: 'RCPT TO:<email@host>'");
        }
    }
}
