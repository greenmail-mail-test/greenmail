/*
 * Copyright (c) 2014 Wael Chatila / Icegreen Technologies. All Rights Reserved.
 * This software is released under the Apache license 2.0
 * This file has been modified by the copyright holder.
 * Original file can be found at http://james.apache.org
 */
package com.icegreen.greenmail.imap.commands;

import com.icegreen.greenmail.imap.*;
import com.icegreen.greenmail.store.FolderException;
import com.icegreen.greenmail.store.MailFolder;
import com.icegreen.greenmail.user.GreenMailUser;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.SocketTimeoutException;

/**
 * Base class for all command implementations. This class provides common
 * core functionality useful for all {@link com.icegreen.greenmail.imap.commands.ImapCommand} implementations.
 *
 * @author Darrell DeBoer <darrell@apache.org>
 */
abstract class CommandTemplate
        implements ImapCommand, ImapConstants {
    protected final Logger log = LoggerFactory.getLogger(getClass());
    protected CommandParser parser = new CommandParser();
    private final String name;
    private final String argSyntax;

    CommandTemplate(String name, String argSyntax) {
        this.name = name;
        this.argSyntax = argSyntax;
    }

    /**
     * By default, valid in any non-logout state (unless overridden by subclass).
     *
     * @see com.icegreen.greenmail.imap.commands.ImapCommand#validForState
     */
    @Override
    public boolean validForState(ImapSessionState state) {
        return state != ImapSessionState.LOGOUT;
    }

    /**
     * Template methods for handling command processing. This method reads
     * argument values (validating them), and checks the request for correctness.
     * If correct, the command processing is delegated to the specific command
     * implementation.
     *
     * @see ImapCommand#process
     */
    @Override
    public void process(ImapRequestLineReader request,
                        ImapResponse response,
                        ImapSession session) {
        try {
            doProcess(request, response, session);
        } catch (FolderException e) {
            log.warn("Error processing command", e);
            response.commandFailed(getResponseCommand(), e.getResponseCode(), e.getMessage());
        } catch (AuthorizationException e) {
            log.warn("Error processing command due to authentication", e);
            String msg = "Authorization error: Lacking permissions to perform requested operation.";
            response.commandFailed(getResponseCommand(), msg);
        } catch (ProtocolException e) {
            if (e.getCause() instanceof SocketTimeoutException) {
                if (session.getHandler() == null || !session.getHandler().isQuitting()) {
                    log.debug("Socket timeout while processing command {}", getName(), e.getCause());
                    if (session.getHandler() != null) {
                        session.closeConnection("Autologout; idle for too long");
                    } else {
                        response.byeResponse("Autologout; idle for too long");
                        session.closeConnection();
                    }
                }
                return;
            }
            if (e.getCause() instanceof IOException) {
                if (session.getHandler() == null || !session.getHandler().isQuitting()) {
                    log.debug("I/O error while processing command {}", getName(), e.getCause());
                }
                session.closeConnection();
                return;
            }
            String detail = e.getMessage();
            String msg = (detail != null && !detail.isEmpty() ? detail + " " : "")
                    + "Command should be '" + getExpectedMessage() + '\'';
            log.warn("Error processing command: {}", msg, e);
            response.commandError(msg);
            if (e.isCloseConnection()) {
                String byeReason = (detail != null && !detail.isEmpty()) ? detail : "Protocol error";
                if (session.getHandler() != null) {
                    session.closeConnection(byeReason);
                } else {
                    response.byeResponse(byeReason);
                    session.closeConnection();
                }
            }
        }
    }

    /**
     * This is the method overridden by specific command implementations to
     * perform commend-specific processing.
     *
     * @param request  The client request
     * @param response The server response
     * @param session  The current client session
     */
    protected abstract void doProcess(ImapRequestLineReader request,
                                      ImapResponse response,
                                      ImapSession session)
            throws ProtocolException, FolderException, AuthorizationException;

    /**
     * Returns the command identity used when formatting tagged {@code NO} responses from
     * exceptions caught by {@link #process}. Wrapper commands such as {@link UidCommand}
     * override this to report {@code UID <subcommand>}.
     */
    protected ImapCommand getResponseCommand() {
        return this;
    }

    /**
     * Provides a message which describes the expected format and arguments
     * for this command. This is used to provide user feedback when a command
     * request is malformed.
     *
     * @return A message describing the command protocol format.
     */
    protected String getExpectedMessage() {
        StringBuilder syntax = new StringBuilder("<tag> ");
        syntax.append(getName());

        String args = getArgSyntax();
        if (args != null && !args.isEmpty()) {
            syntax.append(' ');
            syntax.append(args);
        }

        return syntax.toString();
    }

    /**
     * Provides the syntax for the command arguments if any. This value is used
     * to provide user feedback in the case of a malformed request.
     * <p>
     * For commands which do not allow any arguments, <code>null</code> should
     * be returned.
     *
     * @return The syntax for the command arguments, or <code>null</code> for
     *         commands without arguments.
     */
    protected final String getArgSyntax() {
        return argSyntax;
    }

    protected static final String TRYCREATE = "TRYCREATE";

    protected ImapHostManager getHost(ImapSession session) throws FolderException {
        ImapHostManager host = session.getHost();
        if (host == null) {
            throw new FolderException("Mail store unavailable");
        }
        return host;
    }

    protected MailFolder getMailbox(String mailboxName,
                                    ImapSession session,
                                    boolean mustExist)
            throws FolderException {
        return getHost(session).getFolder(session.getUser(), mailboxName, mustExist);
    }

    /**
     * Resolves a selectable destination mailbox for commands such as {@code COPY} and {@code MOVE},
     * emitting a tagged {@code NO [TRYCREATE]} response and returning {@code null} if the mailbox
     * does not exist or is marked {@code \Noselect} (RFC 3501 §§6.4.7, 7.2.2; RFC 6851 §3.3).
     */
    protected MailFolder resolveSelectableDestination(String mailboxName,
                                                      ImapSession session,
                                                      ImapCommand responseCmd,
                                                      ImapResponse response)
            throws FolderException {
        GreenMailUser user = session.getUser();
        if (user == null) {
            throw new FolderException("No authenticated user");
        }
        ImapHostManager host = getHost(session);
        MailFolder toFolder = host.getFolder(user, mailboxName, false);
        if (toFolder == null) {
            response.commandFailed(responseCmd, TRYCREATE, "No such mailbox");
            return null;
        }
        if (!toFolder.isSelectable()) {
            // RFC 3501 §§6.4.7, 7.2.2; RFC 6851 §3.3: \Noselect hierarchy placeholders cannot hold
            // messages, but CREATE can upgrade them to selectable, so hint with [TRYCREATE].
            response.commandFailed(responseCmd, TRYCREATE, "Mailbox is not selectable");
            return null;
        }
        return toFolder;
    }

    public CommandParser getParser() {
        return parser;
    }

    @Override
    public final String getName() {
        return name;
    }
}
