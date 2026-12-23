/*
 * Copyright (c) 2014 Wael Chatila / Icegreen Technologies. All Rights Reserved.
 * This software is released under the Apache license 2.0
 * This file has been modified by the copyright holder.
 * Original file can be found at http://james.apache.org
 */
package com.icegreen.greenmail.imap;

import com.icegreen.greenmail.foedus.util.MsgRangeFilter;
import com.icegreen.greenmail.imap.commands.IdRange;
import com.icegreen.greenmail.mail.MovingMessage;
import com.icegreen.greenmail.store.*;
import com.icegreen.greenmail.user.GreenMailUser;
import jakarta.mail.Flags;
import jakarta.mail.internet.MimeMessage;
import jakarta.mail.search.SearchTerm;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * An initial implementation of an ImapHost. By default, uses,
 * the {@link com.icegreen.greenmail.store.InMemoryStore} implementation of {@link com.icegreen.greenmail.store.Store}.
 * TODO: Make the underlying store configurable with Phoenix.
 *
 * @author Darrell DeBoer <darrell@apache.org>
 */
public class ImapHostManagerImpl
    implements ImapHostManager, ImapConstants {

    private final Store store;
    private final MailboxSubscriptions subscriptions;

    /**
     * Hack constructor which creates an in-memory store, and creates a console logger.
     */
    public ImapHostManagerImpl() {
        this(new InMemoryStore());
    }

    public ImapHostManagerImpl(Store store) {
        this.store = store;
        subscriptions = new MailboxSubscriptions();
    }

    @Override
    public List<StoredMessage> getAllMessages() {
        List<StoredMessage> ret = new ArrayList<>();
        try {
            Collection<MailFolder> boxes = store.listMailboxes("*");
            for (MailFolder boxe : boxes) {
                ret.addAll(boxe.getMessages());
            }
        } catch (FolderException e) {
            throw new IllegalStateException(e);
        }
        return ret;
    }

    @Override
    public char getHierarchyDelimiter() {
        return HIERARCHY_DELIMITER_CHAR;
    }

    /**
     * @see ImapHostManager#getFolder
     */
    @Override
    public MailFolder getFolder(GreenMailUser user, String mailboxName) {
        String name = getQualifiedMailboxName(user, mailboxName);
        if (null == name) {
            return null; // Not accessible for user
        }
        return store.getMailbox(name);
    }

    @Override
    public MailFolder getFolder(GreenMailUser user, String mailboxName, boolean mustExist)
        throws FolderException {
        MailFolder folder = getFolder(user, mailboxName);
        if (mustExist && (folder == null)) {
            throw new FolderException("No such folder : " + mailboxName);
        }
        return folder;
    }

    /**
     * @see ImapHostManager#getInbox
     */
    @Override
    public MailFolder getInbox(GreenMailUser user) {
        return getFolder(user, INBOX_NAME);
    }

    /**
     * @see ImapHostManager#createPrivateMailAccount
     */
    @Override
    public void createPrivateMailAccount(GreenMailUser user) throws FolderException {
        MailFolder root = store.getMailbox(USER_NAMESPACE);
        MailFolder userRoot = store.createMailbox(root, user.getQualifiedMailboxName(), false);
        store.createMailbox(userRoot, INBOX_NAME, true);
    }

    @Override
    public void deletePrivateMailAccount(GreenMailUser user) {
        try {
            // Delete deepest mailboxes first. deleteFolder only removes a folder when it has
            // no children; a shallow-first walk leaves empty parents behind and then fails when
            // removing the account root ("Cannot delete mailbox ... with children").
            List<MailFolder> mailFolders = new ArrayList<>(listMailboxes(user, "*"));
            mailFolders.sort(Comparator.comparingInt(ImapHostManagerImpl::mailboxDepth).reversed());
            for (MailFolder mf : mailFolders) {
                deleteFolder(user, mf);
            }

            // Delete account mailbox
            MailFolder root = store.getMailbox(USER_NAMESPACE);
            store.deleteMailbox(store.getMailbox(root, user.getQualifiedMailboxName()));

            // Delete quota
            getStore().deleteQuota(user.getQualifiedMailboxName());

            // Delete subscriptions
            subscriptions.clear(user);
        } catch (FolderException e) {
            throw new IllegalStateException("Can not delete private mail account for " + user, e);
        }
    }

    /**
     * Hierarchy depth of a mailbox full name ({@code #mail.user.INBOX} → 3).
     */
    private static int mailboxDepth(MailFolder folder) {
        int depth = 0;
        StringTokenizer tokens = new StringTokenizer(folder.getFullName(), HIERARCHY_DELIMITER);
        while (tokens.hasMoreTokens()) {
            tokens.nextToken();
            depth++;
        }
        return depth;
    }

    /**
     * @see ImapHostManager#createMailbox
     */
    @Override
    public MailFolder createMailbox(GreenMailUser user, String mailboxName)
        throws FolderException {
        String qualifiedName = getQualifiedMailboxName(user, mailboxName);
        if (null == qualifiedName) {
            throw new FolderException("Cannot create mailbox " + mailboxName +
                " outside of the namespace of user " + user.getEmail());
        }
        if (store.getMailbox(qualifiedName) != null) {
            throw new FolderException("Mailbox " + mailboxName + " already exists.");
        }

        StringTokenizer tokens = new StringTokenizer(qualifiedName,
            HIERARCHY_DELIMITER);

        if (tokens.countTokens() < 2) {
            throw new FolderException("Cannot create store at namespace level.");
        }

        String namespaceRoot = tokens.nextToken();
        MailFolder folder = store.getMailbox(namespaceRoot);
        if (folder == null) {
            throw new FolderException("Invalid namespace " + namespaceRoot);
        }

        while (tokens.hasMoreTokens()) {
            // Get the next name from the list, and find the child
            String childName = tokens.nextToken();
            MailFolder child = store.getMailbox(folder, childName);
            // Create if necessary
            if (child == null) {
                // TODO check permissions.
                boolean makeSelectable = !tokens.hasMoreTokens();
                child = store.createMailbox(folder, childName, makeSelectable);
            }
            folder = child;
        }

        return folder;
    }

    /**
     * @see ImapHostManager#deleteMailbox
     */
    @Override
    public void deleteMailbox(GreenMailUser user, String mailboxName)
        throws FolderException {

        MailFolder toDelete = getFolder(user, mailboxName, true);

        // Check the resolved folder, not the requested name: the store ignores empty
        // path components, so eg "INBOX." and ".INBOX" address the very same folder.
        if (isAccountInbox(toDelete)) {
            throw new FolderException("Can not delete INBOX mailbox for user " + user.getEmail());
        }

        deleteFolder(user, toDelete);
    }

    /**
     * Checks if the folder is an account inbox, ie <i>#mail.&lt;user&gt;.INBOX</i>.
     *
     * @param folder the folder.
     * @return true, if the folder is an account inbox.
     */
    private static boolean isAccountInbox(MailFolder folder) {
        StringTokenizer tokens = new StringTokenizer(folder.getFullName(), HIERARCHY_DELIMITER);
        if (tokens.countTokens() != 3 || !USER_NAMESPACE.equals(tokens.nextToken())) {
            return false;
        }
        tokens.nextToken(); // The user namespace
        return INBOX_NAME.equals(tokens.nextToken());
    }

    private void deleteFolder(GreenMailUser user, MailFolder toDelete) throws FolderException {
        if (store.getChildren(toDelete).isEmpty()) {
            toDelete.deleteAllMessages();
            toDelete.signalDeletion();
            store.deleteMailbox(toDelete);
        } else {
            if (toDelete.isSelectable()) {
                toDelete.deleteAllMessages();
                store.setSelectable(toDelete, false);
            } else {
                throw new FolderException("Can't delete a non-selectable store " +
                    toDelete.getName() + " with children for user " + user.getEmail());
            }
        }
    }

    /**
     * @see ImapHostManager#renameMailbox
     */
    @Override
    public void renameMailbox(GreenMailUser user,
                              String oldMailboxName,
                              String newMailboxName)
        throws FolderException {

        MailFolder existingFolder = getFolder(user, oldMailboxName, true);

        if (getFolder(user, newMailboxName) != null) {
            throw new FolderException("Cannot rename mailbox " + oldMailboxName + " to " +
                newMailboxName + ", the name already existed mailbox for user " + user.getEmail());
        }

        // TODO: check permissions.

        // Handle case where existing is INBOX
        //          - just create new folder, move all messages,
        //            and leave INBOX (with children) intact.
        String userInboxName = getQualifiedMailboxName(user, INBOX_NAME);
        if (userInboxName.equals(existingFolder.getFullName())) {
            MailFolder newBox = createMailbox(user, newMailboxName);
            long[] uids = existingFolder.getMessageUids();
            for (long uid : uids) {
                existingFolder.copyMessage(uid, newBox);
            }
            existingFolder.deleteAllMessages();
            return;
        }

        store.renameMailbox(existingFolder, newMailboxName);
    }

    /**
     * @see ImapHostManager#listSubscribedMailboxes
     */
    @Override
    public Collection<MailFolder> listSubscribedMailboxes(GreenMailUser user,
                                                          String mailboxPattern)
        throws FolderException {
        String qualifiedPattern = getQualifiedMailboxName(user, mailboxPattern);
        if (null == qualifiedPattern) {
            return Collections.emptyList(); // Not accessible for user
        }
        String normalizedPattern = normalizeQualifiedName(qualifiedPattern);
        String personalNamespace = USER_NAMESPACE + HIERARCHY_DELIMITER + user.getQualifiedMailboxName();
        List<String> subscribedNames = subscriptions.getSubscriptions(user);
        if (subscribedNames.isEmpty()) {
            return Collections.emptyList();
        }

        // Preserve subscription order while deduplicating case-insensitively.
        // Direct matches take precedence over '%' ancestor placeholders so a directly
        // subscribed selectable parent is not downgraded to \Noselect.
        Map<String, MailFolder> matches = new LinkedHashMap<>();
        for (String subFullName : subscribedNames) {
            if (matchesMailboxPattern(subFullName, normalizedPattern)) {
                MailFolder folder = store.getMailbox(subFullName);
                if (folder == null) {
                    folder = new NonSelectableMailFolder(subFullName);
                }
                matches.putIfAbsent(subFullName.toLowerCase(Locale.ROOT), folder);
            }
        }

        // RFC 3501 §6.3.9: When using LSUB with the '%' wildcard, matching ancestor
        // hierarchy levels of subscribed descendants must be returned with \Noselect
        // if not themselves subscribed.
        if (normalizedPattern.endsWith("%")) {
            int searchStart = personalNamespace.length() + 1;
            for (String subFullName : subscribedNames) {
                int dotIdx = subFullName.indexOf(HIERARCHY_DELIMITER_CHAR, searchStart);
                while (dotIdx > 0) {
                    String ancestor = subFullName.substring(0, dotIdx);
                    String ancestorKey = ancestor.toLowerCase(Locale.ROOT);
                    if (!matches.containsKey(ancestorKey) && matchesMailboxPattern(ancestor, normalizedPattern)) {
                        matches.put(ancestorKey, new NonSelectableMailFolder(ancestor));
                    }
                    dotIdx = subFullName.indexOf(HIERARCHY_DELIMITER_CHAR, dotIdx + 1);
                }
            }
        }

        return new ArrayList<>(matches.values());
    }

    /**
     * Partial implementation of list functionality.
     * TODO: Handle wildcards anywhere in store pattern
     * (currently only supported as last character of pattern)
     *
     * @see ImapHostManager#listMailboxes
     */
    @Override
    public Collection<MailFolder> listMailboxes(GreenMailUser user,
                                                String mailboxPattern)
        throws FolderException {
        String qualifiedPattern = getQualifiedMailboxName(user, mailboxPattern);
        if (null == qualifiedPattern) {
            return Collections.emptyList(); // Not accessible for user
        }
        return new ArrayList<>(store.listMailboxes(qualifiedPattern));
    }

    /**
     * @see ImapHostManager#subscribe
     */
    @Override
    public void subscribe(GreenMailUser user, String mailboxName)
        throws FolderException {
        MailFolder folder = getFolder(user, mailboxName, true);
        subscriptions.subscribe(user, folder.getFullName());
    }

    /**
     * @see ImapHostManager#unsubscribe
     */
    @Override
    public void unsubscribe(GreenMailUser user, String mailboxName)
        throws FolderException {
        String qualifiedName = getQualifiedMailboxName(user, mailboxName);
        if (null == qualifiedName) {
            throw new FolderException("No such folder : " + mailboxName);
        }
        String normalizedName = normalizeQualifiedName(qualifiedName);
        boolean removed = subscriptions.unsubscribe(user, normalizedName);
        if (!removed && store.getMailbox(qualifiedName) == null) {
            throw new FolderException("No such folder : " + mailboxName);
        }
    }

    private static String normalizeQualifiedName(String qualifiedName) {
        StringTokenizer tokens = new StringTokenizer(qualifiedName, HIERARCHY_DELIMITER);
        StringBuilder normalized = new StringBuilder();
        while (tokens.hasMoreTokens()) {
            if (normalized.length() > 0) {
                normalized.append(HIERARCHY_DELIMITER_CHAR);
            }
            normalized.append(tokens.nextToken());
        }
        return normalized.toString();
    }

    /**
     * Matches an IMAP mailbox full name against a pattern supporting '*' (zero or more of any
     * character) and '%' (zero or more characters except the hierarchy delimiter).
     * Comparison is case-insensitive, matching {@link InMemoryStore}'s mailbox lookup semantics.
     */
    static boolean matchesMailboxPattern(String name, String pattern) {
        int nameLen = name.length();
        int patternLen = pattern.length();
        boolean[] dp = new boolean[nameLen + 1];
        dp[0] = true;

        for (int p = 0; p < patternLen; p++) {
            char pc = pattern.charAt(p);
            boolean[] next = new boolean[nameLen + 1];
            if (pc == '*') {
                boolean seenMatch = false;
                for (int n = 0; n <= nameLen; n++) {
                    if (dp[n]) {
                        seenMatch = true;
                    }
                    next[n] = seenMatch;
                }
            } else if (pc == '%') {
                boolean seenMatch = false;
                for (int n = 0; n <= nameLen; n++) {
                    if (n > 0 && name.charAt(n - 1) == HIERARCHY_DELIMITER_CHAR) {
                        seenMatch = false;
                    }
                    if (dp[n]) {
                        seenMatch = true;
                    }
                    next[n] = seenMatch;
                }
            } else {
                char lowerPc = Character.toLowerCase(pc);
                for (int n = 0; n < nameLen; n++) {
                    if (dp[n] && Character.toLowerCase(name.charAt(n)) == lowerPc) {
                        next[n + 1] = true;
                    }
                }
            }
            dp = next;
        }
        return dp[nameLen];
    }

    /**
     * Convert a user specified store name into a server absolute name.
     * If the mailboxName begins with the namespace token,
     * return as-is, provided it is within the namespace of this user.
     * If not, need to resolve the Mailbox name for this user.
     * Example:
     * <br> Convert "INBOX" for user "Fred.Flinstone" into
     * absolute name: "#user.Fred.Flintstone.INBOX"
     *
     * @return String of absoluteName, null if not valid selection
     */
    private String getQualifiedMailboxName(GreenMailUser user, String mailboxName) {
        String userNamespace = user.getQualifiedMailboxName();

        if(ImapConstants.INBOX_NAME.equalsIgnoreCase(mailboxName)) {
            return USER_NAMESPACE + HIERARCHY_DELIMITER + userNamespace +
                HIERARCHY_DELIMITER + INBOX_NAME;
        }

        if (mailboxName.startsWith(NAMESPACE_PREFIX)) {
            return isWithinUserNamespace(userNamespace, mailboxName) ? mailboxName : null;
        } else {
            if (mailboxName.isEmpty()) {
                return USER_NAMESPACE + HIERARCHY_DELIMITER + userNamespace;
            } else {
                return USER_NAMESPACE + HIERARCHY_DELIMITER + userNamespace +
                    HIERARCHY_DELIMITER + mailboxName;
            }
        }
    }

    /**
     * Checks if an absolute mailbox name addresses the namespace root or the namespace of the user,
     * ie <i>#mail</i> or <i>#mail.&lt;user&gt;...</i>.
     * <p>
     * Compares the path components the way the store resolves them, which ignores empty
     * components and the case of a component.
     *
     * @param userNamespace       the namespace of the user, see {@link GreenMailUser#getQualifiedMailboxName()}.
     * @param absoluteMailboxName the absolute mailbox name or list pattern.
     * @return true, if the name addresses the namespace root or the namespace of the user.
     */
    private static boolean isWithinUserNamespace(String userNamespace, String absoluteMailboxName) {
        StringTokenizer tokens = new StringTokenizer(absoluteMailboxName, HIERARCHY_DELIMITER);
        if (!tokens.hasMoreTokens() || !USER_NAMESPACE.equalsIgnoreCase(tokens.nextToken())) {
            return false;
        }
        return !tokens.hasMoreTokens() || userNamespace.equalsIgnoreCase(tokens.nextToken());
    }

    /**
     * Handles all user subscriptions.
     * TODO make this a proper class
     * TODO persist
     */
    private static class MailboxSubscriptions {
        private final Map<String, Set<String>> userSubs = new ConcurrentHashMap<>();

        /**
         * Subscribes the user to the mailbox full name (deduplicated case-insensitively).
         *
         * @param user     The user making the subscription
         * @param fullName The qualified mailbox name to subscribe
         */
        void subscribe(GreenMailUser user, String fullName) {
            Set<String> subs = getUserSubs(user);
            synchronized (subs) {
                for (String existing : subs) {
                    if (existing.equalsIgnoreCase(fullName)) {
                        return;
                    }
                }
                subs.add(fullName);
            }
        }

        /**
         * Unsubscribes the user from the mailbox full name (matched case-insensitively).
         *
         * @param user     The user making the request.
         * @param fullName The qualified mailbox name to unsubscribe.
         * @return {@code true} if a matching subscription was removed.
         */
        boolean unsubscribe(GreenMailUser user, String fullName) {
            Set<String> subs = userSubs.get(user.getLogin());
            if (subs == null) {
                return false;
            }
            synchronized (subs) {
                Iterator<String> it = subs.iterator();
                while (it.hasNext()) {
                    if (it.next().equalsIgnoreCase(fullName)) {
                        it.remove();
                        return true;
                    }
                }
                return false;
            }
        }

        /**
         * Returns a snapshot of the user's subscribed qualified mailbox names.
         */
        List<String> getSubscriptions(GreenMailUser user) {
            Set<String> subs = userSubs.get(user.getLogin());
            if (subs == null) {
                return Collections.emptyList();
            }
            synchronized (subs) {
                return new ArrayList<>(subs);
            }
        }

        void clear(GreenMailUser user) {
            userSubs.remove(user.getLogin());
        }

        private Set<String> getUserSubs(GreenMailUser user) {
            return userSubs.computeIfAbsent(user.getLogin(), k -> new LinkedHashSet<>());
        }
    }

    /**
     * Non-selectable {@link MailFolder} placeholder returned by {@code LSUB} for subscribed
     * mailboxes that no longer exist in the store or for unsubscribed hierarchy ancestors
     * matched via {@code %} (RFC 3501 §§6.3.9, 7.2.2-7.2.3).
     */
    private static final class NonSelectableMailFolder implements MailFolder {
        private final String fullName;
        private final String name;

        NonSelectableMailFolder(String fullName) {
            this.fullName = fullName;
            int lastDelimiter = fullName.lastIndexOf(HIERARCHY_DELIMITER_CHAR);
            this.name = lastDelimiter >= 0 ? fullName.substring(lastDelimiter + 1) : fullName;
        }

        @Override
        public String getName() {
            return name;
        }

        @Override
        public String getFullName() {
            return fullName;
        }

        @Override
        public boolean isSelectable() {
            return false;
        }

        @Override
        public Flags getAvailableFlags() {
            return new Flags();
        }

        @Override
        public Flags getPermanentFlags() {
            return new Flags();
        }

        @Override
        public int getMessageCount() {
            return 0;
        }

        @Override
        public int getRecentCount(boolean reset) {
            return 0;
        }

        @Override
        public long getUidValidity() {
            return 0;
        }

        @Override
        public int getFirstUnseen() {
            return -1;
        }

        @Override
        public int getUnseenCount() {
            return 0;
        }

        @Override
        public long getUIDNext() {
            return 1;
        }

        @Override
        public long appendMessage(MimeMessage message, Flags flags, Date internalDate) {
            throw unsupported();
        }

        @Override
        public void deleteAllMessages() {
            throw unsupported();
        }

        @Override
        public void expunge() throws FolderException {
            throw new FolderException("Mailbox " + fullName + " is not selectable");
        }

        @Override
        public void expunge(IdRange[] idRanges) {
            throw unsupported();
        }

        @Override
        public void addListener(FolderListener listener) {
            throw unsupported();
        }

        @Override
        public void removeListener(FolderListener listener) {
            throw unsupported();
        }

        @Override
        public void store(MovingMessage mail) {
            throw unsupported();
        }

        @Override
        public void store(MimeMessage mail) {
            throw unsupported();
        }

        @Override
        public StoredMessage getMessage(long uid) {
            return null;
        }

        @Override
        public long[] getMessageUids() {
            return new long[0];
        }

        @Override
        public long[] search(SearchTerm searchTerm) {
            return new long[0];
        }

        @Override
        public long copyMessage(long uid, MailFolder toFolder) throws FolderException {
            throw new FolderException("Mailbox " + fullName + " is not selectable");
        }

        @Override
        public long moveMessage(long uid, MailFolder toFolder) throws FolderException {
            throw new FolderException("Mailbox " + fullName + " is not selectable");
        }

        @Override
        public void setFlags(Flags flags, boolean value, long uid, FolderListener silentListener, boolean addUid) throws FolderException {
            throw new FolderException("Mailbox " + fullName + " is not selectable");
        }

        @Override
        public void replaceFlags(Flags flags, long uid, FolderListener silentListener, boolean addUid) throws FolderException {
            throw new FolderException("Mailbox " + fullName + " is not selectable");
        }

        @Override
        public int getMsn(long uid) throws FolderException {
            throw new FolderException("Mailbox " + fullName + " is not selectable");
        }

        @Override
        public void signalDeletion() {
            // Nothing to notify for a non-existent/placeholder folder
        }

        @Override
        public List<StoredMessage> getMessages(MsgRangeFilter msgRangeFilter) {
            return Collections.emptyList();
        }

        @Override
        public List<StoredMessage> getMessages() {
            return Collections.emptyList();
        }

        @Override
        public List<StoredMessage> getNonDeletedMessages() {
            return Collections.emptyList();
        }

        private UnsupportedOperationException unsupported() {
            return new UnsupportedOperationException("Mailbox " + fullName + " is not selectable");
        }
    }

    @Override
    public Store getStore() {
        return store;
    }
}
