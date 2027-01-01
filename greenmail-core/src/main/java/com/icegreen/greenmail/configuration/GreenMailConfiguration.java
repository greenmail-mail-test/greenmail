package com.icegreen.greenmail.configuration;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * Properties that can be defined to configure a GreenMail instance or GreenMailRule.
 */
public class GreenMailConfiguration {
    private final List<UserBean> usersToCreate = new ArrayList<>();
    private boolean disableAuthenticationCheck = false;
    private boolean sieveIgnoreDetail = false;
    private boolean discardAttachments = false;
    private String preloadDir;

    /**
     * Creates a default GreenMail configuration.
     */
    public GreenMailConfiguration() {
    }


    /**
     * The given {@link com.icegreen.greenmail.user.GreenMailUser} will be created when servers will start.
     *
     * @param login User id and email address
     * @param password Password of user that belongs to login name
     * @return Modified configuration
     */
    public GreenMailConfiguration withUser(final String login, final String password) {
        return withUser(login, login, password);
    }

    /**
     * The given {@link com.icegreen.greenmail.user.GreenMailUser} will be created when servers will start.
     *
     * @param email Email address
     * @param login Login name of user
     * @param password Password of user that belongs to login name
     * @return Modified configuration
     */
    public GreenMailConfiguration withUser(final String email, final String login, final String password) {
        this.usersToCreate.add(new UserBean(email, login, password));
        return this;
    }

    /**
     * Creates a new {@link GreenMailConfiguration} instance.
     *
     * @return new GreenMail configuration
     */
    public static GreenMailConfiguration aConfig() {
        return new GreenMailConfiguration();
    }

    /**
     * Gets the users configured to be created on server startup.
     *
     * @return users that should be created on server startup
     */
    public List<UserBean> getUsersToCreate() {
        return usersToCreate;
    }

    /**
     * Disables authentication.
     * <p>
     * Useful if you want to avoid setting up users up front.
     *
     * @return Modified configuration.
     */
    public GreenMailConfiguration withDisabledAuthentication() {
        disableAuthenticationCheck = true;
        return this;
    }

    /**
     * Checks whether authentication is disabled.
     *
     * @return {@code true} if authentication is disabled
     * @see GreenMailConfiguration#withDisabledAuthentication()
     */
    public boolean isAuthenticationDisabled() {
        return disableAuthenticationCheck;
    }

    /**
     * Enables Sieve detail handling, also known as RFC 5233 sub-address extension.
     *
     * @return Modified configuration.
     */
    public GreenMailConfiguration withSieveIgnoreDetail() {
        sieveIgnoreDetail = true;
        return this;
    }

    /**
     * Checks whether Sieve detail handling (RFC 5233) is enabled.
     *
     * @return {@code true} if Sieve detail handling is enabled
     * @see GreenMailConfiguration#withSieveIgnoreDetail()
     */
    public boolean isSieveIgnoreDetailEnabled() {
        return sieveIgnoreDetail;
    }

    /**
     * Configures directory path for preloading emails from filesystem.
     * @param preloadDir directory containing emails
     * @see com.icegreen.greenmail.base.GreenMailOperations#loadEmails(Path)
     * @return Modified configuration.
     */
    public GreenMailConfiguration withPreloadDir(String preloadDir) {
        this.preloadDir = preloadDir;
           return this;
    }

    /**
     * Gets preload directory value or null if not set.
     * @return the directory
     */
    public String getPreloadDir() {
        return preloadDir;
    }

    /**
     * Checks if preload directory value exists.
     * @return true if available
     */
    public boolean hasPreloadDir() {
        return null != preloadDir;
    }

    /**
     * Disables storing of email attachments.
     * <p>
     * Useful for performance tests where large attachments would otherwise exhaust memory.
     * GreenMail still accepts the email, validates addresses, and preserves non-attachment parts,
     * discarding MIME parts (and single-part attachment messages) identified by
     * {@code Content-Disposition: attachment} or a filename before storing the message.
     * Empty nested multiparts are pruned; if a message consists solely of attachments, an empty
     * {@code text/plain} body (or body part for multipart messages) is retained so the stored
     * message remains valid.
     *
     * @return Modified configuration.
     */
    public GreenMailConfiguration withDiscardAttachments() {
        discardAttachments = true;
        return this;
    }

    /**
     * Checks whether attachment discarding is enabled.
     *
     * @return {@code true} if attachment discarding is enabled
     * @see GreenMailConfiguration#withDiscardAttachments()
     */
    public boolean isDiscardAttachmentsEnabled() {
        return discardAttachments;
    }
}
