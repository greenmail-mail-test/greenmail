/*
 * Copyright (c) 2014 Wael Chatila / Icegreen Technologies. All Rights Reserved.
 * This software is released under the Apache license 2.0
 * This file has been modified by the copyright holder.
 * Original file can be found at http://james.apache.org
 */
package com.icegreen.greenmail.imap;

import com.icegreen.greenmail.store.FolderException;
import com.icegreen.greenmail.store.MailFolder;
import com.icegreen.greenmail.store.MessageFlags;
import com.icegreen.greenmail.user.GreenMailUser;
import com.icegreen.greenmail.user.UserManager;

import jakarta.mail.Flags;
import java.util.List;

/**
 * @author Darrell DeBoer <darrell@apache.org>
 */
public final class ImapSessionImpl implements ImapSession {
    private ImapSessionState state = ImapSessionState.NON_AUTHENTICATED;
    private GreenMailUser user = null;
    private ImapSessionFolder selectedMailbox = null;

    private String clientAddress;

    // TODO these shouldn't be in here - they can be provided directly to command components.
    private ImapHandler handler;
    private ImapHostManager imapHost;
    private UserManager users;

    public ImapSessionImpl(ImapHostManager imapHost,
                           UserManager users,
                           ImapHandler handler,
                           String clientAddress) {
        this.imapHost = imapHost;
        this.users = users;
        this.handler = handler;
        this.clientAddress = clientAddress;
    }

    @Override
    public ImapHostManager getHost() {
        return imapHost;
    }

    @Override
    public void unsolicitedResponses(ImapResponse request) throws FolderException {
        unsolicitedResponses(request, false);
    }

    @Override
    public void unsolicitedResponses(ImapResponse response, boolean omitExpunged) throws FolderException {
        ImapSessionFolder selected = getSelected();
        if (selected != null) {
            ImapSessionFolder.PendingUpdates updates = selected.drainPendingUpdates(omitExpunged);

            // New message response
            if (updates.isSizeChanged()) {
                int existsCount = updates.getExistsCount();
                if (existsCount < 0) {
                    existsCount = selected.getMessageCount()
                            + updates.getExpunged().length
                            + updates.getPendingExpungedCount();
                }
                response.existsResponse(existsCount);
                // RFC 3501 §6.3.2: EXAMINE (read-only) must not clear \Recent flags
                response.recentResponse(selected.getRecentCount(!selected.isReadonly()));
            }

            // Message updates
            flagUpdateResponses(updates.getFlagUpdates(), response);

            // Expunged messages
            if (!omitExpunged) {
                for (int msn : updates.getExpunged()) {
                    response.expungeResponse(msn);
                }
            }
        }
    }

    @Override
    public void expungedResponses(ImapResponse response) {
        ImapSessionFolder selected = getSelected();
        if (selected != null) {
            ImapSessionFolder.PendingUpdates updates = selected.drainFlagAndExpungedUpdates();
            // The flag updates refer to the message numbers before the expunge, so they go first
            flagUpdateResponses(updates.getFlagUpdates(), response);
            for (int msn : updates.getExpunged()) {
                response.expungeResponse(msn);
            }
        }
    }

    private void flagUpdateResponses(List<ImapSessionFolder.FlagUpdate> flagUpdates, ImapResponse response) {
        for (ImapSessionFolder.FlagUpdate update : flagUpdates) {
            int msn = update.getMsn();
            Flags updatedFlags = update.getFlags();
            StringBuilder out = new StringBuilder("FLAGS ");
            out.append(MessageFlags.format(updatedFlags));
            if (update.getUid() != null) {
                out.append(" UID ");
                out.append(update.getUid());
            }
            response.fetchResponse(msn, out.toString());
        }
    }

    @Override
    public void closeConnection(String byeMessage) {
        handler.forceConnectionClose(byeMessage);
    }

    @Override
    public void closeConnection() {
        handler.close();
    }

    @Override
    public UserManager getUserManager() {
        return users;
    }

    @Override
    public ImapHandler getHandler() {
        return handler;
    }

    @Override
    public String getClientIP() {
        return clientAddress;
    }

    @Override
    public void setAuthenticated(GreenMailUser user) {
        state = ImapSessionState.AUTHENTICATED;
        this.user = user;
    }

    @Override
    public GreenMailUser getUser() {
        return user;
    }

    @Override
    public void deselect() {
        state = ImapSessionState.AUTHENTICATED;
        if (selectedMailbox != null) {
            // TODO is there more to do here, to cleanup the mailbox.
            selectedMailbox.deselect();
            selectedMailbox = null;
        }
    }

    @Override
    public void setSelected(MailFolder folder, boolean readOnly) {
        ImapSessionFolder sessionMailbox = new ImapSessionFolder(folder, this, readOnly);
        state = ImapSessionState.SELECTED;
        selectedMailbox = sessionMailbox;
    }

    @Override
    public ImapSessionFolder getSelected() {
        return selectedMailbox;
    }

    @Override
    public ImapSessionState getState() {
        return state;
    }

    @Override
    public void resetState() {
        deselect();
        state = ImapSessionState.NON_AUTHENTICATED;
        user = null;
    }
}
