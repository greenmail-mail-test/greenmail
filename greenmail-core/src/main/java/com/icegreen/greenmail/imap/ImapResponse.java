/*
 * Copyright (c) 2014 Wael Chatila / Icegreen Technologies. All Rights Reserved.
 * This software is released under the Apache license 2.0
 * This file has been modified by the copyright holder.
 * Original file can be found at http://james.apache.org
 */
package com.icegreen.greenmail.imap;

import com.icegreen.greenmail.imap.commands.ImapCommand;
import com.icegreen.greenmail.store.MessageFlags;
import com.icegreen.greenmail.util.EncodingUtil;
import com.icegreen.greenmail.util.InternetPrintWriter;

import jakarta.mail.Flags;
import java.io.OutputStream;

/**
 * Class providing methods to send response messages from the server
 * to the client.
 */
public class ImapResponse implements ImapConstants {
    private static final String DEFAULT_OK_TEXT = "OK";
    private static final String DEFAULT_BAD_TEXT = "Protocol error";
    private static final String DEFAULT_BYE_TEXT = "Connection closing";
    private static final String PERMANENT_FLAGS_TEXT = "Flags permitted.";
    private static final String NO_PERMANENT_FLAGS_TEXT = "No permanent flags permitted.";

    private final OutputStream output;
    private final InternetPrintWriter writer;
    private String tag = UNTAGGED;

    public ImapResponse(OutputStream output) {
        this.output = output;
        this.writer = InternetPrintWriter.createForEncoding(output, true, EncodingUtil.CHARSET_EIGHT_BIT_ENCODING);
    }

    public void setTag(String tag) {
        synchronized (output) {
            this.tag = tag;
        }
    }

    /**
     * Writes a standard tagged OK response on completion of a command.
     * Response is written as:
     * <pre>     a01 OK COMMAND_NAME completed.</pre>
     *
     * @param command The ImapCommand which was completed.
     */
    public void commandComplete(ImapCommand command) {
        commandComplete(command, null);
    }

    /**
     * Writes a standard tagged OK response on completion of a command,
     * with a response code (e.g. READ-WRITE)
     * Response is written as:
     * <pre>     a01 OK [responseCode] COMMAND_NAME completed.</pre>
     *
     * @param command      The ImapCommand which was completed.
     * @param responseCode A string response code to send to the client.
     */
    public void commandComplete(ImapCommand command, String responseCode) {
        synchronized (output) {
            tag();
            message(OK);
            responseCode(responseCode);
            commandName(command);
            message("completed.");
            end();
        }
    }

    /**
     * Writes a standard NO response on command failure, together with a
     * descriptive message.
     * Response is written as:
     * <pre>     a01 NO COMMAND_NAME failed. &lt;reason&gt;</pre>
     *
     * @param command The ImapCommand which failed.
     * @param reason  A message describing why the command failed.
     */
    public void commandFailed(ImapCommand command, String reason) {
        commandFailed(command, null, reason);
    }

    /**
     * Writes a standard NO response on command failure, together with a
     * descriptive message.
     * Response is written as:
     * <pre>     a01 NO [responseCode] COMMAND_NAME failed. &lt;reason&gt;</pre>
     *
     * @param command      The ImapCommand which failed.
     * @param responseCode The Imap response code to send.
     * @param reason       A message describing why the command failed.
     */
    public void commandFailed(ImapCommand command,
                              String responseCode,
                              String reason) {
        synchronized (output) {
            tag();
            message(NO);
            responseCode(responseCode);
            commandName(command);
            message("failed.");
            message(stripLineBreaks(reason));
            end();
        }
    }

    /**
     * Writes a standard BAD response on command error, together with a
     * descriptive message.
     * Response is written as:
     * <pre>     a01 BAD &lt;message&gt;</pre>
     *
     * @param message The descriptive error message.
     */
    public void commandError(String message) {
        String sanitized = stripLineBreaks(message);
        if (sanitized == null || sanitized.isEmpty()) {
            sanitized = DEFAULT_BAD_TEXT;
        }
        synchronized (output) {
            tag();
            message(BAD);
            message(sanitized);
            end();
        }
    }

    /**
     * Writes a standard untagged BAD response, together with a descriptive message.
     */
    public void badResponse(String message) {
        String sanitized = stripLineBreaks(message);
        if (sanitized == null || sanitized.isEmpty()) {
            sanitized = DEFAULT_BAD_TEXT;
        }
        synchronized (output) {
            untagged();
            message(BAD);
            message(sanitized);
            end();
        }
    }

    /**
     * Writes an untagged OK response, with the supplied response code,
     * and an optional message (falling back to non-empty text per RFC 3501 §9 {@code resp-text}).
     *
     * @param responseCode The response code, included in [].
     * @param message      The message to follow the []
     */
    public void okResponse(String responseCode, String message) {
        String sanitized = stripLineBreaks(message);
        if (sanitized == null || sanitized.isEmpty()) {
            sanitized = DEFAULT_OK_TEXT;
        }
        synchronized (output) {
            untagged();
            message(OK);
            responseCode(responseCode);
            message(sanitized);
            end();
        }
    }

    public void flagsResponse(Flags flags) {
        synchronized (output) {
            untagged();
            message("FLAGS");
            message(MessageFlags.format(flags));
            end();
        }
    }

    public void existsResponse(int count) {
        synchronized (output) {
            untagged();
            message(count);
            message("EXISTS");
            end();
        }
    }

    public void recentResponse(int count) {
        synchronized (output) {
            untagged();
            message(count);
            message("RECENT");
            end();
        }
    }

    public void expungeResponse(int msn) {
        synchronized (output) {
            untagged();
            message(msn);
            message("EXPUNGE");
            end();
        }
    }

    public void fetchResponse(int msn, String msgData) {
        synchronized (output) {
            untagged();
            message(msn);
            message("FETCH");
            message('(' + msgData + ')');
            end();
        }
    }

    public void commandResponse(ImapCommand command, String message) {
        synchronized (output) {
            untagged();
            commandName(command);
            message(message);
            end();
        }
    }

    /**
     * Writes the message provided to the client, prepended with the
     * request tag.
     *
     * @param message The message to write to the client.
     */
    public void taggedResponse(String message) {
        synchronized (output) {
            tag();
            message(message);
            end();
        }
    }

    /**
     * Writes the message provided to the client, prepended with the
     * untagged marker "*".
     *
     * @param message The message to write to the client.
     */
    public void untaggedResponse(String message) {
        synchronized (output) {
            untagged();
            message(message);
            end();
        }
    }

    public void byeResponse(String message) {
        String sanitized = stripLineBreaks(message);
        if (sanitized == null || sanitized.isEmpty()) {
            sanitized = DEFAULT_BYE_TEXT;
        }
        untaggedResponse(BYE + SP + sanitized);
    }

    /**
     * Writes an empty IMAP command continuation request ({@code "+ \r\n"}) for SASL exchanges
     * (RFC 3501 §6.2.2 / §7.5).
     */
    public void continuationResponse() {
        synchronized (output) {
            writer.print("+ ");
            end();
        }
    }

    /**
     * Writes an IMAP command continuation request ({@code "+ <message>\r\n"})
     * per RFC 3501 §7.5 / RFC 2177 §3.
     *
     * @param message descriptive continuation text (e.g. {@code "idling"}).
     */
    public void continuationResponse(String message) {
        String sanitized = stripLineBreaks(message);
        if (sanitized == null || sanitized.isEmpty()) {
            continuationResponse();
            return;
        }
        synchronized (output) {
            writer.print("+");
            message(sanitized);
            end();
        }
    }

    /**
     * Flushes the underlying writer and returns {@code true} if an output error occurred.
     */
    public boolean checkError() {
        synchronized (output) {
            return writer.checkError();
        }
    }

    private void untagged() {
        writer.print(UNTAGGED);
    }

    private void tag() {
        writer.print(tag);
    }

    private void commandName(ImapCommand command) {
        String name = command.getName();
        writer.print(SP);
        writer.print(name);
    }

    private void message(String message) {
        if (message != null && !message.isEmpty()) {
            writer.print(SP);
            writer.print(message);
        }
    }

    private void message(int number) {
        writer.print(SP);
        writer.print(number);
    }

    private void responseCode(String responseCode) {
        String sanitized = sanitizeResponseCode(responseCode);
        if (sanitized != null && !sanitized.isEmpty()) {
            writer.print(" [");
            writer.print(sanitized);
            writer.print("]");
        }
    }

    private static String sanitizeResponseCode(String responseCode) {
        if (responseCode == null || responseCode.isEmpty()) {
            return responseCode;
        }
        if (responseCode.indexOf('\r') < 0 && responseCode.indexOf('\n') < 0
                && responseCode.indexOf('\0') < 0 && responseCode.indexOf(']') < 0) {
            return responseCode;
        }
        StringBuilder sb = new StringBuilder(responseCode.length());
        for (int i = 0; i < responseCode.length(); i++) {
            char c = responseCode.charAt(i);
            if (c != '\r' && c != '\n' && c != '\0' && c != ']') {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    private void end() {
        writer.println();
        writer.flush();
    }

    /**
     * Removes CR, LF, and NUL from a free-text response message (RFC 3501 §9 {@code TEXT-CHAR}).
     * NO/BAD/OK/BYE responses can echo client-supplied values back (a mailbox name in
     * "No such folder : &lt;name&gt;", the LOGIN user id, a SEARCH charset), and those values can
     * carry CR/LF when sent as an IMAP literal. Dropping line breaks and NUL keeps the reason on
     * a single valid line so it cannot forge extra response lines in the stream the client parses.
     */
    static String stripLineBreaks(String message) {
        if (message == null || (message.indexOf('\r') < 0 && message.indexOf('\n') < 0 && message.indexOf('\0') < 0)) {
            return message;
        }
        StringBuilder sb = new StringBuilder(message.length());
        for (int i = 0; i < message.length(); i++) {
            char c = message.charAt(i);
            if (c != '\r' && c != '\n' && c != '\0') {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    public void permanentFlagsResponse(Flags flags) {
        String formatted = MessageFlags.format(flags);
        String text = "()".equals(formatted) ? NO_PERMANENT_FLAGS_TEXT : PERMANENT_FLAGS_TEXT;
        okResponse("PERMANENTFLAGS " + formatted, text);
    }
}
