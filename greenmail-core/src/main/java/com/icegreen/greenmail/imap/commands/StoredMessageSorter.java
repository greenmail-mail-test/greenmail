package com.icegreen.greenmail.imap.commands;

import com.icegreen.greenmail.store.MailMessageAttributes;
import com.icegreen.greenmail.store.StoredMessage;

import jakarta.mail.MessagingException;
import jakarta.mail.internet.AddressException;
import jakarta.mail.internet.InternetAddress;
import jakarta.mail.internet.MimeUtility;
import java.util.Comparator;
import java.util.Date;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Sorts {@link StoredMessage} instances according to
 * <a href="https://www.rfc-editor.org/rfc/rfc5256#section-2.1">RFC 5256 §2.1</a> and
 * <a href="https://www.rfc-editor.org/rfc/rfc5256#section-2.2">§2.2</a>.
 * <p>
 * Created on 10/03/2016.
 *
 * @author Reda.Housni-Alaoui
 */
class StoredMessageSorter implements Comparator<StoredMessage> {

    private static final Pattern WHITESPACE_NORMALIZE = Pattern.compile("[\\t\\r\\n ]+");
    private static final Pattern LEADER_PATTERN =
        Pattern.compile("^(?:\\[[^\\[\\]]*\\] *)*(?:re|fwd|fw) *(?:\\[[^\\[\\]]*\\] *)?:", Pattern.CASE_INSENSITIVE);
    private static final Pattern BLOB_PATTERN =
        Pattern.compile("^\\[[^\\[\\]]*\\] *");

    private final SortTerm sortTerm;

    StoredMessageSorter(SortTerm sortTerm) {
        this.sortTerm = sortTerm;
    }

    @Override
    public int compare(StoredMessage m1, StoredMessage m2) {
        boolean reverse = false;
        for (SortKey sortKey : sortTerm.getSortCriteria()) {
            if (sortKey == SortKey.REVERSE) {
                reverse = true;
                continue;
            }
            int compareResult = reverse ? compareByKey(sortKey, m2, m1) : compareByKey(sortKey, m1, m2);
            reverse = false;
            if (compareResult != 0) {
                return compareResult;
            }
        }
        // RFC 5256 §2.2: Tie-breaking order is always ascending MSN / UID (never reversed).
        return Long.compare(m1.getUid(), m2.getUid());
    }

    private static int compareByKey(SortKey sortKey, StoredMessage m1, StoredMessage m2) {
        switch (sortKey) {
            case ARRIVAL:
                return compareDates(m1.getReceivedDate(), m2.getReceivedDate());
            case CC:
                return getFirstAddrMailbox(m1, "Cc").compareTo(getFirstAddrMailbox(m2, "Cc"));
            case DATE:
                return compareDates(getEffectiveSentDate(m1), getEffectiveSentDate(m2));
            case FROM:
                return getFirstAddrMailbox(m1, "From").compareTo(getFirstAddrMailbox(m2, "From"));
            case SIZE:
                return Integer.compare(getMessageSize(m1), getMessageSize(m2));
            case SUBJECT:
                return getNormalizedBaseSubject(m1).compareTo(getNormalizedBaseSubject(m2));
            case TO:
                return getFirstAddrMailbox(m1, "To").compareTo(getFirstAddrMailbox(m2, "To"));
            default:
                return 0;
        }
    }

    private static int compareDates(Date d1, Date d2) {
        if (d1 == d2) {
            return 0;
        }
        if (d1 == null) {
            return -1;
        }
        if (d2 == null) {
            return 1;
        }
        return d1.compareTo(d2);
    }

    /**
     * Returns the sent date from the RFC 5322 {@code Date} header, falling back to
     * {@code INTERNALDATE} ({@link StoredMessage#getReceivedDate()}) when the header is missing
     * or cannot be parsed (RFC 5256 §2.2).
     */
    private static Date getEffectiveSentDate(StoredMessage message) {
        try {
            Date sentDate = message.getMimeMessage().getSentDate();
            if (sentDate != null) {
                return sentDate;
            }
        } catch (MessagingException ignored) {
            // Fall back to arrival/internal date per RFC 5256 §2.2.
        }
        return message.getReceivedDate();
    }

    private static int getMessageSize(StoredMessage message) {
        MailMessageAttributes attributes = message.getAttributes();
        return attributes != null ? attributes.getSize() : 0;
    }

    /**
     * Extracts the case-folded IMAP ENVELOPE {@code addr-mailbox} of the first address in
     * {@code headerName} (RFC 5256 §2.2). Missing, empty, or unparseable headers yield {@code ""}.
     * Reads {@code headerName} directly so {@code From} does not fall back to {@code Sender}.
     */
    private static String getFirstAddrMailbox(StoredMessage message, String headerName) {
        String[] headers;
        try {
            headers = message.getMimeMessage().getHeader(headerName);
        } catch (MessagingException e) {
            return "";
        }
        if (headers == null || headers.length == 0) {
            return "";
        }
        for (String header : headers) {
            if (header == null || header.trim().isEmpty()) {
                continue;
            }
            InternetAddress[] addresses;
            try {
                addresses = InternetAddress.parseHeader(MimeUtility.unfold(header), true);
            } catch (AddressException e) {
                continue;
            }
            if (addresses.length > 0) {
                return extractAddrMailbox(addresses[0]).toLowerCase(Locale.ROOT);
            }
        }
        return "";
    }

    private static String extractAddrMailbox(InternetAddress address) {
        String raw = address.getAddress();
        if (raw == null) {
            return "";
        }
        if (address.isGroup()) {
            // RFC 3501 §7.4.2 ENVELOPE encodes a group start as (NIL NIL <group-name> NIL).
            int colon = raw.indexOf(':');
            if (colon <= 0) {
                return "";
            }
            return unquoteLocalPart(raw.substring(0, colon).trim());
        }
        int at = raw.lastIndexOf('@');
        String localPart = at >= 0 ? raw.substring(0, at) : raw;
        return unquoteLocalPart(localPart.trim());
    }

    private static String unquoteLocalPart(String value) {
        if (value.length() >= 2 && value.charAt(0) == '"' && value.charAt(value.length() - 1) == '"') {
            StringBuilder sb = new StringBuilder(value.length() - 2);
            for (int i = 1; i < value.length() - 1; i++) {
                char c = value.charAt(i);
                if (c == '\\' && i + 1 < value.length() - 1) {
                    sb.append(value.charAt(++i));
                } else {
                    sb.append(c);
                }
            }
            return sb.toString();
        }
        return value;
    }

    private static String getNormalizedBaseSubject(StoredMessage message) {
        try {
            return getBaseSubject(message.getMimeMessage().getSubject()).toLowerCase(Locale.ROOT);
        } catch (MessagingException e) {
            return "";
        }
    }

    /**
     * Extracts the RFC 5256 §2.1 base subject from a decoded subject string.
     */
    static String getBaseSubject(String subject) {
        if (subject == null) {
            return "";
        }
        // Step 1: Convert tabs/continuations to SP and collapse multiple spaces to a single SP.
        String s = WHITESPACE_NORMALIZE.matcher(subject).replaceAll(" ");

        boolean repeat;
        do {
            // Step 2: Remove trailing subj-trailer ("(fwd)" / WSP).
            while (true) {
                if (s.endsWith(" ")) {
                    s = s.substring(0, s.length() - 1);
                } else if (s.length() >= 5 && s.regionMatches(true, s.length() - 5, "(fwd)", 0, 5)) {
                    s = s.substring(0, s.length() - 5);
                } else {
                    break;
                }
            }

            // Steps 3, 4, 5: Remove subj-leader / non-emptying subj-blob repeatedly.
            boolean stripped;
            do {
                stripped = false;
                if (s.startsWith(" ")) {
                    s = s.substring(1);
                    stripped = true;
                } else {
                    Matcher lm = LEADER_PATTERN.matcher(s);
                    if (lm.find()) {
                        s = s.substring(lm.end());
                        stripped = true;
                    } else {
                        Matcher bm = BLOB_PATTERN.matcher(s);
                        if (bm.find()) {
                            String remaining = s.substring(bm.end());
                            if (!remaining.isEmpty()) {
                                s = remaining;
                                stripped = true;
                            }
                        }
                    }
                }
            } while (stripped);

            // Step 6: Unwrap "[fwd: ...]" and repeat from Step 2.
            if (s.length() >= 6 && s.regionMatches(true, 0, "[fwd:", 0, 5) && s.endsWith("]")) {
                s = s.substring(5, s.length() - 1);
                repeat = true;
            } else {
                repeat = false;
            }
        } while (repeat);
        return s;
    }
}
