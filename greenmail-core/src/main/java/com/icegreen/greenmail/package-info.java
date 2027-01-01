/*
 * Copyright (c) 2014 Wael Chatila / Icegreen Technologies. All Rights Reserved.
 * This software is released under the Apache license 2.0
 */

/**
 * GreenMail is an intuitive and easy-to-use test suite of email servers for testing purposes,
 * supporting SMTP, POP3, and IMAP with SSL/TLS socket support.
 *
 * <p>GreenMail offers a test framework for both sending and retrieving emails from Java:
 *
 * <p><b>Sending</b>
 * <ul>
 *   <li>System testing an application: GreenMail responds like a regular SMTP server without
 *       delivering external email, enabling real test cases where messages can be extracted,
 *       verified, and modified. Support for SMTPS (SSL) and STARTTLS is enabled.</li>
 *   <li>Unit testing code that sends email with a succinct, non-polling wait mechanism to wait
 *       for messages to arrive, retrieve, verify, and modify them.</li>
 *   <li>Messages can be retrieved directly via Java methods or through the provided POP3/IMAP
 *       retriever helper classes.</li>
 * </ul>
 *
 * <p><b>Retrieving</b>
 * <ul>
 *   <li>System or unit testing applications using POP3 or IMAP against a compliant virtual
 *       mail server, including POP3S/IMAPS (SSL) and STLS/STARTTLS support.</li>
 *   <li>Ships with helper classes for retrieving and asserting on messages.</li>
 * </ul>
 *
 * <p><b>Sending and Retrieving</b>
 * <ul>
 *   <li>Configurable to run any combination of ports, protocols, and bind addresses (e.g.
 *       SMTP-only or SMTP, POP3, POP3S, and IMAPS together).</li>
 *   <li>Ships with non-privileged test port presets ({@link com.icegreen.greenmail.util.ServerSetupTest})
 *       and dynamic port allocation so tests do not require root privileges or collide with
 *       existing mail services.</li>
 * </ul>
 */
package com.icegreen.greenmail;
