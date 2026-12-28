/*
 * Copyright (c) 2014 Wael Chatila / Icegreen Technologies. All Rights Reserved.
 * This software is released under the Apache license 2.0
 * This file has been modified by the copyright holder.
 * Original file can be found at http://james.apache.org
 */
package com.icegreen.greenmail.store;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

import jakarta.mail.MessagingException;
import jakarta.mail.Quota;

import com.icegreen.greenmail.imap.ImapConstants;
import com.icegreen.greenmail.imap.ImapHostManagerImpl;

/**
 * A simple in-memory implementation of {@link Store}, used for testing
 * and development. Note: this implementation does not persist *anything* to disk.
 *
 * @author Darrell DeBoer <darrell@apache.org>
 */
public class InMemoryStore
    implements Store, ImapConstants {
    volatile boolean quotaSupported = true;
    private final Object hierarchyLock = new Object();
    private final RootFolder rootMailbox = new RootFolder();
    private final Map<String, Long> retiredUidValidity = new ConcurrentHashMap<>();
    private final Map<String, Set<Quota>> quotaMap = new HashMap<>();


    @Override
    public MailFolder getMailbox(String absoluteMailboxName) {
        // #mail.3564001.INBOX
        StringTokenizer tokens = new StringTokenizer(absoluteMailboxName, HIERARCHY_DELIMITER);

        // The first token must be "#mail"
        if (!tokens.hasMoreTokens() ||
            !tokens.nextToken().equalsIgnoreCase(USER_NAMESPACE)) {
            throw new IllegalStateException("Can not extract mail root '" + USER_NAMESPACE + "' from  " + absoluteMailboxName);
        }

        HierarchicalFolder parent = rootMailbox;
        while (parent != null && tokens.hasMoreTokens()) {
            String childName = tokens.nextToken();
            parent = parent.getChild(childName);
        }
        return parent;
    }

    @Override
    public MailFolder getMailbox(MailFolder parent, String name) {
        return ((HierarchicalFolder) parent).getChild(name);
    }

    @Override
    public MailFolder createMailbox(MailFolder parent,
                                    String mailboxName,
                                    boolean selectable)
        throws FolderException {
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
        HierarchicalFolder toDelete = (HierarchicalFolder) folder;
        synchronized (hierarchyLock) {
            if (toDelete.hasChildren()) {
                throw new FolderException("Cannot delete mailbox " + folder.getName() + " with children.");
            }

            if (toDelete.getMessageCount() != 0) {
                throw new FolderException("Cannot delete non-empty mailbox " + folder.getName());
            }

            HierarchicalFolder parent = toDelete.getParent();
            if (parent == null) {
                throw new FolderException("Cannot delete root mailbox " + folder.getName());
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
        HierarchicalFolder toRename = (HierarchicalFolder) existingFolder;
        if (newName == null || newName.isEmpty() ||
            newName.indexOf('\0') != -1 ||
            newName.charAt(0) == HIERARCHY_DELIMITER_CHAR ||
            newName.charAt(newName.length() - 1) == HIERARCHY_DELIMITER_CHAR) {
            throw new FolderException("Invalid target mailbox name " + newName);
        }

        String[] path = newName.split('\\' + ImapConstants.HIERARCHY_DELIMITER, -1);
        for (String segment : path) {
            if (segment.isEmpty()) {
                throw new FolderException("Invalid target mailbox name " + newName);
            }
        }
        String newFolderName = path[path.length - 1];

        synchronized (hierarchyLock) {
            HierarchicalFolder parent = toRename.getParent();
            if (parent == null || parent == rootMailbox || !parent.getChildren().contains(toRename)) {
                throw new FolderException("Cannot rename root or account mailbox " + toRename.getName());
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
        return Collections.unmodifiableCollection(((HierarchicalFolder) parent).getChildren());
    }

    @Override
    public MailFolder setSelectable(MailFolder folder, boolean selectable) {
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
                return mailboxes;
            }
            MailFolder folder = getMailbox(qualifiedPattern);
            if (folder != null) {
                mailboxes.add(folder);
            }
            return mailboxes;
        }

        // Start traversal from the deepest non-wildcard ancestor folder for efficiency.
        HierarchicalFolder startFolder = rootMailbox;
        int lastDelimiterBeforeWildcard = qualifiedPattern.lastIndexOf(HIERARCHY_DELIMITER_CHAR, firstWildcard);
        if (lastDelimiterBeforeWildcard > 0) {
            String ancestorPath = qualifiedPattern.substring(0, lastDelimiterBeforeWildcard);
            if (hasEmptyPathSegment(ancestorPath) || !startsWithUserNamespace(ancestorPath)) {
                return mailboxes;
            }
            MailFolder ancestor = getMailbox(ancestorPath);
            if (!(ancestor instanceof HierarchicalFolder)) {
                return mailboxes;
            }
            startFolder = (HierarchicalFolder) ancestor;
        }

        collectMatchingMailboxes(startFolder, qualifiedPattern, mailboxes);
        return mailboxes;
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
        Set<String> rootPaths = new HashSet<>();
        if (!root.contains(ImapConstants.HIERARCHY_DELIMITER)) {
            rootPaths.add(qualifiedRootPrefix + root);
        } else {
            for (String r : root.split(ImapConstants.HIERARCHY_DELIMITER)) {
                rootPaths.add(qualifiedRootPrefix + r);
            }
        }
        if (includeDefaultRoot) {
            rootPaths.add(qualifiedRootPrefix); // Add default root
        }

        Set<Quota> collectedQuotas = new HashSet<>();
        for (String p : rootPaths) {
            Set<Quota> quotas = quotaMap.get(p);
            if (null != quotas) {
                collectedQuotas.addAll(quotas);
            }
        }
        updateQuotas(collectedQuotas, qualifiedRootPrefix);
        return collectedQuotas.toArray(new Quota[0]);
    }

    private void updateQuotas(final Set<Quota> quotas,
                              final String qualifiedRootPrefix) {
        for (Quota q : quotas) {
            updateQuota(q, qualifiedRootPrefix);
        }
    }

    private void updateQuota(final Quota quota, final String pQualifiedRootPrefix) {
        MailFolder folder = getMailbox(
            ImapConstants.USER_NAMESPACE + ImapConstants.HIERARCHY_DELIMITER +
                pQualifiedRootPrefix + ImapConstants.HIERARCHY_DELIMITER +
                quota.quotaRoot);
        try {
            for (Quota.Resource r : quota.resources) {
                if (STORAGE.equals(r.name)) {
                    long size = 0;
                    if (null != folder) { // Could be deleted
                        for (StoredMessage m : folder.getMessages()) {
                            size += m.getMimeMessage().getSize();
                        }
                    }
                    r.usage = size;
                } else if (MESSAGES.equals(r.name)) {
                    if (null != folder) { // Could be deleted
                        r.usage = folder.getMessageCount();
                    } else {
                        r.usage = 0L;
                    }
                } else {
                    throw new IllegalStateException("Quota " + r.name + " not supported");
                }
            }
        } catch (MessagingException ex) {
            throw new IllegalStateException("Can not update/verify quota " + quota, ex);
        }
    }

    @Override
    public void setQuota(final Quota quota, String qualifiedRootPrefix) {
        // Validate
        for (Quota.Resource r : quota.resources) {
            if (!STORAGE.equals(r.name) && !MESSAGES.equals(r.name)) {
                throw new IllegalStateException("Quota " + r.name + " not supported");
            }
        }

        // Save quota
        Set<Quota> quotas = quotaMap.get(qualifiedRootPrefix + quota.quotaRoot);
        if (null == quotas) {
            quotas = new HashSet<>();
            quotaMap.put(qualifiedRootPrefix + quota.quotaRoot, quotas);
        } else {
            quotas.clear(); // " Any previous resource limits for the named quota root are discarded"
        }
        quotas.add(quota);
    }

    @Override
    public void deleteQuota(String qualifiedRootPrefix) {
        quotaMap.keySet().removeIf(key -> key.startsWith(qualifiedRootPrefix));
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
