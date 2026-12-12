package io.github.thelastfrogrammer.elink;

import android.text.Editable;
import android.text.TextWatcher;
import android.view.View;
import android.widget.*;
import java.util.*;

/** Local search on the loaded page. Each action stays attached to its original row. */
final class JobFilter {
    final EditText query;
    private final TextView counter;
    private final Button clear;
    private final LinearLayout host;
    private final List<View> rows = new ArrayList<>();
    private final List<String> keys = new ArrayList<>();
    private final String scope;

    JobFilter(LinearLayout host, String hint, String scope, int ink, int muted, int accent) {
        this.host = host;
        this.scope = scope;
        int touch = Math.round(host.getResources().getDisplayMetrics().density * 48);
        LinearLayout line = new LinearLayout(host.getContext());
        line.setGravity(android.view.Gravity.CENTER_VERTICAL);
        query = new EditText(host.getContext());
        query.setHint(hint); query.setSingleLine(); query.setTextSize(14);
        query.setTextColor(ink); query.setHintTextColor(muted); query.setMinHeight(touch);
        query.setImeOptions(android.view.inputmethod.EditorInfo.IME_ACTION_DONE);
        line.addView(query, new LinearLayout.LayoutParams(0, -2, 1));
        clear = new Button(host.getContext()); clear.setAllCaps(false); clear.setText("×");
        clear.setBackground(null); clear.setTextSize(24); clear.setTextColor(accent);
        clear.setContentDescription("Clear search"); clear.setOnClickListener(v -> query.setText(""));
        line.addView(clear, new LinearLayout.LayoutParams(touch, touch));
        host.addView(line);
        counter = new TextView(host.getContext()); counter.setTextSize(13); counter.setTextColor(muted);
        A11y.polite(counter); host.addView(counter);
        query.addTextChangedListener(new TextWatcher() {
            public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            public void onTextChanged(CharSequence s, int start, int before, int count) {}
            public void afterTextChanged(Editable s) { apply(); }
        });
        apply();
    }
    void reset() { rows.clear(); keys.clear(); }
    void add(View row, String key) { rows.add(row); keys.add(normalize(key)); }
    private static String normalize(String s) {
        return s.toLowerCase(Locale.ROOT).replaceAll("[_.\\-/]+", " ").trim();
    }
    void apply() {
        host.setVisibility(rows.isEmpty() ? View.GONE : View.VISIBLE);
        String raw = query.getText().toString(), q = normalize(raw);
        String[] words = q.split("\\s+");
        int matches = 0;
        for (int i = 0; i < rows.size(); i++) {
            boolean show = true;
            for (String word : words) if (!keys.get(i).contains(word)) { show = false; break; }
            rows.get(i).setVisibility(show ? View.VISIBLE : View.GONE);
            if (show) matches++;
        }
        clear.setVisibility(raw.isEmpty() ? View.GONE : View.VISIBLE);
        counter.setVisibility(raw.isEmpty() ? View.GONE : View.VISIBLE);
        counter.setText((matches == 0 ? "No matches" : matches + " of " + rows.size()) + " " + scope);
    }
}
