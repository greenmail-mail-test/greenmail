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
 * @author Darrell DeBoer &lt;darrell@apache.org&gt;
 */
public final class ImapSessionImpl implements ImapSession {
    private volatile ImapSessionState state = ImapSessionState.NON_AUTHENTICATED;
    private volatile GreenMailUser user = null;
    private volatile ImapSessionFolder selectedMailbox = null;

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
            MailFolder underlyingFolder = selected.getUnderlyingFolder();
            if (underlyingFolder == null) {
                return;
            }

            // New message response
            if (updates.isSizeChanged()) {
                int existsCount = updates.getExistsCount();
                if (existsCount < 0) {
                    existsCount = underlyingFolder.getMessageCount()
                            + updates.getExpunged().length
                            + updates.getPendingExpungedCount();
                }
                response.existsResponse(existsCount);
                // RFC 3501 §6.3.2: EXAMINE (read-only) must not clear \Recent flags
                response.recentResponse(underlyingFolder.getRecentCount(!selected.isReadonly()));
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
            if (selected.getUnderlyingFolder() == null) {
                return;
            }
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
        if (handler != null) {
            handler.forceConnectionClose(byeMessage);
        }
        logout();
    }

    @Override
    public void closeConnection() {
        logout();
        if (handler != null) {
            handler.close();
        }
    }

    /**
     * Transitions this session into {@link ImapSessionState#LOGOUT} state and detaches any
     * selected mailbox listener without expunging {@code \Deleted} messages (RFC 3501 §§3.4, 6.1.3).
     */
    void logout() {
        final ImapSessionFolder mailboxToDetach;
        synchronized (this) {
            state = ImapSessionState.LOGOUT;
            mailboxToDetach = selectedMailbox;
            selectedMailbox = null;
            user = null;
        }
        if (mailboxToDetach != null) {
            mailboxToDetach.deselect();
        }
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
        synchronized (this) {
            if (state == ImapSessionState.LOGOUT) {
                return;
            }
            state = ImapSessionState.AUTHENTICATED;
            this.user = user;
        }
    }

    @Override
    public GreenMailUser getUser() {
        return user;
    }

    @Override
    public void deselect() {
        final ImapSessionFolder mailboxToDetach;
        synchronized (this) {
            if (state == ImapSessionState.SELECTED) {
                state = ImapSessionState.AUTHENTICATED;
            }
            mailboxToDetach = selectedMailbox;
            selectedMailbox = null;
        }
        if (mailboxToDetach != null) {
            mailboxToDetach.deselect();
        }
    }

    @Override
    public void setSelected(MailFolder folder, boolean readOnly) {
        ImapSessionFolder sessionMailbox = new ImapSessionFolder(folder, this, readOnly);
        final ImapSessionFolder previousMailbox;
        final boolean alreadyLoggedOut;
        synchronized (this) {
            if (state == ImapSessionState.LOGOUT) {
                alreadyLoggedOut = true;
                previousMailbox = null;
            } else {
                alreadyLoggedOut = false;
                previousMailbox = selectedMailbox;
                state = ImapSessionState.SELECTED;
                selectedMailbox = sessionMailbox;
            }
        }
        if (alreadyLoggedOut) {
            sessionMailbox.deselect();
        } else if (previousMailbox != null) {
            previousMailbox.deselect();
        }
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
        final ImapSessionFolder mailboxToDetach;
        synchronized (this) {
            if (state == ImapSessionState.LOGOUT) {
                return;
            }
            state = ImapSessionState.NON_AUTHENTICATED;
            user = null;
            mailboxToDetach = selectedMailbox;
            selectedMailbox = null;
        }
        if (mailboxToDetach != null) {
            mailboxToDetach.deselect();
        }
    }
}
