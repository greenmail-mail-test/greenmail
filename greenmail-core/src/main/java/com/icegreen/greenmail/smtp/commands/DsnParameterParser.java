/*
 * Copyright (c) 2014 Wael Chatila / Icegreen Technologies. All Rights Reserved.
 * This software is released under the Apache license 2.0
 */
package com.icegreen.greenmail.smtp.commands;

import com.icegreen.greenmail.mail.DsnNotify;
import com.icegreen.greenmail.mail.DsnRet;

import java.util.Collections;
import java.util.EnumSet;
import java.util.Locale;
import java.util.Set;

/**
 * Parses and validates RFC 3461 DSN ESMTP parameters ({@code RET}, {@code ENVID},
 * {@code NOTIFY}, {@code ORCPT}) and {@code xtext} encoding.
 */
final class DsnParameterParser {

    /** RFC 3461 §4.4: ENVID parameter value must not exceed 100 characters. */
    static final int MAX_ENVID_LENGTH = 100;

    private DsnParameterParser() {
    }

    /**
     * Parses RFC 3461 §4.3 {@code RET} parameter value ({@code FULL} or {@code HDRS}, case-insensitive).
     *
     * @return the parsed {@link DsnRet}, or {@code null} if invalid
     */
    static DsnRet parseRet(String value) {
        if (value == null) {
            return null;
        }
        if ("FULL".equalsIgnoreCase(value)) {
            return DsnRet.FULL;
        }
        if ("HDRS".equalsIgnoreCase(value)) {
            return DsnRet.HDRS;
        }
        return null;
    }

    /**
     * Validates RFC 3461 §4.4 {@code ENVID} parameter value: non-empty {@code xtext}
     * up to {@value #MAX_ENVID_LENGTH} characters.
     */
    static boolean isValidEnvid(String value) {
        return value != null
            && !value.isEmpty()
            && value.length() <= MAX_ENVID_LENGTH
            && isValidXtext(value);
    }

    /**
     * Parses RFC 3461 §4.1 {@code NOTIFY} parameter value:
     * {@code "NEVER" / ( notify-list-element *( "," notify-list-element ) )}
     * where {@code notify-list-element = "SUCCESS" / "FAILURE" / "DELAY"}.
     *
     * @return an unmodifiable set of {@link DsnNotify} values, or {@code null} if invalid
     */
    static Set<DsnNotify> parseNotify(String value) {
        if (value == null || value.isEmpty()) {
            return null;
        }
        String[] parts = value.split(",", -1);
        EnumSet<DsnNotify> result = EnumSet.noneOf(DsnNotify.class);
        for (String part : parts) {
            if (part.isEmpty()) {
                return null;
            }
            DsnNotify notify;
            String upper = part.toUpperCase(Locale.ROOT);
            if ("NEVER".equals(upper)) {
                notify = DsnNotify.NEVER;
            } else if ("SUCCESS".equals(upper)) {
                notify = DsnNotify.SUCCESS;
            } else if ("FAILURE".equals(upper)) {
                notify = DsnNotify.FAILURE;
            } else if ("DELAY".equals(upper)) {
                notify = DsnNotify.DELAY;
            } else {
                return null;
            }
            if (!result.add(notify)) {
                // Duplicate notify element
                return null;
            }
        }
        if (result.contains(DsnNotify.NEVER) && result.size() > 1) {
            // RFC 3461 §4.1: NEVER cannot be combined with other notify values
            return null;
        }
        return Collections.unmodifiableSet(result);
    }

    /**
     * Validates RFC 3461 §4.2 {@code ORCPT} parameter value: {@code addr-type ";" xtext}.
     */
    static boolean isValidOrcpt(String value) {
        if (value == null || value.isEmpty()) {
            return false;
        }
        int semi = value.indexOf(';');
        if (semi <= 0 || semi == value.length() - 1) {
            return false;
        }
        String addrType = value.substring(0, semi);
        String origAddr = value.substring(semi + 1);
        return SmtpPathParser.isValidEsmtpKeyword(addrType) && isValidXtext(origAddr);
    }

    /**
     * Validates RFC 3461 §4 {@code xtext}: non-empty sequence of {@code xchar}
     * (ASCII 33..126 excluding {@code '+'} and {@code '='}) and {@code hexchar}
     * ({@code '+'} followed by two uppercase hex digits {@code 0-9} / {@code A-F}).
     */
    static boolean isValidXtext(String value) {
        if (value == null || value.isEmpty()) {
            return false;
        }
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c == '+') {
                if (i + 2 >= value.length()
                        || !isUpperHexDigit(value.charAt(i + 1))
                        || !isUpperHexDigit(value.charAt(i + 2))) {
                    return false;
                }
                i += 2;
            } else if (c < 33 || c > 126 || c == '=') {
                return false;
            }
        }
        return true;
    }

    private static boolean isUpperHexDigit(char c) {
        return (c >= '0' && c <= '9') || (c >= 'A' && c <= 'F');
    }
}
