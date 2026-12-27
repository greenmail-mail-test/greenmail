/*
 * Copyright (c) 2014 Wael Chatila / Icegreen Technologies. All Rights Reserved.
 * This software is released under the Apache license 2.0
 * This file has been modified by the copyright holder.
 * Original file can be found at http://james.apache.org
 */
package com.icegreen.greenmail.store;

import java.util.*;

import jakarta.mail.MessagingException;
import jakarta.mail.Quota;

import com.icegreen.greenmail.imap.ImapConstants;

/**
 * A simple in-memory implementation of {@link Store}, used for testing
 * and development. Note: this implementation does not persist *anything* to disk.
 *
 * @author Darrell DeBoer <darrell@apache.org>
 */
public class InMemoryStore
    implements Store, ImapConstants {
    boolean quotaSupported = true;
    private final RootFolder rootMailbox = new RootFolder();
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
        if (mailboxName.indexOf(HIERARCHY_DELIMITER_CHAR) != -1) {
            throw new FolderException("Invalid mailbox name " + mailboxName);
        }
        HierarchicalFolder castParent = (HierarchicalFolder) parent;
        HierarchicalFolder child = castParent.createChild(mailboxName);
        child.setSelectable(selectable);
        return child;
    }

    @Override
    public void deleteMailbox(MailFolder folder) throws FolderException {
        HierarchicalFolder toDelete = (HierarchicalFolder) folder;

        if (toDelete.hasChildren()) {
            throw new FolderException("Cannot delete mailbox " + folder.getName() + " with children.");
        }

        if (toDelete.getMessageCount() != 0) {
            throw new FolderException("Cannot delete non-empty mailbox " + folder.getName());
        }

        HierarchicalFolder parent = toDelete.getParent();
        parent.removeChild(toDelete);
    }

    @Override
    public void renameMailbox(MailFolder existingFolder, String newName) throws FolderException {
        HierarchicalFolder toRename = (HierarchicalFolder) existingFolder;
        HierarchicalFolder parent = toRename.getParent();
        if (parent == null || parent == rootMailbox) {
            throw new FolderException("Cannot rename root or account mailbox " + toRename.getName());
        }
        if (newName == null || newName.isEmpty() ||
            newName.charAt(0) == HIERARCHY_DELIMITER_CHAR ||
            newName.charAt(newName.length() - 1) == HIERARCHY_DELIMITER_CHAR) {
            throw new FolderException("Invalid target mailbox name " + newName);
        }

        HierarchicalFolder userRoot = getUserRootFolder(toRename);
        String[] path = newName.split('\\' + ImapConstants.HIERARCHY_DELIMITER, -1);
        for (String segment : path) {
            if (segment.isEmpty()) {
                throw new FolderException("Invalid target mailbox name " + newName);
            }
        }
        String newFolderName = path[path.length - 1];

        // Resolve the target parent from userRoot before mutating the hierarchy, so any
        // error (missing parent, self-descendant, duplicate sibling) leaves the hierarchy untouched.
        HierarchicalFolder newParent = resolveNewParent(userRoot, toRename, newName, path);
        if (newParent.getChild(newFolderName) != null) {
            throw new FolderException("Cannot rename mailbox " + toRename.getName() + " to " + newName
                + ", mailbox already exists");
        }

        if (parent == newParent) {
            // Simple rename within the same parent
            toRename.setName(newFolderName);
        } else {
            parent.removeChild(toRename);
            toRename.moveToNewParent(newParent);
            toRename.setName(newFolderName);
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
        int starIndex = searchPattern.indexOf('*');
        int percentIndex = searchPattern.indexOf('%');

        // We only handle wildcard at the end of the search pattern.
        if ((starIndex > -1 && starIndex < searchPattern.length() - 1) ||
            (percentIndex > -1 && percentIndex < searchPattern.length() - 1)) {
            throw new FolderException("Wildcard characters <" + searchPattern
                + "> are only handled as the last character of a list argument");
        }

        List<MailFolder> mailboxes = new ArrayList<>();
        if (starIndex != -1 || percentIndex != -1) {
            int lastDot = searchPattern.lastIndexOf(HIERARCHY_DELIMITER);
            String parentName;
            if (lastDot < 0) {
                parentName = USER_NAMESPACE;
            } else {
                parentName = searchPattern.substring(0, lastDot);
            }
            String matchPattern = searchPattern.substring(lastDot + 1, searchPattern.length() - 1);

            HierarchicalFolder parent = (HierarchicalFolder) getMailbox(parentName);
            // If the parent from the search pattern doesn't exist,
            // return empty.
            if (parent != null) {
                for (final HierarchicalFolder child : parent.getChildren()) {
                    if (child.getName().startsWith(matchPattern)) {
                        mailboxes.add(child);

                        if (starIndex != -1) {
                            addAllChildren(child, mailboxes);
                        }
                    }
                }
            }

        } else {
            MailFolder folder = getMailbox(searchPattern);
            if (folder != null) {
                mailboxes.add(folder);
            }
        }

        return mailboxes;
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

    private void addAllChildren(HierarchicalFolder mailbox, Collection<MailFolder> mailboxes) {
        Collection<HierarchicalFolder> children = mailbox.getChildren();
        for (HierarchicalFolder child : children) {
            mailboxes.add(child);
            addAllChildren(child, mailboxes);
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
