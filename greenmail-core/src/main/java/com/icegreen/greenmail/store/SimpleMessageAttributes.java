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
import jakarta.mail.internet.AddressException;
import jakarta.mail.internet.InternetAddress;
import jakarta.mail.internet.MimeMessage;
import jakarta.mail.internet.MimeMultipart;
import jakarta.mail.internet.MimePart;
import jakarta.mail.internet.MimeUtility;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.OutputStream;
import java.io.UnsupportedEncodingException;
import java.nio.charset.StandardCharsets;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Date;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;

/**
 * Attributes of a Message in IMAP4rev1 style. Message
 * Attributes should be set when a message enters a mailbox.
 * <p>Note that the messages in a mailbox have the same order using either
 * Message Sequence Numbers or UIDs.
 * <p>
 * Reference: <a href="https://www.rfc-editor.org/rfc/rfc3501#section-2.3">RFC 3501 §2.3</a>,
 * <a href="https://www.rfc-editor.org/rfc/rfc3501#section-7.4.2">RFC 3501 §7.4.2</a>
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
    private static final String DEFAULT_PRIMARY_TYPE = "text";
    private static final String DEFAULT_SECONDARY_TYPE = "plain";
    private static final String DEFAULT_ENCODING = "7BIT";
    private static final int MAX_NESTING_DEPTH = 64;
    private static final DateTimeFormatter INTERNAL_DATE_FORMATTER =
            DateTimeFormatter.ofPattern("dd-MMM-yyyy HH:mm:ss Z", Locale.US);
    private static final SimpleMessageAttributes EMPTY_ATTRIBUTES = new SimpleMessageAttributes();

    private int uid;
    private int messageSequenceNumber;
    private final Date receivedDate;
    private final String receivedDateString;
    private volatile String bodyStructure;
    private volatile String bodyStructureWithExtensions;
    private volatile String envelope;
    private int size;
    private int lineCount;
    public MailMessageAttributes[] parts;

    // RFC 5322 / MIME header fields
    private String date;
    private String subject;
    private String[] from;
    private String[] sender;
    private String[] replyTo;
    private String[] to;
    private String[] cc;
    private String[] bcc;
    private String inReplyTo;
    private String messageID;
    private String primaryType = DEFAULT_PRIMARY_TYPE;
    private String secondaryType = DEFAULT_SECONDARY_TYPE;
    private Set<String> parameters;
    private String contentID;
    private String contentDesc;
    private String contentEncoding = DEFAULT_ENCODING;
    private String contentMD5;
    private Header contentDisposition;
    private String[] contentLanguages;
    private String contentLocation;

    private SimpleMessageAttributes() {
        this.receivedDate = null;
        this.receivedDateString = null;
    }

    SimpleMessageAttributes(MimeMessage msg, Date receivedDate) throws MessagingException {
        this(msg, receivedDate, 0);
    }

    private SimpleMessageAttributes(MimePart part, Date receivedDate, int depth) {
        if (receivedDate != null) {
            this.receivedDate = new Date(receivedDate.getTime());
            this.receivedDateString = formatInternalDate(this.receivedDate);
        } else {
            this.receivedDate = null;
            this.receivedDateString = null;
        }

        if (part != null) {
            parseMimePart(part, depth);
        }
    }

    void setUID(int thisUID) {
        uid = thisUID;
    }

    /**
     * Parses key data items from a {@link MimePart} for separate storage.
     */
    void parseMimePart(MimePart part) {
        parseMimePart(part, 0);
    }

    private void parseMimePart(MimePart part, int depth) {
        invalidateCaches();
        // RFC822.SIZE must be the full RFC 5322 octet count (headers + blank line + body),
        // so GreenMailUtil.getBody(part).length() can not be used for size computation.
        // Stream into a zero-allocation counter instead of buffering the full part bytes.
        try {
            CountingOutputStream counter = new CountingOutputStream();
            part.writeTo(counter);
            size = counter.size;
            lineCount = counter.lineCount;
        } catch (IOException | MessagingException e) {
            log.warn("Could not compute RFC822.SIZE/lineCount for part, falling back to 0", e);
            size = 0;
            lineCount = 0;
        }

        // Section 1 - RFC 5322 envelope headers (only relevant for MimeMessage entities)
        if (part instanceof MimeMessage) {
            date = getFirstHeader(part, "Date");
            subject = getFirstHeader(part, "Subject");
            from = getHeadersSafe(part, "From");
            sender = getHeadersSafe(part, "Sender");
            replyTo = getHeadersSafe(part, "Reply-To");
            to = getHeadersSafe(part, "To");
            cc = getHeadersSafe(part, "Cc");
            bcc = getHeadersSafe(part, "Bcc");
            inReplyTo = getFirstHeader(part, "In-Reply-To");
            messageID = getFirstHeader(part, "Message-ID");
        }

        // Section 2 - MIME entity headers
        primaryType = DEFAULT_PRIMARY_TYPE;
        secondaryType = DEFAULT_SECONDARY_TYPE;
        parameters = null;
        String contentTypeLine = null;
        try {
            contentTypeLine = part.getContentType();
        } catch (MessagingException me) {
            log.debug("Could not read Content-Type header", me);
        }
        if (contentTypeLine != null) {
            decodeContentType(contentTypeLine);
        }

        contentID = getFirstHeader(part, "Content-ID");
        contentDesc = getFirstHeader(part, "Content-Description");

        contentEncoding = DEFAULT_ENCODING;
        try {
            String encoding = part.getEncoding();
            if (encoding != null && !encoding.trim().isEmpty()) {
                contentEncoding = encoding.trim();
            }
        } catch (MessagingException me) {
            log.debug("Could not read Content-Transfer-Encoding header", me);
        }

        contentMD5 = trimToNull(getFirstHeader(part, "Content-MD5"));
        contentDisposition = Header.create(getHeadersSafe(part, "Content-Disposition"));
        try {
            String[] langs = part.getContentLanguage();
            if (langs != null && langs.length > 0) {
                List<String> validLangs = new ArrayList<>(langs.length);
                for (String lang : langs) {
                    if (lang != null && !lang.trim().isEmpty()) {
                        validLangs.add(lang.trim());
                    }
                }
                contentLanguages = validLangs.isEmpty() ? null : validLangs.toArray(new String[0]);
            } else {
                contentLanguages = null;
            }
        } catch (MessagingException me) {
            contentLanguages = null;
            log.debug("Could not read Content-Language header", me);
        }
        contentLocation = trimToNull(getFirstHeader(part, "Content-Location"));

        // Section 3 - Recurse through embedded multipart or message/rfc822 parts
        if (primaryType.equalsIgnoreCase(MULTIPART)) {
            if (depth < MAX_NESTING_DEPTH) {
                try {
                    Object content = part.getContent();
                    if (content instanceof MimeMultipart) {
                        MimeMultipart container = (MimeMultipart) content;
                        int count = container.getCount();
                        List<SimpleMessageAttributes> parsedParts = new ArrayList<>(count);
                        for (int i = 0; i < count; i++) {
                            BodyPart nextPart = container.getBodyPart(i);
                            if (nextPart instanceof MimePart) {
                                parsedParts.add(
                                        new SimpleMessageAttributes((MimePart) nextPart, receivedDate, depth + 1));
                            }
                        }
                        parts = parsedParts.toArray(new SimpleMessageAttributes[0]);
                    }
                } catch (Exception e) {
                    if (log.isDebugEnabled()) {
                        log.debug("Can not recurse through multipart content", e);
                    }
                }
            } else {
                log.warn("Maximum MIME nesting depth ({}) exceeded for multipart/{}", MAX_NESTING_DEPTH, secondaryType);
            }
        } else if (primaryType.equalsIgnoreCase(MESSAGE)) {
            if (secondaryType.equalsIgnoreCase("RFC822")) {
                if (depth < MAX_NESTING_DEPTH) {
                    try {
                        Object content = part.getContent();
                        if (content instanceof MimeMessage) {
                            MimeMessage wrappedMessage = (MimeMessage) content;
                            if (log.isDebugEnabled()) {
                                log.debug("message type : {}", wrappedMessage.getContentType());
                            }
                            parts = new SimpleMessageAttributes[]{
                                    new SimpleMessageAttributes(wrappedMessage, null, depth + 1)
                            };
                        } else {
                            log.debug("Embedded message/rfc822 content is not a MimeMessage: {}",
                                    content != null ? content.getClass().getName() : "null");
                            parts = new SimpleMessageAttributes[]{EMPTY_ATTRIBUTES};
                        }
                    } catch (Exception e) {
                        log.debug("Can not extract part for {}/{}", primaryType, secondaryType, e);
                        parts = new SimpleMessageAttributes[]{EMPTY_ATTRIBUTES};
                    }
                } else {
                    log.warn("Maximum MIME nesting depth ({}) exceeded for message/rfc822", MAX_NESTING_DEPTH);
                    parts = new SimpleMessageAttributes[]{EMPTY_ATTRIBUTES};
                }
            } else if (log.isDebugEnabled()) {
                log.debug("Non-rfc822 subtype {} of message encountered; treating as basic body part.", secondaryType);
            }
        }
    }

    private void invalidateCaches() {
        envelope = null;
        bodyStructure = null;
        bodyStructureWithExtensions = null;
    }

    private String[] getHeadersSafe(MimePart part, String headerName) {
        try {
            return part.getHeader(headerName);
        } catch (MessagingException me) {
            log.debug("Could not read header {}", headerName, me);
            return null;
        }
    }

    private String getFirstHeader(MimePart part, String headerName) {
        String[] values = getHeadersSafe(part, headerName);
        return (values != null && values.length > 0) ? values[0] : null;
    }

    private static String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    /**
     * Builds IMAP ENVELOPE string (RFC 3501 §§7.4.2 &amp; 9) from pre-parsed header data:
     * {@code (date subject from sender reply-to to cc bcc in-reply-to message-id)}.
     */
    private String parseEnvelope() {
        StringBuilder buf = new StringBuilder(128);
        buf.append(LB);
        // 1. Date (RFC 3501 §7.4.2: NIL if absent, "" if present but empty)
        appendNstring(buf, date);
        buf.append(SP);
        // 2. Subject (RFC 3501 §7.4.2: NIL if absent, "" if present but empty)
        appendNstring(buf, subject);
        buf.append(SP);
        // 3. From
        String fromEnvelope = formatAddressList(from);
        buf.append(fromEnvelope);
        buf.append(SP);
        // 4. Sender (RFC 3501 §7.4.2: defaults to From if absent or empty)
        String senderEnvelope = formatAddressList(sender);
        buf.append(NIL.equals(senderEnvelope) ? fromEnvelope : senderEnvelope);
        buf.append(SP);
        // 5. Reply-To (RFC 3501 §7.4.2: defaults to From if absent or empty)
        String replyToEnvelope = formatAddressList(replyTo);
        buf.append(NIL.equals(replyToEnvelope) ? fromEnvelope : replyToEnvelope);
        buf.append(SP);
        // 6. To
        buf.append(formatAddressList(to));
        buf.append(SP);
        // 7. Cc
        buf.append(formatAddressList(cc));
        buf.append(SP);
        // 8. Bcc
        buf.append(formatAddressList(bcc));
        buf.append(SP);
        // 9. In-Reply-To
        appendNstring(buf, inReplyTo);
        buf.append(SP);
        // 10. Message-ID
        appendNstring(buf, messageID);
        buf.append(RB);
        return buf.toString();
    }

    private static void appendNstring(StringBuilder buf, String value) {
        if (value != null) {
            buf.append(Q).append(escapeHeader(value)).append(Q);
        } else {
            buf.append(NIL);
        }
    }

    private String formatAddressList(String[] addresses) {
        if (addresses == null || addresses.length == 0) {
            return NIL;
        }
        StringBuilder parsed = new StringBuilder();
        for (String address : addresses) {
            if (address != null && !address.trim().isEmpty()) {
                appendParsedAddresses(address, parsed);
            }
        }
        if (parsed.length() == 0) {
            return NIL;
        }
        return LB + parsed + RB;
    }

    /**
     * Parses an RFC 5322 address header value into one or more IMAP {@code address}
     * structures, including RFC 3501 §7.4.2 group syntax.
     */
    private void appendParsedAddresses(String address, StringBuilder buf) {
        try {
            InternetAddress[] netAddrs = InternetAddress.parseHeader(address, false);
            appendInternetAddresses(netAddrs, buf, 0);
        } catch (AddressException e) {
            if (log.isDebugEnabled()) {
                log.debug("Ignoring malformed address header '{}'", escapeHeader(address), e);
            }
        }
    }

    private void appendInternetAddresses(InternetAddress[] netAddrs, StringBuilder buf, int groupDepth) {
        if (netAddrs == null) {
            return;
        }
        for (InternetAddress netAddr : netAddrs) {
            if (netAddr == null) {
                continue;
            }
            if (netAddr.isGroup() && groupDepth < MAX_NESTING_DEPTH) {
                appendGroupAddress(netAddr, buf, groupDepth);
            } else {
                appendSingleAddress(netAddr, buf);
            }
        }
    }

    /**
     * Formats an RFC 5322 group address per RFC 3501 §7.4.2:
     * start marker {@code (NIL NIL "<group-name>" NIL)}, member addresses,
     * and end marker {@code (NIL NIL NIL NIL)}.
     */
    private void appendGroupAddress(InternetAddress groupAddr, StringBuilder buf, int groupDepth) {
        String raw = groupAddr.getAddress();
        String groupName = "";
        if (raw != null) {
            int colon = raw.indexOf(':');
            groupName = (colon >= 0 ? raw.substring(0, colon) : raw).trim();
        }
        // Start of group marker: host is NIL, mailbox holds group name phrase.
        buf.append(LB).append(NIL).append(SP).append(NIL).append(SP);
        buf.append(Q).append(escapeHeader(encodeDisplayWord(groupName, groupAddr))).append(Q);
        buf.append(SP).append(NIL).append(RB);

        try {
            InternetAddress[] members = groupAddr.getGroup(false);
            appendInternetAddresses(members, buf, groupDepth + 1);
        } catch (AddressException e) {
            if (log.isDebugEnabled()) {
                log.debug("Ignoring malformed group members in '{}'", escapeHeader(raw != null ? raw : ""), e);
            }
        }

        // End of group marker: both mailbox and host are NIL.
        buf.append(LB).append(NIL).append(SP).append(NIL).append(SP).append(NIL).append(SP).append(NIL).append(RB);
    }

    private void appendSingleAddress(InternetAddress netAddr, StringBuilder buf) {
        buf.append(LB);

        // 1. Personal name (addr-name)
        String personal = netAddr.getPersonal();
        if (personal != null && !personal.isEmpty()) {
            buf.append(Q).append(escapeHeader(encodeDisplayWord(personal, netAddr))).append(Q);
        } else {
            buf.append(NIL);
        }
        buf.append(SP);

        // 2. Source route (addr-adl), 3. Mailbox name (addr-mailbox), 4. Host name (addr-host)
        String rawAddress = netAddr.getAddress();
        String adl = null;
        if (rawAddress != null && rawAddress.startsWith("@")) {
            int colon = rawAddress.indexOf(':');
            if (colon > 1) {
                adl = rawAddress.substring(0, colon);
                rawAddress = rawAddress.substring(colon + 1);
            }
        }
        appendNstring(buf, adl);
        buf.append(SP);

        try {
            MailAddress mailAddr = new MailAddress(rawAddress);
            String user = mailAddr.getUser();
            if (user.startsWith(Q) && user.endsWith(Q) && user.length() >= 2) {
                // Unquote and unescape RFC 5322 quoted-string local-part
                user = user.substring(1, user.length() - 1).replaceAll("\\\\(.)", "$1");
            }
            buf.append(Q).append(escapeHeader(user)).append(Q);
            buf.append(SP);
            buf.append(Q).append(escapeHeader(mailAddr.getHost())).append(Q);
        } catch (Exception pe) {
            buf.append(NIL).append(SP).append(NIL);
        }
        buf.append(RB);
    }

    private String encodeDisplayWord(String text, InternetAddress contextAddr) {
        try {
            return MimeUtility.encodeWord(text, StandardCharsets.UTF_8.name(), null);
        } catch (UnsupportedEncodingException e) {
            log.warn("Failed to encode personal address part {} for {}, using text 'as is'", text, contextAddr);
            return text;
        }
    }

    /**
     * Decodes a Content-Type header line into primary/secondary types and parameter pairs.
     */
    void decodeContentType(String rawLine) {
        int semicolon = rawLine.indexOf(';');
        String mediaType = (semicolon == -1) ? rawLine : rawLine.substring(0, semicolon);
        int slash = mediaType.indexOf('/');
        if (slash == -1) {
            // A Content-Type value without a '/' carries no subtype (an empty or
            // otherwise malformed header, e.g. "Content-Type: nonsense"). Fall back
            // to the default text/plain media type (RFC 2045 §5.2).
            primaryType = DEFAULT_PRIMARY_TYPE;
            secondaryType = DEFAULT_SECONDARY_TYPE;
            parameters = null;
            return;
        }
        String parsedPrimary = mediaType.substring(0, slash).trim();
        String parsedSecondary = mediaType.substring(slash + 1).trim();
        if (parsedPrimary.isEmpty() || parsedSecondary.isEmpty()) {
            primaryType = DEFAULT_PRIMARY_TYPE;
            secondaryType = DEFAULT_SECONDARY_TYPE;
            parameters = null;
            return;
        }
        primaryType = parsedPrimary;
        secondaryType = parsedSecondary;
        if (semicolon == -1) {
            parameters = null;
            return;
        }
        parameters = Header.parseParameters(rawLine.substring(semicolon + 1));
    }

    String parseBodyFields() {
        StringBuilder buf = new StringBuilder();
        appendParameters(buf, parameters);
        buf.append(SP);
        appendNstring(buf, contentID);
        buf.append(SP);
        appendNstring(buf, contentDesc);
        buf.append(SP);
        // RFC 3501 §9: body-fld-enc is a string (not nstring), never NIL.
        String enc = (contentEncoding != null && !contentEncoding.isEmpty()) ? contentEncoding : DEFAULT_ENCODING;
        buf.append(Q).append(escapeHeader(enc)).append(Q);
        buf.append(SP);
        buf.append(size);
        return buf.toString();
    }

    private static void appendParameters(StringBuilder buf, Set<String> params) {
        if (params == null || params.isEmpty()) {
            buf.append(NIL);
        } else {
            buf.append(LB);
            Iterator<String> it = params.iterator();
            while (it.hasNext()) {
                buf.append(it.next());
                if (it.hasNext()) {
                    buf.append(SP);
                }
            }
            buf.append(RB);
        }
    }

    private void appendLanguages(StringBuilder buf) {
        if (contentLanguages == null || contentLanguages.length == 0) {
            buf.append(NIL);
        } else if (contentLanguages.length == 1) {
            buf.append(Q).append(escapeHeader(contentLanguages[0])).append(Q);
        } else {
            buf.append(LB);
            for (int i = 0; i < contentLanguages.length; i++) {
                if (i > 0) {
                    buf.append(SP);
                }
                buf.append(Q).append(escapeHeader(contentLanguages[i])).append(Q);
            }
            buf.append(RB);
        }
    }

    /**
     * Produces the IMAP formatted string for {@code BODY} ({@code includeExtension == false})
     * or {@code BODYSTRUCTURE} ({@code includeExtension == true}) per RFC 3501 §§7.4.2 &amp; 9.
     */
    String parseBodyStructure(boolean includeExtension) {
        try {
            StringBuilder buf = new StringBuilder();
            buf.append(LB);
            if (primaryType.equalsIgnoreCase(MULTIPART)) {
                // A sender can declare a multipart type whose body cannot be decomposed into
                // parts (e.g. a multipart/* header with no boundary). parseMimePart swallows
                // that failure and stores the message, leaving parts null or empty.
                boolean hasParts = false;
                if (parts != null) {
                    for (MailMessageAttributes part : parts) {
                        if (part != null) {
                            buf.append(part.getBodyStructure(includeExtension));
                            hasParts = true;
                        }
                    }
                }
                if (hasParts) {
                    buf.append(SP);
                }
                buf.append(Q).append(escapeHeader(secondaryType)).append(Q);
            } else {
                String fields = parseBodyFields();
                if (primaryType.equalsIgnoreCase("TEXT")) {
                    buf.append(Q).append(escapeHeader(primaryType)).append("\" \"")
                            .append(escapeHeader(secondaryType)).append("\" ")
                            .append(fields)
                            .append(' ')
                            .append(lineCount);
                } else if (primaryType.equalsIgnoreCase(MESSAGE) && secondaryType.equalsIgnoreCase("rfc822")) {
                    MailMessageAttributes embedded = (parts != null && parts.length > 0 && parts[0] != null)
                            ? parts[0]
                            : EMPTY_ATTRIBUTES;
                    buf.append("\"MESSAGE\" \"RFC822\" ");
                    buf.append(fields).append(SP);
                    buf.append(embedded.getEnvelope()).append(SP);
                    buf.append(embedded.getBodyStructure(includeExtension)).append(SP);
                    buf.append(lineCount);
                } else {
                    buf.append(Q).append(escapeHeader(primaryType.toUpperCase(Locale.ROOT))).append("\" \"")
                            .append(escapeHeader(secondaryType.toUpperCase(Locale.ROOT))).append("\" ")
                            .append(fields);
                }
            }

            if (includeExtension) {
                // Extension fields differ in slot 1 for multipart (body-fld-param) vs single-part (body-fld-md5),
                // followed by body-fld-dsp, body-fld-lang, and body-fld-loc (RFC 3501 §9).
                buf.append(SP);
                if (primaryType.equalsIgnoreCase(MULTIPART)) {
                    appendParameters(buf, parameters);
                } else {
                    appendNstring(buf, contentMD5);
                }
                buf.append(SP);
                if (contentDisposition != null) {
                    buf.append(contentDisposition);
                } else {
                    buf.append(NIL);
                }
                buf.append(SP);
                appendLanguages(buf);
                buf.append(SP);
                appendNstring(buf, contentLocation);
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
        return receivedDate != null ? new Date(receivedDate.getTime()) : null;
    }

    /**
     * Formats an IMAP {@code INTERNALDATE} value per RFC 3501 §9 ({@code dd-MMM-yyyy HH:mm:ss ±hhmm})
     * using {@link Locale#US} English month abbreviations and the current system default timezone.
     */
    public static String formatInternalDate(Date date) {
        Objects.requireNonNull(date, "date must not be null");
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
        String cached = envelope;
        if (cached == null) {
            cached = parseEnvelope();
            envelope = cached;
        }
        return cached;
    }

    @Override
    public String getBodyStructure(boolean includeExtensions) {
        if (includeExtensions) {
            String cached = bodyStructureWithExtensions;
            if (cached == null) {
                cached = parseBodyStructure(true);
                bodyStructureWithExtensions = cached;
            }
            return cached;
        }
        String cached = bodyStructure;
        if (cached == null) {
            cached = parseBodyStructure(false);
            bodyStructure = cached;
        }
        return cached;
    }

    /**
     * Zero-allocation {@link OutputStream} that counts octets and LF ({@code '\n'}) lines.
     */
    private static final class CountingOutputStream extends OutputStream {
        int size;
        int lineCount;

        @Override
        public void write(int b) {
            size++;
            if (b == '\n') {
                lineCount++;
            }
        }

        @Override
        public void write(byte[] b, int off, int len) {
            if (b == null) {
                throw new NullPointerException();
            }
            if (off < 0 || len < 0 || off > b.length - len) {
                throw new IndexOutOfBoundsException();
            }
            size += len;
            int end = off + len;
            for (int i = off; i < end; i++) {
                if (b[i] == '\n') {
                    lineCount++;
                }
            }
        }
    }

    /**
     * Structured MIME header with parameters, such as
     * <a href="https://www.rfc-editor.org/rfc/rfc2183">Content-Disposition (RFC 2183)</a>.
     */
    private static final class Header {
        private final String value;
        private final Set<String> params;

        private Header(String value, Set<String> params) {
            this.value = value;
            this.params = params;
        }

        /**
         * Parses semicolon-separated MIME parameters ({@code key=value}) in header order,
         * respecting quoted values that contain embedded semicolons or escaped characters.
         */
        static Set<String> parseParameters(String paramSection) {
            List<String> segments = splitParameters(paramSection);
            Set<String> parsed = new LinkedHashSet<>();
            for (String segment : segments) {
                String p = segment.trim();
                int eq = p.indexOf('=');
                // A parameter without '=' or with an empty key is malformed; skip it.
                if (eq <= 0) {
                    continue;
                }
                String key = p.substring(0, eq).trim();
                if (key.isEmpty()) {
                    continue;
                }
                String val = p.substring(eq + 1)
                        // Workaround for continuation folding with tabs/spaces
                        // https://github.com/greenmail-mail-test/greenmail/issues/498
                        .replaceAll("\r\n[\t\u0020]", " ");
                parsed.add(Q + stripAndEscape(key) + Q + SP + Q + stripAndEscape(val) + Q);
            }
            return parsed;
        }

        /**
         * Splits a parameter list on the ';' separator, ignoring separators inside a
         * quoted-string. A quoted value such as {@code filename="Invoice; final.pdf"} is
         * legal (RFC 2045/2183) and must stay a single parameter.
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

        private static String stripAndEscape(String s) {
            s = s.trim();
            // Unwrap a single surrounding pair of double quotes from the raw parameter.
            if (s.length() >= 2 && s.charAt(0) == '"' && s.charAt(s.length() - 1) == '"') {
                s = s.substring(1, s.length() - 1);
            }
            // Unfold, drop CR/LF/NUL, and escape quoted-specials so the value cannot break
            // out of the IMAP quoted string or inject untagged response lines.
            return escapeHeader(s);
        }

        @Override
        public String toString() {
            // https://www.rfc-editor.org/rfc/rfc3501#section-9 body-fld-dsp
            StringBuilder ret = new StringBuilder();
            ret.append(LB);
            ret.append(Q).append(escapeHeader(value)).append(Q).append(SP);
            appendParameters(ret, params);
            ret.append(RB);
            return ret.toString();
        }

        static Header create(String[] header) {
            if (header == null || header.length == 0 || header[0] == null) {
                return null;
            }
            // A message may repeat a header such as Content-Disposition. Use the first
            // occurrence instead of crashing message storage and FETCH.
            String rawLine = header[0];
            int semicolon = rawLine.indexOf(';');
            String dispositionType = (semicolon == -1 ? rawLine : rawLine.substring(0, semicolon)).trim();
            if (dispositionType.isEmpty()) {
                return null;
            }
            Set<String> parsedParams = (semicolon == -1)
                    ? null
                    : parseParameters(rawLine.substring(semicolon + 1));
            return new Header(dispositionType, parsedParams);
        }
    }

    private static String escapeHeader(final String text) {
        // RFC 2047 encoded-words may be decoded before a header value reaches here (e.g. an address
        // personal name via InternetAddress.getPersonal()), so the value can contain CR, LF, or NUL.
        // An IMAP quoted string (RFC 3501 QUOTED-CHAR) cannot carry CR, LF, or NUL and there is no
        // escape for them, so drop them before escaping the quoted-specials. Otherwise a sender
        // injects forged untagged response lines into the FETCH stream the client parses.
        return MimeUtility.unfold(text)
                .replace("\r", "").replace("\n", "").replace("\0", "")
                .replace("\\", "\\\\").replace("\"", "\\\"");
    }
}
