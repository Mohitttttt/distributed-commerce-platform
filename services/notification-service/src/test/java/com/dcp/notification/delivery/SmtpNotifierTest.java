package com.dcp.notification.delivery;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.dcp.notification.FakeSmtpServer;
import java.net.ServerSocket;
import java.time.Duration;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** The minimal SMTP client against an in-process catcher (no Docker). */
class SmtpNotifierTest {

    static final FakeSmtpServer SMTP = FakeSmtpServer.shared();
    final SmtpNotifier notifier = new SmtpNotifier("127.0.0.1", SMTP.port(), "no-reply@dcp.test", "test.dcp.local",
            Duration.ofSeconds(2));

    static String address() {
        return "u" + UUID.randomUUID().toString().substring(0, 8) + "@dcp.test";
    }

    @Test
    void deliversAPlainTextMessageWithDotStuffing() {
        String to = address();
        notifier.deliver(new Message(UUID.randomUUID(), to, "Hello", "line one\n.starts with a dot\nend"));
        FakeSmtpServer.Received received = SMTP.to(to).getFirst();
        assertThat(received.from()).isEqualTo("no-reply@dcp.test");
        assertThat(received.data()).contains("Subject: Hello", "Content-Type: text/plain; charset=UTF-8",
                "\n.starts with a dot\n");
    }

    @Test
    void temporaryRepliesAreTransientAndRefusalsPermanent() {
        String busy = address();
        SMTP.failNext(busy, 1, "451 4.3.0 try again later");
        assertThatThrownBy(() -> notifier.deliver(new Message(UUID.randomUUID(), busy, "s", "b")))
                .isInstanceOfSatisfying(DeliveryException.class, e -> assertThat(e.permanent()).isFalse());
        String gone = address();
        SMTP.failAlways(gone, "550 5.1.1 no such mailbox");
        assertThatThrownBy(() -> notifier.deliver(new Message(UUID.randomUUID(), gone, "s", "b")))
                .isInstanceOfSatisfying(DeliveryException.class, e -> assertThat(e.permanent()).isTrue());
    }

    @Test
    void anUnreachableServerIsTransient() throws Exception {
        int closed;
        try (ServerSocket socket = new ServerSocket(0)) {
            closed = socket.getLocalPort();
        }
        SmtpNotifier down = new SmtpNotifier("127.0.0.1", closed, "no-reply@dcp.test", "h", Duration.ofSeconds(1));
        assertThatThrownBy(() -> down.deliver(new Message(UUID.randomUUID(), address(), "s", "b")))
                .isInstanceOfSatisfying(DeliveryException.class, e -> assertThat(e.permanent()).isFalse());
    }

    @Test
    void aServerThatTricklesItsRepliesIsCutOffByTheOverallDeadline() throws Exception {
        // Each continuation line arrives within the per-read timeout, so only the overall deadline
        // (8 x timeout, ADR-0009: shorter than the claim lease) ends the exchange.
        try (ServerSocket server = new ServerSocket(0)) {
            Thread trickle = Thread.ofVirtual().start(() -> {
                try (java.net.Socket client = server.accept()) {
                    java.io.OutputStream out = client.getOutputStream();
                    while (true) {
                        out.write("220-still greeting\r\n".getBytes(java.nio.charset.StandardCharsets.US_ASCII));
                        out.flush();
                        Thread.sleep(50);
                    }
                } catch (Exception closed) {
                    // the client gave up
                }
            });
            SmtpNotifier slow = new SmtpNotifier("127.0.0.1", server.getLocalPort(), "no-reply@dcp.test", "h",
                    Duration.ofMillis(100));
            long start = System.nanoTime();
            assertThatThrownBy(() -> slow.deliver(new Message(UUID.randomUUID(), address(), "s", "b")))
                    .isInstanceOfSatisfying(DeliveryException.class, e -> assertThat(e.permanent()).isFalse())
                    .hasMessageContaining("exceeded");
            assertThat(Duration.ofNanos(System.nanoTime() - start)).isBetween(Duration.ofMillis(700),
                    Duration.ofMillis(3000));
            trickle.interrupt();
        }
    }

    @Test
    void addressesThatCouldInjectCommandsOrHeadersAreRefusedPermanently() {
        for (String bad : new String[] {"a@b.test>\r\nRCPT TO:<x@y.test", "a b@dcp.test", "no-at-sign", null}) {
            assertThatThrownBy(() -> notifier.deliver(new Message(UUID.randomUUID(), bad, "s", "b"))).as(bad)
                    .isInstanceOfSatisfying(DeliveryException.class, e -> assertThat(e.permanent()).isTrue());
        }
        String content = notifier.content(new Message(UUID.randomUUID(), "a@dcp.test", "Hi\r\nBcc: x@evil.test", "b"));
        assertThat(content).doesNotContain("\r\nBcc:");
    }

    @Test
    void nonAsciiSubjectsAreEncoded() {
        assertThat(SmtpNotifier.encodeHeader("Bestellung bestätigt")).startsWith("=?UTF-8?B?").endsWith("?=");
        assertThat(SmtpNotifier.encodeHeader("plain")).isEqualTo("plain");
    }

    @Test
    void logDeliveryMasksTheAddress() {
        assertThat(LogNotifier.mask("jane.doe@dcp.test")).isEqualTo("j***@dcp.test");
        assertThat(LogNotifier.mask("broken")).isEqualTo("***");
    }
}
