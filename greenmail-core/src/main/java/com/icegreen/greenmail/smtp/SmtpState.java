/*
 * Copyright (c) 2014 Wael Chatila / Icegreen Technologies. All Rights Reserved.
 * This software is released under the Apache license 2.0
 * This file has been used and modified.
 * Original file can be found on http://foedus.sourceforge.net
 */
package com.icegreen.greenmail.smtp;

import com.icegreen.greenmail.mail.MovingMessage;
import com.icegreen.greenmail.smtp.auth.AuthenticationState;

public class SmtpState {
    MovingMessage currentMessage;
    private String heloName;
    private boolean ehlo;
    private AuthenticationState authenticationState;
    private boolean mailTransactionActive;

    public SmtpState() {
        currentMessage = new MovingMessage();
    }

    public MovingMessage getMessage() {
        return currentMessage;
    }

    /**
     * Returns the domain/hostname provided by the client in {@code HELO}/{@code EHLO},
     * or {@code null} if not yet greeted (or after {@code STARTTLS}).
     *
     * @return the client greeting name, or {@code null}
     */
    public String getHeloName() {
        return heloName;
    }

    /**
     * Sets the domain/hostname provided by the client in {@code HELO}/{@code EHLO}.
     *
     * @param heloName the client greeting name, or {@code null}
     */
    public void setHeloName(String heloName) {
        this.heloName = heloName;
    }

    /**
     * Returns whether the client has issued a valid {@code HELO} or {@code EHLO}
     * in the current session (or since the last {@code STARTTLS}).
     *
     * @return {@code true} if a greeting name is set
     */
    public boolean isGreeted() {
        return heloName != null;
    }

    /**
     * Returns whether the client greeted with {@code EHLO} (Extended SMTP) rather than {@code HELO}.
     *
     * @return {@code true} if the current session greeting was {@code EHLO}
     */
    public boolean isEhlo() {
        return ehlo;
    }

    /**
     * Sets whether the current session greeting was {@code EHLO}.
     *
     * @param ehlo {@code true} for {@code EHLO}, {@code false} for {@code HELO}
     */
    public void setEhlo(boolean ehlo) {
        this.ehlo = ehlo;
    }

    /**
     * Returns the session authentication state established by a successful {@code AUTH} command,
     * or {@code null} if the session is not authenticated.
     *
     * @return the session authentication state, or {@code null}
     */
    public AuthenticationState getAuthenticationState() {
        return authenticationState;
    }

    /**
     * Sets the session authentication state and updates the current message accordingly.
     *
     * @param authenticationState the authentication state, or {@code null} to clear it
     */
    public void setAuthenticationState(AuthenticationState authenticationState) {
        this.authenticationState = authenticationState;
        if (currentMessage != null) {
            currentMessage.setAuthenticationState(authenticationState);
        }
    }

    /**
     * Returns whether this SMTP session has been authenticated.
     *
     * @return {@code true} if authenticated
     */
    public boolean isAuthenticated() {
        return authenticationState != null;
    }

    /**
     * Clears the session authentication state (e.g. on {@code STARTTLS} or session close).
     */
    public void clearAuthenticationState() {
        setAuthenticationState(null);
    }

    /**
     * Marks a mail transaction as active (after a valid {@code MAIL} command,
     * including the null reverse-path {@code MAIL FROM:<>}).
     */
    public void startMailTransaction() {
        mailTransactionActive = true;
    }

    /**
     * Returns whether a mail transaction is currently active.
     *
     * @return {@code true} if {@code MAIL} has started a transaction
     */
    public boolean isMailTransactionActive() {
        return mailTransactionActive || (currentMessage != null && currentMessage.getReturnPath() != null);
    }

    /**
     * Returns whether at least one recipient has been added to the current mail transaction.
     *
     * @return {@code true} if the current message has at least one recipient
     */
    public boolean hasRecipients() {
        return currentMessage != null && !currentMessage.getToAddresses().isEmpty();
    }

    /**
     * To destroy a half-constructed message and end any active mail transaction
     * while preserving the session greeting and authentication state.
     */
    public void clearMessage() {
        mailTransactionActive = false;
        currentMessage = new MovingMessage();
        currentMessage.setAuthenticationState(authenticationState);
    }

    /**
     * Resets all session and transaction state (greeting, authentication, and current message),
     * as required on {@code STARTTLS} or session close.
     */
    public void resetSession() {
        heloName = null;
        ehlo = false;
        authenticationState = null;
        clearMessage();
    }
}