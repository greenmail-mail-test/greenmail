package com.icegreen.greenmail.imap.commands;

/**
 * IMAP {@code SORT} criteria keys and {@code REVERSE} modifier
 * (<a href="https://www.rfc-editor.org/rfc/rfc5256#section-2.2">RFC 5256 §2.2</a>,
 * <a href="https://www.rfc-editor.org/rfc/rfc5256#section-5">§5</a>).
 * <p>
 * Created on 10/03/2016.
 *
 * @author Reda.Housni-Alaoui
 */
public enum SortKey {
    ARRIVAL,
    CC,
    DATE,
    FROM,
    REVERSE,
    SIZE,
    SUBJECT,
    TO
}
