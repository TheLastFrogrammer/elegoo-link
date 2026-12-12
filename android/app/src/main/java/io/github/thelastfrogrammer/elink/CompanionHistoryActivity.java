package io.github.thelastfrogrammer.elink;

import android.app.Activity;
import android.os.Bundle;
import android.widget.LinearLayout;
import android.widget.TextView;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.IOException;
import java.text.DateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Date;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/** A snapshot of the Pi's rolling buffer. Leaving this screen stops all requests. */
public final class CompanionHistoryActivity extends Activity {
    private WorkshopUi ui;
    private LinearLayout body;
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private Future<?> request;
    private int generation;

    @Override protected void onCreate(Bundle saved) {
        ui = new WorkshopUi(this);
        super.onCreate(saved);
        LinearLayout page = ui.page("Recent readings", null);
        TextView title = (TextView) page.getChildAt(0);
        WorkshopUi.backArrow(title, ui.ink);
        title.setMinimumHeight(ui.dp(48));
        title.setOnClickListener(v -> finish());
        A11y.clickLabel(title, "Go back");
        body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        page.addView(body, new LinearLayout.LayoutParams(-1, -2));
        ui.button(page, "Refresh readings", this::refresh, false);
    }

    @Override protected void onStart() { super.onStart(); refresh(); }
    @Override protected void onStop() {
        generation++;
        if (request != null) request.cancel(true);
        super.onStop();
    }
    @Override protected void onDestroy() { worker.shutdownNow(); super.onDestroy(); }

    private void message(String text) {
        body.removeAllViews();
        A11y.polite(ui.label(ui.card(body, null), text, 16, ui.ink, false));
    }

    private void refresh() {
        int token = ++generation;
        if (request != null) request.cancel(true);
        String base = CompanionClient.savedBase(this), password = CompanionClient.savedPassword(this);
        if (base.isEmpty()) { message("Connect a Pi companion first."); return; }
        message("Getting readings from the Pi…");
        request = worker.submit(() -> {
            try {
                Snapshot result = new Snapshot(CompanionClient.readHistory(base, password));
                runOnUiThread(() -> { if (token == generation) display(result); });
            } catch (IOException e) {
                runOnUiThread(() -> { if (token == generation) message(e.getMessage()); });
            }
        });
    }

    static final class Snapshot {
        private static final String[] keys = {"maximum_c","center_c","nozzle_c","bed_c","layer","progress"};
        final boolean demo;
        final long start, end;
        final double[] seconds;
        final double[][] values;
        Snapshot(JSONObject json) throws IOException {
            JSONArray samples = json.optJSONArray("samples");
            if (json.optInt("version") != 1 || !(json.opt("simulated") instanceof Boolean)
                    || samples == null || samples.length() > 720 || json.optInt("interval_s") != 5)
                throw new IOException("Unexpected history format. Check the Pi companion version.");
            demo = json.optBoolean("simulated");
            long first = 0, last = 0;
            int count = 0;
            double[] times = new double[2 * samples.length()];
            double[][] data = new double[keys.length][times.length];
            for (double[] row : data) Arrays.fill(row, Double.NaN);
            for (int i = 0; i < samples.length(); i++) {
                JSONObject sample = samples.optJSONObject(i);
                long at = sample == null ? 0 : sample.optLong("at_ms");
                if (at <= last || at > 32503680000000L)
                    throw new IOException("Check the Pi clock. Readings are out of order.");
                if (i == 0) first = at;
                else if (at - last > 8000) times[count++] = (last - first + 5000) / 1000.0;
                times[count] = (at - first) / 1000.0;
                for (int j = 0; j < keys.length; j++) {
                    Object value = sample.opt(keys[j]);
                    if (!(value instanceof Number)) continue;
                    double n = ((Number) value).doubleValue();
                    if (j < 4 ? n >= -273.15 && n <= 5000 : n >= 0 && n <= (j == 4 ? 1000000 : 100))
                        data[j][count] = n;
                }
                count++;
                last = at;
            }
            start = first; end = last;
            seconds = Arrays.copyOf(times, count);
            values = new double[keys.length][];
            for (int j = 0; j < keys.length; j++) values[j] = Arrays.copyOf(data[j], count);
        }
    }

    void display(Snapshot data) {
        if (data.seconds.length < 2) { message("Collecting readings. Refresh in a few seconds."); return; }
        body.removeAllViews();
        LinearLayout summary = ui.card(body, null);
        summary.setBackground(WorkshopUi.panel(this, ui.dark, true));
        ui.label(summary, data.demo ? "SIMULATED READINGS" : "PI COMPANION", 12, ui.teal, true);
        DateFormat clock = android.text.format.DateFormat.getTimeFormat(this);
        ui.label(summary, clock.format(new Date(data.start)) + " – " + clock.format(new Date(data.end)), 23, ui.ink, true);
        ui.label(summary, "Up to one hour on the Pi. Drag across a chart to inspect a reading. Gaps mean data was unavailable.", 14, ui.muted, false);
        chart(data, "Thermal camera", " °C", 0, "Peak", "Center");
        chart(data, "Printer temperatures", " °C", 2, "Nozzle", "Bed");
        chart(data, "Layer", "", 4, "Layer");
        chart(data, "Print progress", "%", 5, "Progress");
        if (body.getChildCount() == 1) ui.label(summary, "Waiting for printer or camera data.", 15, ui.ink, true);
    }

    private void chart(Snapshot data, String title, String unit, int offset, String... labels) {
        List<ChartView.Series> lines = new ArrayList<>();
        int[] colors = LayerCharts.colours(ui.dark);
        for (int i = 0; i < labels.length; i++) {
            double[] row = data.values[offset+i];
            for (double value : row) if (Double.isFinite(value)) {
                lines.add(new ChartView.Series(labels[i], colors[i], row, false));
                break;
            }
        }
        if (lines.isEmpty()) return;
        String heading = lines.size() == 1 && labels.length > 1
                ? title + " · " + lines.get(0).name : title;
        LinearLayout card = ui.card(body, null);
        ChartView chart = new ChartView(this, ui.ink, ui.muted, ui.dark ? 0xff2a3a40 : 0xffe1e6e6, ui.surface);
        chart.set(heading, unit, data.seconds, lines, offset == 5 ? 0 : Double.NaN, offset == 5 ? 100 : Double.NaN);
        chart.clock(data.start);
        card.addView(chart, new LinearLayout.LayoutParams(-1, -2));
    }
}
