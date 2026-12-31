/*
 * Copyright (c) 2014 Wael Chatila / Icegreen Technologies. All Rights Reserved.
 * This software is released under the Apache license 2.0
 * This file has been modified by the copyright holder.
 * Original file can be found at http://james.apache.org
 */
package com.icegreen.greenmail.imap;

import com.icegreen.greenmail.imap.commands.CommandParser;
import com.icegreen.greenmail.imap.commands.ImapCommand;
import com.icegreen.greenmail.imap.commands.ImapCommandFactory;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.net.ssl.SSLException;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.SocketTimeoutException;

/**
 * @author Darrell DeBoer &lt;darrell@apache.org&gt;
 */
public final class ImapRequestHandler {
    static final int MAX_DRAIN_LINE_LENGTH = 65536;
    private final Logger log = LoggerFactory.getLogger(getClass());
    private final ImapCommandFactory imapCommands = new ImapCommandFactory();
    private final CommandParser parser = new CommandParser();
    private static final String REQUEST_SYNTAX = "Protocol Error: Was expecting <tag SPACE command [arguments]>";
    private static final String AUTOLOGOUT_MESSAGE = "Autologout; idle for too long";
    private static final String LINE_TOO_LONG_MESSAGE = "Command line too long";

    /**
     * This method parses commands read off the wire in handleConnection.
     * Actual processing of the command (possibly including additional back and
     * forth communication with the client) is delegated to one of a number of
     * command specific handler methods.  The primary purpose of this method is
     * to parse the raw command string to determine exactly which handler should
     * be called.  It returns true if expecting additional commands, false otherwise.
     *
     * @param input stream containing commands
     * @param output stream for response
     * @param session current IMAP session (state)
     * @return whether additional commands are expected.
     */
    public boolean handleRequest(InputStream input,
                                 OutputStream output,
                                 ImapSession session)
            throws ProtocolException {
        ImapRequestLineReader request = new ImapRequestLineReader(input, output);
        try {
            request.nextChar();
        } catch (ProtocolException e) {
            handleTransportReadFailure(e, new ImapResponse(output), session);
            return false;
        }

        if (isHandlerQuitting(session)) {
            return false;
        }

        ImapResponse response = new ImapResponse(output);

        if (!doProcessRequest(request, response, session)) {
            return false;
        }

        if (isClosing(session)) {
            return false;
        }

        // Consume the rest of the line, throwing away any extras. This allows us
        // to clean up after a protocol error.
        try {
            if (!request.consumeLine(MAX_DRAIN_LINE_LENGTH)) {
                log.debug("IMAP line drain limit ({}) exceeded, closing connection", MAX_DRAIN_LINE_LENGTH);
                closeWithBye(LINE_TOO_LONG_MESSAGE, response, session);
                return false;
            }
        } catch (ProtocolException e) {
            handleTransportReadFailure(e, response, session);
            return false;
        }

        return true;
    }

    private boolean doProcessRequest(ImapRequestLineReader request,
                                     ImapResponse response,
                                     ImapSession session) {
        String tag;
        String commandName;

        // RFC 3501 §9: command = tag SP (command-any / command-auth / command-nonauth / command-select) CRLF
        // Reject leading whitespace or empty line before tag with untagged BAD.
        try {
            char first = request.nextChar();
            if (first == ' ' || first == '\t' || first == '\r' || first == '\n') {
                if (isHandlerQuitting(session)) {
                    return false;
                }
                response.badResponse(REQUEST_SYNTAX);
                return true;
            }
            tag = parser.tag(request);
        } catch (ProtocolException e) {
            if (e.getCause() instanceof IOException) {
                handleTransportReadFailure(e, response, session);
                return false;
            }
            if (isHandlerQuitting(session)) {
                return false;
            }
            response.badResponse(REQUEST_SYNTAX);
            return true;
        }
        response.setTag(tag);

        try {
            commandName = parser.atom(request);
        } catch (ProtocolException e) {
            if (e.getCause() instanceof IOException) {
                handleTransportReadFailure(e, response, session);
                return false;
            }
            if (isHandlerQuitting(session)) {
                return false;
            }
            response.commandError(REQUEST_SYNTAX);
            return true;
        }

        if (isHandlerQuitting(session)) {
            return false;
        }

        ImapCommand command = imapCommands.getCommand(commandName);
        if (command == null) {
            log.debug("Command '{}' not valid", commandName);
            response.commandError("Invalid command.");
            return true;
        }

        if (!command.validForState(session.getState())) {
            if (isHandlerQuitting(session)) {
                return false;
            }
            log.debug("Command '{}' not valid in this state {}", commandName, session.getState());
            response.commandError("Command " + command.getName() + " not valid in this state");
            return true;
        }

        command.process(request, response, session);
        return true;
    }

    private boolean isHandlerQuitting(ImapSession session) {
        return session.getHandler() != null && session.getHandler().isQuitting();
    }

    private boolean isClosing(ImapSession session) {
        return session.getState() == ImapSessionState.LOGOUT || isHandlerQuitting(session);
    }

    private void handleTransportReadFailure(ProtocolException e, ImapResponse response, ImapSession session) {
        Throwable cause = e.getCause();
        if (cause instanceof SocketTimeoutException) {
            if (!isClosing(session)) {
                log.debug("Socket timeout on IMAP connection, closing");
                closeWithBye(AUTOLOGOUT_MESSAGE, response, session);
            }
            return;
        }
        if (cause instanceof EOFException) {
            return;
        }
        if (cause instanceof SSLException && !isClosing(session)) {
            log.debug("TLS handshake or transport failed for IMAP connection", cause);
        } else if (cause instanceof IOException && !isClosing(session)) {
            log.debug("I/O error reading from IMAP connection", cause);
        }
    }

    private void closeWithBye(String message, ImapResponse response, ImapSession session) {
        if (session.getHandler() != null) {
            session.closeConnection(message);
        } else {
            response.byeResponse(message);
            session.closeConnection();
        }
    }
}
