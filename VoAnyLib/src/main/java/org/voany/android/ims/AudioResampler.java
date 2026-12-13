package org.voany.android.ims;

/**
 * Stateful, zero-allocation-per-sample voice DSP helpers:
 * - 15-tap symmetric half-band FIR 2x upsampler (8 kHz -> 16 kHz)
 * - 15-tap symmetric half-band FIR 2x anti-aliasing downsampler (16 kHz -> 8 kHz)
 * - Gentle 80 Hz DC-blocking high-pass filter + soft limiter for microphone TX
 */
public final class AudioResampler {
    // 15-tap Hamming-windowed half-band FIR coefficients normalized to exact DC gain = 1.0:
    // center tap = 0.5; odd taps 2*(C1 + C3 + C5 + C7) = 0.5 exactly.
    private static final float C1 = 0.30824f;
    private static final float C3 = -0.07624f;
    private static final float C5 = 0.02325f;
    private static final float C7 = -0.00525f;

    // 2x interpolation weights (exact DC gain = 1.0 across odd phase)
    private static final float K1 = 2f * C1;
    private static final float K3 = 2f * C3;
    private static final float K5 = 2f * C5;
    private static final float K7 = 2f * C7;

    private AudioResampler() {}

    /** Stateful 2:1 upsampler (e.g. 8000 Hz -> 16000 Hz) with continuous frame boundaries. */
    public static final class Upsampler2x {
        private final short[] history = new short[7];
        private short[] work = new short[0];

        public short[] process(short[] in) {
            return process(in, in.length);
        }

        public short[] process(short[] in, int length) {
            int needed = length + 7;
            if (work.length < needed) work = new short[needed];
            System.arraycopy(history, 0, work, 0, 7);
            System.arraycopy(in, 0, work, 7, length);

            short[] out = new short[length * 2];
            for (int i = 0; i < length; i++) {
                int p = i + 3;
                out[i * 2] = work[p];
                float interp = K1 * (work[p] + work[p + 1])
                        + K3 * (work[p - 1] + work[p + 2])
                        + K5 * (work[p - 2] + work[p + 3])
                        + K7 * (work[p - 3] + work[p + 4]);
                out[i * 2 + 1] = clamp16(Math.round(interp));
            }
            System.arraycopy(work, length, history, 0, 7);
            return out;
        }

        public void reset() {
            java.util.Arrays.fill(history, (short) 0);
        }
    }

    /** Stateful 2:1 anti-aliasing downsampler (e.g. 16000 Hz -> 8000 Hz) with continuous frame boundaries. */
    public static final class Downsampler2x {
        private final short[] history = new short[14];
        private short[] work = new short[0];

        public short[] process(short[] in) {
            return process(in, in.length);
        }

        public short[] process(short[] in, int length) {
            int outLen = length / 2;
            int inLen = outLen * 2;
            int needed = inLen + 14;
            if (work.length < needed) work = new short[needed];
            System.arraycopy(history, 0, work, 0, 14);
            System.arraycopy(in, 0, work, 14, inLen);

            short[] out = new short[outLen];
            for (int i = 0; i < outLen; i++) {
                int c = i * 2 + 7;
                float v = 0.5f * work[c]
                        + C1 * (work[c - 1] + work[c + 1])
                        + C3 * (work[c - 3] + work[c + 3])
                        + C5 * (work[c - 5] + work[c + 5])
                        + C7 * (work[c - 7] + work[c + 7]);
                out[i] = clamp16(Math.round(v));
            }
            System.arraycopy(work, inLen, history, 0, 14);
            return out;
        }

        public void reset() {
            java.util.Arrays.fill(history, (short) 0);
        }
    }

    /**
     * Gentle first-order DC-blocking high-pass filter (~80 Hz cutoff at 16 kHz)
     * plus soft saturation above 90% full-scale to prevent harsh digital clipping.
     */
    public static final class TxConditioner {
        private static final float R = 0.96875f; // ~80 Hz @ 16 kHz
        private float prevX, prevY;

        public void processInPlace(short[] samples, int length) {
            for (int i = 0; i < length; i++) {
                float x = samples[i];
                float y = x - prevX + R * prevY;
                prevX = x;
                prevY = y;
                // Soft limiter above +/-29000 to avoid harsh hard-clip distortion on loud plosives
                if (y > 29000f) {
                    y = 29000f + 3767f * (float) Math.tanh((y - 29000f) / 3767f);
                } else if (y < -29000f) {
                    y = -29000f + 3767f * (float) Math.tanh((y + 29000f) / 3767f);
                }
                samples[i] = clamp16(Math.round(y));
            }
        }

        public void reset() {
            prevX = 0f;
            prevY = 0f;
        }
    }

    public static short clamp16(int v) {
        if (v > Short.MAX_VALUE) return Short.MAX_VALUE;
        if (v < Short.MIN_VALUE) return Short.MIN_VALUE;
        return (short) v;
    }
}
