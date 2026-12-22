package org.voany.android.ims;

import org.voany.android.sip.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Consumer;

/**
 * One UAS IMS dialog (3GPP TS 24.229 / GSMA IR.92 / GSMA IR.51):
 * Supports RFC 3262 reliable 18x / PRACK, RFC 3311 UPDATE, RFC 3312 segmented QoS preconditions,
 * RFC 4028 Session Timers (+ 422 Min-SE), mid-call re-INVITE / hold / resume, and DTMF.
 */
public final class IncomingCall implements Closeable {
    public interface Media extends OutgoingCall.Media { String acceptOffer(byte[] offer) throws IOException; }
    public interface MediaFactory { Media create() throws IOException; }

    private static final class Event {
        final SipMessage message;
        final SipTransport channel;
        Event(SipMessage m, SipTransport c) { message = m; channel = c; }
    }

    private final SipMessage invite;
    private final SipTransport channel;
    private final MediaFactory factory;
    private final Consumer<String> state;
    private final String contact, tag = UUID.randomUUID().toString();
    private static final Event WAKEUP = new Event(null, null);
    private final BlockingQueue<Event> events = new LinkedBlockingQueue<>(128);
    private volatile boolean answer, hangup, closed;
    private volatile boolean desiredHold;
    private boolean appliedHold;
    private Media audio;
    private SipMessage last;
    private boolean accepted, connected;
    private String localTo;
    private String verify;
    private String accessNetworkInfo = Pani.ACCESS_TYPE;
    private String currentSdp, initialSdp, remoteContact;
    private QosPreconditions qos;
    private SipMessage reliable;
    private boolean ringing, reliableEarly, requireReliable;
    private long reliableDeadline, reliableNext, remoteSequence;
    private int reliableInterval, rseq = 1 + new java.security.SecureRandom().nextInt(1000000000);
    private final List<String> routes;

    private int localCseq = 0;
    private SipSessionTimer.Negotiation sessionTimer = SipSessionTimer.Negotiation.inactive();
    private long sessionRefreshAt = Long.MAX_VALUE;
    private long sessionExpiryAt = Long.MAX_VALUE;
    private boolean awaitingDelayedAck;
    private long activeReInviteSeq = -1;

    public IncomingCall(SipMessage invite, SipTransport channel, String contact, MediaFactory factory, Consumer<String> state) throws IOException {
        this.invite = invite;
        this.channel = channel;
        this.contact = contact;
        this.factory = factory;
        this.state = state;
        for (String h : new String[]{"Via", "From", "To", "Call-ID", "CSeq", "Contact"})
            if (invite.first(h) == null) throw new IOException("INVITE missing " + h);
        if (!invite.startLine.startsWith("INVITE ") || !invite.first("CSeq").matches("[0-9]+ INVITE")) throw new IOException("Invalid INVITE");
        if (SipMessage.parameter(invite.first("From"), "tag") == null) throw new IOException("INVITE missing From tag");
        if (SipMessage.parameter(invite.first("Via"), "branch") == null) throw new IOException("INVITE missing Via branch");
        try {
            long seq = Long.parseLong(invite.first("CSeq").split(" ")[0]);
            if (seq > 2147483647L) throw new NumberFormatException();
        } catch (NumberFormatException e) { throw new IOException("Invalid INVITE CSeq"); }
        uri(invite.first("Contact"));
        remoteContact = invite.first("Contact");
        remoteSequence = Long.parseLong(invite.first("CSeq").split(" ")[0]);
        localTo = invite.first("To") + ";tag=" + tag;
        routes = OutgoingCall.recordRoutes(invite.values("Record-Route"));
        Collections.reverse(routes);
    }

    public boolean matches(SipMessage m) { return invite.first("Call-ID").equals(m.first("Call-ID")); }
    public void receive(SipMessage m, SipTransport c) throws IOException { if (!events.offer(new Event(m, c))) throw new IOException("Incoming call queue overflow"); }
    public void answer() { answer = true; events.offer(WAKEUP); }
    public IncomingCall securityVerify(String value) { verify = value; return this; }
    public IncomingCall accessNetworkInfo(String value) {
        accessNetworkInfo = Pani.normalizeHeader(value);
        return this;
    }
    public void hangup() { hangup = true; events.offer(WAKEUP); }
    public void setHold(boolean hold) { desiredHold = hold; events.offer(WAKEUP); }
    public void sendDtmf(char digit) { Media m = audio; if (m != null) m.sendDtmf(digit); }
    public void close() { closed = true; events.offer(WAKEUP); }

    public static SipMessage response(SipMessage request, int status, String to, String contact, byte[] body) {
        return response(request, status, to, contact, body, null);
    }

    public static SipMessage response(SipMessage request, int status, String to, String contact, byte[] body,
                                      SipSessionTimer.Negotiation timer) {
        List<SipMessage.Header> h = new ArrayList<>();
        if (status > 100 && to == null && SipMessage.parameter(request.first("To"), "tag") == null)
            to = request.first("To") + ";tag=" + UUID.randomUUID();
        for (String n : new String[]{"Via", "From", "To", "Call-ID", "CSeq"})
            for (String v : request.values(n))
                h.add(new SipMessage.Header(n, n.equals("To") && to != null ? to : v));
        String reason;
        switch (status) {
            case 100: reason = "Trying"; break;
            case 180: reason = "Ringing"; break;
            case 183: reason = "Session Progress"; break;
            case 200: reason = "OK"; break;
            case 400: reason = "Bad Request"; break;
            case 420: reason = "Bad Extension"; break;
            case 422: reason = "Session Interval Too Small"; break;
            case 480: reason = "Temporarily Unavailable"; break;
            case 481: reason = "Call/Transaction Does Not Exist"; break;
            case 486: reason = "Busy Here"; break;
            case 487: reason = "Request Terminated"; break;
            case 488: reason = "Not Acceptable Here"; break;
            case 491: reason = "Request Pending"; break;
            case 500: reason = "Server Internal Error"; break;
            case 504: reason = "Server Time-out"; break;
            case 580: reason = "Precondition Failure"; break;
            default: reason = "Not Implemented";
        }
        if (status > 100 && status < 300) {
            for (String v : request.values("Record-Route")) h.add(new SipMessage.Header("Record-Route", v));
            if (contact != null) h.add(new SipMessage.Header("Contact", contact));
            h.add(new SipMessage.Header("Allow", "INVITE, ACK, CANCEL, BYE, OPTIONS, PRACK, UPDATE, INFO"));
            h.add(new SipMessage.Header("Supported", "100rel, precondition, timer, sec-agree"));
            if (status == 200 && timer != null && timer.active) {
                h.add(new SipMessage.Header("Session-Expires", timer.headerValue()));
                if (timer.requireTimer) h.add(new SipMessage.Header("Require", "timer"));
            }
        }
        if (status == 422 && timer != null) {
            h.add(new SipMessage.Header("Min-SE", String.valueOf(timer.minSeSeconds)));
        }
        if (status == 500) h.add(new SipMessage.Header("Retry-After", "1"));
        if (body.length > 0) h.add(new SipMessage.Header("Content-Type", "application/sdp"));
        return new SipMessage("SIP/2.0 " + status + " " + reason, h, body);
    }

    private void reply(int code, byte[] body) throws IOException {
        last = response(invite, code, code == 100 ? null : localTo, contact, body, code == 200 ? sessionTimer : null);
        channel.send(last);
    }

    private static String uri(String value) throws IOException {
        int l = value.indexOf('<'), r = value.indexOf('>');
        String result = l >= 0 && r > l ? value.substring(l + 1, r) : value.split(";", 2)[0].trim();
        if (!result.startsWith("sip:") && !result.startsWith("sips:")) throw new IOException("Invalid dialog URI");
        return result;
    }

    private SipMessage uacRequest(String method, int cseq, String branch, byte[] body, List<SipMessage.Header> extra) throws IOException {
        String target = uri(remoteContact);
        List<String> path = new ArrayList<>(routes);
        if (!path.isEmpty() && !uri(path.get(0)).matches("(?i).*;lr(?:[=;?].*)?")) {
            String next = uri(path.remove(0));
            path.add("<" + target + ">");
            target = next;
        }
        String host = channel.local().getAddress().getHostAddress();
        if (host.contains(":")) host = "[" + host + "]";
        List<SipMessage.Header> h = new ArrayList<>();
        h.add(new SipMessage.Header("Via", "SIP/2.0/" + channel.protocol() + " " + host + ":" + channel.local().getPort()
                + ";branch=" + branch + ";rport"));
        h.add(new SipMessage.Header("Max-Forwards", "70"));
        h.add(new SipMessage.Header("From", localTo));
        h.add(new SipMessage.Header("To", invite.first("From")));
        h.add(new SipMessage.Header("Call-ID", invite.first("Call-ID")));
        h.add(new SipMessage.Header("CSeq", cseq + " " + method));
        if (!"ACK".equals(method)) h.add(new SipMessage.Header("Contact", contact));
        for (String route : path) h.add(new SipMessage.Header("Route", route));
        if (verify != null) {
            h.add(new SipMessage.Header("Security-Verify", verify));
            h.add(new SipMessage.Header("Supported", "UPDATE".equals(method) || "INVITE".equals(method)
                    ? "100rel, precondition, timer, sec-agree" : "sec-agree"));
        } else if ("UPDATE".equals(method) || "INVITE".equals(method)) {
            h.add(new SipMessage.Header("Supported", "100rel, precondition, timer"));
        }
        if (extra != null) h.addAll(extra);
        h.add(new SipMessage.Header("P-Access-Network-Info", accessNetworkInfo));
        if (body.length > 0) h.add(new SipMessage.Header("Content-Type", "application/sdp"));
        return new SipMessage(method + " " + target + " SIP/2.0", h, body);
    }

    private SipMessage bye() throws IOException {
        return uacRequest("BYE", ++localCseq, "z9hG4bK" + UUID.randomUUID(), new byte[0], null);
    }

    private boolean transaction(SipMessage m, String method) {
        return (invite.first("CSeq").split(" ")[0] + " " + method).equals(m.first("CSeq"))
                && Objects.equals(SipMessage.parameter(invite.first("Via"), "branch"), SipMessage.parameter(m.first("Via"), "branch"))
                && invite.first("From").equals(m.first("From"));
    }

    private boolean dialog(SipMessage m) {
        return tag.equals(SipMessage.parameter(m.first("To"), "tag"))
                && Objects.equals(SipMessage.parameter(invite.first("From"), "tag"), SipMessage.parameter(m.first("From"), "tag"));
    }

    private static boolean token(SipMessage message, String header, String value) {
        for (String h : message.values(header))
            for (String item : h.split(",")) if (item.trim().equalsIgnoreCase(value)) return true;
        return false;
    }

    private void prepare(byte[] offer) throws IOException {
        QosPreconditions parsed = QosPreconditions.parse(offer);
        if (qos != null && qos.present && !parsed.present && !connected) throw new IOException("UPDATE removed negotiated preconditions");
        if (audio == null) audio = factory.create();
        String candidate = audio.acceptOffer(offer);
        qos = parsed;
        currentSdp = candidate;
        state.accept("Preconditions / offer: " + QosPreconditions.summary(offer));
        state.accept("Preconditions / answer: " + QosPreconditions.summary(candidate.getBytes(StandardCharsets.US_ASCII)));
    }

    private void progress(int code, byte[] body, boolean reliableResponse) throws IOException {
        SipMessage base = response(invite, code, localTo, contact, body);
        if (reliableResponse) {
            List<SipMessage.Header> h = new ArrayList<>(base.headers);
            h.add(new SipMessage.Header("Require", "100rel"));
            h.add(new SipMessage.Header("RSeq", String.valueOf(rseq++)));
            base = new SipMessage(base.startLine, h, base.body);
            reliable = base;
            reliableInterval = 500;
            reliableNext = System.nanoTime() + 500_000_000L;
            reliableDeadline = System.nanoTime() + 32_000_000_000L;
        }
        last = base;
        channel.send(base);
    }

    private void ringIfReady() throws IOException {
        if (ringing) { state.accept("Incoming call / Ringing"); return; }
        if (reliable == null && qos.ready(audio != null)) {
            progress(180, new byte[0], requireReliable);
            ringing = true;
            state.accept("Incoming call / Ringing");
        }
    }

    private boolean sequence(SipMessage message, String method) {
        try {
            String[] parts = message.first("CSeq").trim().split("\\s+");
            long n = Long.parseLong(parts[0]);
            if (parts.length != 2 || !parts[1].equals(method) || n <= remoteSequence || n > 2147483647L) return false;
            remoteSequence = n;
            return true;
        } catch (RuntimeException e) { return false; }
    }

    private boolean matchesRack(SipMessage message) {
        if (reliable == null || message.first("RAck") == null) return false;
        String expected = reliable.first("RSeq") + " " + invite.first("CSeq");
        return expected.equals(message.first("RAck").trim().replaceAll("\\s+", " "));
    }

    private void applySessionTimer(SipSessionTimer.Negotiation neg) {
        if (neg != null && neg.active) {
            sessionTimer = neg;
            long now = System.nanoTime();
            sessionExpiryAt = now + neg.expiryNanos();
            sessionRefreshAt = neg.weRefresh ? now + neg.refreshDelayNanos() : Long.MAX_VALUE;
        }
    }

    private void update(Event event, boolean prack) throws IOException {
        SipMessage m = event.message;
        if (!dialog(m)) { event.channel.send(response(m, 481, null, null, new byte[0])); return; }
        if (!sequence(m, prack ? "PRACK" : "UPDATE")) { event.channel.send(response(m, 500, null, null, new byte[0])); return; }
        if (prack && !matchesRack(m)) { event.channel.send(response(m, 481, null, null, new byte[0])); return; }
        if (!prack && currentSdp == null && m.body.length > 0) { event.channel.send(response(m, 500, null, null, new byte[0])); return; }
        SipSessionTimer.Negotiation neg = prack ? SipSessionTimer.Negotiation.inactive() : SipSessionTimer.negotiateAsUas(m);
        if (neg.reject422) {
            event.channel.send(response(m, 422, localTo, null, new byte[0], neg));
            return;
        }
        byte[] body = new byte[0];
        try {
            if (m.body.length > 0) {
                if (!"application/sdp".equalsIgnoreCase(String.valueOf(m.first("Content-Type")).split(";", 2)[0].trim()))
                    throw new IOException("Unsupported UPDATE/PRACK body");
                prepare(m.body);
                body = currentSdp.getBytes(StandardCharsets.US_ASCII);
            }
            if (!prack && m.first("Contact") != null) { uri(m.first("Contact")); remoteContact = m.first("Contact"); }
        } catch (IOException e) {
            event.channel.send(response(m, 488, null, null, new byte[0]));
            state.accept("UPDATE/PRACK rejected / " + e.getMessage());
            return;
        }
        applySessionTimer(neg);
        event.channel.send(response(m, 200, null, contact, body, neg));
        if (prack) reliable = null;
    }

    private void handleMidCallReInvite(Event event) throws IOException {
        SipMessage m = event.message;
        if (!dialog(m)) { event.channel.send(response(m, 481, null, null, new byte[0])); return; }
        if (!sequence(m, "INVITE")) { event.channel.send(response(m, 500, null, null, new byte[0])); return; }
        SipSessionTimer.Negotiation neg = SipSessionTimer.negotiateAsUas(m);
        if (neg.reject422) {
            event.channel.send(response(m, 422, localTo, null, new byte[0], neg));
            return;
        }
        if (m.first("Contact") != null) {
            try { uri(m.first("Contact")); remoteContact = m.first("Contact"); } catch (IOException ignored) {}
        }
        byte[] body;
        if (m.body.length > 0) {
            if (!"application/sdp".equalsIgnoreCase(String.valueOf(m.first("Content-Type")).split(";", 2)[0].trim())) {
                event.channel.send(response(m, 488, localTo, null, new byte[0]));
                return;
            }
            try {
                prepare(m.body);
                body = currentSdp.getBytes(StandardCharsets.US_ASCII);
                String dir = SdpAnswer.offerDirection(m.body);
                if ("sendonly".equals(dir) || "inactive".equals(dir)) state.accept("On hold (remote)");
                else if (!appliedHold) state.accept("Connected / incoming RTP audio");
            } catch (IOException e) {
                event.channel.send(response(m, 488, localTo, null, new byte[0]));
                return;
            }
        } else {
            body = (currentSdp != null ? currentSdp : audio.offer()).getBytes(StandardCharsets.US_ASCII);
            awaitingDelayedAck = true;
        }
        activeReInviteSeq = remoteSequence;
        applySessionTimer(neg);
        event.channel.send(response(m, 200, localTo, contact, body, neg));
    }

    public void run() throws Exception {
        long deadline = System.nanoTime() + 120_000_000_000L, next = Long.MAX_VALUE;
        int interval = 500;
        SipMessage bye = null;
        int byeCseq = -1;
        boolean finalSent = false;

        int pendingUpdateCseq = -1;
        SipMessage pendingUpdate = null;
        long updateNextSend = Long.MAX_VALUE;
        int updateInterval = 500;

        int pendingReInviteCseq = -1;
        String pendingReInviteBranch = null;
        SipMessage pendingReInvite = null;
        long reInviteNextSend = Long.MAX_VALUE;
        int reInviteInterval = 500;

        try {
            reply(100, new byte[0]);
            state.accept("Incoming SDP preconditions / " + QosPreconditions.summary(invite.body));
            List<String> unsupported = new ArrayList<>();
            for (String v : invite.values("Require"))
                for (String t : v.split(","))
                    if (!Arrays.asList("sec-agree", "100rel", "precondition", "timer").contains(t.trim().toLowerCase(Locale.ROOT)))
                        unsupported.add(t.trim());
            SipSessionTimer.Negotiation inviteTimer = SipSessionTimer.negotiateAsUas(invite);
            if (!unsupported.isEmpty()) {
                SipMessage base = response(invite, 420, localTo, null, new byte[0]);
                List<SipMessage.Header> h = new ArrayList<>(base.headers);
                h.add(new SipMessage.Header("Unsupported", String.join(", ", unsupported)));
                last = new SipMessage(base.startLine, h, base.body);
                channel.send(last);
                finalSent = true;
            } else if (inviteTimer.reject422) {
                last = response(invite, 422, localTo, null, new byte[0], inviteTimer);
                channel.send(last);
                finalSent = true;
            } else if (invite.body.length == 0 || !"application/sdp".equalsIgnoreCase(String.valueOf(invite.first("Content-Type")).split(";", 2)[0].trim())) {
                reply(488, new byte[0]);
                finalSent = true;
            } else {
                sessionTimer = inviteTimer;
                try {
                    qos = QosPreconditions.parse(invite.body);
                    requireReliable = token(invite, "Require", "100rel");
                    if (qos.present || requireReliable) {
                        prepare(invite.body);
                        initialSdp = currentSdp;
                        reliableEarly = requireReliable || token(invite, "Supported", "100rel");
                        progress(183, initialSdp.getBytes(StandardCharsets.US_ASCII), reliableEarly);
                        state.accept("Incoming call / Negotiating preconditions");
                        ringIfReady();
                    } else {
                        progress(180, new byte[0], false);
                        ringing = true;
                        state.accept("Incoming call / Ringing");
                    }
                } catch (IOException e) {
                    reply(488, new byte[0]);
                    finalSent = true;
                    state.accept("Incoming call rejected / " + e.getMessage());
                }
            }
            if (finalSent) {
                deadline = System.nanoTime() + 32_000_000_000L;
                next = System.nanoTime() + 500_000_000L;
                state.accept("Incoming call rejected / SIP " + last.status());
            }
            while (!closed) {
                long now = System.nanoTime();
                if (connected && now >= sessionExpiryAt) {
                    state.accept("Session timer expired");
                    hangup = true;
                }
                if (!finalSent && reliable != null) {
                    if (now >= reliableDeadline) {
                        reply(504, new byte[0]);
                        finalSent = true;
                        deadline = now + 32_000_000_000L;
                        next = now + 500_000_000L;
                        state.accept("Incoming call rejected / PRACK timeout");
                    } else if (now >= reliableNext) {
                        channel.send(reliable);
                        reliableInterval *= 2;
                        reliableNext = now + reliableInterval * 1_000_000L;
                    }
                }
                if (answer && ringing && reliable == null && !finalSent) {
                    try {
                        if (audio == null) prepare(invite.body);
                        byte[] body = reliableEarly ? new byte[0] : (initialSdp != null ? initialSdp : currentSdp).getBytes(StandardCharsets.US_ASCII);
                        reply(200, body);
                        accepted = true;
                        state.accept("Incoming call / Waiting for ACK");
                    } catch (Exception e) {
                        reply(488, new byte[0]);
                        state.accept("Incoming call rejected / " + e.getMessage());
                        if (audio != null) { audio.close(); audio = null; }
                    }
                    finalSent = true;
                    deadline = System.nanoTime() + 32_000_000_000L;
                    next = System.nanoTime() + 500_000_000L;
                }
                if ((hangup || now >= deadline) && !finalSent) {
                    reply(hangup ? 486 : ringing ? 480 : 580, new byte[0]);
                    finalSent = true;
                    deadline = now + 32_000_000_000L;
                    next = now + 500_000_000L;
                    state.accept("Incoming call declined / precondition or ringing timeout");
                }
                if ((hangup || now >= deadline) && accepted && bye == null) {
                    if (audio != null) { audio.close(); audio = null; }
                    bye = bye();
                    byeCseq = localCseq;
                    channel.send(bye);
                    deadline = now + 5_000_000_000L;
                    next = now + 500_000_000L;
                    interval = 500;
                    state.accept("TX BYE / incoming call hangup");
                }
                if (finalSent && now >= deadline) {
                    state.accept(bye != null ? "Hangup not confirmed / BYE timeout" : "Incoming call ended / ACK timeout");
                    return;
                }
                // Local hold / resume via mid-call re-INVITE
                if (connected && !hangup && bye == null && desiredHold != appliedHold && pendingReInvite == null && audio != null) {
                    appliedHold = desiredHold;
                    audio.setLocalHold(appliedHold);
                    pendingReInviteCseq = ++localCseq;
                    pendingReInviteBranch = "z9hG4bK" + UUID.randomUUID();
                    byte[] holdSdp = audio.offerWithDirection(appliedHold ? "sendonly" : "sendrecv")
                            .getBytes(StandardCharsets.US_ASCII);
                    pendingReInvite = uacRequest("INVITE", pendingReInviteCseq, pendingReInviteBranch, holdSdp, null);
                    channel.send(pendingReInvite);
                    reInviteInterval = 500;
                    reInviteNextSend = now + 500_000_000L;
                    state.accept(appliedHold ? "Holding call" : "Resuming call");
                }
                // RFC 4028 UAS-side periodic session timer refresh via empty UPDATE
                if (connected && !hangup && bye == null && now >= sessionRefreshAt && pendingUpdate == null) {
                    pendingUpdateCseq = ++localCseq;
                    List<SipMessage.Header> extra = Arrays.asList(
                            new SipMessage.Header("Session-Expires", sessionTimer.expiresSeconds + ";refresher=uac"),
                            new SipMessage.Header("Min-SE", String.valueOf(sessionTimer.minSeSeconds)));
                    pendingUpdate = uacRequest("UPDATE", pendingUpdateCseq, "z9hG4bK" + UUID.randomUUID(), new byte[0], extra);
                    channel.send(pendingUpdate);
                    updateInterval = 500;
                    updateNextSend = now + 500_000_000L;
                    sessionRefreshAt = Long.MAX_VALUE;
                }
                if (now >= next) {
                    if (bye == null && !connected && (accepted || channel.protocol().equals("UDP"))) channel.send(last);
                    else if (bye != null && channel.protocol().equals("UDP")) channel.send(bye);
                    interval = Math.min(4000, interval * 2);
                    next = now + interval * 1_000_000L;
                }
                if (pendingUpdate != null && channel.protocol().equals("UDP") && now >= updateNextSend) {
                    channel.send(pendingUpdate);
                    updateInterval = Math.min(4000, updateInterval * 2);
                    updateNextSend = now + updateInterval * 1_000_000L;
                }
                if (pendingReInvite != null && channel.protocol().equals("UDP") && now >= reInviteNextSend) {
                    channel.send(pendingReInvite);
                    reInviteInterval = Math.min(4000, reInviteInterval * 2);
                    reInviteNextSend = now + reInviteInterval * 1_000_000L;
                }

                Event event = events.poll(100, TimeUnit.MILLISECONDS);
                if (event == null || event.message == null) continue;
                SipMessage m = event.message;
                if (m.status() != 0) {
                    String cseq = m.first("CSeq");
                    if (bye != null && (byeCseq + " BYE").equals(cseq) && m.status() >= 200) {
                        state.accept(m.status() < 300 ? "Ended / BYE " + m.status() : "Hangup not confirmed / BYE " + m.status());
                        return;
                    }
                    if (pendingUpdateCseq > 0 && (pendingUpdateCseq + " UPDATE").equals(cseq) && m.status() >= 200) {
                        pendingUpdate = null;
                        pendingUpdateCseq = -1;
                        updateNextSend = Long.MAX_VALUE;
                        if (m.status() == 200) {
                            SipSessionTimer.Negotiation neg = SipSessionTimer.parseAsUac(m);
                            applySessionTimer(neg.active ? neg : sessionTimer);
                        } else if (m.status() == 481 || m.status() == 408) {
                            hangup = true;
                        }
                    } else if (pendingReInviteCseq > 0 && (pendingReInviteCseq + " INVITE").equals(cseq) && m.status() >= 200) {
                        String ackBranch = m.status() < 300 ? "z9hG4bK" + UUID.randomUUID() : pendingReInviteBranch;
                        channel.send(uacRequest("ACK", pendingReInviteCseq, ackBranch, new byte[0], null));
                        pendingReInvite = null;
                        pendingReInviteCseq = -1;
                        reInviteNextSend = Long.MAX_VALUE;
                        if (m.status() == 200) {
                            if (m.body.length > 0 && audio != null) audio.answer(m.body);
                            state.accept(appliedHold ? "On hold" : "Connected / incoming RTP audio");
                        } else if (m.status() == 481 || m.status() == 408) {
                            hangup = true;
                        }
                    }
                    continue;
                }

                String method = m.startLine.split(" ", 2)[0];
                if (method.equals("INVITE")) {
                    if (transaction(m, "INVITE")) event.channel.send(last);
                    else if (connected) handleMidCallReInvite(event);
                    else event.channel.send(response(m, 491, localTo, null, new byte[0]));
                } else if (method.equals("CANCEL")) {
                    event.channel.send(response(m, transaction(m, "CANCEL") ? 200 : 481, localTo, null, new byte[0]));
                    if (transaction(m, "CANCEL") && !finalSent) {
                        reply(487, new byte[0]);
                        finalSent = true;
                        deadline = System.nanoTime() + 32_000_000_000L;
                        next = System.nanoTime() + 500_000_000L;
                        state.accept("Incoming call cancelled");
                    }
                } else if (method.equals("PRACK") || method.equals("UPDATE")) {
                    if (finalSent && !accepted && method.equals("UPDATE")) event.channel.send(response(m, 481, null, null, new byte[0]));
                    else {
                        update(event, method.equals("PRACK"));
                        if (!finalSent) ringIfReady();
                        else if (accepted) state.accept(connected ? "Connected / incoming RTP audio" : "Incoming call / Waiting for ACK");
                    }
                } else if (method.equals("ACK")) {
                    if (activeReInviteSeq > 0 && (activeReInviteSeq + " ACK").equals(m.first("CSeq"))) {
                        if (awaitingDelayedAck && m.body.length > 0 && audio != null) {
                            try { audio.answer(m.body); } catch (IOException ignored) {}
                            awaitingDelayedAck = false;
                        }
                        activeReInviteSeq = -1;
                        continue;
                    }
                    if (!(invite.first("CSeq").split(" ")[0] + " ACK").equals(m.first("CSeq"))) continue;
                    if (!accepted) { if (finalSent && transaction(m, "ACK") && dialog(m)) return; continue; }
                    if (dialog(m) && !connected && bye == null) {
                        audio.start();
                        connected = true;
                        deadline = Long.MAX_VALUE;
                        next = Long.MAX_VALUE;
                        applySessionTimer(sessionTimer);
                        state.accept("Connected / incoming RTP audio");
                    }
                } else if (method.equals("BYE")) {
                    boolean valid = (accepted || initialSdp != null) && dialog(m) && sequence(m, "BYE");
                    event.channel.send(response(m, valid ? 200 : 481, null, null, new byte[0]));
                    if (valid) {
                        if (!finalSent) reply(487, new byte[0]);
                        state.accept("Ended by peer");
                        return;
                    }
                } else if (method.equals("INFO") || method.equals("OPTIONS")) {
                    event.channel.send(response(m, 200, localTo, contact, new byte[0]));
                } else event.channel.send(ImsSecurity.reply(m));
            }
        } catch (Exception e) {
            if (accepted && bye == null) try { channel.send(bye()); } catch (Exception ignored) {}
            throw e;
        } finally { if (audio != null) audio.close(); }
    }
}
