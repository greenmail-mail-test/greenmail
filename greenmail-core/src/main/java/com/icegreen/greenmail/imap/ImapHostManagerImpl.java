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

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.StringTokenizer;
import java.util.concurrent.ConcurrentHashMap;

/**
 * An initial implementation of an ImapHost. By default, uses,
 * the {@link com.icegreen.greenmail.store.InMemoryStore} implementation of {@link com.icegreen.greenmail.store.Store}.
 *
 * @author Darrell DeBoer &lt;darrell@apache.org&gt;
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
            if (root != null) {
                MailFolder userRoot = store.getMailbox(root, user.getQualifiedMailboxName());
                if (userRoot != null) {
                    store.deleteMailbox(userRoot);
                }
            }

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
        String qualifiedName = getQualifiedMailboxName(user, mailboxName, true);
        if (null == qualifiedName) {
            if (user != null && mailboxName != null && mailboxName.startsWith(NAMESPACE_PREFIX)
                && mailboxName.indexOf('\0') < 0) {
                throw new FolderException("Cannot create mailbox " + mailboxName +
                    " outside of the namespace of user " + user.getEmail());
            }
            throw new FolderException("Invalid mailbox name " + mailboxName);
        }
        MailFolder existing = store.getMailbox(qualifiedName);
        if (existing != null) {
            return upgradeNoSelectOrFail(existing, mailboxName);
        }

        StringTokenizer tokens = new StringTokenizer(qualifiedName,
            HIERARCHY_DELIMITER);

        if (tokens.countTokens() < 3) {
            throw new FolderException("Cannot create store at namespace level.");
        }

        String namespaceRoot = tokens.nextToken();
        MailFolder root = store.getMailbox(namespaceRoot);
        if (root == null) {
            throw new FolderException("Invalid namespace " + namespaceRoot);
        }
        String userSegment = tokens.nextToken();
        MailFolder folder = store.getMailbox(root, userSegment);
        if (folder == null) {
            throw new FolderException("No mail account for user " + user.getEmail());
        }

        while (tokens.hasMoreTokens()) {
            // Get the next name from the list, and find the child
            String childName = tokens.nextToken();
            boolean makeSelectable = !tokens.hasMoreTokens();
            MailFolder child = store.getMailbox(folder, childName);
            // Create if necessary
            if (child == null) {
                // TODO check permissions.
                try {
                    child = store.createMailbox(folder, childName, makeSelectable);
                } catch (FolderException e) {
                    // Another thread may have concurrently created this segment
                    child = store.getMailbox(folder, childName);
                    if (child == null) {
                        throw e;
                    }
                    if (makeSelectable) {
                        return upgradeNoSelectOrFail(child, mailboxName);
                    }
                }
            } else if (makeSelectable) {
                return upgradeNoSelectOrFail(child, mailboxName);
            }
            folder = child;
        }

        return folder;
    }

    private MailFolder upgradeNoSelectOrFail(MailFolder existing, String mailboxName)
        throws FolderException {
        synchronized (existing) {
            if (existing.isSelectable()) {
                throw new FolderException("Mailbox " + mailboxName + " already exists.");
            }
            // RFC 3501 §§6.3.3–6.3.4: Upgrade an existing \Noselect intermediate hierarchy
            // level (depth >= 3) to selectable while preserving its UID state.
            return store.setSelectable(existing, true);
        }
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
        if (tokens.countTokens() != 3 || !USER_NAMESPACE.equalsIgnoreCase(tokens.nextToken())) {
            return false;
        }
        tokens.nextToken(); // The user namespace
        return INBOX_NAME.equalsIgnoreCase(tokens.nextToken());
    }

    private void deleteFolder(GreenMailUser user, MailFolder toDelete) throws FolderException {
        if (store.getChildren(toDelete).isEmpty()) {
            toDelete.deleteAllMessages();
            toDelete.signalDeletion();
            store.deleteMailbox(toDelete);
        } else {
            boolean becameNonSelectable = false;
            synchronized (toDelete) {
                if (toDelete.isSelectable()) {
                    toDelete.deleteAllMessages();
                    store.setSelectable(toDelete, false);
                    becameNonSelectable = true;
                }
            }
            if (becameNonSelectable) {
                toDelete.signalDeletion();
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

        String qualifiedNewName = getQualifiedMailboxName(user, newMailboxName);
        if (qualifiedNewName == null) {
            if (newMailboxName == null || newMailboxName.isEmpty() || newMailboxName.indexOf('\0') >= 0) {
                throw new FolderException("Invalid target mailbox name " + newMailboxName);
            }
            throw new FolderException("Cannot rename mailbox " + oldMailboxName + " to " +
                newMailboxName + " for user " + user.getEmail());
        }
        if (store.getMailbox(qualifiedNewName) != null) {
            throw new FolderException("Cannot rename mailbox " + oldMailboxName + " to " +
                newMailboxName + ", the name already existed mailbox for user " + user.getEmail());
        }

        // TODO: check permissions.

        // Handle case where existing is INBOX
        //          - just create new folder, move all messages (preserving flags,
        //            notifying selected INBOX listeners via EXPUNGE, and not losing
        //            concurrently arriving messages), and leave INBOX (with children) intact.
        if (isAccountInbox(existingFolder)) {
            MailFolder newBox = createMailbox(user, newMailboxName);
            long[] uids = existingFolder.getMessageUids();
            for (long uid : uids) {
                try {
                    existingFolder.moveMessage(uid, newBox);
                } catch (FolderException e) {
                    // Message may have been concurrently expunged between getMessageUids() and moveMessage().
                    if (existingFolder.getMessage(uid) != null) {
                        throw e;
                    }
                }
            }
            return;
        }

        String personalNamespacePrefix = USER_NAMESPACE + HIERARCHY_DELIMITER +
            user.getQualifiedMailboxName() + HIERARCHY_DELIMITER;
        String relativeNewName = qualifiedNewName.substring(personalNamespacePrefix.length());
        store.renameMailbox(existingFolder, relativeNewName);
    }

    /**
     * @see ImapHostManager#listSubscribedMailboxes
     */
    @Override
    public Collection<MailFolder> listSubscribedMailboxes(GreenMailUser user,
                                                          String mailboxPattern)
        throws FolderException {
        String qualifiedPattern = getQualifiedMailboxName(user, mailboxPattern, false);
        if (null == qualifiedPattern) {
            return Collections.emptyList(); // Not accessible for user
        }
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
            if (matchesMailboxPattern(subFullName, qualifiedPattern)) {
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
        if (qualifiedPattern.endsWith("%")) {
            int searchStart = personalNamespace.length() + 1;
            for (String subFullName : subscribedNames) {
                if (subFullName.length() <= searchStart) {
                    continue;
                }
                int dotIdx = subFullName.indexOf(HIERARCHY_DELIMITER_CHAR, searchStart);
                while (dotIdx > 0) {
                    String ancestor = subFullName.substring(0, dotIdx);
                    String ancestorKey = ancestor.toLowerCase(Locale.ROOT);
                    if (!matches.containsKey(ancestorKey) && matchesMailboxPattern(ancestor, qualifiedPattern)) {
                        matches.put(ancestorKey, new NonSelectableMailFolder(ancestor));
                    }
                    dotIdx = subFullName.indexOf(HIERARCHY_DELIMITER_CHAR, dotIdx + 1);
                }
            }
        }

        return new ArrayList<>(matches.values());
    }

    /**
     * @see ImapHostManager#listMailboxes
     */
    @Override
    public Collection<MailFolder> listMailboxes(GreenMailUser user,
                                                String mailboxPattern)
        throws FolderException {
        String qualifiedPattern = getQualifiedMailboxName(user, mailboxPattern, false);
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
        boolean removed = subscriptions.unsubscribe(user, qualifiedName);
        if (!removed && store.getMailbox(qualifiedName) == null) {
            throw new FolderException("No such folder : " + mailboxName);
        }
    }

    /**
     * Matches an IMAP mailbox full name against a pattern supporting '*' (zero or more of any
     * character) and '%' (zero or more characters except the hierarchy delimiter).
     * Comparison is case-insensitive, matching {@link InMemoryStore}'s mailbox lookup semantics.
     */
    public static boolean matchesMailboxPattern(String name, String pattern) {
        if (name == null || pattern == null) {
            return false;
        }
        int nameLen = name.length();
        int patternLen = pattern.length();
        boolean[] dp = new boolean[nameLen + 1];
        boolean[] next = new boolean[nameLen + 1];
        dp[0] = true;

        for (int p = 0; p < patternLen; p++) {
            char pc = pattern.charAt(p);
            if ((pc == '*' || pc == '%') && p > 0 && pattern.charAt(p - 1) == pc) {
                continue;
            }
            Arrays.fill(next, false);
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
                char upperPc = Character.toUpperCase(pc);
                for (int n = 0; n < nameLen; n++) {
                    if (dp[n]) {
                        char nc = name.charAt(n);
                        if (nc == pc || Character.toLowerCase(nc) == lowerPc || Character.toUpperCase(nc) == upperPc) {
                            next[n + 1] = true;
                        }
                    }
                }
            }
            boolean[] swap = dp;
            dp = next;
            next = swap;
        }
        return dp[nameLen];
    }

    /**
     * Converts a user-specified concrete mailbox name into a server-absolute name strictly
     * within the user's personal namespace ({@code #mail.<user>.<mailbox>}), or returns
     * {@code null} if empty, outside the user's namespace, addressing a namespace/account
     * root, or containing empty hierarchy segments.
     */
    private String getQualifiedMailboxName(GreenMailUser user, String mailboxName) {
        return getQualifiedMailboxName(user, mailboxName, false);
    }

    /**
     * Converts a user-specified concrete mailbox name into a server-absolute name strictly
     * within the user's personal namespace ({@code #mail.<user>.<mailbox>}).
     *
     * @param user                   the user making the request.
     * @param mailboxName            the user-supplied mailbox name.
     * @param allowTrailingDelimiter if {@code true}, strips a single trailing hierarchy
     *                               delimiter per RFC 3501 §6.3.3 ({@code CREATE}).
     * @return canonical absolute mailbox name, or {@code null} if invalid or inaccessible.
     */
    private String getQualifiedMailboxName(GreenMailUser user, String mailboxName,
                                           boolean allowTrailingDelimiter) {
        if (user == null || mailboxName == null || mailboxName.isEmpty()
            || mailboxName.indexOf('\0') >= 0) {
            return null;
        }
        String userNamespace = user.getQualifiedMailboxName();
        if (userNamespace == null || userNamespace.isEmpty()) {
            return null;
        }

        String candidate = mailboxName;
        if (allowTrailingDelimiter && candidate.charAt(candidate.length() - 1) == HIERARCHY_DELIMITER_CHAR) {
            candidate = candidate.substring(0, candidate.length() - 1);
            if (candidate.isEmpty()) {
                return null;
            }
        }

        String relativePath = extractRelativePathInUserNamespace(userNamespace, candidate);
        if (relativePath == null || hasEmptyPathSegment(relativePath)) {
            return null;
        }

        return USER_NAMESPACE + HIERARCHY_DELIMITER + userNamespace +
            HIERARCHY_DELIMITER + normalizeInboxPrefix(relativePath);
    }

    /**
     * Extracts the relative mailbox path (or pattern) inside {@code #mail.<user>.}.
     * For names starting with {@code #}, requires an exact {@code #mail.<user>.<rest>} prefix
     * (case-insensitive on {@code #mail} and {@code <user>}) with a non-empty {@code <rest>}.
     */
    private static String extractRelativePathInUserNamespace(String userNamespace, String mailboxName) {
        if (!mailboxName.startsWith(NAMESPACE_PREFIX)) {
            return mailboxName;
        }
        int firstDot = mailboxName.indexOf(HIERARCHY_DELIMITER_CHAR);
        if (firstDot < 0 || !USER_NAMESPACE.equalsIgnoreCase(mailboxName.substring(0, firstDot))) {
            return null;
        }
        int secondDot = mailboxName.indexOf(HIERARCHY_DELIMITER_CHAR, firstDot + 1);
        if (secondDot < 0 || !userNamespace.equalsIgnoreCase(mailboxName.substring(firstDot + 1, secondDot))) {
            return null;
        }
        String relative = mailboxName.substring(secondDot + 1);
        return relative.isEmpty() ? null : relative;
    }

    private static boolean hasEmptyPathSegment(String path) {
        int len = path.length();
        if (len == 0 || path.charAt(0) == HIERARCHY_DELIMITER_CHAR ||
            path.charAt(len - 1) == HIERARCHY_DELIMITER_CHAR) {
            return true;
        }
        for (int i = 1; i < len; i++) {
            if (path.charAt(i) == HIERARCHY_DELIMITER_CHAR &&
                path.charAt(i - 1) == HIERARCHY_DELIMITER_CHAR) {
                return true;
            }
        }
        return false;
    }

    private static String normalizeInboxPrefix(String relativePath) {
        int firstDot = relativePath.indexOf(HIERARCHY_DELIMITER_CHAR);
        if (firstDot < 0) {
            return INBOX_NAME.equalsIgnoreCase(relativePath) ? INBOX_NAME : relativePath;
        }
        String firstSegment = relativePath.substring(0, firstDot);
        if (INBOX_NAME.equalsIgnoreCase(firstSegment)) {
            return INBOX_NAME + relativePath.substring(firstDot);
        }
        return relativePath;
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
            Set<String> subs = userSubs.get(userKey(user));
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
            Set<String> subs = userSubs.get(userKey(user));
            if (subs == null) {
                return Collections.emptyList();
            }
            synchronized (subs) {
                return new ArrayList<>(subs);
            }
        }

        void clear(GreenMailUser user) {
            if (user == null) {
                return;
            }
            userSubs.remove(userKey(user));
        }

        private Set<String> getUserSubs(GreenMailUser user) {
            return userSubs.computeIfAbsent(userKey(user), k -> new LinkedHashSet<>());
        }

        private static String userKey(GreenMailUser user) {
            if (user == null) {
                return "";
            }
            String id = firstNonBlank(
                user.getQualifiedMailboxName(),
                user.getLogin(),
                user.getEmail()
            );
            return id == null ? "" : id.trim().toLowerCase(Locale.ROOT);
        }

        private static String firstNonBlank(String... candidates) {
            for (String candidate : candidates) {
                if (candidate != null && !candidate.trim().isEmpty()) {
                    return candidate;
                }
            }
            return null;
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
