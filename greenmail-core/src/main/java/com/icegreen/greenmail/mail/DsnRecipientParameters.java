/*
 * Copyright (c) 2014 Wael Chatila / Icegreen Technologies. All Rights Reserved.
 * This software is released under the Apache license 2.0
 */
package com.icegreen.greenmail.mail;

import java.util.Collections;
import java.util.EnumSet;
import java.util.Objects;
import java.util.Set;

/**
 * Per-recipient RFC 3461 DSN parameters ({@code NOTIFY} and {@code ORCPT}).
 */
public final class DsnRecipientParameters {
    private final Set<DsnNotify> notify;
    private final String orcpt;

    public DsnRecipientParameters(Set<DsnNotify> notify, String orcpt) {
        if (notify == null || notify.isEmpty()) {
            this.notify = Collections.emptySet();
        } else {
            this.notify = Collections.unmodifiableSet(EnumSet.copyOf(notify));
        }
        this.orcpt = orcpt;
    }

    /**
     * Returns the parsed {@code NOTIFY} conditions, or an empty set if {@code NOTIFY} was omitted.
     */
    public Set<DsnNotify> getNotify() {
        return notify;
    }

    /**
     * Returns the {@code ORCPT} parameter value ({@code addr-type;xtext}), or {@code null} if omitted.
     */
    public String getOrcpt() {
        return orcpt;
    }

    /**
     * Returns {@code true} if a DSN should be generated when delivery to this recipient succeeds.
     */
    public boolean shouldNotifyOnSuccess() {
        return notify.contains(DsnNotify.SUCCESS);
    }

    /**
     * Returns {@code true} if a DSN should be generated when delivery to this recipient fails.
     * Per RFC 3461 §4.1, omitting {@code NOTIFY} defaults to notifying on failure.
     */
    public boolean shouldNotifyOnFailure() {
        return notify.isEmpty() || notify.contains(DsnNotify.FAILURE);
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) {
            return true;
        }
        if (!(o instanceof DsnRecipientParameters)) {
            return false;
        }
        DsnRecipientParameters that = (DsnRecipientParameters) o;
        return Objects.equals(notify, that.notify) && Objects.equals(orcpt, that.orcpt);
    }

    @Override
    public int hashCode() {
        return Objects.hash(notify, orcpt);
    }

    @Override
    public String toString() {
        return "DsnRecipientParameters{notify=" + notify + ", orcpt='" + orcpt + "'}";
    }
}
