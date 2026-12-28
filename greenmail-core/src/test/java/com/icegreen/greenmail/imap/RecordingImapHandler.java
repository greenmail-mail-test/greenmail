package com.icegreen.greenmail.imap;

import com.icegreen.greenmail.user.UserManager;
import com.icegreen.greenmail.util.ServerSetup;
import com.icegreen.greenmail.util.ServerSetupTest;

import java.io.IOException;
import java.net.Socket;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Lightweight {@link ImapHandler} test double that records lifecycle and TLS upgrade calls.
 */
public class RecordingImapHandler extends ImapHandler {
    private final AtomicInteger forceCloseCount = new AtomicInteger();
    private final AtomicBoolean closed = new AtomicBoolean();
    private final AtomicBoolean sslUpgraded = new AtomicBoolean();
    private IOException sslUpgradeFailure;

    public RecordingImapHandler() {
        this(null, null, new Socket(), ServerSetupTest.IMAP);
    }

    public RecordingImapHandler(UserManager userManager, ImapHostManager imapHostManager) {
        this(userManager, imapHostManager, new Socket(), ServerSetupTest.IMAP);
    }

    public RecordingImapHandler(UserManager userManager, ImapHostManager imapHostManager,
                                Socket socket, ServerSetup serverSetup) {
        super(userManager, imapHostManager, socket, serverSetup);
    }

    public RecordingImapHandler failSslUpgradeWith(IOException failure) {
        this.sslUpgradeFailure = failure;
        return this;
    }

    @Override
    public void forceConnectionClose(String message) {
        forceCloseCount.incrementAndGet();
        super.forceConnectionClose(message);
    }

    @Override
    public void close() {
        closed.set(true);
        super.close();
    }

    @Override
    public void upgradeConnectionToSsl() throws IOException {
        if (sslUpgradeFailure != null) {
            throw sslUpgradeFailure;
        }
        sslUpgraded.set(true);
    }

    public int getForceCloseCount() {
        return forceCloseCount.get();
    }

    public boolean isClosed() {
        return closed.get();
    }

    public boolean isSslUpgraded() {
        return sslUpgraded.get();
    }
}
