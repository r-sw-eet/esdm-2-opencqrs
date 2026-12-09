package io.github.rsweet.esdm2opencqrs.adapter.opencqrs;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManagerFactory;

/**
 * Stands before or in place of an event store and breaks its feed as a plan says, one fault per feed request; after
 * the plan it works. A number in the plan is the status to answer.
 */
final class BrokenWire implements AutoCloseable {

    final AtomicInteger requests = new AtomicInteger();
    final AtomicInteger connections = new AtomicInteger();
    /** What the client sent, in the pieces it was read in. */
    final AtomicInteger sent = new AtomicInteger();
    volatile boolean silent;
    /** Runs before a statement that names the query is passed on. */
    volatile Runnable beforeQuery = () -> {};
    /** Runs before anything of the client is passed on. */
    volatile Runnable everything = () -> {};
    /** Closes the connection on what the client sent, in the pieces it was read in. */
    volatile java.util.function.Predicate<String> cuts = text -> false;
    /** Sees every answer of the server, in the pieces it was read in. */
    volatile java.util.function.Consumer<String> answered = text -> {};
    /** Every answer waits this long. */
    volatile long delay;
    private final ServerSocket server;
    private final Deque<String> plan;
    private final SSLContext tls;
    /** Where a plain proxy connects to; a test may name another server. */
    volatile int target;
    // Both ends of every connection, with the number of mutes there were when it was opened.
    private final Map<Socket, Integer> open = new ConcurrentHashMap<>();
    private final AtomicInteger mutes = new AtomicInteger();

    private interface Peer {
        void serve(Socket client) throws IOException;
    }

    private BrokenWire(List<String> plan, SSLContext tls) {
        this.plan = new ArrayDeque<>(plan);
        this.tls = tls;
        try {
            server = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    int port() {
        return server.getLocalPort();
    }

    synchronized void plan(String... faults) {
        plan.addAll(List.of(faults));
    }

    /** Every open connection stays open and passes no byte from now on; new ones work. */
    void mute() {
        mutes.incrementAndGet();
    }

    void cut() {
        mute();
        cutMuted();
    }

    void cutMuted() {
        open.forEach((socket, age) -> {
            if (age < mutes.get()) {
                close(socket);
                open.remove(socket);
            }
        });
    }

    static int port(String url) {
        return Integer.parseInt(url.replaceAll("^(?:jdbc:)?\\w+://(?:[^@/]*@)?[^:/]+:(\\d+).*", "$1"));
    }

    /** Puts a plain proxy before the event store of an environment. */
    static BrokenWire before(Map<String, String> env) {
        String name = env.containsKey("POSTGRES_URL") ? "POSTGRES_URL" : "ESDB_URL";
        String url = env.get(name);
        BrokenWire wire = relay(url);
        env.put(name, url.replace(":" + port(url), ":" + wire.port()));
        return wire;
    }

    private void whileSilent(int age, Socket socket) {
        while ((silent || age < mutes.get()) && !server.isClosed() && !socket.isClosed()) {
            Wait.pause(20);
        }
    }

    private synchronized String fault() {
        requests.incrementAndGet();
        return plan.isEmpty() ? "" : plan.removeFirst();
    }

    private BrokenWire accept(Peer peer) {
        Thread.ofVirtual().start(() -> {
            while (!server.isClosed()) {
                try {
                    Socket client = server.accept();
                    connections.incrementAndGet();
                    open.put(client, mutes.get());
                    Thread.ofVirtual().start(() -> {
                        try (client) {
                            peer.serve(client);
                        } catch (IOException gone) {
                            // the peer hung up, or the plan did
                        }
                    });
                } catch (IOException closed) {
                    return;
                }
            }
        });
        return this;
    }

    private Socket secured(Socket client) throws IOException {
        SSLSocket socket = (SSLSocket) tls.getSocketFactory().createSocket(client, null, client.getPort(), true);
        socket.setUseClientMode(false);
        socket.startHandshake();
        return socket;
    }

    /** An EventSourcingDB with {@code events} events {@code test.row.a} on {@code /row/<n>}, with the ids 1, 2 and so on. */
    static BrokenWire eventSourcingDb(int events, List<String> plan, SSLContext tls) {
        BrokenWire wire = new BrokenWire(plan, tls);
        return wire.accept(client -> wire.answer(tls == null ? client : wire.secured(client), events));
    }

    private static final Pattern LENGTH = Pattern.compile("(?i)content-length: *(\\d+)");
    private static final Pattern AFTER = Pattern.compile("\"id\" *: *\"(\\d+)\"");

    private void answer(Socket client, int events) throws IOException {
        InputStream in = client.getInputStream();
        OutputStream out = client.getOutputStream();
        while (true) {
            String head = until(in, "\r\n\r\n");
            if (head == null) {
                return;
            }
            Matcher length = LENGTH.matcher(head);
            String body = length.find() ? new String(in.readNBytes(Integer.parseInt(length.group(1))), StandardCharsets.UTF_8) : "";
            if (head.contains("/read-events")) {
                write(out, "HTTP/1.1 200 OK\r\nContent-Type: application/x-ndjson\r\nTransfer-Encoding: chunked\r\n\r\n");
                chunk(out, event(events));
                chunk(out, "{\"type\":\"end\",\"data\":{}}\n");
                write(out, "0\r\n\r\n");
                continue;
            }
            if (!head.contains("/observe-events")) {
                continue;
            }
            String fault = fault();
            if (fault.equals("drop")) {
                client.close();
                return;
            }
            if (fault.equals("garbage")) {
                write(out, "NOT HTTP AT ALL\r\n\r\n");
                client.close();
                return;
            }
            if (fault.matches("\\d+")) {
                write(out, "HTTP/1.1 " + fault + " Refused\r\nContent-Length: 7\r\n\r\nrefused");
                continue;
            }
            Matcher after = AFTER.matcher(body);
            int next = after.find() ? Integer.parseInt(after.group(1)) + 1 : 1;
            write(out, "HTTP/1.1 200 OK\r\nContent-Type: application/x-ndjson\r\nTransfer-Encoding: chunked\r\n\r\n");
            for (int n = next; !fault.equals("reset before") && n <= (fault.equals("cut") ? Math.min(next, events) : events); n++) {
                chunk(out, event(n));
            }
            if (fault.equals("cut")) {
                write(out, "40\r\n{\"type\":\"ev");
                client.close();
                return;
            }
            if (fault.startsWith("reset")) {
                Wait.pause(200);
                client.setSoLinger(true, 0);
                client.close();
                return;
            }
            while (!server.isClosed()) {
                chunk(out, "{\"type\":\"heartbeat\",\"data\":{}}\n");
                Wait.pause(200);
            }
        }
    }

    private static String event(int n) {
        return "{\"type\":\"event\",\"data\":{\"id\":\"" + n + "\",\"type\":\"test.row.a\",\"subject\":\"/row/" + n
                + "\",\"time\":\"2026-01-01T00:00:00Z\",\"data\":{\"payload\":{\"n\":" + n + "},\"nimbusMeta\":{}}}}\n";
    }

    private static String until(InputStream in, String end) throws IOException {
        ByteArrayOutputStream read = new ByteArrayOutputStream();
        while (true) {
            int next = in.read();
            if (next < 0) {
                return null;
            }
            read.write(next);
            if (next == end.charAt(end.length() - 1) && read.toString(StandardCharsets.ISO_8859_1).endsWith(end)) {
                return read.toString(StandardCharsets.ISO_8859_1);
            }
        }
    }

    private static void write(OutputStream out, String text) throws IOException {
        out.write(text.getBytes(StandardCharsets.UTF_8));
        out.flush();
    }

    private static void chunk(OutputStream out, String text) throws IOException {
        write(out, Integer.toHexString(text.getBytes(StandardCharsets.UTF_8).length) + "\r\n" + text + "\r\n");
    }

    private static final int SSL_REQUEST = 80_877_103;

    /** A proxy before a PostgreSQL server that breaks the reads whose statement contains {@code query}. */
    static BrokenWire postgres(int port, String query, List<String> plan, SSLContext tls) {
        BrokenWire wire = new BrokenWire(plan, tls);
        return wire.accept(client -> {
            Socket near = client;
            byte[] first = client.getInputStream().readNBytes(8);
            if (first.length == 8 && ByteBuffer.wrap(first).getInt(4) == SSL_REQUEST) {
                client.getOutputStream().write(tls == null ? 'N' : 'S');
                client.getOutputStream().flush();
                near = tls == null ? client : wire.secured(client);
                first = new byte[0];
            }
            wire.relay(near, port, query, first);
        });
    }

    /** A plain proxy before any server of this machine, named by its URL. */
    static BrokenWire relay(String url) {
        BrokenWire wire = new BrokenWire(List.of(), null);
        wire.target = port(url);
        return wire.accept(client -> wire.relay(client, wire.target, "never asked for", new byte[0]));
    }

    private void relay(Socket near, int port, String query, byte[] first) throws IOException {
        try (Socket far = new Socket(InetAddress.getLoopbackAddress(), port)) {
            int age = open.getOrDefault(near, mutes.get());
            open.put(far, age);
            far.getOutputStream().write(first);
            String[] pending = {""};
            Thread answers = Thread.ofVirtual().start(() -> {
                try {
                    byte[] buffer = new byte[65_536];
                    for (int read; (read = far.getInputStream().read(buffer)) > 0;) {
                        whileSilent(age, far);
                        Wait.pause(delay);
                        answered.accept(new String(buffer, 0, read, StandardCharsets.ISO_8859_1));
                        if (pending[0].equals("lost")) {
                            break;
                        }
                        boolean cut = pending[0].equals("cut");
                        near.getOutputStream().write(buffer, 0, cut ? read / 2 : read);
                        near.getOutputStream().flush();
                        if (cut) {
                            break;
                        }
                    }
                } catch (IOException gone) {
                    // closed below
                }
                close(near);
            });
            byte[] buffer = new byte[65_536];
            boolean feed = false;
            for (int read; (read = near.getInputStream().read(buffer)) > 0;) {
                String text = new String(buffer, 0, read, StandardCharsets.ISO_8859_1);
                // The listener names the channel, which is called like the table: it is no read.
                boolean asked = text.contains(query) && !text.contains("LISTEN ");
                feed |= asked;
                if (feed && (text.startsWith("P") || text.startsWith("B"))) {
                    pending[0] = fault();
                    if (pending[0].equals("drop")) {
                        break;
                    }
                    silent |= pending[0].equals("silence");
                }
                sent.incrementAndGet();
                everything.run();
                if (cuts.test(text)) {
                    break;
                }
                if (asked) {
                    beforeQuery.run();
                }
                whileSilent(age, far);
                far.getOutputStream().write(buffer, 0, read);
                far.getOutputStream().flush();
            }
            close(near);
            close(far);
            answers.join();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static void close(Socket socket) {
        try {
            socket.close();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** A key for 127.0.0.1 that signed itself, as the server and the client use it. */
    static SSLContext certificate(Path folder) {
        Path file = folder.resolve("wire.p12");
        if (!Files.exists(file)) {
            Containers.run(Arrays.asList(Path.of(System.getProperty("java.home"), "bin", "keytool").toString(), "-genkeypair", "-alias", "wire",
                    "-keyalg", "EC", "-dname", "CN=127.0.0.1", "-ext", "SAN=ip:127.0.0.1,dns:localhost", "-validity", "30", "-storetype", "PKCS12",
                    "-storepass", "changeit", "-keystore", file.toString()));
        }
        try (InputStream in = Files.newInputStream(file)) {
            KeyStore keys = KeyStore.getInstance("PKCS12");
            keys.load(in, "changeit".toCharArray());
            KeyStore trusted = KeyStore.getInstance("PKCS12");
            trusted.load(null, null);
            trusted.setCertificateEntry("wire", keys.getCertificate("wire"));
            KeyManagerFactory own = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
            own.init(keys, "changeit".toCharArray());
            TrustManagerFactory trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
            trust.init(trusted);
            SSLContext context = SSLContext.getInstance("TLS");
            context.init(own.getKeyManagers(), trust.getTrustManagers(), null);
            return context;
        } catch (IOException | java.security.GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    @Override
    public void close() {
        close(server);
        open.keySet().forEach(BrokenWire::close);
    }

    private static void close(ServerSocket socket) {
        try {
            socket.close();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
