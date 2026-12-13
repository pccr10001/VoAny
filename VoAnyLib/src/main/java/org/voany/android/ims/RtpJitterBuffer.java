package org.voany.android.ims;

import java.util.*;

/**
 * Adaptive RFC 3550 RTP jitter buffer with 16-bit sequence reordering, SSRC/talkspurt
 * resynchronization, drift overflow trimming, and loss signalling for PLC.
 */
public final class RtpJitterBuffer {
    public static final int MIN_TARGET_FRAMES = 2;   // 40 ms
    public static final int INITIAL_TARGET_FRAMES = 3; // 60 ms
    public static final int MAX_TARGET_FRAMES = 7;   // 140 ms
    private static final int MAX_CAPACITY = 32;
    private static final int RESET_SEQ_JUMP = 50;
    private static final int DTX_GAP_JUMP = 4;

    public enum Status {
        PACKET,
        PLC,
        IDLE,
        CLOSED
    }

    public static final class Packet {
        public final int sequence;
        public final int timestamp;
        public final boolean marker;
        public final byte[] payload;
        public final long arrivalNs;

        Packet(int sequence, int timestamp, boolean marker, byte[] payload, long arrivalNs) {
            this.sequence = sequence & 0xFFFF;
            this.timestamp = timestamp;
            this.marker = marker;
            this.payload = payload;
            this.arrivalNs = arrivalNs;
        }
    }

    public static final class PollResult {
        public final Status status;
        public final Packet packet;

        private PollResult(Status status, Packet packet) {
            this.status = status;
            this.packet = packet;
        }

        static PollResult ofPacket(Packet p) { return new PollResult(Status.PACKET, p); }
        static PollResult plc() { return new PollResult(Status.PLC, null); }
        static PollResult idle() { return new PollResult(Status.IDLE, null); }
        static PollResult closed() { return new PollResult(Status.CLOSED, null); }
    }

    private final int sampleRate;
    private final Object lock = new Object();
    private final Map<Integer, Packet> slots = new HashMap<>();

    private boolean initialized;
    private boolean primed;
    private boolean closed;
    private int activeSsrc;
    private int expectedSeq;
    private int targetFrames = INITIAL_TARGET_FRAMES;
    private int consecutiveLost;
    private long firstBufferedNs;

    // RFC 3550 Section A.8 interarrival jitter estimator
    private boolean transitInit;
    private long lastTransit;
    private double jitterSamples;

    // Diagnostics counters
    private long pushedCount, lateDrops, duplicateDrops, overflowDrops, lostCount, plcCount, resyncCount;

    public RtpJitterBuffer(int sampleRate) {
        this.sampleRate = Math.max(8000, sampleRate);
    }

    /** RFC 3550 16-bit modular signed sequence difference (a - b) in [-32768, 32767]. */
    public static int seqDiff(int a, int b) {
        return (short) ((a & 0xFFFF) - (b & 0xFFFF));
    }

    public void push(int sequence, int timestamp, int ssrc, boolean marker, byte[] payload, long arrivalNs) {
        int seq = sequence & 0xFFFF;
        synchronized (lock) {
            if (closed) return;
            pushedCount++;

            if (!initialized || ssrc != activeSsrc || Math.abs(seqDiff(seq, expectedSeq)) > RESET_SEQ_JUMP) {
                if (initialized) resyncCount++;
                slots.clear();
                initialized = true;
                primed = false;
                activeSsrc = ssrc;
                expectedSeq = seq;
                consecutiveLost = 0;
                transitInit = false;
                firstBufferedNs = arrivalNs;
            } else {
                updateJitterLocked(timestamp, arrivalNs);
            }

            if (primed && seqDiff(seq, expectedSeq) < 0) {
                lateDrops++;
                return;
            }
            if (slots.containsKey(seq)) {
                duplicateDrops++;
                return;
            }
            if (slots.isEmpty()) {
                firstBufferedNs = arrivalNs;
            }
            slots.put(seq, new Packet(seq, timestamp, marker, payload, arrivalNs));

            // Keep expectedSeq pinned to the lowest sequence while priming
            if (!primed && seqDiff(seq, expectedSeq) < 0) {
                expectedSeq = seq;
            }

            // Trim excess backlog caused by clock drift or sudden bursts
            int maxAllowed = Math.min(MAX_CAPACITY, targetFrames + 4);
            while (slots.size() > maxAllowed) {
                int oldest = lowestSeqLocked();
                slots.remove(oldest);
                overflowDrops++;
                if (seqDiff(oldest, expectedSeq) >= 0) {
                    expectedSeq = (oldest + 1) & 0xFFFF;
                }
            }
            lock.notifyAll();
        }
    }

    private void updateJitterLocked(int timestamp, long arrivalNs) {
        long arrivalSamples = (arrivalNs * sampleRate) / 1_000_000_000L;
        long transit = arrivalSamples - (timestamp & 0xFFFFFFFFL);
        if (transitInit) {
            long d = Math.abs(transit - lastTransit);
            if (d < sampleRate) { // Ignore large DTX pauses
                jitterSamples += (d - jitterSamples) / 16.0;
                double jitterMs = (jitterSamples * 1000.0) / sampleRate;
                int desired = (int) Math.ceil(2.0 + jitterMs / 10.0);
                targetFrames = Math.max(MIN_TARGET_FRAMES, Math.min(MAX_TARGET_FRAMES, desired));
            }
        }
        lastTransit = transit;
        transitInit = true;
    }

    /**
     * Poll the next 20 ms frame for playout.
     * Blocks up to {@code waitMs} while priming or awaiting a slightly delayed packet.
     */
    public PollResult poll(long waitMs) throws InterruptedException {
        synchronized (lock) {
            if (closed) return PollResult.closed();

            // 1. Priming phase: wait for targetFrames cushion (or 60 ms max wait after first packet)
            if (!primed) {
                if (slots.isEmpty()) {
                    if (waitMs > 0) lock.wait(waitMs);
                    if (closed) return PollResult.closed();
                    if (slots.isEmpty()) return PollResult.idle();
                }
                long deadlineMs = System.nanoTime() / 1_000_000L + Math.max(1L, waitMs);
                while (!closed && !primed) {
                    int buffered = slots.size();
                    long ageMs = (System.nanoTime() - firstBufferedNs) / 1_000_000L;
                    if (buffered >= targetFrames || (buffered > 0 && ageMs >= 60L)) {
                        primed = true;
                        expectedSeq = lowestSeqLocked();
                        break;
                    }
                    long remain = deadlineMs - (System.nanoTime() / 1_000_000L);
                    if (remain <= 0) {
                        return PollResult.idle();
                    }
                    lock.wait(remain);
                }
                if (closed) return PollResult.closed();
            }

            // 2. Steady playout: check exact expectedSeq first
            Packet exact = slots.remove(expectedSeq);
            if (exact != null) {
                expectedSeq = (expectedSeq + 1) & 0xFFFF;
                consecutiveLost = 0;
                return PollResult.ofPacket(exact);
            }

            // 3. Missing expectedSeq: wait briefly if buffer does not already have deep future frames
            if (waitMs > 0 && slots.size() < targetFrames) {
                long deadlineMs = System.nanoTime() / 1_000_000L + waitMs;
                while (!closed && !slots.containsKey(expectedSeq) && slots.size() < targetFrames) {
                    long remain = deadlineMs - (System.nanoTime() / 1_000_000L);
                    if (remain <= 0) break;
                    lock.wait(remain);
                }
                if (closed) return PollResult.closed();
                exact = slots.remove(expectedSeq);
                if (exact != null) {
                    expectedSeq = (expectedSeq + 1) & 0xFFFF;
                    consecutiveLost = 0;
                    return PollResult.ofPacket(exact);
                }
            }

            // 4. Still missing: decide between single-packet loss PLC, DTX jump, or silence pause
            if (!slots.isEmpty()) {
                int lowest = lowestSeqLocked();
                int gap = seqDiff(lowest, expectedSeq);
                if (gap > DTX_GAP_JUMP) {
                    // Talkspurt restart / DTX gap — resync cleanly to lowest available packet
                    expectedSeq = (lowest + 1) & 0xFFFF;
                    consecutiveLost = 0;
                    resyncCount++;
                    return PollResult.ofPacket(slots.remove(lowest));
                }
                // Packet loss: emit one PLC frame and advance expectedSeq
                expectedSeq = (expectedSeq + 1) & 0xFFFF;
                lostCount++;
                plcCount++;
                consecutiveLost++;
                return PollResult.plc();
            }

            // Buffer completely empty (network stall or silence suppression)
            consecutiveLost++;
            if (consecutiveLost <= 4) {
                plcCount++;
                return PollResult.plc();
            }
            // Extended silence / pause: re-enter priming mode so next talkspurt buffers cleanly
            primed = false;
            return PollResult.idle();
        }
    }

    /** Non-blocking deterministic poll variant for unit testing. */
    public PollResult pollNow() {
        try {
            return poll(0);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return PollResult.idle();
        }
    }

    private int lowestSeqLocked() {
        int best = -1;
        for (int seq : slots.keySet()) {
            if (best < 0 || seqDiff(seq, best) < 0) {
                best = seq;
            }
        }
        return best;
    }

    public void close() {
        synchronized (lock) {
            closed = true;
            slots.clear();
            lock.notifyAll();
        }
    }

    public int bufferedCount() {
        synchronized (lock) { return slots.size(); }
    }

    public int targetFrames() {
        synchronized (lock) { return targetFrames; }
    }

    public double jitterMs() {
        synchronized (lock) { return (jitterSamples * 1000.0) / sampleRate; }
    }

    public long lateDrops() { synchronized (lock) { return lateDrops; } }
    public long duplicateDrops() { synchronized (lock) { return duplicateDrops; } }
    public long overflowDrops() { synchronized (lock) { return overflowDrops; } }
    public long lostCount() { synchronized (lock) { return lostCount; } }
    public long plcCount() { synchronized (lock) { return plcCount; } }
    public long resyncCount() { synchronized (lock) { return resyncCount; } }
    public long pushedCount() { synchronized (lock) { return pushedCount; } }
}
