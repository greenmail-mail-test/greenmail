package com.icegreen.greenmail.imap.commands;

import com.icegreen.greenmail.foedus.util.MsgRangeFilter;
import com.icegreen.greenmail.mail.MovingMessage;
import com.icegreen.greenmail.store.FolderException;
import com.icegreen.greenmail.store.FolderListener;
import com.icegreen.greenmail.store.MailFolder;
import com.icegreen.greenmail.store.StoredMessage;
import jakarta.mail.Flags;
import jakarta.mail.internet.MimeMessage;
import jakarta.mail.search.SearchTerm;

import java.util.Date;
import java.util.List;

/**
 * Forwarding {@link MailFolder} test double allowing test subclasses to override only the
 * specific folder methods under test.
 */
class DelegatingMailFolder implements MailFolder {
    protected final MailFolder delegate;

    DelegatingMailFolder(MailFolder delegate) {
        this.delegate = delegate;
    }

    @Override
    public String getName() {
        return delegate.getName();
    }

    @Override
    public String getFullName() {
        return delegate.getFullName();
    }

    @Override
    public Flags getAvailableFlags() {
        return delegate.getAvailableFlags();
    }

    @Override
    public Flags getPermanentFlags() {
        return delegate.getPermanentFlags();
    }

    @Override
    public int getMessageCount() {
        return delegate.getMessageCount();
    }

    @Override
    public int getRecentCount(boolean reset) {
        return delegate.getRecentCount(reset);
    }

    @Override
    public long getUidValidity() {
        return delegate.getUidValidity();
    }

    @Override
    public int getFirstUnseen() {
        return delegate.getFirstUnseen();
    }

    @Override
    public int getUnseenCount() {
        return delegate.getUnseenCount();
    }

    @Override
    public boolean isSelectable() {
        return delegate.isSelectable();
    }

    @Override
    public long getUIDNext() {
        return delegate.getUIDNext();
    }

    @Override
    public long appendMessage(MimeMessage message, Flags flags, Date internalDate) {
        return delegate.appendMessage(message, flags, internalDate);
    }

    @Override
    public void deleteAllMessages() {
        delegate.deleteAllMessages();
    }

    @Override
    public void expunge() throws FolderException {
        delegate.expunge();
    }

    @Override
    public void expunge(IdRange[] idRanges) {
        delegate.expunge(idRanges);
    }

    @Override
    public void addListener(FolderListener listener) {
        delegate.addListener(listener);
    }

    @Override
    public void removeListener(FolderListener listener) {
        delegate.removeListener(listener);
    }

    @Override
    public void store(MovingMessage mail) throws Exception {
        delegate.store(mail);
    }

    @Override
    public void store(MimeMessage mail) throws Exception {
        delegate.store(mail);
    }

    @Override
    public StoredMessage getMessage(long uid) {
        return delegate.getMessage(uid);
    }

    @Override
    public long[] getMessageUids() {
        return delegate.getMessageUids();
    }

    @Override
    public long[] search(SearchTerm searchTerm) {
        return delegate.search(searchTerm);
    }

    @Override
    public long copyMessage(long uid, MailFolder toFolder) throws FolderException {
        return delegate.copyMessage(uid, toFolder);
    }

    @Override
    public long moveMessage(long uid, MailFolder toFolder) throws FolderException {
        return delegate.moveMessage(uid, toFolder);
    }

    @Override
    public void setFlags(Flags flags, boolean value, long uid, FolderListener silentListener, boolean addUid)
            throws FolderException {
        delegate.setFlags(flags, value, uid, silentListener, addUid);
    }

    @Override
    public void replaceFlags(Flags flags, long uid, FolderListener silentListener, boolean addUid)
            throws FolderException {
        delegate.replaceFlags(flags, uid, silentListener, addUid);
    }

    @Override
    public int getMsn(long uid) throws FolderException {
        return delegate.getMsn(uid);
    }

    @Override
    public void signalDeletion() {
        delegate.signalDeletion();
    }

    @Override
    public List<StoredMessage> getMessages(MsgRangeFilter msgRangeFilter) {
        return delegate.getMessages(msgRangeFilter);
    }

    @Override
    public List<StoredMessage> getMessages() {
        return delegate.getMessages();
    }

    @Override
    public List<StoredMessage> getNonDeletedMessages() {
        return delegate.getNonDeletedMessages();
    }
}
