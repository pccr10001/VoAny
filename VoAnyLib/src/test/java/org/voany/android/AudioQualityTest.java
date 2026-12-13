package org.voany.android;

import org.junit.Test;
import org.voany.android.ims.AudioResampler;
import org.voany.android.ims.RtpAudio;
import org.voany.android.ims.RtpJitterBuffer;

import static org.junit.Assert.*;

public class AudioQualityTest {

    @Test
    public void jitterBufferReordersOutOfOrderAndWraps16BitSeq() {
        RtpJitterBuffer jb = new RtpJitterBuffer(8000);
        long t = 1_000_000_000L;
        // Push out-of-order across 65535 -> 0 boundary
        jb.push(65534, 160, 0x1234, false, new byte[]{1}, t);
        jb.push(0, 480, 0x1234, false, new byte[]{3}, t + 40_000_000L);
        jb.push(65535, 320, 0x1234, false, new byte[]{2}, t + 20_000_000L);

        RtpJitterBuffer.PollResult r1 = jb.pollNow();
        RtpJitterBuffer.PollResult r2 = jb.pollNow();
        RtpJitterBuffer.PollResult r3 = jb.pollNow();

        assertEquals(RtpJitterBuffer.Status.PACKET, r1.status);
        assertEquals(65534, r1.packet.sequence);
        assertEquals(1, r1.packet.payload[0]);

        assertEquals(RtpJitterBuffer.Status.PACKET, r2.status);
        assertEquals(65535, r2.packet.sequence);
        assertEquals(2, r2.packet.payload[0]);

        assertEquals(RtpJitterBuffer.Status.PACKET, r3.status);
        assertEquals(0, r3.packet.sequence);
        assertEquals(3, r3.packet.payload[0]);
    }

    @Test
    public void jitterBufferSignalsPlcOnMissingPacketAndDropsLateAndDuplicate() {
        RtpJitterBuffer jb = new RtpJitterBuffer(8000);
        long t = 1_000_000_000L;
        jb.push(10, 1600, 99, false, new byte[]{10}, t);
        jb.push(10, 1600, 99, false, new byte[]{10}, t + 1_000_000L); // duplicate
        jb.push(12, 1920, 99, false, new byte[]{12}, t + 40_000_000L); // seq 11 missing
        jb.push(13, 2080, 99, false, new byte[]{13}, t + 60_000_000L);

        assertEquals(1, jb.duplicateDrops());

        RtpJitterBuffer.PollResult p10 = jb.pollNow();
        assertEquals(RtpJitterBuffer.Status.PACKET, p10.status);
        assertEquals(10, p10.packet.sequence);

        RtpJitterBuffer.PollResult p11 = jb.pollNow();
        assertEquals(RtpJitterBuffer.Status.PLC, p11.status);
        assertEquals(1, jb.lostCount());

        RtpJitterBuffer.PollResult p12 = jb.pollNow();
        assertEquals(RtpJitterBuffer.Status.PACKET, p12.status);
        assertEquals(12, p12.packet.sequence);

        // Now seq 11 arrives too late — must be dropped cleanly
        jb.push(11, 1760, 99, false, new byte[]{11}, t + 90_000_000L);
        assertEquals(1, jb.lateDrops());
    }

    @Test
    public void jitterBufferResyncsOnSsrcChangeAndTrimsOverflow() {
        RtpJitterBuffer jb = new RtpJitterBuffer(16000);
        long t = 2_000_000_000L;
        for (int i = 0; i < 20; i++) {
            jb.push(100 + i, i * 320, 0xAAA, false, new byte[]{(byte) i}, t + i * 20_000_000L);
        }
        assertTrue("Overflow should trim excessive drift backlog", jb.overflowDrops() > 0);
        assertTrue(jb.bufferedCount() <= RtpJitterBuffer.MAX_TARGET_FRAMES + 4);

        // SSRC change (e.g. early media -> connected SBC handoff)
        jb.push(500, 0, 0xBBB, true, new byte[]{42}, t + 500_000_000L);
        jb.push(501, 320, 0xBBB, false, new byte[]{43}, t + 520_000_000L);
        jb.push(502, 640, 0xBBB, false, new byte[]{44}, t + 540_000_000L);
        assertEquals(1, jb.resyncCount());

        RtpJitterBuffer.PollResult r = jb.pollNow();
        assertEquals(RtpJitterBuffer.Status.PACKET, r.status);
        assertEquals(500, r.packet.sequence);
        assertEquals(42, r.packet.payload[0]);
    }

    @Test
    public void jitterEstimatorAdaptsTargetFramesUnderJitter() {
        RtpJitterBuffer jb = new RtpJitterBuffer(8000);
        long t = 3_000_000_000L;
        // Inject heavy +/-30 ms alternating arrival jitter
        for (int i = 0; i < 16; i++) {
            long jitterNs = (i % 2 == 0) ? 0L : 30_000_000L;
            jb.push(1 + i, i * 160, 7, false, new byte[]{1}, t + i * 20_000_000L + jitterNs);
        }
        assertTrue("Jitter estimate should reflect arrival variation", jb.jitterMs() > 10.0);
        assertTrue("Target frames should expand above minimum", jb.targetFrames() > RtpJitterBuffer.MIN_TARGET_FRAMES);
    }

    @Test
    public void upsampler2xPreservesDcAndContinuousFrameBoundaries() {
        AudioResampler.Upsampler2x up = new AudioResampler.Upsampler2x();
        short[] dc = new short[160];
        java.util.Arrays.fill(dc, (short) 10000);
        up.process(dc); // warm up 7-sample history
        short[] steady = up.process(dc);
        assertEquals(320, steady.length);
        for (short s : steady) {
            assertTrue("Expected DC ~10000, got " + s, Math.abs(s - 10000) <= 2);
        }

        // Verify frame boundary continuity on a 1 kHz sine wave @ 8 kHz
        up.reset();
        short[] frame1 = new short[160];
        short[] frame2 = new short[160];
        short[] combined = new short[320];
        for (int i = 0; i < 320; i++) {
            short v = (short) Math.round(12000 * Math.sin(2.0 * Math.PI * 1000.0 * i / 8000.0));
            combined[i] = v;
            if (i < 160) frame1[i] = v; else frame2[i - 160] = v;
        }
        short[] out1 = up.process(frame1);
        short[] out2 = up.process(frame2);

        AudioResampler.Upsampler2x upFull = new AudioResampler.Upsampler2x();
        short[] outFull = upFull.process(combined);
        for (int i = 0; i < 320; i++) {
            assertEquals("Frame1 mismatch at " + i, outFull[i], out1[i]);
            assertEquals("Frame2 seam mismatch at " + i, outFull[320 + i], out2[i]);
        }
    }

    @Test
    public void downsampler2xPreservesDcAndRejectsNyquistAliasing() {
        AudioResampler.Downsampler2x down = new AudioResampler.Downsampler2x();
        short[] dc = new short[320];
        java.util.Arrays.fill(dc, (short) 10000);
        down.process(dc); // warm up 14-sample history
        short[] steady = down.process(dc);
        assertEquals(160, steady.length);
        for (short s : steady) {
            assertTrue("Expected DC ~10000, got " + s, Math.abs(s - 10000) <= 2);
        }

        // Nyquist (+12000, -12000 at 16 kHz = 8 kHz) must be rejected completely
        down.reset();
        short[] nyquist = new short[320];
        for (int i = 0; i < nyquist.length; i++) nyquist[i] = (i % 2 == 0) ? (short) 12000 : (short) -12000;
        down.process(nyquist); // warm up
        short[] filtered = down.process(nyquist);
        for (short s : filtered) {
            assertTrue("Nyquist aliasing not rejected: " + s, Math.abs(s) <= 2);
        }
    }

    @Test
    public void txConditionerRemovesDcAndSoftLimitsPeaks() {
        AudioResampler.TxConditioner cond = new AudioResampler.TxConditioner();
        short[] dc = new short[320];
        java.util.Arrays.fill(dc, (short) 8000);
        for (int f = 0; f < 5; f++) {
            java.util.Arrays.fill(dc, (short) 8000);
            cond.processInPlace(dc, dc.length);
        }
        assertTrue("DC offset should attenuate close to 0, got " + dc[319], Math.abs(dc[319]) < 100);
    }

    @Test
    public void plcFrameDecaysSmoothlyToSilence() {
        short[] last = new short[160];
        java.util.Arrays.fill(last, (short) 10000);
        short[] f1 = RtpAudio.buildPlcFrame(last, 1);
        short[] f2 = RtpAudio.buildPlcFrame(last, 2);
        short[] f3 = RtpAudio.buildPlcFrame(last, 3);
        short[] f4 = RtpAudio.buildPlcFrame(last, 4);

        assertTrue(f1[0] > f1[159]);
        assertTrue(f1[0] > f2[0] && f2[0] > f3[0]);
        assertEquals(0, f3[159]);
        assertEquals(0, f4[0]);

        short[] resume = new short[160];
        java.util.Arrays.fill(resume, (short) 10000);
        RtpAudio.applyFadeIn(resume, 32);
        assertEquals(0, resume[0]);
        assertEquals(10000, resume[32]);
    }
}
