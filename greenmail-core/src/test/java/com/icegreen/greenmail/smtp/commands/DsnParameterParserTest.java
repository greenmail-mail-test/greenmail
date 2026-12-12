package com.icegreen.greenmail.smtp.commands;

import com.icegreen.greenmail.mail.DsnNotify;
import com.icegreen.greenmail.mail.DsnRet;
import org.junit.Test;

import static org.assertj.core.api.Assertions.assertThat;

public class DsnParameterParserTest {

    @Test
    public void parseRetAcceptsFullAndHdrsCaseInsensitively() {
        assertThat(DsnParameterParser.parseRet("FULL")).isEqualTo(DsnRet.FULL);
        assertThat(DsnParameterParser.parseRet("full")).isEqualTo(DsnRet.FULL);
        assertThat(DsnParameterParser.parseRet("HDRS")).isEqualTo(DsnRet.HDRS);
        assertThat(DsnParameterParser.parseRet("hdrs")).isEqualTo(DsnRet.HDRS);

        assertThat(DsnParameterParser.parseRet(null)).isNull();
        assertThat(DsnParameterParser.parseRet("")).isNull();
        assertThat(DsnParameterParser.parseRet("BODY")).isNull();
    }

    @Test
    public void isValidEnvidValidatesXtextAndMaxLength() {
        assertThat(DsnParameterParser.isValidEnvid("env-123")).isTrue();
        assertThat(DsnParameterParser.isValidEnvid("id+2Bwith+3Dhex")).isTrue();
        assertThat(DsnParameterParser.isValidEnvid("a".repeat(DsnParameterParser.MAX_ENVID_LENGTH))).isTrue();

        assertThat(DsnParameterParser.isValidEnvid(null)).isFalse();
        assertThat(DsnParameterParser.isValidEnvid("")).isFalse();
        assertThat(DsnParameterParser.isValidEnvid("a".repeat(DsnParameterParser.MAX_ENVID_LENGTH + 1))).isFalse();
        assertThat(DsnParameterParser.isValidEnvid("bad+2b")).isFalse();
        assertThat(DsnParameterParser.isValidEnvid("bad+2")).isFalse();
        assertThat(DsnParameterParser.isValidEnvid("bad+")).isFalse();
        assertThat(DsnParameterParser.isValidEnvid("bad=val")).isFalse();
        assertThat(DsnParameterParser.isValidEnvid("bad space")).isFalse();
        assertThat(DsnParameterParser.isValidEnvid("non-ascii-\u00e9")).isFalse();
    }

    @Test
    public void parseNotifyValidatesRfc3461NotifyList() {
        assertThat(DsnParameterParser.parseNotify("NEVER")).containsExactly(DsnNotify.NEVER);
        assertThat(DsnParameterParser.parseNotify("never")).containsExactly(DsnNotify.NEVER);
        assertThat(DsnParameterParser.parseNotify("SUCCESS")).containsExactly(DsnNotify.SUCCESS);
        assertThat(DsnParameterParser.parseNotify("SUCCESS,FAILURE,DELAY"))
            .containsExactlyInAnyOrder(DsnNotify.SUCCESS, DsnNotify.FAILURE, DsnNotify.DELAY);
        assertThat(DsnParameterParser.parseNotify("failure,delay"))
            .containsExactlyInAnyOrder(DsnNotify.FAILURE, DsnNotify.DELAY);

        assertThat(DsnParameterParser.parseNotify(null)).isNull();
        assertThat(DsnParameterParser.parseNotify("")).isNull();
        assertThat(DsnParameterParser.parseNotify("NEVER,FAILURE")).isNull();
        assertThat(DsnParameterParser.parseNotify("FAILURE,FAILURE")).isNull();
        assertThat(DsnParameterParser.parseNotify("FAILURE,")).isNull();
        assertThat(DsnParameterParser.parseNotify(",FAILURE")).isNull();
        assertThat(DsnParameterParser.parseNotify("UNKNOWN")).isNull();
    }

    @Test
    public void isValidOrcptValidatesAddrTypeAndXtext() {
        assertThat(DsnParameterParser.isValidOrcpt("rfc822;user@example.com")).isTrue();
        assertThat(DsnParameterParser.isValidOrcpt("rfc822;user+2Btag@example.com")).isTrue();
        assertThat(DsnParameterParser.isValidOrcpt("utf-8;user@example.com")).isTrue();

        assertThat(DsnParameterParser.isValidOrcpt(null)).isFalse();
        assertThat(DsnParameterParser.isValidOrcpt("")).isFalse();
        assertThat(DsnParameterParser.isValidOrcpt("user@example.com")).isFalse();
        assertThat(DsnParameterParser.isValidOrcpt(";user@example.com")).isFalse();
        assertThat(DsnParameterParser.isValidOrcpt("rfc822;")).isFalse();
        assertThat(DsnParameterParser.isValidOrcpt("rfc822;bad+zz")).isFalse();
        assertThat(DsnParameterParser.isValidOrcpt("-bad;user@example.com")).isFalse();
    }
}
