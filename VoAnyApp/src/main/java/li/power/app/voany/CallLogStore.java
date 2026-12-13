package li.power.app.voany;

import android.content.*;
import android.database.Cursor;
import android.database.sqlite.*;
import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;

/** Local recent calls history for VoAny DialPad (supplements native system Call Log). */
final class CallLogStore extends SQLiteOpenHelper {
    static final int DIR_OUTGOING = 1;
    static final int DIR_INCOMING = 2;
    static final int DIR_MISSED = 3;
    static final int DIR_REJECTED = 4;

    static final class Entry {
        final long id, startedAt;
        final int subscription, direction, durationSec;
        final String number, name, reason;

        Entry(Cursor c) {
            id = c.getLong(0);
            subscription = c.getInt(1);
            number = c.getString(2);
            name = c.getString(3);
            direction = c.getInt(4);
            startedAt = c.getLong(5);
            durationSec = c.getInt(6);
            reason = c.getString(7);
        }
    }

    private static CallLogStore instance;
    private static final CopyOnWriteArrayList<Runnable> listeners = new CopyOnWriteArrayList<>();

    static synchronized CallLogStore get(Context context) {
        if (instance == null) instance = new CallLogStore(context.getApplicationContext());
        return instance;
    }

    static void addListener(Runnable r) { if (r != null) listeners.addIfAbsent(r); }
    static void removeListener(Runnable r) { listeners.remove(r); }

    private CallLogStore(Context context) {
        super(context, "voany-calls.db", null, 1);
    }

    @Override
    public void onCreate(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE calls ("
                + "id INTEGER PRIMARY KEY AUTOINCREMENT,"
                + "subscription INTEGER NOT NULL,"
                + "number TEXT NOT NULL,"
                + "name TEXT NOT NULL DEFAULT '',"
                + "direction INTEGER NOT NULL,"
                + "started_at INTEGER NOT NULL,"
                + "duration_sec INTEGER NOT NULL DEFAULT 0,"
                + "reason TEXT NOT NULL DEFAULT '')");
        db.execSQL("CREATE INDEX calls_time ON calls(started_at DESC)");
    }

    @Override
    public void onUpgrade(SQLiteDatabase db, int oldVersion, int newVersion) {}

    synchronized void record(int subscription, String number, String name, int direction,
                             long startedAt, int durationSec, String reason) {
        if (number == null || number.trim().isEmpty()) return;
        ContentValues v = new ContentValues();
        v.put("subscription", subscription);
        v.put("number", number.trim());
        v.put("name", name == null ? "" : name);
        v.put("direction", direction);
        v.put("started_at", startedAt);
        v.put("duration_sec", Math.max(0, durationSec));
        v.put("reason", reason == null ? "" : reason);
        getWritableDatabase().insert("calls", null, v);
        // Keep table bounded to last 100 calls
        getWritableDatabase().execSQL("DELETE FROM calls WHERE id NOT IN (SELECT id FROM calls ORDER BY started_at DESC LIMIT 100)");
        for (Runnable r : listeners) {
            try { r.run(); } catch (Exception ignored) {}
        }
    }

    synchronized List<Entry> recent(int limit) {
        List<Entry> out = new ArrayList<>();
        try (Cursor c = getReadableDatabase().rawQuery(
                "SELECT id,subscription,number,name,direction,started_at,duration_sec,reason FROM calls ORDER BY started_at DESC LIMIT ?",
                new String[]{String.valueOf(Math.max(1, limit))})) {
            while (c.moveToNext()) out.add(new Entry(c));
        }
        return out;
    }

    synchronized void clear() {
        getWritableDatabase().delete("calls", null, null);
        for (Runnable r : listeners) {
            try { r.run(); } catch (Exception ignored) {}
        }
    }
}
