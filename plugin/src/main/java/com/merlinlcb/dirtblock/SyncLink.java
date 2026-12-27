package com.merlinlcb.dirtblock;

import com.merlinlcb.dirtblock.proto.Envelope;

import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.Queue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.logging.Logger;

/**
 * The link to this home's sync service on 127.0.0.1. Frames are a 4-byte big-endian length then an
 * Envelope. Reading and writing happen on their own threads; the game thread only touches the queues.
 */
final class SyncLink {
    private static final int MAX_FRAME = 4 * 1024 * 1024;
    private static final int MAX_QUEUED = 50_000;

    private final int port;
    private final Logger log;
    private final Runnable onConnect;
    private final BlockingQueue<byte[]> outbound = new LinkedBlockingQueue<>();
    final Queue<Envelope> inbound = new ConcurrentLinkedQueue<>();
    private volatile boolean running = true;
    private volatile boolean connected;
    private volatile Socket socket;
    private Thread thread;

    SyncLink(int port, Logger log, Runnable onConnect) {
        this.port = port;
        this.log = log;
        this.onConnect = onConnect;
    }

    boolean connected() {
        return connected;
    }

    /** Queue a frame. Live frames are dropped while the link is down; changes wait for it. */
    void send(Envelope env, boolean live) {
        if (live && !connected) return;
        if (outbound.size() >= MAX_QUEUED) {
            log.warning("Sync queue full; dropping a frame. Is dirtblock-sync running?");
            return;
        }
        outbound.add(env.toByteArray());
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
        if (thread != null) thread.interrupt();
    }

    /** Wait up to the given time for queued frames to go out (used at shutdown). */
    void flush(long millis) {
        long end = System.currentTimeMillis() + millis;
        while (!outbound.isEmpty() && connected && System.currentTimeMillis() < end) {
            try { Thread.sleep(10); } catch (InterruptedException e) { return; }
        }
    }

    private void loop() {
        boolean warned = false;
        while (running) {
            try (Socket s = new Socket()) {
                s.connect(new InetSocketAddress("127.0.0.1", port), 2000);
                s.setTcpNoDelay(true);
                socket = s;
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
            byte[] frame;
            try {
                frame = outbound.poll(200, TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                return;
            }
            if (frame == null) continue;
            out.writeInt(frame.length);
            out.write(frame);
            // Write everything already queued, then flush once.
            while ((frame = outbound.poll()) != null) {
                out.writeInt(frame.length);
                out.write(frame);
            }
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
                inbound.add(Envelope.parseFrom(buf));
            }
        } catch (IOException e) {
            try { s.close(); } catch (IOException ignored) {}
        }
    }
}
