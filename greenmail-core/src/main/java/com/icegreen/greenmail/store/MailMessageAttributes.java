/*
 * Copyright (c) 2014 Wael Chatila / Icegreen Technologies. All Rights Reserved.
 * This software is released under the Apache license 2.0
 * This file has been modified by the copyright holder.
 * Original file can be found at http://james.apache.org
 */
package com.icegreen.greenmail.store;

import java.util.Date;

/**
 * Interface for objects holding IMAP4rev1 Message Attributes. Message
 * Attributes should be set when a message enters a mailbox. Implementations
 * are encouraged to implement and store MessageAttributes apart from the
 * underlying message. This allows the Mailbox to respond to questions about
 * very large messages without needing to access them directly.
 * <p>Note that the messages in a mailbox have the same order using either
 * Message Sequence Numbers or UIDs.
 * <p>
 * Reference: <a href="https://www.rfc-editor.org/rfc/rfc3501#section-2.3">RFC 3501 §2.3</a>,
 * <a href="https://www.rfc-editor.org/rfc/rfc3501#section-7.4.2">RFC 3501 §7.4.2</a>
 *
 * @author <a href="mailto:charles@benett1.demon.co.uk">Charles Benett</a>
 */
public interface MailMessageAttributes {

    /**
     * Provides the date and time at which the message was received. In the
     * case of delivery by SMTP, this SHOULD be the date and time of final
     * delivery as defined for SMTP. In the case of messages copied from
     * another mailbox, it should be the internalDate of the source message. In
     * the case of messages appended to the mailbox (for example drafts), the
     * internalDate is either specified in the APPEND command or is the
     * current date and time at the time of the APPEND.
     *
     * @return Date IMAP internal date
     */
    Date getReceivedDate();

    /**
     * Returns IMAP formatted String representation of Date.
     *
     * @return the formatted date
     */
    String getReceivedDateAsString();

    /**
     * Provides the size of the message in octets.
     *
     * @return int number of octets in message.
     */
    int getSize();

    /**
     * Provides the Envelope structure information for this message.
     * This is a parsed representation of the RFC 5322 envelope information.
     * This is not to be confused with the SMTP envelope!
     *
     * @return String satisfying envelope syntax in RFC 3501.
     */
    String getEnvelope();

    /**
     * Provides the Body Structure information for this message.
     * This is a parsed representation of the MIME structure of the message.
     *
     * @param includeExtensions true if the body structure extensions should be included
     * @return String satisfying body syntax in RFC 3501.
     */
    String getBodyStructure(boolean includeExtensions);
}


