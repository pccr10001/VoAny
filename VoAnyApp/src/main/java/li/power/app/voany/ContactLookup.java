package li.power.app.voany;

import android.Manifest;
import android.content.Context;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.net.Uri;
import android.provider.ContactsContract;
import java.util.*;

/** Lightweight cached contact display-name resolver for Telecom, Call UI, and Messages. */
final class ContactLookup {
    private static final int MAX_CACHE = 96;
    private static final Map<String, String> cache = new LinkedHashMap<String, String>(64, 0.75f, true) {
        @Override protected boolean removeEldestEntry(Map.Entry<String, String> eldest) {
            return size() > MAX_CACHE;
        }
    };

    static String resolve(Context context, String rawNumber) {
        if (context == null || rawNumber == null) return null;
        String cleaned = rawNumber.trim();
        if (cleaned.isEmpty()) return null;
        if (context.checkSelfPermission(Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED) {
            return null;
        }
        synchronized (cache) {
            if (cache.containsKey(cleaned)) {
                String cached = cache.get(cleaned);
                return cached.isEmpty() ? null : cached;
            }
        }
        String found = null;
        try {
            Uri uri = Uri.withAppendedPath(ContactsContract.PhoneLookup.CONTENT_FILTER_URI, Uri.encode(cleaned));
            try (Cursor c = context.getContentResolver().query(
                    uri, new String[]{ContactsContract.PhoneLookup.DISPLAY_NAME}, null, null, null)) {
                if (c != null && c.moveToFirst()) {
                    found = c.getString(0);
                }
            }
        } catch (Exception ignored) {
        }
        synchronized (cache) {
            cache.put(cleaned, found == null ? "" : found);
        }
        return found;
    }

    static void invalidate() {
        synchronized (cache) {
            cache.clear();
        }
    }

    private ContactLookup() {}
}
