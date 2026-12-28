package com.icegreen.greenmail.imap;

import com.icegreen.greenmail.junit.GreenMailRule;
import com.icegreen.greenmail.user.GreenMailUser;
import com.icegreen.greenmail.util.GreenMailUtil;
import com.icegreen.greenmail.util.ServerSetupTest;
import jakarta.mail.FetchProfile;
import jakarta.mail.Folder;
import jakarta.mail.Message;
import jakarta.mail.Session;
import jakarta.mail.Store;
import jakarta.mail.UIDFolder;
import org.eclipse.angus.mail.imap.IMAPFolder;
import org.junit.Rule;
import org.junit.Test;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Regression test for <a href="https://github.com/greenmail-mail-test/greenmail/issues/1105">#1105</a>
 * <p>
 * When session B expunges a message while session A has the same folder selected,
 * session A's message sequence numbers must remain stable until the server sends
 * session A the EXPUNGE response. Per RFC 3501 §7.4.1 (and RFC 9051 §7.5.1),
 * EXPUNGE may not be sent during FETCH, STORE or SEARCH at all.
 */
public class ImapSequenceNumberExpungeTest {

    @Rule
    public final GreenMailRule greenMail = new GreenMailRule(ServerSetupTest.SMTP_IMAP);

    /**
     * Session A has INBOX selected with 10 messages. Session B expunges message 1.
     * Session A then fetches messages by UID range 6-10. The fetched messages must
     * retain their original UIDs (UID 6 maps to "message 6", not "message 5").
     * <p>
     * The bug: after session B expunges message 1, session A's FETCH returns
     * renumbered sequence numbers (msn 6 carries UID 7, etc.) before the EXPUNGE
     * is sent to session A. This causes the client to associate UIDs with the
     * wrong messages.
     */
    @Test
    public void fetchByUidRange_preservesUidMapping_afterOtherSessionExpunges() throws Exception {
        // Setup: deliver 10 messages
        GreenMailUser user = greenMail.setUser("a@localhost", "a", "secret");
        for (int n = 1; n <= 10; n++) {
            user.deliver(GreenMailUtil.createTextEmail("a@localhost", "b@localhost",
                "message " + n, "body " + n, greenMail.getSmtp().getServerSetup()));
        }
        assertThat(greenMail.waitForIncomingEmail(1000, 10)).isTrue();

        Properties props = new Properties();
        Session session = Session.getInstance(props);
        int port = greenMail.getImap().getPort();

        // Session A: open folder and fetch messages by UID range 6-10
        try (Store storeA = session.getStore("imap")) {
            storeA.connect("127.0.0.1", port, "a", "secret");
            try (IMAPFolder folderA = (IMAPFolder) storeA.getFolder("INBOX")) {
                folderA.open(Folder.READ_WRITE);

                // Session B: expunge message 1
                try (Store storeB = session.getStore("imap")) {
                    storeB.connect("127.0.0.1", port, "a", "secret");
                    Folder folderB = storeB.getFolder("INBOX");
                    folderB.open(Folder.READ_WRITE);
                    try {
                        folderB.getMessage(1).setFlag(jakarta.mail.Flags.Flag.DELETED, true);
                        folderB.close(true);
                    } finally {
                        if (folderB.isOpen()) {
                            folderB.close(false);
                        }
                    }
                }

                // Session A: fetch by UID range 6-10
                Message[] messages = folderA.getMessagesByUID(6, 10);

                // Each message should retain its original UID-to-subject mapping
                // UID 6 -> "message 6", UID 7 -> "message 7", etc.
                for (int i = 0; i < messages.length; i++) {
                    long uid = folderA.getUID(messages[i]);
                    String subject = messages[i].getSubject();
                    int expectedUid = 6 + i;
                    assertThat(subject)
                        .as("UID %d should map to 'message %d', but got '%s'", uid, expectedUid, subject)
                        .isEqualTo("message " + expectedUid);
                }
            }
        }
    }

    /**
     * Session A has INBOX selected with 10 messages. Session B expunges message 1.
     * Session A then fetches with UID FETCH 1:10 (UID). The EXPUNGE response must
     * arrive before any FETCH response that uses the new (renumbered) sequence numbers,
     * or the FETCH responses must use the old (pre-expunge) sequence numbers.
     * <p>
     * After the fetch, getMessageByUID(6) should return the message with subject
     * "message 6", not "message 5".
     */
    @Test
    public void uidFetch_preservesUidMapping_afterOtherSessionExpunges() throws Exception {
        // Setup: deliver 10 messages
        GreenMailUser user = greenMail.setUser("a@localhost", "a", "secret");
        for (int n = 1; n <= 10; n++) {
            user.deliver(GreenMailUtil.createTextEmail("a@localhost", "b@localhost",
                "message " + n, "body " + n, greenMail.getSmtp().getServerSetup()));
        }
        assertThat(greenMail.waitForIncomingEmail(1000, 10)).isTrue();

        Properties props = new Properties();
        Session session = Session.getInstance(props);
        int port = greenMail.getImap().getPort();

        // Session A: open folder
        try (Store storeA = session.getStore("imap")) {
            storeA.connect("127.0.0.1", port, "a", "secret");
            try (IMAPFolder folderA = (IMAPFolder) storeA.getFolder("INBOX")) {
                folderA.open(Folder.READ_WRITE);

                // Session B: expunge message 1
                try (Store storeB = session.getStore("imap")) {
                    storeB.connect("127.0.0.1", port, "a", "secret");
                    Folder folderB = storeB.getFolder("INBOX");
                    folderB.open(Folder.READ_WRITE);
                    try {
                        folderB.getMessage(1).setFlag(jakarta.mail.Flags.Flag.DELETED, true);
                        folderB.close(true);
                    } finally {
                        if (folderB.isOpen()) {
                            folderB.close(false);
                        }
                    }
                }

                // Session A: fetch with UID profile to trigger UID FETCH
                FetchProfile fp = new FetchProfile();
                fp.add(FetchProfile.Item.ENVELOPE);
                fp.add(UIDFolder.FetchProfileItem.UID);

                // First fetch a range to trigger the renumbering issue
                Message[] range = folderA.getMessagesByUID(6, 10);
                folderA.fetch(range, fp);

                // Now getMessagesByUID(1, 10) triggers UID FETCH 1:10 (UID)
                // which sends FETCH lines in new numbers, then * 1 EXPUNGE
                folderA.getMessagesByUID(1, 10);

                // getMessageByUID(6) should return "message 6", not "message 5"
                Message m = folderA.getMessageByUID(6);
                assertThat(m.getSubject())
                    .as("getMessageByUID(6) should return 'message 6', not 'message 5'")
                    .isEqualTo("message 6");
            }
        }
    }

    /**
     * When session B expunges multiple messages (e.g. MSN 1 and 3, expunged in reverse order
     * by ListBasedStoredMessageCollection), session A's client-visible MSNs for STORE and FETCH
     * must remain stable (D stays MSN 4 until NOOP delivers the EXPUNGEs), and STORE flag updates
     * must report client-visible MSN 4 without emitting EXPUNGE (RFC 3501 §7.4.1).
     */
    @Test
    public void multiMessageExpunge_preservesClientVisibleMsnsInStoreAndFetch() throws Exception {
        GreenMailUser user = greenMail.setUser("a@localhost", "a", "secret");
        for (int n = 1; n <= 4; n++) {
            user.deliver(GreenMailUtil.createTextEmail("a@localhost", "b@localhost",
                "message " + n, "body " + n, greenMail.getSmtp().getServerSetup()));
        }
        assertThat(greenMail.waitForIncomingEmail(1000, 4)).isTrue();

        String host = greenMail.getImap().getBindTo();
        int port = greenMail.getImap().getPort();
        String crlf = "\r\n";

        try (Socket sockA = new Socket(host, port);
             OutputStream outA = sockA.getOutputStream();
             BufferedReader inA = new BufferedReader(new InputStreamReader(sockA.getInputStream(), StandardCharsets.US_ASCII));
             Socket sockB = new Socket(host, port);
             OutputStream outB = sockB.getOutputStream();
             BufferedReader inB = new BufferedReader(new InputStreamReader(sockB.getInputStream(), StandardCharsets.US_ASCII))) {
            sockA.setSoTimeout(5000);
            sockB.setSoTimeout(5000);
            assertThat(inA.readLine()).startsWith("* OK ");
            assertThat(inB.readLine()).startsWith("* OK ");

            send(outA, "a1 LOGIN a secret" + crlf);
            assertThat(lastLine(readUntilTag(inA, "a1"))).startsWith("a1 OK ");
            send(outA, "a2 SELECT INBOX" + crlf);
            assertThat(readUntilTag(inA, "a2")).contains("* 4 EXISTS");

            // Session B expunges messages 1 and 3
            send(outB, "b1 LOGIN a secret" + crlf);
            assertThat(lastLine(readUntilTag(inB, "b1"))).startsWith("b1 OK ");
            send(outB, "b2 SELECT INBOX" + crlf);
            assertThat(lastLine(readUntilTag(inB, "b2"))).startsWith("b2 OK ");
            send(outB, "b3 STORE 1,3 +FLAGS (\\Deleted)" + crlf);
            assertThat(lastLine(readUntilTag(inB, "b3"))).startsWith("b3 OK ");
            send(outB, "b4 EXPUNGE" + crlf);
            assertThat(lastLine(readUntilTag(inB, "b4"))).startsWith("b4 OK ");

            // Session A runs STORE 4 +FLAGS (\Flagged): must report MSN 4 and suppress EXPUNGE
            send(outA, "a3 STORE 4 +FLAGS (\\Flagged)" + crlf);
            List<String> storeLines = readUntilTag(inA, "a3");
            assertThat(storeLines).contains("* 4 FETCH (FLAGS (\\Flagged))");
            assertThat(storeLines).noneMatch(l -> l.endsWith(" EXPUNGE"));

            // Session A runs FETCH 1:4 (UID FLAGS): surviving messages stay at client MSNs 2 and 4
            send(outA, "a4 FETCH 1:4 (UID FLAGS)" + crlf);
            List<String> fetchLines = readUntilTag(inA, "a4");
            assertThat(fetchLines).anyMatch(l -> l.startsWith("* 2 FETCH (") && l.contains("UID 2"));
            assertThat(fetchLines).anyMatch(l -> l.startsWith("* 4 FETCH (") && l.contains("UID 4") && l.contains("\\Flagged"));
            assertThat(fetchLines).noneMatch(l -> l.endsWith(" EXPUNGE"));

            // NOOP delivers pending EXPUNGEs; afterwards UID 4 is at MSN 2
            send(outA, "a5 NOOP" + crlf);
            List<String> noopLines = readUntilTag(inA, "a5");
            assertThat(noopLines).filteredOn(l -> l.endsWith(" EXPUNGE")).hasSize(2);

            send(outA, "a6 FETCH 2 (UID FLAGS)" + crlf);
            List<String> postExpungeFetch = readUntilTag(inA, "a6");
            assertThat(postExpungeFetch).anyMatch(l -> l.startsWith("* 2 FETCH (") && l.contains("UID 4") && l.contains("\\Flagged"));
        }
    }

    private static void send(OutputStream out, String command) throws IOException {
        out.write(command.getBytes(StandardCharsets.US_ASCII));
        out.flush();
    }

    private static String lastLine(List<String> lines) {
        return lines.get(lines.size() - 1);
    }

    private static List<String> readUntilTag(BufferedReader in, String tag) throws IOException {
        List<String> lines = new ArrayList<>();
        String line;
        while ((line = in.readLine()) != null) {
            lines.add(line);
            if (line.startsWith(tag + " ")) {
                break;
            }
        }
        return lines;
    }
}
