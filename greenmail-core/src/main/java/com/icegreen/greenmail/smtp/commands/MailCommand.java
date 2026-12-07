/*
 * Copyright (c) 2014 Wael Chatila / Icegreen Technologies. All Rights Reserved.
 * This software is released under the Apache license 2.0
 * This file has been used and modified.
 * Original file can be found on http://foedus.sourceforge.net
 */
package com.icegreen.greenmail.smtp.commands;

import com.icegreen.greenmail.mail.MailAddress;
import com.icegreen.greenmail.mail.MovingMessage;
import com.icegreen.greenmail.smtp.SmtpConnection;
import com.icegreen.greenmail.smtp.SmtpManager;
import com.icegreen.greenmail.smtp.SmtpState;

import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;


/**
 * MAIL command.
 * <p>
 * <a href="https://tools.ietf.org/html/rfc2821.html#section-4.1.1.2">
 * https://tools.ietf.org/html/rfc2821.html#section-4.1.1.2</a>
 */
public class MailCommand
        extends SmtpCommand {
    // "MAIL FROM:" ("<>" / Reverse-Path)
    //                      [SP Mail-parameters] CRLF
    static final Pattern PARAM = Pattern.compile("MAIL FROM:\\s?<([^>]*)>(.*)",
            Pattern.CASE_INSENSITIVE);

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

        Matcher m = PARAM.matcher(commandLine);
        if (m.matches()) {
            String from = m.group(1);
            String parameters = m.group(2);

            MailAddress fromAddr = null;
            if (!from.isEmpty()) {
                fromAddr = new MailAddress(from);
                String err = manager.checkSender(state, fromAddr);
                if (err != null) {
                    conn.send(err);
                    return;
                }
            }

            state.clearMessage();
            state.startMailTransaction();
            MovingMessage msg = state.getMessage();
            if (fromAddr != null) {
                msg.setReturnPath(fromAddr);
            }

            if (parameters != null && parameters.toUpperCase(Locale.ROOT).contains("SMTPUTF8")) {
                msg.setSmtpUtf8(true);
            }

            conn.send("250 OK");
        } else {
            conn.send("501 Required syntax: 'MAIL FROM:<email@host>'");
        }
    }
}
