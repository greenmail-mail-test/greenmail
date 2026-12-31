package com.icegreen.greenmail.configuration;

import java.nio.file.Path;
import java.util.Properties;
import java.util.function.BinaryOperator;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Creates GreenMailConfiguration from properties.
 * <p>
 * Example usage:
 * GreenMailConfiguration config = new PropertyBasedGreenMailConfigurationBuilder().build(System.getProperties());
 * <ul>
 * <li>greenmail.users :  List of comma separated users of format login:pwd[@domain][,login:pwd[@domain]]
 * <p>Example: user1:pwd1@localhost,user2:pwd2@0.0.0.0</p>
 * <p>Note: domain part must be DNS resolvable!</p>
 * </li>
 * <li>
 *  greenmail.users.login : Overrides the login for authentication
 *  <p>By default use the local-part of an email. Can be changed to full email.</p>
 * </li>
 * <li>greenmail.preload.dir : Preloads emails from filesystem
 *     (see {@link com.icegreen.greenmail.base.GreenMailOperations#loadEmails(Path)} for expected structure)</li>
 * <li>greenmail.attachments.discard : Discards attachments on delivery instead of storing them (default: false)</li>
 * </ul>
 */
public class PropertiesBasedGreenMailConfigurationBuilder {
    /**
     * Property for list of users.
     */
    public static final String GREENMAIL_USERS = "greenmail.users";
    /**
     * Overrides the login for authentication for configured users (@see {@link #GREENMAIL_USERS}).
     * <p>
     * By default, use the local-part of an email and can be changed to full email (@see UsersLoginConfigurationType.EMAIL).
     */
    public static final String GREENMAIL_USERS_LOGIN = "greenmail.users.login";
    /**
     * Disables authentication check.
     *
     * @see GreenMailConfiguration#withDisabledAuthentication()
     */
    public static final String GREENMAIL_AUTH_DISABLED = "greenmail.auth.disabled";

    public static final String GREENMAIL_SIEVE_IGNORE_DETAIL = "greenmail.sieve.ignore.detail";
    public static final String GREENMAIL_PRELOAD_DIR = "greenmail.preload.dir";
    /**
     * Discard attachments on delivery instead of storing them.
     *
     * @see GreenMailConfiguration#withDiscardAttachments()
     */
    public static final String GREENMAIL_ATTACHMENTS_DISCARD = "greenmail.attachments.discard";

    /**
     * Configures how user login should be extracted from user of pattern local-part:password@domain .
     */
    private enum UsersLoginConfigurationType {
        /**
         * Use local part of email (default)
         */
        LOCAL_PART,
        /**
         * Use email for login
         */
        EMAIL
    }

    /**
     * Builds a configuration object based on given properties.
     *
     * @param properties the properties.
     * @return a configuration and never null.
     */
    public GreenMailConfiguration build(Properties properties) {
        GreenMailConfiguration configuration = new GreenMailConfiguration();
        String usersParam = properties.getProperty(GREENMAIL_USERS);
        BinaryOperator<String> loginBuilder = configureLoginBuilder(properties);
        if (null != usersParam) {
            String[] usersArray = usersParam.split(",");
            for (String user : usersArray) {
                extractAndAddUser(configuration, loginBuilder, user);
            }
        }
        String disabledAuthentication = properties.getProperty(GREENMAIL_AUTH_DISABLED);
        if (null != disabledAuthentication) {
            configuration.withDisabledAuthentication();
        }

        String sieveIgnoreDetail = properties.getProperty(GREENMAIL_SIEVE_IGNORE_DETAIL, "false");
        if (Boolean.TRUE.toString().equalsIgnoreCase(sieveIgnoreDetail)) {
            configuration.withSieveIgnoreDetail();
        }

        String preloadDir = properties.getProperty(GREENMAIL_PRELOAD_DIR);
        if (null != preloadDir) {
            configuration.withPreloadDir(preloadDir);
        }

        String discardAttachments = properties.getProperty(GREENMAIL_ATTACHMENTS_DISCARD, "false");
        if (Boolean.TRUE.toString().equalsIgnoreCase(discardAttachments)) {
            configuration.withDiscardAttachments();
        }

        return configuration;
    }

    private BinaryOperator<String> configureLoginBuilder(Properties properties) {
        String loginType = properties.getProperty(GREENMAIL_USERS_LOGIN);
        if (UsersLoginConfigurationType.EMAIL.name().equalsIgnoreCase(loginType)) {
            return this::buildEmailLogin;
        } else if (UsersLoginConfigurationType.LOCAL_PART.name().equalsIgnoreCase(loginType)) {
            return this::buildLocalPartLogin;
        }
        return this::buildLocalPartLogin;
    }

    protected String buildEmailLogin(String localPart, String domain) {
        return localPart + '@' + domain;
    }

    protected String buildLocalPartLogin(String localPart, String domain) {
        return localPart;
    }

    private static final Pattern USER_PATTERN = Pattern.compile("^([^:]+):(?:(.+)@([^@]+)|(.+))$");

    protected void extractAndAddUser(GreenMailConfiguration configuration, BinaryOperator<String> buildLogin, String user) {
        // login:pwd@domain or login:pwd
        Matcher matcher = USER_PATTERN.matcher(user);
        if (!matcher.matches()) {
            throw new IllegalArgumentException("Expected format login:pwd[@domain] but got " + user);
        }

        String login = matcher.group(1);
        String pwd;
        String domain;

        if (matcher.group(3) != null) {
            // Format with domain: login:pwd@domain
            pwd = matcher.group(2);
            domain = matcher.group(3);
            configuration.withUser(login + '@' + domain, buildLogin.apply(login, domain), pwd);
        } else {
            // Format without domain: login:pwd
            pwd = matcher.group(4);
            configuration.withUser(login, pwd);
        }
    }
}
