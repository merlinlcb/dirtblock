package com.merlinlcb.dirtblock;

import com.merlinlcb.dirtblock.proto.Envelope;

import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.function.Supplier;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.ArrayList;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.logging.Logger;

/**
 * The link to this home's sync service on 127.0.0.1. Frames are a 4-byte big-endian length then an
 * Envelope. Reading and writing happen on their own threads; the game thread only touches the queues.
 * The first frame on every connection is {@code Have}, so the sync service replays what was missed.
 * Changes still queued when the server stops are spooled to disk and sent on the next start.
 */
final class SyncLink {
    private static final int MAX_FRAME = 4 * 1024 * 1024;
    private static final int MAX_QUEUED = 50_000;

    private final int port;
    private final Logger log;
    private final Runnable onConnect;
    private final Supplier<Envelope> greeting;
    private final Path spool;
    /** A queued frame; key is the stamp of the change it carries, or null. */
    private record Frame(byte[] bytes, boolean live, Long key, long queuedAt) {}
    private final BlockingQueue<Frame> outbound = new LinkedBlockingQueue<>();
    /** Changes written to the sync service that it has not yet said it saved: sent again on reconnect. */
    private final java.util.concurrent.ConcurrentSkipListMap<Long, Frame> unacked = new java.util.concurrent.ConcurrentSkipListMap<>();

    private static Long key(long timeMs, int counter) {
        return (timeMs << 16) | (counter & 0xffff);
    }
    volatile Perf perf;
    /** Stamps changes that were sent without one. */
    volatile Hlc stamper;
    final Queue<Envelope> inbound = new ConcurrentLinkedQueue<>();
    private volatile boolean running = true;
    private volatile boolean connected;
    private volatile Socket socket;
    private Thread thread;

    SyncLink(int port, Logger log, Supplier<Envelope> greeting, Runnable onConnect, Path spool) {
        this.port = port;
        this.log = log;
        this.greeting = greeting;
        this.onConnect = onConnect;
        this.spool = spool;
        loadSpool();
    }

    boolean connected() {
        return connected;
    }

    /** Queue a frame. Live frames are dropped while the link is down; changes wait for it. */
    void send(Envelope env, boolean live) {
        if (live && !connected) return;
        Hlc h = stamper;
        if (h != null && env.hasChange() && !env.getChange().hasStamp()) {
            // Every change from this home is stamped by one clock, here in the game server.
            env = env.toBuilder().setChange(env.getChange().toBuilder().setStamp(h.now())).build();
        }
        if (outbound.size() >= MAX_QUEUED) {
            log.warning("Sync queue full; dropping a frame. Is dirtblock-sync running?");
            return;
        }
        Long k = env.hasChange() && env.getChange().hasStamp()
                ? key(env.getChange().getStamp().getTimeMs(), env.getChange().getStamp().getCounter()) : null;
        outbound.add(new Frame(env.toByteArray(), live, k, System.nanoTime()));
    }

    /** Changes waiting for the sync service to save them. */
    int unsaved() {
        return unacked.size() + (int) outbound.stream().filter(f -> f.key() != null).count();
    }

    /** Changes that never reached the sync service: keep them for the next start. */
    private void saveSpool() {
        int n = 0;
        try (DataOutputStream out = new DataOutputStream(new BufferedOutputStream(Files.newOutputStream(spool)))) {
            for (Frame f : unacked.values()) {
                out.writeInt(f.bytes().length);
                out.write(f.bytes());
                n++;
            }
            unacked.clear();
            Frame f;
            while ((f = outbound.poll()) != null) {
                if (f.live()) continue;
                out.writeInt(f.bytes().length);
                out.write(f.bytes());
                n++;
            }
        } catch (IOException e) {
            log.severe("Could not spool unsent changes to " + spool + ": " + e);
            return;
        }
        if (n == 0) {
            try { Files.deleteIfExists(spool); } catch (IOException ignored) {}
        } else {
            log.warning("Spooled " + n + " unsent change(s) to " + spool + "; they go out on the next start");
        }
    }

    private void loadSpool() {
        if (!Files.exists(spool)) return;
        int n = 0;
        try (DataInputStream in = new DataInputStream(new java.io.BufferedInputStream(Files.newInputStream(spool)))) {
            while (true) {
                int len;
                try { len = in.readInt(); } catch (EOFException e) { break; }
                if (len < 0 || len > MAX_FRAME) throw new IOException("bad frame length " + len);
                byte[] buf = new byte[len];
                in.readFully(buf);
                Envelope env = Envelope.parseFrom(buf);
                Long k = env.hasChange() && env.getChange().hasStamp()
                        ? key(env.getChange().getStamp().getTimeMs(), env.getChange().getStamp().getCounter()) : null;
                outbound.add(new Frame(buf, false, k, System.nanoTime()));
                n++;
            }
            Files.delete(spool);
            log.info("Loaded " + n + " spooled change(s) to send");
        } catch (IOException e) {
            log.severe("Could not read spooled changes from " + spool + " (kept " + n + "): " + e);
        }
    }

    void start() {
        thread = new Thread(this::loop, "dirtblock-sync-link");
        thread.setDaemon(true);
        thread.start();
    }

    void stop() {
        running = false;
        Socket s = socket;
        if (s != null) try { s.close(); } catch (IOException ignored) {}
        if (thread != null) {
            thread.interrupt();
            try { thread.join(2000); } catch (InterruptedException ignored) {}
        }
        saveSpool();
    }

    /** Wait up to the given time for queued frames to go out (used at shutdown). */
    void flush(long millis) {
        long end = System.currentTimeMillis() + millis;
        while ((!outbound.isEmpty() || !unacked.isEmpty()) && connected && System.currentTimeMillis() < end) {
            try { Thread.sleep(10); } catch (InterruptedException e) { return; }
        }
    }

    private void loop() {
        boolean warned = false;
        while (running) {
            try (Socket s = new Socket()) {
                s.connect(new InetSocketAddress("127.0.0.1", port), 2000);
                s.setTcpNoDelay(true);
                DataOutputStream first = new DataOutputStream(s.getOutputStream());
                byte[] have = greeting.get().toByteArray();
                first.writeInt(have.length);
                first.write(have);
                first.flush();
                socket = s;
                // What the last link took but never confirmed goes first, in stamp order.
                if (!unacked.isEmpty()) {
                    List<Frame> again = new ArrayList<>(unacked.values());
                    unacked.clear();
                    List<Frame> rest = new ArrayList<>();
                    outbound.drainTo(rest);
                    outbound.addAll(again);
                    outbound.addAll(rest);
                    log.info("Sending " + again.size() + " change(s) again that the sync service had not confirmed");
                }
                connected = true;
                warned = false;
                log.info("Connected to dirtblock-sync on port " + port);
                onConnect.run();
                Thread reader = new Thread(() -> readLoop(s), "dirtblock-sync-read");
                reader.setDaemon(true);
                reader.start();
                writeLoop(s, reader);
            } catch (IOException e) {
                if (!warned && running) {
                    log.warning("Cannot reach dirtblock-sync on port " + port + " (" + e.getMessage() + "); retrying");
                    warned = true;
                }
            } finally {
                if (connected) log.warning("Lost the link to dirtblock-sync");
                connected = false;
                socket = null;
            }
            if (running) {
                try { Thread.sleep(1000); } catch (InterruptedException e) { return; }
            }
        }
    }

    private void writeLoop(Socket s, Thread reader) throws IOException {
        DataOutputStream out = new DataOutputStream(new BufferedOutputStream(s.getOutputStream(), 64 * 1024));
        while (running && reader.isAlive()) {
            Frame frame;
            try {
                frame = outbound.poll(200, TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                return;
            }
            if (frame == null) continue;
            // Write everything already queued, then flush once. Changes stay in unacked until the
            // sync service confirms it saved them, so a broken link loses none.
            do {
                if (frame.key() != null && !frame.live()) unacked.put(frame.key(), frame);
                out.writeInt(frame.bytes().length);
                out.write(frame.bytes());
            } while ((frame = outbound.poll()) != null);
            out.flush();
        }
    }

    private void readLoop(Socket s) {
        try {
            DataInputStream in = new DataInputStream(s.getInputStream());
            while (running) {
                int len = in.readInt();
                if (len < 0 || len > MAX_FRAME) throw new IOException("bad frame length " + len);
                byte[] buf = new byte[len];
                in.readFully(buf);
                Envelope env = Envelope.parseFrom(buf);
                if (env.hasAck()) {
                    Frame f = unacked.remove(key(env.getAck().getTimeMs(), env.getAck().getCounter()));
                    if (f != null && perf != null) perf.acked((System.nanoTime() - f.queuedAt()) / 1_000_000);
                    continue;
                }
                inbound.add(env);
            }
        } catch (IOException e) {
            try { s.close(); } catch (IOException ignored) {}
        }
    }
}
