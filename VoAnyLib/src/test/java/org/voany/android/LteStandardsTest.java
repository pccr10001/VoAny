package org.voany.android;

import org.junit.Test;
import static org.junit.Assert.*;
import org.voany.android.ims.*;
import org.voany.android.net.UserspaceEsp;
import org.voany.android.sip.*;
import java.io.IOException;
import java.net.*;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * Strict 3GPP LTE / VoLTE / VoWiFi standards compliance test suite:
 * TS 24.229, TS 33.203, TS 26.114, GSMA IR.92, GSMA IR.51,
 * RFC 3262 (PRACK), RFC 3311 (UPDATE), RFC 3312 (QoS), RFC 3329 (sec-agree),
 * RFC 3550 (RTCP), RFC 3602 (AES-CBC ESP), RFC 3680 (reg-event XML),
 * RFC 4028 (Session Timers), RFC 4169 (AKAv2-MD5), RFC 4733 (DTMF).
 */
public class LteStandardsTest {

    // 1. TS 24.229 Section 5.1.1.2 & 5.1.1.4.1 REGISTER feature tags & renewal formula
    @Test public void ts24229RenewalDelayFollowsExactStandardFormula() {
        assertEquals(6600L, ImsRegistration.renewalDelaySeconds(7200));
        assertEquals(3000L, ImsRegistration.renewalDelaySeconds(3600));
        assertEquals(601L, ImsRegistration.renewalDelaySeconds(1201));
        assertEquals(600L, ImsRegistration.renewalDelaySeconds(1200));
        assertEquals(300L, ImsRegistration.renewalDelaySeconds(600));
        assertEquals(1L, ImsRegistration.renewalDelaySeconds(1));
        assertEquals(0L, ImsRegistration.renewalDelaySeconds(0));
    }

    @Test public void registerAdvertisesMmtelAudioSmsipAndAkav2Works() throws Exception {
        byte[] res = new byte[]{1, 2, 3, 4, 5, 6, 7, 8};
        byte[] ck = new byte[16]; Arrays.fill(ck, (byte) 0x22);
        byte[] ik = new byte[16]; Arrays.fill(ik, (byte) 0x33);

        // Verify RFC 4169 Section 3.2 exact PRF(RES || IK || CK, "http-digest-akav2-password")
        byte[] concat = new byte[8 + 16 + 16];
        System.arraycopy(res, 0, concat, 0, 8);
        System.arraycopy(ik, 0, concat, 8, 16);
        System.arraycopy(ck, 0, concat, 24, 16);
        Mac hmac = Mac.getInstance("HmacMD5");
        hmac.init(new SecretKeySpec(concat, "HmacMD5"));
        byte[] expectedPw = Base64.getEncoder().encode(hmac.doFinal("http-digest-akav2-password".getBytes(StandardCharsets.US_ASCII)));
        assertArrayEquals(expectedPw, SipDigest.akav2Password(res, ik, ck));

        // Full REGISTER flow against AKAv2-MD5 proxy
        List<SipMessage> sent = new ArrayList<>();
        SipTransport proxy = new SipTransport() {
            int n;
            public void send(SipMessage m) { sent.add(m); n++; }
            public SipMessage receive(int timeout) {
                SipMessage req = sent.get(sent.size() - 1);
                List<SipMessage.Header> h = new ArrayList<>();
                for (String k : new String[]{"Via", "Call-ID", "CSeq"}) h.add(new SipMessage.Header(k, req.first(k)));
                if (n == 1) {
                    h.add(new SipMessage.Header("WWW-Authenticate",
                            "Digest realm=\"ims.example\", algorithm=AKAv2-MD5, nonce=\""
                                    + Base64.getEncoder().encodeToString(new byte[32]) + "\", qop=\"auth\""));
                    return new SipMessage("SIP/2.0 401 Unauthorized", h, new byte[0]);
                }
                Map<String, String> auth = SipDigest.parameters(req.first("Authorization"));
                assertEquals("AKAv2-MD5", auth.get("algorithm"));
                String expectedResp = SipDigest.response("user@ims.example",
                        new SipDigest.Challenge("Digest realm=\"ims.example\", algorithm=AKAv2-MD5, nonce=\""
                                + Base64.getEncoder().encodeToString(new byte[32]) + "\", qop=\"auth\""),
                        expectedPw, "REGISTER", "sip:ims.example", auth.get("nc"), auth.get("cnonce"), new byte[0]);
                assertEquals(expectedResp, auth.get("response"));
                h.add(new SipMessage.Header("Expires", "3600"));
                return new SipMessage("SIP/2.0 200 OK", h, new byte[0]);
            }
            public InetSocketAddress local() { return new InetSocketAddress("127.0.0.1", 5062); }
            public String protocol() { return "TCP"; }
            public void close() {}
        };
        ImsRegistration reg = new ImsRegistration(
                new ImsRegistration.Identity("user@ims.example", "sip:user@ims.example", "ims.example"),
                proxy, (rand, autn) -> {
            byte[] out = new byte[44];
            out[0] = (byte) 0xdb;
            out[1] = 8; System.arraycopy(res, 0, out, 2, 8);
            out[10] = 16; System.arraycopy(ck, 0, out, 11, 16);
            out[27] = 16; System.arraycopy(ik, 0, out, 28, 16);
            return out;
        }, text -> {});
        ImsRegistration.Result r = reg.register(7200);
        assertEquals(3600, r.expires);
        String contact = sent.get(0).first("Contact");
        assertTrue(contact.contains("+g.3gpp.icsi-ref=\"urn%3Aurn-7%3A3gpp-service.ims.icsi.mmtel\""));
        assertTrue(contact.contains(";audio"));
        assertTrue(contact.contains(";+g.3gpp.smsip"));
        assertTrue(sent.get(0).first("Allow").contains("PRACK"));
        assertTrue(sent.get(0).first("Allow").contains("UPDATE"));
        reg.close();
    }

    // 2. RFC 3329 Section 2.3.1 Security-Server q= priority + TS 33.203 omitted ealg=null & aes-cbc
    @Test public void securityServerSelectsHighestQAndSupportsAesCbcAndOmittedEalg() throws Exception {
        List<String> headers = Arrays.asList(
                "ipsec-3gpp;q=0.4;alg=hmac-md5-96;ealg=null;spi-c=1001;spi-s=1002;port-c=5001;port-s=5002, "
                        + "ipsec-3gpp;q=0.9;alg=hmac-sha-1-96;ealg=aes-cbc;spi-c=2001;spi-s=2002;port-c=6001;port-s=6002",
                "ipsec-3gpp;q=0.7;alg=hmac-sha-1-96;spi-c=3001;spi-s=3002;port-c=7001;port-s=7002");
        ImsSecurity.ServerProposal best = ImsSecurity.selectSecurityServer(headers, true, true);
        assertTrue(best.sha1);
        assertTrue(best.aesCbc);
        assertEquals(2001, best.spiC);
        assertEquals(6002, best.portS);

        // When AES-CBC is disabled, q=0.7 with omitted ealg (TS 33.203 default null) beats q=0.4
        ImsSecurity.ServerProposal noAes = ImsSecurity.selectSecurityServer(headers, true, false);
        assertTrue(noAes.sha1);
        assertFalse(noAes.aesCbc);
        assertEquals(3001, noAes.spiC);
    }

    // 3. RFC 3602 / TS 33.203 UserspaceEsp AES-128-CBC encryption + HMAC integrity + replay
    @Test public void userspaceEspAesCbcEncryptsAndAuthenticatesIpv4AndIpv6() throws Exception {
        byte[] ik = new byte[16], ck = new byte[16];
        for (int i = 0; i < 16; i++) { ik[i] = (byte) (i + 1); ck[i] = (byte) (0xA0 + i); }
        byte[] ue4 = InetAddress.getByName("10.20.1.9").getAddress();
        byte[] peer4 = InetAddress.getByName("10.21.0.1").getAddress();

        for (boolean sha : new boolean[]{false, true}) {
            try (UserspaceEsp ue = new UserspaceEsp(ue4, peer4, 5101, 6101, 7807, 7777, 4098, 4099, 10000, 10001, sha, ik, true, ck);
                 UserspaceEsp srv = new UserspaceEsp(peer4, ue4, 7807, 7777, 5101, 6101, 10000, 10001, 4098, 4099, sha, ik, true, ck)) {
                byte[] pkt = new byte[44];
                pkt[0] = 0x45; pkt[3] = 44; pkt[8] = 64; pkt[9] = 17;
                System.arraycopy(ue4, 0, pkt, 12, 4); System.arraycopy(peer4, 0, pkt, 16, 4);
                pkt[20] = (byte) (5101 >> 8); pkt[21] = (byte) 5101;
                pkt[22] = (byte) (7777 >> 8); pkt[23] = (byte) 7777;
                pkt[25] = 24;
                byte[] secretMarker = "REGISTER sip:ims".getBytes(StandardCharsets.US_ASCII);
                System.arraycopy(secretMarker, 0, pkt, 28, secretMarker.length);

                byte[] enc1 = ue.encode(pkt);
                byte[] enc2 = ue.encode(pkt);
                assertEquals(50, enc1[9]);
                // Plaintext MUST NOT appear inside encrypted ESP payload
                String wireAscii = new String(enc1, StandardCharsets.ISO_8859_1);
                assertFalse(wireAscii.contains("REGISTER sip:ims"));
                // Random IV makes repeated encryptions differ
                assertFalse(Arrays.equals(Arrays.copyOfRange(enc1, 28, enc1.length - 12),
                        Arrays.copyOfRange(enc2, 28, enc2.length - 12)));

                // Tampered ciphertext rejected without advancing replay window
                byte[] bad = enc1.clone();
                bad[40] ^= 0x55;
                try { srv.decode(bad); fail(); } catch (IOException expected) { assertTrue(expected.getMessage().contains("integrity")); }

                byte[] dec1 = srv.decode(enc1);
                assertEquals(17, dec1[9]);
                assertArrayEquals(Arrays.copyOfRange(pkt, 20, pkt.length), Arrays.copyOfRange(dec1, 20, dec1.length));
                try { srv.decode(enc1); fail(); } catch (IOException expected) { assertTrue(expected.getMessage().contains("replay")); }
                byte[] dec2 = srv.decode(enc2);
                assertArrayEquals(Arrays.copyOfRange(pkt, 20, pkt.length), Arrays.copyOfRange(dec2, 20, dec2.length));
            }
        }

        // IPv6 TCP AES-128-CBC round-trip
        byte[] ue6 = InetAddress.getByName("2001:db8:1::9").getAddress();
        byte[] peer6 = InetAddress.getByName("2001:db8:2::1").getAddress();
        try (UserspaceEsp ue = new UserspaceEsp(ue6, peer6, 5101, 6101, 7807, 7777, 4098, 4099, 10000, 10001, true, ik, true, ck);
             UserspaceEsp srv = new UserspaceEsp(peer6, ue6, 7807, 7777, 5101, 6101, 10000, 10001, 4098, 4099, true, ik, true, ck)) {
            byte[] pkt6 = new byte[40 + 24];
            pkt6[0] = 0x60; pkt6[5] = 24; pkt6[6] = 6; pkt6[7] = 64;
            System.arraycopy(ue6, 0, pkt6, 8, 16); System.arraycopy(peer6, 0, pkt6, 24, 16);
            pkt6[40] = (byte) (5101 >> 8); pkt6[41] = (byte) 5101;
            pkt6[42] = (byte) (7777 >> 8); pkt6[43] = (byte) 7777;
            System.arraycopy("INVITE sip:ims".getBytes(StandardCharsets.US_ASCII), 0, pkt6, 48, 14);
            byte[] wire6 = ue.encode(pkt6);
            assertEquals(50, wire6[6]);
            assertFalse(new String(wire6, StandardCharsets.ISO_8859_1).contains("INVITE sip:ims"));
            assertArrayEquals(pkt6, srv.decode(wire6));
        }
    }

    // 4. RFC 3680 / TS 24.229 Section 5.1.1.3 reginfo+xml NOTIFY evaluation
    @Test public void regEventParserHandlesDeactivatedShortenedRejectedAndSubscriptionState() {
        String deactivatedXml = "<?xml version=\"1.0\"?><reginfo xmlns=\"urn:ietf:params:xml:ns:reginfo\" version=\"2\" state=\"full\">"
                + "<registration aor=\"sip:me@ims.example\" id=\"r1\" state=\"terminated\">"
                + "<contact id=\"c1\" state=\"terminated\" event=\"deactivated\"><uri>sip:me@10.0.0.1:6101</uri></contact>"
                + "</registration></reginfo>";
        SipMessage n1 = new SipMessage("NOTIFY sip:me@10.0.0.1:6101 SIP/2.0", Arrays.asList(
                new SipMessage.Header("Event", "reg"),
                new SipMessage.Header("Subscription-State", "terminated;reason=deactivated;retry-after=15")),
                deactivatedXml.getBytes(StandardCharsets.UTF_8));
        RegEventParser.Outcome o1 = RegEventParser.evaluate(n1, "sip:me@10.0.0.1:6101", "uuid-1");
        assertEquals(RegEventParser.Action.RE_REGISTER, o1.action);
        assertTrue(o1.resubscribe);
        assertEquals(15, o1.retryAfterSeconds);

        // Multiple contacts: ignore other device's rejection, act only on own contact shortening
        String multiXml = "<reginfo xmlns=\"urn:ietf:params:xml:ns:reginfo\" version=\"3\" state=\"partial\">"
                + "<registration aor=\"sip:me@ims.example\" id=\"r1\" state=\"active\">"
                + "<contact id=\"other\" state=\"terminated\" event=\"rejected\"><uri>sip:me@10.0.0.99:5060</uri></contact>"
                + "<contact id=\"mine\" state=\"active\" event=\"shortened\" expires=\"300\"><uri>sip:me@10.0.0.1:6101</uri></contact>"
                + "</registration></reginfo>";
        SipMessage n2 = new SipMessage("NOTIFY sip:me@10.0.0.1:6101 SIP/2.0",
                Collections.singletonList(new SipMessage.Header("Event", "reg")),
                multiXml.getBytes(StandardCharsets.UTF_8));
        RegEventParser.Outcome o2 = RegEventParser.evaluate(n2, "sip:me@10.0.0.1:6101", "uuid-1");
        assertEquals(RegEventParser.Action.SHORTENED, o2.action);
        assertEquals(300, o2.shortenedExpires);
        assertFalse(o2.resubscribe);

        String rejectedXml = "<reginfo version=\"4\" state=\"full\"><registration aor=\"sip:me@ims.example\" id=\"r1\" state=\"terminated\">"
                + "<contact id=\"mine\" state=\"terminated\" event=\"rejected\"><uri>sip:me@10.0.0.1:6101</uri></contact>"
                + "</registration></reginfo>";
        RegEventParser.Outcome o3 = RegEventParser.evaluate(
                new SipMessage("NOTIFY sip:me@10.0.0.1:6101 SIP/2.0", Collections.emptyList(), rejectedXml.getBytes(StandardCharsets.UTF_8)),
                "sip:me@10.0.0.1:6101", "uuid-1");
        assertEquals(RegEventParser.Action.UNREGISTERED, o3.action);

        // DTD/XXE rejected cleanly without crashing
        String xxe = "<!DOCTYPE foo [<!ENTITY x \"bad\">]><reginfo><registration state=\"terminated\"/></reginfo>";
        RegEventParser.Outcome o4 = RegEventParser.evaluate(
                new SipMessage("NOTIFY sip:me@10.0.0.1:6101 SIP/2.0", Collections.emptyList(), xxe.getBytes(StandardCharsets.UTF_8)),
                "sip:me@10.0.0.1:6101", "uuid-1");
        assertEquals(RegEventParser.Action.NONE, o4.action);
    }

    // 5. OutgoingCall: RFC 3262 PRACK + RFC 3312 QoS UPDATE + mid-call UPDATE & re-INVITE hold
    @Test public void outgoingCallCompletesPrackPreconditionsUpdateAndMidCallHold() throws Exception {
        String sdp183 = "v=0\r\no=- 1 1 IN IP4 127.0.0.2\r\ns=s\r\nc=IN IP4 127.0.0.2\r\nt=0 0\r\n"
                + "m=audio 7010 RTP/AVPF 97\r\na=rtpmap:97 AMR-WB/16000\r\na=sendrecv\r\n"
                + "a=curr:qos local none\r\na=curr:qos remote sendrecv\r\n"
                + "a=des:qos mandatory local sendrecv\r\na=des:qos mandatory remote sendrecv\r\n"
                + "a=conf:qos remote sendrecv\r\n";
        String holdReInviteSdp = "v=0\r\no=- 1 2 IN IP4 127.0.0.2\r\ns=s\r\nc=IN IP4 127.0.0.2\r\nt=0 0\r\n"
                + "m=audio 7010 RTP/AVPF 97\r\na=rtpmap:97 AMR-WB/16000\r\na=sendonly\r\n";
        String localOffer = "v=0\r\no=- 9 1 IN IP4 127.0.0.1\r\ns=VoAny\r\nc=IN IP4 127.0.0.1\r\nt=0 0\r\n"
                + "m=audio 5002 RTP/AVP 97\r\na=rtpmap:97 AMR-WB/16000\r\na=sendrecv\r\n"
                + QosPreconditions.offerAttributes(true);

        List<SipMessage> sent = new CopyOnWriteArrayList<>();
        BlockingQueue<SipMessage> rx = new LinkedBlockingQueue<>();
        List<String> states = new CopyOnWriteArrayList<>();
        OutgoingCall[] ref = new OutgoingCall[1];

        OutgoingCall.Media media = new OutgoingCall.Media() {
            public String offer() { return localOffer; }
            public void answer(byte[] sdp) {}
            public String acceptOffer(byte[] offer) throws IOException {
                return SdpAnswer.create(localOffer, offer, 97);
            }
            public void start() {}
            public void close() {}
        };

        SipTransport transport = new SipTransport() {
            boolean sent183, sent180, sent200, sentReInvite;
            public void send(SipMessage m) {
                sent.add(m);
                if (m.startLine.startsWith("INVITE ") && !sent183) {
                    sent183 = true;
                    // Send reliable 183 twice (second is duplicate RSeq=42 to verify dedup!)
                    SipMessage r183 = reply(m, "SIP/2.0 183 Session Progress", Arrays.asList(
                            new SipMessage.Header("Require", "100rel"),
                            new SipMessage.Header("RSeq", "42"),
                            new SipMessage.Header("Contact", "<sip:peer@remote.example>")),
                            sdp183.getBytes(StandardCharsets.US_ASCII));
                    rx.offer(r183);
                    rx.offer(r183);
                } else if (m.startLine.startsWith("PRACK ")) {
                    rx.offer(reply(m, "SIP/2.0 200 OK", Collections.emptyList(), new byte[0]));
                    if (m.first("RAck").startsWith("42 ") && !sent180) {
                        sent180 = true;
                        SipMessage inv = sent.get(0);
                        rx.offer(reply(inv, "SIP/2.0 180 Ringing", Arrays.asList(
                                new SipMessage.Header("Require", "100rel"),
                                new SipMessage.Header("RSeq", "43"),
                                new SipMessage.Header("Contact", "<sip:peer@remote.example>")), new byte[0]));
                    } else if (m.first("RAck").startsWith("43 ") && !sent200) {
                        sent200 = true;
                        SipMessage inv = sent.get(0);
                        rx.offer(reply(inv, "SIP/2.0 200 OK", Arrays.asList(
                                new SipMessage.Header("Contact", "<sip:peer@remote.example>"),
                                new SipMessage.Header("Session-Expires", "1800;refresher=uas")), new byte[0]));
                    }
                } else if (m.startLine.startsWith("UPDATE ")) {
                    rx.offer(reply(m, "SIP/2.0 200 OK", Collections.emptyList(), new byte[0]));
                } else if (m.startLine.startsWith("ACK ") && !sentReInvite) {
                    sentReInvite = true;
                    // Send incoming mid-call UPDATE (session refresh) + re-INVITE (remote hold)
                    SipMessage inv = sent.get(0);
                    rx.offer(new SipMessage("UPDATE sip:voany@127.0.0.1:5060 SIP/2.0", Arrays.asList(
                            new SipMessage.Header("Via", "SIP/2.0/TCP remote.example;branch=z9hG4bKupd1"),
                            new SipMessage.Header("From", inv.first("To") + ";tag=peer"),
                            new SipMessage.Header("To", inv.first("From")),
                            new SipMessage.Header("Call-ID", inv.first("Call-ID")),
                            new SipMessage.Header("CSeq", "10 UPDATE"),
                            new SipMessage.Header("Session-Expires", "1800;refresher=uas")), new byte[0]));
                    rx.offer(new SipMessage("INVITE sip:voany@127.0.0.1:5060 SIP/2.0", Arrays.asList(
                            new SipMessage.Header("Via", "SIP/2.0/TCP remote.example;branch=z9hG4bKreinv1"),
                            new SipMessage.Header("From", inv.first("To") + ";tag=peer"),
                            new SipMessage.Header("To", inv.first("From")),
                            new SipMessage.Header("Call-ID", inv.first("Call-ID")),
                            new SipMessage.Header("CSeq", "11 INVITE"),
                            new SipMessage.Header("Content-Type", "application/sdp")),
                            holdReInviteSdp.getBytes(StandardCharsets.US_ASCII)));
                } else if (m.status() == 200 && "11 INVITE".equals(m.first("CSeq"))) {
                    ref[0].hangup();
                } else if (m.startLine.startsWith("BYE ")) {
                    rx.offer(reply(m, "SIP/2.0 200 OK", Collections.emptyList(), new byte[0]));
                }
            }
            private SipMessage reply(SipMessage req, String status, List<SipMessage.Header> extra, byte[] body) {
                List<SipMessage.Header> h = new ArrayList<>();
                for (String k : new String[]{"Via", "From", "To", "Call-ID", "CSeq"}) {
                    String v = req.first(k);
                    if ("To".equals(k) && SipMessage.parameter(v, "tag") == null) v += ";tag=peer";
                    h.add(new SipMessage.Header(k, v));
                }
                h.addAll(extra);
                if (body.length > 0) h.add(new SipMessage.Header("Content-Type", "application/sdp"));
                return new SipMessage(status, h, body);
            }
            public SipMessage receive(int timeout) throws IOException {
                try {
                    SipMessage m = rx.poll(timeout, TimeUnit.MILLISECONDS);
                    if (m == null) throw new SocketTimeoutException();
                    return m;
                } catch (InterruptedException e) { throw new IOException(e); }
            }
            public InetSocketAddress local() { return new InetSocketAddress("127.0.0.1", 5060); }
            public String protocol() { return "TCP"; }
            public void close() {}
        };

        ref[0] = new OutgoingCall(transport, "ims.example", "sip:me@ims.example", "488", Collections.emptyList(), media, states::add);
        ref[0].run();

        // Verify INVITE headers
        SipMessage inv = sent.get(0);
        assertTrue(inv.first("Supported").contains("100rel"));
        assertTrue(inv.first("Supported").contains("precondition"));
        assertTrue(inv.first("Supported").contains("timer"));
        assertEquals("1800", inv.first("Session-Expires"));
        assertEquals("90", inv.first("Min-SE"));

        // Exactly TWO PRACKs (42 and 43 — duplicate 42 was deduplicated!)
        long prack42 = sent.stream().filter(m -> m.startLine.startsWith("PRACK ") && "42 1 INVITE".equals(m.first("RAck"))).count();
        long prack43 = sent.stream().filter(m -> m.startLine.startsWith("PRACK ") && "43 1 INVITE".equals(m.first("RAck"))).count();
        assertEquals(1, prack42);
        assertEquals(1, prack43);

        // Outgoing UPDATE sent to satisfy a=conf:qos remote sendrecv
        assertTrue(sent.stream().anyMatch(m -> m.startLine.startsWith("UPDATE ")
                && new String(m.body, StandardCharsets.US_ASCII).contains("a=curr:qos local sendrecv")));

        // Mid-call UPDATE and re-INVITE (remote hold) answered with 200 OK and a=recvonly!
        assertTrue(sent.stream().anyMatch(m -> m.status() == 200 && "10 UPDATE".equals(m.first("CSeq"))));
        SipMessage reInv200 = sent.stream().filter(m -> m.status() == 200 && "11 INVITE".equals(m.first("CSeq"))).findFirst().get();
        String reInvAns = new String(reInv200.body, StandardCharsets.US_ASCII);
        assertTrue(reInvAns.contains("RTP/AVPF 97"));
        assertTrue(reInvAns.contains("a=recvonly"));
        assertTrue(states.contains("On hold (remote)"));
    }

    // 6. RFC 4028: OutgoingCall 422 Session Interval Too Small retry
    @Test public void outgoingCallRetriesOn422MinSe() throws Exception {
        List<SipMessage> sent = new ArrayList<>();
        OutgoingCall[] ref = new OutgoingCall[1];
        OutgoingCall.Media media = new OutgoingCall.Media() {
            public String offer() { return "v=0\r\n"; }
            public void answer(byte[] sdp) {}
            public void start() {}
            public void close() {}
        };
        SipTransport transport = new SipTransport() {
            int invites;
            public void send(SipMessage m) { sent.add(m); if (m.startLine.startsWith("INVITE ")) invites++; }
            public SipMessage receive(int timeout) {
                SipMessage last = sent.get(sent.size() - 1);
                List<SipMessage.Header> h = new ArrayList<>();
                for (String k : new String[]{"Via", "From", "To", "Call-ID", "CSeq"}) {
                    String v = last.first(k);
                    if ("To".equals(k) && SipMessage.parameter(v, "tag") == null) v += ";tag=peer";
                    h.add(new SipMessage.Header(k, v));
                }
                if (last.startLine.startsWith("INVITE ") && invites == 1) {
                    h.add(new SipMessage.Header("Min-SE", "3600"));
                    return new SipMessage("SIP/2.0 422 Session Interval Too Small", h, new byte[0]);
                }
                h.add(new SipMessage.Header("Contact", "<sip:peer@remote.example>"));
                return new SipMessage("SIP/2.0 200 OK", h, new byte[0]);
            }
            public InetSocketAddress local() { return new InetSocketAddress("127.0.0.1", 5060); }
            public String protocol() { return "TCP"; }
            public void close() {}
        };
        ref[0] = new OutgoingCall(transport, "ims.example", "sip:me@ims.example", "488", Collections.emptyList(), media,
                s -> { if (s.startsWith("Connected")) ref[0].hangup(); });
        ref[0].run();
        List<SipMessage> invites = new ArrayList<>();
        for (SipMessage m : sent) if (m.startLine.startsWith("INVITE ")) invites.add(m);
        assertEquals(2, invites.size());
        assertEquals("1800", invites.get(0).first("Session-Expires"));
        assertEquals("3600", invites.get(1).first("Session-Expires"));
        assertEquals("3600", invites.get(1).first("Min-SE"));
        assertEquals("2 INVITE", invites.get(1).first("CSeq"));
    }

    // 7. RFC 4028 + mid-call re-INVITE on IncomingCall
    @Test public void incomingCallNegotiatesSessionTimerAndHandlesMidCallReInvite() throws Exception {
        String sdp = "v=0\r\no=- 1 1 IN IP4 127.0.0.2\r\ns=test\r\nc=IN IP4 127.0.0.2\r\nt=0 0\r\n"
                + "m=audio 7000 RTP/AVPF 110 101\r\na=rtpmap:110 AMR-WB/16000\r\na=rtpmap:101 telephone-event/16000\r\na=sendrecv\r\n";
        String holdSdp = sdp.replace("a=sendrecv", "a=sendonly");
        SipMessage inv = new SipMessage("INVITE sip:me@ims.example SIP/2.0", Arrays.asList(
                new SipMessage.Header("Via", "SIP/2.0/TCP peer:6000;branch=z9hG4bK1"),
                new SipMessage.Header("From", "<sip:caller@ims.example>;tag=caller"),
                new SipMessage.Header("To", "<sip:me@ims.example>"),
                new SipMessage.Header("Call-ID", "inc-timer-hold"),
                new SipMessage.Header("CSeq", "1 INVITE"),
                new SipMessage.Header("Contact", "<sip:caller@peer:6000>"),
                new SipMessage.Header("Require", "timer"),
                new SipMessage.Header("Supported", "timer"),
                new SipMessage.Header("Session-Expires", "1800;refresher=uac"),
                new SipMessage.Header("Content-Type", "application/sdp")), sdp.getBytes(StandardCharsets.US_ASCII));

        List<SipMessage> sent = new CopyOnWriteArrayList<>();
        IncomingCall[] ref = new IncomingCall[1];
        SipTransport ch = new SipTransport() {
            boolean reInvited;
            public void send(SipMessage m) throws IOException {
                sent.add(m);
                if (m.status() == 200 && "1 INVITE".equals(m.first("CSeq"))) {
                    ref[0].receive(new SipMessage("ACK sip:me@ims.example SIP/2.0", Arrays.asList(
                            new SipMessage.Header("Via", "SIP/2.0/TCP peer:6000;branch=z9hG4bKack1"),
                            new SipMessage.Header("From", inv.first("From")),
                            new SipMessage.Header("To", m.first("To")),
                            new SipMessage.Header("Call-ID", "inc-timer-hold"),
                            new SipMessage.Header("CSeq", "1 ACK")), new byte[0]), this);
                } else if (m.status() == 200 && "2 INVITE".equals(m.first("CSeq"))) {
                    ref[0].receive(new SipMessage("ACK sip:me@ims.example SIP/2.0", Arrays.asList(
                            new SipMessage.Header("Via", "SIP/2.0/TCP peer:6000;branch=z9hG4bKack2"),
                            new SipMessage.Header("From", inv.first("From")),
                            new SipMessage.Header("To", m.first("To")),
                            new SipMessage.Header("Call-ID", "inc-timer-hold"),
                            new SipMessage.Header("CSeq", "2 ACK")), new byte[0]), this);
                    ref[0].hangup();
                } else if (m.startLine.startsWith("BYE ")) {
                    ref[0].receive(IncomingCall.response(m, 200, null, null, new byte[0]), this);
                }
            }
            public SipMessage receive(int t) { throw new AssertionError(); }
            public InetSocketAddress local() { return new InetSocketAddress("127.0.0.1", 5000); }
            public String protocol() { return "TCP"; }
            public void close() {}
        };
        boolean[] sentHold = {false};
        ref[0] = new IncomingCall(inv, ch, "<sip:me@local:5000>", () -> new IncomingCall.Media() {
            public String acceptOffer(byte[] offer) throws IOException { return SdpAnswer.create(sdp.replace("7000", "5002"), offer, 110, 101, false); }
            public String offer() { return sdp; }
            public void answer(byte[] b) {}
            public void start() {}
            public void close() {}
        }, s -> {
            if (s.equals("Incoming call / Ringing")) ref[0].answer();
            if (s.startsWith("Connected") && !sentHold[0]) {
                sentHold[0] = true;
                SipMessage ok = sent.stream().filter(m -> m.status() == 200 && "1 INVITE".equals(m.first("CSeq"))).findFirst().get();
                try {
                    ref[0].receive(new SipMessage("INVITE sip:me@ims.example SIP/2.0", Arrays.asList(
                            new SipMessage.Header("Via", "SIP/2.0/TCP peer:6000;branch=z9hG4bK2"),
                            new SipMessage.Header("From", inv.first("From")),
                            new SipMessage.Header("To", ok.first("To")),
                            new SipMessage.Header("Call-ID", "inc-timer-hold"),
                            new SipMessage.Header("CSeq", "2 INVITE"),
                            new SipMessage.Header("Content-Type", "application/sdp")),
                            holdSdp.getBytes(StandardCharsets.US_ASCII)), ch);
                } catch (IOException e) { throw new RuntimeException(e); }
            }
        });
        ExecutorService exec = Executors.newSingleThreadExecutor();
        try { exec.submit(() -> { try { ref[0].run(); } catch (Exception e) { throw new RuntimeException(e); } }).get(3, TimeUnit.SECONDS); }
        finally { ref[0].close(); exec.shutdownNow(); }

        SipMessage ok1 = sent.stream().filter(m -> m.status() == 200 && "1 INVITE".equals(m.first("CSeq"))).findFirst().get();
        assertEquals("1800;refresher=uac", ok1.first("Session-Expires"));
        assertEquals("timer", ok1.first("Require"));
        String ok1Sdp = new String(ok1.body, StandardCharsets.US_ASCII);
        assertTrue(ok1Sdp.contains("m=audio 5002 RTP/AVPF 110 101\r\n"));
        assertTrue(ok1Sdp.contains("a=rtpmap:101 telephone-event/16000"));

        SipMessage ok2 = sent.stream().filter(m -> m.status() == 200 && "2 INVITE".equals(m.first("CSeq"))).findFirst().get();
        assertTrue(new String(ok2.body, StandardCharsets.US_ASCII).contains("a=recvonly"));
    }

    @Test public void incomingCallRejectsTooSmallSessionExpiresWith422() throws Exception {
        String sdp = "v=0\r\no=- 1 1 IN IP4 127.0.0.2\r\ns=t\r\nc=IN IP4 127.0.0.2\r\nt=0 0\r\nm=audio 7000 RTP/AVP 0\r\n";
        SipMessage inv = new SipMessage("INVITE sip:me@ims.example SIP/2.0", Arrays.asList(
                new SipMessage.Header("Via", "SIP/2.0/TCP peer:6000;branch=z9hG4bKlow"),
                new SipMessage.Header("From", "<sip:caller@ims.example>;tag=c"),
                new SipMessage.Header("To", "<sip:me@ims.example>"),
                new SipMessage.Header("Call-ID", "low-se"),
                new SipMessage.Header("CSeq", "1 INVITE"),
                new SipMessage.Header("Contact", "<sip:caller@peer:6000>"),
                new SipMessage.Header("Session-Expires", "30"),
                new SipMessage.Header("Content-Type", "application/sdp")), sdp.getBytes(StandardCharsets.US_ASCII));
        List<SipMessage> sent = new CopyOnWriteArrayList<>();
        IncomingCall[] ref = new IncomingCall[1];
        SipTransport ch = new SipTransport() {
            public void send(SipMessage m) throws IOException {
                sent.add(m);
                if (m.status() == 422) {
                    ref[0].receive(new SipMessage("ACK sip:me@ims.example SIP/2.0", Arrays.asList(
                            new SipMessage.Header("Via", inv.first("Via")),
                            new SipMessage.Header("From", inv.first("From")),
                            new SipMessage.Header("To", m.first("To")),
                            new SipMessage.Header("Call-ID", "low-se"),
                            new SipMessage.Header("CSeq", "1 ACK")), new byte[0]), this);
                }
            }
            public SipMessage receive(int t) { throw new AssertionError(); }
            public InetSocketAddress local() { return new InetSocketAddress("127.0.0.1", 5000); }
            public String protocol() { return "TCP"; }
            public void close() {}
        };
        ref[0] = new IncomingCall(inv, ch, "<sip:me@local:5000>", () -> { fail(); return null; }, s -> {});
        ExecutorService exec = Executors.newSingleThreadExecutor();
        try { exec.submit(() -> { try { ref[0].run(); } catch (Exception e) { throw new RuntimeException(e); } }).get(3, TimeUnit.SECONDS); }
        finally { ref[0].close(); exec.shutdownNow(); }
        SipMessage r422 = sent.stream().filter(m -> m.status() == 422).findFirst().get();
        assertEquals("90", r422.first("Min-SE"));
    }

    // 8. RFC 4733 DTMF & RFC 3550 RTCP SR+SDES & SDP direction/version bump
    @Test public void rfc4733DtmfAndRfc3550RtcpPacketsAreSpecCompliant() {
        assertEquals(0, RtpAudio.dtmfEventCode('0'));
        assertEquals(9, RtpAudio.dtmfEventCode('9'));
        assertEquals(10, RtpAudio.dtmfEventCode('*'));
        assertEquals(11, RtpAudio.dtmfEventCode('#'));
        assertEquals(15, RtpAudio.dtmfEventCode('d'));
        assertEquals(-1, RtpAudio.dtmfEventCode('x'));

        byte[] mid = RtpAudio.encodeDtmfEvent(11, false, 10, 320);
        assertEquals(4, mid.length);
        assertEquals(11, mid[0] & 0xFF);
        assertEquals(10, mid[1] & 0xFF); // E=0, R=0, vol=10
        assertEquals(320, ((mid[2] & 0xFF) << 8) | (mid[3] & 0xFF));

        byte[] end = RtpAudio.encodeDtmfEvent(5, true, 10, 1920);
        assertEquals(5, end[0] & 0xFF);
        assertEquals(0x8A, end[1] & 0xFF); // E=1, vol=10
        assertEquals(1920, ((end[2] & 0xFF) << 8) | (end[3] & 0xFF));

        // RFC 3550 compound RTCP SR (28B) + SDES CNAME (16B) = 44 bytes
        byte[] rtcp = RtpAudio.buildRtcpCompound(0x12345678, 1_700_000_000_000L, 48000, 100, 3200);
        assertEquals(44, rtcp.length);
        ByteBuffer bb = ByteBuffer.wrap(rtcp).order(ByteOrder.BIG_ENDIAN);
        assertEquals((byte) 0x80, bb.get(0));   // V=2, P=0, RC=0
        assertEquals(200, bb.get(1) & 0xFF);    // PT=SR
        assertEquals(6, bb.getShort(2));        // length=6 words (28 bytes)
        assertEquals(0x12345678, bb.getInt(4)); // SSRC
        assertEquals(48000, bb.getInt(16));     // RTP timestamp
        assertEquals(100, bb.getInt(20));       // packet count
        assertEquals(3200, bb.getInt(24));      // octet count
        assertEquals((byte) 0x81, bb.get(28));  // V=2, SC=1
        assertEquals(202, bb.get(29) & 0xFF);   // PT=SDES
        assertEquals(3, bb.getShort(30));       // length=3 words (16 bytes)
        assertEquals(1, bb.get(36));            // CNAME
        assertEquals(5, bb.get(37));            // "voany"

        // SdpAnswer.withDirection bumps o= version
        String orig = "v=0\r\no=- 12345 7 IN IP4 10.0.0.1\r\ns=VoAny\r\na=sendrecv\r\n";
        String held = SdpAnswer.withDirection(orig, "sendonly");
        assertTrue(held.contains("o=- 12345 8 IN IP4 10.0.0.1\r\n"));
        assertTrue(held.contains("a=sendonly\r\n"));
    }

    // 9. SipInbox routes in-dialog UPDATE and re-INVITE directly to active OutgoingCall dialog
    @Test public void sipInboxRoutesMidCallUpdateAndReInviteToOpenDialog() throws Exception {
        SipInbox inbox = new SipInbox();
        List<SipMessage> sent = new ArrayList<>();
        SipTransport ch = new SipTransport() {
            public void send(SipMessage m) { sent.add(m); }
            public SipMessage receive(int t) throws IOException { return inbox.receive(t); }
            public InetSocketAddress local() { return new InetSocketAddress("127.0.0.1", 5060); }
            public String protocol() { return "TCP"; }
            public void close() {}
        };
        int[] topLevelCalls = {0};
        inbox.handler = (m, c) -> { topLevelCalls[0]++; return true; };

        try (SipTransport dialog = inbox.open(ch, "active-call-1")) {
            SipMessage reinvite = new SipMessage("INVITE sip:me@127.0.0.1:5060 SIP/2.0", Arrays.asList(
                    new SipMessage.Header("Via", "SIP/2.0/TCP peer;branch=z9hG4bKre"),
                    new SipMessage.Header("From", "<sip:peer@ims.example>;tag=p"),
                    new SipMessage.Header("To", "<sip:me@ims.example>;tag=m"),
                    new SipMessage.Header("Call-ID", "active-call-1"),
                    new SipMessage.Header("CSeq", "2 INVITE")), new byte[0]);
            SipMessage update = new SipMessage("UPDATE sip:me@127.0.0.1:5060 SIP/2.0", Arrays.asList(
                    new SipMessage.Header("Via", "SIP/2.0/TCP peer;branch=z9hG4bKupd"),
                    new SipMessage.Header("From", "<sip:peer@ims.example>;tag=p"),
                    new SipMessage.Header("To", "<sip:me@ims.example>;tag=m"),
                    new SipMessage.Header("Call-ID", "active-call-1"),
                    new SipMessage.Header("CSeq", "3 UPDATE")), new byte[0]);
            // route() must NOT steal in-dialog requests for open dialogs
            assertFalse(inbox.route(reinvite, ch));
            inbox.dispatch(reinvite, ch);
            inbox.dispatch(update, ch);
            assertEquals(0, topLevelCalls[0]);
            assertEquals("2 INVITE", dialog.receive(50).first("CSeq"));
            assertEquals("3 UPDATE", dialog.receive(50).first("CSeq"));
            assertTrue(inbox.sendResponse(ImsSecurity.dialogReply(reinvite, 200)));
            assertEquals(200, sent.get(0).status());
        }
    }

    // 10. UserspaceEsp reassembles fragmented IPv4 & IPv6 ESP packets (e.g., 4KB UDP NOTIFY Event: reg)
    @Test public void userspaceEspReassemblesOutOfOrderIpv4AndIpv6EspFragments() throws Exception {
        byte[] ik = new byte[16]; Arrays.fill(ik, (byte) 0x42);
        byte[] ue4 = InetAddress.getByName("10.20.1.9").getAddress();
        byte[] peer4 = InetAddress.getByName("10.21.0.1").getAddress();
        try (UserspaceEsp ue = new UserspaceEsp(ue4, peer4, 5101, 6101, 7807, 7777, 4098, 4099, 10000, 10001, true, ik);
             UserspaceEsp srv = new UserspaceEsp(peer4, ue4, 7807, 7777, 5101, 6101, 10000, 10001, 4098, 4099, true, ik)) {
            int payloadBytes = 3600;
            byte[] plain = new byte[20 + 8 + payloadBytes];
            plain[0] = 0x45;
            plain[2] = (byte) (plain.length >> 8); plain[3] = (byte) plain.length;
            plain[8] = 64; plain[9] = 17;
            System.arraycopy(peer4, 0, plain, 12, 4); System.arraycopy(ue4, 0, plain, 16, 4);
            plain[20] = (byte) (7777 >> 8); plain[21] = (byte) 7777;
            plain[22] = (byte) (5101 >> 8); plain[23] = (byte) 5101;
            int udpLen = 8 + payloadBytes;
            plain[24] = (byte) (udpLen >> 8); plain[25] = (byte) udpLen;
            for (int i = 0; i < payloadBytes; i++) plain[28 + i] = (byte) (i * 31 + 7);

            byte[] espWire = srv.encode(plain);
            // Fragment the IPv4 ESP packet into 1232-byte payload chunks (must be multiple of 8 bytes per RFC 791)
            List<byte[]> frags = new ArrayList<>();
            int espBodyLen = espWire.length - 20;
            int fragId = 0x1234;
            for (int off = 0; off < espBodyLen; off += 1232) {
                int len = Math.min(1232, espBodyLen - off);
                boolean more = off + len < espBodyLen;
                byte[] f = new byte[20 + len];
                System.arraycopy(espWire, 0, f, 0, 20);
                f[2] = (byte) (f.length >> 8); f[3] = (byte) f.length;
                f[4] = (byte) (fragId >> 8); f[5] = (byte) fragId;
                int fragField = (more ? 0x2000 : 0) | (off / 8);
                f[6] = (byte) (fragField >> 8); f[7] = (byte) fragField;
                System.arraycopy(espWire, 20 + off, f, 20, len);
                frags.add(f);
            }
            assertTrue(frags.size() >= 3);
            // Deliver out-of-order: last fragment first, then middle, then first!
            assertNull(ue.decode(frags.get(frags.size() - 1)));
            for (int i = 1; i < frags.size() - 1; i++) assertNull(ue.decode(frags.get(i)));
            byte[] decoded = ue.decode(frags.get(0));
            assertNotNull(decoded);
            assertEquals(17, decoded[9]);
            assertArrayEquals(Arrays.copyOfRange(plain, 20, plain.length), Arrays.copyOfRange(decoded, 20, decoded.length));
        }

        // IPv6 2-fragment ESP reassembly (RFC 8200 Fragment Header next=44)
        byte[] ue6 = InetAddress.getByName("2001:db8:1::9").getAddress();
        byte[] peer6 = InetAddress.getByName("2001:db8:2::1").getAddress();
        try (UserspaceEsp ue = new UserspaceEsp(ue6, peer6, 5101, 6101, 7807, 7777, 4098, 4099, 10000, 10001, true, ik);
             UserspaceEsp srv = new UserspaceEsp(peer6, ue6, 7807, 7777, 5101, 6101, 10000, 10001, 4098, 4099, true, ik)) {
            int payloadBytes = 1600;
            byte[] plain6 = new byte[40 + 8 + payloadBytes];
            plain6[0] = 0x60;
            int plen = 8 + payloadBytes;
            plain6[4] = (byte) (plen >> 8); plain6[5] = (byte) plen;
            plain6[6] = 17; plain6[7] = 64;
            System.arraycopy(peer6, 0, plain6, 8, 16); System.arraycopy(ue6, 0, plain6, 24, 16);
            plain6[40] = (byte) (7777 >> 8); plain6[41] = (byte) 7777;
            plain6[42] = (byte) (5101 >> 8); plain6[43] = (byte) 5101;
            plain6[44] = (byte) (plen >> 8); plain6[45] = (byte) plen;
            for (int i = 0; i < payloadBytes; i++) plain6[48 + i] = (byte) (i ^ 0x5A);

            byte[] esp6 = srv.encode(plain6);
            int espLen = esp6.length - 40;
            int split = 1000; // multiple of 8
            byte[] f1 = new byte[40 + 8 + split];
            System.arraycopy(esp6, 0, f1, 0, 40);
            f1[4] = (byte) ((8 + split) >> 8); f1[5] = (byte) (8 + split);
            f1[6] = 44; // Fragment Header
            f1[40] = 50; // Next header = ESP
            f1[42] = 0; f1[43] = 1; // offset=0, M=1
            f1[47] = 99; // frag ID
            System.arraycopy(esp6, 40, f1, 48, split);

            int rem = espLen - split;
            byte[] f2 = new byte[40 + 8 + rem];
            System.arraycopy(esp6, 0, f2, 0, 40);
            f2[4] = (byte) ((8 + rem) >> 8); f2[5] = (byte) (8 + rem);
            f2[6] = 44;
            f2[40] = 50;
            f2[42] = (byte) (split >> 8); f2[43] = (byte) (split & 0xf8); // M=0
            f2[47] = 99;
            System.arraycopy(esp6, 40 + split, f2, 48, rem);

            assertNull(ue.decode(f2));
            byte[] decoded6 = ue.decode(f1);
            assertArrayEquals(plain6, decoded6);
        }
    }

    // 11. 3GPP TS 24.302 Section 7.2.2 ePDG multi-IP failover avoids rejecting IPs before falling back
    @Test public void epdgMultiIpSelectionRotatesPastFailedNodes() throws Exception {
        InetAddress[] addrs = new InetAddress[]{
                InetAddress.getByName("203.0.113.11"),
                InetAddress.getByName("203.0.113.12"),
                InetAddress.getByName("203.0.113.13")
        };
        assertEquals("203.0.113.11", org.voany.android.net.IpEndpoints.outer(addrs, false, false, Collections.emptySet()).getHostAddress());
        assertEquals("203.0.113.12", org.voany.android.net.IpEndpoints.outer(addrs, false, false, Collections.singleton("203.0.113.11")).getHostAddress());
        assertEquals("203.0.113.13", org.voany.android.net.IpEndpoints.outer(addrs, false, false, new HashSet<>(Arrays.asList("203.0.113.11", "203.0.113.12"))).getHostAddress());
        // If every IP failed, gracefully fall back to the first IP instead of throwing
        assertEquals("203.0.113.11", org.voany.android.net.IpEndpoints.outer(addrs, false, false,
                new HashSet<>(Arrays.asList("203.0.113.11", "203.0.113.12", "203.0.113.13"))).getHostAddress());
    }

    // 12. Reliable 183 with AMR-WB SDP (curr:qos local none) -> 180 -> empty 200 OK must start RTP without re-parsing empty SDP
    @Test public void outgoingCallPrecondition183FollowedByEmpty200OkConnectsCleanly() throws Exception {
        BlockingQueue<SipMessage> rx = new LinkedBlockingQueue<>();
        List<SipMessage> sent = Collections.synchronizedList(new ArrayList<>());
        List<String> states = Collections.synchronizedList(new ArrayList<>());
        OutgoingCall[] ref = new OutgoingCall[1];
        int[] answerCalls = {0};
        int[] startCalls = {0};

        String sdp183 = "v=0\r\no=- 1 1 IN IP4 198.51.100.6\r\ns=-\r\nc=IN IP4 198.51.100.6\r\nt=0 0\r\n"
                + "m=audio 35840 RTP/AVP 97 101\r\na=rtpmap:97 AMR-WB/16000\r\na=rtpmap:101 telephone-event/16000\r\n"
                + "a=sendrecv\r\na=curr:qos local none\r\na=curr:qos remote sendrecv\r\n"
                + "a=des:qos mandatory local sendrecv\r\na=des:qos mandatory remote sendrecv\r\n";

        OutgoingCall.Media media = new OutgoingCall.Media() {
            public String offer() {
                return "v=0\r\no=- 1 1 IN IP4 198.51.100.10\r\ns=VoAny\r\nc=IN IP4 198.51.100.10\r\nt=0 0\r\n"
                        + "m=audio 34582 RTP/AVP 97 101\r\na=rtpmap:97 AMR-WB/16000\r\na=sendrecv\r\n"
                        + QosPreconditions.offerAttributes(true);
            }
            public void answer(byte[] sdp) throws IOException {
                answerCalls[0]++;
                if (sdp.length == 0) throw new IOException("No supported audio codec in SDP answer");
            }
            public void start() { startCalls[0]++; }
            public void close() {}
        };

        SipTransport transport = new SipTransport() {
            boolean sent183, sent200;
            public void send(SipMessage m) {
                sent.add(m);
                if (m.startLine.startsWith("INVITE ") && !sent183) {
                    sent183 = true;
                    rx.offer(reply(m, "SIP/2.0 183 Session Progress", Arrays.asList(
                            new SipMessage.Header("Require", "100rel, precondition"),
                            new SipMessage.Header("RSeq", "1"),
                            new SipMessage.Header("Contact", "<sip:peer@remote.example>")),
                            sdp183.getBytes(StandardCharsets.US_ASCII)));
                } else if (m.startLine.startsWith("PRACK ")) {
                    rx.offer(reply(m, "SIP/2.0 200 OK", Collections.emptyList(), new byte[0]));
                    if (!sent200) {
                        sent200 = true;
                        SipMessage inv = sent.get(0);
                        rx.offer(reply(inv, "SIP/2.0 180 Ringing", Collections.singletonList(
                                new SipMessage.Header("Contact", "<sip:peer@remote.example>")), new byte[0]));
                        rx.offer(reply(inv, "SIP/2.0 200 OK", Collections.singletonList(
                                new SipMessage.Header("Contact", "<sip:peer@remote.example>")), new byte[0]));
                    }
                } else if (m.startLine.startsWith("ACK ")) {
                    ref[0].hangup();
                } else if (m.startLine.startsWith("BYE ")) {
                    rx.offer(reply(m, "SIP/2.0 200 OK", Collections.emptyList(), new byte[0]));
                }
            }
            private SipMessage reply(SipMessage req, String status, List<SipMessage.Header> extra, byte[] body) {
                List<SipMessage.Header> h = new ArrayList<>();
                for (String k : new String[]{"Via", "From", "To", "Call-ID", "CSeq"}) {
                    String v = req.first(k);
                    if ("To".equals(k) && SipMessage.parameter(v, "tag") == null) v += ";tag=peer";
                    h.add(new SipMessage.Header(k, v));
                }
                h.addAll(extra);
                if (body.length > 0) h.add(new SipMessage.Header("Content-Type", "application/sdp"));
                return new SipMessage(status, h, body);
            }
            public SipMessage receive(int timeout) throws IOException {
                try {
                    SipMessage m = rx.poll(timeout, TimeUnit.MILLISECONDS);
                    if (m == null) throw new SocketTimeoutException();
                    return m;
                } catch (InterruptedException e) { throw new IOException(e); }
            }
            public InetSocketAddress local() { return new InetSocketAddress("127.0.0.1", 5060); }
            public String protocol() { return "TCP"; }
            public void close() {}
        };

        ref[0] = new OutgoingCall(transport, "ims.example", "sip:me@ims.example", "+15550100",
                Collections.emptyList(), media, states::add);
        ref[0].run();

        assertEquals("answer() should be called once on 183 SDP, never on empty 200 OK", 1, answerCalls[0]);
        assertEquals("start() should be called once on 200 OK", 1, startCalls[0]);
        assertTrue("Call must reach Connected", states.contains("Connected / RTP audio"));
        assertTrue("Call must end cleanly by user hangup, not local failure", states.contains("TX BYE / user hangup"));
    }

    // 13. 3GPP TS 31.102 EF_PSISMSC TLV & FCP record length parsing
    @Test public void simPsiSmscTlvAndFcpParsing() {
        byte[] uriBytes = "sip:smsc@ims.mnc001.mcc001.3gppnetwork.org".getBytes(StandardCharsets.UTF_8);
        byte[] record = new byte[2 + uriBytes.length + 6 + 2];
        record[0] = (byte) 0x80;
        record[1] = (byte) uriBytes.length;
        System.arraycopy(uriBytes, 0, record, 2, uriBytes.length);
        for (int i = 2 + uriBytes.length; i < record.length - 2; i++) record[i] = (byte) 0xFF;
        record[record.length - 2] = (byte) 0x90;
        record[record.length - 1] = 0x00;
        assertEquals("sip:smsc@ims.mnc001.mcc001.3gppnetwork.org", SimUserService.parsePsiSmscTlv(record));

        // Long-form TLV length (0x81 <len>) without trailing SW
        byte[] longRec = new byte[3 + uriBytes.length];
        longRec[0] = (byte) 0x80;
        longRec[1] = (byte) 0x81;
        longRec[2] = (byte) uriBytes.length;
        System.arraycopy(uriBytes, 0, longRec, 3, uriBytes.length);
        assertEquals("sip:smsc@ims.mnc001.mcc001.3gppnetwork.org", SimUserService.parsePsiSmscTlv(longRec));

        // Blank / FF-filled / invalid / non-URI records must return null
        assertNull(SimUserService.parsePsiSmscTlv(new byte[]{(byte) 0xFF, (byte) 0xFF, (byte) 0xFF, (byte) 0xFF}));
        assertNull(SimUserService.parsePsiSmscTlv(new byte[]{0x6A, (byte) 0x82}));
        assertNull(SimUserService.parsePsiSmscTlv(new byte[]{(byte) 0x80, 0x04, 'h', 't', 't', 'p'}));

        // UICC FCP TLV (0x62 ... 0x82 0x05 0x42 0x21 0x00 0x40 0x01 ... 90 00) -> record length 64
        byte[] fcp = new byte[]{0x62, 0x0B, (byte) 0x82, 0x05, 0x42, 0x21, 0x00, 0x40, 0x01, (byte) 0x83, 0x02, 0x6F, (byte) 0xE5, (byte) 0x90, 0x00};
        assertEquals(64, SimUserService.parseFcpRecordLength(fcp));
        assertEquals(-1, SimUserService.parseFcpRecordLength(new byte[]{0x6A, (byte) 0x82}));
    }

    @Test public void simServiceCallParcelParsing() {
        // Multi-line AOSP Parcel::print format with header + UTF-16 string words
        String multiLine = "Result: Parcel(\n"
                + "  0x00000000: 00000000 00000003 00310033 00000030 '........3.1.0...'\n"
                + "  0x00000010: deadbeef cafebabe                   '........')\n";
        byte[] expectedMulti = ByteBuffer.allocate(24).order(ByteOrder.nativeOrder())
                .putInt(0x00000000).putInt(0x00000003).putInt(0x00310033)
                .putInt(0x00000030).putInt(0xdeadbeef).putInt(0xcafebabe).array();
        assertArrayEquals(expectedMulti, SimUserService.parseServiceCallParcelBytes(multiLine));

        // Single-line Parcel dump (<= 16 bytes)
        String singleLine = "Result: Parcel(00000000 ffffffff '........')";
        byte[] expectedSingle = ByteBuffer.allocate(8).order(ByteOrder.nativeOrder())
                .putInt(0x00000000).putInt(0xffffffff).array();
        assertArrayEquals(expectedSingle, SimUserService.parseServiceCallParcelBytes(singleLine));

        // Embedded single quote and closing paren inside ASCII preview must not stop parsing early
        String embedded = "Result: Parcel(\n"
                + "  0x00000000: 00000000 00000001 '....')..'\n"
                + "  0x00000008: 00000002          '....')\n";
        byte[] expectedEmbedded = ByteBuffer.allocate(12).order(ByteOrder.nativeOrder())
                .putInt(0x00000000).putInt(0x00000001).putInt(0x00000002).array();
        assertArrayEquals(expectedEmbedded, SimUserService.parseServiceCallParcelBytes(embedded));

        // Rejection cases
        assertNull(SimUserService.parseServiceCallParcelBytes(null));
        assertNull(SimUserService.parseServiceCallParcelBytes("Result: Parcel(NULL)"));
        assertNull(SimUserService.parseServiceCallParcelBytes("Result: Parcel(Error: 0xfffffffe \"denied\")"));
        assertNull(SimUserService.parseServiceCallParcelBytes("service: Service iphonesubinfo does not exist"));
    }

    @Test public void simSmscAddressNormalization() {
        assertEquals("+447802002606", SimUserService.parseSmscAddress("\"+447802002606\",145"));
        assertEquals("+447802002606", SimUserService.parseSmscAddress("\"447802002606\",145"));
        assertEquals("07802002606", SimUserService.parseSmscAddress("\"07802002606\",129"));
        assertEquals("+447802002606", SimUserService.parseSmscAddress("\"+447802002606\""));
        assertEquals("+447802002606", SimUserService.parseSmscAddress("+447802002606,145"));
        assertEquals("+447802002606", SimUserService.parseSmscAddress("447802002606,145"));
        assertEquals("+447802002606", SimUserService.parseSmscAddress("+CSCA: \"+447802002606\", 145"));
        assertEquals("+447802002606", SimUserService.parseSmscAddress("\"+44 7802 002606\",145"));
        assertEquals("+447802002606", SimUserService.parseSmscAddress(
                "\"002B003400340037003800300032003000300032003600300036\",145"));
        assertEquals("+447802002606", SimUserService.parseSmscAddress("+447802002606"));

        assertNull(SimUserService.parseSmscAddress(null));
        assertNull(SimUserService.parseSmscAddress(""));
        assertNull(SimUserService.parseSmscAddress("\"\",145"));
        assertNull(SimUserService.parseSmscAddress("refresh error"));
        assertNull(SimUserService.parseSmscAddress("+123456789012345678901"));
        assertNull(SimUserService.parseSmscAddress("\"unterminated"));
    }

    @Test public void simEfSmspRecordParsing() {
        // 28-byte record with +447802002606 (even digits) + trailing SW 90 00
        byte[] rec28 = new byte[30];
        java.util.Arrays.fill(rec28, (byte) 0xFF);
        rec28[0] = (byte) 0xFD; // bit 2 = 0 (SC Address present)
        rec28[13] = 0x07;       // 1 TON/NPI + 6 BCD bytes
        rec28[14] = (byte) 0x91;
        rec28[15] = 0x44;
        rec28[16] = (byte) 0x87;
        rec28[17] = 0x20;
        rec28[18] = 0x00;
        rec28[19] = 0x62;
        rec28[20] = 0x60;
        rec28[28] = (byte) 0x90;
        rec28[29] = 0x00;
        assertEquals("+447802002606", SimUserService.parseEfSmspRecord(rec28));

        // 40-byte record (12-byte Alpha ID + 28-byte parameter block) with odd-digit +8613800100500
        byte[] rec40 = new byte[40];
        java.util.Arrays.fill(rec40, (byte) 0xFF);
        rec40[12] = (byte) 0xFD;
        rec40[12 + 13] = 0x08; // 1 TON/NPI + 7 BCD bytes
        rec40[12 + 14] = (byte) 0x91;
        rec40[12 + 15] = 0x68;
        rec40[12 + 16] = 0x31;
        rec40[12 + 17] = 0x08;
        rec40[12 + 18] = 0x10;
        rec40[12 + 19] = 0x00;
        rec40[12 + 20] = 0x05;
        rec40[12 + 21] = (byte) 0xF0;
        assertEquals("+8613800100500", SimUserService.parseEfSmspRecord(rec40));

        // National TON 0x81 (no leading +)
        byte[] recNat = new byte[28];
        java.util.Arrays.fill(recNat, (byte) 0xFF);
        recNat[0] = (byte) 0xFD;
        recNat[13] = 0x04;
        recNat[14] = (byte) 0x81;
        recNat[15] = 0x70;
        recNat[16] = 0x08;
        recNat[17] = (byte) 0xF2;
        assertEquals("07802", SimUserService.parseEfSmspRecord(recNat));

        // 0x0B-length record with trailing 0xFF padding bytes
        byte[] recPadded = new byte[28];
        java.util.Arrays.fill(recPadded, (byte) 0xFF);
        recPadded[0] = (byte) 0xFD;
        recPadded[13] = 0x0B;
        recPadded[14] = (byte) 0x91;
        recPadded[15] = 0x44;
        recPadded[16] = (byte) 0x87;
        recPadded[17] = 0x20;
        recPadded[18] = 0x00;
        recPadded[19] = 0x62;
        recPadded[20] = 0x60;
        assertEquals("+447802002606", SimUserService.parseEfSmspRecord(recPadded));

        // Rejection cases: PI bit 2 set (0xFF or 0x02), blank FF record, SW 6A 82, malformed BCD
        byte[] recAbsent = java.util.Arrays.copyOf(rec28, 28);
        recAbsent[0] = 0x02;
        assertNull(SimUserService.parseEfSmspRecord(recAbsent));
        byte[] recBlank = new byte[28];
        java.util.Arrays.fill(recBlank, (byte) 0xFF);
        assertNull(SimUserService.parseEfSmspRecord(recBlank));
        assertNull(SimUserService.parseEfSmspRecord(new byte[]{0x6A, (byte) 0x82}));
        byte[] recBadBcd = java.util.Arrays.copyOf(rec28, 28);
        recBadBcd[16] = (byte) 0xFA; // invalid nibble 0xA
        assertNull(SimUserService.parseEfSmspRecord(recBadBcd));
        byte[] recDigitAfterFiller = java.util.Arrays.copyOf(recPadded, 28);
        recDigitAfterFiller[22] = 0x01; // digit after 0xFF filler
        assertNull(SimUserService.parseEfSmspRecord(recDigitAfterFiller));
    }

    @Test public void smsUriNumericExtraction() {
        assertEquals("+447802002606", org.voany.android.sms.SmsSession.numericFromUri("tel:+447802002606"));
        assertEquals("+447802002606", org.voany.android.sms.SmsSession.numericFromUri(
                "tel:+44-7802-002606;phone-context=ims.mnc010.mcc234.3gppnetwork.org"));
        assertEquals("+447802002606", org.voany.android.sms.SmsSession.numericFromUri(
                "sip:+447802002606@ims.mnc010.mcc234.3gppnetwork.org;user=phone"));
        assertNull(org.voany.android.sms.SmsSession.numericFromUri(
                "sip:smsc@ims.mnc010.mcc234.3gppnetwork.org"));
    }
}
