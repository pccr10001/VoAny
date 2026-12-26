package li.power.app.voany;

import android.content.Context;
import android.content.Intent;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Typeface;
import android.os.*;
import android.text.Editable;
import android.text.InputFilter;
import android.text.InputType;
import android.text.TextWatcher;
import android.util.TypedValue;
import android.view.*;
import android.widget.*;
import androidx.appcompat.app.AppCompatActivity;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;
import org.voany.android.sms.SmsStore;
import org.voany.lib.VoAny;
import org.voany.lib.VoAnyState;
import java.util.*;

/** Modern chat-bubble SMS thread view for a single peer number. */
public final class ChatActivity extends AppCompatActivity {
    static final String EXTRA_PEER = "peer";

    private String peer = "";
    private final Handler main = new Handler(Looper.getMainLooper());
    private RecyclerView listView;
    private BubbleAdapter adapter;
    private EditText draftInput;
    private ImageButton sendButton;
    private TextView drToggle, statusBanner;
    private boolean deliveryReport = true, sending;
    private VoAnyState latestState = VoAny.state();

    private final Runnable storeListener = () -> main.post(this::reload);
    private final VoAny.StateListener stateListener = state -> {
        latestState = state;
        updateComposerState();
    };

    static void open(Context context, String peerNumber) {
        Intent intent = new Intent(context, ChatActivity.class);
        intent.putExtra(EXTRA_PEER, peerNumber == null ? "" : normalizePhone(peerNumber.trim()));
        context.startActivity(intent);
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        peer = getIntent().getStringExtra(EXTRA_PEER);
        if (peer == null) peer = "";
        getWindow().setDecorFitsSystemWindows(false);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(UiKit.color(this, R.color.voany_bg));
        root.setOnApplyWindowInsetsListener((v, insets) -> {
            android.graphics.Insets bars = insets.getInsets(
                    WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
            android.graphics.Insets ime = insets.getInsets(WindowInsets.Type.ime());
            v.setPadding(bars.left, bars.top, bars.right, Math.max(bars.bottom, ime.bottom));
            return WindowInsets.CONSUMED;
        });
        setContentView(root);
        root.requestApplyInsets();

        // Top toolbar
        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setBackgroundColor(UiKit.color(this, R.color.voany_surface));
        bar.setPadding(dp(8), dp(10), dp(12), dp(10));
        root.addView(bar, new LinearLayout.LayoutParams(-1, -2));

        ImageButton back = new ImageButton(this);
        back.setImageResource(R.drawable.ic_back);
        back.setImageTintList(ColorStateList.valueOf(UiKit.color(this, R.color.voany_ink)));
        back.setBackground(UiKit.rippleCircle(Color.TRANSPARENT, 0x22000000));
        back.setContentDescription("Back");
        back.setOnClickListener(v -> finish());
        bar.addView(back, new LinearLayout.LayoutParams(dp(44), dp(44)));

        String resolved = ContactLookup.resolve(this, peer);
        TextView avatar = UiKit.avatar(this, resolved != null ? resolved : peer, 38);
        LinearLayout.LayoutParams avLp = new LinearLayout.LayoutParams(dp(38), dp(38));
        avLp.leftMargin = dp(4);
        avLp.rightMargin = dp(12);
        bar.addView(avatar, avLp);

        LinearLayout titles = new LinearLayout(this);
        titles.setOrientation(LinearLayout.VERTICAL);
        titles.addView(UiKit.text(this, resolved != null ? resolved : peer, 16, R.color.voany_ink, true));
        if (resolved != null) {
            titles.addView(UiKit.text(this, peer, 12, R.color.voany_muted, false));
        }
        bar.addView(titles, new LinearLayout.LayoutParams(0, -2, 1f));

        ImageButton callBtn = new ImageButton(this);
        callBtn.setImageResource(R.drawable.ic_call);
        callBtn.setImageTintList(ColorStateList.valueOf(UiKit.color(this, R.color.voany_primary)));
        callBtn.setBackground(UiKit.rippleCircle(UiKit.color(this, R.color.voany_primary_soft), 0x33000000));
        callBtn.setContentDescription("Call");
        callBtn.setOnClickListener(v -> {
            try { TelecomBridge.placeCall(peer); }
            catch (Exception e) { Toast.makeText(this, e.getMessage(), Toast.LENGTH_LONG).show(); }
        });
        bar.addView(callBtn, new LinearLayout.LayoutParams(dp(42), dp(42)));

        root.addView(UiKit.divider(this), new LinearLayout.LayoutParams(-1, dp(1)));

        statusBanner = UiKit.text(this, "", 12, R.color.voany_warn, true);
        statusBanner.setBackgroundColor(UiKit.color(this, R.color.voany_warn_soft));
        statusBanner.setPadding(dp(16), dp(8), dp(16), dp(8));
        statusBanner.setVisibility(View.GONE);
        root.addView(statusBanner, new LinearLayout.LayoutParams(-1, -2));

        // Message list
        listView = new RecyclerView(this);
        LinearLayoutManager lm = new LinearLayoutManager(this);
        lm.setStackFromEnd(true);
        listView.setLayoutManager(lm);
        listView.setClipToPadding(false);
        listView.setPadding(dp(14), dp(12), dp(14), dp(12));
        adapter = new BubbleAdapter();
        listView.setAdapter(adapter);
        root.addView(listView, new LinearLayout.LayoutParams(-1, 0, 1f));

        root.addView(UiKit.divider(this), new LinearLayout.LayoutParams(-1, dp(1)));

        // Bottom composer
        LinearLayout composer = new LinearLayout(this);
        composer.setOrientation(LinearLayout.HORIZONTAL);
        composer.setGravity(Gravity.BOTTOM);
        composer.setBackgroundColor(UiKit.color(this, R.color.voany_surface));
        composer.setPadding(dp(10), dp(8), dp(10), dp(10));
        root.addView(composer, new LinearLayout.LayoutParams(-1, -2));

        drToggle = new TextView(this);
        drToggle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        drToggle.setTypeface(Typeface.DEFAULT_BOLD);
        drToggle.setGravity(Gravity.CENTER);
        drToggle.setOnClickListener(v -> {
            deliveryReport = !deliveryReport;
            updateDrBadge();
        });
        LinearLayout.LayoutParams drLp = new LinearLayout.LayoutParams(-2, dp(36));
        drLp.rightMargin = dp(8);
        drLp.bottomMargin = dp(4);
        composer.addView(drToggle, drLp);
        updateDrBadge();

        draftInput = new EditText(this);
        draftInput.setHint("IMS message");
        draftInput.setHintTextColor(UiKit.color(this, R.color.voany_muted));
        draftInput.setTextColor(UiKit.color(this, R.color.voany_ink));
        draftInput.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        draftInput.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
        draftInput.setMaxLines(5);
        draftInput.setFilters(new InputFilter[]{new InputFilter.LengthFilter(10000)});
        draftInput.setBackground(UiKit.pill(UiKit.color(this, R.color.voany_surface_subtle), 0, 0, dp(22)));
        draftInput.setPadding(dp(16), dp(10), dp(16), dp(10));
        draftInput.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) { updateComposerState(); }
            @Override public void afterTextChanged(Editable s) {}
        });
        LinearLayout.LayoutParams inputLp = new LinearLayout.LayoutParams(0, -2, 1f);
        inputLp.rightMargin = dp(8);
        composer.addView(draftInput, inputLp);

        sendButton = new ImageButton(this);
        sendButton.setImageResource(R.drawable.ic_send);
        sendButton.setImageTintList(ColorStateList.valueOf(UiKit.color(this, R.color.voany_on_primary)));
        sendButton.setBackground(UiKit.rippleCircle(UiKit.color(this, R.color.voany_primary), 0x44FFFFFF));
        sendButton.setContentDescription("Send");
        sendButton.setOnClickListener(v -> send());
        LinearLayout.LayoutParams sendLp = new LinearLayout.LayoutParams(dp(44), dp(44));
        composer.addView(sendButton, sendLp);

        SmsStore.addListener(storeListener);
        VoAny.addListener(stateListener);
        reload();
        updateComposerState();
    }

    private void updateDrBadge() {
        UiKit.styleBadge(this, drToggle, deliveryReport ? "DR ON" : "DR OFF",
                deliveryReport ? R.color.voany_primary : R.color.voany_muted,
                deliveryReport ? R.color.voany_primary_soft : R.color.voany_surface_subtle, false);
    }

    private void updateComposerState() {
        boolean ready = latestState != null && latestState.readyForCalls();
        boolean hasText = draftInput != null && !draftInput.getText().toString().trim().isEmpty();
        sendButton.setEnabled(ready && hasText && !sending);
        sendButton.setAlpha(sendButton.isEnabled() ? 1f : 0.35f);
        if (!ready) {
            statusBanner.setText(latestState != null && latestState.pathChanging
                    ? "Switching network via MOBIKE — sending paused briefly"
                    : "IMS offline — connect VoAny in Settings to send SMS");
            statusBanner.setVisibility(View.VISIBLE);
        } else {
            statusBanner.setVisibility(View.GONE);
        }
    }

    private void send() {
        String text = draftInput.getText().toString();
        if (text.trim().isEmpty() || sending) return;
        sending = true;
        updateComposerState();
        try {
            VoAny.sendSms(normalizePhone(peer), text, deliveryReport,
                    id -> main.post(() -> {
                        sending = false;
                        if (isDestroyed()) return;
                        if (draftInput.getText().toString().equals(text)) draftInput.setText("");
                        updateComposerState();
                        reload();
                    }),
                    error -> main.post(() -> {
                        sending = false;
                        if (isDestroyed()) return;
                        Toast.makeText(this, error, Toast.LENGTH_LONG).show();
                        updateComposerState();
                        reload();
                    }));
        } catch (RuntimeException e) {
            sending = false;
            updateComposerState();
            Toast.makeText(this, e.getMessage(), Toast.LENGTH_LONG).show();
        }
    }

    private void reload() {
        VoAny.messages(rows -> main.post(() -> {
            if (isDestroyed()) return;
            List<SmsStore.Message> thread = new ArrayList<>();
            String normPeer = normalizePhone(peer);
            for (SmsStore.Message row : rows) {
                if (normalizePhone(row.peer).equals(normPeer)) {
                    thread.add(row);
                }
            }
            Collections.reverse(thread); // chronological oldest -> newest
            adapter.submit(thread);
            if (!thread.isEmpty()) {
                listView.scrollToPosition(thread.size() - 1);
            }
        }), error -> {});
    }

    static String normalizePhone(String number) {
        return number == null ? "" : number.replaceAll("[\\s\\-()]", "");
    }

    private int dp(int n) { return UiKit.dp(this, n); }

    @Override
    protected void onDestroy() {
        SmsStore.removeListener(storeListener);
        VoAny.removeListener(stateListener);
        main.removeCallbacksAndMessages(null);
        super.onDestroy();
    }

    private final class BubbleAdapter extends RecyclerView.Adapter<BubbleAdapter.Holder> {
        private final List<SmsStore.Message> items = new ArrayList<>();

        void submit(List<SmsStore.Message> next) {
            items.clear();
            items.addAll(next);
            notifyDataSetChanged();
        }

        @Override public Holder onCreateViewHolder(ViewGroup parent, int viewType) {
            LinearLayout row = new LinearLayout(parent.getContext());
            row.setOrientation(LinearLayout.VERTICAL);
            row.setLayoutParams(new RecyclerView.LayoutParams(-1, -2));
            row.setPadding(0, dp(4), 0, dp(4));

            LinearLayout bubble = new LinearLayout(parent.getContext());
            bubble.setOrientation(LinearLayout.VERTICAL);
            bubble.setPadding(dp(14), dp(10), dp(14), dp(10));
            row.addView(bubble, new LinearLayout.LayoutParams(-2, -2));

            TextView body = new TextView(parent.getContext());
            body.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
            body.setTextIsSelectable(true);
            body.setMaxWidth(dp(290));
            bubble.addView(body);

            TextView meta = new TextView(parent.getContext());
            meta.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
            LinearLayout.LayoutParams mLp = new LinearLayout.LayoutParams(-2, -2);
            mLp.topMargin = dp(4);
            row.addView(meta, mLp);

            return new Holder(row, bubble, body, meta);
        }

        @Override public void onBindViewHolder(Holder h, int position) {
            SmsStore.Message m = items.get(position);
            h.row.setGravity(m.outgoing ? Gravity.END : Gravity.START);
            if (m.outgoing) {
                h.bubble.setBackground(UiKit.pill(UiKit.color(ChatActivity.this, R.color.voany_primary), 0, 0, dp(18)));
                h.body.setTextColor(UiKit.color(ChatActivity.this, R.color.voany_on_primary));
            } else {
                h.bubble.setBackground(UiKit.pill(
                        UiKit.color(ChatActivity.this, R.color.voany_surface),
                        UiKit.color(ChatActivity.this, R.color.voany_outline), dp(1), dp(18)));
                h.body.setTextColor(UiKit.color(ChatActivity.this, R.color.voany_ink));
            }
            h.body.setText(m.text);

            String time = UiKit.formatShortTime(ChatActivity.this, m.time);
            StringBuilder meta = new StringBuilder(time);
            if (m.outgoing) {
                meta.append(" · ").append(m.state);
                if (SmsStore.FAILED.equals(m.state) && !m.detail.isEmpty()) {
                    meta.append(" (").append(m.detail).append(")");
                }
            }
            h.meta.setText(meta.toString());
            h.meta.setTextColor(SmsStore.FAILED.equals(m.state)
                    ? UiKit.color(ChatActivity.this, R.color.voany_err)
                    : UiKit.color(ChatActivity.this, R.color.voany_muted));
        }

        @Override public int getItemCount() { return items.size(); }

        final class Holder extends RecyclerView.ViewHolder {
            final LinearLayout row, bubble;
            final TextView body, meta;
            Holder(LinearLayout row, LinearLayout bubble, TextView body, TextView meta) {
                super(row);
                this.row = row;
                this.bubble = bubble;
                this.body = body;
                this.meta = meta;
            }
        }
    }
}
