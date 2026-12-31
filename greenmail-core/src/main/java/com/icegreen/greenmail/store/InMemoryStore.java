/*
 * Copyright (c) 2014 Wael Chatila / Icegreen Technologies. All Rights Reserved.
 * This software is released under the Apache license 2.0
 * This file has been modified by the copyright holder.
 * Original file can be found at http://james.apache.org
 */
package com.icegreen.greenmail.store;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import jakarta.mail.Quota;

import com.icegreen.greenmail.imap.ImapConstants;
import com.icegreen.greenmail.imap.ImapHostManagerImpl;

/**
 * A simple in-memory implementation of {@link Store}, used for testing
 * and development. Note: this implementation does not persist *anything* to disk.
 *
 * @author Darrell DeBoer &lt;darrell@apache.org&gt;
 */
public class InMemoryStore
    implements Store, ImapConstants {
    volatile boolean quotaSupported = true;
    private final Object hierarchyLock = new Object();
    private final Object quotaLock = new Object();
    private final RootFolder rootMailbox = new RootFolder();
    private final Map<String, Long> retiredUidValidity = new ConcurrentHashMap<>();
    // Maps qualifiedRootPrefix -> (quotaRoot -> Quota) so sibling user prefixes never collide.
    private final Map<String, Map<String, Quota>> quotaMap = new HashMap<>();


    @Override
    public MailFolder getMailbox(String absoluteMailboxName) {
        if (absoluteMailboxName == null || absoluteMailboxName.isEmpty()) {
            throw new IllegalStateException("Can not extract mail root '" + USER_NAMESPACE + "' from " + absoluteMailboxName);
        }

        // #mail.3564001.INBOX — split strictly on HIERARCHY_DELIMITER so leading, trailing,
        // or consecutive delimiters are never silently collapsed into a different mailbox.
        int firstDelimiter = absoluteMailboxName.indexOf(HIERARCHY_DELIMITER_CHAR);
        String rootToken = firstDelimiter < 0
            ? absoluteMailboxName
            : absoluteMailboxName.substring(0, firstDelimiter);
        if (!USER_NAMESPACE.equalsIgnoreCase(rootToken)) {
            throw new IllegalStateException("Can not extract mail root '" + USER_NAMESPACE + "' from " + absoluteMailboxName);
        }
        if (firstDelimiter < 0) {
            return rootMailbox;
        }

        synchronized (hierarchyLock) {
            HierarchicalFolder parent = rootMailbox;
            int start = firstDelimiter + 1;
            while (parent != null) {
                int nextDelimiter = absoluteMailboxName.indexOf(HIERARCHY_DELIMITER_CHAR, start);
                String childName = nextDelimiter < 0
                    ? absoluteMailboxName.substring(start)
                    : absoluteMailboxName.substring(start, nextDelimiter);
                if (childName.isEmpty()) {
                    return null;
                }
                parent = parent.getChild(childName);
                if (nextDelimiter < 0) {
                    break;
                }
                start = nextDelimiter + 1;
            }
            return parent;
        }
    }

    @Override
    public MailFolder getMailbox(MailFolder parent, String name) {
        if (!(parent instanceof HierarchicalFolder) || name == null) {
            return null;
        }
        synchronized (hierarchyLock) {
            return ((HierarchicalFolder) parent).getChild(name);
        }
    }

    @Override
    public MailFolder createMailbox(MailFolder parent,
                                    String mailboxName,
                                    boolean selectable)
        throws FolderException {
        if (!(parent instanceof HierarchicalFolder)) {
            throw new FolderException("Parent mailbox is invalid.");
        }
        if (mailboxName == null || mailboxName.isEmpty()
            || mailboxName.indexOf(HIERARCHY_DELIMITER_CHAR) != -1
            || mailboxName.indexOf('\0') != -1) {
            throw new FolderException("Invalid mailbox name " + mailboxName);
        }
        HierarchicalFolder castParent = (HierarchicalFolder) parent;
        synchronized (hierarchyLock) {
            if (!isAttachedToRoot(castParent)) {
                throw new FolderException("Parent mailbox " + castParent.getName() + " does not exist.");
            }
            return castParent.createChild(mailboxName, selectable);
        }
    }

    @Override
    public void deleteMailbox(MailFolder folder) throws FolderException {
        if (!(folder instanceof HierarchicalFolder)) {
            throw new FolderException("Invalid mailbox " + folder);
        }
        HierarchicalFolder toDelete = (HierarchicalFolder) folder;
        synchronized (hierarchyLock) {
            HierarchicalFolder parent = toDelete.getParent();
            if (parent == null) {
                throw new FolderException("Cannot delete root mailbox " + folder.getName());
            }
            if (!isAttachedToRoot(toDelete)) {
                throw new FolderException("Mailbox " + folder.getName() + " does not exist.");
            }
            if (toDelete.hasChildren()) {
                throw new FolderException("Cannot delete mailbox " + folder.getName() + " with children.");
            }
            if (toDelete.getMessageCount() != 0) {
                throw new FolderException("Cannot delete non-empty mailbox " + folder.getName());
            }
            if (!parent.removeChild(toDelete)) {
                throw new FolderException("Mailbox " + folder.getName() + " does not exist.");
            }
            if (parent == rootMailbox) {
                // Deleting a user's account root: prune its retired UIDVALIDITY tracking entries.
                String prefix = toDelete.getFullName().toLowerCase(Locale.ROOT) + HIERARCHY_DELIMITER;
                retiredUidValidity.keySet().removeIf(k -> k.startsWith(prefix));
            } else {
                recordRetiredUidValidity(toDelete);
            }
        }
    }

    @Override
    public void renameMailbox(MailFolder existingFolder, String newName) throws FolderException {
        if (!(existingFolder instanceof HierarchicalFolder)) {
            throw new FolderException("Invalid mailbox " + existingFolder);
        }
        HierarchicalFolder toRename = (HierarchicalFolder) existingFolder;
        if (newName == null || newName.isEmpty() ||
            newName.indexOf('\0') != -1 ||
            newName.charAt(0) == HIERARCHY_DELIMITER_CHAR ||
            newName.charAt(newName.length() - 1) == HIERARCHY_DELIMITER_CHAR) {
            throw new FolderException("Invalid target mailbox name " + newName);
        }

        String[] path = newName.split('\\' + HIERARCHY_DELIMITER, -1);
        for (String segment : path) {
            if (segment.isEmpty()) {
                throw new FolderException("Invalid target mailbox name " + newName);
            }
        }
        String newFolderName = path[path.length - 1];

        synchronized (hierarchyLock) {
            HierarchicalFolder parent = toRename.getParent();
            if (parent == null || parent == rootMailbox) {
                throw new FolderException("Cannot rename root or account mailbox " + toRename.getName());
            }
            if (!isAttachedToRoot(toRename)) {
                throw new FolderException("Mailbox " + toRename.getName() + " does not exist.");
            }

            HierarchicalFolder userRoot = getUserRootFolder(toRename);

            // Resolve and validate the target parent before mutating the hierarchy, so any
            // error (missing parent, self-descendant, duplicate sibling) leaves the store untouched.
            HierarchicalFolder newParent = resolveNewParent(userRoot, toRename, newName, path);
            if (newParent.getChild(newFolderName) != null) {
                throw new FolderException("Cannot rename mailbox " + toRename.getName() + " to " + newName
                    + ", mailbox already exists");
            }

            // Record retired UIDVALIDITY values for the old names before moving/renaming.
            recordRetiredUidValiditySubtree(toRename);

            if (parent == newParent) {
                // Simple rename within the same parent
                toRename.setName(newFolderName);
            } else {
                parent.removeChild(toRename);
                toRename.moveToNewParent(newParent, newFolderName);
            }

            // RFC 3501 §§2.3.1.1, 6.3.5: Ensure UIDVALIDITY at the target path (and any renamed
            // descendants) is strictly greater than any previously retired incarnation at that name.
            ensureUidValidityAboveRetiredSubtree(toRename);
        }
    }

    /**
     * Looks up the parent a mailbox is moved to under {@code userRoot}, without modifying the hierarchy.
     *
     * @param userRoot the user's account root folder ({@code #mail.<user>}).
     * @param toRename the mailbox being renamed.
     * @param newName  the target relative mailbox name.
     * @param path     the hierarchy segments of {@code newName}.
     * @return the new parent mailbox.
     * @throws FolderException if the new parent does not exist or is the mailbox itself or a descendant.
     */
    private HierarchicalFolder resolveNewParent(HierarchicalFolder userRoot,
                                                HierarchicalFolder toRename,
                                                String newName,
                                                String[] path)
        throws FolderException {
        HierarchicalFolder newParent = userRoot;
        for (int i = 0; i < path.length - 1; i++) {
            newParent = newParent.getChild(path[i]);
            if (null == newParent) {
                throw new FolderException("Cannot rename mailbox " + toRename.getName() + " to " + newName
                    + ", mailbox " + path[i] + " does not exist");
            }
        }
        for (HierarchicalFolder ancestor = newParent; null != ancestor; ancestor = ancestor.getParent()) {
            if (ancestor == toRename) {
                throw new FolderException("Cannot rename mailbox " + toRename.getName() + " to " + newName
                    + ", a mailbox can not become a child of itself");
            }
        }
        return newParent;
    }

    private boolean isAttachedToRoot(HierarchicalFolder folder) {
        HierarchicalFolder current = folder;
        while (current != null && current != rootMailbox) {
            HierarchicalFolder parent = current.getParent();
            if (parent == null || !parent.getChildren().contains(current)) {
                return false;
            }
            current = parent;
        }
        return current == rootMailbox;
    }

    private void recordRetiredUidValidity(HierarchicalFolder folder) {
        retiredUidValidity.merge(folder.getFullName().toLowerCase(Locale.ROOT),
            folder.getUidValidity(), Math::max);
    }

    private void recordRetiredUidValiditySubtree(HierarchicalFolder folder) {
        recordRetiredUidValidity(folder);
        for (HierarchicalFolder child : folder.getChildren()) {
            recordRetiredUidValiditySubtree(child);
        }
    }

    private void ensureUidValidityAboveRetiredSubtree(HierarchicalFolder folder) {
        Long retired = retiredUidValidity.get(folder.getFullName().toLowerCase(Locale.ROOT));
        if (retired != null && folder.getUidValidity() <= retired) {
            folder.setUidValidity(HierarchicalFolder.nextUidValidity());
        }
        for (HierarchicalFolder child : folder.getChildren()) {
            ensureUidValidityAboveRetiredSubtree(child);
        }
    }

    private HierarchicalFolder getUserRootFolder(HierarchicalFolder folder) throws FolderException {
        HierarchicalFolder current = folder;
        while (current != null && current.getParent() != rootMailbox) {
            current = current.getParent();
        }
        if (current == null) {
            throw new FolderException("Cannot resolve user root for mailbox " + folder.getName());
        }
        return current;
    }

    @Override
    public Collection<MailFolder> getChildren(MailFolder parent) {
        if (!(parent instanceof HierarchicalFolder)) {
            return Collections.emptyList();
        }
        return Collections.unmodifiableCollection(((HierarchicalFolder) parent).getChildren());
    }

    @Override
    public MailFolder setSelectable(MailFolder folder, boolean selectable) {
        if (!(folder instanceof HierarchicalFolder)) {
            throw new IllegalArgumentException("Invalid mailbox " + folder);
        }
        if (folder == rootMailbox && selectable) {
            throw new IllegalArgumentException("Cannot make root mailbox selectable");
        }
        ((HierarchicalFolder) folder).setSelectable(selectable);
        return folder;
    }

    @Override
    public Collection<MailFolder> listMailboxes(String searchPattern)
        throws FolderException {
        if (searchPattern == null || searchPattern.isEmpty()) {
            return Collections.emptyList();
        }
        String qualifiedPattern = searchPattern.startsWith(NAMESPACE_PREFIX)
            ? searchPattern
            : USER_NAMESPACE + HIERARCHY_DELIMITER + searchPattern;

        List<MailFolder> mailboxes = new ArrayList<>();
        int firstWildcard = findFirstWildcard(qualifiedPattern);
        if (firstWildcard < 0) {
            if (hasEmptyPathSegment(qualifiedPattern) || !startsWithUserNamespace(qualifiedPattern)) {
                return Collections.emptyList();
            }
            MailFolder folder = getMailbox(qualifiedPattern);
            if (folder != null) {
                mailboxes.add(folder);
            }
            return Collections.unmodifiableList(mailboxes);
        }

        synchronized (hierarchyLock) {
            // Start traversal from the deepest non-wildcard ancestor folder for efficiency.
            HierarchicalFolder startFolder = rootMailbox;
            int lastDelimiterBeforeWildcard = qualifiedPattern.lastIndexOf(HIERARCHY_DELIMITER_CHAR, firstWildcard);
            if (lastDelimiterBeforeWildcard > 0) {
                String ancestorPath = qualifiedPattern.substring(0, lastDelimiterBeforeWildcard);
                if (hasEmptyPathSegment(ancestorPath) || !startsWithUserNamespace(ancestorPath)) {
                    return Collections.emptyList();
                }
                MailFolder ancestor = getMailbox(ancestorPath);
                if (!(ancestor instanceof HierarchicalFolder)) {
                    return Collections.emptyList();
                }
                startFolder = (HierarchicalFolder) ancestor;
            }

            collectMatchingMailboxes(startFolder, qualifiedPattern, mailboxes);
        }
        return Collections.unmodifiableList(mailboxes);
    }

    private static int findFirstWildcard(String pattern) {
        for (int i = 0; i < pattern.length(); i++) {
            char c = pattern.charAt(i);
            if (c == '*' || c == '%') {
                return i;
            }
        }
        return -1;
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

    private static boolean startsWithUserNamespace(String qualifiedPath) {
        int firstDot = qualifiedPath.indexOf(HIERARCHY_DELIMITER_CHAR);
        String root = firstDot < 0 ? qualifiedPath : qualifiedPath.substring(0, firstDot);
        return USER_NAMESPACE.equalsIgnoreCase(root);
    }

    private void collectMatchingMailboxes(HierarchicalFolder folder, String qualifiedPattern,
                                          Collection<MailFolder> mailboxes) {
        if (ImapHostManagerImpl.matchesMailboxPattern(folder.getFullName(), qualifiedPattern)) {
            mailboxes.add(folder);
        }
        for (HierarchicalFolder child : folder.getChildren()) {
            collectMatchingMailboxes(child, qualifiedPattern, mailboxes);
        }
    }

    @Override
    public Quota[] getQuota(final String root, final String qualifiedRootPrefix, final boolean includeDefaultRoot) {
        if (qualifiedRootPrefix == null) {
            return new Quota[0];
        }
        String lookupRoot = root == null ? "" : root;

        List<String> candidateRoots = new ArrayList<>();
        if (!includeDefaultRoot) {
            // RFC 2087 §4.2: GETQUOTA queries a single named quota root verbatim.
            candidateRoots.add(lookupRoot);
        } else {
            // RFC 2087 §4.3: GETQUOTAROOT returns all quota roots applying to the mailbox,
            // walking exact path -> ancestor hierarchy prefixes -> default root "".
            String current = lookupRoot;
            while (!current.isEmpty()) {
                candidateRoots.add(current);
                int dot = current.lastIndexOf(HIERARCHY_DELIMITER_CHAR);
                if (dot <= 0) {
                    break;
                }
                current = current.substring(0, dot);
            }
            candidateRoots.add("");
        }

        List<Quota> matched = new ArrayList<>();
        synchronized (quotaLock) {
            Map<String, Quota> userQuotas = quotaMap.get(qualifiedRootPrefix);
            if (userQuotas != null) {
                for (String candidate : candidateRoots) {
                    Quota stored = userQuotas.get(candidate);
                    if (stored != null) {
                        matched.add(copyQuota(stored));
                    }
                }
            }
        }

        for (Quota q : matched) {
            updateQuotaUsage(q, qualifiedRootPrefix);
        }
        return matched.toArray(new Quota[0]);
    }

    private void updateQuotaUsage(final Quota quota, final String qualifiedRootPrefix) {
        if (quota.resources == null || quota.resources.length == 0) {
            return;
        }

        boolean needStorage = false;
        boolean needMessages = false;
        for (Quota.Resource r : quota.resources) {
            if (STORAGE.equalsIgnoreCase(r.name)) {
                needStorage = true;
            } else if (MESSAGES.equalsIgnoreCase(r.name)) {
                needMessages = true;
            } else {
                throw new IllegalArgumentException("Quota " + r.name + " not supported");
            }
        }

        MailFolder folder = resolveQuotaRootFolder(quota.quotaRoot, qualifiedRootPrefix);
        long[] totals = new long[2]; // [0] = totalOctets, [1] = totalMessages
        if (folder != null) {
            accumulateFolderUsage(folder, needStorage, totals);
        }

        // RFC 2087 §3: STORAGE is the sum of messages' RFC822.SIZE in units of 1024 octets.
        long storageUnits = totals[0] == 0L ? 0L : ((totals[0] - 1L) / 1024L) + 1L;
        for (Quota.Resource r : quota.resources) {
            if (STORAGE.equalsIgnoreCase(r.name)) {
                r.usage = storageUnits;
            } else if (needMessages && MESSAGES.equalsIgnoreCase(r.name)) {
                r.usage = totals[1];
            }
        }
    }

    private MailFolder resolveQuotaRootFolder(final String quotaRoot, final String qualifiedRootPrefix) {
        if (qualifiedRootPrefix == null || qualifiedRootPrefix.isEmpty() || hasEmptyPathSegment(qualifiedRootPrefix)) {
            return null;
        }
        if (quotaRoot == null || quotaRoot.isEmpty()) {
            // Default user quota root "" covers the entire user account subtree.
            return getMailbox(USER_NAMESPACE + HIERARCHY_DELIMITER + qualifiedRootPrefix);
        }
        if (hasEmptyPathSegment(quotaRoot) || quotaRoot.indexOf('\0') >= 0) {
            return null;
        }
        return getMailbox(USER_NAMESPACE + HIERARCHY_DELIMITER
            + qualifiedRootPrefix + HIERARCHY_DELIMITER + quotaRoot);
    }

    private void accumulateFolderUsage(final MailFolder folder, final boolean needStorage, final long[] totals) {
        if (needStorage) {
            List<StoredMessage> messages = folder.getMessages();
            totals[1] += messages.size();
            for (StoredMessage m : messages) {
                totals[0] += Math.max(0L, m.getAttributes().getSize());
            }
        } else {
            totals[1] += folder.getMessageCount();
        }
        if (folder instanceof HierarchicalFolder) {
            for (HierarchicalFolder child : ((HierarchicalFolder) folder).getChildren()) {
                accumulateFolderUsage(child, needStorage, totals);
            }
        }
    }

    private static Quota copyQuota(final Quota source) {
        Quota copy = new Quota(source.quotaRoot == null ? "" : source.quotaRoot);
        if (source.resources == null || source.resources.length == 0) {
            copy.resources = new Quota.Resource[0];
        } else {
            copy.resources = new Quota.Resource[source.resources.length];
            for (int i = 0; i < source.resources.length; i++) {
                Quota.Resource r = source.resources[i];
                copy.resources[i] = new Quota.Resource(r.name, r.usage, r.limit);
            }
        }
        return copy;
    }

    @Override
    public void setQuota(final Quota quota, String qualifiedRootPrefix) {
        if (quota == null) {
            throw new IllegalArgumentException("Quota must not be null");
        }
        if (qualifiedRootPrefix == null) {
            throw new IllegalArgumentException("Qualified root prefix must not be null");
        }

        String root = quota.quotaRoot == null ? "" : quota.quotaRoot;
        Quota sanitized = new Quota(root);
        sanitized.resources = new Quota.Resource[0];
        if (quota.resources != null) {
            for (Quota.Resource r : quota.resources) {
                if (r == null || r.name == null) {
                    throw new IllegalArgumentException("Quota resource must not be null");
                }
                String canonicalName = r.name.toUpperCase(Locale.ROOT);
                if (!STORAGE.equals(canonicalName) && !MESSAGES.equals(canonicalName)) {
                    throw new IllegalArgumentException("Quota " + r.name + " not supported");
                }
                if (r.limit < 0) {
                    throw new IllegalArgumentException("Quota limit for " + r.name + " must be non-negative: " + r.limit);
                }
                sanitized.setResourceLimit(canonicalName, r.limit);
            }
        }

        // Save quota, discarding any previous resource limits for the named quota root (RFC 2087 §4.1).
        synchronized (quotaLock) {
            quotaMap.computeIfAbsent(qualifiedRootPrefix, k -> new HashMap<>())
                .put(root, sanitized);
        }
    }

    @Override
    public void deleteQuota(String qualifiedRootPrefix) {
        if (qualifiedRootPrefix == null) {
            return;
        }
        synchronized (quotaLock) {
            quotaMap.remove(qualifiedRootPrefix);
        }
    }

    @Override
    public boolean isQuotaSupported() {
        return quotaSupported;
    }

    @Override
    public void setQuotaSupported(final boolean pQuotaSupported) {
        quotaSupported = pQuotaSupported;
    }
}
