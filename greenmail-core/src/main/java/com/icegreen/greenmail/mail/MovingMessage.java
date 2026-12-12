/*
 * Copyright (c) 2014 Wael Chatila / Icegreen Technologies. All Rights Reserved.
 * This software is released under the Apache license 2.0
 * This file has been used and modified.
 * Original file can be found on http://foedus.sourceforge.net
 */
package com.icegreen.greenmail.mail;

import com.icegreen.greenmail.smtp.auth.AuthenticationState;
import com.icegreen.greenmail.smtp.auth.LoginAuthenticationState;
import com.icegreen.greenmail.smtp.auth.PlainAuthenticationState;
import jakarta.mail.internet.MimeMessage;

import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;


/**
 * Contains information for delivering a mime email.
 */
public class MovingMessage {
    private AuthenticationState authenticationState;
    private MailAddress returnPath;
    private final Set<MailAddress> toAddresses = new HashSet<>();
    private MimeMessage message;
    private boolean smtpUtf8;
    private DsnRet dsnRet;
    private String dsnEnvid;
    private final Map<MailAddress, DsnRecipientParameters> dsnRecipients = new HashMap<>();

    /**
     * Retrieves the state object with the data used for authentication. Currently
     * {@link PlainAuthenticationState PLAIN} and {@link LoginAuthenticationState LOGIN}
     * authentication is supported. You can use this, for example, to retrieve the username
     * or password that was sent by the client.
     * <p>
     * Note that this will return {@code null} when no authentication was performed or needed.
     *
     * @return The state used by the AUTH command, if any.
     */
    public AuthenticationState getAuthenticationState() {
        return authenticationState;
    }

    /**
     * Retrieves the state object with the data used for authentication. Currently
     * {@link PlainAuthenticationState PLAIN} and {@link LoginAuthenticationState LOGIN}
     * authentication is supported. You can use this, for example, to retrieve the username
     * or password that was sent by the client.
     * <p>
     * Note that this will return {@code null} when no authentication was performed or needed.
     */
    public void setAuthenticationState(AuthenticationState authenticationState) {
        this.authenticationState = authenticationState;
    }

    /**
     * Retrieves the addresses from which the email was sent. Note that these are
     * the {@code RCPT TO} addresses from the SMTP envelope, not the {@code TO}
     * addresses from the mail header.
     * @return The address to which the mail is directed.
     */
    public Set<MailAddress> getToAddresses() {
        return toAddresses;
    }

    /**
     * Retrieves the contents of the mail message, including all mail headers and the body.
     * @return The message that was sent.
     */
    public MimeMessage getMessage() {
        return message;
    }

    /**
     * Retrieves the address from which the email was sent. Note that this is the
     * {@code MAIL FROM} address from the SMTP envelope, not the {@code FROM}
     * address(es) from the mail header.
     * @return The address from which the email was sent.
     */
    public MailAddress getReturnPath() {
        return returnPath;
    }

    /**
     * Sets or overwrites the address from which the email was sent. Note that this is
     * the {@code MAIL FROM} address from the SMTP envelope, not the {@code FROM}
     * address(es) from the mail header.
     * @param fromAddress The address from which the email was sent.
     */
    public void setReturnPath(MailAddress fromAddress) {
        this.returnPath = fromAddress;
    }

    /**
     * Adds an address from which the email was sent. Note that these are the {@code RCPT TO}
     * addresses from the SMTP envelope, not the {@code TO} addresses from the mail header.
     */
    public void addRecipient(MailAddress s) {
        toAddresses.add(s);
    }

    /**
     * Removes an address from the list of addresses from which the email was sent. Note
     * that these are the {@code RCPT TO} addresses from the SMTP envelope, not the {@code TO}
     * addresses from the mail header.
     */
    public void removeRecipient(MailAddress s) {
        toAddresses.remove(s);
        dsnRecipients.remove(s);
    }

    /**
     * Sets or overwrites the contents of the mail message, including all mail headers
     * and the body.
     * @param message The message that was sent.
     */
    public void setMimeMessage(MimeMessage message) {
        this.message = message;
    }

    public boolean isSmtpUtf8() {
        return smtpUtf8;
    }

    public void setSmtpUtf8(boolean smtputf8) {
        this.smtpUtf8 = smtputf8;
    }

    /**
     * Returns the RFC 3461 {@code RET} parameter ({@code FULL} or {@code HDRS}), or {@code null} if omitted.
     */
    public DsnRet getDsnRet() {
        return dsnRet;
    }

    /**
     * Sets the RFC 3461 {@code RET} parameter.
     */
    public void setDsnRet(DsnRet dsnRet) {
        this.dsnRet = dsnRet;
    }

    /**
     * Returns the RFC 3461 {@code ENVID} parameter value (in {@code xtext} form), or {@code null} if omitted.
     */
    public String getDsnEnvid() {
        return dsnEnvid;
    }

    /**
     * Sets the RFC 3461 {@code ENVID} parameter value (in {@code xtext} form).
     */
    public void setDsnEnvid(String dsnEnvid) {
        this.dsnEnvid = dsnEnvid;
    }

    /**
     * Returns the RFC 3461 per-recipient DSN parameters for the given recipient, or {@code null} if none were supplied.
     */
    public DsnRecipientParameters getDsnRecipientParameters(MailAddress recipient) {
        return dsnRecipients.get(recipient);
    }

    /**
     * Associates RFC 3461 per-recipient DSN parameters with the given recipient.
     */
    public void setDsnRecipientParameters(MailAddress recipient, DsnRecipientParameters params) {
        if (params == null) {
            dsnRecipients.remove(recipient);
        } else {
            dsnRecipients.put(recipient, params);
        }
    }

    /**
     * Returns an unmodifiable view of all per-recipient DSN parameters on this message.
     */
    public Map<MailAddress, DsnRecipientParameters> getDsnRecipients() {
        return Collections.unmodifiableMap(dsnRecipients);
    }

    @Override
    public String toString() {
        return "MovingMessage{" +
            "toAddresses=" + toAddresses +
            ", returnPath=" + returnPath +
            ", message=" + message +
            ", smtputf8=" + smtpUtf8 +
            '}';
    }
}
