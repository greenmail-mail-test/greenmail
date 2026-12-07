package com.icegreen.greenmail.smtp.commands;

import org.junit.Test;

import static org.assertj.core.api.Assertions.assertThat;

public class SmtpPathParserTest {

    @Test
    public void parsesStandardAndNullPaths() {
        SmtpPathParser.ParsedPath standard = SmtpPathParser.parse("MAIL FROM:<user@example.com>", "MAIL FROM:");
        assertThat(standard).isNotNull();
        assertThat(standard.getAddress()).isEqualTo("user@example.com");
        assertThat(standard.getParameters()).isEmpty();

        SmtpPathParser.ParsedPath spacedNull = SmtpPathParser.parse("mail from: <>", "MAIL FROM:");
        assertThat(spacedNull).isNotNull();
        assertThat(spacedNull.getAddress()).isEmpty();
        assertThat(spacedNull.getParameters()).isEmpty();

        SmtpPathParser.ParsedPath withParams = SmtpPathParser.parse(
            "MAIL FROM:<user@example.com> BODY=8BITMIME SMTPUTF8", "MAIL FROM:");
        assertThat(withParams).isNotNull();
        assertThat(withParams.getAddress()).isEqualTo("user@example.com");
        assertThat(withParams.getParameters()).isEqualTo("BODY=8BITMIME SMTPUTF8");
    }

    @Test
    public void parsesQuotedLocalPartContainingGreaterThanAndEscapes() {
        SmtpPathParser.ParsedPath quoted = SmtpPathParser.parse(
            "MAIL FROM:<\"a>b\"@example.com> BODY=8BITMIME", "MAIL FROM:");
        assertThat(quoted).isNotNull();
        assertThat(quoted.getAddress()).isEqualTo("\"a>b\"@example.com");
        assertThat(quoted.getParameters()).isEqualTo("BODY=8BITMIME");

        SmtpPathParser.ParsedPath escaped = SmtpPathParser.parse(
            "RCPT TO:<\"a\\\">b\"@example.com>", "RCPT TO:");
        assertThat(escaped).isNotNull();
        assertThat(escaped.getAddress()).isEqualTo("\"a\\\">b\"@example.com");
        assertThat(escaped.getParameters()).isEmpty();
    }

    @Test
    public void rejectsMissingSpaceBeforeParamsTrailingSpaceAndMalformedPaths() {
        assertThat(SmtpPathParser.parse("MAIL FROM:<a@b>GARBAGE", "MAIL FROM:")).isNull();
        assertThat(SmtpPathParser.parse("RCPT TO:<a@b>NOTIFY=NEVER", "RCPT TO:")).isNull();
        assertThat(SmtpPathParser.parse("MAIL FROM:<a@b> ", "MAIL FROM:")).isNull();
        assertThat(SmtpPathParser.parse("MAIL FROM:\t<a@b>", "MAIL FROM:")).isNull();
        assertThat(SmtpPathParser.parse("MAIL FROM:<\"unclosed@example.com>", "MAIL FROM:")).isNull();
        assertThat(SmtpPathParser.parse("MAIL FROM:<a<b@example.com>", "MAIL FROM:")).isNull();
        assertThat(SmtpPathParser.parse("MAIL FROM:a@b", "MAIL FROM:")).isNull();
    }

    @Test
    public void validatesEsmtpKeywordsAndValues() {
        assertThat(SmtpPathParser.isValidEsmtpKeyword("BODY")).isTrue();
        assertThat(SmtpPathParser.isValidEsmtpKeyword("SMTPUTF8")).isTrue();
        assertThat(SmtpPathParser.isValidEsmtpKeyword("X-CUSTOM-1")).isTrue();
        assertThat(SmtpPathParser.isValidEsmtpKeyword("")).isFalse();
        assertThat(SmtpPathParser.isValidEsmtpKeyword("-BAD")).isFalse();
        assertThat(SmtpPathParser.isValidEsmtpKeyword("BAD_KEY")).isFalse();

        assertThat(SmtpPathParser.isValidEsmtpValue("8BITMIME")).isTrue();
        assertThat(SmtpPathParser.isValidEsmtpValue("<>")).isTrue();
        assertThat(SmtpPathParser.isValidEsmtpValue("SUCCESS,FAILURE")).isTrue();
        assertThat(SmtpPathParser.isValidEsmtpValue("")).isFalse();
        assertThat(SmtpPathParser.isValidEsmtpValue("a=b")).isFalse();
        assertThat(SmtpPathParser.isValidEsmtpValue("a b")).isFalse();
        assertThat(SmtpPathParser.isValidEsmtpValue("a\nb")).isFalse();
    }
}
