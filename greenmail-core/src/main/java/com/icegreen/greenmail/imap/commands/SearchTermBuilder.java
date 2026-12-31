package com.icegreen.greenmail.imap.commands;

import com.icegreen.greenmail.store.StoredMessage;
import jakarta.mail.Flags;
import jakarta.mail.Header;
import jakarta.mail.Message;
import jakarta.mail.MessagingException;
import jakarta.mail.internet.AddressException;
import jakarta.mail.internet.HeaderTokenizer;
import jakarta.mail.internet.InternetAddress;
import jakarta.mail.internet.MimeMessage;
import jakarta.mail.internet.MimeUtility;
import jakarta.mail.internet.ParseException;
import jakarta.mail.search.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.UnsupportedEncodingException;

import java.time.DateTimeException;
import java.time.LocalDate;
import java.time.Month;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeFormatterBuilder;
import java.time.format.DateTimeParseException;
import java.time.format.ResolverStyle;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.Enumeration;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.StringJoiner;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Builder for search terms.
 *
 * @author mm
 */
public abstract class SearchTermBuilder {
    private SearchKey key;
    private List<String> parameters = Collections.emptyList();
    private static final Logger LOGGER = LoggerFactory.getLogger(SearchTermBuilder.class);
    private static final DateTimeFormatter SEARCH_DATE = new DateTimeFormatterBuilder()
        .parseCaseInsensitive().appendPattern("d-MMM-uuuu")
        .toFormatter(Locale.ENGLISH).withResolverStyle(ResolverStyle.STRICT);
    private static final Pattern HEADER_DATE = Pattern.compile(
        "(?:(?:Mon|Tue|Wed|Thu|Fri|Sat|Sun) , )?"
            + "(\\d{1,2}) ([a-z]{3}) (\\d{2,4}) "
            + "(?:[01]?\\d|2[0-3]):[0-5]?\\d(?::(?:[0-5]?\\d|60))?"
            + "(?: ?[+-](?:[01]\\d|2[0-3])[0-5]\\d| [a-z]{1,5})?", Pattern.CASE_INSENSITIVE);
    public static final AllSearchTerm ALL_SEARCH_TERM = new AllSearchTerm();

    public static SearchTermBuilder create(final String pTerm) {
        return create(SearchKey.valueOf(pTerm.toUpperCase(Locale.ROOT)));
    }

    public static SearchTermBuilder create(final SearchKey key) {
        SearchTermBuilder builder;
        LOGGER.debug("Creating search term for '{}'", key);
        switch (key) {
            // Non flags first
            case HEADER:
                builder = createHeaderTermBuilder();
                break;
            // Flags
            case ALL:
                builder = createSearchTermBuilder(ALL_SEARCH_TERM);
                break;
            case ANSWERED:
                builder = createSearchTermBuilder(createSystemFlagTerm(Flags.Flag.ANSWERED, true));
                break;
            case BCC:
                builder = createAddressFieldTermBuilder("Bcc");
                break;
            case CC:
                builder = createAddressFieldTermBuilder("Cc");
                break;
            case DELETED:
                builder = createSearchTermBuilder(createSystemFlagTerm(Flags.Flag.DELETED, true));
                break;
            case DRAFT:
                builder = createSearchTermBuilder(createSystemFlagTerm(Flags.Flag.DRAFT, true));
                break;
            case FLAGGED:
                builder = createSearchTermBuilder(createSystemFlagTerm(Flags.Flag.FLAGGED, true));
                break;
            case FROM:
                builder = createAddressFieldTermBuilder("From");
                break;
            case NEW:
                builder = createSearchTermBuilder(
                        new AndTerm(
                                createSystemFlagTerm(Flags.Flag.RECENT, true),
                                createSystemFlagTerm(Flags.Flag.SEEN, false))
                );
                break;
            case OLD:
                builder = createSearchTermBuilder(createSystemFlagTerm(Flags.Flag.RECENT, false));
                break;
            case RECENT:
                builder = createSearchTermBuilder(createSystemFlagTerm(Flags.Flag.RECENT, true));
                break;
            case SEEN:
                builder = createSearchTermBuilder(createSystemFlagTerm(Flags.Flag.SEEN, true));
                break;
            case SUBJECT:
                builder = createSubjectTermBuilder();
                break;
            case BODY:
                builder = createBodySearchTermBuilder();
                break;
            case TEXT:
                builder = createTextSearchTermBuilder();
                break;
            case TO:
                builder = createAddressFieldTermBuilder("To");
                break;
            case UID:
                builder = createUidTermBuilder();
                break;
            case UNANSWERED:
                builder = createSearchTermBuilder(createSystemFlagTerm(Flags.Flag.ANSWERED, false));
                break;
            case UNDELETED:
                builder = createSearchTermBuilder(createSystemFlagTerm(Flags.Flag.DELETED, false));
                break;
            case UNDRAFT:
                builder = createSearchTermBuilder(createSystemFlagTerm(Flags.Flag.DRAFT, false));
                break;
            case UNFLAGGED:
                builder = createSearchTermBuilder(createSystemFlagTerm(Flags.Flag.FLAGGED, false));
                break;
            case UNSEEN:
                builder = createSearchTermBuilder(createSystemFlagTerm(Flags.Flag.SEEN, false));
                break;
            case KEYWORD:
                builder = createKeywordSearchTermBuilder(true);
                break;
            case UNKEYWORD:
                builder = createKeywordSearchTermBuilder(false);
                break;
            case SEQUENCE_SET:
                builder = createSequenceSetTermBuilder();
                break;
            case SINCE:
                builder = createReceivedDateTermBuilder(ComparisonTerm.GE);
                break;
            case ON:
                builder = createDayTermBuilder();
                break;
            case BEFORE:
                builder = createReceivedDateTermBuilder(ComparisonTerm.LT);
                break;
            case SENTSINCE:
                builder = createSentDateTermBuilder(SentDayTerm.Comparison.SINCE);
                break;
            case SENTON:
                builder = createSentDateTermBuilder(SentDayTerm.Comparison.ON);
                break;
            case SENTBEFORE:
                builder = createSentDateTermBuilder(SentDayTerm.Comparison.BEFORE);
                break;
            case LARGER:
                builder = createMessageSizeTermBuilder(ComparisonTerm.GT);
                break;
            case SMALLER:
                builder = createMessageSizeTermBuilder(ComparisonTerm.LT);
                break;
            default:
                throw new IllegalStateException("Unsupported search term '" + key + '\'');
        }
        builder.setSearchKey(key);
        return builder;
    }

    private static SearchTermBuilder createSentDateTermBuilder(final SentDayTerm.Comparison comparison) {
        return new SearchTermBuilder() {
            @Override
            public SearchTerm build() {
                return new SentDayTerm(comparison, parseLocalDate(getParameters()));
            }
        };
    }

    private static SearchTermBuilder createReceivedDateTermBuilder(final int searchTerm) {
        return new SearchTermBuilder() {
            @Override
            public SearchTerm build() {
                LocalDate day = parseLocalDate(getParameters());
                ZoneId zone = ZoneId.systemDefault();
                return new ReceivedDateTerm(searchTerm, Date.from(day.atStartOfDay(zone).toInstant()));
            }
        };
    }

    /**
     * Matches the whole day, whereas {@link ComparisonTerm#EQ} only matches its first millisecond.
     */
    private static SearchTermBuilder createDayTermBuilder() {
        return new SearchTermBuilder() {
            @Override
            public SearchTerm build() {
                LocalDate day = parseLocalDate(getParameters());
                ZoneId zone = ZoneId.systemDefault();
                Date start = Date.from(day.atStartOfDay(zone).toInstant());
                Date nextDay = Date.from(day.plusDays(1).atStartOfDay(zone).toInstant());
                return new AndTerm(new ReceivedDateTerm(ComparisonTerm.GE, start),
                    new ReceivedDateTerm(ComparisonTerm.LT, nextDay));
            }
        };
    }

    private static SearchTermBuilder createMessageSizeTermBuilder(final int comparison) {
        return new SearchTermBuilder() {
            @Override
            public SearchTerm build() {
                long size = parseSize(getParameters());
                if (size <= Integer.MAX_VALUE) {
                    return new SizeTerm(comparison, (int) size);
                }
                return new LongSizeTerm(comparison, size);
            }
        };
    }

    private static LocalDate parseLocalDate(List<String> parameters) {
        String date = parameters.get(0);
        try {
            LocalDate parsed = LocalDate.parse(date, SEARCH_DATE);
            LOGGER.debug("Using date '{}'.", parsed);
            return parsed;
        } catch (DateTimeParseException e) {
            throw new IllegalArgumentException("Unable to parse date '" + date + "'", e);
        }
    }

    private static long parseSize(List<String> parameters) {
        String value = parameters.get(0);
        try {
            long parsed = Long.parseLong(value);
            if (parsed < 0 || parsed > IdRange.MAX_NZ_NUMBER) {
                throw new IllegalArgumentException("Size out of unsigned 32-bit range: '" + value + "'");
            }
            LOGGER.debug("Using size '{}'.", parsed);
            return parsed;
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("Unable to parse size '" + value + "'", e);
        }
    }

    private void setSearchKey(final SearchKey pKey) {
        key = pKey;
    }

    private static SearchTermBuilder createHeaderTermBuilder() {
        return new SearchTermBuilder() {
            @Override
            public SearchTerm build() {
                return new HeaderFieldTerm(getParameters().get(0), getParameters().get(1));
            }
        };
    }

    SearchTermBuilder addParameter(final String pParameter) {
        if (Collections.<String>emptyList() == parameters) {
            parameters = new ArrayList<>();
        }
        parameters.add(pParameter);
        return this;
    }

    public List<String> getParameters() {
        return parameters;
    }

    public String getParameter(final int pIdx) {
        return getParameters().get(pIdx);
    }

    public boolean expectsParameter() {
        return parameters.size() < key.getNumberOfParameters();
    }

    boolean isCharsetAware() {
        return key.isCharsetAware();
    }

    public abstract SearchTerm build();

    private static SearchTermBuilder createSearchTermBuilder(final SearchTerm pSearchTerm) {
        return new SearchTermBuilder() {
            @Override
            public SearchTerm build() {
                return pSearchTerm;
            }
        };
    }

    private static SearchTermBuilder createAddressFieldTermBuilder(final String headerName) {
        return new SearchTermBuilder() {
            @Override
            public SearchTerm build() {
                return new AddressFieldTerm(headerName, getParameters().get(0));
            }
        };
    }

    private static SearchTermBuilder createBodySearchTermBuilder() {
        return new SearchTermBuilder() {
            @Override
            public SearchTerm build() {
                String query = getParameters().get(0);
                return new BodyTerm(query);
            }
        };
    }
    private static SearchTermBuilder createTextSearchTermBuilder() {
        return new SearchTermBuilder() {
            @Override
            public SearchTerm build() {
                String query = getParameters().get(0);
                SearchTerm[] terms = {
                    new AllHeadersTerm(query),
                    new AddressFieldTerm("To", query),
                    new AddressFieldTerm("Cc", query),
                    new AddressFieldTerm("Bcc", query),
                    new AddressFieldTerm("From", query),
                    new SubjectTerm(query),
                    new BodyTerm(query)
                };
                return new OrTerm(terms);
            }
        };
    }

    private static SearchTermBuilder createSubjectTermBuilder() {
        return new SearchTermBuilder() {
            @Override
            public SearchTerm build() {
                return new SubjectTerm(getParameters().get(0));
            }
        };
    }

    private static SearchTerm createSystemFlagTerm(Flags.Flag flag, boolean value) {
        return new FlagTerm(new Flags(flag), value);
    }

    private static SearchTermBuilder createKeywordSearchTermBuilder(final boolean match) {
        return new SearchTermBuilder() {
            @Override
            public SearchTerm build() {
                String keyword = getParameter(0);
                if (keyword == null || keyword.trim().isEmpty()) {
                    throw new IllegalArgumentException("Can not convert empty string to keyword flag");
                }
                Flags flags = new Flags();
                flags.add(keyword);
                return new FlagTerm(flags, match);
            }
        };
    }

    private static SearchTermBuilder createUidTermBuilder() {
        return new SearchTermBuilder() {
            @Override
            public SearchTerm build() {
                final List<IdRange> uidSetList = IdRange.parseRangeSequence(getParameter(0));
                return new UidSearchTerm(uidSetList);
            }
        };
    }

    private static SearchTermBuilder createSequenceSetTermBuilder() {
        return new SearchTermBuilder() {
            @Override
            public SearchTerm build() {
                final List<IdRange> idRanges = IdRange.parseRangeSequence(getParameter(0));
                return new MessageNumberSearchTerm(idRanges);
            }
        };
    }

    @Override
    public String toString() {
        return "SearchTermBuilder{" +
                "key=" + key +
                ", parameters=" + parameters +
                '}';
    }

    /**
     * Parses the calendar date written in an RFC 2822 / RFC 5322 {@code Date} header,
     * ignoring time-of-day, timezone, and comments.
     *
     * @param header raw {@code Date} header field value
     * @return the sender's calendar date, or {@code null} if the header cannot be parsed
     */
    static LocalDate parseHeaderDate(String header) {
        if (header == null) {
            return null;
        }
        try {
            HeaderTokenizer tokenizer = new HeaderTokenizer(header, ",", true);
            StringJoiner tokens = new StringJoiner(" ");
            HeaderTokenizer.Token token;
            while ((token = tokenizer.next()).getType() != HeaderTokenizer.Token.EOF) {
                int type = token.getType();
                if (type != HeaderTokenizer.Token.ATOM && type != ',') {
                    return null;
                }
                tokens.add(token.getValue());
            }
            Matcher matcher = HEADER_DATE.matcher(tokens.toString());
            if (!matcher.matches()) {
                return null;
            }
            Month month = parseMonth(matcher.group(2));
            if (month == null) {
                return null;
            }
            int day = Integer.parseInt(matcher.group(1));
            String yearText = matcher.group(3);
            int year = Integer.parseInt(yearText);
            if (yearText.length() == 2) {
                // RFC 5322 section 4.3
                year += year < 50 ? 2000 : 1900;
            } else if (yearText.length() == 3) {
                // RFC 5322 section 4.3
                year += 1900;
            } else if (year < 1900) {
                // RFC 5322 section 3.3
                return null;
            }
            return LocalDate.of(year, month, day);
        } catch (ParseException | DateTimeException e) {
            return null;
        }
    }

    private static Month parseMonth(String month) {
        switch (month.toLowerCase(Locale.ROOT)) {
            case "jan":
                return Month.JANUARY;
            case "feb":
                return Month.FEBRUARY;
            case "mar":
                return Month.MARCH;
            case "apr":
                return Month.APRIL;
            case "may":
                return Month.MAY;
            case "jun":
                return Month.JUNE;
            case "jul":
                return Month.JULY;
            case "aug":
                return Month.AUGUST;
            case "sep":
                return Month.SEPTEMBER;
            case "oct":
                return Month.OCTOBER;
            case "nov":
                return Month.NOVEMBER;
            case "dec":
                return Month.DECEMBER;
            default:
                return null;
        }
    }

    // RFC 3501 section 6.4.4 compares the calendar date written by the sender, ignoring time and zone.
    private static final class SentDayTerm extends SearchTerm {
        private static final long serialVersionUID = 1L;

        enum Comparison {
            ON {
                @Override
                boolean matches(LocalDate date, LocalDate day) {
                    return date.equals(day);
                }
            },
            SINCE {
                @Override
                boolean matches(LocalDate date, LocalDate day) {
                    return !date.isBefore(day);
                }
            },
            BEFORE {
                @Override
                boolean matches(LocalDate date, LocalDate day) {
                    return date.isBefore(day);
                }
            };

            abstract boolean matches(LocalDate date, LocalDate day);
        }

        private final Comparison comparison;
        private final LocalDate day;

        SentDayTerm(Comparison comparison, LocalDate day) {
            this.comparison = Objects.requireNonNull(comparison, "comparison");
            this.day = Objects.requireNonNull(day, "day");
        }

        @Override
        public boolean match(Message message) {
            try {
                LocalDate date = sentDate(message);
                return date != null && comparison.matches(date, day);
            } catch (MessagingException e) {
                return false;
            }
        }

        private static LocalDate sentDate(Message message) throws MessagingException {
            String[] headers = message.getHeader("Date");
            if (headers == null || headers.length == 0 || headers[0] == null) {
                Date sent = message.getSentDate();
                return sent == null ? null : sent.toInstant().atZone(ZoneId.systemDefault()).toLocalDate();
            }
            return parseHeaderDate(headers[0]);
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) {
                return true;
            }
            if (!(o instanceof SentDayTerm)) {
                return false;
            }
            SentDayTerm other = (SentDayTerm) o;
            return comparison == other.comparison && day.equals(other.day);
        }

        @Override
        public int hashCode() {
            return Objects.hash(comparison, day);
        }

        @Override
        public String toString() {
            return "SentDayTerm{comparison=" + comparison + ", day=" + day + '}';
        }
    }

    /**
     * Case-insensitive substring matcher for IMAP address search keys ({@code FROM}, {@code TO},
     * {@code CC}, {@code BCC}) per RFC 3501 §6.4.4.
     * <p>
     * Unlike {@link FromStringTerm} and {@link RecipientStringTerm}, this matches against the
     * target header directly (avoiding {@link Message#getFrom()}'s {@code Sender} fallback and
     * handling unparseable headers gracefully) while also normalizing RFC 2047 encoded words,
     * quoted display names, and angle-bracketed addresses.
     */
    private static final class AddressFieldTerm extends SearchTerm {
        private static final long serialVersionUID = 1L;

        private final String headerName;
        private final String pattern;
        private final String decodedPattern;
        private final String normalizedPattern;
        private final String angleBracketedAddress;

        AddressFieldTerm(String headerName, String pattern) {
            this.headerName = Objects.requireNonNull(headerName, "headerName");
            this.pattern = Objects.requireNonNull(pattern, "pattern");
            this.decodedPattern = decodeHeaderText(pattern);
            this.normalizedPattern = parseNormalizedAddress(pattern);
            this.angleBracketedAddress = parseAngleBracketedAddress(pattern);
        }

        @Override
        public boolean match(Message message) {
            String[] headers;
            try {
                headers = message.getHeader(headerName);
            } catch (MessagingException e) {
                return false;
            }
            if (headers == null || headers.length == 0) {
                return false;
            }
            for (String header : headers) {
                if (header != null && matchHeader(header)) {
                    return true;
                }
            }
            return false;
        }

        private boolean matchHeader(String header) {
            String unfolded = MimeUtility.unfold(header);
            if (containsIgnoreCase(unfolded, pattern)) {
                return true;
            }

            String decoded = decodeHeaderText(unfolded);
            if (!decoded.equals(unfolded) && containsIgnoreCase(decoded, pattern)) {
                return true;
            }
            if (!decodedPattern.equals(pattern) && containsIgnoreCase(decoded, decodedPattern)) {
                return true;
            }

            InternetAddress[] addresses;
            try {
                addresses = InternetAddress.parseHeader(unfolded, false);
            } catch (AddressException e) {
                return false;
            }
            for (InternetAddress ia : addresses) {
                if (matchAddress(ia)) {
                    return true;
                }
            }
            return false;
        }

        private boolean matchAddress(InternetAddress ia) {
            String personal = ia.getPersonal();
            String address = ia.getAddress();

            if (personal != null) {
                if (matchesPatternOrDecoded(personal)) {
                    return true;
                }
                if (address != null) {
                    String displayAndAddress = personal + " <" + address + '>';
                    if (matchesPatternOrDecoded(displayAndAddress)) {
                        return true;
                    }
                    if (normalizedPattern != null && containsIgnoreCase(displayAndAddress, normalizedPattern)) {
                        return true;
                    }
                }
                String unicode = ia.toUnicodeString();
                if (unicode != null && matchesPatternOrDecoded(unicode)) {
                    return true;
                }
            }

            if (address != null) {
                if (containsIgnoreCase(address, pattern)) {
                    return true;
                }
                if (angleBracketedAddress != null && address.equalsIgnoreCase(angleBracketedAddress)) {
                    return true;
                }
            }
            return false;
        }

        private boolean matchesPatternOrDecoded(String candidate) {
            return containsIgnoreCase(candidate, pattern)
                || (!decodedPattern.equals(pattern) && containsIgnoreCase(candidate, decodedPattern));
        }

        private static String parseNormalizedAddress(String value) {
            if (value.isEmpty() || value.indexOf('<') < 0 || value.indexOf('>') < 0) {
                return null;
            }
            try {
                InternetAddress[] parsed = InternetAddress.parseHeader(value, true);
                if (parsed.length == 1) {
                    String personal = parsed[0].getPersonal();
                    String address = parsed[0].getAddress();
                    if (personal != null && address != null) {
                        return personal + " <" + address + '>';
                    }
                }
            } catch (AddressException ignored) {
                // Not a single formatted RFC 5322 address; plain substring matching applies.
            }
            return null;
        }

        private static String parseAngleBracketedAddress(String value) {
            if (value.length() <= 2 || value.charAt(0) != '<' || value.charAt(value.length() - 1) != '>') {
                return null;
            }
            try {
                InternetAddress[] parsed = InternetAddress.parseHeader(value, true);
                if (parsed.length == 1 && parsed[0].getPersonal() == null && parsed[0].getAddress() != null) {
                    return parsed[0].getAddress();
                }
            } catch (AddressException ignored) {
                // Not a single angle-bracketed address.
            }
            return null;
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) {
                return true;
            }
            if (!(o instanceof AddressFieldTerm)) {
                return false;
            }
            AddressFieldTerm other = (AddressFieldTerm) o;
            return headerName.equalsIgnoreCase(other.headerName) && pattern.equalsIgnoreCase(other.pattern);
        }

        @Override
        public int hashCode() {
            return Objects.hash(headerName.toLowerCase(Locale.ROOT), pattern.toLowerCase(Locale.ROOT));
        }

        @Override
        public String toString() {
            return "AddressFieldTerm{headerName='" + headerName + "', pattern='" + pattern + "'}";
        }
    }

    /**
     * Case-insensitive header matcher for {@code HEADER <field-name> <string>} (RFC 3501 §6.4.4).
     * Unfolds folded header values and decodes RFC 2047 encoded-words while treating an empty
     * pattern as a header presence check.
     */
    static final class HeaderFieldTerm extends SearchTerm {
        private static final long serialVersionUID = 1L;

        private final String headerName;
        private final String pattern;
        private final String decodedPattern;

        HeaderFieldTerm(String headerName, String pattern) {
            this.headerName = Objects.requireNonNull(headerName, "headerName");
            this.pattern = Objects.requireNonNull(pattern, "pattern");
            this.decodedPattern = decodeHeaderText(pattern);
        }

        String getHeaderName() {
            return headerName;
        }

        String getPattern() {
            return pattern;
        }

        @Override
        public boolean match(Message message) {
            String[] headers;
            try {
                headers = message.getHeader(headerName);
            } catch (MessagingException e) {
                return false;
            }
            if (headers == null || headers.length == 0) {
                return false;
            }
            if (pattern.isEmpty()) {
                return true;
            }
            for (String header : headers) {
                if (header != null && matchHeaderValue(header, pattern, decodedPattern)) {
                    return true;
                }
            }
            return false;
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) {
                return true;
            }
            if (!(o instanceof HeaderFieldTerm)) {
                return false;
            }
            HeaderFieldTerm other = (HeaderFieldTerm) o;
            return headerName.equalsIgnoreCase(other.headerName) && pattern.equalsIgnoreCase(other.pattern);
        }

        @Override
        public int hashCode() {
            return Objects.hash(headerName.toLowerCase(Locale.ROOT), pattern.toLowerCase(Locale.ROOT));
        }

        @Override
        public String toString() {
            return "HeaderFieldTerm{headerName='" + headerName + "', pattern='" + pattern + "'}";
        }
    }

    /**
     * Searches all RFC 5322 headers (names, unfolded values, and RFC 2047-decoded values) for
     * {@code TEXT <string>} (RFC 3501 §6.4.4).
     */
    private static final class AllHeadersTerm extends SearchTerm {
        private static final long serialVersionUID = 1L;

        private final String pattern;
        private final String decodedPattern;

        AllHeadersTerm(String pattern) {
            this.pattern = Objects.requireNonNull(pattern, "pattern");
            this.decodedPattern = decodeHeaderText(pattern);
        }

        @Override
        public boolean match(Message message) {
            if (!(message instanceof MimeMessage)) {
                return false;
            }
            try {
                Enumeration<Header> headers = ((MimeMessage) message).getAllHeaders();
                while (headers.hasMoreElements()) {
                    Header header = headers.nextElement();
                    if (pattern.isEmpty()) {
                        return true;
                    }
                    String name = header.getName();
                    String value = header.getValue();
                    if (name != null && containsIgnoreCase(name, pattern)) {
                        return true;
                    }
                    if (value != null) {
                        if (matchHeaderValue(value, pattern, decodedPattern)) {
                            return true;
                        }
                        if (name != null) {
                            String unfolded = MimeUtility.unfold(value);
                            if (containsIgnoreCase(name + ": " + unfolded, pattern)) {
                                return true;
                            }
                            String decoded = decodeHeaderText(unfolded);
                            if (!decoded.equals(unfolded) && containsIgnoreCase(name + ": " + decoded, pattern)) {
                                return true;
                            }
                        }
                    }
                }
            } catch (MessagingException e) {
                return false;
            }
            return false;
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) {
                return true;
            }
            if (!(o instanceof AllHeadersTerm)) {
                return false;
            }
            AllHeadersTerm other = (AllHeadersTerm) o;
            return pattern.equalsIgnoreCase(other.pattern);
        }

        @Override
        public int hashCode() {
            return pattern.toLowerCase(Locale.ROOT).hashCode();
        }

        @Override
        public String toString() {
            return "AllHeadersTerm{pattern='" + pattern + "'}";
        }
    }

    /**
     * Unsigned 32-bit size comparison for {@code LARGER}/{@code SMALLER} thresholds above
     * {@link Integer#MAX_VALUE} (RFC 3501 §§6.4.4, 9).
     */
    private static final class LongSizeTerm extends SearchTerm {
        private static final long serialVersionUID = 1L;

        private final int comparison;
        private final long size;

        LongSizeTerm(int comparison, long size) {
            this.comparison = comparison;
            this.size = size;
        }

        @Override
        public boolean match(Message msg) {
            int msgSize;
            try {
                msgSize = msg.getSize();
            } catch (MessagingException e) {
                return false;
            }
            if (msgSize < 0) {
                return false;
            }
            if (comparison == ComparisonTerm.GT) {
                return msgSize > size;
            }
            if (comparison == ComparisonTerm.LT) {
                return msgSize < size;
            }
            return false;
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) {
                return true;
            }
            if (!(o instanceof LongSizeTerm)) {
                return false;
            }
            LongSizeTerm other = (LongSizeTerm) o;
            return comparison == other.comparison && size == other.size;
        }

        @Override
        public int hashCode() {
            return Objects.hash(comparison, size);
        }

        @Override
        public String toString() {
            return "LongSizeTerm{comparison=" + comparison + ", size=" + size + '}';
        }
    }

    private static boolean matchHeaderValue(String rawValue, String pattern, String decodedPattern) {
        if (containsIgnoreCase(rawValue, pattern)) {
            return true;
        }
        String unfolded = MimeUtility.unfold(rawValue);
        if (!unfolded.equals(rawValue) && containsIgnoreCase(unfolded, pattern)) {
            return true;
        }
        String decoded = decodeHeaderText(unfolded);
        if (!decoded.equals(unfolded) && containsIgnoreCase(decoded, pattern)) {
            return true;
        }
        return !decodedPattern.equals(pattern) && containsIgnoreCase(decoded, decodedPattern);
    }

    private static String decodeHeaderText(String value) {
        if (value.indexOf("=?") < 0) {
            return value;
        }
        try {
            return MimeUtility.decodeText(value);
        } catch (UnsupportedEncodingException e) {
            return value;
        }
    }

    private static boolean containsIgnoreCase(String text, String needle) {
        int needleLen = needle.length();
        if (needleLen == 0) {
            return true;
        }
        int maxStart = text.length() - needleLen;
        for (int i = 0; i <= maxStart; i++) {
            if (text.regionMatches(true, i, needle, 0, needleLen)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Search term that matches all messages
     */
    private static class AllSearchTerm extends SearchTerm {
        private static final long serialVersionUID = 135627179677024837L;

        @Override
        public boolean match(Message msg) {
            return true;
        }
    }

    /**
     * Supports general searching by id sequences such as MSN or UID.
     * <p>
     * Note:
     * Not very efficient due to underlying JavaMail based impl.
     * The term compares each mail if matching.
     *
     * @see MessageNumberSearchTerm
     * @see UidSearchTerm
     */
    public abstract static class AbstractIdSearchTerm extends SearchTerm {
        private static final long serialVersionUID = -5935470270189992292L;
        private final transient List<IdRange> idRanges;

        public AbstractIdSearchTerm(final List<IdRange> idRanges) {
            this.idRanges = idRanges;
        }

        @Override
        public abstract boolean match(Message msg);

        /**
         * Checks if the sequence includes the wildcard '*' and the message is the one '*' refers to,
         * which is the last message even if the sequence starts above it, such as in "20:*".
         *
         * @param msg the message
         * @return true, if matching
         */
        protected boolean matchWildcard(Message msg) {
            return msg instanceof StoredMessage.UidAwareMimeMessage
                && ((StoredMessage.UidAwareMimeMessage) msg).isLastMessage()
                && match(IdRange.VALUE_WILDCARD);
        }

        /**
         * Matches id against sequence numbers.
         *
         * @param id the identifier
         * @return true, if matching
         */
        public boolean match(final long id) {
            for (IdRange idRange : idRanges) {
                if (idRange.includes(id)) {
                    return true;
                }
            }
            return false;
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) {
                return true;
            }
            if (o == null || getClass() != o.getClass()) {
                return false;
            }
            AbstractIdSearchTerm other = (AbstractIdSearchTerm) o;
            return Objects.equals(idRanges, other.idRanges);
        }

        @Override
        public int hashCode() {
            return Objects.hash(getClass(), idRanges);
        }

        @Override
        public String toString() {
            return getClass().getSimpleName() + "{idRanges=" + idRanges + '}';
        }
    }

    /**
     * Term for searching by message number ids.
     */
    public static class MessageNumberSearchTerm extends AbstractIdSearchTerm {
        private static final long serialVersionUID = -2792493451441320161L;

        /**
         * @param idRanges the MSNs to search for.
         */
        public MessageNumberSearchTerm(List<IdRange> idRanges) {
            super(idRanges);
        }

        @Override
        public boolean match(Message msg) {
            return match(msg.getMessageNumber()) || matchWildcard(msg);
        }
    }

    /**
     * Term for searching uids.
     */
    public static class UidSearchTerm extends AbstractIdSearchTerm {
        private static final long serialVersionUID = 1135219503729412087L;

        /**
         * @param idRanges the UIDs to search for.
         */
        public UidSearchTerm(List<IdRange> idRanges) {
            super(idRanges);
        }

        @Override
        protected boolean matchWildcard(Message msg) {
            return msg instanceof StoredMessage.UidAwareMimeMessage
                && ((StoredMessage.UidAwareMimeMessage) msg).isLastUid()
                && match(IdRange.VALUE_WILDCARD);
        }

        @Override
        public boolean match(Message msg) {
            if (msg instanceof StoredMessage.UidAwareMimeMessage) {
                long uid = ((StoredMessage.UidAwareMimeMessage) msg).getUid();
                return match(uid) || matchWildcard(msg);
            } else {
                final Logger log = LoggerFactory.getLogger(UidSearchTerm.class);
                log.warn("No uid support for message {}, failing to match.", msg);
                return false;
            }
        }
    }

}
