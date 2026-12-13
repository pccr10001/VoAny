package org.voany.lib;

import java.text.SimpleDateFormat;
import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;

/** Bounded in-memory event log for MOBIKE, ePDG, IMS, SIM and call diagnostics. */
public final class MobilityLog {
    private static final int MAX_ENTRIES = 160;
    private static final ArrayDeque<String> entries = new ArrayDeque<>(MAX_ENTRIES);
    private static final CopyOnWriteArrayList<Runnable> listeners = new CopyOnWriteArrayList<>();

    public static void add(String tag, String message) {
        String ts = new SimpleDateFormat("HH:mm:ss.SSS", Locale.ROOT).format(new Date());
        String line = ts + " [" + tag + "] " + (message == null ? "" : message);
        synchronized (entries) {
            if (entries.size() >= MAX_ENTRIES) {
                entries.removeFirst();
            }
            entries.addLast(line);
        }
        try {
            android.util.Log.i("VoAny" + tag, message == null ? "" : message);
        } catch (Throwable ignored) {
            // Unit-test JVM without Android Log stub
        }
        for (Runnable listener : listeners) {
            try {
                listener.run();
            } catch (Exception ignored) {
            }
        }
    }

    public static List<String> snapshot() {
        synchronized (entries) {
            return new ArrayList<>(entries);
        }
    }

    public static String text() {
        StringBuilder sb = new StringBuilder();
        for (String line : snapshot()) {
            if (sb.length() > 0) sb.append('\n');
            sb.append(line);
        }
        return sb.toString();
    }

    public static void clear() {
        synchronized (entries) {
            entries.clear();
        }
        for (Runnable listener : listeners) {
            try {
                listener.run();
            } catch (Exception ignored) {
            }
        }
    }

    public static void addListener(Runnable listener) {
        if (listener != null) listeners.addIfAbsent(listener);
    }

    public static void removeListener(Runnable listener) {
        listeners.remove(listener);
    }

    private MobilityLog() {}
}
