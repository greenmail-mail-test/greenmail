package com.icegreen.greenmail.smtp;

import com.icegreen.greenmail.junit.GreenMailRule;
import com.icegreen.greenmail.smtp.auth.AuthenticationState;
import com.icegreen.greenmail.smtp.commands.SmtpCommandRegistry;
import com.icegreen.greenmail.test.SingleConnectionServerHarness;
import com.icegreen.greenmail.util.ServerSetup;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Shared test helpers for SMTP protocol and handler tests.
 */
final class SmtpTestSupport {
    private SmtpTestSupport() {
    }

    /**
     * Installs a {@code MessageDeliveryHandler} that records each delivered message's
     * {@link AuthenticationState} and delivers to the user identified by {@code deliveryLogin}.
     */
    static List<AuthenticationState> captureAuthStates(GreenMailRule greenMail, String deliveryLogin) {
        List<AuthenticationState> captured = Collections.synchronizedList(new ArrayList<>());
        greenMail.getUserManager().setMessageDeliveryHandler((msg, mailAddress) -> {
            captured.add(msg.getAuthenticationState());
            return greenMail.getUserManager().getUser(deliveryLogin);
        });
        return captured;
    }

    /**
     * Runs a single-connection {@link SmtpHandler} using {@code greenMail}'s default
     * {@link SmtpManager} and {@link ServerSetup}.
     */
    static void runHandler(GreenMailRule greenMail,
                           SingleConnectionServerHarness.ClientAction clientAction) throws Exception {
        runHandler(new SmtpCommandRegistry(), greenMail.getManagers().getSmtpManager(),
            greenMail.getSmtp().getServerSetup(), clientAction);
    }

    /**
     * Runs a single-connection {@link SmtpHandler} with custom command registry and manager.
     */
    static void runHandler(SmtpCommandRegistry registry,
                           SmtpManager manager,
                           ServerSetup setup,
                           SingleConnectionServerHarness.ClientAction clientAction) throws Exception {
        SingleConnectionServerHarness.run(
            accepted -> new SmtpHandler(registry, manager, accepted, setup),
            clientAction
        );
    }
}
