package com.icegreen.greenmail.imap;

import com.icegreen.greenmail.imap.commands.ImapCommandFactory;
import jakarta.mail.Flags;
import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Unit tests for {@link ImapResponse} wire formatting, RFC 3501 §7.1/§9 {@code resp-text},
 * response codes, CRLF termination, and control-character sanitization.
 */
public class ImapResponseTest {
    private static final String CRLF = "\r\n";

    @Test
    public void okResponseAlwaysIncludesNonEmptyRespTextAndSanitizesCodeAndMessage() {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ImapResponse response = new ImapResponse(out);

        response.okResponse("UIDVALIDITY 42", null);
        response.okResponse("UIDNEXT 99", "");
        response.okResponse("ALERT", "\r\n");
        response.okResponse("", "Plain OK");
        response.okResponse("BAD]CODE\r\n\0", "line1\r\nline2\0end");

        assertThat(out.toString(StandardCharsets.ISO_8859_1)).isEqualTo(
            "* OK [UIDVALIDITY 42] OK" + CRLF +
            "* OK [UIDNEXT 99] OK" + CRLF +
            "* OK [ALERT] OK" + CRLF +
            "* OK Plain OK" + CRLF +
            "* OK [BADCODE] line1line2end" + CRLF
        );
    }

    @Test
    public void permanentFlagsResponseIncludesNonEmptyRespText() {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ImapResponse response = new ImapResponse(out);

        Flags flags = new Flags();
        flags.add(Flags.Flag.SEEN);
        response.permanentFlagsResponse(flags);
        response.permanentFlagsResponse(new Flags());

        assertThat(out.toString(StandardCharsets.ISO_8859_1)).isEqualTo(
            "* OK [PERMANENTFLAGS (\\Seen)] Flags permitted." + CRLF +
            "* OK [PERMANENTFLAGS ()] No permanent flags permitted." + CRLF
        );
    }

    @Test
    public void badResponsesSanitizeLineBreaksAndNulAndFallBackWhenEmpty() {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ImapResponse response = new ImapResponse(out);
        response.setTag("a1");

        response.commandError(null);
        response.commandError("");
        response.commandError("\r\n\0");
        response.commandError("bad\r\n* OK forged\0");
        response.badResponse(null);
        response.badResponse("\r\n");
        response.badResponse("syntax\r\nerror\0!");

        assertThat(out.toString(StandardCharsets.ISO_8859_1)).isEqualTo(
            "a1 BAD Protocol error" + CRLF +
            "a1 BAD Protocol error" + CRLF +
            "a1 BAD Protocol error" + CRLF +
            "a1 BAD bad* OK forged" + CRLF +
            "* BAD Protocol error" + CRLF +
            "* BAD Protocol error" + CRLF +
            "* BAD syntaxerror!" + CRLF
        );
    }

    @Test
    public void commandFailedSanitizesResponseCodeAndReasonAndSkipsEmptyCode() {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ImapResponse response = new ImapResponse(out);
        response.setTag("a2");
        ImapCommandFactory factory = new ImapCommandFactory();

        response.commandFailed(factory.getCommand("SELECT"), "", "No such\r\nmailbox\0");
        response.commandFailed(factory.getCommand("APPEND"), "TRY]CREATE\r\n", "Missing");

        assertThat(out.toString(StandardCharsets.ISO_8859_1)).isEqualTo(
            "a2 NO SELECT failed. No suchmailbox" + CRLF +
            "a2 NO [TRYCREATE] APPEND failed. Missing" + CRLF
        );
    }

    @Test
    public void continuationResponseEnforcesSpaceAndSanitizesMessage() {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ImapResponse response = new ImapResponse(out);

        response.continuationResponse();
        response.continuationResponse(null);
        response.continuationResponse("");
        response.continuationResponse("\r\n");
        response.continuationResponse("idling\r\n* OK forged\0");

        assertThat(out.toString(StandardCharsets.ISO_8859_1)).isEqualTo(
            "+ " + CRLF +
            "+ " + CRLF +
            "+ " + CRLF +
            "+ " + CRLF +
            "+ idling* OK forged" + CRLF
        );
    }

    @Test
    public void fetchResponsePreservesEmbeddedCrlfInLiteralPayloads() {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ImapResponse response = new ImapResponse(out);

        response.fetchResponse(1, "BODY[] {5}" + CRLF + "hello");

        assertThat(out.toString(StandardCharsets.ISO_8859_1))
            .isEqualTo("* 1 FETCH (BODY[] {5}" + CRLF + "hello)" + CRLF);
    }

    @Test
    public void byeResponseStripsLineBreaksAndHandlesEmptyMessage() {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ImapResponse response = new ImapResponse(out);

        response.byeResponse("Mailbox foo\r\n* OK forged has been deleted");
        response.byeResponse("");
        response.byeResponse(null);

        assertThat(out.toString(StandardCharsets.US_ASCII)).isEqualTo(
            "* BYE Mailbox foo* OK forged has been deleted" + CRLF +
            "* BYE Connection closing" + CRLF +
            "* BYE Connection closing" + CRLF);
    }
}
