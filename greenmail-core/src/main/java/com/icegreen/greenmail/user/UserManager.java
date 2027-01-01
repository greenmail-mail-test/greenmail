/*
 * Copyright (c) 2014 Wael Chatila / Icegreen Technologies. All Rights Reserved.
 * This software is released under the Apache license 2.0
 * This file has been used and modified.
 * Original file can be found on http://foedus.sourceforge.net
 */
package com.icegreen.greenmail.user;

import com.icegreen.greenmail.imap.ImapHostManager;
import com.icegreen.greenmail.mail.MailAddress;
import com.icegreen.greenmail.mail.MovingMessage;
import jakarta.mail.BodyPart;
import jakarta.mail.MessagingException;
import jakarta.mail.Multipart;
import jakarta.mail.Part;
import jakarta.mail.internet.MimeBodyPart;
import jakarta.mail.internet.MimeMessage;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.util.Collection;
import java.util.Collections;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Predicate;
import java.util.stream.Stream;

/**
 * Manages GreenMail user accounts, authentication settings, and incoming message delivery.
 */
public class UserManager {
    private static final Logger log = LoggerFactory.getLogger(UserManager.class);
    /**
     * User list by their trimmed, lower-cased usernames
     */
    private final Map<String, GreenMailUser> loginToUser = new ConcurrentHashMap<>();
    private final Map<String, GreenMailUser> emailToUser = new ConcurrentHashMap<>();
    private final ImapHostManager imapHostManager;
    private volatile boolean authRequired = true;
    private boolean sieveIgnoreDetailEnabled = false;
    private boolean discardAttachmentsEnabled = false;

    private MessageDeliveryHandler messageDeliveryHandler = (msg, mailAddress) -> {
        String email;
        if (sieveIgnoreDetailEnabled) {
            email = buildEmailIgnoringDetail(mailAddress);
        } else {
            email = mailAddress.getEmail();
        }
        return getOrCreateUser(email, email, email);
    };

    /**
     * Creates a user manager backed by the given IMAP host manager.
     *
     * @param imapHostManager the IMAP host manager used for user mailboxes
     */
    public UserManager(ImapHostManager imapHostManager) {
        this.imapHostManager = imapHostManager;
    }

    /**
     * Looks up a user by login name (trimmed and case-insensitive).
     *
     * @param login the login name
     * @return the matching user, or {@code null} if not found
     */
    public GreenMailUser getUser(String login) {
        return loginToUser.get(normalizerUserName(login));
    }

    /**
     * Looks up a user by email address (trimmed and case-insensitive).
     *
     * @param email the email address
     * @return the matching user, or {@code null} if not found
     */
    public GreenMailUser getUserByEmail(String email) {
        return emailToUser.get(normalizerUserName(email));
    }

    /**
     * Finds users matching predicate.
     *
     * @param predicate the predicate for selecting users.
     * @return a stream of matching users.
     */
    public Stream<GreenMailUser> findUsers(Predicate<GreenMailUser> predicate) {
        return loginToUser.values().stream().filter(predicate);
    }

    /**
     * Gets the user of the given email or login, creating it if it does not exist yet.
     * <p>
     * Lookup and creation are atomic, so concurrent requests for a not yet known user
     * (eg two SMTP connections delivering to the same new recipient) share one user
     * instead of one of them failing because the other one won the race.
     *
     * @param email    the email address.
     * @param login    the login.
     * @param password the password.
     * @return the existing or newly created user, never null.
     * @throws UserException if the user can not be created.
     */
    public synchronized GreenMailUser getOrCreateUser(String email, String login, String password)
        throws UserException {
        GreenMailUser user = getUserByEmail(email);
        if (null == user) {
            user = getUser(login);
        }
        if (null != user) {
            return user;
        }
        user = createUser(email, login, password);
        log.info(
            "Created user login {} for address {} with password {} because it didn't exist before.",
            login, email, password);
        return user;
    }

    /**
     * Creates a new user account and its default mailbox.
     *
     * @param email    the email address
     * @param login    the login name
     * @param password the password
     * @return the created user
     * @throws UserException if a user with the same email or login already exists
     */
    public synchronized GreenMailUser createUser(String email, String login, String password) throws UserException {
        log.debug("Creating user {}", email);
        // Check that user does not exist
        if(getUserByEmail(email)!=null) {
            throw new UserException("Can not create new user as another user of same email '" + email +
            "' already exists");
        }
        if(getUser(login)!=null) {
            throw new UserException("Can not create new user as another user of same login '" + login +
                "' already exists");
        }
        GreenMailUser user = new UserImpl(email, login, password, imapHostManager);
        user.create();
        loginToUser.put(normalizerUserName(user.getLogin()), user);
        emailToUser.put(normalizerUserName(user.getEmail()), user);
        return user;
    }

    /**
     * Deletes a user account and its mailboxes.
     *
     * @param user the user to delete
     */
    public synchronized void deleteUser(GreenMailUser user) {
        log.debug("Deleting user {}", user);
        GreenMailUser deletedUser = loginToUser.remove(normalizerUserName(user.getLogin()));
        if (deletedUser != null) {
            emailToUser.remove(normalizerUserName(deletedUser.getEmail()));
            deletedUser.delete();
        }
    }

    /**
     * Lists all registered users.
     *
     * @return an unmodifiable collection of registered users
     */
    public Collection<GreenMailUser> listUser() {
        return Collections.unmodifiableCollection(loginToUser.values());
    }

    /**
     * Authenticates a user by login name and password.
     * When authentication is disabled, auto-creates the user if needed and returns {@code true}.
     *
     * @param userId   the login name
     * @param password the password
     * @return {@code true} if authentication succeeds
     */
    public boolean test(String userId, String password) {
        log.debug("Authenticating user {}", userId);
        GreenMailUser u = getUser(userId);

        if (!authRequired) {
            try {
                getOrCreateUser(userId, userId, password); // Auto create user
            } catch (UserException e) {
                throw new IllegalStateException("Failed to create user with userid=" + userId, e);
            }

            return true; // Always authenticate successfully if no auth required
        }

        if(u == null) {
            return false;
        }

        try {
            u.authenticate(password);
        } catch (UserException e) {
            return false;
        }

        return true;
    }



    /**
     * Enables or disables credential verification during authentication.
     *
     * @param auth {@code true} to require valid user credentials, {@code false} to accept any credentials
     */
    public void setAuthRequired(boolean auth) {
        authRequired = auth;
    }

    /**
     * Checks whether authentication requires valid user credentials.
     *
     * @return {@code true} if authentication is required
     */
    public boolean isAuthRequired() {
        return authRequired;
    }

    /**
     * Enables or disables RFC 5233 Sieve sub-address detail stripping during delivery.
     *
     * @param sieveIgnoreDetail {@code true} to strip address details
     */
    public void setSieveIgnoreDetail(boolean sieveIgnoreDetail) {
        sieveIgnoreDetailEnabled = sieveIgnoreDetail;
    }

    /**
     * Enables or disables discarding attachments before storing delivered messages.
     *
     * @param discardAttachments {@code true} to strip attachments on delivery
     */
    public void setDiscardAttachments(boolean discardAttachments) {
        discardAttachmentsEnabled = discardAttachments;
    }

    /**
     * Gets the backing IMAP host manager.
     *
     * @return the IMAP host manager
     */
    public ImapHostManager getImapHostManager() {
        return imapHostManager;
    }

    /**
     * Normalize the username (to lowercase, trim)
     *
     * @param login Login name
     * @return Normalized name
     */
    private static String normalizerUserName(String login) {
        return login.trim().toLowerCase(Locale.ENGLISH);
    }

    /**
     * Checks if user exists.
     *
     * @param userId the user id, which can be an email or the login.
     * @return true, if user exists.
     */
    public boolean hasUser(String userId) {
        String normalized = normalizerUserName(userId);
        return loginToUser.containsKey(normalized) || emailToUser.containsKey(normalized);
    }

    /**
     * Sets the handler responsible for resolving the destination user for an incoming message.
     *
     * @param deliveryHandler the delivery handler
     */
    public void setMessageDeliveryHandler(MessageDeliveryHandler deliveryHandler) {
        this.messageDeliveryHandler = deliveryHandler;
    }

    /**
     * Gets the current message delivery handler.
     *
     * @return the message delivery handler
     */
    public MessageDeliveryHandler getMessageDeliveryHandler() {
        return messageDeliveryHandler;
    }

    /**
     * Delivers an incoming message to the user resolved for the given recipient address.
     *
     * @param msg         the incoming message
     * @param mailAddress the recipient address
     * @throws MessagingException if processing or storing the message fails
     * @throws UserException      if resolving or creating the destination user fails
     */
    public void deliver(MovingMessage msg, MailAddress mailAddress) throws MessagingException, UserException {
        if (discardAttachmentsEnabled) {
            stripAttachments(msg.getMessage());
        }
        messageDeliveryHandler.handle(msg, mailAddress).deliver(msg);
    }

    private static void stripAttachments(MimeMessage message) throws MessagingException {
        String messageId = message.getMessageID();
        try {
            if (message.isMimeType("multipart/*")) {
                Object content = message.getContent();
                if (content instanceof Multipart) {
                    Multipart multipart = (Multipart) content;
                    if (stripAttachmentParts(multipart)) {
                        if (multipart.getCount() == 0) {
                            // RFC 2046 5.1 requires at least one body part, and an empty multipart can not be written
                            BodyPart emptyText = new MimeBodyPart();
                            emptyText.setText("");
                            multipart.addBodyPart(emptyText);
                        }
                        message.setContent(multipart);
                        message.saveChanges();
                    }
                }
            } else if (isAttachment(message)) {
                message.removeHeader("Content-Disposition");
                message.setText("");
                message.saveChanges();
            }
        } catch (IOException e) {
            throw new MessagingException("Failed to strip attachments from message", e);
        }
        if (!Objects.equals(messageId, message.getMessageID())) {
            // saveChanges() generated a new Message-ID: restore what the sender sent, also when there was none
            if (messageId != null) {
                message.setHeader("Message-ID", messageId);
            } else {
                message.removeHeader("Message-ID");
            }
        }
    }

    private static boolean stripAttachmentParts(Multipart multipart) throws MessagingException, IOException {
        boolean modified = false;
        for (int i = multipart.getCount() - 1; i >= 0; i--) {
            BodyPart part = multipart.getBodyPart(i);
            if (isAttachment(part)) {
                multipart.removeBodyPart(i);
                modified = true;
            } else if (part.isMimeType("multipart/*")) {
                Object partContent = part.getContent();
                if (partContent instanceof Multipart) {
                    Multipart nested = (Multipart) partContent;
                    if (stripAttachmentParts(nested)) {
                        modified = true;
                        if (nested.getCount() == 0) {
                            multipart.removeBodyPart(i);
                        } else {
                            part.setContent(nested);
                        }
                    }
                }
            }
        }
        return modified;
    }

    private static boolean isAttachment(Part part) throws MessagingException {
        return Part.ATTACHMENT.equalsIgnoreCase(part.getDisposition()) || part.getFileName() != null;
    }

    /**
     * Builds an email address where the 'detail' (as specified in RFC 5233) is
     * stripped from the local-part.
     *
     * @param mailAddress mailAddress to process
     * @return An email address where the detail is stripped
     */
    private String buildEmailIgnoringDetail(MailAddress mailAddress) {
        String localPart;
        String domainPart;
        int startOfDomainPart = mailAddress.getEmail().indexOf("@");
        if (startOfDomainPart > 0) {
            localPart = mailAddress.getEmail().substring(0, startOfDomainPart);
            domainPart = mailAddress.getEmail().substring(startOfDomainPart);
        } else {
            localPart = mailAddress.getEmail();
            domainPart = "";
        }
        if (localPart.contains("+")) {
            localPart = localPart.split("\\+", 2)[0];
        } else if (localPart.contains("--")) {
            localPart = localPart.split("--", 2)[1];
        }
        return localPart + domainPart;
    }


}
