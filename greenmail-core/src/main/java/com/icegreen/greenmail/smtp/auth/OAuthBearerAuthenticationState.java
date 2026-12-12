package com.icegreen.greenmail.smtp.auth;

import com.icegreen.greenmail.smtp.commands.AuthCommand;
import com.icegreen.greenmail.util.SaslOAuthBearerMessage;

/**
 * Authentication state for SMTP {@code AUTH OAUTHBEARER} (RFC 7628).
 */
public class OAuthBearerAuthenticationState implements AuthenticationState, UsernameAuthentication {
    private final SaslOAuthBearerMessage oauthBearerMessage;

    /**
     * @param oauthBearerMessage parsed OAUTHBEARER message
     */
    public OAuthBearerAuthenticationState(SaslOAuthBearerMessage oauthBearerMessage) {
        this.oauthBearerMessage = oauthBearerMessage;
    }

    @Override
    public String getType() {
        return AuthCommand.AuthMechanism.OAUTHBEARER.name();
    }

    @Override
    public String getUsername() {
        return oauthBearerMessage.getUsername();
    }

    public String getAccessToken() {
        return oauthBearerMessage.getAccessToken();
    }

    public String getHost() {
        return oauthBearerMessage.getHost();
    }

    public Integer getPort() {
        return oauthBearerMessage.getPort();
    }
}
