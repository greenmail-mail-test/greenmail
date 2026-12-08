/*
 * Copyright (c) 2014 Wael Chatila / Icegreen Technologies. All Rights Reserved.
 * This software is released under the Apache license 2.0
 * This file has been used and modified.
 * Original file can be found on http://foedus.sourceforge.net
 */
package com.icegreen.greenmail.smtp;

import com.icegreen.greenmail.server.AbstractSocketProtocolHandler;
import com.icegreen.greenmail.server.BuildInfo;
import com.icegreen.greenmail.smtp.commands.SmtpCommand;
import com.icegreen.greenmail.smtp.commands.SmtpCommandRegistry;
import com.icegreen.greenmail.util.ServerSetup;

import javax.net.ssl.SSLException;
import java.io.IOException;
import java.net.Socket;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.util.Locale;

public class SmtpHandler extends AbstractSocketProtocolHandler {

    // RFC 4954 §4: servers supporting AUTH must accept command lines of at least 12288 octets
    public static final int LINE_LENGHT_LIMIT = 12288;

    // protocol and configuration global stuff
    protected SmtpCommandRegistry registry;
    protected SmtpManager manager;

    // session stuff
    protected SmtpConnection conn;
    protected SmtpState state;

    // command parsing stuff
    protected String currentLine;

    public SmtpHandler(SmtpCommandRegistry registry,
                       SmtpManager manager, Socket socket, ServerSetup setup) {
        super(socket, setup);
        this.registry = registry;
        this.manager = manager;
    }

    @Override
    public void run() {
        try {
            state = new SmtpState();
            conn = new SmtpConnection(this, socket);

            sendGreetings();

            while (!isQuitting()) {
                handleCommand();
            }
        } catch (SocketTimeoutException ste) {
            if (conn != null) {
                conn.send("421 Service shutting down and closing transmission channel " +
                    "(socket timeout, SO_TIMEOUT: " + getSoTimeout() + "ms)");
                conn.quit();
            }
        } catch (SSLException e) {
            if (!isQuitting()) {
                log.debug("TLS handshake or transport failed for SMTP connection", e);
            }
        } catch (SocketException e) {
            if (!isQuitting()) {
                log.debug("Client disconnected abruptly from SMTP connection", e);
            }
        } catch (Exception e) {
            // Closing socket on blocked read
            if (!isQuitting()) {
                throw new IllegalStateException("Unexpected error handling connection", e);
            }
        } finally {
            if (null != state) {
                state.resetSession();
            }
            close();
        }
    }

    protected void sendGreetings() {
        conn.send("220 " + conn.getServerGreetingsName() +
            " GreenMail SMTP Service v" + BuildInfo.INSTANCE.getProjectVersion() + " ready");
    }

    protected void handleCommand()
        throws IOException {
        currentLine = conn.readLine();

        if (currentLine == null) {
            close();
            return;
        }

        // eliminate invalid line lengths before parsing
        if (!commandLegalSize()) {
            return;
        }

        // Extract command name: everything up to the first space, or the entire line if no space
        int spaceIndex = currentLine.indexOf(' ');
        String commandName;
        if (spaceIndex > 0) {
            commandName = currentLine.substring(0, spaceIndex);
        } else {
            commandName = currentLine;
        }
        SmtpCommand command = registry.getCommand(commandName.toUpperCase(Locale.ROOT));

        if (command == null) {
            conn.send("500 Command not recognized");
            return;
        }

        String stateError = command.checkState(state);
        if (stateError != null) {
            conn.send(stateError);
            return;
        }

        try {
            command.execute(conn, state, manager, currentLine);
        } catch (RuntimeException e) {
            if (isQuitting()) {
                return;
            }
            log.error("Unexpected error executing SMTP command {}", commandName.toUpperCase(Locale.ROOT), e);
            conn.send("451 Requested action aborted: local error in processing");
        }
    }

    protected boolean commandLegalSize() {
        if (currentLine.isEmpty()) {
            conn.send("500 Invalid command");
            return false;
        }

        if (currentLine.length() > LINE_LENGHT_LIMIT) {
            conn.send("500 Command too long.  " + LINE_LENGHT_LIMIT + " character maximum.");
            return false;
        }

        return true;
    }
}
