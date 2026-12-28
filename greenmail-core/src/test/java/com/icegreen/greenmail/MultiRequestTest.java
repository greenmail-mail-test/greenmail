/* -------------------------------------------------------------------
* Copyright (c) 2007 Wael Chatila / Icegreen Technologies. All Rights Reserved.
* This software is released under the Apache license 2.0
* -------------------------------------------------------------------
*/
package com.icegreen.greenmail;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import com.icegreen.greenmail.junit.GreenMailRule;
import com.icegreen.greenmail.server.AbstractServer;
import com.icegreen.greenmail.util.GreenMailUtil;
import com.icegreen.greenmail.util.Retriever;
import com.icegreen.greenmail.util.ServerSetup;
import com.icegreen.greenmail.util.ServerSetupTest;
import org.junit.Rule;
import org.junit.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Test multiple senders and receivers using all available protocols
 */
public class MultiRequestTest {
    protected final static Logger log = LoggerFactory.getLogger(MultiRequestTest.class);

    @Rule
    public final GreenMailRule greenMail = new GreenMailRule(ServerSetupTest.ALL);

    @Test
    public void test20Senders() throws Exception {
        final int num = 20;
        addUsers(num);
        ExecutorService senders = Executors.newFixedThreadPool(num);
        try {
            List<Future<?>> senderFutures = submitSenders(senders, num);
            final int tot = (num * (num + 1) / 2);
            assertThat(greenMail.waitForIncomingEmail(15000, tot)).isTrue();
            awaitAll(senderFutures, 15, TimeUnit.SECONDS);
            // No more mails can arrive now
            assertThat(greenMail.waitForIncomingEmail(1000, tot + 1)).isFalse();
        } finally {
            shutdownAndAwait(senders);
        }
    }

    @Test
    public void test20Senders20x4Retrievers() throws Exception {
        final int num = 20;
        addUsers(num);
        ExecutorService senders = Executors.newFixedThreadPool(num);
        ExecutorService retrievers = Executors.newFixedThreadPool(num * 4);
        try {
            List<Future<?>> senderFutures = submitSenders(senders, num);

            // Now wait for senders to finish and mails to arrive
            final int sentMessages = (num * (num + 1) / 2);
            assertThat(greenMail.waitForIncomingEmail(15000, sentMessages)).isTrue();
            awaitAll(senderFutures, 15, TimeUnit.SECONDS);

            // Then start receivers
            List<Future<Integer>> retrieverFutures = submitRetrievers(retrievers, num);

            // Every message is received four times since there are four receivers for every mail account
            assertThat(sumRetrievedCounts(retrieverFutures, 20, TimeUnit.SECONDS)).isEqualTo(sentMessages * 4);

            // But the total number of messages sent is still the same as above
            assertThat(greenMail.waitForIncomingEmail(5000, sentMessages)).isTrue();
        } finally {
            shutdownAndAwait(retrievers);
            shutdownAndAwait(senders);
        }
    }

    @Test
    public void test20Senders20x4RetrieversAtTheSameTime() throws Exception {
        final int num = 20;
        addUsers(num);
        ExecutorService senders = Executors.newFixedThreadPool(num);
        ExecutorService retrievers = Executors.newFixedThreadPool(num * 4);
        try {
            List<Future<?>> senderFutures = submitSenders(senders, num);

            // Start receivers at the same time senders are also started
            List<Future<Integer>> retrieverFutures = submitRetrievers(retrievers, num);

            final int sentMessages = (num * (num + 1) / 2);
            awaitAll(senderFutures, 30, TimeUnit.SECONDS);
            // Every message is received four times since there are four receivers for every mail account
            assertThat(sumRetrievedCounts(retrieverFutures, 30, TimeUnit.SECONDS)).isEqualTo(sentMessages * 4);

            // Correct number of received messages
            assertThat(greenMail.waitForIncomingEmail(5000, sentMessages)).isTrue();
        } finally {
            shutdownAndAwait(retrievers);
            shutdownAndAwait(senders);
        }
    }

    /**
     * Add [num] users, naming them from to1, to2, ..., to[num]
     *
     * @param num Number of users to create
     */
    private void addUsers(int num) {
        for (int i = 1; i <= num; i++) {
            final String newUserName = "to" + i;
            greenMail.setUser(newUserName, newUserName);
        }
    }

    /**
     * Submit n tasks that send messages to the addresses to1, to2, to3, ... Every account
     * receives the same number of messages as the suffix number suggests (to3 gets 3 messages)
     *
     * @param executor Executor to run sender tasks on
     * @param n        Number of accounts to fill
     * @return Futures for all submitted sender tasks
     */
    private List<Future<?>> submitSenders(ExecutorService executor, int n) {
        ServerSetup smtpSetup = greenMail.getSmtp().getServerSetup();
        List<Future<?>> futures = new ArrayList<>(n);
        for (int i = 1; i <= n; i++) {
            final String to = "to" + i;
            final int count = i;
            futures.add(executor.submit(() -> {
                for (int j = 0; j < count; j++) {
                    GreenMailUtil.sendTextEmail(to, "from@localhost", "subject", "body", smtpSetup);
                }
            }));
        }
        return futures;
    }

    /**
     * Submit receiver tasks that retrieve messages via IMAP, IMAPS, POP3, POP3S.
     *
     * @param executor Executor to run retriever tasks on
     * @param n        Number of accounts per protocol
     * @return Futures returning retrieved message counts
     */
    private List<Future<Integer>> submitRetrievers(ExecutorService executor, int n) {
        AbstractServer[] servers = {
            greenMail.getPop3(),
            greenMail.getImap(),
            greenMail.getPop3s(),
            greenMail.getImaps()
        };
        List<Future<Integer>> futures = new ArrayList<>(n * servers.length);
        for (AbstractServer server : servers) {
            for (int i = 1; i <= n; i++) {
                final String to = "to" + i;
                final int expectedCount = i;
                futures.add(executor.submit(() -> retrieveUntilExpected(to, server, expectedCount)));
            }
        }
        return futures;
    }

    private int retrieveUntilExpected(String to, AbstractServer server, int expectedCount) throws InterruptedException {
        // Try several times, as message might not have been sent yet
        // If message is not sent after timeout period we abort
        long deadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        int count = 0;
        while (System.nanoTime() < deadlineNanos) {
            try (Retriever r = new Retriever(server)) {
                count = r.getMessages(to, to).length;
                if (count == expectedCount) {
                    return count;
                }
            } catch (Exception e) {
                log.debug("Error retrieving messages, retrying", e);
            }
            Thread.sleep(200);
        }
        return count;
    }

    private void awaitAll(List<Future<?>> futures, long timeout, TimeUnit unit) throws Exception {
        long deadlineNanos = System.nanoTime() + unit.toNanos(timeout);
        for (Future<?> future : futures) {
            long remainingNanos = Math.max(1L, deadlineNanos - System.nanoTime());
            future.get(remainingNanos, TimeUnit.NANOSECONDS);
        }
    }

    private int sumRetrievedCounts(List<Future<Integer>> futures, long timeout, TimeUnit unit) throws Exception {
        long deadlineNanos = System.nanoTime() + unit.toNanos(timeout);
        int sum = 0;
        for (Future<Integer> future : futures) {
            long remainingNanos = Math.max(1L, deadlineNanos - System.nanoTime());
            sum += future.get(remainingNanos, TimeUnit.NANOSECONDS);
        }
        return sum;
    }

    private void shutdownAndAwait(ExecutorService executor) throws InterruptedException {
        executor.shutdownNow();
        assertThat(executor.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
    }
}
