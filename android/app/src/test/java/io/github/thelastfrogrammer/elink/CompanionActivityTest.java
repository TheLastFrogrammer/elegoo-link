package io.github.thelastfrogrammer.elink;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.text.InputType;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.TextView;

import org.json.JSONObject;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;

import java.io.File;
import java.io.FileOutputStream;

import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = 34, qualifiers = "w411dp-h891dp-notnight-xxhdpi")
public class CompanionActivityTest {
    private static final String PI = "http://192.168.1.42:8765";
    private CompanionActivity activity;

    private void open(int theme) {
        RuntimeEnvironment.getApplication().getSharedPreferences("workshop-settings", 0)
            .edit().putInt("theme", theme).apply();
        activity = Robolectric.buildActivity(CompanionActivity.class).setup().get();
    }

    private View find(View v, String part) {
        if (v.getVisibility() != View.VISIBLE) return null;
        if (v instanceof TextView) {
            TextView label = (TextView) v;
            if (label.getText().toString().contains(part) ||
                (label.getHint() != null && label.getHint().toString().contains(part))) return v;
        }
        if (v instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) v;
            for (int i = 0; i < group.getChildCount(); i++) {
                View match = find(group.getChildAt(i), part);
                if (match != null) return match;
            }
        }
        return null;
    }

    private View visible(String text) { return find(activity.getWindow().getDecorView(), text); }

    private static JSONObject sample(boolean demo) throws Exception {
        JSONObject status = new JSONObject()
            .put("machine_status", new JSONObject().put("status", 2).put("sub_status", 2075).put("progress", 37))
            .put("print_status", new JSONObject().put("current_layer", 42).put("total_layer", 112))
            .put("extruder", new JSONObject().put("temperature", 214.8))
            .put("heater_bed", new JSONObject().put("temperature", 59.9));
        return new JSONObject().put("version", 1).put("simulated", demo)
            .put("printer", new JSONObject().put("state", "live").put("age_ms", 1100).put("status", status))
            .put("thermal", new JSONObject().put("state", "live").put("frame", 10).put("age_ms", 80)
                .put("center_c", 33.5).put("maximum_c", 72.8));
    }

    @Test public void invalidAddressDoesNotSaveOrExposeReadings() throws Exception {
        open(1);
        assertNull(visible("Recent readings"));
        shot("setup", 1080, 2340);
        EditText password = (EditText) visible("16 characters");
        assertFalse(password.isSaveEnabled());
        assertEquals(InputType.TYPE_TEXT_VARIATION_PASSWORD, password.getInputType() & InputType.TYPE_MASK_VARIATION);
        ((EditText) visible("192.168.1.42")).setText("https://example.com/");
        visible("Test and save").performClick();
        assertNotNull(visible("IPv4"));
        assertEquals("", CompanionClient.savedBase(activity));
        assertTrue(ExtraCameras.list(activity).isEmpty());
    }

    @Test public void liveToStaleToOfflineHidesObsoleteDataAndStreamAction() throws Exception {
        open(2);
        activity.dashboard(PI);
        JSONObject data = sample(false);
        activity.render(data);
        assertNotNull(visible("37%"));
        assertNotNull(visible("Layer 42 / 112"));
        assertNotNull(visible("214"));
        assertNotNull(visible("72"));
        assertNotNull(visible("Add thermal camera"));
        assertNotNull(visible("Recent readings"));
        shot("live", 1080, 2340);
        activity.render(data.put("history_enabled", false));
        assertNull(visible("Recent readings"));
        assertNotNull(visible("--history"));
        data.put("history_enabled", true);
        data.getJSONObject("printer").put("state", "stale");
        data.getJSONObject("thermal").put("state", "stale");
        activity.render(data);
        assertNull(visible("37%"));
        assertNull(visible("214"));
        assertNull(visible("72"));
        assertNull(visible("Add thermal camera"));
        assertNotNull(visible("Waiting for fresh data"));
        data.getJSONObject("thermal").put("state", "disabled");
        activity.render(data);
        assertNotNull(visible("Disabled on Pi"));
        activity.unavailable("Cannot reach the companion. Check its service, Wi-Fi or VPN.", true);
        assertNull(visible("Thermal camera"));
        assertNotNull(visible("Try again"));
        assertNotNull(visible("Forget companion"));
        shot("offline", 1080, 2340);
    }

    @Test public void unrefreshedChannelsExpireIndependently() throws Exception {
        open(2);
        activity.dashboard(PI);
        activity.render(sample(false));
        org.robolectric.shadows.ShadowLooper.idleMainLooper(5, java.util.concurrent.TimeUnit.SECONDS);
        assertNull(visible("Add thermal camera"));
        assertNull(visible("72"));
        assertNotNull(visible("37%"));
        org.robolectric.shadows.ShadowLooper.idleMainLooper(40, java.util.concurrent.TimeUnit.SECONDS);
        assertNull(visible("37%"));
    }

    @Test public void demoNeverOffersToAddSimulatedStream() throws Exception {
        open(1);
        activity.dashboard(PI);
        activity.render(sample(true));
        assertNotNull(visible("simulated readings"));
        assertNull(visible("Add thermal camera"));
        shot("demo", 1080, 2340);
    }

    @Test @Config(sdk = 34, qualifiers = "w340dp-h740dp-notnight-xhdpi")
    public void compactWithLargeText() throws Exception {
        RuntimeEnvironment.setFontScale(1.35f);
        try {
            open(2);
            activity.dashboard(PI);
            activity.render(sample(false));
            assertNotNull(visible("Printing"));
            shot("compact", 680, 1480);
        } finally { RuntimeEnvironment.setFontScale(1f); }
    }

    private void shot(String name, int w, int h) throws Exception {
        String dir = System.getProperty("screenshots", "");
        if (dir.isEmpty()) dir = System.getenv("WORKSHOP_SCREEN_DIR");
        if (dir == null || dir.isEmpty()) return;
        View root = activity.getWindow().getDecorView();
        root.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY));
        root.layout(0, 0, w, h);
        Bitmap bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        root.draw(new Canvas(bitmap));
        File file = new File(dir, "companion-" + name + ".png");
        file.getParentFile().mkdirs();
        try (FileOutputStream out = new FileOutputStream(file)) {
            assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, out));
        } finally { bitmap.recycle(); }
    }
}
