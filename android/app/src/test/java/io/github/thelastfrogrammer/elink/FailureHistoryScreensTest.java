package io.github.thelastfrogrammer.elink;

import android.app.AlertDialog;
import android.content.ComponentName;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.os.Looper;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.TextView;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Assume;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;
import org.robolectric.shadows.ShadowAlertDialog;
import static org.junit.Assert.*;
import java.io.File;
import java.io.FileOutputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;

/** Print again and the history detail on the Files tab, and the viewer without a G-code copy, driven as a user would see them. */
@RunWith(RobolectricTestRunner.class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = 34, qualifiers = "w411dp-h891dp-xxhdpi")
public class FailureHistoryScreensTest {
    @Test public void piMonitorIsOptionalAndSearchOpensSetup() throws Exception {
        MainActivity a = rig("dark", 1).activity;
        render(a);
        Field field = MainActivity.class.getDeclaredField("navCompanion"); field.setAccessible(true);
        Object row = field.get(a);
        Field wrap = row.getClass().getDeclaredField("wrap"); wrap.setAccessible(true);
        assertEquals(View.GONE, ((View)wrap.get(row)).getVisibility());
        call(a, "goToFeature", new Class<?>[]{FeatureIndex.Feature.class}, FeatureIndex.byId("pi-companion"));
        assertEquals(CompanionActivity.class.getName(), org.robolectric.Shadows.shadowOf(a).getNextStartedActivity().getComponent().getClassName());
    }
    private static final String SERIAL = "F01PLA1234567890";
    private static final long BEGIN = 1_762_178_700L;

    private static JSONObject status(int state) throws Exception {
        return new JSONObject().put("machine_status", new JSONObject().put("status", state).put("sub_status", 0).put("progress", state == 2 ? 41 : 0))
            .put("print_status", new JSONObject().put("filename", "Benchy.gcode").put("current_layer", 87).put("total_layer", 212).put("remaining_time_sec", 4520))
            .put("extruder", new JSONObject().put("temperature", 24.5).put("target", 0)).put("heater_bed", new JSONObject().put("temperature", 23.9).put("target", 0))
            .put("ztemperature_sensor", new JSONObject().put("temperature", 24.0));
    }
    private static JSONObject history() throws Exception {
        JSONArray rows = new JSONArray()
            .put(new JSONObject().put("task_id", "old1").put("task_name", "Gone.gcode").put("begin_time", BEGIN - 90000).put("end_time", BEGIN - 86000).put("task_status", 2).put("time_lapse_video_status", 0))
            .put(new JSONObject().put("task_id", "t1").put("task_name", "Benchy.gcode").put("begin_time", BEGIN).put("end_time", BEGIN + 4800).put("task_status", 1).put("time_lapse_video_status", 1));
        return new JSONObject().put("history_task_list", rows);
    }
    private static JSONObject files() throws Exception {
        return new JSONObject().put("file_list", new JSONArray().put(new JSONObject().put("filename", "Benchy.gcode").put("size", 1234567).put("layer", 212))).put("total", 1);
    }

    /** A main screen watching the printer through the cloud with fresh data; `state` is the machine status (1 idle, 2 printing). */
    private static final class Rig { MainActivity activity; PrinterService service; }
    private Rig rig(String theme, int state) throws Exception {
        android.content.Context context = RuntimeEnvironment.getApplication();
        context.getSharedPreferences("workshop-settings", 0).edit().putInt("theme", theme.equals("dark") ? 2 : 1).putInt("page", 1).putBoolean("cloudControlUnderstood", true).commit();
        PrinterService service = Robolectric.setupService(PrinterService.class);
        ((org.robolectric.shadows.ShadowApplication) org.robolectric.shadow.api.Shadow.extract(context)).setComponentNameAndServiceForBindService(new ComponentName(context, PrinterService.class), service.onBind(null));
        MainActivity activity = Robolectric.buildActivity(MainActivity.class).setup().get();
        Field printer = MainActivity.class.getDeclaredField("printer"); printer.setAccessible(true); printer.set(activity, service);
        Thread.sleep(300); org.robolectric.shadows.ShadowLooper.idleMainLooper();
        long now = System.currentTimeMillis();
        service.cloudSignedIn = true; service.cloudSerial = SERIAL; service.cloudName = "Bedroom"; service.cloudModel = "Centauri Carbon 2";
        service.cloudOnline = 1; service.cloudCheckedAt = now; service.cloudReportedAt = now; service.cloudOnlineSignal = true; service.cloudStatus = status(state);
        service.filePage = files(); service.storage = "local"; service.filesAt = System.nanoTime(); service.history = history();
        Rig rig = new Rig(); rig.activity = activity; rig.service = service; return rig;
    }
    private static void call(Object target, String name, Class<?>[] types, Object... args) throws Exception { Method m = target.getClass().getDeclaredMethod(name, types); m.setAccessible(true); m.invoke(target, args); }
    private static void render(MainActivity activity) throws Exception { call(activity, "render", new Class<?>[0]); org.robolectric.shadows.ShadowLooper.idleMainLooper(); }
    private static void collect(View view, List<View> out) { out.add(view); if (view instanceof ViewGroup) for (int i = 0; i < ((ViewGroup) view).getChildCount(); i++) collect(((ViewGroup) view).getChildAt(i), out); }
    private static List<Button> buttons(View root, String text) { List<View> all = new ArrayList<>(); collect(root, all); List<Button> found = new ArrayList<>(); for (View v : all) if (v instanceof Button && text.contentEquals(((Button) v).getText())) found.add((Button) v); return found; }
    private static boolean hasText(View root, String text) { List<View> all = new ArrayList<>(); collect(root, all); for (View v : all) if (v instanceof TextView && ((TextView) v).getText().toString().contains(text)) return true; return false; }
    private JSONObject row(Rig rig, String id) throws Exception { JSONArray rows = rig.service.history.getJSONArray("history_task_list"); for (int i = 0; i < rows.length(); i++) if (rows.getJSONObject(i).getString("task_id").equals(id)) return rows.getJSONObject(i); throw new AssertionError(id); }
    private static void printAgain(MainActivity activity, JSONObject row) throws Exception { call(activity, "printAgain", new Class<?>[] {JSONObject.class}, row); org.robolectric.shadows.ShadowLooper.idleMainLooper(); }

    private static View item(MainActivity a, String name) throws Exception {
        Field field = MainActivity.class.getDeclaredField(name); field.setAccessible(true); return (View) field.get(a);
    }

    private static JobFilter filter(MainActivity activity, String field) throws Exception {
        Field f = MainActivity.class.getDeclaredField(field); f.setAccessible(true); return (JobFilter) f.get(activity);
    }
    private static void tab(MainActivity activity, int index) throws Exception {
        call(activity, "selectPage", new Class<?>[] {int.class}, index);
    }

    @Test public void orderKeepsOriginalFilesAndUnknownValuesLast() throws Exception {
        JSONObject one = new JSONObject("{filename:'z.gcode',size:12,layer:100,print_time:300}");
        JSONObject two = new JSONObject("{filename:'A.gcode',size:8192,layer:2,print_time:120}");
        JSONObject none = new JSONObject("{filename:'B.gcode'}");
        JSONArray page = new JSONArray().put(one).put(none).put(two);
        assertSame(two,MainActivity.filePageOrder(page,1).get(0));
        assertSame(one,MainActivity.filePageOrder(page,2).get(0));
        assertSame(two,MainActivity.filePageOrder(page,3).get(0));
        assertSame(one,MainActivity.filePageOrder(page,4).get(0));
        assertSame(two,MainActivity.filePageOrder(page,5).get(0));
        for (int order=3;order<=5;order++) assertSame(none,MainActivity.filePageOrder(page,order).get(2));
        assertSame(one,page.get(0));
        assertSame(none,page.get(1));
        assertSame(two,page.get(2));
    }

    @Test public void sortAndSearchOpenTheSelectedFile() throws Exception {
        Rig r = rig("light",1);
        r.service.filePage.getJSONArray("file_list").put(new JSONObject("{filename:'AAA.gcode',size:9876543,layer:333}"));
        tab(r.activity,2); render(r.activity);
        item(r.activity,"fileSort").performClick();
        AlertDialog sort = ShadowAlertDialog.getLatestAlertDialog();
        sort.getListView().performItemClick(null,3,3);
        render(r.activity);
        JobFilter search = filter(r.activity,"fileFilter");
        search.query.setText("333 layers");
        ViewGroup list = (ViewGroup)item(r.activity,"fileRows");
        ViewGroup entry = (ViewGroup)list.getChildAt(0);
        assertTrue(hasText(entry,"AAA.gcode"));
        assertEquals(View.VISIBLE,entry.getVisibility());
        assertEquals(View.GONE,list.getChildAt(1).getVisibility());
        entry.getChildAt(entry.getChildCount()-1).performClick();
        AlertDialog detail = ShadowAlertDialog.getLatestAlertDialog();
        assertTrue(hasText(detail.getWindow().getDecorView(),"AAA.gcode"));
        detail.dismiss(); r.activity.finish();
    }

    @Test public void trayChangesAndDryingRefreshWeights() throws Exception {
        Rig r = rig("dark",1);
        JSONObject canvas = new JSONObject("{canvas_list:[{canvas_id:0,connected:1,tray_list:[{tray_id:1,filament_type:'PLA',filament_color:'FF0000'}]}]}");
        r.service.canvas = canvas;
        SpoolStore store = SpoolStore.at(new File(r.activity.getFilesDir(),"spools.json"));
        SpoolStore.Spool spool = store.put(TrayPlan.trays(canvas).get(0),1000,75,System.currentTimeMillis());
        render(r.activity);
        assertTrue(hasText(item(r.activity,"trayStrip"),"75 g"));
        store.setLeft(spool.id,470,System.currentTimeMillis()); render(r.activity);
        assertTrue(hasText(item(r.activity,"trayStrip"),"470 g"));
        store.setDried(spool.id,System.currentTimeMillis(),System.currentTimeMillis()); render(r.activity);
        assertTrue(hasText(item(r.activity,"spoolList"),"dried today"));
        canvas.getJSONArray("canvas_list").getJSONObject(0).getJSONArray("tray_list").getJSONObject(0).put("filament_type","ABS");
        render(r.activity);
        assertFalse(hasText(item(r.activity,"trayStrip"),"470 g"));
        assertTrue(hasText(item(r.activity,"trayStrip"),"Check"));
        r.activity.finish();
    }

    @Test public void printShortcutReturnsToControlsAndBottomTabsResumeSection() throws Exception {
        Rig r = rig("dark", 2);
        MainActivity a = r.activity;
        tab(a,2);
        Field section = MainActivity.class.getDeclaredField("printerFilesSection");
        section.setAccessible(true);
        call(a,"openSection",new Class<?>[]{section.getType()},section.get(a));
        render(a);
        View strip = item(a,"runningStrip");
        assertEquals(View.VISIBLE,strip.getVisibility());
        assertTrue(hasText(strip,"41%"));
        assertTrue(hasText(strip,"left"));
        strip.performClick(); render(a);
        assertEquals(View.GONE,strip.getVisibility());
        Field opened = MainActivity.class.getDeclaredField("opened");
        opened.setAccessible(true);
        Field offsets = MainActivity.class.getDeclaredField("frontScroll");
        offsets.setAccessible(true);
        ((int[])offsets.get(a))[2] = 133;
        call(a,"visitTab",new Class<?>[]{int.class},2);
        assertEquals(133,((int[])offsets.get(a))[2]);
        assertSame(section.get(a),((Object[])opened.get(a))[2]);
        assertEquals(View.VISIBLE,strip.getVisibility());
        call(a,"visitTab",new Class<?>[]{int.class},2);
        assertNull(((Object[])opened.get(a))[2]);
        r.service.cloudCheckedAt -= 120000;
        r.service.cloudReportedAt -= 120000;
        render(a);
        assertFalse(hasText(strip,"left"));
        r.service.cloudStatus = status(1); render(a);
        assertEquals(View.GONE,strip.getVisibility());
        a.finish();
    }

    @Test public void favoriteButtonOnlySavesTheToolAndSurvivesReopening() throws Exception {
        Rig r = rig("light",1);
        MainActivity a = r.activity;
        tab(a,2);
        call(a,"featureDialog",new Class<?>[0]);
        android.app.AlertDialog dialog = org.robolectric.shadows.ShadowAlertDialog.getLatestAlertDialog();
        List<View> views = new ArrayList<>();
        collect(dialog.getWindow().getDecorView(),views);
        android.widget.ListView results = null;
        android.widget.EditText query = null;
        for (View v : views) {
            if (v instanceof android.widget.ListView) results = (android.widget.ListView)v;
            if (v instanceof android.widget.EditText) query = (android.widget.EditText)v;
        }
        assertNotNull(results); assertNotNull(query);
        query.setText("emergency stop");
        assertEquals(1,results.getCount());
        ViewGroup row = (ViewGroup)results.getAdapter().getView(0,null,results);
        row.getChildAt(1).performClick();
        assertTrue(dialog.isShowing());
        assertEquals("emergency",a.getSharedPreferences("workshop-settings",0).getString("favoriteTools",""));
        dialog.dismiss();
        call(a,"featureDialog",new Class<?>[]{boolean.class},true);
        dialog = org.robolectric.shadows.ShadowAlertDialog.getLatestAlertDialog();
        views.clear(); collect(dialog.getWindow().getDecorView(),views);
        for (View v : views) if (v instanceof android.widget.ListView) results = (android.widget.ListView)v;
        assertEquals(1,results.getCount());
        assertEquals("emergency",((FeatureIndex.Feature)results.getAdapter().getItem(0)).id);
        dialog.dismiss();
        a.finish();
    }

    @Test public void loadedFileAndHistoryFiltersPreserveTheRightActions() throws Exception {
        Rig r = rig("light", 1);
        r.service.filePage.getJSONArray("file_list").put(new JSONObject().put("filename","M6_WASHERS-1.gcode"));
        render(r.activity);
        JobFilter files = filter(r.activity, "fileFilter"), jobs = filter(r.activity, "historyFilter");
        ViewGroup items = (ViewGroup) item(r.activity, "fileRows");
        files.query.setText("washers m6");
        assertEquals(View.GONE, items.getChildAt(0).getVisibility());
        assertEquals(View.VISIBLE, items.getChildAt(1).getVisibility());
        assertTrue(hasText(items.getChildAt(1), "M6_WASHERS"));
        files.query.setText("no such file");
        assertEquals(View.GONE, items.getChildAt(1).getVisibility());
        files.query.setText("");
        assertEquals(View.VISIBLE, items.getChildAt(0).getVisibility());
        jobs.query.setText("completed benchy");
        ViewGroup rows = (ViewGroup) item(r.activity, "historyList");
        assertEquals(View.VISIBLE, rows.getChildAt(0).getVisibility());
        assertEquals(View.GONE, rows.getChildAt(1).getVisibility());
        assertTrue(buttons(rows.getChildAt(0), "Print again").get(0).isEnabled());
        assertTrue(hasText(item(r.activity,"quickPrinterJobs"), "Benchy"));
        jobs.query.setText("gone"); render(r.activity);
        assertEquals(View.GONE, rows.getChildAt(0).getVisibility());
        assertEquals(View.VISIBLE, rows.getChildAt(1).getVisibility());
        assertFalse(buttons(rows.getChildAt(1), "Print again").get(0).isEnabled());
        r.activity.finish();
    }

    @Test public void missingQuickSliceIsNeverSentOrSelected() throws Exception {
        Rig r = rig("dark", 1);
        File file = new File(SliceStore.directory(r.activity), "latest.gcode");
        try (FileOutputStream out = new FileOutputStream(file)) { out.write(65); }
        tab(r.activity, 2);
        ViewGroup items = (ViewGroup) item(r.activity, "quickSliceItems");
        assertTrue(hasText(items, "latest.gcode"));
        assertTrue(file.delete());
        items.getChildAt(0).performClick();
        assertTrue(r.service.feedback.contains("slice changed"));
        assertNull(r.service.selectedFile);
        assertFalse(r.service.importing);
        r.activity.finish();
    }

    @Test @Config(sdk = 34, qualifiers = "w340dp-h740dp-xhdpi")
    public void compactControlsPrecedeTallStatsAndDismissStaysDismissed() throws Exception {
        RuntimeEnvironment.setFontScale(1.35f);
        try {
            Rig r = rig("dark", 2); tab(r.activity, 0);
            r.service.feedback = CloudControl.CONTROL_DISCONNECTED; render(r.activity);
            ViewGroup hero = (ViewGroup) item(r.activity, "heroCard");
            View actions = item(r.activity, "printRow");
            assertTrue(hero.indexOfChild(actions) >= 0 && hero.indexOfChild(actions) < hero.indexOfChild(item(r.activity,"statsRow")));
            assertEquals(android.widget.LinearLayout.HORIZONTAL, ((android.widget.LinearLayout)actions).getOrientation());
            item(r.activity,"feedback").performClick();
            render(r.activity);
            assertEquals(View.GONE, item(r.activity,"commandHelp").getVisibility());
            assertEquals(View.GONE, item(r.activity,"feedback").getVisibility());
            r.activity.finish();
        } finally { RuntimeEnvironment.setFontScale(1f); }
    }

    @Test public void latestSliceOpensInspectionWithoutUploading() throws Exception {
        Rig r = rig("light", 1);
        File file = new File(SliceStore.directory(r.activity), "review.gcode");
        try (FileOutputStream out = new FileOutputStream(file)) { out.write("; sample\nG1 X10 Y20\n".getBytes(java.nio.charset.StandardCharsets.UTF_8)); }
        tab(r.activity, 2);
        ((ViewGroup)item(r.activity,"quickSliceItems")).getChildAt(0).performClick();
        assertTrue(r.service.importing || r.service.selectedFile != null);
        assertFalse(r.service.uploadsPending());
        assertEquals(View.VISIBLE, item(r.activity,"fileDetails").getVisibility());
        r.activity.finish();
    }

    @Test public void printerChangeDropsOldHistoryAndThumbnails() throws Exception {
        Rig r = rig("dark", 1);
        r.service.thumbnails.put("local/Benchy.gcode", "old");
        r.service.historyDetails.put("old", new JSONObject());
        r.service.cloudSettingsChanged();
        assertTrue(r.service.thumbnails.isEmpty());
        assertTrue(r.service.historyDetails.isEmpty());
        assertEquals(0, r.service.history.length());
        assertEquals(0, r.service.filePage.length());
        assertFalse(r.service.cloudFresh());
        r.activity.finish();
    }

    @Test public void statusCheckDistinguishesNewChecksFromNewReports() {
        MainActivity.StatusCheck check=new MainActivity.StatusCheck();
        assertEquals("",check.message(20,5,0));
        check.start(20,5,100);
        assertTrue(check.message(20,5,101).contains("Checking"));
        assertTrue(check.waiting);
        assertTrue(check.message(21,5,102).contains("No newer report"));
        assertFalse(check.waiting);
        assertEquals("New report received.",check.message(22,6,103));
        check.start(22,6,104);
        assertTrue(check.message(22,6,15104).contains("No update"));
        assertFalse(check.waiting);
        check.start(22,0,15105);
        assertTrue(check.message(23,0,15106).contains("unavailable"));
    }

    @Test public void failedAutomaticReadsBackOffAndPreserveAnUnknownCommand() throws Exception {
        Rig r=rig("dark",2);
        String notice="Pause · "+CloudControl.CONTROL_DISCONNECTED+" "+CloudControl.OUTCOME_UNKNOWN;
        r.service.feedback=notice;
        assertArrayEquals(new long[]{60000,120000,240000,300000,300000},
                new long[]{PrinterService.retryTraysAfter(1),PrinterService.retryTraysAfter(2),
                PrinterService.retryTraysAfter(3),PrinterService.retryTraysAfter(4),PrinterService.retryTraysAfter(99)});
        r.service.trayReadResult(false,"Disconnected");
        assertFalse(r.service.autoTraysAllowed());
        assertEquals(notice,r.service.feedback);
        r.service.trayReadResult(true,"");
        assertTrue(r.service.autoTraysAllowed());
        r.service.cloudOnline=0;
        assertFalse(r.service.autoTraysAllowed());
        assertFalse(r.service.canCheckControls());
        r.activity.finish();
    }

    @Test public void connectionSheetSeparatesStatusAndControlsAndGuardsPrinterSwitch() throws Exception {
        Rig r=rig("light",2);
        r.service.feedback="Pause · "+CloudControl.CONTROL_DISCONNECTED+" "+CloudControl.OUTCOME_UNKNOWN;
        render(r.activity);
        item(r.activity,"summary").performClick();
        AlertDialog panel=ShadowAlertDialog.getLatestAlertDialog();
        View view=panel.getWindow().getDecorView();
        assertTrue(hasText(view,"Printer status"));
        assertTrue(hasText(view,"On standby"));
        assertTrue(hasText(view,"Pause unconfirmed"));
        assertFalse(hasText(view,"RTM"));
        r.service.cloudOnline=0; render(r.activity);
        assertTrue(hasText(view,"Offline"));
        assertFalse(buttons(view,"Waiting for fresh status").get(0).isEnabled());
        r.service.cloudSerial="OTHER"; render(r.activity);
        assertFalse(panel.isShowing());
        r.activity.finish();
    }

    @Test public void routineFeedbackStaysOnItsTabAndUnknownCommandsRemainVisible() throws Exception {
        Rig r = rig("dark", 2);
        tab(r.activity, 0); r.service.feedback = "Ordinary receipt"; render(r.activity);
        assertEquals(View.VISIBLE, item(r.activity,"feedback").getVisibility());
        tab(r.activity, 2);
        assertEquals(View.GONE, item(r.activity,"feedback").getVisibility());
        r.service.feedback = CloudControl.OUTCOME_UNKNOWN; render(r.activity); tab(r.activity, 1);
        assertEquals(View.VISIBLE, item(r.activity,"feedback").getVisibility());
        assertEquals(View.VISIBLE, item(r.activity,"commandHelp").getVisibility());
        assertTrue(hasText(item(r.activity,"machineJob"), "Benchy"));
        item(r.activity,"feedback").performClick();
        assertEquals(View.GONE, item(r.activity,"commandHelp").getVisibility());
        r.activity.finish();
    }

    @Test public void finishedJobsIgnoreOldEstimatesAndNewJobsRecover() throws Exception {
        Rig r=rig("light",2);
        tab(r.activity,0);
        JSONObject machine=r.service.cloudStatus.getJSONObject("machine_status");
        View remaining=(View)item(r.activity,"statRemaining").getParent();
        for (int terminal:new int[]{2077,2504}) {
            machine.put("sub_status",terminal);
            render(r.activity);
            assertEquals(View.GONE,remaining.getVisibility());
            assertEquals(View.GONE,item(r.activity,"doneText").getVisibility());
            if (terminal==2077) assertEquals(View.GONE,((View)item(r.activity,"statLayer").getParent()).getVisibility());
            machine.put("sub_status",2075);
            render(r.activity);
            assertEquals(View.VISIBLE,remaining.getVisibility());
            assertEquals(View.VISIBLE,item(r.activity,"doneText").getVisibility());
            assertEquals(View.VISIBLE,item(r.activity,"statsRow").getVisibility());
        }
        r.activity.finish();
    }

    @Test public void progressTracksTheJobAndYieldsToActualThumbnails() throws Exception {
        Rig r=rig("dark",2);
        tab(r.activity,0);
        for (int value:new int[]{0,41,100}) {
            r.service.cloudStatus.getJSONObject("machine_status").put("progress",value);
            render(r.activity);
            assertEquals(View.VISIBLE,item(r.activity,"dialFrame").getVisibility());
            assertEquals(value+"%",((TextView)item(r.activity,"dialValue")).getText().toString());
            assertEquals(View.GONE,item(r.activity,"jobBar").getVisibility());
        }
        Bitmap example=Bitmap.createBitmap(24,24,Bitmap.Config.ARGB_8888);
        example.eraseColor(0xffab5800);
        java.io.ByteArrayOutputStream bytes=new java.io.ByteArrayOutputStream();
        example.compress(Bitmap.CompressFormat.PNG,100,bytes);
        r.service.thumbnails.put("local/Benchy.gcode",android.util.Base64.encodeToString(bytes.toByteArray(),android.util.Base64.NO_WRAP));
        render(r.activity);
        assertEquals(View.VISIBLE,item(r.activity,"jobThumb").getVisibility());
        assertEquals(View.GONE,item(r.activity,"dialFrame").getVisibility());
        assertEquals(View.VISIBLE,item(r.activity,"jobBar").getVisibility());
        r.service.cloudStatus=status(1); render(r.activity);
        assertEquals(View.GONE,item(r.activity,"dialFrame").getVisibility());
        assertEquals(View.GONE,item(r.activity,"jobBar").getVisibility());
        assertEquals(View.GONE,item(r.activity,"jobThumb").getVisibility());
        r.activity.finish();
    }

    @Test public void printActionsStayAboveMediaAndStaleStatusDropsTheFinishTime() throws Exception {
        Rig rig = rig("dark", 2);
        rig.service.cloudStatus.put("led", new JSONObject().put("status", 1));
        rig.service.feedback = "Check printer status";
        MainActivity a = rig.activity;
        render(a);
        ViewGroup hero = (ViewGroup) item(a, "heroCard");
        int controls = hero.indexOfChild(item(a, "printRow"));
        assertTrue(controls > hero.indexOfChild(item(a, "statsRow")));
        assertTrue(controls < hero.indexOfChild(item(a, "monitorCamera")));
        assertTrue(controls < hero.indexOfChild(item(a, "fileSource")));
        TextView banner = (TextView) item(a, "feedback");
        assertNotNull(banner.getCompoundDrawablesRelative()[2]);
        banner.performClick(); render(a);
        assertEquals(View.GONE, banner.getVisibility());
        rig.service.cloudCheckedAt -= 120000;
        render(a);
        assertEquals(View.VISIBLE, item(a, "printLight").getVisibility());
        assertFalse(item(a, "printLight").isEnabled());
        assertEquals(View.GONE, item(a, "doneText").getVisibility());
        a.finish();
    }

    @Test public void bedMeshOpensWhileCloudLevelingDisablesMotion() throws Exception {
        Rig rig = rig("dark", 5);
        rig.service.cloudStatus.getJSONObject("machine_status").put("sub_status", BedMesh.PROBING);
        render(rig.activity);
        assertEquals(View.VISIBLE, item(rig.activity, "meshProgress").getVisibility());
        assertTrue(item(rig.activity, "meshProgress").isEnabled());
        Field field = MainActivity.class.getDeclaredField("upkeepCard"); field.setAccessible(true);
        View card = (View) field.get(rig.activity);
        Button mesh = buttons(card, "Bed mesh…").get(0);
        Button motion = buttons(card, "Auto-level bed").get(0);
        assertTrue(mesh.isEnabled() && mesh.getVisibility() == View.VISIBLE && mesh.getParent() == card);
        assertFalse(motion.isEnabled());
        mesh.performClick();
        Intent intent = org.robolectric.Shadows.shadowOf(rig.activity).getNextStartedActivity();
        assertEquals(BedMeshActivity.class.getName(), intent.getComponent().getClassName());
    }

    @Test public void printAgainIsOnlyEnabledForAFileTheListingHolds() throws Exception {
        Rig rig = rig("light", 1); render(rig.activity);
        Field list = MainActivity.class.getDeclaredField("historyList"); list.setAccessible(true); View historyList = (View) list.get(rig.activity);
        List<Button> again = buttons(historyList, "Print again");
        assertEquals(2, again.size());
        assertTrue("Benchy.gcode is listed (newest entry first)", again.get(0).isEnabled());
        assertFalse("Gone.gcode is not", again.get(1).isEnabled());
        assertTrue(hasText(historyList, "This file is no longer on the printer."));
        rig.service.filesAt = System.nanoTime() - 10L * 60_000_000_000L; render(rig.activity);
        assertEquals("a stale listing offers a refresh", 2, buttons(historyList, "Refresh files first").size());
    }

    @Test public void printAgainOpensTheNormalPrintSetupWhenEverythingChecksOut() throws Exception {
        Rig rig = rig("light", 1);
        printAgain(rig.activity, row(rig, "t1"));
        AlertDialog dialog = ShadowAlertDialog.getLatestAlertDialog();
        assertNotNull(dialog); assertTrue(dialog.isShowing());
        assertTrue(hasText(dialog.getWindow().getDecorView(), "Check the build plate, material and sliced printer profile before starting."));
        assertNull("nothing is started by opening it", rig.service.feedback.contains("Sending") ? "sent" : null);
    }

    private void assertRefused(Rig rig, String reason) throws Exception {
        ShadowAlertDialog.reset();
        printAgain(rig.activity, row(rig, "t1"));
        AlertDialog dialog = ShadowAlertDialog.getLatestAlertDialog();
        assertTrue("Print setup must not open: " + (dialog == null ? "" : dialog.getWindow().getDecorView()), dialog == null || !dialog.isShowing());
        assertTrue(rig.service.feedback, rig.service.feedback.contains(reason));
    }
    @Test public void printAgainIsRefusedWhileThePrinterIsNotIdle() throws Exception {
        assertRefused(rig("light", 2), "wait for the printer to be idle");
    }
    @Test public void printAgainIsRefusedWhileAFileTransferRuns() throws Exception {
        Rig rig = rig("light", 1); rig.service.importing = true;
        assertRefused(rig, "Wait for it to finish before starting a print");
    }
    @Test public void printAgainIsRefusedWithoutFreshStatus() throws Exception {
        Rig rig = rig("light", 1); rig.service.cloudCheckedAt = System.currentTimeMillis() - 5 * 60_000;
        assertRefused(rig, "Refresh status and files");
    }
    @Test public void printAgainForAFileThatIsGoneSaysSoAndOpensNothing() throws Exception {
        Rig rig = rig("light", 1);
        ShadowAlertDialog.reset();
        printAgain(rig.activity, row(rig, "old1"));
        AlertDialog dialog = ShadowAlertDialog.getLatestAlertDialog();
        assertTrue(dialog == null || !dialog.isShowing());
        assertEquals("This file is no longer on the printer.", rig.service.feedback);
    }

    // ---- screenshots (opt-in) ----
    private static void shoot(View root, int width, int height, File file) throws Exception {
        root.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.AT_MOST));
        root.layout(0, 0, width, root.getMeasuredHeight());
        Bitmap bitmap = Bitmap.createBitmap(width, Math.max(1, root.getMeasuredHeight()), Bitmap.Config.ARGB_8888);
        root.draw(new Canvas(bitmap));
        file.getParentFile().mkdirs();
        try (FileOutputStream stream = new FileOutputStream(file)) { bitmap.compress(Bitmap.CompressFormat.PNG, 100, stream); }
    }
    @Test public void renderTheHistoryList() throws Exception {
        String out = System.getProperty("screenshots", ""); Assume.assumeFalse("Screenshots are opt-in", out.isEmpty());
        for (String theme : new String[] {"light", "dark"}) {
            Rig rig = rig(theme, 1); render(rig.activity);
            Field list = MainActivity.class.getDeclaredField("historyList"); list.setAccessible(true);
            shoot((View) ((View) list.get(rig.activity)).getParent(), 1080, 2400, new File(out, "history-list-" + theme + ".png"));
        }
    }
    @Test public void renderTheHistoryDetail() throws Exception {
        String out = System.getProperty("screenshots", ""); Assume.assumeFalse("Screenshots are opt-in", out.isEmpty());
        for (String theme : new String[] {"light", "dark"}) {
            Rig rig = rig(theme, 1);
            // A made-up detail answer (its real layout is unknown) and a small picture, so every part of the dialog shows.
            rig.service.historyDetails.put("t1", new JSONObject("{\"error_code\":0,\"total_layer\":212,\"nozzle_diameter\":0.4,\"plate_type\":\"Smooth Build Plate (Side B)\","
                + "\"filament_list\":[{\"tray\":\"A1\",\"type\":\"PLA\",\"weight_g\":23.97},{\"tray\":\"A2\",\"type\":\"PETG\",\"weight_g\":4.2}]}"));
            Bitmap picture = Bitmap.createBitmap(160, 160, Bitmap.Config.ARGB_8888); picture.eraseColor(theme.equals("dark") ? 0xff3d8b82 : 0xff7fc7bd);
            java.io.ByteArrayOutputStream png = new java.io.ByteArrayOutputStream(); picture.compress(Bitmap.CompressFormat.PNG, 100, png);
            rig.service.thumbnails.put("local/Benchy.gcode", android.util.Base64.encodeToString(png.toByteArray(), android.util.Base64.NO_WRAP));
            call(rig.activity, "historyDetail", new Class<?>[] {JSONObject.class}, row(rig, "t1"));
            org.robolectric.shadows.ShadowLooper.idleMainLooper();
            AlertDialog dialog = ShadowAlertDialog.getLatestAlertDialog();
            assertTrue(hasText(dialog.getWindow().getDecorView(), "Smooth Build Plate (Side B)"));
            assertTrue(hasText(dialog.getWindow().getDecorView(), "Tray A1 · Type PLA · Weight g 23.97"));
            assertEquals("Print again is offered inside the detail", 1, buttons(dialog.getWindow().getDecorView(), "Print again").size());
            shoot(dialog.getWindow().getDecorView(), 1000, 2400, new File(out, "history-detail-" + theme + ".png"));
        }
    }

    // ---- the viewer without the file ----
    private GcodeViewerActivity viewer(String theme) throws Exception {
        android.content.Context context = RuntimeEnvironment.getApplication();
        context.getSharedPreferences("workshop-settings", 0).edit().putInt("theme", theme.equals("dark") ? 2 : 1).commit();
        PrinterService service = Robolectric.setupService(PrinterService.class);
        ((org.robolectric.shadows.ShadowApplication) org.robolectric.shadow.api.Shadow.extract(context)).setComponentNameAndServiceForBindService(new ComponentName(context, PrinterService.class), service.onBind(null));
        Intent intent = new Intent(context, GcodeViewerActivity.class).putExtra(GcodeViewerActivity.EXTRA_FOLLOW, true);
        GcodeViewerActivity activity = Robolectric.buildActivity(GcodeViewerActivity.class, intent).setup().get();
        Thread.sleep(300); org.robolectric.shadows.ShadowLooper.idleMainLooper();
        long now = System.currentTimeMillis();
        service.cloudSignedIn = true; service.cloudSerial = SERIAL; service.cloudOnline = 1; service.cloudCheckedAt = now; service.cloudReportedAt = now; service.cloudOnlineSignal = true;
        service.cloudStatus = status(2);
        call(service, "record", new Class<?>[] {JSONObject.class, String.class, String.class}, service.cloudStatus, "cloud", "Test printer");
        activity.changed();
        Field worker = GcodeViewerActivity.class.getDeclaredField("worker"); worker.setAccessible(true);
        ((java.util.concurrent.ExecutorService) worker.get(activity)).submit(() -> { }).get(10, java.util.concurrent.TimeUnit.SECONDS);
        org.robolectric.shadows.ShadowLooper.idleMainLooper();
        return activity;
    }
    @Test public void withoutAChosenCopyTheViewerShowsProgressAndTheThreeRecoveryActions() throws Exception {
        GcodeViewerActivity activity = viewer("light");
        View root = activity.getWindow().getDecorView();
        Field status = GcodeViewerActivity.class.getDeclaredField("status"); status.setAccessible(true);
        assertEquals("41% · layer 87 of 212 · 1h 15m left", ((TextView) status.get(activity)).getText().toString());
        assertTrue(hasText(root, StatusPresentation.NO_FILE_LINE));
        assertEquals(1, buttons(root, "Download from printer").size()); assertEquals(1, buttons(root, "Choose file…").size());
        assertEquals(1, buttons(root, "Kept copies…").size());
        assertFalse("the port-80 story is not the main message", hasText(root, "port 80"));
    }
    @Test public void renderTheViewerWithoutAFile() throws Exception {
        String out = System.getProperty("screenshots", ""); Assume.assumeFalse("Screenshots are opt-in", out.isEmpty());
        for (String theme : new String[] {"light", "dark"}) {
            GcodeViewerActivity activity = viewer(theme);
            View root = activity.getWindow().getDecorView();
            int width = 1080, height = 2340;
            root.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY));
            root.layout(0, 0, width, height);
            Bitmap bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888); root.draw(new Canvas(bitmap));
            File file = new File(out, "viewer-nofile-" + theme + ".png"); file.getParentFile().mkdirs();
            try (FileOutputStream stream = new FileOutputStream(file)) { bitmap.compress(Bitmap.CompressFormat.PNG, 100, stream); }
        }
    }
}
