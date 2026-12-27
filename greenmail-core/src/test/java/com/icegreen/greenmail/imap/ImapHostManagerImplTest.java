package com.icegreen.greenmail.imap;

import com.icegreen.greenmail.store.FolderException;
import com.icegreen.greenmail.store.InMemoryStore;
import com.icegreen.greenmail.store.MailFolder;
import com.icegreen.greenmail.user.GreenMailUser;
import com.icegreen.greenmail.user.UserImpl;
import com.icegreen.greenmail.util.GreenMailUtil;
import org.junit.Before;
import org.junit.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

public class ImapHostManagerImplTest {

    private ImapHostManagerImpl host;
    private GreenMailUser alice;
    private GreenMailUser bob;

    @Before
    public void setUp() throws FolderException {
        host = new ImapHostManagerImpl(new InMemoryStore());
        alice = new UserImpl("alice@localhost", "alice", "pwd", host);
        bob = new UserImpl("bob@localhost", "bob", "pwd", host);
        host.createPrivateMailAccount(alice);
        host.createPrivateMailAccount(bob);
    }

    @Test
    public void namespaceRootsAndAccountRootsAreNotAccessibleAsMailboxes() throws Exception {
        String aliceNs = ImapConstants.USER_NAMESPACE + "." + alice.getQualifiedMailboxName();
        String bobNs = ImapConstants.USER_NAMESPACE + "." + bob.getQualifiedMailboxName();
        host.createMailbox(alice, "Work");
        host.subscribe(alice, "Work");

        String[] inaccessible = {
            null,
            "",
            ".",
            "..",
            "#mail",
            "#MAIL",
            "#mail.",
            aliceNs,
            aliceNs.toUpperCase(),
            aliceNs + ".",
            "#other",
            "#other." + alice.getQualifiedMailboxName() + ".INBOX",
            bobNs,
            bobNs + ".INBOX"
        };

        for (String name : inaccessible) {
            assertThat(host.getFolder(alice, name)).as("getFolder(%s)", name).isNull();
            assertThatThrownBy(() -> host.getFolder(alice, name, true))
                .as("getFolder(%s, mustExist=true)", name)
                .isInstanceOf(FolderException.class);
            assertThatThrownBy(() -> host.createMailbox(alice, name))
                .as("createMailbox(%s)", name)
                .isInstanceOf(FolderException.class);
            assertThatThrownBy(() -> host.deleteMailbox(alice, name))
                .as("deleteMailbox(%s)", name)
                .isInstanceOf(FolderException.class);
            assertThatThrownBy(() -> host.subscribe(alice, name))
                .as("subscribe(%s)", name)
                .isInstanceOf(FolderException.class);
            assertThatThrownBy(() -> host.unsubscribe(alice, name))
                .as("unsubscribe(%s)", name)
                .isInstanceOf(FolderException.class);
            assertThatThrownBy(() -> host.renameMailbox(alice, name, "Renamed"))
                .as("renameMailbox(%s -> Renamed)", name)
                .isInstanceOf(FolderException.class);
            assertThatThrownBy(() -> host.renameMailbox(alice, "Work", name))
                .as("renameMailbox(Work -> %s)", name)
                .isInstanceOf(FolderException.class);
            assertThat(host.listMailboxes(alice, name)).as("listMailboxes(%s)", name).isEmpty();
            assertThat(host.listSubscribedMailboxes(alice, name))
                .as("listSubscribedMailboxes(%s)", name).isEmpty();
        }

        for (String pattern : new String[]{"#mail.*", "#mail.%", bobNs + ".*", "#other.*"}) {
            assertThat(host.listMailboxes(alice, pattern)).as("listMailboxes(%s)", pattern).isEmpty();
            assertThat(host.listSubscribedMailboxes(alice, pattern))
                .as("listSubscribedMailboxes(%s)", pattern).isEmpty();
        }

        // Alice's account and Bob's account remain untouched
        assertThat(host.getInbox(alice)).isNotNull();
        assertThat(host.getFolder(alice, "Work")).isNotNull();
        assertThat(host.getInbox(bob)).isNotNull();
    }

    @Test
    public void nullUserIsSafelyRejected() throws Exception {
        assertThat(host.getFolder(null, "INBOX")).isNull();
        assertThat(host.listMailboxes(null, "*")).isEmpty();
        assertThat(host.listSubscribedMailboxes(null, "*")).isEmpty();
    }

    @Test
    public void inboxCaseNormalizationAcrossRelativeAndQualifiedNames() throws Exception {
        String aliceNs = ImapConstants.USER_NAMESPACE + "." + alice.getQualifiedMailboxName();
        MailFolder inbox = host.getInbox(alice);
        assertThat(inbox).isNotNull();

        for (String variant : new String[]{
            "INBOX", "inbox", "InBoX",
            aliceNs + ".INBOX", aliceNs + ".inbox", aliceNs.toUpperCase() + ".InBoX"
        }) {
            assertThat(host.getFolder(alice, variant)).as("getFolder(%s)", variant).isSameAs(inbox);
            assertThatThrownBy(() -> host.createMailbox(alice, variant))
                .as("createMailbox(%s)", variant)
                .isInstanceOf(FolderException.class);
            assertThatThrownBy(() -> host.deleteMailbox(alice, variant))
                .as("deleteMailbox(%s)", variant)
                .isInstanceOf(FolderException.class);
        }

        // Inferior under lowercase inbox resolves under canonical INBOX
        MailFolder sub = host.createMailbox(alice, "inbox.Sub");
        assertThat(sub.getFullName()).isEqualTo(aliceNs + ".INBOX.Sub");
        assertThat(host.getFolder(alice, "INBOX.Sub")).isSameAs(sub);
        assertThat(host.getFolder(alice, "inbox.sub")).isSameAs(sub);
        assertThat(host.getFolder(alice, aliceNs + ".inbox.Sub")).isSameAs(sub);

        // Renaming lowercase / qualified INBOX triggers special RFC 3501 §6.3.5 behavior
        inbox.store(GreenMailUtil.newMimeMessage("From: a@localhost\r\nSubject: Hi\r\n\r\nBody"));
        host.renameMailbox(alice, aliceNs + ".inbox", "Archive");
        assertThat(inbox.getMessageCount()).isZero();
        assertThat(host.getFolder(alice, "Archive").getMessageCount()).isEqualTo(1);
        assertThat(host.getFolder(alice, "INBOX.Sub")).isSameAs(sub);
    }

    @Test
    public void hierarchyDelimiterEdgeCases() throws Exception {
        String aliceNs = ImapConstants.USER_NAMESPACE + "." + alice.getQualifiedMailboxName();

        // RFC 3501 §6.3.3: CREATE ignores a single trailing hierarchy delimiter
        MailFolder single = host.createMailbox(alice, "Trail.");
        assertThat(single.getFullName()).isEqualTo(aliceNs + ".Trail");
        assertThat(single.isSelectable()).isTrue();

        MailFolder nested = host.createMailbox(alice, "Parent.Child.");
        assertThat(nested.getFullName()).isEqualTo(aliceNs + ".Parent.Child");
        assertThat(nested.isSelectable()).isTrue();

        MailFolder qualified = host.createMailbox(alice, aliceNs + ".Qualified.");
        assertThat(qualified.getFullName()).isEqualTo(aliceNs + ".Qualified");
        assertThat(qualified.isSelectable()).isTrue();

        // Double trailing, leading, or consecutive delimiters are rejected even in CREATE
        for (String invalidCreate : new String[]{
            "INBOX.", "inbox.", "Double..", ".Leading", "A..B",
            aliceNs + "..Bad", "#mail.." + alice.getQualifiedMailboxName() + ".Bad",
            aliceNs + ".Bad.."
        }) {
            assertThatThrownBy(() -> host.createMailbox(alice, invalidCreate))
                .as("createMailbox(%s)", invalidCreate)
                .isInstanceOf(FolderException.class);
        }

        // Non-CREATE operations reject trailing, leading, and consecutive delimiters
        host.subscribe(alice, "Trail");
        for (String invalidName : new String[]{
            "Trail.", "Trail..", ".Trail", "Parent..Child", "INBOX.", ".INBOX", "INBOX..",
            aliceNs + ".Trail.", aliceNs + "..Trail"
        }) {
            assertThat(host.getFolder(alice, invalidName)).as("getFolder(%s)", invalidName).isNull();
            assertThatThrownBy(() -> host.deleteMailbox(alice, invalidName))
                .as("deleteMailbox(%s)", invalidName)
                .isInstanceOf(FolderException.class);
            assertThatThrownBy(() -> host.subscribe(alice, invalidName))
                .as("subscribe(%s)", invalidName)
                .isInstanceOf(FolderException.class);
            assertThatThrownBy(() -> host.unsubscribe(alice, invalidName))
                .as("unsubscribe(%s)", invalidName)
                .isInstanceOf(FolderException.class);
            assertThatThrownBy(() -> host.renameMailbox(alice, invalidName, "Target"))
                .as("renameMailbox(%s -> Target)", invalidName)
                .isInstanceOf(FolderException.class);
            assertThatThrownBy(() -> host.renameMailbox(alice, "Trail", invalidName))
                .as("renameMailbox(Trail -> %s)", invalidName)
                .isInstanceOf(FolderException.class);
            assertThat(host.listMailboxes(alice, invalidName)).as("listMailboxes(%s)", invalidName).isEmpty();
            assertThat(host.listSubscribedMailboxes(alice, invalidName))
                .as("listSubscribedMailboxes(%s)", invalidName).isEmpty();
        }

        assertThat(host.listMailboxes(alice, ".*")).isEmpty();
        assertThat(host.listSubscribedMailboxes(alice, ".*")).isEmpty();
        assertThat(host.listSubscribedMailboxes(alice, "*")).containsExactly(single);
    }

    @Test
    public void deletePrivateMailAccountIsIdempotent() {
        host.deletePrivateMailAccount(alice);
        assertThat(host.getInbox(alice)).isNull();

        // Calling a second time must not fail with NullPointerException
        host.deletePrivateMailAccount(alice);
        assertThat(host.getInbox(alice)).isNull();
        assertThat(host.getInbox(bob)).isNotNull();
    }
}
