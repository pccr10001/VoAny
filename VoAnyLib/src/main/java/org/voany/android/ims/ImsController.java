package org.voany.android.ims;

import android.os.Bundle;
import android.util.Log;
import org.voany.android.SimBridge;
import org.voany.android.sip.SipTransport;
import org.voany.lib.MobilityLog;
import java.net.*;
import java.util.Arrays;
import java.util.concurrent.*;
import java.util.function.Consumer;

/** Owned by the VPN lifetime, independent of Activity recreation. */
public final class ImsController {
    private static final ScheduledExecutorService worker = Executors.newSingleThreadScheduledExecutor();
    private static final ExecutorService simWorker = Executors.newCachedThreadPool();
    private static ImsRegistration session;
    private static org.voany.android.sms.SmsSession sms;
    private static long generation;
    private static ScheduledFuture<?> renewal, subscriptionRenewal;
    private static volatile boolean transportLost;

    public static volatile String state = "Not registered";
    public static volatile String callState = "Idle";
    public static volatile String incomingCaller = "";
    private static OutgoingCall call;
    private static IncomingCall incoming;
    public static volatile boolean telecomManaged;
    public static volatile boolean telecomMuted;

    public interface CallObserver { void changed(String state, String caller); }
    public static final CopyOnWriteArrayList<CallObserver> callObservers = new CopyOnWriteArrayList<>();
    public static final CopyOnWriteArrayList<Consumer<String>> stateObservers = new CopyOnWriteArrayList<>();

    private static void publishCall() {
        String s = callState, c = incomingCaller;
        for (CallObserver observer : callObservers) {
            try { observer.changed(s, c); } catch (Exception e) { Log.i("VoAnyIms", "Call observer failed"); }
        }
    }

    private static void event(String text) {
        state = text;
        MobilityLog.add("IMS", text);
        for (Consumer<String> observer : stateObservers) {
            try { observer.accept(text); } catch (Exception ignored) {}
        }
    }

    public static synchronized boolean hasActiveCall() {
        return call != null || incoming != null;
    }

    public static synchronized boolean isRegistered() {
        return session != null && session.isRegistered() && !transportLost && state.startsWith("REGISTERED");
    }

    public static synchronized void sendSms(String number, String text, boolean deliveryReport,
                                            java.util.function.LongConsumer success, Consumer<String> failure) {
        if (sms == null || !isRegistered()) throw new IllegalStateException("Register IMS before sending SMS");
        sms.send(number, text, deliveryReport, success, failure);
    }

    public static synchronized void dial(android.content.Context context, String number) {
        if (call != null || incoming != null) throw new IllegalStateException("Call already in progress");
        if (!isRegistered()) throw new IllegalStateException("Register IMS before dialing");
        telecomMuted = false;
        final long token = generation;
        try {
            call = session.newCall(context, number, text -> {
                synchronized (ImsController.class) {
                    if (token == generation) {
                        callState = text;
                        MobilityLog.add("CALL", text);
                        publishCall();
                    }
                }
            });
            final OutgoingCall outgoing = call;
            callState = "Preparing call";
            publishCall();
            SipInbox.thread("ims-outgoing-call", () -> {
                try { outgoing.run(); }
                catch (Exception e) {
                    synchronized (ImsController.class) {
                        if (token == generation) {
                            callState = "Failed: " + e.getMessage();
                            MobilityLog.add("CALL", callState);
                            publishCall();
                        }
                    }
                } finally {
                    synchronized (ImsController.class) {
                        if (call == outgoing) call = null;
                    }
                }
            });
        } catch (Exception e) {
            call = null;
            callState = "Failed: " + e.getMessage();
            publishCall();
            throw e instanceof RuntimeException ? (RuntimeException) e : new IllegalStateException(e.getMessage(), e);
        }
    }

    public static synchronized void hangup() {
        if (call != null) call.hangup();
        if (incoming != null) incoming.hangup();
    }

    public static synchronized void answer() {
        if (incoming != null) incoming.answer();
    }

    public static synchronized void reject() {
        if (incoming != null) incoming.hangup();
    }

    public static synchronized void setHold(boolean hold) {
        if (call != null) call.setHold(hold);
        if (incoming != null) incoming.setHold(hold);
    }

    public static synchronized void sendDtmf(char digit) {
        if (call != null) call.sendDtmf(digit);
        if (incoming != null) incoming.sendDtmf(digit);
    }

    public static synchronized boolean canAnswer() {
        return incoming != null && callState.equals("Incoming call / Ringing");
    }

    private static synchronized boolean receiveIncoming(android.content.Context context, ImsRegistration current,
                                                        long token, org.voany.android.sip.SipMessage message,
                                                        SipTransport channel) throws java.io.IOException {
        if (token != generation) return false;
        if (message.startLine.startsWith("NOTIFY ")) {
            String eventHeader = message.first("Event");
            String eventPkg = eventHeader == null ? "" : eventHeader.split(";", 2)[0].trim();
            if ("reg".equalsIgnoreCase(eventPkg)) {
                channel.send(ImsSecurity.dialogReply(message, 200));
                handleRegNotify(current, token, message);
                return true;
            }
            channel.send(ImsSecurity.dialogReply(message, 489));
            return true;
        }
        if (sms != null && sms.receive(message, channel)) return true;
        if (incoming != null && incoming.matches(message)) { incoming.receive(message, channel); return true; }
        if (message.startLine.startsWith("BYE ") && call == null) {
            channel.send(IncomingCall.response(message, 481, null, null, new byte[0]));
            return true;
        }
        if (!message.startLine.startsWith("INVITE ")) return false;
        if (call != null || incoming != null || !current.isRegistered()) {
            channel.send(IncomingCall.response(message, current.isRegistered() ? 486 : 480, null, null, new byte[0]));
            return true;
        }
        if (org.voany.android.sip.SipMessage.parameter(message.first("To"), "tag") != null) {
            channel.send(IncomingCall.response(message, 481, null, null, new byte[0]));
            return true;
        }
        try {
            final IncomingCall created = current.incoming(context, message, channel, text -> {
                synchronized (ImsController.class) {
                    if (token == generation) {
                        callState = text;
                        MobilityLog.add("CALL", text);
                        publishCall();
                    }
                }
            });
            incoming = created;
            callState = "Incoming call";
            incomingCaller = message.first("From").replaceAll("[\\r\\n]", "");
            if (incomingCaller.length() > 160) incomingCaller = incomingCaller.substring(0, 160);
            SipInbox.thread("ims-incoming-call", () -> {
                try { created.run(); }
                catch (Exception e) {
                    synchronized (ImsController.class) {
                        if (token == generation) {
                            callState = "Incoming call failed: " + e.getMessage();
                            MobilityLog.add("CALL", callState);
                            publishCall();
                        }
                    }
                } finally {
                    synchronized (ImsController.class) {
                        if (incoming == created) { incoming = null; incomingCaller = ""; }
                    }
                }
            });
        } catch (java.io.IOException e) {
            channel.send(IncomingCall.response(message, 400, null, null, new byte[0]));
        }
        return true;
    }

    public static synchronized void start(android.content.Context context, int subscription, String proxy, int port,
                                          boolean tcp, String domainOverride, String impiOverride, String impuOverride) {
        stop();
        final long token = generation;
        final String inner = SimBridge.innerAddress;
        transportLost = false;
        event("Connecting IMS");
        worker.execute(() -> {
            try {
                if (subscription < 0) throw new IllegalStateException("Reconnect ePDG with an explicitly selected SIM");
                Bundle sim = SimBridge.get().getSim(subscription);
                if (!domainOverride.isEmpty()) {
                    String oldDomain = sim.getString("imsDomain");
                    sim.putString("imsDomain", domainOverride);
                    if ("IMSI".equals(sim.getString("imsIdentitySource")) && oldDomain != null) {
                        sim.putString("impi", sim.getString("impi").replace("@" + oldDomain, "@" + domainOverride));
                        sim.putString("impu", sim.getString("impu").replace("@" + oldDomain, "@" + domainOverride));
                    }
                }
                if (!impiOverride.isEmpty()) sim.putString("impi", impiOverride);
                if (!impuOverride.isEmpty()) sim.putString("impu", impuOverride);
                org.voany.android.net.IpEndpoints endpoints = org.voany.android.net.IpEndpoints.select(inner, proxy,
                        context.getSharedPreferences("voany", android.content.Context.MODE_PRIVATE).getBoolean("preferIpv6", false));
                InetAddress local = endpoints.local, remote = endpoints.remote;
                event("IMS address family: IPv" + (local.getAddress().length == 16 ? "6" : "4"));
                SipTransport transport = (org.voany.android.net.Lwip.selected ? TcpIpBackend.LWIP : TcpIpBackend.ANDROID_VPN_SERVICE)
                        .openIms(context, local, remote, port, tcp);
                Runnable lostHandler = () -> onSipTransportLost(token);
                if (transport instanceof LwipImsTransport) {
                    ((LwipImsTransport) transport).onTransportLost = lostHandler;
                } else if (transport instanceof ImsIpSecTransport) {
                    ((ImsIpSecTransport) transport).onTransportLost = lostHandler;
                }
                ImsRegistration created;
                try {
                    android.content.SharedPreferences preferences = context.getSharedPreferences("voany", android.content.Context.MODE_PRIVATE);
                    String instanceId = preferences.getString("sipInstance", null);
                    if (instanceId == null) {
                        instanceId = java.util.UUID.randomUUID().toString();
                        preferences.edit().putString("sipInstance", instanceId).apply();
                    }
                    String pani = Pani.build(
                            preferences.getBoolean("paniCountryEnable", true),
                            preferences.getString("paniCountry", ""),
                            sim.getString("mcc"));
                    created = new ImsRegistration(new ImsRegistration.Identity(sim.getString("impi"),
                            sim.getString("impu"), sim.getString("imsDomain")), transport,
                            (rand, autn) -> authenticate(subscription, rand, autn), text -> {
                                synchronized (ImsController.class) { if (token == generation) event(text); }
                            }, instanceId, pani);
                } catch (Exception e) { transport.close(); throw e; }
                org.voany.android.sms.SmsSession createdSms;
                try { createdSms = new org.voany.android.sms.SmsSession(context, created, subscription, sim.getString("smsc", ""), sim.getString("psiSmsc", "")); }
                catch (Exception e) { created.close(); throw e; }
                synchronized (ImsController.class) {
                    if (token != generation) { createdSms.close(); created.close(); return; }
                    session = created;
                    sms = createdSms;
                    if (created.inbox() != null) {
                        created.inbox().handler = (message, channel) -> receiveIncoming(context.getApplicationContext(), created, token, message, channel);
                    }
                    event("Identity: " + sim.getString("imsIdentitySource")
                            + (sim.getString("psiSmsc", "").isEmpty() ? "" : " / EF_PSISMSC"));
                }
                register(created, token);
            } catch (Exception e) { failed(token, e); }
        });
    }

    private static synchronized void onSipTransportLost(long token) {
        if (token != generation || transportLost) return;
        transportLost = true;
        MobilityLog.add("IMS", "Active SIP TCP transport closed unexpectedly");
        // Immediately drop REGISTERED status so UI never lies about reachability
        if (session != null && session.isRegistered()) {
            failed(token, new java.io.IOException("SIP TCP stream disconnected"));
        }
    }

    /**
     * Called after MOBIKE completes on a migrated path. If the migration involved a network
     * outage or broken SIP stream, immediately probe SIP reachability with a re-REGISTER.
     */
    public static synchronized void verifyAfterMobility(boolean hadOutage) {
        if (session == null) return;
        if (transportLost) {
            failed(generation, new java.io.IOException("SIP stream lost during migration"));
            return;
        }
        if (hadOutage && session.isRegistered() && !hasActiveCall()) {
            MobilityLog.add("IMS", "Probing SIP reachability after network outage");
            refresh();
        }
    }

    private static byte[] authenticate(int subscription, byte[] rand, byte[] autn) throws Exception {
        byte[] r = rand.clone(), a = autn.clone();
        Future<byte[]> result = simWorker.submit(() -> {
            try { return SimBridge.get().authenticateIms(subscription, r, a); }
            finally { Arrays.fill(r, (byte) 0); Arrays.fill(a, (byte) 0); }
        });
        try { return result.get(20, TimeUnit.SECONDS); }
        catch (Exception e) {
            simWorker.execute(() -> { try { byte[] late = result.get(); if (late != null) Arrays.fill(late, (byte) 0); } catch (Exception ignored) {} });
            throw new IllegalStateException("IMS SIM authentication failed or timed out");
        }
    }

    private static void handleRegNotify(ImsRegistration current, long token, org.voany.android.sip.SipMessage notify) {
        String ownContact = null;
        if (current.transport() instanceof org.voany.android.sip.SipSecurityTransport) {
            InetSocketAddress local = ((org.voany.android.sip.SipSecurityTransport) current.transport()).contactLocal();
            String host = local.getAddress().getHostAddress();
            if (host.contains(":")) host = "[" + host + "]";
            String user = current.identity().impi.substring(0, current.identity().impi.indexOf('@'));
            ownContact = "sip:" + user + "@" + host + ":" + local.getPort();
        }
        RegEventParser.Outcome outcome = RegEventParser.evaluate(notify, ownContact, current.instanceId());
        MobilityLog.add("IMS", outcome.summary);
        if (outcome.action == RegEventParser.Action.UNREGISTERED) {
            current.invalidateRegistration();
            failed(token, new java.io.IOException("Network deregistered IMS (" + outcome.summary + ")"));
            return;
        }
        if (outcome.action == RegEventParser.Action.RE_REGISTER) {
            if (renewal != null) { renewal.cancel(false); renewal = null; }
            worker.execute(() -> register(current, token));
        } else if (outcome.action == RegEventParser.Action.SHORTENED && outcome.shortenedExpires > 0) {
            long delay = ImsRegistration.renewalDelaySeconds(outcome.shortenedExpires);
            if (renewal != null) { renewal.cancel(false); renewal = null; }
            renewal = worker.schedule(() -> register(current, token), delay, TimeUnit.SECONDS);
            MobilityLog.add("IMS", "Rescheduled re-REGISTER in " + delay + "s per reg NOTIFY");
        }
        if (outcome.resubscribe && current.isRegistered()) {
            current.resetSubscriptionDialog();
            if (subscriptionRenewal != null) { subscriptionRenewal.cancel(false); subscriptionRenewal = null; }
            ImsRegistration.Result reg = current.result();
            if (reg != null) {
                long wait = Math.max(1L, outcome.retryAfterSeconds);
                subscriptionRenewal = worker.schedule(() -> subscribe(current, token, reg), wait, TimeUnit.SECONDS);
            }
        }
    }

    private static void register(ImsRegistration current, long token) {
        synchronized (ImsController.class) {
            if (token != generation) return;
            if (renewal != null) { renewal.cancel(false); renewal = null; }
        }
        try {
            ImsRegistration.Result result = current.register(7200);
            synchronized (ImsController.class) {
                if (token != generation) return;
                transportLost = false;
                long renewDelay = ImsRegistration.renewalDelaySeconds(result.expires);
                event("REGISTERED / SIP 200 / expires " + result.expires + "s");
                if (subscriptionRenewal == null) worker.execute(() -> subscribe(current, token, result));
                renewal = worker.schedule(() -> register(current, token), Math.max(1L, renewDelay), TimeUnit.SECONDS);
            }
        } catch (Exception e) { failed(token, e); }
    }

    private static void subscribe(ImsRegistration current, long token, ImsRegistration.Result result) {
        synchronized (ImsController.class) { if (token != generation) return; }
        try {
            int expires = current.subscribe(result);
            synchronized (ImsController.class) {
                if (token != generation) return;
                event("REGISTERED / reg subscription " + (expires > 0 ? "active" : "unavailable"));
                if (expires > 0) {
                    long renewDelay = ImsRegistration.renewalDelaySeconds(expires);
                    subscriptionRenewal = worker.schedule(() -> subscribe(current, token, result),
                            Math.max(1L, renewDelay), TimeUnit.SECONDS);
                }
            }
        } catch (Exception e) {
            synchronized (ImsController.class) {
                if (token == generation) {
                    event("REGISTERED / reg subscription failed: "
                            + (e instanceof java.io.IOException ? e.getMessage() : e.getClass().getSimpleName()));
                }
            }
        }
    }

    private static synchronized void failed(long token, Exception e) {
        if (token != generation) return;
        stopInternal(false);
        event("FAILED: " + (e instanceof java.io.IOException || e instanceof IllegalArgumentException || e instanceof IllegalStateException
                ? e.getMessage() : e.getClass().getSimpleName()));
    }

    public static synchronized void refresh() {
        final ImsRegistration current = session;
        if (current == null) return;
        if (renewal != null) renewal.cancel(false);
        final long token = generation;
        worker.execute(() -> register(current, token));
    }

    public static synchronized void unregister() {
        if (call != null || incoming != null) { callState = "Hang up before unregistering"; return; }
        final ImsRegistration current = session;
        if (current == null) { stop(); return; }
        if (renewal != null) renewal.cancel(false);
        final long token = generation;
        worker.execute(() -> {
            try { current.register(0); }
            catch (Exception e) { synchronized (ImsController.class) { if (token == generation) event("Unregister failed: " + e.getClass().getSimpleName()); } }
            finally { synchronized (ImsController.class) { if (token == generation) stop(); } }
        });
    }

    public static synchronized void stop() {
        stopInternal(true);
    }

    private static void stopInternal(boolean resetStateText) {
        telecomMuted = false;
        transportLost = false;
        boolean hadCall = call != null || incoming != null || !"Idle".equals(callState);
        if (call != null) { call.hangup(); call = null; }
        if (incoming != null) { incoming.close(); incoming = null; incomingCaller = ""; }
        callState = "Idle";
        if (hadCall) publishCall();
        generation++;
        if (renewal != null) { renewal.cancel(false); renewal = null; }
        if (subscriptionRenewal != null) { subscriptionRenewal.cancel(false); subscriptionRenewal = null; }
        if (sms != null) { sms.close(); sms = null; }
        if (session != null) { try { session.close(); } catch (Exception ignored) {} session = null; }
        if (resetStateText) {
            state = "Not registered";
            for (Consumer<String> observer : stateObservers) {
                try { observer.accept(state); } catch (Exception ignored) {}
            }
        }
    }

    private ImsController() {}
}
