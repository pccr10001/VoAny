package li.power.app.voany;

import android.content.Context;
import android.content.res.ColorStateList;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.*;
import android.widget.*;
import androidx.appcompat.app.AlertDialog;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;
import com.google.android.material.card.MaterialCardView;
import com.google.android.material.floatingactionbutton.ExtendedFloatingActionButton;
import org.voany.android.sms.SmsStore;
import org.voany.lib.VoAny;
import java.util.*;

/** Grouped IMS conversation threads with reactive SmsStore updates and New Message FAB. */
final class MessagesTab {
    private static final class ThreadSummary {
        final String peer;
        final String displayName;
        final SmsStore.Message latest;
        final int count;

        ThreadSummary(String peer, String displayName, SmsStore.Message latest, int count) {
            this.peer = peer;
            this.displayName = displayName;
            this.latest = latest;
            this.count = count;
        }
    }

    private final Context ctx;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final FrameLayout root;
    private final RecyclerView recyclerView;
    private final LinearLayout emptyBox;
    private final ThreadAdapter adapter;
    private boolean loading;

    MessagesTab(Context context) {
        this.ctx = context;

        root = new FrameLayout(ctx);

        LinearLayout content = new LinearLayout(ctx);
        content.setOrientation(LinearLayout.VERTICAL);
        root.addView(content, new FrameLayout.LayoutParams(-1, -1));

        recyclerView = new RecyclerView(ctx);
        recyclerView.setLayoutManager(new LinearLayoutManager(ctx));
        recyclerView.setClipToPadding(false);
        recyclerView.setPadding(dp(16), dp(8), dp(16), dp(92));
        adapter = new ThreadAdapter();
        recyclerView.setAdapter(adapter);
        content.addView(recyclerView, new LinearLayout.LayoutParams(-1, 0, 1f));

        emptyBox = new LinearLayout(ctx);
        emptyBox.setOrientation(LinearLayout.VERTICAL);
        emptyBox.setGravity(Gravity.CENTER);
        emptyBox.setPadding(dp(32), dp(48), dp(32), dp(48));
        emptyBox.setVisibility(View.GONE);
        TextView emptyTitle = UiKit.text(ctx, "No IMS messages yet", 17, R.color.voany_ink, true);
        emptyTitle.setGravity(Gravity.CENTER);
        emptyBox.addView(emptyTitle);
        TextView emptySub = UiKit.text(ctx, "SMS sent and received over VoAny IMS are grouped here by contact.", 13, R.color.voany_muted, false);
        emptySub.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams subLp = new LinearLayout.LayoutParams(-1, -2);
        subLp.topMargin = dp(6);
        emptyBox.addView(emptySub, subLp);
        root.addView(emptyBox, new FrameLayout.LayoutParams(-1, -1));

        ExtendedFloatingActionButton fab = new ExtendedFloatingActionButton(ctx);
        fab.setText("New message");
        fab.setIconResource(R.drawable.ic_add);
        fab.setBackgroundTintList(ColorStateList.valueOf(UiKit.color(ctx, R.color.voany_primary)));
        fab.setTextColor(UiKit.color(ctx, R.color.voany_on_primary));
        fab.setIconTint(ColorStateList.valueOf(UiKit.color(ctx, R.color.voany_on_primary)));
        fab.setOnClickListener(v -> promptNewConversation());
        FrameLayout.LayoutParams fabLp = new FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM | Gravity.END);
        fabLp.setMargins(dp(16), dp(16), dp(18), dp(18));
        root.addView(fab, fabLp);

        reload();
    }

    View view() { return root; }

    private void promptNewConversation() {
        EditText input = new EditText(ctx);
        input.setHint("Phone number (e.g. +8869...)");
        input.setSingleLine(true);
        input.setInputType(InputType.TYPE_CLASS_PHONE);
        FrameLayout container = new FrameLayout(ctx);
        container.setPadding(dp(24), dp(12), dp(24), dp(4));
        container.addView(input, new FrameLayout.LayoutParams(-1, -2));

        new AlertDialog.Builder(ctx)
                .setTitle("New IMS message")
                .setView(container)
                .setPositiveButton("Open chat", (d, w) -> {
                    String num = input.getText().toString().trim();
                    if (!num.isEmpty()) ChatActivity.open(ctx, num);
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    void reload() {
        if (loading) return;
        loading = true;
        final int selected = VoAny.subscription();
        VoAny.messages(rows -> {
            // Group by normalized peer on background thread (ContactLookup runs off UI thread)
            Map<String, SmsStore.Message> latestByKey = new LinkedHashMap<>();
            Map<String, Integer> countByKey = new HashMap<>();
            for (SmsStore.Message row : rows) {
                String key = ChatActivity.normalizePhone(row.peer);
                if (!latestByKey.containsKey(key)) {
                    latestByKey.put(key, row);
                }
                Integer cur = countByKey.get(key);
                countByKey.put(key, cur == null ? 1 : cur + 1);
            }
            List<ThreadSummary> threads = new ArrayList<>(latestByKey.size());
            for (Map.Entry<String, SmsStore.Message> entry : latestByKey.entrySet()) {
                SmsStore.Message m = entry.getValue();
                String name = ContactLookup.resolve(ctx, m.peer);
                threads.add(new ThreadSummary(m.peer, name == null ? "" : name, m, countByKey.get(entry.getKey())));
            }
            main.post(() -> {
                loading = false;
                if (selected != VoAny.subscription()) return;
                adapter.submit(threads);
                emptyBox.setVisibility(threads.isEmpty() ? View.VISIBLE : View.GONE);
                recyclerView.setVisibility(threads.isEmpty() ? View.GONE : View.VISIBLE);
            });
        }, error -> main.post(() -> loading = false));
    }

    private int dp(int n) { return UiKit.dp(ctx, n); }

    private final class ThreadAdapter extends RecyclerView.Adapter<ThreadAdapter.Holder> {
        private final List<ThreadSummary> items = new ArrayList<>();

        void submit(List<ThreadSummary> next) {
            items.clear();
            items.addAll(next);
            notifyDataSetChanged();
        }

        @Override public Holder onCreateViewHolder(ViewGroup parent, int viewType) {
            MaterialCardView card = UiKit.card(ctx);
            RecyclerView.LayoutParams lp = new RecyclerView.LayoutParams(-1, -2);
            lp.bottomMargin = dp(10);
            card.setLayoutParams(lp);

            LinearLayout row = new LinearLayout(ctx);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(dp(14), dp(12), dp(14), dp(12));
            card.addView(row, new MaterialCardView.LayoutParams(-1, -2));

            TextView avatar = UiKit.avatar(ctx, "#", 44);
            LinearLayout.LayoutParams avLp = new LinearLayout.LayoutParams(dp(44), dp(44));
            avLp.rightMargin = dp(12);
            row.addView(avatar, avLp);

            LinearLayout col = new LinearLayout(ctx);
            col.setOrientation(LinearLayout.VERTICAL);
            row.addView(col, new LinearLayout.LayoutParams(0, -2, 1f));

            LinearLayout top = new LinearLayout(ctx);
            top.setOrientation(LinearLayout.HORIZONTAL);
            top.setGravity(Gravity.CENTER_VERTICAL);
            col.addView(top, new LinearLayout.LayoutParams(-1, -2));

            TextView title = UiKit.text(ctx, "", 15, R.color.voany_ink, true);
            title.setMaxLines(1);
            title.setEllipsize(TextUtils.TruncateAt.END);
            top.addView(title, new LinearLayout.LayoutParams(0, -2, 1f));

            TextView time = UiKit.text(ctx, "", 11, R.color.voany_muted, false);
            top.addView(time, new LinearLayout.LayoutParams(-2, -2));

            TextView preview = UiKit.text(ctx, "", 13, R.color.voany_muted, false);
            preview.setMaxLines(2);
            preview.setEllipsize(TextUtils.TruncateAt.END);
            LinearLayout.LayoutParams prevLp = new LinearLayout.LayoutParams(-1, -2);
            prevLp.topMargin = dp(3);
            col.addView(preview, prevLp);

            TextView status = UiKit.text(ctx, "", 11, R.color.voany_muted, true);
            LinearLayout.LayoutParams stLp = new LinearLayout.LayoutParams(-2, -2);
            stLp.topMargin = dp(4);
            col.addView(status, stLp);

            return new Holder(card, avatar, title, time, preview, status);
        }

        @Override public void onBindViewHolder(Holder h, int position) {
            ThreadSummary t = items.get(position);
            String label = !t.displayName.isEmpty() ? t.displayName : t.peer;
            TextView freshAv = UiKit.avatar(ctx, label, 44);
            h.avatar.setText(freshAv.getText());
            h.avatar.setBackground(freshAv.getBackground());
            h.title.setText(label);
            h.time.setText(UiKit.formatShortTime(ctx, t.latest.time));
            h.preview.setText((t.latest.outgoing ? "You: " : "") + t.latest.text);

            if (t.latest.outgoing) {
                h.status.setVisibility(View.VISIBLE);
                h.status.setText(t.latest.state + (t.count > 1 ? " · " + t.count + " msgs" : ""));
                int col = SmsStore.FAILED.equals(t.latest.state) ? R.color.voany_err
                        : SmsStore.DELIVERED.equals(t.latest.state) ? R.color.voany_ok
                        : R.color.voany_muted;
                h.status.setTextColor(UiKit.color(ctx, col));
            } else {
                h.status.setVisibility(t.count > 1 ? View.VISIBLE : View.GONE);
                h.status.setText(t.count + " messages");
                h.status.setTextColor(UiKit.color(ctx, R.color.voany_muted));
            }
            h.card.setOnClickListener(v -> ChatActivity.open(ctx, t.peer));
        }

        @Override public int getItemCount() { return items.size(); }

        final class Holder extends RecyclerView.ViewHolder {
            final MaterialCardView card;
            final TextView avatar, title, time, preview, status;
            Holder(MaterialCardView card, TextView avatar, TextView title, TextView time, TextView preview, TextView status) {
                super(card);
                this.card = card;
                this.avatar = avatar;
                this.title = title;
                this.time = time;
                this.preview = preview;
                this.status = status;
            }
        }
    }
}
