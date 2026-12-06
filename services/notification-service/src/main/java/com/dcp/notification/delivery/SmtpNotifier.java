package com.dcp.notification.delivery;

import com.dcp.notification.config.NotificationProperties;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Base64;
import java.util.regex.Pattern;

/**
 * Delivery to a local SMTP catcher such as Mailpit (PROJECT_SPEC.md §4.7, the {@code mail} profile).
 * A deliberately small SMTP client on the JDK's sockets: plain text, no authentication and no TLS,
 * because the only target is a catcher on the local network (ADR-0009: no mail library is added).
 *
 * <p>SMTP 4xx replies and I/O errors are transient; 5xx replies and unusable addresses are permanent.
 */
public class SmtpNotifier implements Notifier {

    /** Deliberately strict: no quoting, no whitespace, no CR/LF, no angle brackets. */
    static final Pattern ADDRESS = Pattern.compile("^[A-Za-z0-9._%+\\-]{1,64}@[A-Za-z0-9.\\-]{1,253}\\.[A-Za-z]{2,63}$");

    private final String host;
    private final int port;
    private final String from;
    private final String heloName;
    private final Duration timeout;

    public SmtpNotifier(String host, int port, String from, String heloName, Duration timeout) {
        if (!ADDRESS.matcher(from).matches()) {
            throw new IllegalArgumentException("dcp.notification.smtp.from is not a plain address");
        }
        this.host = host;
        this.port = port;
        this.from = from;
        this.heloName = heloName;
        this.timeout = timeout;
    }

    @Override
    public void deliver(Message message) {
        if (message.to() == null || !ADDRESS.matcher(message.to()).matches()) {
            throw DeliveryException.permanentFailure("recipient address is not deliverable");
        }
        // The whole exchange is bounded, not just each read: the claim lease (ADR-0009) must outlast it.
        long deadline = System.nanoTime() + timeout.multipliedBy(NotificationProperties.SMTP_EXCHANGE_TIMEOUTS).toNanos();
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress(host, port), (int) timeout.toMillis());
            BufferedReader in = new BufferedReader(new InputStreamReader(socket.getInputStream(),
                    StandardCharsets.US_ASCII));
            OutputStream out = socket.getOutputStream();
            Replies replies = new Replies(socket, in, deadline);
            replies.expect(220, "greeting");
            command(out, replies, "EHLO " + heloName, 250);
            command(out, replies, "MAIL FROM:<" + from + ">", 250);
            command(out, replies, "RCPT TO:<" + message.to() + ">", 250);
            command(out, replies, "DATA", 354);
            out.write(content(message).getBytes(StandardCharsets.UTF_8));
            out.flush();
            replies.expect(250, "message");
            send(out, "QUIT");
        } catch (IOException e) {
            throw DeliveryException.transientFailure("SMTP " + host + ":" + port + " unavailable: " + e.getMessage(),
                    e);
        }
    }

    String content(Message message) {
        StringBuilder data = new StringBuilder();
        header(data, "From", from);
        header(data, "To", message.to());
        header(data, "Subject", encodeHeader(message.subject()));
        header(data, "Date", DateTimeFormatter.RFC_1123_DATE_TIME.format(ZonedDateTime.now()));
        header(data, "Message-ID", "<" + message.notificationId() + "@" + heloName + ">");
        header(data, "MIME-Version", "1.0");
        header(data, "Content-Type", "text/plain; charset=UTF-8");
        header(data, "Content-Transfer-Encoding", "8bit");
        data.append("\r\n");
        for (String line : message.body().split("\r?\n|\r", -1)) {
            // Dot-stuffing (RFC 5321 §4.5.2): a line starting with '.' gets one more.
            data.append(line.startsWith(".") ? "." + line : line).append("\r\n");
        }
        return data.append(".\r\n").toString();
    }

    private static void header(StringBuilder data, String name, String value) {
        // CR/LF in a value would let it inject headers; values are single-line by construction.
        data.append(name).append(": ").append(value.replaceAll("[\\r\\n]+", " ")).append("\r\n");
    }

    /** RFC 2047 encoded-word for non-ASCII subjects. */
    static String encodeHeader(String value) {
        boolean ascii = value.chars().allMatch(c -> c >= 0x20 && c < 0x7f);
        return ascii ? value
                : "=?UTF-8?B?" + Base64.getEncoder().encodeToString(value.getBytes(StandardCharsets.UTF_8)) + "?=";
    }

    private static void command(OutputStream out, Replies replies, String line, int expected) throws IOException {
        send(out, line);
        replies.expect(expected, line.split("[ :]", 2)[0]);
    }

    private static void send(OutputStream out, String line) throws IOException {
        out.write((line + "\r\n").getBytes(StandardCharsets.US_ASCII));
        out.flush();
    }

    /** Reads replies; every read is bounded by both the per-read timeout and the overall deadline. */
    private final class Replies {

        private final Socket socket;
        private final BufferedReader in;
        private final long deadline;

        Replies(Socket socket, BufferedReader in, long deadline) {
            this.socket = socket;
            this.in = in;
            this.deadline = deadline;
        }

        void expect(int expected, String step) throws IOException {
            SmtpNotifier.expect(this::readLine, expected, step);
        }

        private String readLine() throws IOException {
            long remaining = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
            if (remaining <= 0) {
                throw exceeded();
            }
            socket.setSoTimeout((int) Math.min(timeout.toMillis(), remaining));
            try {
                return in.readLine();
            } catch (java.net.SocketTimeoutException e) {
                // A read clamped to the remaining time ends at the overall deadline: report that, not the read.
                throw System.nanoTime() - deadline >= 0 ? exceeded() : e;
            }
        }

        private java.net.SocketTimeoutException exceeded() {
            return new java.net.SocketTimeoutException("SMTP exchange exceeded "
                    + timeout.multipliedBy(NotificationProperties.SMTP_EXCHANGE_TIMEOUTS));
        }
    }

    @FunctionalInterface
    private interface LineReader {
        String readLine() throws IOException;
    }

    /** Reads a (possibly multi-line) reply and checks its code. */
    private static void expect(LineReader in, int expected, String step) throws IOException {
        String line;
        do {
            line = in.readLine();
            if (line == null || line.length() < 3) {
                throw new IOException("connection closed during " + step);
            }
        } while (line.length() > 3 && line.charAt(3) == '-');
        int code;
        try {
            code = Integer.parseInt(line.substring(0, 3));
        } catch (NumberFormatException e) {
            throw new IOException("malformed reply during " + step);
        }
        if (code == expected) {
            return;
        }
        String reply = "SMTP " + step + " answered " + line.substring(0, Math.min(line.length(), 120));
        if (code >= 400 && code < 500) {
            throw DeliveryException.transientFailure(reply, null);
        }
        throw DeliveryException.permanentFailure(reply);
    }
}
