package org.voany.android.ims;

import android.content.Context;
import android.media.*;
import android.media.audiofx.AcousticEchoCanceler;
import android.media.audiofx.AutomaticGainControl;
import android.media.audiofx.NoiseSuppressor;
import android.os.Process;
import java.io.*;
import java.net.*;
import java.nio.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.ConcurrentLinkedQueue;

/**
 * 3GPP TS 26.114 / GSMA IR.92 Section 3.2 media plane:
 * - Wideband (>=16 kHz) VoIP AudioRecord/AudioTrack with 15-tap half-band FIR resampling for 8 kHz codecs
 * - Hardware/framework Voice DSP (AEC + NS + AGC) and TX DC-blocking + soft limiter
 * - Adaptive RFC 3550 RTP jitter buffer with sequence reordering, drift trimming, and smooth PLC
 * - Negotiated AMR-WB, AMR-NB, or G.711 RTP (20 ms frames), RTP/AVP & RTP/AVPF
 * - RFC 3550 even/odd RTP/RTCP SR+SDES, RFC 4733 DTMF telephone-event, RFC 3264 Hold/Resume
 */
public final class RtpAudio implements IncomingCall.Media {
    private static final long NTP_EPOCH_OFFSET_SECONDS = 2208988800L;
    private static final int PREFILL_FRAMES = 2; // 40 ms prefill before track.play()

    private final DatagramSocket socket;
    private final DatagramSocket rtcpSocket;
    private final AudioManager manager;
    private AudioFocusRequest focus;
    private AudioRecord record;
    private AudioTrack track;
    private AcousticEchoCanceler aec;
    private NoiseSuppressor ns;
    private AutomaticGainControl agc;
    private RtpJitterBuffer jitterBuffer;
    private Thread tx, rx, playout, rtcpRx;
    private volatile boolean closed, mediaRunning;
    private volatile boolean localHold;
    private volatile boolean peerAllowsTx = true;
    private volatile boolean peerAllowsRx = true;
    private AmrCodec amr;
    private volatile InetSocketAddress remote;
    private volatile InetSocketAddress remoteRtcp;
    private int payloadType, dtmfPayloadType = -1, rate = 8000, deviceRate = 16000, frameSamples = 160;
    private boolean wide, aligned = true, alaw;
    private String mediaKey;
    private long sdpVersion = 1;
    private final long sdpSessionId = new java.security.SecureRandom().nextLong() & Long.MAX_VALUE;
    private volatile long transmitted, received, transmittedOctets;
    private volatile long datagrams, wrongPeer, invalidRtp, decoded, concealed;
    private final ConcurrentLinkedQueue<Integer> pendingDtmf = new ConcurrentLinkedQueue<>();
    private final boolean offerNb = available("audio/3gpp"), offerWb = available("audio/amr-wb");

    private static boolean available(String mime) {
        MediaFormat f = MediaFormat.createAudioFormat(mime, mime.equals("audio/amr-wb") ? 16000 : 8000, 1);
        MediaCodecList list = new MediaCodecList(MediaCodecList.REGULAR_CODECS);
        return list.findEncoderForFormat(f) != null && list.findDecoderForFormat(f) != null;
    }

    private static DatagramSocket openDatagram(InetAddress inner, int port) throws IOException {
        return org.voany.android.net.Lwip.selected
                ? new org.voany.android.net.LwipDatagram(inner, port)
                : new DatagramSocket(new InetSocketAddress(inner, port));
    }

    public RtpAudio(Context context, InetAddress inner) throws IOException {
        DatagramSocket rtp = null, rtcp = null;
        Random rnd = new Random();
        // RFC 3550 Section 11: allocate even RTP port + odd RTCP (port + 1) pair
        for (int attempt = 0; attempt < 16; attempt++) {
            int evenPort = 20000 + (rnd.nextInt(15000) * 2);
            try {
                rtp = openDatagram(inner, evenPort);
                try {
                    rtcp = openDatagram(inner, evenPort + 1);
                    break;
                } catch (IOException e) {
                    rtp.close();
                    rtp = null;
                }
            } catch (IOException ignored) {
                rtp = null;
            }
        }
        if (rtp == null) {
            rtp = openDatagram(inner, 0);
        }
        this.socket = rtp;
        this.rtcpSocket = rtcp;
        this.socket.setSoTimeout(1000);
        if (this.rtcpSocket != null) this.rtcpSocket.setSoTimeout(1000);
        this.manager = context.getSystemService(AudioManager.class);
    }

    /** 3GPP TS 26.114 Section 6.2 & GSMA IR.92 / IR.51 compliant SDP offer. */
    public String offer() {
        String address = socket.getLocalAddress().getHostAddress();
        String family = address.contains(":") ? "IP6" : "IP4";
        StringBuilder formats = new StringBuilder();
        if (offerWb) formats.append("97 99 ");
        if (offerNb) formats.append("96 98 ");
        formats.append("0 8");
        if (offerWb) formats.append(" 101");
        formats.append(" 100");
        // RFC 3556 / 3GPP TS 26.114: b=AS must cover the highest-rate offered codec (G.711 = 80 kbps w/ IP+UDP+RTP)
        int asKbps = 80;

        StringBuilder s = new StringBuilder();
        s.append("v=0\r\n");
        s.append("o=- ").append(sdpSessionId).append(" ").append(sdpVersion)
                .append(" IN ").append(family).append(" ").append(address).append("\r\n");
        s.append("s=VoAny\r\n");
        s.append("c=IN ").append(family).append(" ").append(address).append("\r\n");
        s.append("b=AS:").append(asKbps).append("\r\n");
        s.append("t=0 0\r\n");
        s.append("m=audio ").append(socket.getLocalPort()).append(" RTP/AVP ").append(formats).append("\r\n");
        s.append("b=AS:").append(asKbps).append("\r\n");
        s.append("b=RS:800\r\n");
        s.append("b=RR:2400\r\n");
        if (offerWb) {
            s.append("a=rtpmap:97 AMR-WB/16000\r\n");
            s.append("a=fmtp:97 octet-align=1;mode-set=0,1,2,3,4,5,6,7,8;mode-change-capability=2;max-red=0\r\n");
            s.append("a=rtpmap:99 AMR-WB/16000\r\n");
            s.append("a=fmtp:99 octet-align=0;mode-set=0,1,2,3,4,5,6,7,8;mode-change-capability=2;max-red=0\r\n");
        }
        if (offerNb) {
            s.append("a=rtpmap:96 AMR/8000\r\n");
            s.append("a=fmtp:96 octet-align=1;mode-set=0,1,2,3,4,5,6,7;mode-change-capability=2;max-red=0\r\n");
            s.append("a=rtpmap:98 AMR/8000\r\n");
            s.append("a=fmtp:98 octet-align=0;mode-set=0,1,2,3,4,5,6,7;mode-change-capability=2;max-red=0\r\n");
        }
        s.append("a=rtpmap:0 PCMU/8000\r\n");
        s.append("a=rtpmap:8 PCMA/8000\r\n");
        if (offerWb) {
            s.append("a=rtpmap:101 telephone-event/16000\r\n");
            s.append("a=fmtp:101 0-15\r\n");
        }
        s.append("a=rtpmap:100 telephone-event/8000\r\n");
        s.append("a=fmtp:100 0-15\r\n");
        s.append("a=ptime:20\r\n");
        s.append("a=maxptime:240\r\n");
        s.append("a=").append(localHold ? "sendonly" : "sendrecv").append("\r\n");
        s.append(QosPreconditions.offerAttributes(true));
        return s.toString();
    }

    @Override
    public String offerWithDirection(String direction) {
        sdpVersion++;
        return SdpAnswer.withDirection(offer(), direction);
    }

    @Override
    public void setLocalHold(boolean hold) {
        localHold = hold;
    }

    @Override
    public void sendDtmf(char digit) {
        int code = dtmfEventCode(digit);
        if (code >= 0) {
            pendingDtmf.offer(code);
        }
    }

    /** RFC 4733 Section 3.2 DTMF event code mapping. Returns -1 for unsupported characters. */
    public static int dtmfEventCode(char digit) {
        if (digit >= '0' && digit <= '9') return digit - '0';
        if (digit == '*') return 10;
        if (digit == '#') return 11;
        char upper = Character.toUpperCase(digit);
        if (upper >= 'A' && upper <= 'D') return 12 + (upper - 'A');
        return -1;
    }

    /** RFC 4733 Section 2.3 4-byte telephone-event RTP payload. */
    public static byte[] encodeDtmfEvent(int eventCode, boolean end, int volume, int durationSamples) {
        byte[] out = new byte[4];
        out[0] = (byte) (eventCode & 0xFF);
        out[1] = (byte) ((end ? 0x80 : 0x00) | (volume & 0x3F));
        out[2] = (byte) ((durationSamples >> 8) & 0xFF);
        out[3] = (byte) (durationSamples & 0xFF);
        return out;
    }

    /**
     * RFC 3550 Sections 6.4.1 & 6.5 compound RTCP Sender Report (PT=200) + SDES CNAME (PT=202).
     * 44 bytes total, 32-bit aligned.
     */
    public static byte[] buildRtcpCompound(int ssrc, long wallTimeMs, int rtpTimestamp, int packetCount, int octetCount) {
        long ntpSec = (wallTimeMs / 1000L) + NTP_EPOCH_OFFSET_SECONDS;
        long ntpFrac = ((wallTimeMs % 1000L) << 32) / 1000L;
        byte[] cname = "voany".getBytes(StandardCharsets.US_ASCII); // 5 bytes
        ByteBuffer buf = ByteBuffer.allocate(28 + 16).order(ByteOrder.BIG_ENDIAN);
        // RTCP SR (PT=200, RC=0, len=6 -> 28 bytes)
        buf.put((byte) 0x80);
        buf.put((byte) 200);
        buf.putShort((short) 6);
        buf.putInt(ssrc);
        buf.putInt((int) ntpSec);
        buf.putInt((int) ntpFrac);
        buf.putInt(rtpTimestamp);
        buf.putInt(packetCount);
        buf.putInt(octetCount);
        // RTCP SDES (PT=202, SC=1, len=3 -> 16 bytes)
        buf.put((byte) 0x81);
        buf.put((byte) 202);
        buf.putShort((short) 3);
        buf.putInt(ssrc);
        buf.put((byte) 1); // CNAME
        buf.put((byte) cname.length);
        buf.put(cname);
        buf.put((byte) 0); // END
        return buf.array();
    }

    public void answer(byte[] sdp) throws IOException {
        String host = null;
        int port = 0;
        List<String> formats = new ArrayList<>();
        Map<String, String> mappings = new HashMap<>(), parameters = new HashMap<>();
        boolean inAudio = false, seenMedia = false;
        for (String line : new String(sdp, StandardCharsets.US_ASCII).split("\\r?\\n")) {
            if (line.startsWith("m=")) { inAudio = line.startsWith("m=audio "); seenMedia = true; }
            if (line.startsWith("c=IN ") && (!seenMedia || inAudio)) host = line.trim().split("\\s+")[2];
            if (line.startsWith("m=audio ")) {
                String[] p = line.trim().split("\\s+");
                if (p.length < 4 || (!"RTP/AVP".equals(p[2]) && !"RTP/AVPF".equals(p[2])))
                    throw new IOException("Unsupported media profile");
                try { port = Integer.parseInt(p[1]); } catch (NumberFormatException e) { throw new IOException("Invalid RTP port"); }
                formats.addAll(Arrays.asList(p).subList(3, p.length));
            }
            if (inAudio && line.startsWith("a=rtpmap:")) {
                String[] p = line.substring(9).split(" ", 2);
                if (p.length == 2) mappings.put(p[0], p[1]);
            }
            if (inAudio && line.startsWith("a=fmtp:")) {
                String[] p = line.substring(7).split(" ", 2);
                if (p.length == 2) parameters.put(p[0], p[1]);
            }
        }

        // Apply RFC 3264 media direction (hold / resume)
        String dir = SdpAnswer.offerDirection(sdp);
        peerAllowsTx = "sendrecv".equals(dir) || "recvonly".equals(dir);
        peerAllowsRx = "sendrecv".equals(dir) || "sendonly".equals(dir);

        boolean selected = false;
        int selectedPayload = 0, selectedRate = 8000, selectedBitrate = 0;
        boolean selectedWide = false, selectedAligned = true, selectedAlaw = false;
        String selectedKey = null;
        for (String pt : formats) {
            String map = mappings.get(pt), fmt = parameters.get(pt);
            if ((offerWb && ("AMR-WB/16000".equalsIgnoreCase(map) || "AMR-WB/16000/1".equalsIgnoreCase(map)))
                    || (offerNb && ("AMR/8000".equalsIgnoreCase(map) || "AMR/8000/1".equalsIgnoreCase(map)))) {
                if (fmt == null) fmt = "";
                selectedAligned = fmt.matches(".*(?:^|[; ]+)octet-align=1(?:[; ]|$).*");
                if (fmt.contains("crc=1") || fmt.contains("robust-sorting=1") || fmt.contains("interleaving=")) continue;
                selectedWide = map.toUpperCase(Locale.ROOT).startsWith("AMR-WB/");
                selectedPayload = Integer.parseInt(pt);
                selectedRate = selectedWide ? 16000 : 8000;
                int[] rates = selectedWide
                        ? new int[]{6600, 8850, 12650, 14250, 15850, 18250, 19850, 23050, 23850}
                        : new int[]{4750, 5150, 5900, 6700, 7400, 7950, 10200, 12200};
                int mode = rates.length - 1;
                for (String param : fmt.split(";")) if (param.trim().startsWith("mode-set=")) {
                    mode = -1;
                    for (String item : param.trim().substring(9).split(",")) {
                        try {
                            int candidate = Integer.parseInt(item.trim());
                            if (candidate >= 0 && candidate < rates.length) mode = Math.max(mode, candidate);
                        } catch (NumberFormatException ignored) {}
                    }
                }
                if (mode < 0) continue;
                selectedBitrate = rates[mode];
                selectedKey = host + ":" + port + "/" + pt + "/" + selectedAligned + "/" + selectedBitrate;
                selected = true;
                break;
            }
            if (pt.equals("0") || pt.equals("8") || "PCMU/8000".equalsIgnoreCase(map)
                    || "PCMA/8000".equalsIgnoreCase(map) || "PCMU/8000/1".equalsIgnoreCase(map)
                    || "PCMA/8000/1".equalsIgnoreCase(map)) {
                selectedAlaw = pt.equals("8") || (map != null && map.toUpperCase(Locale.ROOT).startsWith("PCMA/"));
                selectedKey = host + ":" + port + "/" + pt;
                selectedPayload = Integer.parseInt(pt);
                selectedRate = 8000;
                selected = true;
                break;
            }
        }
        if (host == null || port < 1 || port > 65535 || !selected)
            throw new IOException("No supported audio codec in SDP answer");

        // Negotiate matching RFC 4733 telephone-event payload type for the selected audio clock rate
        int selectedDtmf = -1;
        String targetDtmfMap = "telephone-event/" + selectedRate;
        for (String pt : formats) {
            String map = mappings.get(pt);
            if (map != null && (map.equalsIgnoreCase(targetDtmfMap) || map.equalsIgnoreCase(targetDtmfMap + "/1"))) {
                try { selectedDtmf = Integer.parseInt(pt); break; } catch (NumberFormatException ignored) {}
            }
        }
        dtmfPayloadType = selectedDtmf;

        if (selectedKey.equals(mediaKey)) return;
        boolean restart = mediaRunning;
        if (restart) stopMedia();
        else if (amr != null) { amr.close(); amr = null; }
        alaw = selectedAlaw;
        wide = selectedWide;
        aligned = selectedAligned;
        payloadType = selectedPayload;
        rate = selectedRate;
        // Run Android audio hardware at >=16 kHz wideband VoIP DSP (avoids 8 kHz HAL AEC failure & harsh upsampling)
        deviceRate = Math.max(16000, rate);
        frameSamples = rate / 50;
        if (selectedBitrate > 0) amr = new AmrCodec(wide, selectedBitrate);
        mediaKey = selectedKey;
        android.util.Log.i("VoAnyIms", "Negotiated audio: "
                + (amr == null ? (alaw ? "PCMA" : "PCMU") : wide ? "AMR-WB" : "AMR-NB")
                + " (codec=" + rate + "Hz, hal=" + deviceRate + "Hz)"
                + (dtmfPayloadType >= 0 ? " + telephone-event/" + rate + " (PT " + dtmfPayloadType + ")" : ""));
        InetAddress remoteAddr = InetAddress.getByName(host);
        remote = new InetSocketAddress(remoteAddr, port);
        remoteRtcp = port < 65535 ? new InetSocketAddress(remoteAddr, port + 1) : null;
        org.voany.android.net.Lwip.resetFlowStats();
        android.util.Log.i("VoAnyIms", "RTP endpoint: " + socket.getLocalAddress().getHostAddress()
                + ":" + socket.getLocalPort() + " -> " + remote + " / payload=" + payloadType + " / rate=" + rate);
        if (restart) {
            start();
            android.util.Log.i("VoAnyIms", "RTP media endpoint updated");
        }
    }

    public String acceptOffer(byte[] sdp) throws IOException {
        SdpAnswer.validate(sdp);
        answer(sdp);
        sdpVersion++;
        return SdpAnswer.create(offer(), sdp, payloadType, dtmfPayloadType, localHold);
    }

    public void start() {
        if (!ImsController.telecomManaged && focus == null) {
            focus = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
                    .setAudioAttributes(new AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
                    .setOnAudioFocusChangeListener(change -> { if (change == AudioManager.AUDIOFOCUS_LOSS) ImsController.hangup(); })
                    .build();
            if (manager.requestAudioFocus(focus) != AudioManager.AUDIOFOCUS_REQUEST_GRANTED)
                throw new IllegalStateException("Android did not grant call audio focus");
        }

        int deviceFrameBytes = (deviceRate / 50) * 2; // 20 ms mono 16-bit PCM
        int minIn = AudioRecord.getMinBufferSize(deviceRate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
        int minOut = AudioTrack.getMinBufferSize(deviceRate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT);
        int input = Math.max(deviceFrameBytes * 5, minIn);  // >= 100 ms capture ring
        int output = Math.max(deviceFrameBytes * 5, minOut); // >= 100 ms playback ring

        record = new AudioRecord(MediaRecorder.AudioSource.VOICE_COMMUNICATION, deviceRate,
                AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, input);
        if (record.getState() != AudioRecord.STATE_INITIALIZED) {
            // Fallback to codec native rate if a device rejects 16 kHz capture
            record.release();
            deviceRate = rate;
            deviceFrameBytes = (deviceRate / 50) * 2;
            minIn = AudioRecord.getMinBufferSize(deviceRate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
            minOut = AudioTrack.getMinBufferSize(deviceRate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT);
            input = Math.max(deviceFrameBytes * 5, minIn);
            output = Math.max(deviceFrameBytes * 5, minOut);
            record = new AudioRecord(MediaRecorder.AudioSource.VOICE_COMMUNICATION, deviceRate,
                    AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, input);
        }
        if (record.getState() != AudioRecord.STATE_INITIALIZED) {
            throw new IllegalStateException("Microphone initialization failed");
        }

        attachVoiceEffects(record.getAudioSessionId());

        track = new AudioTrack.Builder()
                .setAudioAttributes(new AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
                .setAudioFormat(new AudioFormat.Builder()
                        .setSampleRate(deviceRate)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
                .setBufferSizeInBytes(output)
                .setTransferMode(AudioTrack.MODE_STREAM).build();
        if (!ImsController.telecomManaged) manager.setMode(AudioManager.MODE_IN_COMMUNICATION);

        jitterBuffer = new RtpJitterBuffer(rate);
        record.startRecording();
        // Do NOT call track.play() yet — playout thread pre-fills 2 frames first to avoid startup underrun
        mediaRunning = true;

        tx = new Thread(this::transmit, "rtp-tx");
        rx = new Thread(this::receive, "rtp-rx");
        playout = new Thread(this::playoutLoop, "rtp-play");
        tx.setDaemon(true);
        rx.setDaemon(true);
        playout.setDaemon(true);
        tx.start();
        rx.start();
        playout.start();
        if (rtcpSocket != null) {
            rtcpRx = new Thread(this::receiveRtcp, "rtcp-rx");
            rtcpRx.setDaemon(true);
            rtcpRx.start();
        }
    }

    private void attachVoiceEffects(int sessionId) {
        boolean aecOn = false, nsOn = false, agcOn = false;
        try {
            if (AcousticEchoCanceler.isAvailable()) {
                aec = AcousticEchoCanceler.create(sessionId);
                if (aec != null) { aec.setEnabled(true); aecOn = aec.getEnabled(); }
            }
        } catch (Exception ignored) {}
        try {
            if (NoiseSuppressor.isAvailable()) {
                ns = NoiseSuppressor.create(sessionId);
                if (ns != null) { ns.setEnabled(true); nsOn = ns.getEnabled(); }
            }
        } catch (Exception ignored) {}
        try {
            if (AutomaticGainControl.isAvailable()) {
                agc = AutomaticGainControl.create(sessionId);
                if (agc != null) { agc.setEnabled(true); agcOn = agc.getEnabled(); }
            }
        } catch (Exception ignored) {}
        android.util.Log.i("VoAnyIms", "Voice DSP @ " + deviceRate + "Hz: AEC=" + aecOn + " NS=" + nsOn + " AGC=" + agcOn);
    }

    private void releaseVoiceEffects() {
        if (aec != null) { try { aec.release(); } catch (Exception ignored) {} aec = null; }
        if (ns != null) { try { ns.release(); } catch (Exception ignored) {} ns = null; }
        if (agc != null) { try { agc.release(); } catch (Exception ignored) {} agc = null; }
    }

    /** Drain inbound RFC 3550 RTCP packets so the lwIP UDP recvmbox/netbuf pool never accumulates. */
    private void receiveRtcp() {
        byte[] buf = new byte[1500];
        while (!closed && mediaRunning) {
            try {
                DatagramPacket p = new DatagramPacket(buf, buf.length);
                rtcpSocket.receive(p);
            } catch (SocketTimeoutException ignored) {
            } catch (Exception e) {
                break;
            }
        }
    }

    private void transmit() {
        try { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO); } catch (Throwable ignored) {}
        int sequence = new Random().nextInt(65536), timestamp = new Random().nextInt(), ssrc = new Random().nextInt();
        int captureSamples = deviceRate / 50;
        short[] capturePcm = new short[captureSamples];
        boolean downsample2x = deviceRate == rate * 2;
        AudioResampler.Downsampler2x downsampler = downsample2x ? new AudioResampler.Downsampler2x() : null;
        AudioResampler.TxConditioner conditioner = new AudioResampler.TxConditioner();

        int activeDtmf = -1, dtmfStep = 0, dtmfStartTs = 0;
        long nextRtcpMs = System.currentTimeMillis() + 5000L;

        while (!closed && mediaRunning) try {
            int n = 0;
            while (n < capturePcm.length && !closed && mediaRunning) {
                int got = record.read(capturePcm, n, capturePcm.length - n, AudioRecord.READ_BLOCKING);
                if (got <= 0) throw new IOException("Microphone read failed");
                n += got;
            }
            if (closed || !mediaRunning) break;

            // Periodic RFC 3550 RTCP SR + SDES (every 5 seconds)
            long nowMs = System.currentTimeMillis();
            if (rtcpSocket != null && remoteRtcp != null && nowMs >= nextRtcpMs) {
                nextRtcpMs = nowMs + 5000L;
                try {
                    byte[] rtcp = buildRtcpCompound(ssrc, nowMs, timestamp, (int) transmitted, (int) transmittedOctets);
                    rtcpSocket.send(new DatagramPacket(rtcp, rtcp.length, remoteRtcp));
                } catch (Exception ignored) {}
            }

            if (localHold || !peerAllowsTx) {
                timestamp += frameSamples;
                continue;
            }

            // RFC 4733 DTMF event transmission (120 ms tone + 3 redundant E=1 end packets)
            if (activeDtmf < 0 && dtmfPayloadType >= 0) {
                Integer nextDigit = pendingDtmf.poll();
                if (nextDigit != null) {
                    activeDtmf = nextDigit;
                    dtmfStep = 0;
                    dtmfStartTs = timestamp;
                }
            }
            if (activeDtmf >= 0 && dtmfPayloadType >= 0) {
                dtmfStep++;
                boolean end = dtmfStep >= 6;
                int duration = Math.min(dtmfStep, 6) * frameSamples;
                int repeats = end ? 3 : 1;
                for (int r = 0; r < repeats; r++) {
                    byte[] evt = encodeDtmfEvent(activeDtmf, end, 10, duration);
                    ByteBuffer pkt = ByteBuffer.allocate(16).order(ByteOrder.BIG_ENDIAN);
                    int ptByte = dtmfPayloadType | ((dtmfStep == 1 && r == 0) ? 0x80 : 0x00);
                    pkt.put((byte) 0x80).put((byte) ptByte).putShort((short) sequence++).putInt(dtmfStartTs).putInt(ssrc);
                    pkt.put(evt);
                    byte[] bytes = pkt.array();
                    socket.send(new DatagramPacket(bytes, bytes.length, remote));
                    transmitted++;
                    transmittedOctets += evt.length;
                }
                timestamp += frameSamples;
                if (end) activeDtmf = -1;
                continue;
            }

            short[] pcm;
            if (ImsController.telecomMuted) {
                pcm = new short[frameSamples];
            } else {
                conditioner.processInPlace(capturePcm, n);
                pcm = downsampler != null ? downsampler.process(capturePcm, n) : capturePcm;
            }
            byte[] data;
            if (amr != null) data = AmrPayload.packet(amr.encode(pcm), wide, aligned);
            else {
                data = new byte[pcm.length];
                for (int i = 0; i < pcm.length; i++) data[i] = alaw ? encodeAlaw(pcm[i]) : encode(pcm[i]);
            }
            ByteBuffer packet = ByteBuffer.allocate(12 + data.length).order(ByteOrder.BIG_ENDIAN);
            int ptByte = payloadType | (transmitted == 0 ? 0x80 : 0x00); // RFC 3551 marker on first packet
            packet.put((byte) 0x80).put((byte) ptByte).putShort((short) sequence++).putInt(timestamp).putInt(ssrc);
            timestamp += pcm.length;
            packet.put(data);
            byte[] bytes = packet.array();
            socket.send(new DatagramPacket(bytes, bytes.length, remote));
            transmitted++;
            transmittedOctets += data.length;
            if (transmitted == 1 || transmitted % 250 == 0) {
                RtpJitterBuffer jb = jitterBuffer;
                android.util.Log.i("VoAnyIms", "RTP sent=" + transmitted + " received=" + received
                        + " lwipUdpIn=" + org.voany.android.net.Lwip.inboundUdpCount()
                        + (jb != null ? String.format(Locale.US, " jb=%d/%d jitter=%.1fms lost=%d plc=%d",
                        jb.bufferedCount(), jb.targetFrames(), jb.jitterMs(), jb.lostCount(), jb.plcCount()) : ""));
            }
        } catch (Exception e) {
            if (!closed && mediaRunning) android.util.Log.i("VoAnyIms", "RTP transmit: " + e.getClass().getSimpleName());
            break;
        }
    }

    /** Fast non-blocking socket drain into adaptive RTP jitter buffer (never stalls on AudioTrack). */
    private void receive() {
        try { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO); } catch (Throwable ignored) {}
        byte[] buffer = new byte[2048];
        while (!closed && mediaRunning) try {
            DatagramPacket p = new DatagramPacket(buffer, buffer.length);
            socket.receive(p);
            if (!mediaRunning) break;
            long arrivalNs = System.nanoTime();
            datagrams++;
            InetAddress pktAddr = p.getAddress();
            int pktPort = p.getPort();
            InetSocketAddress expected = remote;
            if (datagrams == 1) {
                android.util.Log.i("VoAnyIms", "First media UDP from "
                        + (pktAddr != null && pktPort >= 0 ? pktAddr.getHostAddress() + ":" + pktPort : "unknown")
                        + " / bytes=" + p.getLength());
            }
            if (expected == null || pktAddr == null || pktPort < 0
                    || !pktAddr.equals(expected.getAddress()) || pktPort != expected.getPort()) {
                wrongPeer++;
                if (wrongPeer == 1) {
                    android.util.Log.w("VoAnyIms", "RTP source differs from SDP: "
                            + (pktAddr != null && pktPort >= 0 ? pktAddr.getHostAddress() + ":" + pktPort : "unknown")
                            + " expected=" + expected);
                }
                continue;
            }
            if (p.getLength() < 12 || (buffer[0] & 0xc0) != 0x80) { invalidRtp++; continue; }
            int pt = buffer[1] & 127;
            if ((dtmfPayloadType >= 0 && pt == dtmfPayloadType) || pt == 13) continue; // Ignore RFC 4733 DTMF & RFC 3389 CN cleanly
            if (pt != payloadType) {
                invalidRtp++;
                if (invalidRtp == 1) android.util.Log.w("VoAnyIms", "Unexpected RTP PT=" + pt + " expected=" + payloadType);
                continue;
            }
            if (localHold || !peerAllowsRx) continue;
            int offset = 12 + 4 * (buffer[0] & 15), end = p.getLength();
            if ((buffer[0] & 16) != 0) {
                if (offset + 4 > end) continue;
                offset += 4 + 4 * (((buffer[offset + 2] & 255) << 8) | (buffer[offset + 3] & 255));
            }
            if ((buffer[0] & 32) != 0) end -= buffer[end - 1] & 255;
            if (offset >= end) continue;

            boolean marker = (buffer[1] & 0x80) != 0;
            int seq = ((buffer[2] & 0xFF) << 8) | (buffer[3] & 0xFF);
            int ts = ((buffer[4] & 0xFF) << 24) | ((buffer[5] & 0xFF) << 16)
                    | ((buffer[6] & 0xFF) << 8) | (buffer[7] & 0xFF);
            int ssrc = ((buffer[8] & 0xFF) << 24) | ((buffer[9] & 0xFF) << 16)
                    | ((buffer[10] & 0xFF) << 8) | (buffer[11] & 0xFF);

            received++;
            if (received == 1) android.util.Log.i("VoAnyIms", "First RTP received / payload " + payloadType);
            RtpJitterBuffer jb = jitterBuffer;
            if (jb != null) {
                jb.push(seq, ts, ssrc, marker, Arrays.copyOfRange(buffer, offset, end), arrivalNs);
            }
        } catch (SocketTimeoutException ignored) {
        } catch (Exception e) { if (!closed && mediaRunning) android.util.Log.e("VoAnyIms", "RTP receive stopped", e); break; }
    }

    /** Playout thread: decodes ordered RTP frames, handles PLC, 2x FIR upsampling, and AudioTrack prefill. */
    private void playoutLoop() {
        try { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO); } catch (Throwable ignored) {}
        boolean upsample2x = deviceRate == rate * 2;
        AudioResampler.Upsampler2x upsampler = upsample2x ? new AudioResampler.Upsampler2x() : null;
        short[] lastDecoded = new short[frameSamples];
        int plcStreak = 0;
        boolean needFadeIn = false;
        boolean trackStarted = false;
        int prefilled = 0;

        while (!closed && mediaRunning) try {
            RtpJitterBuffer jb = jitterBuffer;
            if (jb == null) break;
            RtpJitterBuffer.PollResult res = jb.poll(20);
            if (res.status == RtpJitterBuffer.Status.CLOSED) break;
            if (res.status == RtpJitterBuffer.Status.IDLE) {
                if (trackStarted) {
                    needFadeIn = true;
                    // Feed 20 ms silence during AMR DTX pauses so AudioTrack never underruns
                    writeToTrack(new short[deviceRate / 50], true);
                }
                continue;
            }
            if (localHold || !peerAllowsRx) continue;

            if (res.status == RtpJitterBuffer.Status.PLC) {
                plcStreak++;
                concealed++;
                short[] plcFrame = buildPlcFrame(lastDecoded, plcStreak);
                needFadeIn = true;
                writeToTrack(upsampler != null ? upsampler.process(plcFrame) : plcFrame, trackStarted);
                continue;
            }

            byte[] payload = res.packet.payload;
            if (amr != null) {
                List<byte[]> frames;
                try { frames = AmrPayload.frames(payload, wide, aligned); }
                catch (IOException invalid) {
                    invalidRtp++;
                    if (invalidRtp == 1) android.util.Log.w("VoAnyIms", "Invalid AMR RTP payload", invalid);
                    continue;
                }
                for (byte[] frame : frames) {
                    int ft = (frame[0] >> 3) & 15;
                    short[] samples;
                    if (ft == 15 || (wide && ft == 14)) {
                        // RFC 4867 AMR NO_DATA frame during DTX: emit gentle silence instead of stalling MediaCodec
                        samples = new short[frameSamples];
                    } else {
                        samples = amr.decode(frame);
                    }
                    if (needFadeIn) {
                        applyFadeIn(samples, Math.min(samples.length, Math.max(16, rate / 500)));
                        needFadeIn = false;
                    }
                    plcStreak = 0;
                    if (samples.length == lastDecoded.length) {
                        System.arraycopy(samples, 0, lastDecoded, 0, samples.length);
                    }
                    short[] out = upsampler != null ? upsampler.process(samples) : samples;
                    writeToTrack(out, trackStarted);
                    if (!trackStarted && ++prefilled >= PREFILL_FRAMES) {
                        track.play();
                        trackStarted = true;
                    }
                }
            } else {
                short[] samples = new short[payload.length];
                for (int i = 0; i < samples.length; i++) {
                    samples[i] = alaw ? decodeAlaw(payload[i]) : decode(payload[i]);
                }
                if (needFadeIn) {
                    applyFadeIn(samples, Math.min(samples.length, Math.max(16, rate / 500)));
                    needFadeIn = false;
                }
                plcStreak = 0;
                if (samples.length == lastDecoded.length) {
                    System.arraycopy(samples, 0, lastDecoded, 0, samples.length);
                } else {
                    lastDecoded = Arrays.copyOf(samples, samples.length);
                }
                short[] out = upsampler != null ? upsampler.process(samples) : samples;
                writeToTrack(out, trackStarted);
                if (!trackStarted && ++prefilled >= PREFILL_FRAMES) {
                    track.play();
                    trackStarted = true;
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            break;
        } catch (Exception e) {
            if (!closed && mediaRunning) android.util.Log.e("VoAnyIms", "RTP playout stopped", e);
            break;
        }
    }

    /** Smooth amplitude-decay Packet Loss Concealment frame so lost packets never pop or click. */
    public static short[] buildPlcFrame(short[] lastFrame, int streak) {
        short[] out = new short[lastFrame.length];
        if (streak > 3) return out;
        float startGain = streak == 1 ? 0.80f : streak == 2 ? 0.50f : 0.25f;
        float endGain = streak == 1 ? 0.55f : streak == 2 ? 0.25f : 0.0f;
        int n = lastFrame.length;
        for (int i = 0; i < n; i++) {
            float g = startGain + (endGain - startGain) * ((float) i / Math.max(1, n - 1));
            out[i] = AudioResampler.clamp16(Math.round(lastFrame[i] * g));
        }
        return out;
    }

    /** 2 ms linear fade-in ramp when resuming audio after PLC or DTX silence to prevent edge clicks. */
    public static void applyFadeIn(short[] samples, int rampSamples) {
        int n = Math.min(rampSamples, samples.length);
        for (int i = 0; i < n; i++) {
            samples[i] = (short) Math.round(samples[i] * ((float) i / Math.max(1, n)));
        }
    }

    private void writeToTrack(short[] samples, boolean started) throws IOException {
        int offset = 0;
        while (offset < samples.length) {
            int n = track.write(samples, offset, samples.length - offset);
            if (n <= 0) throw new IOException("AudioTrack write failed: " + n);
            offset += n;
        }
        decoded++;
        if (decoded == 1) android.util.Log.i("VoAnyIms", "First decoded audio played / samples=" + samples.length + " (" + deviceRate + "Hz)");
    }

    public static byte encodeAlaw(short sample) {
        int value = sample, mask = value >= 0 ? 0xd5 : 0x55;
        if (value < 0) value = -value - 1;
        int segment = 0;
        for (int limit = 255; value > limit && segment < 7; limit = (limit << 1) | 1) segment++;
        return (byte) ((segment << 4 | ((value >> (segment == 0 ? 4 : segment + 3)) & 15)) ^ mask);
    }

    public static short decodeAlaw(byte sample) {
        int value = (sample ^ 0x55) & 255, segment = (value >> 4) & 7, pcm = (value & 15) << 4;
        pcm += segment == 0 ? 8 : 264;
        if (segment > 1) pcm <<= segment - 1;
        return (short) ((value & 128) != 0 ? pcm : -pcm);
    }

    public static void verifyCodecs() {
        for (MediaCodecInfo info : new MediaCodecList(MediaCodecList.REGULAR_CODECS).getCodecInfos())
            for (String mime : info.getSupportedTypes()) if (mime.toLowerCase(Locale.ROOT).contains("evs"))
                android.util.Log.i("VoAnyIms", "EVS codec: " + info.getName() + " encoder=" + info.isEncoder());
        for (boolean wide : new boolean[]{false, true}) {
            int[] rates = wide ? new int[]{6600, 8850, 12650, 14250, 15850, 18250, 19850, 23050, 23850}
                    : new int[]{4750, 5150, 5900, 6700, 7400, 7950, 10200, 12200};
            for (int bitrate : rates) try (AmrCodec codec = new AmrCodec(wide, bitrate)) {
                short[] pcm = new short[wide ? 320 : 160];
                for (int i = 0; i < pcm.length; i++) pcm[i] = (short) (5000 * Math.sin(i * 0.2));
                for (boolean aligned : new boolean[]{true, false}) for (int n = 0; n < 3; n++) {
                    byte[] encoded = codec.encode(pcm);
                    int expected = 0;
                    while (rates[expected] != bitrate) expected++;
                    if (((encoded[0] >> 3) & 15) != expected) throw new IOException("Encoder returned unexpected AMR mode");
                    byte[] packet = AmrPayload.packet(encoded, wide, aligned);
                    short[] decoded = codec.decode(AmrPayload.frames(packet, wide, aligned).get(0));
                    if (decoded.length != pcm.length) throw new IOException("Unexpected decoded sample count: " + decoded.length);
                }
                android.util.Log.i("VoAnyIms", (wide ? "AMR-WB" : "AMR-NB") + " self-test passed / bitrate " + bitrate + " / aligned and efficient");
            } catch (Exception e) { android.util.Log.e("VoAnyIms", "AMR self-test failed / bitrate " + bitrate, e); }
        }
    }

    public static byte encode(short sample) {
        int value = sample, sign = value < 0 ? 0x80 : 0;
        if (value < 0) value = -value;
        value = Math.min(32635, value) + 132;
        int exponent = 7;
        for (int mask = 0x4000; exponent > 0 && (value & mask) == 0; mask >>= 1) exponent--;
        return (byte) ~(sign | (exponent << 4) | ((value >> (exponent + 3)) & 15));
    }

    public static short decode(byte input) {
        int value = (~input) & 255, pcm = ((value & 15) << 3) + 132;
        pcm <<= (value >> 4) & 7;
        return (short) ((value & 128) != 0 ? 132 - pcm : pcm - 132);
    }

    private void stopMedia() {
        mediaRunning = false;
        RtpJitterBuffer jb = jitterBuffer;
        if (jb != null) jb.close();
        if (record != null) { try { record.stop(); } catch (Exception ignored) {} }
        if (track != null) { try { track.stop(); } catch (Exception ignored) {} }
        for (Thread thread : new Thread[]{tx, rx, playout, rtcpRx})
            if (thread != null && thread != Thread.currentThread())
                try { thread.join(1500); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        tx = null; rx = null; playout = null; rtcpRx = null;
        int underruns = 0;
        if (track != null) {
            try { underruns = track.getUnderrunCount(); } catch (Exception ignored) {}
            track.release();
            track = null;
        }
        releaseVoiceEffects();
        if (record != null) { record.release(); record = null; }
        if (amr != null) { try { amr.close(); } catch (Exception ignored) {} amr = null; }
        if (jb != null && (received > 0 || transmitted > 0)) {
            android.util.Log.i("VoAnyIms", String.format(Locale.US,
                    "RTP quality / jitter=%.1fms lost=%d late=%d dup=%d overflow=%d plc=%d resync=%d underruns=%d",
                    jb.jitterMs(), jb.lostCount(), jb.lateDrops(), jb.duplicateDrops(),
                    jb.overflowDrops(), concealed, jb.resyncCount(), underruns));
        }
        jitterBuffer = null;
    }

    public void close() {
        closed = true;
        socket.close();
        if (rtcpSocket != null) rtcpSocket.close();
        stopMedia();
        android.util.Log.i("VoAnyIms", "RTP closed / sent=" + transmitted + " received=" + received);
        android.util.Log.i("VoAnyIms", "RTP receive totals / UDP=" + datagrams + " wrong-peer=" + wrongPeer + " invalid=" + invalidRtp + " played=" + decoded);
        if (!ImsController.telecomManaged) {
            manager.clearCommunicationDevice();
            manager.setMode(AudioManager.MODE_NORMAL);
            if (focus != null) { manager.abandonAudioFocusRequest(focus); focus = null; }
        }
    }
}
