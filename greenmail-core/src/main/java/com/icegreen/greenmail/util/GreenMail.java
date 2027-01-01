/*
 * Copyright (c) 2014 Wael Chatila / Icegreen Technologies. All Rights Reserved.
 * This software is released under the Apache license 2.0
 */
package com.icegreen.greenmail.util;

import com.icegreen.greenmail.Managers;
import com.icegreen.greenmail.base.GreenMailOperations;
import com.icegreen.greenmail.configuration.ConfiguredGreenMail;
import com.icegreen.greenmail.configuration.GreenMailConfiguration;
import com.icegreen.greenmail.imap.ImapConstants;
import com.icegreen.greenmail.imap.ImapHostManager;
import com.icegreen.greenmail.imap.ImapServer;
import com.icegreen.greenmail.pop3.Pop3Server;
import com.icegreen.greenmail.server.AbstractServer;
import com.icegreen.greenmail.server.BuildInfo;
import com.icegreen.greenmail.smtp.SmtpManager;
import com.icegreen.greenmail.smtp.SmtpServer;
import com.icegreen.greenmail.store.*;
import com.icegreen.greenmail.user.GreenMailUser;
import com.icegreen.greenmail.user.UserException;
import com.icegreen.greenmail.user.UserManager;
import jakarta.mail.MessagingException;
import jakarta.mail.Session;
import jakarta.mail.internet.MimeMessage;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Utility class that manages a greenmail server with support for multiple protocols
 */
public class GreenMail extends ConfiguredGreenMail {
    private static final long STOP_ON_FAILURE_TIMEOUT_MS = 1000L;
    /** Logger for GreenMail lifecycle and message operations. */
    protected final Logger log = LoggerFactory.getLogger(GreenMail.class);
    /** Shared protocol managers (IMAP host, user, and SMTP managers). */
    protected Managers managers;
    /** Configured protocol servers keyed by protocol name. */
    protected final Map<String, AbstractServer> services = new ConcurrentHashMap<>();
    /** Defensive copy of configured server setups. */
    protected ServerSetup[] config;

    /**
     * Creates a SMTP, SMTPS, POP3, POP3S, IMAP, and IMAPS server binding onto non-default ports.
     * The ports numbers are defined in {@link ServerSetupTest}
     */
    public GreenMail() {
        this(ServerSetupTest.ALL);
    }

    /**
     * Call this constructor if you want to run one of the email servers only
     *
     * @param config Server setup to use
     */
    public GreenMail(ServerSetup config) {
        this(new ServerSetup[]{config});
    }

    /**
     * Call this constructor if you want to run more than one of the email servers
     *
     * @param config Server setup to use
     */
    public GreenMail(ServerSetup[] config) {
        this.config = copySetups(config);

        // Log support information including JVM and default file encoding
        if (log.isDebugEnabled()) {
            log.debug("GreenMail version: {}", BuildInfo.INSTANCE.getProjectVersion());
            log.debug("{} {} {}",
                System.getProperty("java.vm.name", "java.vm.name"),
                System.getProperty("java.vm.vendor", "java.vm.vendor"),
                System.getProperty("java.runtime.version", "java.runtime.version")
            );
            log.debug("file.encoding : {}", System.getProperty("file.encoding", "file.encoding"));
        }

        this.managers = new Managers();
        this.services.putAll(createDefaultServices(this.config, this.managers));
    }

    private static ServerSetup[] copySetups(ServerSetup[] setups) {
        Objects.requireNonNull(setups, "config must not be null");
        ServerSetup[] copy = new ServerSetup[setups.length];
        for (int i = 0; i < setups.length; i++) {
            copy[i] = Objects.requireNonNull(setups[i], "config element must not be null").createCopy();
        }
        return copy;
    }

    /**
     * Initialize
     */
    private void init() {
        if (managers == null) {
            managers = new Managers();
        }

        for (Service service : services.values()) {
            service.stopService();
        }
        services.clear();
        services.putAll(createServices(config, managers));
    }

    @Override
    public synchronized void start() {
        if (isRunning()) {
            log.warn("GreenMail is already running");
            return;
        }

        init();

        final Collection<AbstractServer> servers = services.values();
        final long startTimeNanos = System.nanoTime();
        boolean interrupted = false;
        try {
            for (AbstractServer service : servers) {
                service.startService();
            }

            // Wait till all services are up and running, sharing a common start timestamp
            for (AbstractServer service : servers) {
                final long timeoutMs = service.getServerSetup().getServerStartupTimeout();
                final long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startTimeNanos);
                final long remainingMs = Math.max(0L, timeoutMs - elapsedMs);
                final boolean running;
                try {
                    running = service.waitTillRunning(remainingMs);
                } catch (InterruptedException ex) {
                    interrupted = true;
                    throw new IllegalStateException("Could not start mail service " + service, ex);
                }
                if (!running) {
                    final Throwable startupException = service.getStartupException();
                    if (null != startupException) {
                        throw new IllegalStateException("Could not start mail server " + service, startupException);
                    }
                    throw new IllegalStateException("Could not start mail server " + service
                        + ", try to set server startup timeout > " + timeoutMs
                        + " via " + ServerSetup.class.getSimpleName() + ".setServerStartupTimeout(timeoutInMs) or " +
                        "-Dgreenmail.startup.timeout");
                }
            }

            doConfigure();
        } catch (RuntimeException ex) {
            stopServicesOnStartFailure(ex);
            throw ex;
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private void stopServicesOnStartFailure(Throwable failure) {
        log.debug("Stopping GreenMail after failed start ...");
        for (Service service : services.values()) {
            log.debug("Stopping service {}", service);
            try {
                service.stopService(STOP_ON_FAILURE_TIMEOUT_MS);
            } catch (RuntimeException ex) {
                log.warn("Failed to stop service {} after start failure", service, ex);
                failure.addSuppressed(ex);
            }
        }
        services.clear();
    }

    @Override
    public synchronized void stop() {
        log.debug("Stopping GreenMail ...");

        for (Service service : services.values()) {
            log.debug("Stopping service {}", service);
            service.stopService();
        }
        services.clear();

        managers = new Managers();
    }

    @Override
    public void reset() {
        stop();
        start();
    }

    /**
     * Create the required services according to the server setup.
     *
     * @param config Service configuration
     * @param mgr    GreenMail protocol managers
     * @return Services map
     */
    protected Map<String, AbstractServer> createServices(ServerSetup[] config, Managers mgr) {
        return createDefaultServices(config, mgr);
    }

    private static Map<String, AbstractServer> createDefaultServices(ServerSetup[] config, Managers mgr) {
        Map<String, AbstractServer> createdServices = new HashMap<>();
        for (ServerSetup setup : config) {
            if (createdServices.containsKey(setup.getProtocol())) {
                throw new IllegalArgumentException("Server '" + setup.getProtocol() + "' was found at least twice in setup config");
            }
            final String protocol = setup.getProtocol();
            if (protocol.startsWith(ServerSetup.PROTOCOL_SMTP)) {
                createdServices.put(protocol, new SmtpServer(setup, mgr));
            } else if (protocol.startsWith(ServerSetup.PROTOCOL_POP3)) {
                createdServices.put(protocol, new Pop3Server(setup, mgr));
            } else if (protocol.startsWith(ServerSetup.PROTOCOL_IMAP)) {
                createdServices.put(protocol, new ImapServer(setup, mgr));
            }
        }
        return createdServices;
    }

    @Override
    public SmtpServer getSmtp() {
        return (SmtpServer) services.get(ServerSetup.PROTOCOL_SMTP);
    }

    @Override
    public ImapServer getImap() {
        return (ImapServer) services.get(ServerSetup.PROTOCOL_IMAP);

    }

    @Override
    public Pop3Server getPop3() {
        return (Pop3Server) services.get(ServerSetup.PROTOCOL_POP3);
    }

    @Override
    public SmtpServer getSmtps() {
        return (SmtpServer) services.get(ServerSetup.PROTOCOL_SMTPS);
    }

    @Override
    public ImapServer getImaps() {
        return (ImapServer) services.get(ServerSetup.PROTOCOL_IMAPS);

    }

    @Override
    public Pop3Server getPop3s() {
        return (Pop3Server) services.get(ServerSetup.PROTOCOL_POP3S);
    }

    @Override
    public synchronized Managers getManagers() {
        return managers;
    }

    @Override
    public UserManager getUserManager() {
        return getManagers().getUserManager();
    }

    //~ Convenience Methods, often needed while testing ---------------------------------------------------------------
    @Override
    public boolean waitForIncomingEmail(long timeout, int emailCount) {
        final SmtpManager smtpManager = getManagers().getSmtpManager();
        final CountDownLatch waitObject = smtpManager.createAndAddNewWaitObject(emailCount);
        try {
            final long endTime = System.currentTimeMillis() + timeout;
            while (waitObject.getCount() > 0) {
                final long waitTime = endTime - System.currentTimeMillis();
                if (waitTime < 0L) {
                    return waitObject.getCount() == 0;
                }
                try {
                    waitObject.await(waitTime, TimeUnit.MILLISECONDS);
                } catch (InterruptedException e) {
                    // Continue loop, in case of pre-mature interruption
                    log.debug("Interrupted while waiting for incoming email", e);
                }
            }
            return waitObject.getCount() == 0;
        } finally {
            smtpManager.removeWaitObject(waitObject);
        }
    }

    @Override
    public boolean waitForIncomingEmail(int emailCount) {
        return waitForIncomingEmail(5000L, emailCount);
    }

    @Override
    public MimeMessage[] getReceivedMessages() {
        List<StoredMessage> msgs = getManagers().getImapHostManager().getAllMessages();
        MimeMessage[] ret = new MimeMessage[msgs.size()];
        for (int i = 0; i < msgs.size(); i++) {
            StoredMessage storedMessage = msgs.get(i);
            ret[i] = storedMessage.getMimeMessage();
        }
        return ret;
    }

    @Override
    public MimeMessage[] getReceivedMessagesForDomain(String domain) {
        List<StoredMessage> msgs = getManagers().getImapHostManager().getAllMessages();
        List<MimeMessage> ret = new ArrayList<>();
        try {
            for (StoredMessage msg : msgs) {
                String tos = GreenMailUtil.getAddressList(msg.getMimeMessage().getAllRecipients());
                if (null != tos && tos.toLowerCase(Locale.ROOT).contains(domain.toLowerCase(Locale.ROOT))) {
                    ret.add(msg.getMimeMessage());
                }
            }
        } catch (MessagingException e) {
            throw new RuntimeException(e);
        }
        return ret.toArray(new MimeMessage[0]);
    }

    private List<StoredMessage> getMessagesForUser(ImapHostManager imapHostManager, GreenMailUser user) {
        try {
            return imapHostManager.getInbox(user).getMessages();
        } catch (FolderException e) {
            log.warn("Ignoring error fetching messages for user {}", user.getEmail(), e);
            return Collections.emptyList();
        }
    }

    @Override
    public Stream<MimeMessage> findReceivedMessages(Predicate<GreenMailUser> userPredicate, Predicate<MimeMessage> messagePredicate) {
        final ImapHostManager imapHostManager = getManagers().getImapHostManager();
        return getUserManager().findUsers(userPredicate)
                    .flatMap(u -> getMessagesForUser(imapHostManager, u).stream().map(StoredMessage::getMimeMessage).filter(messagePredicate));
    }

    @Override
    public GreenMailUser setUser(String login, String password) {
        return setUser(login, login, password);
    }

    @Override
    public GreenMailUser setUser(String email, String login, String password) {
        final UserManager userManager = getUserManager();
        GreenMailUser user = userManager.getUser(login);
        if (null == user) {
            try {
                user = userManager.createUser(email, login, password);
            } catch (UserException e) {
                throw new IllegalStateException(e);
            }
        } else {
            user.setPassword(password);
        }
        return user;
    }

    @Override
    public void setQuotaSupported(boolean isEnabled) {
        getManagers().getImapHostManager().getStore().setQuotaSupported(isEnabled);
    }

    @Override
    public void setUsers(Properties users) {
        for (Object o : users.keySet()) {
            String email = (String) o;
            String password = users.getProperty(email);
            setUser(email, email, password);
        }
    }

    @Override
    public GreenMail withConfiguration(GreenMailConfiguration config) {
        // Just overriding to return more specific type
        super.withConfiguration(config);
        return this;
    }

    @Override
    public void purgeEmailFromAllMailboxes() throws FolderException {
        ImapHostManager imapHostManager = getManagers().getImapHostManager();
        InMemoryStore store = (InMemoryStore) imapHostManager.getStore();
        Collection<MailFolder> mailboxes = store.listMailboxes("*");
        for (MailFolder folder : mailboxes) {
            folder.deleteAllMessages();
        }
    }

    @Override
    public boolean isRunning() {
        for (AbstractServer service : services.values()) {
            if (!service.isRunning()) {
                log.debug("Service {} is not running", service);
                return false;
            }
        }
        return !services.isEmpty();
    }

    @Override
    public GreenMailOperations loadEmails(Path sourceDirectory) throws IOException, FolderException {
        // <SOURCE DIR> / <EMAIL> / <FOLDER*> / <*.eml>
        if (!Files.isDirectory(sourceDirectory)) {
            throw new IllegalArgumentException("Expected directory: " + sourceDirectory.toAbsolutePath());
        }
        int sourceNameCount = sourceDirectory.toAbsolutePath().getNameCount();

        SmtpServer smtpServer = null != getSmtp() ? getSmtp() : getSmtps();
        if (null == smtpServer) {
            throw new IllegalStateException("Requires enabled SMTP(S)");
        }
        final Session session = smtpServer.createSession();
        final UserManager userManager = getUserManager();
        final ImapHostManager imapHostManager = getManagers().getImapHostManager();
        final Store store = imapHostManager.getStore();

        try (Stream<Path> pathStream = Files.walk(sourceDirectory)) {
            for (Path emailPath : pathStream
                .filter(path -> !path.equals(sourceDirectory) &&
                    !isHiddenOrInHiddenDir(sourceDirectory, path)) // Skip base dir and files which are hidden or in hidden dirs
                .map(Path::toAbsolutePath)
                .collect(Collectors.toList())) {
                loadEmail(sourceDirectory, emailPath, sourceNameCount, userManager, store, imapHostManager, session);
            }
        }

        return this;
    }

    private void loadEmail(Path sourceDirectory, Path emailPath, int sourceNameCount, UserManager userManager,
                           Store store, ImapHostManager imapHostManager, Session session)
        throws FolderException {
        int emailPathNameCount = emailPath.getNameCount();
        if (emailPathNameCount - sourceNameCount < 1) {
            throw new IllegalArgumentException(
                "Expected <USER*> / <FOLDER*> (e.g. INBOX, Drafts, ...) / <*.eml> below " + sourceDirectory + " for " + emailPath);
        }

        // Extract email as first folder
        String email = emailPath.getName(sourceNameCount).toString();
        GreenMailUser user = userManager.getUserByEmail(email);
        if (null == user) {
            try {
                user = userManager.createUser(email, email, email);
            } catch (UserException e) {
                throw new IllegalStateException("Can not create user for email " + email, e);
            }
        }

        // Extract and optionally create intermediate folders
        MailFolder folder = store.getMailbox(getUserBaseMailboxName(imapHostManager, user));
        for (int i = sourceNameCount + 1; i < emailPathNameCount; i++) {
            if (i < emailPathNameCount - 1 || Files.isDirectory(emailPath)) {
                String namePart = emailPath.getName(i).toString();
                MailFolder child = store.getMailbox(folder, namePart);
                if (null == child) {
                    child = store.createMailbox(folder, namePart, true);
                }
                folder = child;
            }
        }

        if (Files.isRegularFile(emailPath) && emailPath.toString().endsWith(".eml")) {
            try (InputStream source = Files.newInputStream(emailPath)) {
                final MimeMessage loadedMsg = new MimeMessage(session, source);
                if (log.isDebugEnabled()) {
                    log.debug("Loading email for {} from {} ...", user.getEmail(), emailPath);
                }
                folder.store(loadedMsg);
            } catch (Exception e) {
                throw new IllegalArgumentException("Can not load email " + emailPath, e);
            }
        }
    }

    private String getUserBaseMailboxName(ImapHostManager imapHostManager, GreenMailUser user) throws FolderException {
        String inbox = imapHostManager.getInbox(user).getFullName();
        String inboxSuffix = ImapConstants.HIERARCHY_DELIMITER + ImapConstants.INBOX_NAME;
        if (!inbox.toUpperCase(Locale.ROOT).endsWith(inboxSuffix)) {
            throw new IllegalStateException("Mail folder '" + inbox + "' is not expected " + ImapConstants.INBOX_NAME + " folder");
        }
        return inbox.substring(0, inbox.length() - inboxSuffix.length());
    }

    /**
     * Returns true if
     * a) below the base path, AND
     * b) path references a hidden dir below(!) base dir
     * Example: isHiddenOrInHiddenDir("/foo","/foo/bar/.hidden/file.txt")
     * @param baseDirectory the base dir
     * @param path the path below base dir
     * @return true, if hidden
     */
    public boolean isHiddenOrInHiddenDir(Path baseDirectory, Path path) {
        if (baseDirectory.equals(path)) {
            // Do not recurse above base dir
            return false;
        }
        try {
            return Files.isHidden(path) ||
                // Ignore Unix-style hidden paths with DOT-prefix also on Windows
                (path.getFileName() != null && path.getFileName().toString().startsWith(".")) ||
                (path.getParent() != null &&
                    isHiddenOrInHiddenDir(baseDirectory, path.getParent()));
        } catch (IOException e) {
            throw new IllegalStateException("Failed during preloading '" + path + "'", e);
        }
    }
}
