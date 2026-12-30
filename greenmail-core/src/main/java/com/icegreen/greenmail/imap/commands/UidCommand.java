/*
 * Copyright (c) 2014 Wael Chatila / Icegreen Technologies. All Rights Reserved.
 * This software is released under the Apache license 2.0
 * This file has been modified by the copyright holder.
 * Original file can be found at http://james.apache.org
 */
package com.icegreen.greenmail.imap.commands;

import com.icegreen.greenmail.imap.ImapRequestLineReader;
import com.icegreen.greenmail.imap.ImapResponse;
import com.icegreen.greenmail.imap.ImapSession;
import com.icegreen.greenmail.imap.ImapSessionState;
import com.icegreen.greenmail.imap.ProtocolException;
import com.icegreen.greenmail.store.FolderException;

/**
 * Handles processing for the UID imap command
 * (<a href="https://www.rfc-editor.org/rfc/rfc3501#section-6.4.8">RFC 3501 §6.4.8</a>,
 * <a href="https://www.rfc-editor.org/rfc/rfc4315#section-2.1">RFC 4315 §2.1</a>,
 * <a href="https://www.rfc-editor.org/rfc/rfc5256#section-3">RFC 5256 §3</a>,
 * <a href="https://www.rfc-editor.org/rfc/rfc6851#section-3.1">RFC 6851 §3.1</a>).
 *
 * @author Darrell DeBoer <darrell@apache.org>
 */
class UidCommand extends SelectedStateCommand {
    public static final String NAME = "UID";
    public static final String ARGS =
            "<fetch-command>|<store-command>|<copy-command>|<search-command>|<expunge-command>|<sort-command>|<move-command>";

    private ImapCommandFactory commandFactory;
    private ImapCommand activeSubcommand;

    UidCommand() {
        super(NAME, ARGS);
    }

    @Override
    public void process(ImapRequestLineReader request,
                        ImapResponse response,
                        ImapSession session) {
        activeSubcommand = null;
        try {
            super.process(request, response, session);
        } finally {
            activeSubcommand = null;
        }
    }

    @Override
    protected void doProcess(ImapRequestLineReader request,
                             ImapResponse response,
                             ImapSession session)
            throws ProtocolException, FolderException {
        String commandName = parser.atom(request);
        if (commandName.isEmpty()) {
            throw new ProtocolException("Missing UID subcommand");
        }
        if (commandFactory == null) {
            throw new FolderException("UID command factory unavailable");
        }
        ImapCommand command = commandFactory.getCommand(commandName);
        if (!(command instanceof UidEnabledCommand)) {
            throw new ProtocolException("Invalid UID command: '" + commandName + "'");
        }

        activeSubcommand = command;
        ((UidEnabledCommand) command).doProcess(request, response, session, true);
    }

    @Override
    protected ImapCommand getResponseCommand() {
        return activeSubcommand != null ? uidNamed(activeSubcommand) : this;
    }

    @Override
    protected String getExpectedMessage() {
        if (activeSubcommand == null) {
            return super.getExpectedMessage();
        }
        StringBuilder syntax = new StringBuilder("<tag> ")
                .append(NAME)
                .append(' ')
                .append(activeSubcommand.getName());
        String subArgs = null;
        if (activeSubcommand instanceof SelectedStateCommand) {
            subArgs = ((SelectedStateCommand) activeSubcommand).getUidArgSyntax();
        } else if (activeSubcommand instanceof CommandTemplate) {
            subArgs = ((CommandTemplate) activeSubcommand).getArgSyntax();
        }
        if (subArgs != null && !subArgs.isEmpty()) {
            syntax.append(' ').append(subArgs);
        }
        return syntax.toString();
    }

    public void setCommandFactory(ImapCommandFactory imapCommandFactory) {
        this.commandFactory = imapCommandFactory;
    }

    /**
     * Wraps a subcommand so tagged {@code OK}/{@code NO} responses include {@code UID <subcommand>}.
     */
    static ImapCommand uidNamed(ImapCommand subcommand) {
        return new UidNamedCommand(subcommand);
    }

    private static final class UidNamedCommand implements ImapCommand {
        private final ImapCommand delegate;
        private final String uidName;

        private UidNamedCommand(ImapCommand delegate) {
            this.delegate = delegate;
            this.uidName = NAME + " " + delegate.getName();
        }

        @Override
        public boolean validForState(ImapSessionState state) {
            return delegate.validForState(state);
        }

        @Override
        public void process(ImapRequestLineReader request, ImapResponse response, ImapSession session) {
            delegate.process(request, response, session);
        }

        @Override
        public String getName() {
            return uidName;
        }
    }
}
