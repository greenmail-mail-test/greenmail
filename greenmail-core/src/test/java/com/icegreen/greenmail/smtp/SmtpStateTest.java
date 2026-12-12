package com.icegreen.greenmail.smtp;

import com.icegreen.greenmail.mail.MailAddress;
import com.icegreen.greenmail.smtp.auth.AuthenticationState;
import com.icegreen.greenmail.smtp.auth.LoginAuthenticationState;
import com.icegreen.greenmail.smtp.commands.AuthCommand;
import com.icegreen.greenmail.smtp.commands.DataCommand;
import com.icegreen.greenmail.smtp.commands.HeloCommand;
import com.icegreen.greenmail.smtp.commands.MailCommand;
import com.icegreen.greenmail.smtp.commands.NoopCommand;
import com.icegreen.greenmail.smtp.commands.QuitCommand;
import com.icegreen.greenmail.smtp.commands.RcptCommand;
import com.icegreen.greenmail.smtp.commands.RsetCommand;
import com.icegreen.greenmail.smtp.commands.StartTlsCommand;
import com.icegreen.greenmail.smtp.commands.VrfyCommand;
import org.junit.Test;

import static org.assertj.core.api.Assertions.assertThat;

public class SmtpStateTest {

    @Test
    public void initialStateDefaults() {
        SmtpState state = new SmtpState();

        assertThat(state.isGreeted()).isFalse();
        assertThat(state.isEhlo()).isFalse();
        assertThat(state.getHeloName()).isNull();
        assertThat(state.isAuthenticated()).isFalse();
        assertThat(state.getAuthenticationState()).isNull();
        assertThat(state.isMailTransactionActive()).isFalse();
        assertThat(state.hasRecipients()).isFalse();
        assertThat(state.getMessage()).isNotNull();
        assertThat(state.getMessage().getAuthenticationState()).isNull();
    }

    @Test
    public void clearMessagePreservesGreetingAndAuthenticationState() {
        SmtpState state = new SmtpState();
        AuthenticationState auth = new LoginAuthenticationState("alice", "secret");
        state.setHeloName("client.example");
        state.setEhlo(true);
        state.setAuthenticationState(auth);
        state.startMailTransaction();
        state.getMessage().setReturnPath(new MailAddress("sender@example.com"));
        state.getMessage().addRecipient(new MailAddress("rcpt@example.com"));

        assertThat(state.isGreeted()).isTrue();
        assertThat(state.isAuthenticated()).isTrue();
        assertThat(state.isMailTransactionActive()).isTrue();
        assertThat(state.hasRecipients()).isTrue();
        assertThat(state.getMessage().getAuthenticationState()).isSameAs(auth);

        state.clearMessage();

        assertThat(state.isGreeted()).isTrue();
        assertThat(state.isEhlo()).isTrue();
        assertThat(state.getHeloName()).isEqualTo("client.example");
        assertThat(state.isAuthenticated()).isTrue();
        assertThat(state.getAuthenticationState()).isSameAs(auth);
        assertThat(state.getMessage().getAuthenticationState()).isSameAs(auth);
        assertThat(state.isMailTransactionActive()).isFalse();
        assertThat(state.hasRecipients()).isFalse();
    }

    @Test
    public void resetSessionClearsAllState() {
        SmtpState state = new SmtpState();
        state.setHeloName("client.example");
        state.setEhlo(true);
        state.setAuthenticationState(new LoginAuthenticationState("alice", "secret"));
        state.startMailTransaction();
        state.getMessage().addRecipient(new MailAddress("rcpt@example.com"));

        state.resetSession();

        assertThat(state.isGreeted()).isFalse();
        assertThat(state.isEhlo()).isFalse();
        assertThat(state.getHeloName()).isNull();
        assertThat(state.isAuthenticated()).isFalse();
        assertThat(state.getAuthenticationState()).isNull();
        assertThat(state.getMessage().getAuthenticationState()).isNull();
        assertThat(state.isMailTransactionActive()).isFalse();
        assertThat(state.hasRecipients()).isFalse();
    }

    @Test
    public void commandCheckStateFollowsSessionAndTransactionTransitions() {
        SmtpState state = new SmtpState();
        AuthCommand authCommand = new AuthCommand();
        MailCommand mailCommand = new MailCommand();
        RcptCommand rcptCommand = new RcptCommand();
        DataCommand dataCommand = new DataCommand();
        StartTlsCommand startTlsCommand = new StartTlsCommand();

        // Always-valid commands (including before HELO/EHLO)
        assertThat(new HeloCommand().checkState(state)).isNull();
        assertThat(new RsetCommand().checkState(state)).isNull();
        assertThat(new NoopCommand().checkState(state)).isNull();
        assertThat(new VrfyCommand().checkState(state)).isNull();
        assertThat(new QuitCommand().checkState(state)).isNull();

        // Before HELO/EHLO
        assertThat(startTlsCommand.checkState(state)).isNull();
        assertThat(authCommand.checkState(state)).isEqualTo("503 Send HELO/EHLO first");
        assertThat(mailCommand.checkState(state)).isEqualTo("503 Send HELO/EHLO first");
        assertThat(rcptCommand.checkState(state)).isEqualTo("503 MAIL must come before RCPT");
        assertThat(dataCommand.checkState(state)).isEqualTo("503 MAIL command required");

        // After HELO/EHLO, before MAIL
        state.setHeloName("client.example");
        assertThat(startTlsCommand.checkState(state)).isNull();
        assertThat(authCommand.checkState(state)).isNull();
        assertThat(mailCommand.checkState(state)).isNull();
        assertThat(rcptCommand.checkState(state)).isEqualTo("503 MAIL must come before RCPT");
        assertThat(dataCommand.checkState(state)).isEqualTo("503 MAIL command required");

        // After MAIL (including null reverse-path with returnPath == null)
        state.startMailTransaction();
        assertThat(startTlsCommand.checkState(state)).isEqualTo("503 STARTTLS not permitted during mail transaction");
        assertThat(authCommand.checkState(state)).isEqualTo("503 AUTH not permitted during mail transaction");
        assertThat(mailCommand.checkState(state)).isEqualTo("503 Nested MAIL command");
        assertThat(rcptCommand.checkState(state)).isNull();
        assertThat(dataCommand.checkState(state)).isEqualTo("503 RCPT command(s) required");

        // After RCPT
        state.getMessage().addRecipient(new MailAddress("rcpt@example.com"));
        assertThat(startTlsCommand.checkState(state)).isEqualTo("503 STARTTLS not permitted during mail transaction");
        assertThat(authCommand.checkState(state)).isEqualTo("503 AUTH not permitted during mail transaction");
        assertThat(mailCommand.checkState(state)).isEqualTo("503 Nested MAIL command");
        assertThat(rcptCommand.checkState(state)).isNull();
        assertThat(dataCommand.checkState(state)).isNull();

        // After RSET / DATA completion and authentication
        state.clearMessage();
        assertThat(startTlsCommand.checkState(state)).isNull();
        assertThat(authCommand.checkState(state)).isNull();
        assertThat(mailCommand.checkState(state)).isNull();
        state.setAuthenticationState(new LoginAuthenticationState("alice", "secret"));
        assertThat(authCommand.checkState(state)).isEqualTo(AuthCommand.AUTH_ALREADY_AUTHENTICATED);

        // After STARTTLS session reset, HELO/EHLO is required again
        state.resetSession();
        assertThat(authCommand.checkState(state)).isEqualTo("503 Send HELO/EHLO first");
        assertThat(mailCommand.checkState(state)).isEqualTo("503 Send HELO/EHLO first");
    }
}
