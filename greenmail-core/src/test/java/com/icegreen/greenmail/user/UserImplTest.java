package com.icegreen.greenmail.user;

import com.icegreen.greenmail.imap.ImapHostManager;
import com.icegreen.greenmail.imap.ImapHostManagerImpl;
import com.icegreen.greenmail.store.InMemoryStore;
import com.icegreen.greenmail.util.GreenMailUtil;
import com.icegreen.greenmail.util.ServerSetupTest;
import jakarta.mail.internet.MimeMessage;
import org.junit.Test;

import java.util.HashSet;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

public class UserImplTest {

    @Test
    public void testEqualsAndHashCodeWithCollidingRawEmailHashes() throws Exception {
        String emailA = "Aa@example.com";
        String emailB = "BB@example.com";
        // Verify the two raw email strings collide under String.hashCode()
        assertThat(emailA.hashCode()).isEqualTo(emailB.hashCode());

        UserImpl userA = new UserImpl(emailA, "userA", "pwdA", null);
        UserImpl userB = new UserImpl(emailB, "userB", "pwdB", null);

        assertThat(userA)
            .isNotEqualTo(userB)
            .isEqualTo(userA);
        assertThat(userB).isNotEqualTo(userA);
        assertThat(userA.getEmail()).isEqualTo(emailA);
        assertThat(userB.getEmail()).isEqualTo(emailB);
        assertThat(userA.getQualifiedMailboxName())
            .isNotEqualTo(userB.getQualifiedMailboxName());

        Set<UserImpl> users = new HashSet<>();
        users.add(userA);
        users.add(userB);
        assertThat(users).containsExactlyInAnyOrder(userA, userB);

        // Both users can coexist in UserManager / ImapHostManager with separate mailboxes
        ImapHostManager imapHostManager = new ImapHostManagerImpl(new InMemoryStore());
        UserManager userManager = new UserManager(imapHostManager);
        GreenMailUser managedA = userManager.createUser(emailA, "userA", "pwdA");
        GreenMailUser managedB = userManager.createUser(emailB, "userB", "pwdB");

        MimeMessage msg = GreenMailUtil.createTextEmail(
            emailA, "sender@example.com", "sub", "body", ServerSetupTest.SMTP);
        managedA.deliver(msg);

        assertThat(imapHostManager.getInbox(managedA).getMessageCount()).isEqualTo(1);
        assertThat(imapHostManager.getInbox(managedB).getMessageCount()).isZero();
    }

    @Test
    public void testEqualsAndQualifiedMailboxNameWithNormalizedHashCodeCollision() throws Exception {
        // Both already normalized (trimmed lowercase) emails share the exact same String.hashCode()
        String email1 = "ollpadob@example.com";
        String email2 = "qcswcvao@example.com";
        assertThat(email1.hashCode()).isEqualTo(email2.hashCode());

        UserImpl user1 = new UserImpl(email1, "u1", "pwd1", null);
        UserImpl user2 = new UserImpl(email2, "u2", "pwd2", null);

        assertThat(user1.hashCode()).isEqualTo(user2.hashCode());
        assertThat(user1).isNotEqualTo(user2);
        assertThat(user2).isNotEqualTo(user1);
        assertThat(user1.getQualifiedMailboxName())
            .isNotEqualTo(user2.getQualifiedMailboxName());

        Set<UserImpl> users = new HashSet<>();
        users.add(user1);
        users.add(user2);
        assertThat(users).containsExactlyInAnyOrder(user1, user2);

        ImapHostManager imapHostManager = new ImapHostManagerImpl(new InMemoryStore());
        UserManager userManager = new UserManager(imapHostManager);
        GreenMailUser managed1 = userManager.createUser(email1, "u1", "pwd1");
        GreenMailUser managed2 = userManager.createUser(email2, "u2", "pwd2");

        assertThat(imapHostManager.getInbox(managed1)).isNotSameAs(imapHostManager.getInbox(managed2));
    }

    @Test
    public void testCaseInsensitiveAndTrimmedEqualsHashCodeAndQualifiedMailboxName() {
        UserImpl mixed = new UserImpl("Aa@example.com", "login1", "pwd1", null);
        UserImpl lower = new UserImpl("aa@example.com", "login2", "pwd2", null);
        UserImpl upper = new UserImpl("AA@EXAMPLE.COM", "login3", "pwd3", null);
        UserImpl padded = new UserImpl(" Aa@example.com ", "login4", "pwd4", null);

        assertThat(mixed)
            .isEqualTo(lower)
            .isEqualTo(upper)
            .isEqualTo(padded);
        assertThat(lower).isEqualTo(mixed);
        assertThat(upper).isEqualTo(lower);
        assertThat(padded).isEqualTo(upper);

        assertThat(mixed.hashCode())
            .isEqualTo(lower.hashCode())
            .isEqualTo(upper.hashCode())
            .isEqualTo(padded.hashCode());
        assertThat(mixed.getQualifiedMailboxName())
            .isEqualTo(lower.getQualifiedMailboxName())
            .isEqualTo(upper.getQualifiedMailboxName())
            .isEqualTo(padded.getQualifiedMailboxName());

        // Original email value is preserved
        assertThat(mixed.getEmail()).isEqualTo("Aa@example.com");
        assertThat(lower.getEmail()).isEqualTo("aa@example.com");
    }

    @Test
    public void testEqualsEdgeCasesAndNullEmailValidation() {
        UserImpl user = new UserImpl("Aa@example.com", "login", "pwd", null);

        assertThat(user.equals(user)).isTrue();
        assertThat(user.equals(null)).isFalse();
        assertThat(user.equals("Aa@example.com")).isFalse();
        assertThat(user.getQualifiedMailboxName())
            .isNotEmpty()
            .doesNotContain(".")
            .doesNotContain("*")
            .doesNotContain("%");

        assertThatThrownBy(() -> new UserImpl(null, "login", "pwd", null))
            .isInstanceOf(NullPointerException.class);
    }
}
