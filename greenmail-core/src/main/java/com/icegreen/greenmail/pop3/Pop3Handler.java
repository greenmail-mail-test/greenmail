/*
 * Copyright (c) 2014 Wael Chatila / Icegreen Technologies. All Rights Reserved.
 * This software is released under the Apache license 2.0
 * This file has been used and modified.
 * Original file can be found on http://foedus.sourceforge.net
 */
package com.icegreen.greenmail.pop3;

import com.icegreen.greenmail.pop3.commands.Pop3Command;
import com.icegreen.greenmail.pop3.commands.Pop3CommandRegistry;
import com.icegreen.greenmail.server.AbstractSocketProtocolHandler;
import com.icegreen.greenmail.server.BuildInfo;
import com.icegreen.greenmail.user.UserManager;
import com.icegreen.greenmail.util.ServerSetup;

import javax.net.ssl.SSLException;
import java.io.IOException;
import java.net.Socket;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.util.Locale;


public class Pop3Handler extends AbstractSocketProtocolHandler {
    /**
     * Maximum command line length accepted by POP3 (RFC 2449 §4 requires at least 255 octets;
     * 12288 matches SMTP AUTH / POP3 SASL continuation limits for large initial responses).
     */
    public static final int MAX_COMMAND_LINE_LENGTH = 12288;

    private final Pop3CommandRegistry registry;
    private Pop3Connection conn;
    private final UserManager manager;
    private Pop3State state;

    public Pop3Handler(Pop3CommandRegistry registry,
                       UserManager manager, Socket socket, ServerSetup setup) {
        super(socket, setup);
        this.registry = registry;
        this.manager = manager;
    }

    @Override
    public void run() {
        try {
            conn = new Pop3Connection(this, socket);
            state = new Pop3State(manager);

            sendGreetings();

            while (!isQuitting()) {
                handleCommand();
            }
        } catch (Pop3Connection.LineDrainLimitExceededException e) {
            if (state != null) {
                state.releaseLock();
            }
            if (conn != null) {
                conn.printlnErr("Command line too long");
                conn.quit();
            }
        } catch (SocketTimeoutException ste) {
            if (state != null) {
                state.releaseLock();
            }
            if (conn != null) {
                conn.printlnErr("Connection timed out, closing connection " +
                    "(socket timeout, SO_TIMEOUT: " + getSoTimeout() + "ms)");
                conn.quit();
            }
        } catch (SSLException e) {
            if (!isQuitting()) {
                log.debug("TLS handshake or transport failed for POP3 connection", e);
            }
        } catch (SocketException e) {
            if (!isQuitting()) {
                log.debug("Client disconnected abruptly from POP3 connection", e);
            }
        } catch (IOException e) {
            if (!isQuitting()) {
                log.debug("I/O error on POP3 connection", e);
            }
        } catch (Exception e) {
            if (!isQuitting()) {
                log.error("Can not handle POP3 connection", e);
            }
        } finally {
            if (state != null) {
                state.releaseLock();
            }
            close();
        }
    }

    void sendGreetings() {
        conn.printlnOk("POP3 GreenMail Server v" + BuildInfo.INSTANCE.getProjectVersion() + " ready");
    }

    void handleCommand() throws IOException {
        String currentLine = conn.readLine(MAX_COMMAND_LINE_LENGTH);

        if (currentLine == null) {
            state.releaseLock();
            close();
            return;
        }

        if (currentLine.length() > MAX_COMMAND_LINE_LENGTH) {
            clearPendingUser();
            conn.printlnErr("Command line too long");
            return;
        }

        int spaceIndex = currentLine.indexOf(' ');
        String commandName = (spaceIndex >= 0 ? currentLine.substring(0, spaceIndex) : currentLine)
            .toUpperCase(Locale.ROOT);
        // RFC 1939 §7: PASS may only be given immediately after a successful USER command.
        if (!"PASS".equals(commandName)) {
            clearPendingUser();
        }
        if (commandName.trim().isEmpty()) {
            conn.printlnErr("Invalid command");
            return;
        }

        Pop3Command command = registry.getCommand(commandName);

        if (command == null) {
            String sanitizedName = Pop3Connection.formatResponseLine(commandName);
            if (!sanitizedName.equals(commandName) && registry.getCommand(sanitizedName) != null) {
                conn.printlnErr("Invalid command syntax");
            } else {
                conn.printlnErr("Command '" + commandName + "' not recognized");
            }
            return;
        }

        if (!command.isValidForState(state)) {
            conn.printlnErr("Command '" + commandName + "' not valid for this state");
            return;
        }

        command.execute(conn, state, currentLine);
    }

    private void clearPendingUser() {
        if (!state.isAuthenticated()) {
            state.setUser(null);
        }
    }
}
