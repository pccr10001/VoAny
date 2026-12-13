package li.power.app.voany;

import android.Manifest;
import android.content.Context;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.database.Cursor;
import android.graphics.Color;
import android.os.Handler;
import android.os.Looper;
import android.provider.ContactsContract;
import android.text.Editable;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.util.TypedValue;
import android.view.*;
import android.widget.*;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;
import com.google.android.material.button.MaterialButton;
import com.google.android.material.card.MaterialCardView;
import java.util.*;

/** Fast RecyclerView Contacts tab with instant search and 1-tap Call & SMS actions. */
final class ContactsTab {
    interface Host {
        void onRequestContactsPermission();
        void onFillDialPad(String number);
        void onCallContact(String number);
        void onMessageContact(String number);
    }

    private static final class Contact {
        final String name, number, normalized, searchKey;
        Contact(String name, String number) {
            this.name = name == null ? "" : name.trim();
            this.number = number == null ? "" : number.trim();
            this.normalized = this.number.replaceAll("[^0-9+]", "");
            this.searchKey = (this.name + " " + this.number + " " + this.normalized).toLowerCase(Locale.ROOT);
        }
    }

    private final Context ctx;
    private final Host host;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final LinearLayout root, permissionBox, searchWrap;
    private final EditText searchInput;
    private final RecyclerView recyclerView;
    private final TextView emptyText;
    private final ContactAdapter adapter;
    private final List<Contact> allContacts = new ArrayList<>();
    private int loadGeneration;

    ContactsTab(Context context, Host host) {
        this.ctx = context;
        this.host = host;

        root = new LinearLayout(ctx);
        root.setOrientation(LinearLayout.VERTICAL);

        // Search pill
        searchWrap = new LinearLayout(ctx);
        searchWrap.setOrientation(LinearLayout.HORIZONTAL);
        searchWrap.setGravity(Gravity.CENTER_VERTICAL);
        searchWrap.setBackground(UiKit.pill(
                UiKit.color(ctx, R.color.voany_surface),
                UiKit.color(ctx, R.color.voany_outline), dp(1), dp(24)));
        searchWrap.setPadding(dp(14), dp(4), dp(10), dp(4));
        LinearLayout.LayoutParams swLp = new LinearLayout.LayoutParams(-1, dp(48));
        swLp.setMargins(dp(16), dp(8), dp(16), dp(8));
        root.addView(searchWrap, swLp);

        ImageView searchIcon = new ImageView(ctx);
        searchIcon.setImageResource(R.drawable.ic_search);
        searchIcon.setImageTintList(ColorStateList.valueOf(UiKit.color(ctx, R.color.voany_muted)));
        LinearLayout.LayoutParams siLp = new LinearLayout.LayoutParams(dp(20), dp(20));
        siLp.rightMargin = dp(10);
        searchWrap.addView(searchIcon, siLp);

        searchInput = new EditText(ctx);
        searchInput.setHint("Search contacts or numbers");
        searchInput.setHintTextColor(UiKit.color(ctx, R.color.voany_muted));
        searchInput.setTextColor(UiKit.color(ctx, R.color.voany_ink));
        searchInput.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        searchInput.setSingleLine(true);
        searchInput.setBackground(null);
        searchInput.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) { applyFilter(s.toString()); }
            @Override public void afterTextChanged(Editable s) {}
        });
        searchWrap.addView(searchInput, new LinearLayout.LayoutParams(0, -1, 1f));

        // Permission card
        permissionBox = new LinearLayout(ctx);
        permissionBox.setOrientation(LinearLayout.VERTICAL);
        permissionBox.setGravity(Gravity.CENTER);
        permissionBox.setPadding(dp(32), dp(48), dp(32), dp(48));
        permissionBox.setVisibility(View.GONE);
        TextView permTitle = UiKit.text(ctx, "Contacts access", 18, R.color.voany_ink, true);
        permTitle.setGravity(Gravity.CENTER);
        permissionBox.addView(permTitle);
        TextView permSub = UiKit.text(ctx, "Allow Contacts to search people, show caller names on calls, and label IMS chats.", 13, R.color.voany_muted, false);
        permSub.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams psLp = new LinearLayout.LayoutParams(-1, -2);
        psLp.topMargin = dp(8);
        psLp.bottomMargin = dp(18);
        permissionBox.addView(permSub, psLp);
        MaterialButton grantBtn = new MaterialButton(ctx);
        grantBtn.setText("Allow Contacts");
        grantBtn.setCornerRadius(dp(14));
        grantBtn.setOnClickListener(v -> host.onRequestContactsPermission());
        permissionBox.addView(grantBtn, new LinearLayout.LayoutParams(-2, -2));
        root.addView(permissionBox, new LinearLayout.LayoutParams(-1, 0, 1f));

        emptyText = UiKit.text(ctx, "No matching contacts", 14, R.color.voany_muted, false);
        emptyText.setGravity(Gravity.CENTER);
        emptyText.setPadding(dp(24), dp(40), dp(24), dp(40));
        emptyText.setVisibility(View.GONE);
        root.addView(emptyText, new LinearLayout.LayoutParams(-1, -2));

        recyclerView = new RecyclerView(ctx);
        recyclerView.setLayoutManager(new LinearLayoutManager(ctx));
        recyclerView.setClipToPadding(false);
        recyclerView.setPadding(dp(16), dp(4), dp(16), dp(16));
        adapter = new ContactAdapter();
        recyclerView.setAdapter(adapter);
        root.addView(recyclerView, new LinearLayout.LayoutParams(-1, 0, 1f));

        reload();
    }

    View view() { return root; }

    void reload() {
        boolean granted = ctx.checkSelfPermission(Manifest.permission.READ_CONTACTS) == PackageManager.PERMISSION_GRANTED;
        permissionBox.setVisibility(granted ? View.GONE : View.VISIBLE);
        searchWrap.setVisibility(granted ? View.VISIBLE : View.GONE);
        recyclerView.setVisibility(granted ? View.VISIBLE : View.GONE);
        emptyText.setVisibility(View.GONE);
        if (!granted) return;

        final int gen = ++loadGeneration;
        new Thread(() -> {
            List<Contact> loaded = new ArrayList<>();
            Set<String> dedup = new HashSet<>();
            try (Cursor c = ctx.getContentResolver().query(
                    ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                    new String[]{ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME, ContactsContract.CommonDataKinds.Phone.NUMBER},
                    null, null, ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME + " ASC")) {
                if (c != null) {
                    while (c.moveToNext()) {
                        Contact item = new Contact(c.getString(0), c.getString(1));
                        if (item.normalized.isEmpty()) continue;
                        if (dedup.add(item.name + "|" + item.normalized)) {
                            loaded.add(item);
                        }
                    }
                }
            } catch (Exception ignored) {}
            main.post(() -> {
                if (gen != loadGeneration) return;
                allContacts.clear();
                allContacts.addAll(loaded);
                applyFilter(searchInput.getText().toString());
            });
        }, "voany-contacts").start();
    }

    private void applyFilter(String query) {
        String q = query == null ? "" : query.trim().toLowerCase(Locale.ROOT);
        List<Contact> filtered;
        if (q.isEmpty()) {
            filtered = allContacts;
        } else {
            filtered = new ArrayList<>();
            for (Contact c : allContacts) {
                if (c.searchKey.contains(q)) filtered.add(c);
            }
        }
        adapter.submit(filtered);
        emptyText.setVisibility(filtered.isEmpty() ? View.VISIBLE : View.GONE);
        recyclerView.setVisibility(filtered.isEmpty() ? View.GONE : View.VISIBLE);
    }

    private int dp(int n) { return UiKit.dp(ctx, n); }

    private final class ContactAdapter extends RecyclerView.Adapter<ContactAdapter.Holder> {
        private final List<Contact> items = new ArrayList<>();

        void submit(List<Contact> next) {
            items.clear();
            items.addAll(next);
            notifyDataSetChanged();
        }

        @Override public Holder onCreateViewHolder(ViewGroup parent, int viewType) {
            MaterialCardView card = UiKit.card(ctx);
            RecyclerView.LayoutParams lp = new RecyclerView.LayoutParams(-1, -2);
            lp.bottomMargin = dp(8);
            card.setLayoutParams(lp);

            LinearLayout row = new LinearLayout(ctx);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(dp(12), dp(10), dp(10), dp(10));
            card.addView(row, new MaterialCardView.LayoutParams(-1, -2));

            TextView avatar = UiKit.avatar(ctx, "#", 40);
            LinearLayout.LayoutParams avLp = new LinearLayout.LayoutParams(dp(40), dp(40));
            avLp.rightMargin = dp(12);
            row.addView(avatar, avLp);

            LinearLayout col = new LinearLayout(ctx);
            col.setOrientation(LinearLayout.VERTICAL);
            row.addView(col, new LinearLayout.LayoutParams(0, -2, 1f));

            TextView name = UiKit.text(ctx, "", 15, R.color.voany_ink, true);
            name.setMaxLines(1);
            name.setEllipsize(TextUtils.TruncateAt.END);
            col.addView(name);

            TextView num = UiKit.text(ctx, "", 12, R.color.voany_muted, false);
            num.setMaxLines(1);
            col.addView(num);

            ImageButton smsBtn = new ImageButton(ctx);
            smsBtn.setImageResource(R.drawable.ic_messages);
            smsBtn.setImageTintList(ColorStateList.valueOf(UiKit.color(ctx, R.color.voany_primary)));
            smsBtn.setBackground(UiKit.rippleCircle(Color.TRANSPARENT, 0x220F766E));
            smsBtn.setContentDescription("Message");
            row.addView(smsBtn, new LinearLayout.LayoutParams(dp(40), dp(40)));

            ImageButton callBtn = new ImageButton(ctx);
            callBtn.setImageResource(R.drawable.ic_call);
            callBtn.setImageTintList(ColorStateList.valueOf(UiKit.color(ctx, R.color.voany_ok)));
            callBtn.setBackground(UiKit.rippleCircle(UiKit.color(ctx, R.color.voany_ok_soft), 0x3315803D));
            callBtn.setContentDescription("Call");
            LinearLayout.LayoutParams cbLp = new LinearLayout.LayoutParams(dp(40), dp(40));
            cbLp.leftMargin = dp(6);
            row.addView(callBtn, cbLp);

            return new Holder(card, avatar, name, num, smsBtn, callBtn);
        }

        @Override public void onBindViewHolder(Holder h, int position) {
            Contact c = items.get(position);
            String primary = c.name.isEmpty() ? c.number : c.name;
            TextView fresh = UiKit.avatar(ctx, primary, 40);
            h.avatar.setText(fresh.getText());
            h.avatar.setBackground(fresh.getBackground());
            h.name.setText(primary);
            h.num.setText(c.number);
            h.card.setOnClickListener(v -> host.onFillDialPad(c.normalized));
            h.smsBtn.setOnClickListener(v -> host.onMessageContact(c.normalized));
            h.callBtn.setOnClickListener(v -> host.onCallContact(c.normalized));
        }

        @Override public int getItemCount() { return items.size(); }

        final class Holder extends RecyclerView.ViewHolder {
            final MaterialCardView card;
            final TextView avatar, name, num;
            final ImageButton smsBtn, callBtn;
            Holder(MaterialCardView card, TextView avatar, TextView name, TextView num, ImageButton smsBtn, ImageButton callBtn) {
                super(card);
                this.card = card;
                this.avatar = avatar;
                this.name = name;
                this.num = num;
                this.smsBtn = smsBtn;
                this.callBtn = callBtn;
            }
        }
    }
}
