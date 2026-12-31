/*
 * Copyright (c) 2014 Wael Chatila / Icegreen Technologies. All Rights Reserved.
 * This software is released under the Apache license 2.0
 * This file has been modified by the copyright holder.
 * Original file can be found at http://james.apache.org
 */
package com.icegreen.greenmail.store;

import jakarta.mail.Flags;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * IMAP system-flag constants, keyword validation, and wire formatting helpers for {@link Flags}.
 * <p>Reference: <a href="https://www.rfc-editor.org/rfc/rfc3501#section-2.3.2">RFC 3501 §2.3.2</a> and
 * <a href="https://www.rfc-editor.org/rfc/rfc3501#section-9">RFC 3501 §9</a>.
 *
 * @author <a href="mailto:charles@benett1.demon.co.uk">Charles Benett</a>
 */
public class MessageFlags {
    /**
     * All six RFC 3501 system flags. Retained for backward compatibility; prefer {@link #allFlags()}
     * to obtain an isolated mutable copy.
     */
    public static final Flags ALL_FLAGS = allFlags();

    public static final String ANSWERED = "\\ANSWERED";
    public static final String DELETED = "\\DELETED";
    public static final String DRAFT = "\\DRAFT";
    public static final String FLAGGED = "\\FLAGGED";
    public static final String SEEN = "\\SEEN";
    public static final String RECENT = "\\RECENT";

    protected MessageFlags() {
        // Not instantiable
    }

    /**
     * Returns a fresh {@link Flags} instance containing all six RFC 3501 §2.3.2 system flags.
     *
     * @return a new {@link Flags} instance containing all system flags
     */
    public static Flags allFlags() {
        Flags flags = new Flags();
        flags.add(Flags.Flag.ANSWERED);
        flags.add(Flags.Flag.DELETED);
        flags.add(Flags.Flag.DRAFT);
        flags.add(Flags.Flag.FLAGGED);
        flags.add(Flags.Flag.RECENT);
        flags.add(Flags.Flag.SEEN);
        return flags;
    }

    /**
     * Validates an IMAP {@code flag-keyword} per RFC 3501 §9 ({@code flag-keyword = atom}, i.e.
     * one or more {@code ATOM-CHAR} octets excluding CTLs, SP, and atom-specials).
     *
     * @param keyword the candidate keyword string
     * @return {@code true} if {@code keyword} is a valid RFC 3501 atom keyword
     */
    public static boolean isValidKeyword(String keyword) {
        if (keyword == null || keyword.isEmpty()) {
            return false;
        }
        for (int i = 0; i < keyword.length(); i++) {
            if (!isAtomChar(keyword.charAt(i))) {
                return false;
            }
        }
        return true;
    }

    private static boolean isAtomChar(char ch) {
        return ch > 0x20 && ch < 0x7F
                && ch != '(' && ch != ')' && ch != '{'
                && ch != '%' && ch != '*'
                && ch != '"' && ch != '\\'
                && ch != ']';
    }

    private static boolean isSystemFlagName(String flag) {
        return ANSWERED.equalsIgnoreCase(flag)
                || DELETED.equalsIgnoreCase(flag)
                || DRAFT.equalsIgnoreCase(flag)
                || FLAGGED.equalsIgnoreCase(flag)
                || RECENT.equalsIgnoreCase(flag)
                || SEEN.equalsIgnoreCase(flag);
    }

    private static boolean isValidExtensionFlag(String flag) {
        return flag != null
                && flag.length() > 1
                && flag.charAt(0) == '\\'
                && !isSystemFlagName(flag)
                && isValidKeyword(flag.substring(1));
    }

    /**
     * Returns an IMAP wire-formatted parenthesized flag list (RFC 3501 §§2.3.2, 9) for the given flags.
     * <p>
     * Returns {@code "()"} when {@code flags} is {@code null} or empty. User flags are filtered to
     * valid RFC 3501 {@code flag-keyword} / {@code flag-extension} atoms (preventing wire-framing
     * corruption or duplicate system flags) and emitted in deterministic order.
     *
     * @param flags the flags to format (may be {@code null})
     * @return IMAP formatted flag list, e.g. {@code "(\\Answered \\Seen $Forwarded)"}
     */
    public static String format(Flags flags) {
        if (flags == null) {
            return "()";
        }
        StringBuilder buf = new StringBuilder();
        buf.append('(');
        if (flags.contains(Flags.Flag.ANSWERED)) {
            buf.append("\\Answered ");
        }
        if (flags.contains(Flags.Flag.DELETED)) {
            buf.append("\\Deleted ");
        }
        if (flags.contains(Flags.Flag.DRAFT)) {
            buf.append("\\Draft ");
        }
        if (flags.contains(Flags.Flag.FLAGGED)) {
            buf.append("\\Flagged ");
        }
        if (flags.contains(Flags.Flag.RECENT)) {
            buf.append("\\Recent ");
        }
        if (flags.contains(Flags.Flag.SEEN)) {
            buf.append("\\Seen ");
        }
        if (flags.contains(Flags.Flag.USER)) {
            buf.append("\\* ");
        }
        String[] userFlags = flags.getUserFlags();
        if (userFlags != null && userFlags.length > 0) {
            List<String> validUserFlags = new ArrayList<>(userFlags.length);
            for (String uf : userFlags) {
                if (isValidKeyword(uf) || isValidExtensionFlag(uf)) {
                    validUserFlags.add(uf);
                }
            }
            if (validUserFlags.size() > 1) {
                Collections.sort(validUserFlags);
            }
            for (String uf : validUserFlags) {
                buf.append(uf).append(' ');
            }
        }
        // Remove the trailing space, if necessary.
        if (buf.length() > 1) {
            buf.setLength(buf.length() - 1);
        }
        buf.append(')');
        return buf.toString();
    }
}

