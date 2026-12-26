package org.voany.android;

import android.app.AppOpsManager;
import android.app.AsyncNotedAppOp;
import android.app.SyncNotedAppOp;
import android.content.Context;
import android.content.AttributionSource;
import android.os.Bundle;
import android.os.Parcel;
import android.os.Process;
import android.system.Os;
import android.telephony.ServiceState;
import android.telephony.SubscriptionInfo;
import android.telephony.SubscriptionManager;
import android.telephony.TelephonyManager;
import android.util.Base64;
import android.util.Log;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/** Runs in Shizuku's shell process; callers cannot select arbitrary Binder operations. */
public class SimUserService extends ISimBridge.Stub {
    private static final String TAG = "VoAnySim";
    private final Context shell;

    private static void disableAppOpsMessageCollector() {
        try {
            java.lang.reflect.Field field = AppOpsManager.class.getDeclaredField("sMessageCollector");
            field.setAccessible(true);
            field.set(null, new AppOpsManager.OnOpNotedCallback() {
                @Override public void onNoted(SyncNotedAppOp op) {}
                @Override public void onSelfNoted(SyncNotedAppOp op) {}
                @Override public void onAsyncNoted(AsyncNotedAppOp asyncOp) {}
            });
            Log.i(TAG, "Disabled AppOpsManager.sMessageCollector");
        } catch (Throwable t) {
            Log.w(TAG, "Unable to disable AppOpsManager.sMessageCollector", t);
        }
    }

    public SimUserService(Context context) throws Exception {
        disableAppOpsMessageCollector();
        // app_process UserServices do not run the application's telephony initializer.
        Class<?> initializer = Class.forName("android.telephony.TelephonyFrameworkInitializer");
        if (initializer.getMethod("getTelephonyServiceManager").invoke(null) == null) {
            Class<?> manager = Class.forName("android.os.TelephonyServiceManager");
            initializer.getMethod("setTelephonyServiceManager", manager)
                    .invoke(null, manager.getConstructor().newInstance());
        }
        int uid = Process.myUid();
        String opPkg = uid == Process.ROOT_UID ? "root" : "com.android.shell";
        shell = context.createPackageContext("com.android.shell", 0);
        // createPackageContext inherits the caller's op package and attribution.
        // Telephony verifies both against the calling UID (root=0, shell=2000), so replace both together.
        java.lang.reflect.Field opPackage = shell.getClass().getDeclaredField("mOpPackageName");
        opPackage.setAccessible(true); opPackage.set(shell, opPkg);
        java.lang.reflect.Field attribution = shell.getClass().getDeclaredField("mAttributionSource");
        attribution.setAccessible(true);
        attribution.set(shell, new AttributionSource.Builder(uid)
                .setPackageName(opPkg).build());
        Log.i(TAG, "SimUserService initialized: uid=" + uid + " opPkg=" + opPkg);
    }

    private SubscriptionInfo requireSubscription(int id) {
        for (SubscriptionInfo info : subscriptions()) {
            if (info.getSubscriptionId() == id) return info;
        }
        throw new IllegalArgumentException("Selected subscription is no longer active");
    }

    private TelephonyManager phoneFor(int id) {
        return shell.getSystemService(TelephonyManager.class).createForSubscriptionId(id);
    }

    private TelephonyManager phone(int id) {
        requireSubscription(id);
        return phoneFor(id);
    }

    private int simStateForSlot(int slot) {
        if (slot < 0) return TelephonyManager.SIM_STATE_UNKNOWN;
        return shell.getSystemService(TelephonyManager.class).getSimState(slot);
    }

    private List<SubscriptionInfo> subscriptions() {
        List<SubscriptionInfo> list = shell.getSystemService(SubscriptionManager.class)
                .getActiveSubscriptionInfoList();
        return list == null ? new ArrayList<>() : list;
    }

    @Override public List<Bundle> getSubscriptions() {
        List<Bundle> result = new ArrayList<>();
        for (SubscriptionInfo info : subscriptions()) {
            Bundle b = new Bundle();
            b.putInt("id", info.getSubscriptionId());
            b.putInt("slot", info.getSimSlotIndex());
            b.putString("carrier", String.valueOf(info.getCarrierName()));
            b.putString("mcc", info.getMccString());
            b.putString("mnc", info.getMncString());
            result.add(b);
        }
        return result;
    }

    private final java.util.concurrent.ExecutorService stateExecutor=java.util.concurrent.Executors.newSingleThreadExecutor();
    private TelephonyManager watchedPhone;
    private volatile StateCallback stateCallback;
    private static Bundle registration(ServiceState service) {
        Bundle result = new Bundle();
        boolean known = false, home = false, roaming = false;
        try {
            if (service != null) {
                List<?> infos = (List<?>) ServiceState.class
                        .getMethod("getNetworkRegistrationInfoList").invoke(service);
                if (infos != null) {
                    for (Object info : infos) {
                        int transport = (int) info.getClass().getMethod("getTransportType").invoke(info);
                        if (transport != 1) continue;
                        int state = (int) info.getClass().getMethod("getRegistrationState").invoke(info);
                        known = true;
                        home |= state == 1;
                        roaming |= state == 5;
                    }
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "registration: failed to inspect ServiceState", e);
            known = false;
        }
        result.putString("registration", !known ? "UNKNOWN" : roaming ? "ROAMING" : home ? "HOME" : "NOT_REGISTERED");
        result.putBoolean("isolated", known && !home && !roaming);
        return result;
    }
    @Override public Bundle getRegistration(int id) {
        try {
            SubscriptionInfo info = requireSubscription(id);
            TelephonyManager tm = phoneFor(id);
            Bundle b = registration(tm.getServiceState());
            b.putBoolean("ready", simStateForSlot(info.getSimSlotIndex()) == TelephonyManager.SIM_STATE_READY);
            return b;
        } catch (RuntimeException e) {
            Log.e(TAG, "getRegistration(" + id + ") failed", e);
            throw e;
        }
    }
    private final class StateCallback extends android.telephony.TelephonyCallback implements android.telephony.TelephonyCallback.ServiceStateListener {
        final int id;final ISimStateListener sink;
        StateCallback(int id,ISimStateListener sink){this.id=id;this.sink=sink;}
        @Override public void onServiceStateChanged(ServiceState service) {
            if (stateCallback != this) return;
            try {
                Bundle b = registration(service);
                SubscriptionInfo info = requireSubscription(id);
                boolean ready = simStateForSlot(info.getSimSlotIndex()) == TelephonyManager.SIM_STATE_READY;
                sink.onRegistrationChanged(id, b.getString("registration"), ready, b.getBoolean("isolated"));
            } catch (Exception e) {
                Log.w(TAG, "onServiceStateChanged(" + id + ") dispatch failed", e);
            }
        }
    }
    @Override public synchronized void watchRegistration(int id, ISimStateListener listener) {
        if (watchedPhone != null && stateCallback != null) {
            try {
                watchedPhone.unregisterTelephonyCallback(stateCallback);
            } catch (Exception e) {
                Log.w(TAG, "unregisterTelephonyCallback failed", e);
            }
        }
        stateCallback = null;
        watchedPhone = null;
        if (listener == null) return;
        requireSubscription(id);
        TelephonyManager nextPhone = phoneFor(id);
        StateCallback nextCallback = new StateCallback(id, listener);
        watchedPhone = nextPhone;
        stateCallback = nextCallback;
        try {
            nextPhone.registerTelephonyCallback(stateExecutor, nextCallback);
        } catch (RuntimeException e) {
            watchedPhone = null;
            stateCallback = null;
            Log.e(TAG, "watchRegistration(" + id + ") failed", e);
            throw e;
        }
        nextCallback.onServiceStateChanged(nextPhone.getServiceState());
    }

    private final java.util.Map<Integer, String> imsiCache = new java.util.concurrent.ConcurrentHashMap<>();
    private final java.util.Map<Integer, String> psiSmscCache = new java.util.concurrent.ConcurrentHashMap<>();

    @Override public Bundle getSim(int id) {
        try {
            SubscriptionInfo info = requireSubscription(id);
            TelephonyManager tm = phoneFor(id);
            Bundle b = new Bundle();
            int slot = info.getSimSlotIndex();
            int state = simStateForSlot(slot);
            b.putInt("slot", slot);
            b.putBoolean("ready", state == TelephonyManager.SIM_STATE_READY);
            b.putInt("simState", state);
            Bundle registration = registration(tm.getServiceState());
            b.putAll(registration);
            String operator = tm.getSimOperator();
            if (operator != null && operator.matches("[0-9]{5,6}")) {
                b.putString("mcc", operator.substring(0, 3));
                String realm = "epc.mnc" + String.format(java.util.Locale.ROOT, "%03d",
                        Integer.parseInt(operator.substring(3))) + ".mcc" + operator.substring(0, 3)
                        + ".3gppnetwork.org";
                b.putString("epdg", "epdg." + realm.replace(".3gppnetwork.org", ".pub.3gppnetwork.org"));
                String imsi = readSubscriberId(tm, id);
                if (imsi != null && imsi.matches("[0-9]{5,15}")) {
                    b.putString("nai", "0" + imsi + "@nai." + realm);
                    String domain = realm.replace("epc.", "ims.");
                    b.putString("imsDomain", domain);
                    b.putString("impi", imsi + "@" + domain);
                    b.putString("impu", "sip:" + imsi + "@" + domain);
                    b.putString("imsIdentitySource", "IMSI");
                }
            }
            try {
                String impi = (String) TelephonyManager.class.getMethod("getIsimImpi").invoke(tm);
                String domain = (String) TelephonyManager.class.getMethod("getIsimDomain").invoke(tm);
                String[] impus = (String[]) TelephonyManager.class.getMethod("getIsimImpu").invoke(tm);
                if (impi != null && !impi.isEmpty() && domain != null && !domain.isEmpty()
                        && impus != null && impus.length > 0 && impus[0] != null && !impus[0].isEmpty()) {
                    b.putString("impi", impi); b.putString("impu", impus[0]); b.putString("imsDomain", domain);
                    b.putString("imsIdentitySource", "ISIM");
                }
            } catch (ReflectiveOperationException e) {
                if (e.getCause() instanceof SecurityException) {
                    Log.w(TAG, "ISIM identity denied: " + e.getCause().getMessage());
                }
            }
            try {
                String smsc = shell.getSystemService(android.telephony.SmsManager.class).createForSubscriptionId(id).getSmscAddress();
                if (smsc != null) { smsc = smsc.trim(); if (smsc.matches("\\+?[0-9]{1,20}")) b.putString("smsc", smsc); }
            } catch (RuntimeException e) {
                if (e instanceof SecurityException) {
                    Log.w(TAG, "getSmscAddress denied: " + e.getMessage());
                }
            }
            String psiSmsc = psiSmscCache.computeIfAbsent(id, k -> {
                String found = readPsiSmsc(tm);
                return found == null ? "" : found;
            });
            if (!psiSmsc.isEmpty()) {
                b.putString("psiSmsc", psiSmsc);
            }
            return b;
        } catch (RuntimeException e) {
            Log.e(TAG, "getSim(" + id + ") failed", e);
            throw e;
        }
    }

    private String readSubscriberId(TelephonyManager tm, int id) {
        String cached = imsiCache.get(id);
        if (cached != null) return cached;
        try {
            String imsi = tm.getSubscriberId();
            if (imsi != null && imsi.matches("[0-9]{5,15}")) return imsi;
        } catch (SecurityException e) {
            Log.w(TAG, "getSubscriberId denied, trying shell fallback: " + e.getMessage());
        }
        if (Process.myUid() == Process.ROOT_UID) {
            String imsi = readSubscriberIdAsShell(id);
            if (imsi != null) {
                imsiCache.put(id, imsi);
                return imsi;
            }
        }
        return null;
    }

    private static String readSubscriberIdAsShell(int id) {
        String imsi = callPhoneSubInfoAsShell(
                "getSubscriberIdForSubscriber",
                new Class<?>[][]{
                        {int.class, String.class, String.class}
                },
                new Object[][]{
                        {id, "com.android.shell", null}
                });
        if (imsi != null && imsi.matches("[0-9]{5,15}")) {
            Log.i(TAG, "IMSI read via shell IPC len=" + imsi.length());
            return imsi;
        }
        return null;
    }

    private static String authenticateViaShell(int id, int appType, int authType, String challengeB64) {
        String resp = callPhoneSubInfoAsShell(
                "getIccSimChallengeResponse",
                new Class<?>[][]{
                        {int.class, int.class, int.class, String.class, String.class, String.class},
                        {int.class, int.class, int.class, String.class}
                },
                new Object[][]{
                        {id, appType, authType, challengeB64, "com.android.shell", null},
                        {id, appType, authType, challengeB64}
                });
        if (resp != null && !resp.isEmpty()) {
            Log.i(TAG, "AKA response read via shell IPC");
            return resp;
        }
        return null;
    }

    private static String callPhoneSubInfoAsShell(String methodName,
            Class<?>[][] paramCandidates, Object[][] argCandidates) {
        try {
            Class<?> stubClass = Class.forName("com.android.internal.telephony.IPhoneSubInfo$Stub");
            java.lang.reflect.Field txField = stubClass.getDeclaredField("TRANSACTION_" + methodName);
            txField.setAccessible(true);
            int txCode = txField.getInt(null);
            Class<?> ifaceClass = Class.forName("com.android.internal.telephony.IPhoneSubInfo");
            int matched = -1;
            for (int i = 0; i < paramCandidates.length; i++) {
                try {
                    ifaceClass.getMethod(methodName, paramCandidates[i]);
                    matched = i;
                    break;
                } catch (NoSuchMethodException ignored) {
                }
            }
            if (matched < 0) {
                Log.w(TAG, methodName + " via shell: no matching IPhoneSubInfo signature");
                return null;
            }
            List<String> cmd = new ArrayList<>();
            cmd.add("/system/bin/service");
            // "--" stops getopt(argc, argv, "h?") in service.cpp from parsing "-1" as an option.
            cmd.add("--");
            cmd.add("call");
            cmd.add("iphonesubinfo");
            cmd.add(String.valueOf(txCode));
            Class<?>[] params = paramCandidates[matched];
            Object[] args = argCandidates[matched];
            for (int i = 0; i < params.length; i++) {
                if (params[i] == int.class) {
                    cmd.add("i32");
                    cmd.add(String.valueOf(args[i]));
                } else if (params[i] == String.class) {
                    if (args[i] == null) {
                        cmd.add("i32");
                        cmd.add("-1");
                    } else {
                        cmd.add("s16");
                        cmd.add((String) args[i]);
                    }
                }
            }
            return runServiceCallAsShell(cmd, methodName);
        } catch (Exception e) {
            Throwable cause = e.getCause() != null ? e.getCause() : e;
            Log.w(TAG, methodName + " via shell setup failed: "
                    + cause.getClass().getSimpleName() + ": " + cause.getMessage());
            return null;
        }
    }

    @SuppressWarnings("deprecation")
    private static String runServiceCallAsShell(List<String> cmd, String label) {
        final byte[][] rawHolder = new byte[1][];
        final String[] errHolder = new String[1];
        final java.lang.Process[] procHolder = new java.lang.Process[1];
        Thread worker = new Thread(() -> {
            java.lang.Process proc = null;
            try {
                // Bionic setgid/setuid are per-thread raw syscalls; ART uses vfork() on this thread.
                Os.setgid(Process.SHELL_UID);
                Os.setuid(Process.SHELL_UID);
                proc = new ProcessBuilder(cmd).redirectErrorStream(true).start();
                procHolder[0] = proc;
                java.io.InputStream in = proc.getInputStream();
                java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
                byte[] buf = new byte[1024];
                boolean truncated = false;
                int n;
                while ((n = in.read(buf)) != -1) {
                    int remaining = 32768 - out.size();
                    if (n > remaining) {
                        out.write(buf, 0, remaining);
                        truncated = true;
                        break;
                    }
                    out.write(buf, 0, n);
                }
                int exit = proc.waitFor();
                String stdout = new String(out.toByteArray(), java.nio.charset.StandardCharsets.UTF_8);
                byte[] parsed = truncated ? null : parseServiceCallParcelBytes(stdout);
                if (parsed != null) {
                    rawHolder[0] = parsed;
                } else {
                    int nl = stdout.indexOf('\n');
                    String firstLine = (nl >= 0 ? stdout.substring(0, nl) : stdout).trim();
                    String safeDetail = "";
                    if (firstLine.startsWith("Result: Parcel(Error:")
                            || firstLine.startsWith("Result: Parcel(NULL)")
                            || firstLine.startsWith("service:")) {
                        safeDetail = " msg=" + firstLine;
                    }
                    errHolder[0] = "exit=" + exit + " len=" + out.size()
                            + (truncated ? " truncated" : "") + safeDetail;
                }
            } catch (Throwable t) {
                Throwable cause = t.getCause() != null ? t.getCause() : t;
                errHolder[0] = cause.getClass().getSimpleName() + ": " + cause.getMessage();
            } finally {
                if (proc != null) proc.destroyForcibly();
            }
        }, "voany-shell-ipc");
        worker.setDaemon(true);
        worker.start();
        try {
            worker.join(5000L);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            java.lang.Process p = procHolder[0];
            if (p != null) p.destroyForcibly();
            worker.interrupt();
            Log.w(TAG, label + " via shell interrupted");
            return null;
        }
        if (worker.isAlive()) {
            java.lang.Process p = procHolder[0];
            if (p != null) p.destroyForcibly();
            worker.interrupt();
            Log.w(TAG, label + " via shell timed out");
            return null;
        }
        byte[] raw = rawHolder[0];
        if (raw == null) {
            Log.w(TAG, label + " via shell failed: " + errHolder[0]);
            return null;
        }
        Parcel reply = Parcel.obtain();
        try {
            reply.unmarshall(raw, 0, raw.length);
            reply.setDataPosition(0);
            reply.readException();
            return reply.readString();
        } catch (Throwable t) {
            Log.w(TAG, label + " via shell remote error: "
                    + t.getClass().getSimpleName() + ": " + t.getMessage());
            return null;
        } finally {
            reply.recycle();
        }
    }

    /** Parse `service call` Parcel hex dump into raw bytes in native word order. */
    static byte[] parseServiceCallParcelBytes(String output) {
        if (output == null) return null;
        int start = output.indexOf("Parcel(");
        if (start < 0) return null;
        String body = output.substring(start + "Parcel(".length());
        String trimmedBody = body.trim();
        if (trimmedBody.startsWith("Error:") || trimmedBody.startsWith("NULL)")) return null;
        List<Integer> words = new ArrayList<>();
        for (String rawLine : body.split("\\r?\\n")) {
            String line = rawLine;
            int quote = line.indexOf('\'');
            boolean done;
            if (quote >= 0) {
                int lastQuote = line.lastIndexOf('\'');
                done = lastQuote > quote && line.indexOf(')', lastQuote + 1) >= 0;
                line = line.substring(0, quote);
            } else {
                int close = line.indexOf(')');
                done = close >= 0;
                if (done) line = line.substring(0, close);
            }
            int colon = line.indexOf(':');
            if (colon >= 0) line = line.substring(colon + 1);
            String trimmed = line.trim();
            if (!trimmed.isEmpty()) {
                for (String tok : trimmed.split("\\s+")) {
                    if (tok.matches("[0-9a-fA-F]{8}")) {
                        words.add((int) Long.parseLong(tok, 16));
                    }
                }
            }
            if (done) break;
        }
        if (words.isEmpty()) return null;
        java.nio.ByteBuffer buf = java.nio.ByteBuffer.allocate(words.size() * 4)
                .order(java.nio.ByteOrder.nativeOrder());
        for (int word : words) buf.putInt(word);
        return buf.array();
    }

    /** 3GPP TS 31.102 Section 4.2.91 / TS 31.103 Section 4.2.15 EF_PSISMSC (0x6FE5) reader. */
    private static String readPsiSmsc(TelephonyManager tm) {
        String[] paths = new String[]{"3F007F10", "3F007FFF"};
        try {
            Method io = TelephonyManager.class.getMethod("iccExchangeSimIO",
                    int.class, int.class, int.class, int.class, int.class, String.class);
            for (String path : paths) {
                try {
                    byte[] resp = (byte[]) io.invoke(tm, 0x6FE5, 0xB2, 1, 4, 0, path);
                    if (resp != null && resp.length == 2 && (resp[0] & 0xFF) == 0x6C) {
                        resp = (byte[]) io.invoke(tm, 0x6FE5, 0xB2, 1, 4, resp[1] & 0xFF, path);
                    }
                    String uri = parsePsiSmscTlv(resp);
                    if (uri == null) {
                        byte[] fcp = (byte[]) io.invoke(tm, 0x6FE5, 0xC0, 0, 0, 15, path);
                        int recLen = parseFcpRecordLength(fcp);
                        if (recLen > 0) {
                            resp = (byte[]) io.invoke(tm, 0x6FE5, 0xB2, 1, 4, recLen, path);
                            uri = parsePsiSmscTlv(resp);
                        }
                    }
                    if (uri != null) {
                        android.util.Log.i("VoAnySim", "EF_PSISMSC (" + path + ") scheme="
                                + uri.split(":", 2)[0] + " len=" + uri.length());
                        return uri;
                    }
                    String sw = (resp != null && resp.length >= 2)
                            ? String.format(java.util.Locale.ROOT, "%02X%02X",
                                    resp[resp.length - 2] & 0xFF, resp[resp.length - 1] & 0xFF)
                            : "none";
                    android.util.Log.i("VoAnySim", "EF_PSISMSC (" + path + ") empty/absent len="
                            + (resp == null ? -1 : resp.length) + " sw=" + sw);
                } catch (Exception e) {
                    Throwable cause = e.getCause() != null ? e.getCause() : e;
                    android.util.Log.i("VoAnySim", "EF_PSISMSC (" + path + ") err=" + cause.getClass().getSimpleName());
                }
            }
        } catch (Exception e) {
            android.util.Log.i("VoAnySim", "EF_PSISMSC unavailable: " + e.getClass().getSimpleName());
        }
        return null;
    }

    /** Extract linear-fixed record length from UICC FCP TLV (0x62 -> 0x82) or 2G SIM GET RESPONSE. */
    public static int parseFcpRecordLength(byte[] fcp) {
        if (fcp == null || fcp.length < 4) return -1;
        int end = fcp.length;
        if (end >= 2 && (fcp[end - 2] & 0xFF) == 0x90 && (fcp[end - 1] & 0xFF) == 0x00) end -= 2;
        if (end < 4) return -1;
        if ((fcp[0] & 0xFF) == 0x62) {
            int i = 2;
            if ((fcp[1] & 0xFF) == 0x81) i = 3;
            while (i + 2 <= end) {
                int tag = fcp[i++] & 0xFF;
                int len = fcp[i++] & 0xFF;
                if (i + len > end) break;
                if (tag == 0x82 && len >= 5) {
                    int recLen = ((fcp[i + 2] & 0xFF) << 8) | (fcp[i + 3] & 0xFF);
                    return recLen > 0 && recLen <= 255 ? recLen : -1;
                }
                i += len;
            }
            return -1;
        }
        if (end >= 15) {
            int recLen = fcp[14] & 0xFF;
            return recLen > 0 ? recLen : -1;
        }
        return -1;
    }

    /** Parse 3GPP TS 31.102 EF_PSISMSC TLV record (tag 0x80) with optional trailing SW1/SW2. */
    public static String parsePsiSmscTlv(byte[] record) {
        if (record == null || record.length < 4) return null;
        int end = record.length;
        // Strip trailing ISO 7816 status bytes (0x90 0x00) if present
        if (end >= 2 && (record[end - 2] & 0xFF) == 0x90 && (record[end - 1] & 0xFF) == 0x00) {
            end -= 2;
        }
        if (end < 3 || (record[0] & 0xFF) != 0x80) return null;
        int offset = 1;
        int len = record[offset++] & 0xFF;
        if (len == 0x81) {
            if (offset >= end) return null;
            len = record[offset++] & 0xFF;
        }
        if (len <= 0 || offset + len > end) return null;
        String uri = new String(record, offset, len, java.nio.charset.StandardCharsets.UTF_8).trim();
        return uri.matches("(?:sips?|tel):[^\\s<>\"\\\\]+") ? uri : null;
    }

    @Override public byte[] authenticate(int id, byte[] rand, byte[] autn) {
        return authenticateApplication(id, rand, autn, TelephonyManager.APPTYPE_USIM);
    }

    @Override public byte[] authenticateIms(int id, byte[] rand, byte[] autn) {
        boolean isim = "ISIM".equals(getSim(id).getString("imsIdentitySource"));
        return authenticateApplication(id, rand, autn, isim ? TelephonyManager.APPTYPE_ISIM : TelephonyManager.APPTYPE_USIM);
    }

    private byte[] authenticateApplication(int id, byte[] rand, byte[] autn, int appType) {
        if (rand == null || autn == null || rand.length != 16 || autn.length != 16)
            throw new IllegalArgumentException("RAND and AUTN must each contain 16 bytes");
        byte[] challenge = new byte[34];
        challenge[0] = 16; challenge[17] = 16;
        System.arraycopy(rand, 0, challenge, 1, 16);
        System.arraycopy(autn, 0, challenge, 18, 16);
        try {
            String challengeB64 = Base64.encodeToString(challenge, Base64.NO_WRAP);
            String response;
            try {
                response = phone(id).getIccAuthentication(appType,
                        TelephonyManager.AUTHTYPE_EAP_AKA, challengeB64);
            } catch (SecurityException e) {
                if (Process.myUid() == Process.ROOT_UID) {
                    Log.w(TAG, "getIccAuthentication denied as root, trying shell fallback: " + e.getMessage());
                    response = authenticateViaShell(id, appType,
                            TelephonyManager.AUTHTYPE_EAP_AKA, challengeB64);
                    if (response == null) throw e;
                } else {
                    throw e;
                }
            }
            if (response == null) throw new IllegalStateException("USIM returned no AKA response");
            byte[] decoded = Base64.decode(response, Base64.DEFAULT);
            try {
                if (AkaCodec.validate(decoded) == 0xdb) {
                    int length = 36 + (decoded[1] & 255);
                    if (decoded.length != length) {
                        byte[] canonical = Arrays.copyOf(decoded, length);
                        Arrays.fill(decoded, (byte) 0);
                        return canonical;
                    }
                }
                return decoded;
            }
            catch (RuntimeException e) {
                android.util.Log.w("VoAnySim", "AKA response structure: bytes=" + decoded.length
                        + ", tag=" + (decoded.length > 0 ? decoded[0] & 255 : -1)
                        + ", firstLength=" + (decoded.length > 1 ? decoded[1] & 255 : -1));
                Arrays.fill(decoded, (byte) 0); throw e;
            }
        } catch (RuntimeException e) {
            Log.e(TAG, "authenticate(" + id + ", appType=" + appType + ") failed", e);
            throw e;
        } finally {
            Arrays.fill(challenge, (byte) 0);
            Arrays.fill(rand, (byte) 0);
            Arrays.fill(autn, (byte) 0);
        }
    }

    @Override public void destroy() { System.exit(0); }
}
