/*
 * Copyright (c) 2014 Wael Chatila / Icegreen Technologies. All Rights Reserved.
 * This software is released under the Apache license 2.0
 */
package com.icegreen.greenmail.smtp.commands;

/**
 * Parses {@code MAIL FROM:<path> [SP params]} and {@code RCPT TO:<path> [SP params]}
 * command lines, handling quoted local-parts containing {@code '>'} and requiring a
 * separating space before ESMTP parameters (RFC 5321 §4.1.1.2, §4.1.1.3, §4.1.2).
 */
final class SmtpPathParser {

    static final class ParsedPath {
        private final String address;
        private final String parameters;

        ParsedPath(String address, String parameters) {
            this.address = address;
            this.parameters = parameters;
        }

        String getAddress() {
            return address;
        }

        String getParameters() {
            return parameters;
        }
    }

    private SmtpPathParser() {
    }

    /**
     * Parses a command line starting with {@code prefix} (case-insensitive, e.g. {@code "MAIL FROM:"}
     * or {@code "RCPT TO:"}), followed by an optional single space, an angle-bracketed path
     * (supporting quoted local-parts with escaped characters and {@code '>'}), and optional
     * space-separated ESMTP parameters.
     *
     * @param commandLine the raw SMTP command line
     * @param prefix      the required prefix (e.g. {@code "MAIL FROM:"} or {@code "RCPT TO:"})
     * @return the parsed path and optional parameters string (empty if none), or {@code null} on syntax error
     */
    static ParsedPath parse(String commandLine, String prefix) {
        if (commandLine == null || !commandLine.regionMatches(true, 0, prefix, 0, prefix.length())) {
            return null;
        }
        int pos = prefix.length();
        // Allow an optional single space after ':' for compatibility with legacy clients/tests
        if (pos < commandLine.length() && commandLine.charAt(pos) == ' ') {
            pos++;
        }
        if (pos >= commandLine.length() || commandLine.charAt(pos) != '<') {
            return null;
        }

        int pathStart = pos + 1;
        boolean inQuotes = false;
        boolean escaped = false;
        int pathEnd = -1;
        for (int i = pathStart; i < commandLine.length(); i++) {
            char c = commandLine.charAt(i);
            if (escaped) {
                escaped = false;
            } else if (inQuotes) {
                if (c == '\\') {
                    escaped = true;
                } else if (c == '"') {
                    inQuotes = false;
                }
            } else {
                if (c == '"') {
                    inQuotes = true;
                } else if (c == '>') {
                    pathEnd = i;
                    break;
                } else if (c == '<') {
                    return null;
                }
            }
        }
        if (pathEnd < 0 || inQuotes || escaped) {
            return null;
        }

        String address = commandLine.substring(pathStart, pathEnd);
        int afterEnd = pathEnd + 1;
        if (afterEnd == commandLine.length()) {
            return new ParsedPath(address, "");
        }
        // RFC 5321 §4.1.1.2 / §4.1.1.3: ESMTP parameters must be preceded by SP
        if (commandLine.charAt(afterEnd) != ' ') {
            return null;
        }
        String parameters = commandLine.substring(afterEnd + 1);
        if (parameters.isEmpty()) {
            return null;
        }
        return new ParsedPath(address, parameters);
    }

    /**
     * Checks whether {@code keyword} matches the RFC 5321 §4.1.2 {@code esmtp-keyword} grammar:
     * {@code (ALPHA / DIGIT) *(ALPHA / DIGIT / "-")}.
     */
    static boolean isValidEsmtpKeyword(String keyword) {
        if (keyword == null || keyword.isEmpty()) {
            return false;
        }
        for (int i = 0; i < keyword.length(); i++) {
            char c = keyword.charAt(i);
            boolean alphaNum = (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9');
            if (!alphaNum && !(i > 0 && c == '-')) {
                return false;
            }
        }
        return true;
    }

    /**
     * Checks whether {@code value} is a non-empty ESMTP parameter value
     * (excluding SP, CTLs, DEL, and {@code '='}; allows UTF-8 for SMTPUTF8 compatibility).
     */
    static boolean isValidEsmtpValue(String value) {
        if (value == null || value.isEmpty()) {
            return false;
        }
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c < 33 || c == 127 || c == '=') {
                return false;
            }
        }
        return true;
    }
}
