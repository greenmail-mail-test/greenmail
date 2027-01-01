/*
 * Copyright (c) 2014 Wael Chatila / Icegreen Technologies. All Rights Reserved.
 * This software is released under the Apache license 2.0
 * This file has been modified by the copyright holder.
 * Original file can be found at http://james.apache.org
 */
package com.icegreen.greenmail.imap.commands;

import com.icegreen.greenmail.imap.*;
import com.icegreen.greenmail.store.FolderException;
import com.icegreen.greenmail.store.MessageFlags;
import com.icegreen.greenmail.store.SimpleMessageAttributes;
import com.icegreen.greenmail.store.StoredMessage;
import com.icegreen.greenmail.util.EncodingUtil;
import jakarta.mail.BodyPart;
import jakarta.mail.Flags;
import jakarta.mail.MessagingException;
import jakarta.mail.Multipart;
import jakarta.mail.Part;
import jakarta.mail.Session;
import jakarta.mail.internet.MimeMessage;
import jakarta.mail.internet.MimePart;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Date;
import java.util.Enumeration;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Properties;
import java.util.Set;

/**
 * Handles processing for the {@code FETCH} and {@code UID FETCH} IMAP commands
 * (<a href="https://www.rfc-editor.org/rfc/rfc3501#section-6.4.5">RFC 3501 §6.4.5</a>,
 * <a href="https://www.rfc-editor.org/rfc/rfc3501#section-6.4.8">§6.4.8</a>,
 * <a href="https://www.rfc-editor.org/rfc/rfc3501#section-7.4.1">§7.4.1</a>,
 * <a href="https://www.rfc-editor.org/rfc/rfc3501#section-7.4.2">§7.4.2</a>).
 *
 * @author Darrell DeBoer &lt;darrell@apache.org&gt;
 */
class FetchCommand extends SelectedStateCommand implements UidEnabledCommand {
    public static final String NAME = "FETCH";
    public static final String ARGS = "<message-set> <fetch-profile>";
    private static final Flags FLAGS_SEEN = new Flags(Flags.Flag.SEEN);
    private static final String SECTION_HEADER_FIELDS = "HEADER.FIELDS";
    private static final String SECTION_HEADER_FIELDS_NOT = "HEADER.FIELDS.NOT";
    private static final FetchCommandParser FETCH_PARSER = new FetchCommandParser();

    FetchCommand() {
        super(NAME, ARGS);
    }

    @Override
    protected void doProcess(ImapRequestLineReader request,
                             ImapResponse response,
                             ImapSession session)
        throws ProtocolException, FolderException {
        doProcess(request, response, session, false);
    }

    @Override
    public void doProcess(ImapRequestLineReader request,
                          ImapResponse response,
                          ImapSession session,
                          boolean useUids)
        throws ProtocolException, FolderException {
        IdRange[] idSet = FETCH_PARSER.parseIdRange(request);
        FetchRequest fetch = FETCH_PARSER.fetchRequest(request);
        FETCH_PARSER.endLine(request);

        if (useUids) {
            fetch.uid = true;
        }

        if (isSessionClosing(session)) {
            return;
        }
        ImapSessionFolder mailbox = requireSelectedFolder(session);
        ImapSessionFolder.MessageSnapshot snapshot = mailbox.captureSnapshot();
        if (snapshot == null) {
            if (!isSessionClosing(session)) {
                throw new FolderException("No mailbox selected.");
            }
            return;
        }

        int visibleMessageCount = snapshot.getVisibleMessageCount();
        if (!useUids) {
            validateMsnSequenceSet(idSet, visibleMessageCount);
        }

        List<StoredMessage> messages = snapshot.getMessages();
        for (int i = 0; i < messages.size(); i++) {
            if (isSessionClosing(session)) {
                return;
            }
            StoredMessage storedMessage = messages.get(i);
            long uid = storedMessage.getUid();
            int clientMsn = snapshot.getClientMsn(i);
            // For non-UID FETCH, '*' refers to the session's client-visible last MSN (visibleMessageCount),
            // NOT the last surviving message when the tail was expunged by another session.
            boolean isLastMessage = useUids ? (i == messages.size() - 1) : (clientMsn == visibleMessageCount);

            if (includes(idSet, useUids ? uid : clientMsn, isLastMessage)) {
                String msgData = outputMessage(fetch, storedMessage, mailbox, useUids);
                if (msgData != null) {
                    response.fetchResponse(clientMsn, msgData);
                }
            }
        }

        if (isSessionClosing(session)) {
            return;
        }
        // RFC 3501 §7.4.1: EXPUNGE MUST NOT be sent during FETCH; UID FETCH MAY emit EXPUNGE
        // after FETCH responses (which already carry pre-EXPUNGE client-visible MSNs).
        boolean omitExpunged = !useUids;
        session.unsolicitedResponses(response, omitExpunged);
        response.commandComplete(responseCommand(useUids));
    }

    private String outputMessage(FetchRequest fetch, StoredMessage message,
                                 ImapSessionFolder folder, boolean useUids)
        throws FolderException, ProtocolException {
        // Check if this fetch will cause the "SEEN" flag to be set on this message
        // If so, update the flags, and ensure that a flags response is included in the response.
        // A mailbox selected with EXAMINE is read only, so the implicit \Seen must not be
        // set (RFC 3501 section 6.3.2); otherwise a non-peek BODY[] fetch mutates the shared
        // message state the command was not permitted to change.
        boolean ensureFlagsResponse = false;
        if (fetch.isSetSeen() && !message.isSet(Flags.Flag.SEEN) && !folder.isReadonly()) {
            try {
                folder.setFlags(FLAGS_SEEN, true, message.getUid(), folder, useUids);
            } catch (FolderException e) {
                if (folder.getUnderlyingFolder() != null && folder.getMessage(message.getUid()) == null) {
                    // Message was expunged concurrently by another session; per RFC 2180 §4.1.1,
                    // skip the expunged message without failing the FETCH command.
                    return null;
                }
                throw e;
            }
            ensureFlagsResponse = true;
        }

        StringBuilder response = new StringBuilder();

        // FLAGS response
        if (fetch.flags || ensureFlagsResponse) {
            response.append(" FLAGS ");
            response.append(MessageFlags.format(message.getFlags()));
        }

        // INTERNALDATE response
        if (fetch.internalDate) {
            response.append(" INTERNALDATE \"");
            response.append(formatInternalDate(message));
            response.append('\"');
        }

        // RFC822.SIZE response
        if (fetch.size) {
            response.append(" RFC822.SIZE ");
            response.append(message.getAttributes().getSize());
        }

        // ENVELOPE response
        if (fetch.envelope) {
            response.append(" ENVELOPE ");
            response.append(message.getAttributes().getEnvelope());
        }

        // BODY response
        if (fetch.body) {
            response.append(" BODY ");
            response.append(message.getAttributes().getBodyStructure(false));
        }

        // BODYSTRUCTURE response
        if (fetch.bodyStructure) {
            response.append(" BODYSTRUCTURE ");
            response.append(message.getAttributes().getBodyStructure(true));
        }

        // UID response
        if (fetch.uid) {
            response.append(" UID ");
            response.append(message.getUid());
        }

        // BODY part responses.
        Collection<BodyFetchElement> elements = fetch.getBodyElements();
        for (BodyFetchElement fetchElement : elements) {
            response.append(SP);
            response.append(fetchElement.getResponseName());
            final Partial partial = fetchElement.getPartial();
            if (null == partial) {
                response.append(SP);
            }

            // Various mechanisms for returning message body.
            SectionSpec sectionSpec = fetchElement.getSectionSpec();

            MimeMessage mimeMessage = message.getMimeMessage();
            try {
                handleBodyFetch(mimeMessage, sectionSpec, 0, partial, response);
            } catch (IOException | MessagingException e) {
                throw new FolderException(e);
            }
        }

        if (response.length() > 0) {
            // Remove the leading " ".
            return response.substring(1);
        } else {
            return "";
        }
    }

    private void handleBodyFetch(MimeMessage mimeMessage,
                                 SectionSpec sectionSpec,
                                 int partIndex,
                                 Partial partial,
                                 StringBuilder response) throws IOException, MessagingException {
        if (log.isDebugEnabled()) {
            log.debug("Fetching body part for section specifier {} (partIndex={}) and mime message (contentType={})",
                sectionSpec.canonicalWireSection, partIndex, mimeMessage.getContentType());
        }

        if (partIndex == sectionSpec.partNumbers.length) {
            switch (sectionSpec.textType) {
                case NONE: {
                    byte[] bytes = writePartToBytes(mimeMessage);
                    bytes = doPartial(partial, bytes, response);
                    addLiteral(bytes, response);
                    return;
                }
                case HEADER:
                    addHeaders(mimeMessage.getAllHeaderLines(), headerCharset(mimeMessage), response, partial);
                    return;
                case HEADER_FIELDS_NOT:
                    addHeaders(mimeMessage.getNonMatchingHeaderLines(sectionSpec.headerFieldNames),
                        headerCharset(mimeMessage), response, partial);
                    return;
                case HEADER_FIELDS:
                    addHeaders(mimeMessage.getMatchingHeaderLines(sectionSpec.headerFieldNames),
                        headerCharset(mimeMessage), response, partial);
                    return;
                case TEXT:
                    handleBodyFetchForText(mimeMessage, partial, response);
                    return;
                case MIME:
                default:
                    addNil(partial, response);
                    return;
            }
        }

        // Check MIME type before invoking getContent() so single-part messages with unknown
        // charsets or transfer encodings do not fail BODY[1] / BODY[1.MIME] / BODY[2].
        if (isMimeTypeSafe(mimeMessage, "multipart/*")) {
            Object content = mimeMessage.getContent();
            if (content instanceof Multipart) {
                handleMultipartBodyFetch((Multipart) content, sectionSpec, partIndex, partial, response);
            } else {
                addNil(partial, response);
            }
            return;
        }

        // Non-multipart messages only have part 1 (RFC 3501 §6.4.5).
        if (sectionSpec.partNumbers[partIndex] != 1L) {
            addNil(partial, response);
            return;
        }

        boolean isLastPart = partIndex == sectionSpec.partNumbers.length - 1;
        if (isLastPart && sectionSpec.textType == SectionTextType.MIME) {
            byte[] bytes = extractHeaderBytes(mimeMessage);
            bytes = doPartial(partial, bytes, response);
            addLiteral(bytes, response);
        } else if (isMimeTypeSafe(mimeMessage, "message/rfc822")) {
            Object content = mimeMessage.getContent();
            if (content instanceof MimeMessage) {
                handleBodyFetch((MimeMessage) content, sectionSpec, partIndex + 1, partial, response);
            } else {
                addNil(partial, response);
            }
        } else if (isLastPart && sectionSpec.textType == SectionTextType.NONE) {
            // Return raw body octets in their original Content-Transfer-Encoding (RFC 3501 §7.4.2).
            handleBodyFetchForText(mimeMessage, partial, response);
        } else {
            // Non-multipart single-part messages have no nested parts or message/rfc822 sub-specifiers.
            addNil(partial, response);
        }
    }

    private void handleMultipartBodyFetch(Multipart mp,
                                          SectionSpec sectionSpec,
                                          int partIndex,
                                          Partial partial,
                                          StringBuilder response)
        throws IOException, MessagingException {
        Multipart container = mp;
        int idx = partIndex;

        while (idx < sectionSpec.partNumbers.length) {
            long partNumber = sectionSpec.partNumbers[idx];
            if (partNumber > container.getCount()) {
                addNil(partial, response);
                return;
            }
            BodyPart part = container.getBodyPart((int) (partNumber - 1));
            idx++;

            if (idx == sectionSpec.partNumbers.length) {
                if (sectionSpec.textType == SectionTextType.MIME) {
                    byte[] bytes = extractHeaderBytes(part);
                    bytes = doPartial(partial, bytes, response);
                    addLiteral(bytes, response);
                } else if (isMimeTypeSafe(part, "message/rfc822")) {
                    Object embedded = part.getContent();
                    if (embedded instanceof MimeMessage) {
                        handleBodyFetch((MimeMessage) embedded, sectionSpec, idx, partial, response);
                    } else {
                        addNil(partial, response);
                    }
                } else if (sectionSpec.textType == SectionTextType.NONE
                    || sectionSpec.textType == SectionTextType.TEXT) {
                    // Preserves BODY[<part>.TEXT] tolerance for non-rfc822 parts alongside BODY[<part>].
                    handleBodyFetchForText(part, partial, response);
                } else {
                    // Valid message/rfc822-only specifier (e.g. HEADER) on a non-rfc822 part.
                    addNil(partial, response);
                }
                return;
            }

            // More numeric part specifiers remain: descend into message/rfc822 or nested multipart/*.
            if (isMimeTypeSafe(part, "message/rfc822")) {
                Object embedded = part.getContent();
                if (embedded instanceof MimeMessage) {
                    handleBodyFetch((MimeMessage) embedded, sectionSpec, idx, partial, response);
                } else {
                    addNil(partial, response);
                }
                return;
            }
            Object subContent = isMimeTypeSafe(part, "multipart/*") ? part.getContent() : null;
            if (!(subContent instanceof Multipart)) {
                break;
            }
            container = (Multipart) subContent;
        }

        addNil(partial, response);
    }

    private static boolean isMimeTypeSafe(Part part, String mimeType) {
        try {
            return part.isMimeType(mimeType);
        } catch (MessagingException e) {
            return false;
        }
    }

    private void handleBodyFetchForText(Part part, Partial partial, StringBuilder response)
        throws IOException, MessagingException {
        byte[] bytes = extractBodyBytes(part);
        bytes = doPartial(partial, bytes, response);
        addLiteral(bytes, response);
    }

    private static byte[] extractBodyBytes(Part part) throws IOException, MessagingException {
        byte[] all = writePartToBytes(part);
        int headerEnd = findHeaderBodySeparator(all);
        if (headerEnd < 0) {
            return new byte[0];
        }
        return Arrays.copyOfRange(all, headerEnd, all.length);
    }

    private static byte[] extractHeaderBytes(Part part) throws IOException, MessagingException {
        if (part instanceof MimePart) {
            Charset charset = part instanceof MimeMessage
                ? headerCharset((MimeMessage) part)
                : Boolean.getBoolean("mail.mime.allowutf8")
                    ? StandardCharsets.UTF_8 : StandardCharsets.ISO_8859_1;
            return serializeHeaderLines(((MimePart) part).getAllHeaderLines(), charset);
        }
        byte[] all = writePartToBytes(part);
        int headerEnd = findHeaderBodySeparator(all);
        if (headerEnd >= 0) {
            // Includes the delimiting blank line (RFC 3501 §6.4.5 & §7.4.2)
            return Arrays.copyOf(all, headerEnd);
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream(all.length + 4);
        out.write(all);
        if (all.length >= 2 && all[all.length - 2] == '\r' && all[all.length - 1] == '\n') {
            out.write('\r');
            out.write('\n');
        } else {
            if (all.length > 0) {
                out.write('\r');
                out.write('\n');
            }
            out.write('\r');
            out.write('\n');
        }
        return out.toByteArray();
    }

    private static byte[] writePartToBytes(Part part) throws IOException, MessagingException {
        ByteArrayOutputStream bout = new ByteArrayOutputStream();
        part.writeTo(bout);
        return bout.toByteArray();
    }

    private static int findHeaderBodySeparator(byte[] bytes) {
        if (bytes.length >= 2 && bytes[0] == '\r' && bytes[1] == '\n') {
            return 2;
        }
        for (int i = 0; i <= bytes.length - 4; i++) {
            if (bytes[i] == '\r' && bytes[i + 1] == '\n' && bytes[i + 2] == '\r' && bytes[i + 3] == '\n') {
                return i + 4;
            }
        }
        return -1;
    }

    private void addNil(Partial partial, StringBuilder response) {
        if (null != partial) {
            response.append('<').append(partial.start).append('>').append(SP);
        }
        response.append("NIL");
    }

    private byte[] doPartial(Partial partial, byte[] bytes, StringBuilder response) {
        if (null != partial) {
            int len = partial.computeLength(bytes.length);
            int start = partial.computeStart(bytes.length);
            byte[] newBytes = new byte[len];
            System.arraycopy(bytes, start, newBytes, 0, len);
            bytes = newBytes;
            // RFC 3501: msg-att-static = "BODY" section ["<" number ">"] SP nstring
            response.append('<').append(partial.start).append('>').append(SP);
        }
        return bytes;
    }

    private void addLiteral(byte[] bytes, StringBuilder response) {
        response.append('{');
        response.append(bytes.length);
        response.append('}');
        response.append("\r\n");

        for (byte b : bytes) {
            // See https://github.com/greenmail-mail-test/greenmail/issues/257
            final char c = (char) (b & 0xFF);
            response.append(c);
        }
    }

    private void addHeaders(Enumeration<?> inum, Charset charset, StringBuilder response, Partial partial) {
        byte[] bytes = serializeHeaderLines(inum, charset);
        bytes = doPartial(partial, bytes, response);
        addLiteral(bytes, response);
    }

    private static byte[] serializeHeaderLines(Enumeration<?> inum, Charset charset) {
        StringBuilder buf = new StringBuilder();
        while (inum.hasMoreElements()) {
            String line = (String) inum.nextElement();
            buf.append(line).append("\r\n");
        }
        // RFC 3501 §6.4.5 & §7.4.2: header responses always include the delimiting blank line.
        buf.append("\r\n");
        return buf.toString().getBytes(charset);
    }

    /**
     * Matches Jakarta Mail's {@code MimeMessage.initConfiguration()} / {@code LineOutputStream}
     * charset selection so header lines are serialized with the same encoding used when
     * {@code MimeMessage} parsed them: UTF-8 when {@code mail.mime.allowutf8} is enabled,
     * and ISO-8859-1 (preserving raw 8-bit octets) otherwise.
     */
    private static Charset headerCharset(MimeMessage mimeMessage) {
        Session session = mimeMessage.getSession();
        Properties props = session != null ? session.getProperties() : System.getProperties();
        Object value = props.get("mail.mime.allowutf8");
        if (value == null) {
            value = props.getProperty("mail.mime.allowutf8");
        }
        boolean allowUtf8;
        if (value instanceof Boolean) {
            allowUtf8 = (Boolean) value;
        } else if (value instanceof String) {
            allowUtf8 = "true".equalsIgnoreCase((String) value);
        } else {
            allowUtf8 = false;
        }
        return allowUtf8 ? StandardCharsets.UTF_8 : StandardCharsets.ISO_8859_1;
    }

    private static String formatInternalDate(StoredMessage message) {
        String internalDate = message.getAttributes().getReceivedDateAsString();
        if (internalDate != null) {
            return internalDate;
        }
        Date receivedDate = message.getAttributes().getReceivedDate();
        if (receivedDate == null) {
            receivedDate = message.getReceivedDate();
        }
        return SimpleMessageAttributes.formatInternalDate(receivedDate != null ? receivedDate : new Date());
    }

    private enum SectionTextType {
        NONE,
        HEADER,
        HEADER_FIELDS,
        HEADER_FIELDS_NOT,
        TEXT,
        MIME
    }

    private static final class SectionSpec {
        private static final long[] EMPTY_PARTS = new long[0];
        static final SectionSpec EMPTY = new SectionSpec(EMPTY_PARTS, SectionTextType.NONE, null, "");
        static final SectionSpec HEADER = new SectionSpec(EMPTY_PARTS, SectionTextType.HEADER, null, "HEADER");
        static final SectionSpec TEXT = new SectionSpec(EMPTY_PARTS, SectionTextType.TEXT, null, "TEXT");

        final long[] partNumbers;
        final SectionTextType textType;
        final String[] headerFieldNames;
        final String canonicalWireSection;

        SectionSpec(long[] partNumbers,
                    SectionTextType textType,
                    String[] headerFieldNames,
                    String canonicalWireSection) {
            this.partNumbers = partNumbers;
            this.textType = textType;
            this.headerFieldNames = headerFieldNames;
            this.canonicalWireSection = canonicalWireSection;
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) {
                return true;
            }
            if (!(o instanceof SectionSpec)) {
                return false;
            }
            SectionSpec other = (SectionSpec) o;
            return Objects.equals(canonicalWireSection, other.canonicalWireSection);
        }

        @Override
        public int hashCode() {
            return Objects.hash(canonicalWireSection);
        }
    }

    private static class FetchCommandParser extends CommandParser {
        private final AtomCharValidator atomCharValidator = new AtomCharValidator();
        private final AstringCharValidator astringCharValidator = new AstringCharValidator();

        FetchRequest fetchRequest(ImapRequestLineReader request)
            throws ProtocolException {
            FetchRequest fetch = new FetchRequest();

            // RFC 3501 §9: "ALL" / "FULL" / "FAST" / fetch-att / "(" fetch-att *(SP fetch-att) ")"
            char next = request.nextWordChar();
            if ('(' == next) {
                consumeChar(request, '(');

                char nextInList = nextCharInLine(request);
                if (nextInList == ')') {
                    throw new ProtocolException("Empty fetch attribute list.");
                }
                if (nextInList == ' ') {
                    throw new ProtocolException("Unexpected leading space in fetch attribute list.");
                }
                while (true) {
                    addNextElement(request, fetch, false);
                    nextInList = nextCharInLine(request);
                    if (nextInList == ')') {
                        consumeChar(request, ')');
                        break;
                    }
                    if (nextInList != ' ') {
                        throw new ProtocolException(
                            "Expected space or ')' after fetch attribute, found: '" + nextInList + '\'');
                    }
                    consumeChar(request, ' ');
                    nextInList = nextCharInLine(request);
                    if (nextInList == ')') {
                        throw new ProtocolException("Unexpected trailing space in fetch attribute list.");
                    }
                    if (nextInList == ' ') {
                        throw new ProtocolException("Unexpected consecutive space in fetch attribute list.");
                    }
                }
            } else {
                // Single item (macros ALL, FAST, FULL are only valid unparenthesized per RFC 3501 §9)
                addNextElement(request, fetch, true);
            }

            return fetch;
        }

        private void addNextElement(ImapRequestLineReader command, FetchRequest fetch, boolean allowMacros)
            throws ProtocolException {
            char next = nextCharInLine(command);
            StringBuilder element = new StringBuilder();
            while (next != ' ' && next != '[' && next != ')' && !isCrOrLf(next)) {
                if (element.length() >= MAX_TOKEN_LENGTH) {
                    throw new ProtocolException(
                        "Fetch attribute exceeds maximum length of " + MAX_TOKEN_LENGTH + " characters");
                }
                element.append(next);
                command.consume();
                next = command.nextChar();
            }
            String name = element.toString();
            // Simple elements with no '[]' parameters.
            if (next == ' ' || next == ')' || isCrOrLf(next)) {
                if ("FAST".equalsIgnoreCase(name)) {
                    requireMacrosAllowed(allowMacros, name);
                    fetch.flags = true;
                    fetch.internalDate = true;
                    fetch.size = true;
                } else if ("FULL".equalsIgnoreCase(name)) {
                    requireMacrosAllowed(allowMacros, name);
                    fetch.flags = true;
                    fetch.internalDate = true;
                    fetch.size = true;
                    fetch.envelope = true;
                    fetch.body = true;
                } else if ("ALL".equalsIgnoreCase(name)) {
                    requireMacrosAllowed(allowMacros, name);
                    fetch.flags = true;
                    fetch.internalDate = true;
                    fetch.size = true;
                    fetch.envelope = true;
                } else if ("FLAGS".equalsIgnoreCase(name)) {
                    fetch.flags = true;
                } else if ("RFC822.SIZE".equalsIgnoreCase(name)) {
                    fetch.size = true;
                } else if ("ENVELOPE".equalsIgnoreCase(name)) {
                    fetch.envelope = true;
                } else if ("INTERNALDATE".equalsIgnoreCase(name)) {
                    fetch.internalDate = true;
                } else if ("BODY".equalsIgnoreCase(name)) {
                    fetch.body = true;
                } else if ("BODYSTRUCTURE".equalsIgnoreCase(name)) {
                    fetch.bodyStructure = true;
                } else if ("UID".equalsIgnoreCase(name)) {
                    fetch.uid = true;
                } else if ("RFC822".equalsIgnoreCase(name)) {
                    fetch.add(new BodyFetchElement("RFC822", SectionSpec.EMPTY), false);
                } else if ("RFC822.HEADER".equalsIgnoreCase(name)) {
                    fetch.add(new BodyFetchElement("RFC822.HEADER", SectionSpec.HEADER), true);
                } else if ("RFC822.TEXT".equalsIgnoreCase(name)) {
                    fetch.add(new BodyFetchElement("RFC822.TEXT", SectionSpec.TEXT), false);
                } else {
                    throw new ProtocolException("Invalid fetch attribute: " + name);
                }
            } else {
                boolean peek;
                if ("BODY".equalsIgnoreCase(name)) {
                    peek = false;
                } else if ("BODY.PEEK".equalsIgnoreCase(name)) {
                    peek = true;
                } else {
                    throw new ProtocolException("Invalid fetch attribute: " + name + "[]");
                }

                SectionSpec sectionSpec = parseSection(command);

                Partial partial = null;
                next = command.nextChar(); // Can be end of line if single option
                if ('<' == next) { // Partial eg <2000> or <0.1000>
                    partial = parsePartial(command);
                }

                fetch.add(new BodyFetchElement("BODY[" + sectionSpec.canonicalWireSection + ']', sectionSpec, partial),
                    peek);
            }
        }

        /**
         * Parses an RFC 3501 §9 {@code section}:
         * <pre>
         * section         = "[" [section-spec] "]"
         * section-spec    = section-msgtext / (section-part ["." section-text])
         * section-msgtext = "HEADER" / "HEADER.FIELDS" [".NOT"] SP header-list / "TEXT"
         * section-part    = nz-number *("." nz-number)
         * section-text    = section-msgtext / "MIME"
         * header-list     = "(" header-fld-name *(SP header-fld-name) ")"
         * header-fld-name = astring
         * </pre>
         */
        private SectionSpec parseSection(ImapRequestLineReader command) throws ProtocolException {
            consumeChar(command, '[');

            char next = nextCharInLine(command);
            if (next == ']') {
                command.consume();
                return SectionSpec.EMPTY;
            }

            int sectionChars = 0;
            List<Long> partNumbers = new ArrayList<>();
            boolean expectSectionText = false;

            if (isAsciiDigit(next)) {
                while (true) {
                    String digits = consumeSectionDigits(command, sectionChars);
                    sectionChars += digits.length();
                    long partNumber = parseNonZeroUint32(digits, "part number");
                    partNumbers.add(partNumber);

                    next = nextCharInLine(command);
                    if (next == '.') {
                        sectionChars = incrementSectionLength(sectionChars, 1);
                        command.consume();
                        next = nextCharInLine(command);
                        if (!isAsciiDigit(next)) {
                            expectSectionText = true;
                            break;
                        }
                    } else {
                        break;
                    }
                }
            } else {
                expectSectionText = true;
            }

            SectionTextType textType = SectionTextType.NONE;
            String[] headerFieldNames = null;
            if (expectSectionText) {
                StringBuilder keywordBuf = new StringBuilder();
                next = nextCharInLine(command);
                while (next != ' ' && next != ']') {
                    sectionChars = incrementSectionLength(sectionChars, 1);
                    keywordBuf.append(next);
                    command.consume();
                    next = nextCharInLine(command);
                }
                String keyword = keywordBuf.toString();
                if ("HEADER".equalsIgnoreCase(keyword)) {
                    textType = SectionTextType.HEADER;
                } else if ("TEXT".equalsIgnoreCase(keyword)) {
                    textType = SectionTextType.TEXT;
                } else if ("MIME".equalsIgnoreCase(keyword)) {
                    if (partNumbers.isEmpty()) {
                        throw new ProtocolException("MIME section specifier requires a part number.");
                    }
                    textType = SectionTextType.MIME;
                } else if (SECTION_HEADER_FIELDS.equalsIgnoreCase(keyword)) {
                    textType = SectionTextType.HEADER_FIELDS;
                    headerFieldNames = parseHeaderList(command, sectionChars);
                } else if (SECTION_HEADER_FIELDS_NOT.equalsIgnoreCase(keyword)) {
                    textType = SectionTextType.HEADER_FIELDS_NOT;
                    headerFieldNames = parseHeaderList(command, sectionChars);
                } else {
                    throw new ProtocolException("Invalid body section specifier: " + keyword);
                }
            }

            next = nextCharInLine(command);
            if (next != ']') {
                throw new ProtocolException(
                    "Expected ']' at end of body section specifier, found: '" + next + '\'');
            }
            command.consume();

            return buildSectionSpec(partNumbers, textType, headerFieldNames);
        }

        private String[] parseHeaderList(ImapRequestLineReader command, int initialSectionChars)
            throws ProtocolException {
            int sectionChars = initialSectionChars;
            char next = nextCharInLine(command);
            if (next != ' ') {
                throw new ProtocolException("Expected space before header field list, found: '" + next + '\'');
            }
            sectionChars = incrementSectionLength(sectionChars, 1);
            command.consume();

            next = nextCharInLine(command);
            if (next != '(') {
                throw new ProtocolException("Expected '(' in header field list, found: '" + next + '\'');
            }
            sectionChars = incrementSectionLength(sectionChars, 1);
            command.consume();

            next = nextCharInLine(command);
            if (next == ')') {
                throw new ProtocolException("Empty header field list in section specifier.");
            }
            if (next == ' ') {
                throw new ProtocolException("Unexpected leading space in header field list.");
            }

            List<String> headerNames = new ArrayList<>();
            while (true) {
                next = nextCharInLine(command);
                String fieldName;
                if (next == '"') {
                    fieldName = consumeQuoted(command);
                    if (fieldName.isEmpty()) {
                        throw new ProtocolException("Empty header field name in section specifier.");
                    }
                    sectionChars = incrementSectionLength(sectionChars, fieldName.length());
                } else if (next == '{') {
                    int remainingBudget = Math.max(0, MAX_TOKEN_LENGTH - sectionChars);
                    LiteralHeader header = parseLiteralHeader(command, remainingBudget);
                    if (header.size == 0) {
                        if (!header.synchronizedLiteral) {
                            discardLiteralPayload(command, header);
                        }
                        throw new ProtocolException("Empty header field name in section specifier.");
                    }
                    byte[] payload = readLiteralPayload(command, header);
                    fieldName = new String(payload, EncodingUtil.CHARSET_EIGHT_BIT_ENCODING);
                    if (fieldName.indexOf('\0') >= 0) {
                        throw new ProtocolException("Invalid character in header field name: NUL is not allowed.");
                    }
                    sectionChars = incrementSectionLength(sectionChars, fieldName.length());
                } else {
                    StringBuilder atom = new StringBuilder();
                    while (next != ' ' && next != ')') {
                        if (!astringCharValidator.isValid(next)) {
                            throw new ProtocolException("Invalid character '" + next + "' in header field name.");
                        }
                        sectionChars = incrementSectionLength(sectionChars, 1);
                        atom.append(next);
                        command.consume();
                        next = nextCharInLine(command);
                    }
                    if (atom.length() == 0) {
                        throw new ProtocolException("Empty header field name in section specifier.");
                    }
                    fieldName = atom.toString();
                }

                headerNames.add(fieldName);

                next = nextCharInLine(command);
                if (next == ')') {
                    command.consume();
                    break;
                }
                if (next != ' ') {
                    throw new ProtocolException(
                        "Expected space or ')' in header field list, found: '" + next + '\'');
                }
                sectionChars = incrementSectionLength(sectionChars, 1);
                command.consume();

                next = nextCharInLine(command);
                if (next == ')') {
                    throw new ProtocolException("Unexpected trailing space in header field list.");
                }
                if (next == ' ') {
                    throw new ProtocolException("Unexpected consecutive space in header field list.");
                }
            }

            return headerNames.toArray(new String[0]);
        }

        private SectionSpec buildSectionSpec(List<Long> partNumberList,
                                             SectionTextType textType,
                                             String[] headerFieldNames) {
            if (partNumberList.isEmpty()) {
                if (textType == SectionTextType.HEADER) {
                    return SectionSpec.HEADER;
                }
                if (textType == SectionTextType.TEXT) {
                    return SectionSpec.TEXT;
                }
            }

            long[] parts = new long[partNumberList.size()];
            StringBuilder canonical = new StringBuilder();
            for (int i = 0; i < parts.length; i++) {
                parts[i] = partNumberList.get(i);
                if (i > 0) {
                    canonical.append('.');
                }
                canonical.append(parts[i]);
            }

            if (textType != SectionTextType.NONE) {
                if (parts.length > 0) {
                    canonical.append('.');
                }
                switch (textType) {
                    case HEADER:
                        canonical.append("HEADER");
                        break;
                    case TEXT:
                        canonical.append("TEXT");
                        break;
                    case MIME:
                        canonical.append("MIME");
                        break;
                    case HEADER_FIELDS:
                        canonical.append(SECTION_HEADER_FIELDS);
                        appendFormattedHeaderList(headerFieldNames, canonical);
                        break;
                    case HEADER_FIELDS_NOT:
                        canonical.append(SECTION_HEADER_FIELDS_NOT);
                        appendFormattedHeaderList(headerFieldNames, canonical);
                        break;
                    case NONE:
                    default:
                        break;
                }
            }

            return new SectionSpec(parts, textType, headerFieldNames, canonical.toString());
        }

        private void appendFormattedHeaderList(String[] headerFieldNames, StringBuilder out) {
            out.append(" (");
            for (int i = 0; i < headerFieldNames.length; i++) {
                if (i > 0) {
                    out.append(' ');
                }
                appendFormattedHeaderFieldName(headerFieldNames[i], out);
            }
            out.append(')');
        }

        private void appendFormattedHeaderFieldName(String name, StringBuilder out) {
            if (isWireAtom(name)) {
                out.append(name);
            } else if (isWireQuotedSafe(name)) {
                out.append('"').append(escapeQuotedSpecials(name)).append('"');
            } else {
                // Literal framing keeps 8-bit octets RFC-3501-valid and prevents CR/LF line injection.
                byte[] bytes = name.getBytes(EncodingUtil.CHARSET_EIGHT_BIT_ENCODING);
                out.append('{').append(bytes.length).append("}\r\n").append(name);
            }
        }

        private static boolean isWireQuotedSafe(String value) {
            for (int i = 0; i < value.length(); i++) {
                char c = value.charAt(i);
                if (c < 0x01 || c > 0x7f || c == '\r' || c == '\n') {
                    return false;
                }
            }
            return true;
        }

        private boolean isWireAtom(String value) {
            if (value.isEmpty()) {
                return false;
            }
            for (int i = 0; i < value.length(); i++) {
                if (!atomCharValidator.isValid(value.charAt(i))) {
                    return false;
                }
            }
            return true;
        }

        private int incrementSectionLength(int currentLength, int delta) throws ProtocolException {
            int updated = currentLength + delta;
            if (updated > MAX_TOKEN_LENGTH) {
                throw new ProtocolException(
                    "Fetch section specifier exceeds maximum length of " + MAX_TOKEN_LENGTH + " characters");
            }
            return updated;
        }

        private String consumeSectionDigits(ImapRequestLineReader command, int sectionChars)
            throws ProtocolException {
            StringBuilder digits = new StringBuilder();
            int len = sectionChars;
            char next = command.nextChar();
            while (isAsciiDigit(next)) {
                len = incrementSectionLength(len, 1);
                digits.append(next);
                command.consume();
                next = command.nextChar();
            }
            return digits.toString();
        }

        private String consumeAsciiDigits(ImapRequestLineReader command) throws ProtocolException {
            StringBuilder digits = new StringBuilder();
            char next = command.nextChar();
            while (isAsciiDigit(next)) {
                if (digits.length() >= MAX_TOKEN_LENGTH) {
                    throw new ProtocolException("Number exceeds maximum length of " + MAX_TOKEN_LENGTH + " characters");
                }
                digits.append(next);
                command.consume();
                next = command.nextChar();
            }
            return digits.toString();
        }

        private static long parseNonZeroUint32(String digits, String description) throws ProtocolException {
            if (digits.isEmpty() || digits.charAt(0) == '0') {
                throw new ProtocolException("Invalid " + description + " '" + digits
                    + "': zero and leading zeros are not permitted.");
            }
            return parseUnsigned32BitNumber(digits);
        }

        private static boolean isAsciiDigit(char c) {
            return c >= '0' && c <= '9';
        }

        private void requireMacrosAllowed(boolean allowMacros, String macroName) throws ProtocolException {
            if (!allowMacros) {
                throw new ProtocolException("Fetch macro not allowed in parenthesized list: " + macroName);
            }
        }

        private Partial parsePartial(ImapRequestLineReader command) throws ProtocolException {
            consumeChar(command, '<');
            // RFC 3501 §9: "<" number "." nz-number ">"
            // GreenMail also intentionally accepts "<" nz-number ">" as shorthand for "<0.nz-number>"
            // for backward compatibility (see FetchBodySectionProtocolTest#testFetchSpaceBeforeSize).
            String firstDigits = consumeAsciiDigits(command);
            if (firstDigits.isEmpty()) {
                throw new ProtocolException("Missing number in partial fetch specifier.");
            }
            char next = nextCharInLine(command);
            long start;
            long size;
            if (next == '.') {
                command.consume();
                start = parseUnsigned32BitNumber(firstDigits);
                String sizeDigits = consumeAsciiDigits(command);
                size = parseNonZeroUint32(sizeDigits, "partial octet count");
                next = nextCharInLine(command);
            } else {
                start = 0;
                size = parseNonZeroUint32(firstDigits, "partial octet count");
            }
            if (next != '>') {
                throw new ProtocolException(
                    "Expected '>' at end of partial fetch specifier, found: '" + next + '\'');
            }
            command.consume();
            return Partial.as(start, size);
        }

        private char nextCharInLine(ImapRequestLineReader request)
            throws ProtocolException {
            char next = request.nextChar();
            if (isCrOrLf(next)) {
                throw new ProtocolException("Unexpected end of line (CR or LF).");
            }
            return next;
        }

    }

    private static class FetchRequest {
        boolean flags;
        boolean uid;
        boolean internalDate;
        boolean size;
        boolean envelope;
        boolean body;
        boolean bodyStructure;

        private boolean setSeen = false;

        private final Set<BodyFetchElement> bodyElements = new LinkedHashSet<>();

        public Collection<BodyFetchElement> getBodyElements() {
            return bodyElements;
        }

        public boolean isSetSeen() {
            return setSeen;
        }

        public void add(BodyFetchElement element, boolean peek) {
            if (!peek) {
                setSeen = true;
            }
            bodyElements.add(element);
        }
    }

    /**
     * See <a href="https://www.rfc-editor.org/rfc/rfc3501#page-55">rfc3501#page-55 : partial</a>
     */
    private static class Partial {
        // RFC 3501 §9: number / nz-number are unsigned 32-bit integers (0..4294967295)
        private static final long MAX_UINT32 = 0xFFFFFFFFL;

        final long start;
        final long size;

        private Partial(long start, long size) {
            this.start = start;
            this.size = size;
        }

        int computeLength(final int contentSize) {
            final int effectiveStart = computeStart(contentSize);
            return (int) Math.min(size, (long) contentSize - effectiveStart);
        }

        int computeStart(final int contentSize) {
            return (int) Math.min(start, contentSize);
        }

        public static Partial as(long start, long size) throws ProtocolException {
            if (start < 0 || start > MAX_UINT32) {
                throw new ProtocolException("Invalid partial start octet: " + start);
            }
            if (size <= 0 || size > MAX_UINT32) {
                throw new ProtocolException("Invalid partial octet count: " + size);
            }
            return new Partial(start, size);
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) {
                return true;
            }
            if (!(o instanceof Partial)) {
                return false;
            }
            Partial other = (Partial) o;
            return start == other.start && size == other.size;
        }

        @Override
        public int hashCode() {
            return Objects.hash(start, size);
        }
    }

    private static class BodyFetchElement {
        private final String name;
        private final SectionSpec sectionSpec;
        private final Partial partial;

        public BodyFetchElement(String name, SectionSpec sectionSpec) {
            this(name, sectionSpec, null);
        }

        public BodyFetchElement(String name, SectionSpec sectionSpec, Partial partial) {
            this.name = name;
            this.sectionSpec = sectionSpec;
            this.partial = partial;
        }

        public SectionSpec getSectionSpec() {
            return this.sectionSpec;
        }

        public String getResponseName() {
            return this.name;
        }

        public Partial getPartial() {
            return partial;
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) {
                return true;
            }
            if (!(o instanceof BodyFetchElement)) {
                return false;
            }
            BodyFetchElement other = (BodyFetchElement) o;
            return Objects.equals(name, other.name)
                && Objects.equals(sectionSpec, other.sectionSpec)
                && Objects.equals(partial, other.partial);
        }

        @Override
        public int hashCode() {
            return Objects.hash(name, sectionSpec, partial);
        }
    }

}

/*
6.4.5.  FETCH Command

   Arguments:  message set
               message data item names

   Responses:  untagged responses: FETCH

   Result:     OK - fetch completed
               NO - fetch error: can't fetch that data
               BAD - command unknown or arguments invalid

      The FETCH command retrieves data associated with a message in the
      mailbox.  The data items to be fetched can be either a single atom
      or a parenthesized list.

      The currently defined data items that can be fetched are:

      ALL            Macro equivalent to: (FLAGS INTERNALDATE
                     RFC822.SIZE ENVELOPE)

      BODY           Non-extensible form of BODYSTRUCTURE.

      BODY[<section>]<<partial>>
                     The text of a particular body section.  The section
                     specification is a set of zero or more part
                     specifiers delimited by periods.  A part specifier
                     is either a part number or one of the following:
                     HEADER, HEADER.FIELDS, HEADER.FIELDS.NOT, MIME, and
                     TEXT.  An empty section specification refers to the
                     entire message, including the header.

                     Every message has at least one part number.
                     Non-[MIME-IMB] messages, and non-multipart
                     [MIME-IMB] messages with no encapsulated message,
                     only have a part 1.

                     Multipart messages are assigned consecutive part
                     numbers, as they occur in the message.  If a
                     particular part is of type message or multipart,
                     its parts MUST be indicated by a period followed by
                     the part number within that nested multipart part.

                     A part of type MESSAGE/RFC822 also has nested part
                     numbers, referring to parts of the MESSAGE part's
                     body.

                     The HEADER, HEADER.FIELDS, HEADER.FIELDS.NOT, and
                     TEXT part specifiers can be the sole part specifier
                     or can be prefixed by one or more numeric part
                     specifiers, provided that the numeric part
                     specifier refers to a part of type MESSAGE/RFC822.
                     The MIME part specifier MUST be prefixed by one or
                     more numeric part specifiers.

                     The HEADER, HEADER.FIELDS, and HEADER.FIELDS.NOT
                     part specifiers refer to the [RFC-822] header of
                     the message or of an encapsulated [MIME-IMT]
                     MESSAGE/RFC822 message.  HEADER.FIELDS and
                     HEADER.FIELDS.NOT are followed by a list of
                     field-name (as defined in [RFC-822]) names, and
                     return a subset of the header.  The subset returned
                     by HEADER.FIELDS contains only those header fields
                     with a field-name that matches one of the names in
                     the list; similarly, the subset returned by
                     HEADER.FIELDS.NOT contains only the header fields
                     with a non-matching field-name.  The field-matching
                     is case-insensitive but otherwise exact.  In all
                     cases, the delimiting blank line between the header
                     and the body is always included.

                     The MIME part specifier refers to the [MIME-IMB]
                     header for this part.

                     The TEXT part specifier refers to the text body of
                     the message, omitting the [RFC-822] header.


                       Here is an example of a complex message
                       with some of its part specifiers:

                        HEADER     ([RFC-822] header of the message)
                        TEXT       MULTIPART/MIXED
                        1          TEXT/PLAIN
                        2          APPLICATION/OCTET-STREAM
                        3          MESSAGE/RFC822
                        3.HEADER   ([RFC-822] header of the message)
                        3.TEXT     ([RFC-822] text body of the message)
                        3.1        TEXT/PLAIN
                        3.2        APPLICATION/OCTET-STREAM
                        4          MULTIPART/MIXED
                        4.1        IMAGE/GIF
                        4.1.MIME   ([MIME-IMB] header for the IMAGE/GIF)
                        4.2        MESSAGE/RFC822
                        4.2.HEADER ([RFC-822] header of the message)
                        4.2.TEXT   ([RFC-822] text body of the message)
                        4.2.1      TEXT/PLAIN
                        4.2.2      MULTIPART/ALTERNATIVE
                        4.2.2.1    TEXT/PLAIN
                        4.2.2.2    TEXT/RICHTEXT


                     It is possible to fetch a substring of the
                     designated text.  This is done by appending an open
                     angle bracket ("<"), the octet position of the
                     first desired octet, a period, the maximum number
                     of octets desired, and a close angle bracket (">")
                     to the part specifier.  If the starting octet is
                     beyond the end of the text, an empty string is
                     returned.

                     Any partial fetch that attempts to read beyond the
                     end of the text is truncated as appropriate.  A
                     partial fetch that starts at octet 0 is returned as
                     a partial fetch, even if this truncation happened.

                          Note: this means that BODY[]<0.2048> of a
                          1500-octet message will return BODY[]<0>
                          with a literal of size 1500, not BODY[].

                          Note: a substring fetch of a
                          HEADER.FIELDS or HEADER.FIELDS.NOT part
                          specifier is calculated after subsetting
                          the header.


                     The \Seen flag is implicitly set; if this causes
                     the flags to change they SHOULD be included as part
                     of the FETCH responses.

      BODY.PEEK[<section>]<<partial>>
                     An alternate form of BODY[<section>] that does not
                     implicitly set the \Seen flag.

      BODYSTRUCTURE  The [MIME-IMB] body structure of the message.  This
                     is computed by the server by parsing the [MIME-IMB]
                     header fields in the [RFC-822] header and
                     [MIME-IMB] headers.

      ENVELOPE       The envelope structure of the message.  This is
                     computed by the server by parsing the [RFC-822]
                     header into the component parts, defaulting various
                     fields as necessary.

      FAST           Macro equivalent to: (FLAGS INTERNALDATE
                     RFC822.SIZE)

      FLAGS          The flags that are set for this message.

      FULL           Macro equivalent to: (FLAGS INTERNALDATE
                     RFC822.SIZE ENVELOPE BODY)

      INTERNALDATE   The internal date of the message.

      RFC822         Functionally equivalent to BODY[], differing in the
                     syntax of the resulting untagged FETCH data (RFC822
                     is returned).

      RFC822.HEADER  Functionally equivalent to BODY.PEEK[HEADER],
                     differing in the syntax of the resulting untagged
                     FETCH data (RFC822.HEADER is returned).

      RFC822.SIZE    The [RFC-822] size of the message.

      RFC822.TEXT    Functionally equivalent to BODY[TEXT], differing in
                     the syntax of the resulting untagged FETCH data
                     (RFC822.TEXT is returned).

      UID            The unique identifier for the message.

   Example:    C: A654 FETCH 2:4 (FLAGS BODY[HEADER.FIELDS (DATE FROM)])
               S: * 2 FETCH ....
               S: * 3 FETCH ....
               S: * 4 FETCH ....
               S: A654 OK FETCH completed


7.4.2.  FETCH Response

   Contents:   message data

      The FETCH response returns data about a message to the client.
      The data are pairs of data item names and their values in
      parentheses.  This response occurs as the result of a FETCH or
      STORE command, as well as by unilateral server decision (e.g. flag
      updates).

      The current data items are:

      BODY           A form of BODYSTRUCTURE without extension data.

      BODY[<section>]<<origin_octet>>
                     A string expressing the body contents of the
                     specified section.  The string SHOULD be
                     interpreted by the client according to the content
                     transfer encoding, body type, and subtype.

                     If the origin octet is specified, this string is a
                     substring of the entire body contents, starting at
                     that origin octet.  This means that BODY[]<0> MAY
                     be truncated, but BODY[] is NEVER truncated.

                     8-bit textual data is permitted if a [CHARSET]
                     identifier is part of the body parameter
                     parenthesized list for this section.  Note that
                     headers (part specifiers HEADER or MIME, or the
                     header portion of a MESSAGE/RFC822 part), MUST be
                     7-bit; 8-bit characters are not permitted in
                     headers.  Note also that the blank line at the end
                     of the header is always included in header data.

                     Non-textual data such as binary data MUST be
                     transfer encoded into a textual form such as BASE64
                     prior to being sent to the client.  To derive the
                     original binary data, the client MUST decode the
                     transfer encoded string.

      BODYSTRUCTURE  A parenthesized list that describes the [MIME-IMB]
                     body structure of a message.  This is computed by
                     the server by parsing the [MIME-IMB] header fields,
                     defaulting various fields as necessary.

                     For example, a simple text message of 48 lines and
                     2279 octets can have a body structure of: ("TEXT"
                     "PLAIN" ("CHARSET" "US-ASCII") NIL NIL "7BIT" 2279
                     48)

                     Multiple parts are indicated by parenthesis
                     nesting.  Instead of a body type as the first
                     element of the parenthesized list there is a nested
                     body.  The second element of the parenthesized list
                     is the multipart subtype (mixed, digest, parallel,
                     alternative, etc.).

                     For example, a two part message consisting of a
                     text and a BASE645-encoded text attachment can have
                     a body structure of: (("TEXT" "PLAIN" ("CHARSET"
                     "US-ASCII") NIL NIL "7BIT" 1152 23)("TEXT" "PLAIN"
                     ("CHARSET" "US-ASCII" "NAME" "cc.diff")
                     "<960723163407.20117h@cac.washington.edu>"
                     "Compiler diff" "BASE64" 4554 73) "MIXED"))

                     Extension data follows the multipart subtype.
                     Extension data is never returned with the BODY
                     fetch, but can be returned with a BODYSTRUCTURE
                     fetch.  Extension data, if present, MUST be in the
                     defined order.

                     The extension data of a multipart body part are in
                     the following order:

                     body parameter parenthesized list
                        A parenthesized list of attribute/value pairs
                        [e.g. ("foo" "bar" "baz" "rag") where "bar" is
                        the value of "foo" and "rag" is the value of
                        "baz"] as defined in [MIME-IMB].

                     body disposition
                        A parenthesized list, consisting of a
                        disposition type string followed by a
                        parenthesized list of disposition
                        attribute/value pairs.  The disposition type and
                        attribute names will be defined in a future
                        standards-track revision to [DISPOSITION].

                     body language
                        A string or parenthesized list giving the body
                        language value as defined in [LANGUAGE-TAGS].

                     Any following extension data are not yet defined in
                     this version of the protocol.  Such extension data
                     can consist of zero or more NILs, strings, numbers,
                     or potentially nested parenthesized lists of such
                     data.  Client implementations that do a
                     BODYSTRUCTURE fetch MUST be prepared to accept such
                     extension data.  Server implementations MUST NOT
                     send such extension data until it has been defined
                     by a revision of this protocol.

                     The basic fields of a non-multipart body part are
                     in the following order:

                     body type
                        A string giving the content media type name as
                        defined in [MIME-IMB].

                     body subtype
                        A string giving the content subtype name as
                        defined in [MIME-IMB].

                     body parameter parenthesized list
                        A parenthesized list of attribute/value pairs
                        [e.g. ("foo" "bar" "baz" "rag") where "bar" is
                        the value of "foo" and "rag" is the value of
                        "baz"] as defined in [MIME-IMB].

                     body id
                        A string giving the content id as defined in
                        [MIME-IMB].

                     body description
                        A string giving the content description as
                        defined in [MIME-IMB].

                     body encoding
                        A string giving the content transfer encoding as
                        defined in [MIME-IMB].

                     body size
                        A number giving the size of the body in octets.
                        Note that this size is the size in its transfer
                        encoding and not the resulting size after any
                        decoding.

                     A body type of type MESSAGE and subtype RFC822
                     contains, immediately after the basic fields, the
                     envelope structure, body structure, and size in
                     text lines of the encapsulated message.

                     A body type of type TEXT contains, immediately
                     after the basic fields, the size of the body in
                     text lines.  Note that this size is the size in its
                     content transfer encoding and not the resulting
                     size after any decoding.

                     Extension data follows the basic fields and the
                     type-specific fields listed above.  Extension data
                     is never returned with the BODY fetch, but can be
                     returned with a BODYSTRUCTURE fetch.  Extension
                     data, if present, MUST be in the defined order.

                     The extension data of a non-multipart body part are
                     in the following order:

                     body MD5
                        A string giving the body MD5 value as defined in
                        [MD5].

                     body disposition
                        A parenthesized list with the same content and
                        function as the body disposition for a multipart
                        body part.

                     body language
                        A string or parenthesized list giving the body
                        language value as defined in [LANGUAGE-TAGS].

                     Any following extension data are not yet defined in
                     this version of the protocol, and would be as
                     described above under multipart extension data.

      ENVELOPE       A parenthesized list that describes the envelope
                     structure of a message.  This is computed by the
                     server by parsing the [RFC-822] header into the
                     component parts, defaulting various fields as
                     necessary.

                     The fields of the envelope structure are in the
                     following order: date, subject, from, sender,
                     reply-to, to, cc, bcc, in-reply-to, and message-id.
                     The date, subject, in-reply-to, and message-id
                     fields are strings.  The from, sender, reply-to,
                     to, cc, and bcc fields are parenthesized lists of
                     address structures.

                     An address structure is a parenthesized list that
                     describes an electronic mail address.  The fields
                     of an address structure are in the following order:
                     personal name, [SMTP] at-domain-list (source
                     route), mailbox name, and host name.

                     [RFC-822] group syntax is indicated by a special
                     form of address structure in which the host name
                     field is NIL.  If the mailbox name field is also
                     NIL, this is an end of group marker (semicolon in
                     RFC 822 syntax).  If the mailbox name field is
                     non-NIL, this is a start of group marker, and the
                     mailbox name field holds the group name phrase.

                     Any field of an envelope or address structure that
                     is not applicable is presented as NIL.  Note that
                     the server MUST default the reply-to and sender
                     fields from the from field; a client is not
                     expected to know to do this.

      FLAGS          A parenthesized list of flags that are set for this
                     message.

      INTERNALDATE   A string representing the internal date of the
                     message.

      RFC822         Equivalent to BODY[].

      RFC822.HEADER  Equivalent to BODY.PEEK[HEADER].

      RFC822.SIZE    A number expressing the [RFC-822] size of the
                     message.

      RFC822.TEXT    Equivalent to BODY[TEXT].

      UID            A number expressing the unique identifier of the
                     message.


   Example:    S: * 23 FETCH (FLAGS (\Seen) RFC822.SIZE 44827)

*/
