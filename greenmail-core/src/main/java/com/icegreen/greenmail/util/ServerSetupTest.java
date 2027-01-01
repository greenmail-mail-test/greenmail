/*
 * Copyright (c) 2014 Wael Chatila / Icegreen Technologies. All Rights Reserved.
 * This software is released under the Apache license 2.0
 * This file has been modified by the copyright holder.
 * Original file can be found at http://james.apache.org
 */
package com.icegreen.greenmail.util;

/**
 * Defines a series of non-default ports for test purposes.
 * The ports for the various protocols are the default ones plus an offset which is 3000.
 * I.e.
 * <table>
 * <caption>Default test protocol ports (offset by 3000)</caption>
 * <tr><td>smtp</td><td>3025</td></tr>
 * <tr><td>smtps</td><td>3465</td></tr>
 * <tr><td>pop3</td><td>3110</td></tr>
 * <tr><td>pop3s</td><td>3995</td></tr>
 * <tr><td>imap</td><td>3143</td></tr>
 * <tr><td>imaps</td><td>3993</td></tr>
 * </table>
 * Use {@link ServerSetup} for default ports.
 *
 * @author Wael Chatila
 * @since Jan 28, 2006
 * @see ServerSetup
 */
public class ServerSetupTest {
    public static final int portOffset = 3000;

    public static final ServerSetup SMTP = ServerSetup.SMTP.port(ServerSetup.PORT_SMTP + portOffset);
    public static final ServerSetup SMTPS = ServerSetup.SMTPS.port(ServerSetup.PORT_SMTPS + portOffset);
    public static final ServerSetup POP3 = ServerSetup.POP3.port(ServerSetup.PORT_POP3 + portOffset);
    public static final ServerSetup POP3S = ServerSetup.POP3S.port(ServerSetup.PORT_POP3S + portOffset);
    public static final ServerSetup IMAP = ServerSetup.IMAP.port(ServerSetup.PORT_IMAP + portOffset);
    public static final ServerSetup IMAPS = ServerSetup.IMAPS.port(ServerSetup.PORT_IMAPS + portOffset);

    public static final ServerSetup[] SMTP_POP3 = {SMTP, POP3};
    public static final ServerSetup[] SMTP_IMAP = {SMTP, IMAP};
    public static final ServerSetup[] SMTP_POP3_IMAP = {SMTP, POP3, IMAP};

    public static final ServerSetup[] SMTPS_POP3S = {SMTPS, POP3S};
    public static final ServerSetup[] SMTPS_POP3S_IMAPS = {SMTPS, POP3S, IMAPS};
    public static final ServerSetup[] SMTPS_IMAPS = {SMTPS, IMAPS};

    public static final ServerSetup[] ALL = {SMTP, SMTPS, POP3, POP3S, IMAP, IMAPS};
}
