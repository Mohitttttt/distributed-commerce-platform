package com.dcp.notification;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.time.Duration;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * An in-process SMTP catcher standing in for Mailpit in tests: it speaks just enough SMTP for
 * {@code SmtpNotifier}, records every accepted message, and can answer RCPT for a given recipient
 * with scripted failures (e.g. {@code 451} a few times, or {@code 550} always).
 */
public final class FakeSmtpServer implements AutoCloseable {

    public record Received(String from, String to, String data) {
    }

    private static FakeSmtpServer shared;

    private final ServerSocket server;
    private final ExecutorService workers = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "fake-smtp");
        t.setDaemon(true);
        return t;
    });
    private final List<Received> received = new CopyOnWriteArrayList<>();
    private final Map<String, Deque<String>> scripted = new ConcurrentHashMap<>();
    private final Map<String, String> always = new ConcurrentHashMap<>();
    private final Map<String, Stall> stalls = new ConcurrentHashMap<>();

    /** Holds the next RCPT for one address until {@link #release()}: a mail server mid-conversation. */
    public record Stall(CountDownLatch reached, CountDownLatch released) {

        public boolean awaitReached(Duration timeout) throws InterruptedException {
            return reached.await(timeout.toMillis(), TimeUnit.MILLISECONDS);
        }

        public void release() {
            released.countDown();
        }
    }

    public Stall stall(String address) {
        Stall stall = new Stall(new CountDownLatch(1), new CountDownLatch(1));
        stalls.put(address.toLowerCase(), stall);
        return stall;
    }

    public static synchronized FakeSmtpServer shared() {
        if (shared == null) {
            try {
                shared = new FakeSmtpServer();
            } catch (IOException e) {
                throw new IllegalStateException(e);
            }
        }
        return shared;
    }

    private FakeSmtpServer() throws IOException {
        server = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
        workers.submit(this::accept);
    }

    public int port() {
        return server.getLocalPort();
    }

    /** The next {@code times} RCPT commands for this address get {@code reply} (e.g. {@code 451 ...}). */
    public void failNext(String address, int times, String reply) {
        Deque<String> queue = scripted.computeIfAbsent(address.toLowerCase(), a -> new ArrayDeque<>());
        synchronized (queue) {
            for (int i = 0; i < times; i++) {
                queue.add(reply);
            }
        }
    }

    public void failAlways(String address, String reply) {
        always.put(address.toLowerCase(), reply);
    }

    public List<Received> to(String address) {
        return received.stream().filter(r -> r.to().equalsIgnoreCase(address)).toList();
    }

    private void accept() {
        while (!server.isClosed()) {
            try {
                Socket socket = server.accept();
                workers.submit(() -> session(socket));
            } catch (IOException closed) {
                return;
            }
        }
    }

    private void session(Socket socket) {
        try (socket) {
            BufferedReader in = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
            OutputStream out = socket.getOutputStream();
            reply(out, "220 fake-smtp ready");
            String from = null;
            String to = null;
            String line;
            while ((line = in.readLine()) != null) {
                String upper = line.toUpperCase();
                if (upper.startsWith("EHLO") || upper.startsWith("HELO")) {
                    reply(out, "250-fake-smtp\r\n250 8BITMIME");
                } else if (upper.startsWith("MAIL FROM:")) {
                    from = address(line);
                    reply(out, "250 OK");
                } else if (upper.startsWith("RCPT TO:")) {
                    to = address(line);
                    Stall stall = stalls.remove(to.toLowerCase());
                    if (stall != null) {
                        stall.reached().countDown();
                        try {
                            stall.released().await(60, TimeUnit.SECONDS);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                            return;
                        }
                    }
                    String failure = failureFor(to);
                    if (failure != null) {
                        reply(out, failure);
                        to = null;
                    } else {
                        reply(out, "250 OK");
                    }
                } else if (upper.equals("DATA")) {
                    reply(out, "354 End data with <CR><LF>.<CR><LF>");
                    StringBuilder data = new StringBuilder();
                    String dataLine;
                    while ((dataLine = in.readLine()) != null && !dataLine.equals(".")) {
                        data.append(dataLine.startsWith("..") ? dataLine.substring(1) : dataLine).append('\n');
                    }
                    received.add(new Received(from, to, data.toString()));
                    reply(out, "250 OK queued");
                } else if (upper.equals("QUIT")) {
                    reply(out, "221 bye");
                    return;
                } else {
                    reply(out, "502 not implemented");
                }
            }
        } catch (IOException ignored) {
            // client went away
        }
    }

    private String failureFor(String to) {
        String permanent = always.get(to.toLowerCase());
        if (permanent != null) {
            return permanent;
        }
        Deque<String> queue = scripted.get(to.toLowerCase());
        if (queue == null) {
            return null;
        }
        synchronized (queue) {
            return queue.poll();
        }
    }

    private static String address(String line) {
        int open = line.indexOf('<');
        int close = line.indexOf('>');
        return open >= 0 && close > open ? line.substring(open + 1, close) : line.substring(line.indexOf(':') + 1).strip();
    }

    private static void reply(OutputStream out, String text) throws IOException {
        out.write((text + "\r\n").getBytes(StandardCharsets.UTF_8));
        out.flush();
    }

    @Override
    public void close() throws IOException {
        server.close();
        workers.shutdownNow();
    }
}
