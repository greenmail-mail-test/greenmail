/*
 * Copyright (c) 2014 Wael Chatila / Icegreen Technologies. All Rights Reserved.
 * This software is released under the Apache license 2.0
 * This file has been used and modified.
 * Original file can be found on http://foedus.sourceforge.net
 */
package com.icegreen.greenmail.user;

import com.icegreen.greenmail.imap.ImapHostManager;
import com.icegreen.greenmail.mail.MovingMessage;
import com.icegreen.greenmail.store.FolderException;
import jakarta.mail.internet.MimeMessage;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Locale;
import java.util.Objects;


public class UserImpl implements GreenMailUser {
    private static final char[] HEX_DIGITS = "0123456789abcdef".toCharArray();

    final String email;
    private final String normalizedEmail;
    private final String qualifiedMailboxName;
    final String login;
    String password;
    private final ImapHostManager imapHostManager;
    private TokenValidator tokenValidator;

    public UserImpl(String email, String login, String password, ImapHostManager imapHostManager) {
        this.email = Objects.requireNonNull(email, "email must not be null");
        this.normalizedEmail = normalizeEmail(this.email);
        this.qualifiedMailboxName = computeQualifiedMailboxName(this.normalizedEmail);
        this.tokenValidator = null;
        this.login = login;
        this.password = password;
        this.imapHostManager = imapHostManager;
    }

    private static String normalizeEmail(String email) {
        return email.trim().toLowerCase(Locale.ENGLISH);
    }

    private static String computeQualifiedMailboxName(String normalizedEmail) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                .digest(normalizedEmail.getBytes(StandardCharsets.UTF_8));
            char[] hex = new char[digest.length * 2];
            for (int i = 0; i < digest.length; i++) {
                int b = digest[i] & 0xff;
                hex[i * 2] = HEX_DIGITS[b >>> 4];
                hex[i * 2 + 1] = HEX_DIGITS[b & 0x0f];
            }
            return new String(hex);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 algorithm not available", e);
        }
    }

    @Override
    public void create() {
        try {
            imapHostManager.createPrivateMailAccount(this);
        } catch (FolderException e) {
            throw new IllegalStateException("Can not create user" + this, e);
        }
    }

    @Override
    public void delete() {
        imapHostManager.deletePrivateMailAccount(this);

    }

    @Override
    public void deliver(MovingMessage msg) {
        try {
            imapHostManager.getInbox(this).store(msg);
        } catch (Exception e) {
            throw new IllegalStateException("Can not deliver " + msg + " for user " + this, e);
        }
    }

    @Override
    public void deliver(MimeMessage msg) {
        try {
            imapHostManager.getInbox(this).store(msg);
        } catch (Exception e) {
            throw new IllegalStateException("Can not deliver " + msg + " for user " + this, e);
        }
    }

    @Override
    public String getEmail() {
        return email;
    }

    @Override
    public String getLogin() {
        if (null == login) {
            return email;
        }
        return login;
    }

    @Override
    public String getPassword() {
        return password;
    }

    @Override
    public void setPassword(String password) {
        this.password = password;
    }

    @Override
    public void authenticate(String pass) throws UserException {
        if (isTokenValidationAvailable()) {
            validateToken(pass);
            return;
        }
        validatePassword(pass);
    }

    private boolean isTokenValidationAvailable() {
        return tokenValidator != null;
    }

    private void validateToken(String pass) throws UserException {
        if (!tokenValidator.isValid(pass)) {
            throw new UserException("Invalid token");
        }
    }

    private void validatePassword(String pass) throws UserException {
        if (!Objects.equals(password, pass)) {
            throw new UserException("Invalid password");
        }
    }

    @Override
    public String getQualifiedMailboxName() {
        return qualifiedMailboxName;
    }

    public void setTokenValidator(TokenValidator validator) {
        this.tokenValidator = validator;
    }

    @Override
    public int hashCode() {
        return normalizedEmail.hashCode();
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) {
            return true;
        }
        if (!(o instanceof UserImpl)) {
            return false;
        }
        UserImpl that = (UserImpl) o;
        return this.normalizedEmail.equals(that.normalizedEmail);
    }

    @Override
    public String toString() {
        return "UserImpl{" +
                "email='" + email + '\'' +
                ", login='" + login + '\'' +
                '}';
    }
}
