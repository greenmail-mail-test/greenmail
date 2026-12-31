/*
 * Copyright (c) 2014 Wael Chatila / Icegreen Technologies. All Rights Reserved.
 * This software is released under the Apache license 2.0
 * This file has been modified by the copyright holder.
 * Original file can be found at http://james.apache.org
 */
package com.icegreen.greenmail.store;

import com.icegreen.greenmail.mail.MailAddress;
import jakarta.mail.BodyPart;
import jakarta.mail.MessagingException;
import jakarta.mail.internet.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UnsupportedEncodingException;
import java.nio.charset.StandardCharsets;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;

/**
 * Attributes of a Message in IMAP4rev1 style. Message
 * Attributes should be set when a message enters a mailbox.
 * <p> Note that the message in a mailbox have the same order using either
 * Message Sequence Numbers or UIDs.
 * <p> reinitialize() must be called on deserialization to reset Logger
 * <p>
 * Reference: <a href="https://www.rfc-editor.org/rfc/rfc3501#section-2.3">RFC 3501 - section 2.3</a>
 *
 * @author <a href="mailto:sascha@kulawik.de">Sascha Kulawik</a>
 * @author <a href="mailto:charles@benett1.demon.co.uk">Charles Benett</a>
 */
public class SimpleMessageAttributes
        implements MailMessageAttributes {
    // Logging.
    protected final Logger log = LoggerFactory.getLogger(getClass());
    private static final String SP = " ";
    private static final String NIL = "NIL";
    private static final String Q = "\"";
    private static final String LB = "(";
    private static final String RB = ")";
    private static final String MULTIPART = "MULTIPART";
    private static final String MESSAGE = "MESSAGE";
    private static final DateTimeFormatter INTERNAL_DATE_FORMATTER =
            DateTimeFormatter.ofPattern("dd-MMM-yyyy HH:mm:ss Z", Locale.US);

    private int uid;
    private int messageSequenceNumber;
    private Date receivedDate;
    private String bodyStructure;
    private String envelope;
    private int size;
    private int lineCount;
    public MailMessageAttributes[] parts;
    private List<String> headers;

    //rfc822 or MIME header fields
    //arrays only if multiple values allowed under rfc822
    private String subject;
    private String[] from;
    private String[] sender;
    private String[] replyTo;
    private String[] to;
    private String[] cc;
    private String[] bcc;
    private String[] inReplyTo;
    private String[] date;
    private String[] messageID;
    private String contentType;
    private String primaryType;   // parsed from contentType
    private String secondaryType; // parsed from contentType
    private Set<String> parameters;      // parsed from contentType
    private String contentID;
    private String contentDesc;
    private String contentEncoding;
    private String receivedDateString;
    private String sentDateEnvelopeString;
    private Header contentDisposition;

    SimpleMessageAttributes(MimeMessage msg, Date receivedDate) throws MessagingException {
        Date sentDate = getSentDate(msg, receivedDate);

        if (null != receivedDate) {
            this.receivedDate = receivedDate;
            receivedDateString = formatInternalDate(receivedDate);
        }
        if(null != sentDate) {
            sentDateEnvelopeString = new MailDateFormat().format(sentDate);
        }

        if (msg != null) {
            parseMimePart(msg);
        }
    }

    /**
     * Compute "sent" date
     *
     * @param msg        Message to take sent date from. May be null to use default
     * @param defaultVal Default if sent date is not present
     * @return Sent date or now if no date could be found
     */
    private static Date getSentDate(MimeMessage msg, Date defaultVal) {
        if (msg == null) {
            return defaultVal;
        }
        try {
            Date sentDate = msg.getSentDate();
            if (sentDate == null) {
                return defaultVal;
            } else {
                return sentDate;
            }
        } catch (MessagingException me) {
            return new Date();
        }
    }

    void setUID(int thisUID) {
        uid = thisUID;
    }

    /**
     * Parses key data items from a MimeMessage for separate storage.
     * TODO this is a mess, and should be completely revamped.
     */
    void parseMimePart(MimePart part) {
        // RFC822.SIZE must be the full RFC 5322 octet count (headers + blank line + body),
        // so GreenMailUtil.getBody(part).length() can not be used for size computation.
        try {
            ByteArrayOutputStream sizeOut = new ByteArrayOutputStream();
            part.writeTo(sizeOut);
            size = sizeOut.size();

            // Compute linecount
            byte[] partBytes = sizeOut.toByteArray();
            int lines = 0;
            for (byte b : partBytes) {
                if (b == '\n') lines++;
            }
            lineCount = lines;
        } catch (IOException | MessagingException e) {
            log.warn("Could not compute RFC822.SIZE//lineCount for part, falling back to 0", e);
            size = 0;
            lineCount = 0;
        }

        // Section 1 - Message Headers
        if (part instanceof MimeMessage) {
            try {
                String[] subjects = part.getHeader("Subject");
                if ((subjects != null) && (subjects.length > 0)) {
                    subject = subjects[0];
                }
            } catch (MessagingException me) {
//                if (DEBUG) getLogger().debug("Messaging Exception for getSubject: " + me);
            }
        }
        try {
            from = part.getHeader("From");
        } catch (MessagingException me) {
//            if (DEBUG) getLogger().debug("Messaging Exception for getHeader(From): " + me);
        }
        try {
            sender = part.getHeader("Sender");
        } catch (MessagingException me) {
//            if (DEBUG) getLogger().debug("Messaging Exception for getHeader(Sender): " + me);
        }
        try {
            replyTo = part.getHeader("Reply-To");
        } catch (MessagingException me) {
//            if (DEBUG) getLogger().debug("Messaging Exception for getHeader(Reply To): " + me);
        }
        try {
            to = part.getHeader("To");
        } catch (MessagingException me) {
//            if (DEBUG) getLogger().debug("Messaging Exception for getHeader(To): " + me);
        }
        try {
            cc = part.getHeader("Cc");
        } catch (MessagingException me) {
//            if (DEBUG) getLogger().debug("Messaging Exception for getHeader(To): " + me);
        }
        try {
            bcc = part.getHeader("Bcc");
        } catch (MessagingException me) {
//            if (DEBUG) getLogger().debug("Messaging Exception for getHeader(To): " + me);
        }
        try {
            inReplyTo = part.getHeader("In-Reply-To");
        } catch (MessagingException me) {
//            if (DEBUG) getLogger().debug("Messaging Exception for getHeader(In-Reply-To): " + me);
        }
        try {
            date = part.getHeader("Date");
        } catch (MessagingException me) {
//            if (DEBUG) getLogger().debug("Messaging Exception for getHeader(Date): " + me);
        }
        try {
            messageID = part.getHeader("Message-ID");
        } catch (MessagingException me) {
//            if (DEBUG) getLogger().debug("Messaging Exception for getHeader(messageID): " + me);
        }
        String contentTypeLine = null;
        try {
            contentTypeLine = part.getContentType();
        } catch (MessagingException me) {
//            if (DEBUG) getLogger().debug("Messaging Exception for getContentType(): " + me);
        }
        if (contentTypeLine != null) {
            decodeContentType(contentTypeLine);
        }
        try {
            contentID = part.getContentID();
        } catch (MessagingException me) {
//            if (DEBUG) getLogger().debug("Messaging Exception for getContentUD(): " + me);
        }
        try {
            contentDesc = part.getDescription();
        } catch (MessagingException me) {
//            if (DEBUG) getLogger().debug("Messaging Exception for getDescription(): " + me);
        }
        try {
            contentEncoding = part.getEncoding();
            // default value.
            if (contentEncoding == null) {
                contentEncoding = "7BIT";
            }
        } catch (MessagingException me) {
//            if (DEBUG) getLogger().debug("Messaging Exception for getEncoding(): " + me);
        }

        try {
//            contentDisposition = part.getDisposition();
            contentDisposition = Header.create(part.getHeader("Content-Disposition"));
        } catch (MessagingException me) {
            if (log.isDebugEnabled()) {
                log.debug("Can not create content disposition for part {}", part, me);
            }
        }

        // Recurse through any embedded parts
        if (primaryType.equalsIgnoreCase(MULTIPART)) {
            MimeMultipart container;
            try {
                container = (MimeMultipart) part.getContent();
                int count = container.getCount();
                parts = new SimpleMessageAttributes[count];
                for (int i = 0; i < count; i++) {
                    BodyPart nextPart = container.getBodyPart(i);

                    if (nextPart instanceof MimePart) {
                        SimpleMessageAttributes partAttrs = new SimpleMessageAttributes(null, receivedDate);
                        partAttrs.parseMimePart((MimePart) nextPart);
                        parts[i] = partAttrs;

                    }
                }
            } catch (Exception e) {
                if (log.isDebugEnabled()) {
                    log.debug("Can not recurse through multipart content", e);
                }
            }
        } else if (primaryType.equalsIgnoreCase("message")) {
            if (secondaryType.equalsIgnoreCase("RFC822")) {
                parts = new SimpleMessageAttributes[1];
                try {
                    MimeMessage wrappedMessage = (MimeMessage) part.getContent();
                    if(log.isDebugEnabled()) {
                        log.debug("message type : {}", wrappedMessage.getContentType());
                    }
                    parts[0] = new SimpleMessageAttributes(wrappedMessage, null);
                } catch (Exception e) {
                    throw new IllegalStateException("Can not extract part for "+primaryType+"/"+secondaryType, e);
                }
            } else {
                log.warn("Unknown/unhandled subtype {} of message encountered.", secondaryType);
            }
        }
    }

    /**
     * Builds IMAP envelope String from pre-parsed data.
     */
    private String parseEnvelope() {
        List<String> response = new ArrayList<>();
        //1. Date ---------------
        // env-date is a nstring (RFC 3501), so emit NIL when absent. A part built with no
        // received-date fallback and no Date header (an embedded message/rfc822 whose inner
        // message omits Date) leaves sentDateEnvelopeString null; passing null to escapeHeader
        // would throw and fail the whole FETCH ENVELOPE/BODYSTRUCTURE.
        if (sentDateEnvelopeString != null) {
            response.add(LB + Q + escapeHeader(sentDateEnvelopeString) + Q + SP);
        } else {
            response.add(LB + NIL + SP);
        }
        //2. Subject ---------------
        if (subject != null && (!subject.isEmpty())) {
            response.add(Q + escapeHeader(subject) + Q + SP);
        } else {
            response.add(NIL + SP);
        }
        //3. From ---------------
        addAddressToEnvelopeIfAvailable(from, response);
        response.add(SP);
        //4. Sender ---------------
        addAddressToEnvelopeIfAvailableWithNetscapeFeature(sender, response);
        response.add(SP);
        addAddressToEnvelopeIfAvailableWithNetscapeFeature(replyTo, response);
        response.add(SP);
        addAddressToEnvelopeIfAvailable(to, response);
        response.add(SP);
        addAddressToEnvelopeIfAvailable(cc, response);
        response.add(SP);
        addAddressToEnvelopeIfAvailable(bcc, response);
        response.add(SP);
        if (inReplyTo != null && inReplyTo.length > 0) {
            response.add(Q + escapeHeader(inReplyTo[0]) + Q);
        } else {
            response.add(NIL);
        }
        response.add(SP);
        if (messageID != null && messageID.length > 0) {
            response.add(Q + escapeHeader(messageID[0]) + Q);
        } else {
            response.add(NIL);
        }
        response.add(RB);

        StringBuilder buf = new StringBuilder(16 * response.size());
        for (String aResponse : response) {
            buf.append(aResponse);
        }

        return buf.toString();
    }

    private void addAddressToEnvelopeIfAvailableWithNetscapeFeature(String[] addresses, List<String> response) {
        if (addresses != null && addresses.length > 0) {
//            if (DEBUG) getLogger().debug("parsingEnvelope - sender[0] is: " + sender[0]);
            //Check for Netscape feature - sender is local part only
            if (addresses[0].indexOf('@') == -1) {
                response.add(LB + response.get(3) + RB); //first From address
            } else {
                response.add(LB);
                addAddressToEnvelope(addresses, response);
                response.add(RB);
            }
        } else {
            if (from != null && from.length > 0) {
                response.add(LB + response.get(3) + RB); //first From address
            } else {
                response.add(NIL);
            }
        }
    }

    private void addAddressToEnvelopeIfAvailable(String[] addresses, List<String> response) {
        if (addresses != null && addresses.length > 0) {
            response.add(LB);
            addAddressToEnvelope(addresses, response);
            response.add(RB);
        } else {
            response.add(NIL);
        }
    }

    private void addAddressToEnvelope(String[] addresses, List<String> response) {
        for (String address : addresses) {
            response.add(parseAddress(address));
        }
    }

    /**
     * Parses a String email address to an IMAP address string.
     */
    private String parseAddress(String address) {
        try {
            StringBuilder buf = new StringBuilder();
            InternetAddress[] netAddrs = InternetAddress.parseHeader(address, false);
            for (InternetAddress netAddr : netAddrs) {
                buf.append(LB);

                String personal = netAddr.getPersonal();
                if (personal != null && (!personal.isEmpty())) {
                    try {
                        String encodedPersonal = MimeUtility.encodeWord(personal, StandardCharsets.UTF_8.name(),null);
                        buf.append(Q).append(escapeHeader(encodedPersonal)).append(Q);
                    } catch (UnsupportedEncodingException e) {
                        log.warn("Failed to encode personal address part {} for {}, using personal 'as is'", personal, netAddr);
                        buf.append(Q).append(escapeHeader(personal)).append(Q);
                    }
                } else {
                    buf.append(NIL);
                }
                buf.append(SP);
                buf.append(NIL); // should add route-addr
                buf.append(SP);
                try {
                    MailAddress mailAddr = new MailAddress(netAddr.getAddress());
                    String user = mailAddr.getUser();
                    if (user.startsWith(Q) && user.endsWith(Q) && user.length() >= 2) {
                        // Unquote and unescape
                        user = user.substring(1, user.length() - 1).replaceAll("\\\\(.)", "$1");
                    }
                    buf.append(Q).append(escapeHeader(user)).append(Q);
                    buf.append(SP);
                    buf.append(Q).append(escapeHeader(mailAddr.getHost())).append(Q);
                } catch (Exception pe) {
                    buf.append(NIL + SP + NIL);
                }
                buf.append(RB);
            }

            return buf.toString();
        } catch (AddressException e) {
            throw new RuntimeException("Failed to parse address: " + address, e);
        }
    }

    /**
     * Decode a content Type header line into types and parameters pairs
     */
    void decodeContentType(String rawLine) {
        int slash = rawLine.indexOf('/');
        if (slash == -1) {
            // A Content-Type value without a '/' carries no subtype (an empty or
            // otherwise malformed header, e.g. "Content-Type: nonsense"). Leaving
            // primaryType/secondaryType null makes the multipart/message checks below
            // and the BODYSTRUCTURE emission throw a NullPointerException while the
            // message is being stored, so fall back to the same default media type
            // used for a missing Content-Type header.
            primaryType = "text";
            secondaryType = "plain";
            return;
        } else {
            primaryType = rawLine.substring(0, slash).trim();
        }
        int semicolon = rawLine.indexOf(';');
        if (semicolon == -1) {
//            if (DEBUG) getLogger().debug("decoding ... no semicolon found");
            secondaryType = rawLine.substring(slash + 1).trim();
            return;
        }
        // have parameters
        secondaryType = rawLine.substring(slash + 1, semicolon).trim();
        Header h = new Header(rawLine);
        parameters = h.getParams();
    }

    String parseBodyFields() {
        StringBuilder buf = new StringBuilder();
        getParameters(buf);
        buf.append(SP);
        if (contentID == null) {
            buf.append(NIL);
        } else {
            buf.append(Q).append(escapeHeader(contentID)).append(Q);
        }
        buf.append(SP);
        if (contentDesc == null) {
            buf.append(NIL);
        } else {
            buf.append(Q).append(escapeHeader(contentDesc)).append(Q);
        }
        buf.append(SP);
        if (contentEncoding == null) {
            buf.append(NIL);
        } else {
            buf.append(Q).append(escapeHeader(contentEncoding)).append(Q);
        }
        buf.append(SP);
        buf.append(size);
        return buf.toString();
    }

    private void getParameters(StringBuilder buf) {
        if (parameters == null || parameters.isEmpty()) {
            buf.append(NIL);
        } else {
            buf.append(LB);
            Iterator<String> it = parameters.iterator();
            while (it.hasNext()) {
                buf.append(it.next());
                // Space separated
                if (it.hasNext()) {
                    buf.append(SP);
                }
            }
            buf.append(RB);
        }
    }

    /**
     * Produce the IMAP formatted String for the BodyStructure of a pre-parsed MimeMessage
     * TODO handle extension elements - Content-disposition, Content-Language and other parameters.
     */
    String parseBodyStructure(boolean includeExtension) {
        try {
            String fields = parseBodyFields();
            StringBuilder buf = new StringBuilder();
            buf.append(LB);
            if (primaryType.equalsIgnoreCase("TEXT")) {
                buf.append('"').append(escapeHeader(primaryType)).append("\" \"")
                    .append(escapeHeader(secondaryType)).append("\" ")
                    .append(fields)
                    .append(' ')
                    .append(lineCount);

                // is:    * 1 FETCH (BODYSTRUCTURE ("Text" "plain" NIL NIL NIL NIL    4  -1))
                // wants: * 1 FETCH (BODYSTRUCTURE ("text" "plain" NIL NIL NIL "8bit" 6  1  NIL NIL NIL))
                // or:    * 1 FETCH (BODYSTRUCTURE ("text" "plain" NIL NIL NIL "7bit" 28 1 NIL NIL NIL))
            } else if (primaryType.equalsIgnoreCase(MESSAGE) && secondaryType.equalsIgnoreCase("rfc822")) {
                buf.append("\"MESSAGE\" \"RFC822\" ");
                buf.append(fields).append(SP);
                buf.append(parts[0].getEnvelope()).append(SP);
                buf.append(parts[0].getBodyStructure(false)).append(SP);
                buf.append(lineCount);
            } else if (primaryType.equalsIgnoreCase(MULTIPART)) {
                // A sender can declare a multipart type whose body cannot be decomposed into
                // parts (e.g. a multipart/* header with no boundary). parseMimePart swallows
                // that failure and stores the message, but leaves parts null, so iterating it
                // here would throw a NullPointerException and fail the whole FETCH BODYSTRUCTURE.
                // Treat it like a multipart with no sub-parts, matching the count == 0 case.
                if (parts != null) {
                    for (MailMessageAttributes part : parts) {
                        buf.append(part.getBodyStructure(includeExtension));
                    }
                }
                buf.append(SP + Q).append(escapeHeader(secondaryType)).append(Q);
            } else {
                //1. primary type -------
                buf.append('\"');
                buf.append(escapeHeader(primaryType.toUpperCase(Locale.ROOT)));
                buf.append('\"');
                //2. sec type -------
                buf.append(" \"");
                buf.append(escapeHeader(secondaryType.toUpperCase(Locale.ROOT)));
                buf.append('\"');
                //3. params -------
                buf.append(' ');
                getParameters(buf);
                //4. body id -------
                buf.append(' ');
                if (null != contentID ) {
                    buf.append(Q).append(escapeHeader(contentID)).append(Q);
                } else {
                    buf.append(NIL);
                }
                //5. content desc -------
                buf.append(' ');
                if (null != contentDesc) {
                    buf.append('\"');
                    buf.append(escapeHeader(contentDesc));
                    buf.append('\"');
                } else {
                    buf.append(NIL);
                }
                //6. encoding -------
                buf.append(' ');
                if (null != contentEncoding) {
                    buf.append('\"');
                    buf.append(escapeHeader(contentEncoding));
                    buf.append('\"');
                } else {
                    buf.append(NIL);
                }
                //7. size -------
                buf.append(' ');
                buf.append(size);
            }

            if (includeExtension) {
                //extension is different for multipart and single parts
                if (primaryType.equalsIgnoreCase(MULTIPART)) {
                    //8. ext1 params -------
                    buf.append(' ');
                    getParameters(buf);
                    //9. ext2 disposition -------
                    buf.append(' ');
                    if (null != contentDisposition) {
                        buf.append(contentDisposition);
                    } else {
                        buf.append(NIL);
                    }
                    //10. ext3 language -------
                    buf.append(' ');
                    buf.append(NIL);
                } else {
                    // ext1 md5 -------
                    buf.append(' ');
                    buf.append(NIL);
                    // ext2 disposition -------
                    buf.append(' ');
                    if (null != contentDisposition) {
                        buf.append(contentDisposition);
                    } else {
                        buf.append(NIL);
                    }
                    //ext3 language -------
                    buf.append(' ');
                    buf.append(NIL);
                }
            }

            buf.append(RB);
            return buf.toString();
        } catch (Exception e) {
            throw new IllegalStateException("Can not parse body structure", e);
        }
    }

    /**
     * Provides the current Message Sequence Number for this message. MSNs
     * change when messages are expunged from the mailbox.
     *
     * @return int a positive non-zero integer
     */
    public int getMessageSequenceNumber() {
        return messageSequenceNumber;
    }

    void setMessageSequenceNumber(int newMsn) {
        messageSequenceNumber = newMsn;
    }


    /**
     * Provides the unique identity value for this message. UIDs combined with
     * a UIDValidity value form a unique reference for a message in a given
     * mailbox. UIDs persist across sessions unless the UIDValidity value is
     * incremented. UIDs are not copied if a message is copied to another
     * mailbox.
     *
     * @return int a 32-bit value
     */
    public int getUID() {
        return uid;
    }

    @Override
    public Date getReceivedDate() {
        return receivedDate;
    }

    /**
     * Formats an IMAP {@code INTERNALDATE} value per RFC 3501 §9 ({@code dd-MMM-yyyy HH:mm:ss ±hhmm})
     * using {@link Locale#US} English month abbreviations and the current system default timezone.
     */
    public static String formatInternalDate(Date date) {
        return INTERNAL_DATE_FORMATTER.format(
                ZonedDateTime.ofInstant(date.toInstant(), ZoneId.systemDefault()));
    }

    @Override
    public String getReceivedDateAsString() {
        return receivedDateString;
    }

    @Override
    public int getSize() {
        return size;
    }

    @Override
    public String getEnvelope() {
        return parseEnvelope();
    }

    @Override
    public String getBodyStructure(boolean includeExtensions) {
        return parseBodyStructure(includeExtensions);
    }


    /**
     * <a href="https://www.rfc-editor.org/rfc/rfc2183">Content-Disposition Header RFC 2183</a>
     */
    private static class Header {
        String value;
        Set<String> params = null;

        public Header(String line) {
            List<String> strs = splitParameters(line);
            if (!strs.isEmpty()) {
                value = strs.get(0);
                params = new HashSet<>();
                for (int i = 1; i < strs.size(); i++) {
                    String p = strs.get(i).trim();
                    int e = p.indexOf('=');
                    // A parameter without '=' (e.g. a stray token) is malformed; skip it
                    // instead of indexing with -1, which threw StringIndexOutOfBoundsException.
                    if (e < 0) {
                        continue;
                    }
                    String key = p.substring(0, e);
                    String val = p.substring(e + 1)
                        // Workaround for continuation bug?
                        // https://github.com/greenmail-mail-test/greenmail/issues/498
                        .replaceAll("\r\n[\t\u0020]"," ");
                    p = Q + strip(key) + Q + SP + Q + strip(val) + Q;
                    params.add(p);
                }
            }
        }

        /**
         * Splits a Content-Type/Content-Disposition line on the ';' parameter
         * separator, ignoring separators inside a quoted-string. A quoted value
         * such as filename="Invoice; final.pdf" is legal (RFC 2045/2183) and must
         * stay a single parameter rather than being cut at the embedded ';'.
         */
        private static List<String> splitParameters(String line) {
            List<String> segments = new ArrayList<>();
            StringBuilder current = new StringBuilder();
            boolean inQuotes = false;
            for (int i = 0; i < line.length(); i++) {
                char c = line.charAt(i);
                if (inQuotes && c == '\\' && i + 1 < line.length()) {
                    // Keep an escaped character verbatim so \" does not end the quote.
                    current.append(c).append(line.charAt(++i));
                } else if (c == '"') {
                    inQuotes = !inQuotes;
                    current.append(c);
                } else if (c == ';' && !inQuotes) {
                    segments.add(current.toString());
                    current.setLength(0);
                } else {
                    current.append(c);
                }
            }
            segments.add(current.toString());
            return segments;
        }

        public Set<String> getParams() {
            return params;
        }

        private String strip(String s) {
            s = s.trim();
            // Unwrap a single surrounding pair of double quotes from the raw parameter.
            if (s.length() >= 2 && s.charAt(0) == '"' && s.charAt(s.length() - 1) == '"') {
                s = s.substring(1, s.length() - 1);
            }
            // Escape quoted-specials so the value can't break out of the IMAP quoted string.
            return s.replace("\\", "\\\\").replace("\"", "\\\"");
        }

        @Override
        public String toString() {
            // https://www.rfc-editor.org/rfc/rfc3501#section-9 body-fld-dsp
            StringBuilder ret = new StringBuilder();
            if (null == params) {
                ret.append(Q).append(escapeHeader(value)).append(Q);
            } else {
                ret.append(LB);
                ret.append(Q).append(escapeHeader(value)).append(Q + SP);
                if (params.isEmpty()) {
                    ret.append(NIL);
                } else {
                    ret.append(LB);
                    int i = 0;
                    for (String param : params) {
                        if (i++ > 0) {
                            ret.append(SP);
                        }
                        ret.append(param);
                    }
                    ret.append(RB);
                }
                ret.append(RB);
            }
            return ret.toString();
        }

        public static Header create(String[] header) {
            if (null == header || 0 == header.length) {
                return null;
            }
            // A message may repeat a header such as Content-Disposition. RFC 5322 allows at
            // most one, but a crafted message can carry several; use the first occurrence
            // instead of throwing IllegalArgumentException, which escaped parseMimePart (it
            // only catches MessagingException) and crashed message store and FETCH.
            return new Header(header[0]);
        }
    }

    private static String escapeHeader(final String text) {
        // RFC 2047 encoded-words are decoded before a header value reaches here (e.g. an address
        // personal name via InternetAddress.getPersonal()), so the value can contain CR or LF.
        // An IMAP quoted string (RFC 3501 QUOTED-CHAR) cannot carry CR or LF and there is no
        // escape for them, so drop them before escaping the quoted-specials. Otherwise a sender
        // injects forged untagged response lines into the FETCH stream the client parses.
        return MimeUtility.unfold(text)
                .replace("\r", "").replace("\n", "")
                .replace("\\", "\\\\").replace("\"", "\\\"");
    }

}
