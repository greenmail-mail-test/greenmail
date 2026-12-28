/*
 * Copyright (c) 2014 Wael Chatila / Icegreen Technologies. All Rights Reserved.
 * This software is released under the Apache license 2.0
 * This file has been modified by the copyright holder.
 * Original file can be found at http://james.apache.org
 */
package com.icegreen.greenmail.imap.commands;

import com.icegreen.greenmail.imap.ImapRequestLineReader;
import com.icegreen.greenmail.imap.ImapResponse;
import com.icegreen.greenmail.imap.ImapSession;
import com.icegreen.greenmail.imap.ProtocolException;
import com.icegreen.greenmail.user.GreenMailUser;
import com.icegreen.greenmail.user.UserManager;

/**
 * Handles processing for the LOGIN imap command.
 * <a href="https://datatracker.ietf.org/doc/html/rfc3501#section-6.2.3">RFC 3501 / Section 6.2.3</a>
 *
 * @author Darrell DeBoer <darrell@apache.org>
 */
class LoginCommand extends NonAuthenticatedStateCommand {
    public static final String NAME = "LOGIN";
    public static final String ARGS = "<userid> <password>";

    LoginCommand() {
        super(NAME, ARGS);
    }

    /**
     * @see CommandTemplate#doProcess
     */
    @Override
    protected void doProcess(ImapRequestLineReader request,
                             ImapResponse response,
                             ImapSession session)
            throws ProtocolException {
        String userid = parser.astring(request);
        String password = parser.astring(request);
        parser.endLine(request);

        UserManager userManager = session.getUserManager();
        if (userManager == null) {
            response.commandFailed(this, "Authentication service unavailable");
            return;
        }

        if (userid.trim().isEmpty() || containsControlBreakOrNul(userid)) {
            response.commandFailed(this, invalidCredentialsMessage(userid));
            return;
        }

        if (userManager.test(userid, password)) {
            GreenMailUser user = userManager.getUser(userid);
            if (user == null && !userManager.isAuthRequired()) {
                user = userManager.getUserByEmail(userid);
            }
            if (user == null) {
                response.commandFailed(this, invalidCredentialsMessage(userid));
                return;
            }
            session.setAuthenticated(user);
            response.commandComplete(this);
        } else {
            response.commandFailed(this, invalidCredentialsMessage(userid));
        }
    }

    private static boolean containsControlBreakOrNul(String value) {
        return value.indexOf('\r') >= 0 || value.indexOf('\n') >= 0 || value.indexOf('\0') >= 0;
    }

    private static String invalidCredentialsMessage(String userid) {
        if (userid.trim().isEmpty()) {
            return "Invalid login/password";
        }
        return "Invalid login/password for user id " + userid;
    }
}

/*
6.2.3.  LOGIN Command

   Arguments:  user name
               password

   Responses:  no specific responses for this command

   Result:     OK - login completed, now in authenticated state
               NO - login failure: user name or password rejected
               BAD - command unknown or arguments invalid

      The LOGIN command identifies the client to the server and carries
      the plaintext password authenticating this user.

   Example:    C: a001 LOGIN SMITH SESAME
               S: a001 OK LOGIN completed
*/
