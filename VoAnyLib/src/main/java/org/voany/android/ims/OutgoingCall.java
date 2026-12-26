package org.voany.android.ims;

import org.voany.android.sip.*;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.function.Consumer;

/**
 * One outgoing IMS call dialog (3GPP TS 24.229 / GSMA IR.92 / GSMA IR.51):
 * Supports RFC 3262 PRACK (100rel), RFC 3311 UPDATE, RFC 3312 segmented QoS preconditions,
 * RFC 4028 Session Timers (+ 422 Min-SE retry), mid-call re-INVITE / hold / resume, and DTMF.
 */
public final class OutgoingCall {
    public interface Media extends Closeable {
        String offer();
        void answer(byte[] sdp) throws IOException;
        void start();
        default String acceptOffer(byte[] offer) throws IOException {
            answer(offer);
            return offer();
        }
        default String offerWithDirection(String direction) {
            return SdpAnswer.withDirection(offer(), direction);
        }
        default void setLocalHold(boolean hold) {}
        default void sendDtmf(char digit) {}
    }

    private final SipTransport transport;
    private SipTransport receiver;
    private final String domain, from, target, id = UUID.randomUUID().toString(), tag = UUID.randomUUID().toString();
    private final List<String> routes;
    private final Consumer<String> state;
    private final Media audio;
    private volatile boolean hangup;
    private volatile boolean desiredHold;
    private boolean appliedHold;
    private String remoteTo, remoteTarget;
    private List<String> dialogRoutes;
    private SipMessage invite;
    private String contactUser = "voany", instanceId;
    private String accessNetworkInfo = Pani.ACCESS_TYPE;
    private static final String MMTEL = "urn:urn-7:3gpp-service.ims.icsi.mmtel";

    private int localCseq = 0;
    private long remoteSequence = 0;
    private int sessionExpires = SipSessionTimer.DEFAULT_EXPIRES;
    private int minSe = SipSessionTimer.MIN_SE;
    private SipSessionTimer.Negotiation sessionTimer = SipSessionTimer.Negotiation.inactive();

    public OutgoingCall contactIdentity(String user, String instance) {
        if (!user.matches("[^\\s<>\"@;]+")) throw new IllegalArgumentException("Invalid Contact user");
        UUID.fromString(instance);
        contactUser = user;
        instanceId = instance;
        return this;
    }

    public OutgoingCall accessNetworkInfo(String value) {
        accessNetworkInfo = Pani.normalizeHeader(value);
        return this;
    }

    public static String target(String number, String domain) {
        if (!number.matches("\\+?[0-9]{2,20}")) throw new IllegalArgumentException("Enter a phone number with digits and optional leading +");
        return "sip:" + number + "@" + domain + ";user=phone";
    }

    public OutgoingCall(SipTransport transport, String domain, String from, String number,
                        List<String> routes, Media audio, Consumer<String> state) {
        this.transport = transport;
        this.domain = domain;
        this.from = from;
        this.target = target(number, domain);
        this.routes = routes;
        this.audio = audio;
        this.state = state;
        this.dialogRoutes = routes;
    }

    private String contactHeader(String sent) {
        String contact = "<sip:" + contactUser + "@" + sent + ">";
        if (instanceId != null) contact += ";+sip.instance=\"<urn:uuid:" + instanceId + ">\"";
        contact += ";+g.3gpp.icsi-ref=\"urn%3Aurn-7%3A3gpp-service.ims.icsi.mmtel\";audio";
        return contact;
    }

    private String sentBy() {
        InetSocketAddress local = transport instanceof SipSecurityTransport
                ? ((SipSecurityTransport) transport).contactLocal() : transport.local();
        String address = local.getAddress().getHostAddress();
        if (address.contains(":")) address = "[" + address + "]";
        return address + ":" + local.getPort();
    }

    private SipMessage request(String method, String uri, int cseq, String branch, byte[] body, boolean dialog,
                               List<SipMessage.Header> extra) {
        List<String> requestRoutes = dialog ? dialogRoutes : routes;
        if (dialog && remoteTarget != null && !requestRoutes.isEmpty()) {
            String first = contactUri(requestRoutes.get(0));
            if (first != null && !first.matches("(?i).*;lr(?:[=;?].*)?")) {
                uri = first;
                requestRoutes = new ArrayList<>(requestRoutes.subList(1, requestRoutes.size()));
                requestRoutes.add("<" + remoteTarget + ">");
            }
        }
        String sent = sentBy();
        List<SipMessage.Header> h = new ArrayList<>();
        add(h, "Via", "SIP/2.0/" + transport.protocol() + " " + sent + ";branch=" + branch + ";rport");
        add(h, "Max-Forwards", "70");
        add(h, "From", "<" + from + ">;tag=" + tag);
        add(h, "To", dialog ? remoteTo : "<" + target + ">");
        add(h, "Call-ID", id);
        add(h, "CSeq", cseq + " " + method);
        if (!method.equals("ACK") && !method.equals("CANCEL")) {
            add(h, "Contact", contactHeader(sent));
        }
        if (method.equals("INVITE")) {
            add(h, "Accept", "application/sdp");
            add(h, "Allow", "INVITE, ACK, CANCEL, BYE, PRACK, UPDATE, OPTIONS, INFO");
            add(h, "P-Preferred-Service", MMTEL);
            add(h, "Accept-Contact", "*;+g.3gpp.icsi-ref=\"urn%3Aurn-7%3A3gpp-service.ims.icsi.mmtel\"");
            add(h, "Session-Expires", String.valueOf(sessionExpires));
            add(h, "Min-SE", String.valueOf(minSe));
        } else if (method.equals("UPDATE")) {
            add(h, "Allow", "INVITE, ACK, CANCEL, BYE, PRACK, UPDATE, OPTIONS, INFO");
        }
        for (String route : requestRoutes) add(h, "Route", route);
        if (transport instanceof SipSecurityTransport) {
            add(h, "Security-Verify", ((SipSecurityTransport) transport).securityVerify());
            add(h, "Supported", method.equals("INVITE") || method.equals("UPDATE")
                    ? "100rel, precondition, timer, sec-agree" : "sec-agree");
            add(h, "Require", "sec-agree");
            add(h, "Proxy-Require", "sec-agree");
        } else if (method.equals("INVITE") || method.equals("UPDATE")) {
            add(h, "Supported", "100rel, precondition, timer");
        }
        if (extra != null) h.addAll(extra);
        add(h, "P-Preferred-Identity", "<" + from + ">");
        add(h, "P-Access-Network-Info", accessNetworkInfo);
        if (body.length > 0) add(h, "Content-Type", "application/sdp");
        return new SipMessage(method + " " + uri + " SIP/2.0", h, body);
    }

    private SipMessage request(String method, String uri, int cseq, String branch, byte[] body, boolean dialog) {
        return request(method, uri, cseq, branch, body, dialog, null);
    }

    private SipMessage dialogResponse(SipMessage req, int status, byte[] body, SipSessionTimer.Negotiation timer) {
        List<SipMessage.Header> h = new ArrayList<>();
        for (String n : new String[]{"Via", "From", "To", "Call-ID", "CSeq"})
            for (String v : req.values(n)) h.add(new SipMessage.Header(n, v));
        if (status == 200) {
            h.add(new SipMessage.Header("Contact", contactHeader(sentBy())));
            h.add(new SipMessage.Header("Allow", "INVITE, ACK, CANCEL, BYE, PRACK, UPDATE, OPTIONS, INFO"));
            h.add(new SipMessage.Header("Supported", transport instanceof SipSecurityTransport
                    ? "100rel, precondition, timer, sec-agree" : "100rel, precondition, timer"));
            if (timer != null && timer.active) {
                h.add(new SipMessage.Header("Session-Expires", timer.headerValue()));
                if (timer.requireTimer) h.add(new SipMessage.Header("Require", "timer"));
            }
        } else if (status == 422 && timer != null) {
            h.add(new SipMessage.Header("Min-SE", String.valueOf(timer.minSeSeconds)));
        }
        if (body.length > 0) h.add(new SipMessage.Header("Content-Type", "application/sdp"));
        String reason = status == 200 ? "OK" : status == 422 ? "Session Interval Too Small"
                : status == 481 ? "Call/Transaction Does Not Exist" : status == 488 ? "Not Acceptable Here"
                : status == 491 ? "Request Pending" : status == 500 ? "Server Internal Error" : "Not Implemented";
        return new SipMessage("SIP/2.0 " + status + " " + reason, h, body);
    }

    private static void add(List<SipMessage.Header> h, String n, String v) { h.add(new SipMessage.Header(n, v)); }

    public void hangup() { hangup = true; }
    public void setHold(boolean hold) { desiredHold = hold; }
    public void sendDtmf(char digit) { audio.sendDtmf(digit); }

    private boolean advanceRemoteSeq(SipMessage m, String method) {
        try {
            String[] p = m.first("CSeq").trim().split("\\s+");
            long seq = Long.parseLong(p[0]);
            if (p.length != 2 || !p[1].equals(method) || seq <= remoteSequence || seq > 2147483647L) return false;
            remoteSequence = seq;
            return true;
        } catch (RuntimeException e) { return false; }
    }

    private boolean isReliableProvisional(SipMessage message) {
        return SipSessionTimer.hasToken(message, "Require", "100rel") && message.first("RSeq") != null;
    }

    public void run() throws Exception {
        boolean connected = false, cancelled = false, finalReceived = false, sdpAnswered = false, mediaReady = false, audioClosed = false;
        int inviteCseq = ++localCseq;
        String branch = "z9hG4bK" + UUID.randomUUID();
        int retries422 = 0;
        long lastRSeq = -1;
        String lastEarlyTo = null;
        int pendingPrackCseq = -1;
        SipMessage pendingPrack = null;
        long prackNextSend = Long.MAX_VALUE;
        int prackInterval = 500;

        int pendingUpdateCseq = -1;
        SipMessage pendingUpdate = null;
        long updateNextSend = Long.MAX_VALUE;
        int updateInterval = 500;

        int pendingReInviteCseq = -1;
        String pendingReInviteBranch = null;
        SipMessage pendingReInvite = null;
        long reInviteNextSend = Long.MAX_VALUE;
        int reInviteInterval = 500;
        boolean awaitingDelayedAck = false;

        long sessionRefreshAt = Long.MAX_VALUE;
        long sessionExpiryAt = Long.MAX_VALUE;

        try {
            receiver = transport.forCall(id);
            invite = request("INVITE", target, inviteCseq, branch, audio.offer().getBytes(StandardCharsets.US_ASCII), false);
            state.accept("Offer / " + mediaSummary(invite));
            transport.send(invite);
            state.accept("Calling");
            long deadline = System.nanoTime() + 120_000_000_000L, nextSend = System.nanoTime() + 500_000_000L;
            int interval = 500;
            boolean provisional = false;

            while (System.nanoTime() < deadline || connected) {
                long now = System.nanoTime();
                if (connected && now >= sessionExpiryAt) {
                    state.accept("Session timer expired");
                    hangup = true;
                }
                if (hangup && connected) {
                    if (!audioClosed) { audioClosed = true; audio.close(); }
                    state.accept("TX BYE / user hangup");
                    SipMessage bye = request("BYE", remoteTarget, ++localCseq, "z9hG4bK" + UUID.randomUUID(), new byte[0], true);
                    try {
                        SipMessage response = SipTransaction.exchange(receiver, bye, 5000L);
                        state.accept(response.status() < 300 ? "Ended / BYE " + response.status()
                                : "Hangup not confirmed / BYE " + response.status());
                    } catch (SocketTimeoutException timeout) {
                        state.accept("Hangup not confirmed / BYE timeout");
                    }
                    return;
                }
                if (hangup && !connected) {
                    if (!audioClosed) { audioClosed = true; audio.close(); }
                    if (provisional && !cancelled) {
                        transport.send(request("CANCEL", target, inviteCseq, branch, new byte[0], false));
                        cancelled = true;
                        deadline = Math.min(deadline, now + 4_000_000_000L);
                    } else if (!provisional) {
                        state.accept("Ended / cancelled");
                        return;
                    }
                }
                // Local hold / resume trigger via RFC 3261 re-INVITE
                if (connected && !hangup && desiredHold != appliedHold && pendingReInvite == null) {
                    appliedHold = desiredHold;
                    audio.setLocalHold(appliedHold);
                    pendingReInviteCseq = ++localCseq;
                    pendingReInviteBranch = "z9hG4bK" + UUID.randomUUID();
                    byte[] holdSdp = audio.offerWithDirection(appliedHold ? "sendonly" : "sendrecv")
                            .getBytes(StandardCharsets.US_ASCII);
                    pendingReInvite = request("INVITE", remoteTarget, pendingReInviteCseq, pendingReInviteBranch, holdSdp, true);
                    transport.send(pendingReInvite);
                    reInviteInterval = 500;
                    reInviteNextSend = now + 500_000_000L;
                    state.accept(appliedHold ? "Holding call" : "Resuming call");
                }
                // RFC 4028 periodic session timer refresh via empty UPDATE
                if (connected && !hangup && now >= sessionRefreshAt && pendingUpdate == null && remoteTarget != null) {
                    pendingUpdateCseq = ++localCseq;
                    List<SipMessage.Header> extra = Arrays.asList(
                            new SipMessage.Header("Session-Expires", sessionTimer.expiresSeconds + ";refresher=uac"),
                            new SipMessage.Header("Min-SE", String.valueOf(minSe)));
                    pendingUpdate = request("UPDATE", remoteTarget, pendingUpdateCseq,
                            "z9hG4bK" + UUID.randomUUID(), new byte[0], true, extra);
                    transport.send(pendingUpdate);
                    updateInterval = 500;
                    updateNextSend = now + 500_000_000L;
                    sessionRefreshAt = Long.MAX_VALUE;
                }
                // UDP retransmissions
                if (!connected && !provisional && !hangup && transport.protocol().equals("UDP") && now >= nextSend) {
                    transport.send(invite);
                    interval = Math.min(4000, interval * 2);
                    nextSend = now + interval * 1_000_000L;
                }
                if (pendingPrack != null && transport.protocol().equals("UDP") && now >= prackNextSend) {
                    transport.send(pendingPrack);
                    prackInterval = Math.min(4000, prackInterval * 2);
                    prackNextSend = now + prackInterval * 1_000_000L;
                }
                if (pendingUpdate != null && transport.protocol().equals("UDP") && now >= updateNextSend) {
                    transport.send(pendingUpdate);
                    updateInterval = Math.min(4000, updateInterval * 2);
                    updateNextSend = now + updateInterval * 1_000_000L;
                }
                if (pendingReInvite != null && transport.protocol().equals("UDP") && now >= reInviteNextSend) {
                    transport.send(pendingReInvite);
                    reInviteInterval = Math.min(4000, reInviteInterval * 2);
                    reInviteNextSend = now + reInviteInterval * 1_000_000L;
                }

                SipMessage message;
                try { message = receiver.receive(200); } catch (SocketTimeoutException e) { continue; }
                if (!id.equals(message.first("Call-ID"))) continue;

                // Incoming in-dialog requests
                if (message.status() == 0) {
                    String method = message.startLine.split(" ", 2)[0];
                    if ("BYE".equals(method)) {
                        transport.send(ImsSecurity.dialogReply(message, 200));
                        state.accept("Ended by peer");
                        return;
                    }
                    if ("ACK".equals(method)) {
                        if (awaitingDelayedAck && message.body.length > 0) {
                            try { audio.answer(message.body); } catch (IOException ignored) {}
                            awaitingDelayedAck = false;
                        }
                        continue;
                    }
                    if ("UPDATE".equals(method)) {
                        if (!advanceRemoteSeq(message, "UPDATE")) {
                            transport.send(dialogResponse(message, 500, new byte[0], null));
                            continue;
                        }
                        SipSessionTimer.Negotiation neg = SipSessionTimer.negotiateAsUas(message);
                        if (neg.reject422) {
                            transport.send(dialogResponse(message, 422, new byte[0], neg));
                            continue;
                        }
                        if (message.first("Contact") != null) {
                            String c = contactUri(message.first("Contact"));
                            if (c != null) remoteTarget = c;
                        }
                        byte[] respBody = new byte[0];
                        if (message.body.length > 0) {
                            try {
                                String ans = audio.acceptOffer(message.body);
                                sdpAnswered = true;
                                respBody = ans.getBytes(StandardCharsets.US_ASCII);
                                QosPreconditions q = QosPreconditions.parse(message.body);
                                if (!mediaReady && (!q.present || q.ready(true)) && !hangup) {
                                    audio.start();
                                    mediaReady = true;
                                }
                            } catch (IOException e) {
                                transport.send(dialogResponse(message, 488, new byte[0], null));
                                continue;
                            }
                        }
                        if (neg.active) {
                            sessionTimer = neg;
                            sessionExpiryAt = System.nanoTime() + neg.expiryNanos();
                            sessionRefreshAt = neg.weRefresh ? System.nanoTime() + neg.refreshDelayNanos() : Long.MAX_VALUE;
                        }
                        transport.send(dialogResponse(message, 200, respBody, neg));
                        continue;
                    }
                    if ("INVITE".equals(method)) {
                        if (!connected) {
                            transport.send(dialogResponse(message, 491, new byte[0], null));
                            continue;
                        }
                        if (!advanceRemoteSeq(message, "INVITE")) {
                            transport.send(dialogResponse(message, 500, new byte[0], null));
                            continue;
                        }
                        SipSessionTimer.Negotiation neg = SipSessionTimer.negotiateAsUas(message);
                        if (neg.reject422) {
                            transport.send(dialogResponse(message, 422, new byte[0], neg));
                            continue;
                        }
                        if (message.first("Contact") != null) {
                            String c = contactUri(message.first("Contact"));
                            if (c != null) remoteTarget = c;
                        }
                        byte[] respBody;
                        if (message.body.length > 0) {
                            try {
                                String ans = audio.acceptOffer(message.body);
                                sdpAnswered = true;
                                respBody = ans.getBytes(StandardCharsets.US_ASCII);
                                String dir = SdpAnswer.offerDirection(message.body);
                                if ("sendonly".equals(dir) || "inactive".equals(dir)) {
                                    state.accept("On hold (remote)");
                                } else if (!appliedHold) {
                                    state.accept("Connected / RTP audio");
                                }
                            } catch (IOException e) {
                                transport.send(dialogResponse(message, 488, new byte[0], null));
                                continue;
                            }
                        } else {
                            respBody = audio.offer().getBytes(StandardCharsets.US_ASCII);
                            awaitingDelayedAck = true;
                        }
                        if (neg.active) {
                            sessionTimer = neg;
                            sessionExpiryAt = System.nanoTime() + neg.expiryNanos();
                            sessionRefreshAt = neg.weRefresh ? System.nanoTime() + neg.refreshDelayNanos() : Long.MAX_VALUE;
                        }
                        transport.send(dialogResponse(message, 200, respBody, neg));
                        continue;
                    }
                    if ("OPTIONS".equals(method) || "INFO".equals(method)) {
                        transport.send(dialogResponse(message, 200, new byte[0], null));
                        continue;
                    }
                    transport.send(ImsSecurity.dialogReply(message, 501));
                    continue;
                }

                // Responses to our in-dialog PRACK / UPDATE / re-INVITE
                String respCseq = message.first("CSeq");
                if (pendingPrackCseq > 0 && (pendingPrackCseq + " PRACK").equals(respCseq)) {
                    if (message.status() >= 200) {
                        pendingPrack = null;
                        pendingPrackCseq = -1;
                        prackNextSend = Long.MAX_VALUE;
                        if (message.status() < 300 && message.body.length > 0 && !hangup) {
                            audio.answer(message.body);
                            sdpAnswered = true;
                        }
                    }
                    continue;
                }
                if (pendingUpdateCseq > 0 && (pendingUpdateCseq + " UPDATE").equals(respCseq)) {
                    if (message.status() >= 200) {
                        pendingUpdate = null;
                        pendingUpdateCseq = -1;
                        updateNextSend = Long.MAX_VALUE;
                        if (message.status() == 200) {
                            if (message.body.length > 0 && !hangup) { audio.answer(message.body); sdpAnswered = true; }
                            SipSessionTimer.Negotiation neg = SipSessionTimer.parseAsUac(message);
                            if (neg.active) {
                                sessionTimer = neg;
                                sessionExpiryAt = System.nanoTime() + neg.expiryNanos();
                                sessionRefreshAt = neg.weRefresh ? System.nanoTime() + neg.refreshDelayNanos() : Long.MAX_VALUE;
                            }
                        } else if (message.status() == 422 && message.first("Min-SE") != null) {
                            int raised = SipSessionTimer.parseDelta(message.first("Min-SE"));
                            if (raised > minSe) {
                                minSe = raised;
                                sessionExpires = Math.max(sessionExpires, minSe);
                                sessionRefreshAt = System.nanoTime();
                            }
                        } else if (message.status() == 481 || message.status() == 408) {
                            hangup = true;
                        }
                    }
                    continue;
                }
                if (pendingReInviteCseq > 0 && (pendingReInviteCseq + " INVITE").equals(respCseq)) {
                    if (message.status() >= 200) {
                        String ackBranch = message.status() < 300 ? "z9hG4bK" + UUID.randomUUID() : pendingReInviteBranch;
                        transport.send(request("ACK", remoteTarget, pendingReInviteCseq, ackBranch, new byte[0], true));
                        pendingReInvite = null;
                        pendingReInviteCseq = -1;
                        reInviteNextSend = Long.MAX_VALUE;
                        if (message.status() == 200) {
                            if (message.body.length > 0) audio.answer(message.body);
                            SipSessionTimer.Negotiation neg = SipSessionTimer.parseAsUac(message);
                            if (neg.active) {
                                sessionTimer = neg;
                                sessionExpiryAt = System.nanoTime() + neg.expiryNanos();
                                sessionRefreshAt = neg.weRefresh ? System.nanoTime() + neg.refreshDelayNanos() : Long.MAX_VALUE;
                            }
                            state.accept(appliedHold ? "On hold" : "Connected / RTP audio");
                        } else if (message.status() == 481 || message.status() == 408) {
                            hangup = true;
                        }
                    }
                    continue;
                }

                if (!(inviteCseq + " INVITE").equals(respCseq)) continue;
                state.accept(responseSummary(message));

                // Provisional 1xx responses
                if (message.status() < 200) {
                    provisional = true;
                    state.accept(message.status() == 180 ? "Ringing" : "Call progress / SIP " + message.status());
                    if (message.status() == 100) continue;

                    String provTo = message.first("To");
                    boolean hasToTag = SipMessage.parameter(provTo, "tag") != null;
                    if (hasToTag) {
                        if (!Objects.equals(lastEarlyTo, provTo)) {
                            lastEarlyTo = provTo;
                            lastRSeq = -1;
                        }
                        remoteTo = provTo;
                        String earlyContact = contactUri(message.first("Contact"));
                        if (earlyContact != null) remoteTarget = earlyContact;
                        List<String> rr = message.values("Record-Route");
                        if (!rr.isEmpty()) dialogRoutes = recordRoutes(rr);
                    }

                    boolean reliable = isReliableProvisional(message);
                    if (reliable) {
                        if (!hasToTag) throw new IOException("Reliable 1xx missing To tag");
                        long rseqVal;
                        try { rseqVal = Long.parseLong(message.first("RSeq").trim()); }
                        catch (NumberFormatException e) { throw new IOException("Invalid RSeq in reliable 1xx"); }
                        if (lastRSeq >= 0 && rseqVal <= lastRSeq) continue; // duplicate retransmission
                        if (lastRSeq >= 0 && rseqVal != lastRSeq + 1) continue; // out-of-order
                        lastRSeq = rseqVal;
                        pendingPrackCseq = ++localCseq;
                        String rack = rseqVal + " " + inviteCseq + " INVITE";
                        pendingPrack = request("PRACK", remoteTarget != null ? remoteTarget : target,
                                pendingPrackCseq, "z9hG4bK" + UUID.randomUUID(), new byte[0], true,
                                Collections.singletonList(new SipMessage.Header("RAck", rack)));
                        transport.send(pendingPrack);
                        prackInterval = 500;
                        prackNextSend = System.nanoTime() + 500_000_000L;
                    }

                    if (message.body.length > 0 && !hangup) {
                        QosPreconditions peerQos = QosPreconditions.parse(message.body);
                        audio.answer(message.body);
                        sdpAnswered = true;
                        if (peerQos.peerRequestedConfirmation() && remoteTarget != null) {
                            pendingUpdateCseq = ++localCseq;
                            byte[] updateSdp = QosPreconditions.applyToOffer(audio.offer(), peerQos, true)
                                    .getBytes(StandardCharsets.US_ASCII);
                            pendingUpdate = request("UPDATE", remoteTarget, pendingUpdateCseq,
                                    "z9hG4bK" + UUID.randomUUID(), updateSdp, true);
                            transport.send(pendingUpdate);
                            updateInterval = 500;
                            updateNextSend = System.nanoTime() + 500_000_000L;
                        }
                        if ((message.status() == 183 || message.status() == 180)
                                && !mediaReady && (!peerQos.present || peerQos.ready(true))) {
                            audio.start();
                            mediaReady = true;
                            state.accept("Early media / RTP active");
                        }
                    }
                    continue;
                }

                // Final response to initial INVITE
                remoteTo = message.first("To");
                if (message.status() == 422 && message.first("Min-SE") != null && retries422 < 2 && !hangup) {
                    transport.send(request("ACK", target, inviteCseq, branch, new byte[0], true));
                    int raised = SipSessionTimer.parseDelta(message.first("Min-SE"));
                    if (raised > minSe) {
                        minSe = raised;
                        sessionExpires = Math.max(sessionExpires, minSe);
                        retries422++;
                        inviteCseq = ++localCseq;
                        branch = "z9hG4bK" + UUID.randomUUID();
                        provisional = false;
                        lastRSeq = -1;
                        lastEarlyTo = null;
                        dialogRoutes = routes;
                        remoteTarget = null;
                        invite = request("INVITE", target, inviteCseq, branch,
                                audio.offer().getBytes(StandardCharsets.US_ASCII), false);
                        transport.send(invite);
                        interval = 500;
                        nextSend = System.nanoTime() + 500_000_000L;
                        continue;
                    }
                }
                finalReceived = true;
                if (message.status() >= 300) {
                    transport.send(request("ACK", target, inviteCseq, branch, new byte[0], true));
                    throw new IOException("INVITE rejected: " + responseSummary(message));
                }
                remoteTarget = contactUri(message.first("Contact"));
                if (remoteTarget == null) throw new IOException("INVITE 200 missing Contact");
                dialogRoutes = recordRoutes(message.values("Record-Route"));
                state.accept("Dialog established / To-tag=" + SipMessage.parameter(remoteTo, "tag") + " / routes=" + dialogRoutes.size());
                state.accept("Dialog route set / " + dialogRoutes.toString().replaceAll("(?i)(sips?:)[^<>\\s@]+@", "$1[user]@"));
                transport.send(request("ACK", remoteTarget, inviteCseq, "z9hG4bK" + UUID.randomUUID(), new byte[0], true));
                if (!connected) {
                    connected = true;
                    SipSessionTimer.Negotiation neg = SipSessionTimer.parseAsUac(message);
                    if (neg.active) {
                        sessionTimer = neg;
                        sessionExpiryAt = System.nanoTime() + neg.expiryNanos();
                        sessionRefreshAt = neg.weRefresh ? System.nanoTime() + neg.refreshDelayNanos() : Long.MAX_VALUE;
                    }
                    if (message.body.length > 0 || !sdpAnswered) {
                        audio.answer(message.body);
                        sdpAnswered = true;
                    }
                    if (!mediaReady) { audio.start(); mediaReady = true; }
                    state.accept("Connected / RTP audio");
                }
            }
            if (cancelled) { state.accept("Ended / cancelled"); return; }
            throw new SocketTimeoutException("INVITE timed out");
        } catch (Exception e) {
            try {
                if (connected && remoteTarget != null) {
                    state.accept("TX BYE / local failure: " + e.getClass().getSimpleName() + ": " + e.getMessage());
                    transport.send(request("BYE", remoteTarget, ++localCseq, "z9hG4bK" + UUID.randomUUID(), new byte[0], true));
                } else if (invite != null && !cancelled && !finalReceived) {
                    transport.send(request("CANCEL", target, inviteCseq, branch, new byte[0], false));
                }
            } catch (Exception ignored) {}
            throw e;
        } finally {
            if (!audioClosed) audio.close();
            if (receiver != null && receiver != transport) receiver.close();
        }
    }

    public static List<String> recordRoutes(List<String> headers) throws IOException {
        List<String> result = new ArrayList<>();
        for (String value : headers) {
            int begin = 0, angle = 0;
            boolean quoted = false, escaped = false;
            for (int i = 0; i < value.length(); i++) {
                char c = value.charAt(i);
                if (escaped) { escaped = false; continue; }
                if (quoted && c == '\\') { escaped = true; continue; }
                if (c == '"') { quoted = !quoted; continue; }
                if (quoted) continue;
                if (c == '<') angle++;
                else if (c == '>') angle--;
                else if (c == ',' && angle == 0) { result.add(value.substring(begin, i).trim()); begin = i + 1; }
                if (angle < 0 || angle > 1) throw new IOException("Invalid Record-Route brackets");
            }
            if (quoted || angle != 0) throw new IOException("Invalid Record-Route value");
            result.add(value.substring(begin).trim());
        }
        for (String route : result) if (route.isEmpty() || contactUri(route) == null) throw new IOException("Empty Record-Route");
        Collections.reverse(result);
        return result;
    }

    public static String responseSummary(SipMessage message) {
        StringBuilder summary = new StringBuilder(message.startLine);
        for (String name : new String[]{"Warning", "Reason", "Accept", "Accept-Encoding", "Accept-Language", "Unsupported", "Require"})
            for (String value : message.values(name))
                summary.append(" / ").append(name).append(": ").append(value.length() > 512 ? value.substring(0, 512) : value);
        if (message.body.length > 0) summary.append(" / ").append(mediaSummary(message));
        return summary.toString();
    }

    private static String mediaSummary(SipMessage message) {
        StringBuilder summary = new StringBuilder();
        for (String line : new String(message.body, StandardCharsets.US_ASCII).split("\\r?\\n"))
            if (line.startsWith("c=IN ") || line.startsWith("m=audio ") || line.startsWith("b=")
                    || line.startsWith("a=rtpmap:") || line.startsWith("a=fmtp:")
                    || line.startsWith("a=curr:") || line.startsWith("a=des:") || line.startsWith("a=conf:")
                    || line.equals("a=sendrecv") || line.equals("a=sendonly") || line.equals("a=recvonly") || line.equals("a=inactive")) {
                if (summary.length() > 1500) break;
                if (summary.length() > 0) summary.append(" | ");
                summary.append(line.length() > 256 ? line.substring(0, 256) : line);
            }
        return summary.length() == 0 ? "body " + message.body.length + " bytes" : summary.toString();
    }

    private static String contactUri(String contact) {
        if (contact == null) return null;
        int a = contact.indexOf('<'), b = contact.indexOf('>');
        return a >= 0 && b > a ? contact.substring(a + 1, b) : contact.split(";", 2)[0].trim();
    }
}
