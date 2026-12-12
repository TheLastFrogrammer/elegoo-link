package io.github.thelastfrogrammer.elink;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.view.View;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;
import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = 34, qualifiers = "w411dp-h891dp-xxhdpi")
public class CompanionHistoryTest {
    private JSONObject fixture(int n) throws Exception {
        JSONArray samples = new JSONArray();
        for (int i = 0; i < n; i++) {
            double heat = 1 - Math.exp(-i / 28.0);
            JSONObject row = new JSONObject().put("at_ms", 1780000000000L + 5000L*i)
                .put("nozzle_c", 23 + 189*heat + 2*Math.sin(i/4.0)).put("bed_c", 23 + 37*heat)
                .put("layer", i/8).put("progress", i/6);
            if (i < 105 || i > 116) row.put("maximum_c", 24 + 48*heat + Math.sin(i/2.0))
                .put("center_c", 23 + 25*heat + 2*Math.sin(i/9.0));
            samples.put(row);
        }
        return new JSONObject().put("version", 1).put("simulated", true).put("interval_s", 5).put("samples", samples);
    }

    @Test public void gapsAndZeroAreDistinct() throws Exception {
        JSONObject data = fixture(3);
        data.getJSONArray("samples").getJSONObject(2).put("at_ms", 1780000020000L).put("center_c", JSONObject.NULL);
        CompanionHistoryActivity.Snapshot snap = new CompanionHistoryActivity.Snapshot(data);
        assertTrue(snap.demo);
        assertArrayEquals(new double[]{0,5,10,20},snap.seconds,0);
        assertEquals(0, snap.values[5][0], 0);
        assertTrue(Double.isNaN(snap.values[0][2]));
        assertTrue(Double.isNaN(snap.values[1][3]));
        assertEquals(720, new CompanionHistoryActivity.Snapshot(fixture(720)).seconds.length);
    }
    @Test(expected=IOException.class) public void oversize() throws Exception {
        new CompanionHistoryActivity.Snapshot(fixture(721));
    }
    @Test(expected=IOException.class) public void reversedTime() throws Exception {
        JSONObject data = fixture(2);
        data.getJSONArray("samples").getJSONObject(1).put("at_ms",1);
        new CompanionHistoryActivity.Snapshot(data);
    }
    @Test public void drawHistory() throws Exception {
        RuntimeEnvironment.getApplication().getSharedPreferences("workshop-settings",0).edit().putInt("theme",2).apply();
        CompanionHistoryActivity a = Robolectric.buildActivity(CompanionHistoryActivity.class).setup().get();
        a.display(new CompanionHistoryActivity.Snapshot(fixture(240)));
        View v = a.getWindow().getDecorView();
        v.measure(View.MeasureSpec.makeMeasureSpec(1080,View.MeasureSpec.EXACTLY),View.MeasureSpec.makeMeasureSpec(2340,View.MeasureSpec.EXACTLY));
        v.layout(0,0,1080,2340);
        Bitmap b = Bitmap.createBitmap(1080,2340,Bitmap.Config.ARGB_8888);
        v.draw(new Canvas(b));
        String out = System.getenv("WORKSHOP_SCREEN_DIR");
        if (out != null) {
            new File(out).mkdirs();
            try (FileOutputStream stream = new FileOutputStream(new File(out,"companion-history.png"))) {
                assertTrue(b.compress(Bitmap.CompressFormat.PNG,100,stream));
            }
        }
        b.recycle();
    }
}
