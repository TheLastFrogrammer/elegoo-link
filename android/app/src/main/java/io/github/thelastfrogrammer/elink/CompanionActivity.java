package io.github.thelastfrogrammer.elink;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.view.View;
import android.view.inputmethod.InputMethodManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;

import org.json.JSONObject;

import java.io.IOException;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/** Optional read-only Pi monitor. The printer's own connection and controls stay independent. */
public final class CompanionActivity extends Activity {
    private static final String CAMERA_ID = "companionCameraId";
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable expireThermal = this::hideExpiredFrame;
    private final Runnable expirePrinter = this::hideExpiredPrint;
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private Future<?> current;
    private int generation;
    private boolean started, canAdd, added;
    private String base = "", password = "";
    private WorkshopUi ui;
    private LinearLayout page, printer, thermal, printerValues, thermalValues;
    private EditText address, secret;
    private Button test, retry, add, history;
    private TextView historyHint;
    private TextView notice, state, printerState, job, nozzle, bed, thermalState, center, peak, cameraNote;
    private SegmentBar progress;

    @Override protected void onCreate(Bundle saved) {
        ui = new WorkshopUi(this);
        super.onCreate(saved);
        base = CompanionClient.savedBase(this);
        password = CompanionClient.savedPassword(this);
        if (base.isEmpty()) setup();
        else dashboard(base);
    }

    private void page() {
        page = ui.page("Pi companion", null);
        TextView title = (TextView) page.getChildAt(0);
        WorkshopUi.backArrow(title, ui.ink);
        title.setMinimumHeight(ui.dp(48));
        title.setOnClickListener(v -> finish());
        A11y.clickLabel(title, "Go back");
    }

    private void setup() {
        page();
        LinearLayout hero = ui.card(page, null);
        hero.setBackground(WorkshopUi.panel(this, ui.dark, true));
        ui.label(hero, "READ ONLY", 12, ui.teal, true);
        ui.label(hero, "Monitor from a Raspberry Pi", 21, ui.ink, true);
        ui.label(hero, "The Pi can stay connected to your printer and host a thermal camera. Print controls keep using your usual connection.", 15, ui.muted, false);

        LinearLayout form = ui.card(page, "Connect to your Pi");
        TextView caption = ui.label(form, "Pi address", 14, ui.ink, true);
        address = ui.input(form, "192.168.1.42:8765");
        address.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        address.setSaveEnabled(false);
        A11y.labelFor(caption, address);
        caption = ui.label(form, "Companion password", 14, ui.ink, true);
        secret = ui.input(form, "At least 16 characters");
        secret.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        secret.setSaveEnabled(false);
        A11y.labelFor(caption, secret);
        ui.label(form, "Use the password configured on the Pi. HTTP sends it unencrypted. Use a trusted network or VPN.", 14, ui.muted, false);
        notice = A11y.polite(ui.label(form, "", 14, ui.error, false));
        notice.setVisibility(View.GONE);
        test = ui.button(form, "Test and save", this::pair, true);
    }

    private void pair() {
        try {
            String target = CompanionClient.normalize(address.getText().toString());
            String key = secret.getText().toString();
            getSystemService(InputMethodManager.class).hideSoftInputFromWindow(secret.getWindowToken(), 0);
            notice.setVisibility(View.GONE);
            testing(true);
            request(target, key, true);
        } catch (IOException invalid) {
            error(invalid.getMessage());
        }
    }

    private void testing(boolean busy) {
        test.setEnabled(!busy);
        test.setText(busy ? "Testing connection…" : "Test and save");
        address.setEnabled(!busy);
        secret.setEnabled(!busy);
    }

    private void error(String message) {
        notice.setVisibility(View.VISIBLE);
        notice.setText(message);
    }

    @Override protected void onStart() {
        super.onStart();
        started = true;
        if (!base.isEmpty()) refresh();
    }

    private void cancel() {
        generation++;
        if (current != null) current.cancel(true);
        handler.removeCallbacksAndMessages(null);
        canAdd = false;
    }

    @Override protected void onStop() {
        started = false;
        cancel();
        if (base.isEmpty()) testing(false);
        else unavailable("Checking connection…", false);
        super.onStop();
    }

    @Override protected void onDestroy() {
        worker.shutdownNow();
        super.onDestroy();
    }

    private final Runnable poll = this::refresh;

    private void refresh() {
        if (!started || base.isEmpty()) return;
        retry.setVisibility(View.GONE);
        request(base, password, false);
    }

    private void request(String target, String key, boolean pairing) {
        handler.removeCallbacks(poll);
        int token = ++generation;
        current = worker.submit(() -> {
            try {
                JSONObject result = CompanionClient.read(target, key);
                handler.post(() -> {
                    if (!started || generation != token || isFinishing()) return;
                    if (pairing) {
                        testing(false);
                        if (!CompanionClient.save(this, target, key)) {
                            error("The Pi answered, but the phone could not save the credentials.");
                            return;
                        }
                        base = target;
                        password = key;
                        secret.setText("");
                        dashboard(base);
                    }
                    render(result);
                    handler.postDelayed(poll, 3000);
                });
            } catch (IOException failure) {
                handler.post(() -> {
                    if (!started || generation != token || isFinishing()) return;
                    if (pairing) {
                        testing(false);
                        error(failure.getMessage());
                    } else {
                        unavailable(failure.getMessage(), true);
                        handler.postDelayed(poll, 15000);
                    }
                });
            }
        });
    }

    void dashboard(String endpoint) {
        String id = getPreferences(MODE_PRIVATE).getString(CAMERA_ID, "");
        ExtraCameras.Camera camera = ExtraCameras.find(this, id);
        added = camera != null && (endpoint + "/stream.mjpg").equals(ExtraCameras.url(this, camera));
        page();
        state = A11y.polite(ui.label(page, "Checking connection…", 15, ui.teal, true));
        notice = ui.label(page, "", 14, ui.muted, false);
        retry = ui.button(page, "Try again", this::refresh, true);
        printer = ui.card(page, null);
        printer.setBackground(WorkshopUi.panel(this, ui.dark, true));
        printerState = ui.label(printer, "", 13, ui.teal, true);
        job = ui.label(printer, "", 24, ui.ink, true);
        progress = new SegmentBar(this, ui.teal, ui.button);
        printer.addView(progress, new LinearLayout.LayoutParams(-1, ui.dp(8)));
        printerValues = ui.row(printer);
        nozzle = metric(printerValues, "Nozzle");
        bed = metric(printerValues, "Bed");
        thermal = ui.card(page, "Thermal camera");
        thermalState = ui.label(thermal, "", 14, ui.muted, false);
        thermalValues = ui.row(thermal);
        center = metric(thermalValues, "Center");
        peak = metric(thermalValues, "Maximum");
        cameraNote = A11y.polite(ui.label(thermal, "", 14, ui.muted, false));
        add = ui.button(thermal, "Add thermal camera", this::addCamera, true);
        LinearLayout options = ui.card(page, "Connection");
        ui.label(options, endpoint, 14, ui.muted, false);
        history = ui.button(options, "Recent readings", () -> startActivity(new Intent(this, CompanionHistoryActivity.class)), false);
        historyHint = ui.label(options, "To see recent readings, start the Pi service with --history.", 14, ui.muted, false);
        ui.button(options, "Forget companion", this::confirmForget, false).setTextColor(ui.error);
        unavailable("Checking connection…", false);
    }

    private TextView metric(LinearLayout row, String title) {
        LinearLayout column = new LinearLayout(this);
        column.setOrientation(LinearLayout.VERTICAL);
        row.addView(column, new LinearLayout.LayoutParams(0, -2, 1));
        ui.label(column, title, 13, ui.muted, false).setPadding(0, ui.dp(12), 0, 0);
        return ui.label(column, "—", 20, ui.ink, true);
    }

    private void clearExpiry() {
        handler.removeCallbacks(expireThermal);
        handler.removeCallbacks(expirePrinter);
    }

    // A slow or missing reply must not extend the previous sample's lifetime.
    private void hideExpiredFrame() {
        canAdd = false;
        thermalValues.setVisibility(View.GONE);
        add.setVisibility(View.GONE);
        cameraNote.setVisibility(View.GONE);
        thermalState.setText("Waiting for a fresh frame");
    }

    private void hideExpiredPrint() {
        printerValues.setVisibility(View.GONE);
        progress.setVisibility(View.GONE);
        printerState.setText("PRINTER");
        job.setText("Waiting for fresh data");
    }

    void unavailable(String message, boolean failed) {
        history.setVisibility(View.GONE);
        historyHint.setVisibility(View.GONE);
        clearExpiry();
        canAdd = false;
        state.setTextColor(failed ? ui.error : ui.muted);
        state.setText(failed ? "Pi unavailable" : message);
        notice.setText(failed ? message + " Retrying automatically. Your normal printer controls are unchanged." : "");
        notice.setVisibility(failed ? View.VISIBLE : View.GONE);
        retry.setVisibility(failed ? View.VISIBLE : View.GONE);
        printer.setVisibility(View.GONE);
        thermal.setVisibility(View.GONE);
    }

    private static String temperature(JSONObject data, String field) {
        double value = data == null ? Double.NaN : data.optDouble(field, Double.NaN);
        return Double.isFinite(value) ? String.format(Locale.getDefault(), "%.1f °C", value) : "—";
    }

    private static String age(JSONObject data) {
        long ms = data.optLong("age_ms", -1);
        if (ms < 0) return "";
        if (ms < 1000) return " · just now";
        return " · " + (ms < 60000 ? ms / 1000 + " s" : ms / 60000 + " min") + " ago";
    }

    void render(JSONObject result) {
        clearExpiry();
        boolean demo = result.optBoolean("simulated", true);
        boolean historyAvailable = result.optBoolean("history_enabled", true);
        history.setVisibility(historyAvailable ? View.VISIBLE : View.GONE);
        historyHint.setVisibility(historyAvailable ? View.GONE : View.VISIBLE);
        state.setTextColor(ui.teal);
        state.setText(demo ? "Demo · simulated readings" : "Connected · read only");
        notice.setVisibility(View.GONE);
        retry.setVisibility(View.GONE);
        printer.setVisibility(View.VISIBLE);
        thermal.setVisibility(View.VISIBLE);
        JSONObject p = result.optJSONObject("printer");
        JSONObject t = result.optJSONObject("thermal");
        if (p == null) p = new JSONObject();
        if (t == null) t = new JSONObject();
        String ps = p.optString("state");
        JSONObject data = p.optJSONObject("status");
        boolean live = "live".equals(ps) && data != null;
        printerState.setText("PRINTER" + (live || "stale".equals(ps) ? age(p) : ""));
        printerValues.setVisibility(live ? View.VISIBLE : View.GONE);
        progress.setVisibility(View.GONE);
        if (live) {
            handler.postDelayed(expirePrinter, 45000 - p.optLong("age_ms"));
            JSONObject machine = data.optJSONObject("machine_status");
            JSONObject print = data.optJSONObject("print_status");
            boolean active = machine != null && machine.optInt("status") == 2;
            int percent = active ? machine.optInt("progress", -1) : -1;
            String title = StatusPresentation.state(data);
            if (percent >= 0 && percent <= 100) {
                title += "  " + percent + "%";
                progress.setProgress(percent);
                progress.setVisibility(View.VISIBLE);
            }
            if (active && print != null && print.optInt("total_layer") > 0 && print.optInt("current_layer", -1) >= 0)
                printerState.append(" · Layer " + print.optInt("current_layer") + " / " + print.optInt("total_layer"));
            job.setText(title);
            nozzle.setText(temperature(data.optJSONObject("extruder"), "temperature"));
            bed.setText(temperature(data.optJSONObject("heater_bed"), "temperature"));
        } else {
            switch (ps) {
                case "disabled": job.setText("Disabled on Pi"); break;
                case "connecting": job.setText("Connecting…"); break;
                case "rejected": job.setText("Connection rejected"); break;
                case "stale": job.setText("Waiting for fresh data"); break;
                default: job.setText("Disconnected");
            }
        }
        String ts = t.optString("state");
        boolean frames = "live".equals(ts);
        thermalValues.setVisibility(frames ? View.VISIBLE : View.GONE);
        if (frames) {
            handler.postDelayed(expireThermal, 5000 - t.optLong("age_ms"));
            thermalState.setText((demo ? "Simulated frame" : "Live") + age(t));
            center.setText(temperature(t, "center_c"));
            peak.setText(temperature(t, "maximum_c"));
        } else if ("stale".equals(ts)) thermalState.setText("Last frame" + age(t) + " · waiting for an update");
        else thermalState.setText("disabled".equals(ts) ? "Disabled on Pi" : "Waiting for the first frame");
        canAdd = frames && !demo && !added;
        add.setVisibility(canAdd ? View.VISIBLE : View.GONE);
        cameraNote.setVisibility(frames && !demo ? View.VISIBLE : View.GONE);
        if (added) cameraNote.setText("Available in Added cameras.");
        if (canAdd && cameraNote.length() == 0)
            cameraNote.setText("Add this stream to Added cameras to watch it alongside your print.");
    }

    private void addCamera() {
        if (!canAdd || base.isEmpty() || !started) return;
        List<ExtraCameras.Camera> cameras = ExtraCameras.list(this);
        String url = base + "/stream.mjpg";
        for (ExtraCameras.Camera c : cameras) {
            if (url.equals(ExtraCameras.url(this, c))) {
                added = true;
                canAdd = false;
                add.setVisibility(View.GONE);
                cameraNote.setText("Already in Added cameras as " + c.name + ".");
                return;
            }
        }
        if (cameras.size() >= 8) {
            cameraNote.setText("Remove a camera in Added cameras to make room.");
            return;
        }
        ExtraCameras.Camera camera = new ExtraCameras.Camera();
        camera.name = "Pi thermal";
        camera.user = "workshop";
        try {
            ExtraCameras.setSecrets(this, camera, url, password);
        } catch (Exception failure) {
            ExtraCameras.forget(this, camera);
            cameraNote.setText("Could not store the camera credentials.");
            return;
        }
        cameras.add(camera);
        getPreferences(MODE_PRIVATE).edit().putString(CAMERA_ID, camera.id).apply();
        ExtraCameras.save(this, cameras);
        added = true;
        canAdd = false;
        add.setVisibility(View.GONE);
        cameraNote.setText("Pi thermal added to Added cameras.");
    }

    private void confirmForget() {
        new AlertDialog.Builder(this).setTitle("Forget this Pi?")
            .setMessage("Remove the saved connection and any thermal camera added here. The Pi will keep running.")
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Forget", (dialog, which) -> forget()).show();
    }

    private void forget() {
        cancel();
        String id = getPreferences(MODE_PRIVATE).getString(CAMERA_ID, "");
        List<ExtraCameras.Camera> cameras = ExtraCameras.list(this);
        if (cameras.removeIf(c -> {
            if (!c.id.equals(id)) return false;
            String url = ExtraCameras.url(this, c);
            if (!url.isEmpty() && !url.equals(base + "/stream.mjpg")) return false;
            ExtraCameras.forget(this, c);
            return true;
        })) ExtraCameras.save(this, cameras);
        getPreferences(MODE_PRIVATE).edit().remove(CAMERA_ID).apply();
        CompanionClient.forget(this);
        base = password = "";
        setup();
    }
}
