package io.github.thelastfrogrammer.elink;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.view.View;
import org.json.JSONObject;
import org.junit.Assume;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;
import java.io.File;
import java.io.FileOutputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;

/** Opt-in: renders the main screen with sample data to PNGs. Run with -Dscreenshots=/path/to/dir. */
@RunWith(RobolectricTestRunner.class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = 34, qualifiers = "w411dp-h891dp-xxhdpi")
public class ScreenshotTest {
    private static JSONObject printing() throws Exception {
        return new JSONObject()
            .put("machine_status", new JSONObject().put("status", 2).put("sub_status", 2075).put("progress", 41))
            .put("print_status", new JSONObject().put("filename", "Benchy_PLA_0.2mm.gcode").put("current_layer", 87).put("total_layer", 212).put("remaining_time_sec", 4520))
            .put("extruder", new JSONObject().put("temperature", 219.6).put("target", 220))
            .put("heater_bed", new JSONObject().put("temperature", 59.8).put("target", 60))
            .put("ztemperature_sensor", new JSONObject().put("temperature", 31.0));
    }

    /** A simulated two-hour print: heat-up, part fan on after the first layers, chamber slowly warming. */
    @Test public void renderRecording() throws Exception {
        String out = System.getProperty("screenshots", "");
        Assume.assumeFalse("Screenshots are opt-in", out.isEmpty());
        android.content.Context context = org.robolectric.RuntimeEnvironment.getApplication();
        for (String theme : new String[] {"light", "dark"}) {
            // The Charts part open (it is closed until opened once), for the finger on the temperature chart below.
            context.getSharedPreferences("workshop-settings", 0).edit().putInt("theme", theme.equals("dark") ? 2 : 1).putBoolean(PageSection.KEY + "recording.charts", true).commit();
            File dir = new File(context.getFilesDir(), "recordings-" + theme);
            PrintRecorder recorder = new PrintRecorder(dir);
            long start = 1_760_000_000_000L;
            for (int minute = 0; minute <= 120; minute++) {
                double heat = Math.min(1, minute / 6.0);
                int layer = minute < 6 ? 0 : Math.min(212, (int) ((minute - 6) * 1.9));
                int sub = minute == 120 ? 2077 : 2075;
                JSONObject status = new JSONObject()
                    .put("machine_status", new JSONObject().put("status", 2).put("sub_status", sub).put("progress", minute < 6 ? 0 : Math.min(100, (minute - 6) * 100 / 114)))
                    .put("print_status", new JSONObject().put("filename", "Benchy_PLA_0.2mm.gcode").put("uuid", "u1").put("current_layer", layer).put("total_layer", 212).put("remaining_time_sec", (120 - minute) * 60))
                    .put("extruder", new JSONObject().put("temperature", 25 + 195 * heat + (minute > 6 ? Math.sin(minute) * 0.8 : 0)).put("target", 220))
                    .put("heater_bed", new JSONObject().put("temperature", 25 + 35 * Math.min(1, minute / 4.0)).put("target", 60))
                    .put("ztemperature_sensor", new JSONObject().put("temperature", 26 + 9 * (1 - Math.exp(-minute / 40.0))))
                    .put("fans", new JSONObject().put("fan", new JSONObject().put("speed", minute < 9 ? 0 : 255)).put("aux_fan", new JSONObject().put("speed", minute < 9 ? 0 : 89)).put("box_fan", new JSONObject().put("speed", 51)));
                recorder.update(start + minute * 60_000L, status, minute % 3 == 0 ? "cloud" : "local", "Bedroom");
            }
            PrintRecorder.Recording recording = recorder.list().get(0);
            android.content.Intent intent = new android.content.Intent(context, RecordingsActivity.class).putExtra(RecordingsActivity.EXTRA_META, recording.meta.getAbsolutePath());
            RecordingsActivity activity = Robolectric.buildActivity(RecordingsActivity.class, intent).setup().get();
            View root = activity.getWindow().getDecorView();
            int width = 1080, height = 3300;
            root.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY));
            root.layout(0, 0, width, height);
            // Simulate a finger on the temperature chart to show the crosshair readout.
            java.util.List<View> charts = new java.util.ArrayList<>(); collect(root, charts);
            if (charts.size() > 2) {
                View temperature = charts.get(2);
                temperature.onTouchEvent(android.view.MotionEvent.obtain(0, 0, android.view.MotionEvent.ACTION_DOWN, temperature.getWidth() * 0.35f, temperature.getHeight() / 2f, 0));
            }
            Bitmap bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
            root.draw(new Canvas(bitmap));
            File file = new File(out, "recording-" + theme + ".png"); file.getParentFile().mkdirs();
            try (FileOutputStream stream = new FileOutputStream(file)) { bitmap.compress(Bitmap.CompressFormat.PNG, 100, stream); }
        }
    }
    private static void collect(View view, java.util.List<View> charts) {
        if (view instanceof ChartView) charts.add(view);
        if (view instanceof android.view.ViewGroup) for (int i = 0; i < ((android.view.ViewGroup) view).getChildCount(); i++) collect(((android.view.ViewGroup) view).getChildAt(i), charts);
    }

    @Test public void renderScreens() throws Exception {
        renderTabs(1080, 2340, "");
    }
    @Test @Config(sdk = 34, qualifiers = "w340dp-h740dp-xhdpi")
    public void compactLargeType() throws Exception {
        org.robolectric.RuntimeEnvironment.setFontScale(1.35f);
        try { renderTabs(680, 1480, "compact-"); }
        finally { org.robolectric.RuntimeEnvironment.setFontScale(1f); }
    }
    private void renderTabs(int width, int height, String prefix) throws Exception {
        String out = System.getProperty("screenshots", "");
        if (out.isEmpty() && System.getenv("WORKSHOP_SCREEN_DIR") != null) out = System.getenv("WORKSHOP_SCREEN_DIR");
        Assume.assumeFalse("Screenshots are opt-in", out.isEmpty());
        for (String theme : new String[] {"light", "dark"}) {
            android.content.Context context = org.robolectric.RuntimeEnvironment.getApplication();
            context.getSharedPreferences("workshop-settings", 0).edit().putInt("theme", theme.equals("dark") ? 2 : 1).putInt("page", 0).putBoolean("cloudControlUnderstood", true).commit();
            PrinterService service = Robolectric.setupService(PrinterService.class);
            ((org.robolectric.shadows.ShadowApplication) org.robolectric.shadow.api.Shadow.extract(context)).setComponentNameAndServiceForBindService(
                new android.content.ComponentName(context, PrinterService.class), service.onBind(null));
            MainActivity activity = Robolectric.buildActivity(MainActivity.class).setup().get();
            Field printer = MainActivity.class.getDeclaredField("printer"); printer.setAccessible(true); printer.set(activity, service);
            // Let the service's own first cloud check (no account in this sandbox) finish, then show sample cloud data.
            Thread.sleep(500); org.robolectric.shadows.ShadowLooper.idleMainLooper();
            service.cloudSignedIn = true; service.cloudSerial = "F01ABC0000R818"; service.cloudName = "Bedroom"; service.cloudModel = "Centauri Carbon 2";
            service.cloudOnline = 1; service.cloudCheckedAt = System.currentTimeMillis() - 4000; service.cloudStatus = printing();
            service.cloudReportedAt = service.cloudCheckedAt; service.cloudOnlineSignal = true; service.cloudLiveOn = true;
            service.cloudStatus.put("led", new JSONObject().put("status", 1));
            service.feedback = theme.equals("dark") ? CloudControl.CONTROL_DISCONNECTED : "";
            service.history = new JSONObject("{history_task_list:[{task_name:'Clip_PETG.gcode',task_status:2,begin_time:1762170000,end_time:1762171200},{task_name:'M6_WASHERS-1.gcode',task_status:1,begin_time:1762180000,end_time:1762180780}]}");
            for (String name : new String[]{"Mount_PLA.gcode", "M6_WASHERS-1.gcode"}) {
                File slice = new File(SliceStore.directory(context), name);
                try (java.io.RandomAccessFile data = new java.io.RandomAccessFile(slice, "rw")) { data.setLength(150000); }
            }
            service.canvas = new org.json.JSONObject("{\"auto_refill\":true,\"active_canvas_id\":0,\"active_tray_id\":1,\"canvas_list\":[{\"canvas_id\":0,\"connected\":1,\"tray_list\":["
                + "{\"tray_id\":0,\"filament_type\":\"PLA\",\"filament_name\":\"PLA Matte\",\"filament_color\":\"#D02828\",\"min_nozzle_temp\":190,\"max_nozzle_temp\":230},"
                + "{\"tray_id\":1,\"filament_type\":\"PLA\",\"filament_name\":\"PLA\",\"filament_color\":\"#F0F0F0\",\"min_nozzle_temp\":190,\"max_nozzle_temp\":230},"
                + "{\"tray_id\":2,\"filament_type\":\"PETG\",\"filament_color\":\"#1E5AA8\",\"min_nozzle_temp\":230,\"max_nozzle_temp\":260},"
                + "{\"tray_id\":3,\"filament_type\":\"\",\"filament_color\":\"\"}]}]}");
            Method render = MainActivity.class.getDeclaredMethod("render"); render.setAccessible(true);
            Method page = MainActivity.class.getDeclaredMethod("selectPage", int.class); page.setAccessible(true);
            String priorNotice=service.feedback;
            page.invoke(activity,0);
            service.feedback="";
            render.invoke(activity);
            View screen=activity.getWindow().getDecorView();
            android.widget.ScrollView scrolling=(android.widget.ScrollView)fieldOf(activity,"mainScroll");
            screen.measure(View.MeasureSpec.makeMeasureSpec(width,View.MeasureSpec.EXACTLY),View.MeasureSpec.makeMeasureSpec(height,View.MeasureSpec.EXACTLY));
            screen.layout(0,0,width,height);
            screen.getViewTreeObserver().dispatchOnPreDraw();
            scrolling.scrollTo(0,0);
            draw(screen,width,height,new File(out,prefix+"live-"+theme+".png"));
            int[] before=new int[2],after=new int[2];
            ((View)fieldOf(activity,"stop")).getLocationInWindow(before);
            Field channel=PrinterService.class.getDeclaredField("cloudControl"); channel.setAccessible(true);
            Object original=channel.get(service);
            CloudControl lost=new CloudControl(()->{throw new java.io.IOException("offline");},()->null,
                (java.util.concurrent.ScheduledExecutorService)fieldOf(service,"cloudWorker"));
            Field reason=CloudControl.class.getDeclaredField("ended"); reason.setAccessible(true);
            reason.set(lost,CloudControl.CONTROL_DISCONNECTED);
            channel.set(service,lost);
            service.feedback="Pause · "+CloudControl.CONTROL_DISCONNECTED+" "+CloudControl.OUTCOME_UNKNOWN;
            render.invoke(activity);
            draw(screen,width,height,new File(out,prefix+"uncertain-"+theme+".png"));
            ((View)fieldOf(activity,"stop")).getLocationInWindow(after);
            org.junit.Assert.assertArrayEquals(before,after);
            android.widget.TextView badge=(android.widget.TextView)fieldOf(activity,"summary");
            float density=badge.getResources().getDisplayMetrics().density;
            org.junit.Assert.assertTrue(badge.getPaddingLeft()>=8*density);
            org.junit.Assert.assertTrue(badge.getHeight()>=48*density);
            service.trayReadResult(false,"No reply");
            Field api=PrinterService.class.getDeclaredField("cloudApi"); api.setAccessible(true);
            Object oldApi=api.get(service);
            api.set(service,new CloudApi(false,new CloudLogin.Account("id","test","test","test",0,0),"test",null));
            ((View)fieldOf(activity,"summary")).performClick();
            android.app.AlertDialog connectionPanel=org.robolectric.shadows.ShadowAlertDialog.getLatestAlertDialog();
            View sheet=connectionPanel.getWindow().getDecorView();
            draw(sheet,width,height,new File(out,prefix+"connection-"+theme+".png"));
            service.cloudOnline=0;
            service.cloudReportedAt=System.currentTimeMillis()-180000;
            render.invoke(activity);
            draw(sheet,width,height,new File(out,prefix+"offline-"+theme+".png"));
            connectionPanel.dismiss(); channel.set(service,original); service.cloudOnline=1; api.set(service,oldApi);
            service.cloudReportedAt=service.cloudCheckedAt; service.trayReadResult(true,"");
            service.feedback=priorNotice;
            org.robolectric.shadows.ShadowLooper.idleMainLooper();
            JSONObject machine=service.cloudStatus.getJSONObject("machine_status");
            machine.put("progress",100).put("sub_status",2077);
            render.invoke(activity);
            draw(screen,width,height,new File(out,prefix+"complete-"+theme+".png"));
            android.widget.TextView dial=(android.widget.TextView)fieldOf(activity,"dialValue");
            org.junit.Assert.assertEquals("100%",dial.getText().toString());
            org.junit.Assert.assertTrue(dial.getPaint().measureText("100%")<=dial.getWidth()+1);
            machine.put("progress",41).put("sub_status",2075);
            String[] names = {"print", "printer", "files", "history", "settings", "temps", "path", "finder"};
            for (int i = 0; i < names.length; i++) {
                page.invoke(activity, i < 5 ? i : 0); render.invoke(activity);
                if (i == 5 || i == 6) {
                    Field field = MainActivity.class.getDeclaredField("modes"); field.setAccessible(true);
                    android.widget.LinearLayout modes = (android.widget.LinearLayout)field.get(activity);
                    if (i == 5) {
                        service.recorder = new PrintRecorder(new File(context.getFilesDir(),"live-" + theme));
                        for (int m = 0; m < 30; m++) {
                            JSONObject sample = printing();
                            sample.getJSONObject("machine_status").put("progress",Math.round(41f*m/29));
                            sample.getJSONObject("print_status").put("current_layer",3*m);
                            sample.getJSONObject("extruder").put("temperature",Math.min(220,23+m*40));
                            sample.getJSONObject("heater_bed").put("temperature",Math.min(60,23+m*6));
                            service.recorder.update(1760000000000L+m*60000L,sample,"cloud","Bedroom");
                        }
                    }
                    View control = modes.getChildAt(i == 5 ? 2 : 1);
                    control.performClick();
                    Thread.sleep(300); org.robolectric.shadows.ShadowLooper.idleMainLooper();
                    org.junit.Assert.assertTrue(control.isSelected());
                    if (i == 6) {
                        Field panel = MainActivity.class.getDeclaredField("monitorFrame"); panel.setAccessible(true);
                        org.junit.Assert.assertEquals(View.GONE, ((View)panel.get(activity)).getVisibility());
                    }
                    if (i == 6) context.getSharedPreferences("workshop-settings",0).edit().remove("printPreview").commit();
                }
                View root = activity.getWindow().getDecorView();
                if (i == 7) {
                    context.getSharedPreferences("workshop-settings",0).edit().putString("favoriteTools","bedmesh,projects").commit();
                    Method finder = MainActivity.class.getDeclaredMethod("featureDialog");
                    finder.setAccessible(true); finder.invoke(activity);
                    root = org.robolectric.shadows.ShadowAlertDialog.getLatestAlertDialog().getWindow().getDecorView();
                }
                root.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY));
                root.layout(0, 0, width, height);
                Bitmap bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
                root.draw(new Canvas(bitmap));
                File file = new File(out, prefix + names[i] + "-" + theme + ".png"); file.getParentFile().mkdirs();
                try (FileOutputStream stream = new FileOutputStream(file)) { bitmap.compress(Bitmap.CompressFormat.PNG, 100, stream); }
            }
            detailShots(activity,service,out,prefix,theme,width,height);
        }
    }

    private static Object fieldOf(Object owner,String key) throws Exception {
        Field f = owner.getClass().getDeclaredField(key); f.setAccessible(true); return f.get(owner);
    }
    private static void noArgs(Object owner,String name) throws Exception {
        Method m = owner.getClass().getDeclaredMethod(name); m.setAccessible(true); m.invoke(owner);
    }
    @SuppressWarnings("unchecked")
    private static void detailShots(MainActivity a, PrinterService service, String out, String prefix, String theme, int width, int height) throws Exception {
        String suffix = "-" + theme + ".png";
        service.feedback="";
        service.filePage = new JSONObject("{file_list:[{filename:'M6_WASHERS-1.gcode',size:87341,layer:5,print_time:780},{filename:'Bracket_housing_rev_B_PETG_0.20mm_strength.gcode',size:3254177,layer:212,print_time:7450},{filename:'Cable_clip.gcode',size:264151,layer:64,print_time:1800}],total:3}");
        service.fileMessage="Files received from printer."; service.filesAt=System.nanoTime();
        SpoolStore store = SpoolStore.at(new File(a.getFilesDir(),"spools.json"));
        for (TrayPlan.Tray tray : TrayPlan.trays(service.canvas))
            store.put(tray,1000,tray.trayId == 0 ? 72 : tray.trayId == 1 ? 620 : 310,System.currentTimeMillis());
        Method page = MainActivity.class.getDeclaredMethod("selectPage",int.class); page.setAccessible(true);
        for (int i=0;i<2;i++) {
            page.invoke(a,i==0?2:1);
            Object section=fieldOf(a,i==0?"printerFilesSection":"filamentSection");
            Method open=MainActivity.class.getDeclaredMethod("openSection",section.getClass());
            open.setAccessible(true); open.invoke(a,section);
            noArgs(a,"render");
            View screen=a.getWindow().getDecorView();
            screen.measure(View.MeasureSpec.makeMeasureSpec(width,View.MeasureSpec.EXACTLY),View.MeasureSpec.makeMeasureSpec(height,View.MeasureSpec.EXACTLY));
            screen.layout(0,0,width,height);
            ((android.widget.ScrollView)fieldOf(a,"mainScroll")).scrollTo(0,0);
            draw(a.getWindow().getDecorView(),width,height,new File(out,prefix+(i==0?"browser":"filament")+suffix));
        }
        android.content.SharedPreferences prefs=a.getSharedPreferences("workshop-settings",0);
        prefs.edit().putBoolean(PageSection.KEY+"recording.charts",false).putString("recordingMetric","Temps").apply();
        android.content.Intent intent = new android.content.Intent(a,RecordingsActivity.class)
                .putExtra(RecordingsActivity.EXTRA_META,service.recorder.list().get(0).meta.getAbsolutePath());
        RecordingsActivity record=Robolectric.buildActivity(RecordingsActivity.class,intent).setup().get();
        draw(record.getWindow().getDecorView(),width,height,new File(out,prefix+"record"+suffix));
        java.util.List<PageSection> sections=(java.util.List<PageSection>)fieldOf(record,"sections");
        android.widget.LinearLayout content=(android.widget.LinearLayout)fieldOf(record,"content");
        android.view.ViewGroup root=(android.view.ViewGroup)content.getParent().getParent();
        android.view.ViewGroup buttons=(android.view.ViewGroup)((SectionJumps)root.getChildAt(0)).getChildAt(0);
        for (int i=0;i<sections.size();i++) if (sections.get(i).key.endsWith(".charts")) {
            buttons.getChildAt(i).performClick();
            org.junit.Assert.assertTrue(sections.get(i).isOpen());
            org.junit.Assert.assertFalse(prefs.getBoolean(PageSection.KEY+"recording.charts",true));
            View decor=record.getWindow().getDecorView();
            decor.measure(View.MeasureSpec.makeMeasureSpec(width,View.MeasureSpec.EXACTLY),View.MeasureSpec.makeMeasureSpec(height,View.MeasureSpec.EXACTLY));
            decor.layout(0,0,width,height);
            decor.getViewTreeObserver().dispatchOnPreDraw();
            draw(decor,width,height,new File(out,prefix+"charts"+suffix));
        }
        // The JVM cannot load the ARM engine. Render the real form and a local STL without invoking native slicing.
        SliceActivity slice=Robolectric.buildActivity(SliceActivity.class).setup().get();
        android.widget.LinearLayout form=(android.widget.LinearLayout)fieldOf(slice,"content");
        if (fieldOf(slice,"jumps")==null) {
            form.removeViewAt(form.getChildCount()-1);
            noArgs(slice,"build");
        }
        File model=new File(slice.getCacheDir(),"Bracket_rev_B.stl");
        String[] corners={"0 0 0","3 0 0","3 2 0","0 2 0","0 0 1","3 0 1","3 2 1","0 2 1"};
        try (java.io.PrintWriter print=new java.io.PrintWriter(model)) {
            print.println("solid bracket");
            for(int j:new int[]{0,1,5,0,5,4,1,2,6,1,6,5,4,5,6,4,6,7}) print.println("vertex "+corners[j]);
        }
        ((java.util.List<File>)fieldOf(slice,"models")).add(model);
        Object slot=((java.util.List<?>)fieldOf(slice,"slots")).get(0);
        String[] profiles={"Elegoo Centauri Carbon 2 0.4 mm","0.20 mm Standard","Generic PETG"};
        int index=0;
        for(Object choice:new Object[]{fieldOf(slice,"printerSpinner"),fieldOf(slice,"processSpinner"),fieldOf(slot,"preset")}) {
            android.widget.Spinner picker=(android.widget.Spinner)choice;
            picker.setOnItemSelectedListener(null);
            picker.setAdapter(new android.widget.ArrayAdapter<String>(slice,android.R.layout.simple_spinner_item,new String[]{profiles[index++]}));
        }
        ((android.widget.TextView)fieldOf(slice,"status")).setText("Ready.");
        noArgs(slice,"showModels"); noArgs(slice,"updateButtons");
        Thread.sleep(200); org.robolectric.shadows.ShadowLooper.idleMainLooper();
        draw(slice.getWindow().getDecorView(),width,height,new File(out,prefix+"slicer"+suffix));
        // Two previously sliced files stand in for the native engine's output. Exercise the real plate picker.
        java.util.List<File> outputs = (java.util.List<File>)fieldOf(slice,"slicedFiles");
        java.util.List<String> names = (java.util.List<String>)fieldOf(slice,"slicedNames");
        java.util.List<String> summaries = (java.util.List<String>)fieldOf(slice,"plateFacts");
        for (int i=1;i<=2;i++) {
            String name="Bracket_plate"+i+".gcode";
            File plate=new File(slice.getCacheDir(),name);
            try(java.io.PrintWriter print=new java.io.PrintWriter(plate)) { print.println("; sample"); }
            names.add(name); outputs.add(plate);
            summaries.add(SliceActivity.describePlate(new NativeSlicer.Result(new JSONObject()
                .put("gcode",name).put("print_time_s",i*3600).put("filament_g",i*32)),0));
        }
        android.widget.TextView notes=(android.widget.TextView)fieldOf(slice,"plateNotes");
        View result=(View)fieldOf(slice,"resultCard");
        result.setVisibility(View.VISIBLE);
        ((android.widget.TextView)fieldOf(slice,"resultText")).setText("Bracket_plate1.gcode · 32 g\nBracket_plate2.gcode · 64 g\nPETG · 0.20 mm");
        ((android.widget.Button)fieldOf(slice,"uploadPrint")).setText("Upload all 2 project plates");
        Method plates=SliceActivity.class.getDeclaredMethod("showResultPlates",int.class);
        plates.setAccessible(true); plates.invoke(slice,0);
        notes.setText("First plate only"); notes.setVisibility(View.VISIBLE);
        ((android.widget.Spinner)fieldOf(slice,"resultPlate")).setSelection(1);
        Method choose=SliceActivity.class.getDeclaredMethod("showResultPlate",int.class);
        choose.setAccessible(true); choose.invoke(slice,1);
        org.junit.Assert.assertEquals("",notes.getText().toString());
        org.junit.Assert.assertEquals(outputs.get(1),fieldOf(slice,"sliced"));
        org.junit.Assert.assertTrue(((android.widget.TextView)fieldOf(slice,"plateSummary")).getText().toString().contains("64"));
        noArgs(slice,"updateButtons");
        View decor=slice.getWindow().getDecorView();
        decor.measure(View.MeasureSpec.makeMeasureSpec(width,View.MeasureSpec.EXACTLY),View.MeasureSpec.makeMeasureSpec(height,View.MeasureSpec.EXACTLY));
        decor.layout(0,0,width,height);
        ((android.widget.ScrollView)fieldOf(slice,"scroll")).scrollTo(0,result.getTop());
        decor.getViewTreeObserver().dispatchOnPreDraw();
        Bitmap resultScreen=draw(decor,width,height,new File(out,prefix+"result"+suffix));
        SectionJumps tabs=(SectionJumps)fieldOf(slice,"jumps");
        android.widget.Button selectedTab=(android.widget.Button)((android.view.ViewGroup)tabs.getChildAt(0)).getChildAt(3);
        org.junit.Assert.assertTrue(selectedTab.isSelected());
        org.junit.Assert.assertEquals("Result",selectedTab.getText().toString());
        org.junit.Assert.assertNotNull(selectedTab.getLayout());
        org.junit.Assert.assertTrue(selectedTab.getLeft()>=tabs.getScrollX());
        org.junit.Assert.assertTrue(selectedTab.getRight()<=tabs.getScrollX()+tabs.getWidth());
        // A button can have text and a measured Layout but draw only its background.
        int[] xy=new int[2]; selectedTab.getLocationInWindow(xy);
        int inkPixels=0;
        for (int y=selectedTab.getHeight()/4;y<selectedTab.getHeight()*3/4;y++)
            for (int x=selectedTab.getWidth()/6;x<selectedTab.getWidth()*5/6;x++) {
                int pixel=resultScreen.getPixel(xy[0]+x,xy[1]+y);
                if (Math.abs(android.graphics.Color.green(pixel)-android.graphics.Color.green(selectedTab.getCurrentTextColor()))<25) inkPixels++;
            }
        org.junit.Assert.assertTrue("Result label missing, ink pixels="+inkPixels,inkPixels>30);
        noArgs(slice,"clearResult");
        org.junit.Assert.assertTrue(outputs.isEmpty());
        org.junit.Assert.assertEquals(View.GONE,result.getVisibility());

    }

    private static JSONObject idle() throws Exception {
        return new JSONObject().put("machine_status", new JSONObject().put("status", 1).put("sub_status", 0).put("progress", 0))
            .put("extruder", new JSONObject().put("temperature", 24.5).put("target", 0)).put("heater_bed", new JSONObject().put("temperature", 23.9).put("target", 0))
            .put("ztemperature_sensor", new JSONObject().put("temperature", 24.0));
    }

    /** The main screen in each connection state, every tab at full height: -Dscreenshots=DIR writes state-<name>-<tab>-<theme>.png. */
    @Test public void renderStates() throws Exception {
        String out = System.getProperty("screenshots", "");
        Assume.assumeFalse("Screenshots are opt-in", out.isEmpty());
        String[] states = {"offline", "cloud-agree", "cloud-printing", "cloud-idle", "local-printing", "local-idle"};
        String[] tabs = {"print", "printer", "files", "history", "settings"};
        for (String theme : new String[] {"light", "dark"}) for (String state : states) {
            MainActivity activity = prepare(state, theme);
            Method render = MainActivity.class.getDeclaredMethod("render"); render.setAccessible(true);
            Method page = MainActivity.class.getDeclaredMethod("selectPage", int.class); page.setAccessible(true);
            Field pagesField = MainActivity.class.getDeclaredField("pages"); pagesField.setAccessible(true);
            for (int i = 0; i < tabs.length; i++) {
                page.invoke(activity, i); render.invoke(activity);
                View root = activity.getWindow().getDecorView();
                int width = 1080, height = 7000;
                root.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY));
                root.layout(0, 0, width, height);
                View shown = ((android.widget.LinearLayout[]) pagesField.get(activity))[i];
                height = Math.min(7000, ((View) shown.getParent()).getTop() + shown.getBottom() + 600);
                root.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY));
                root.layout(0, 0, width, height);
                Bitmap bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
                root.draw(new Canvas(bitmap));
                File file = new File(out, "state-" + state + "-" + tabs[i] + "-" + theme + ".png"); file.getParentFile().mkdirs();
                try (FileOutputStream stream = new FileOutputStream(file)) { bitmap.compress(Bitmap.CompressFormat.PNG, 100, stream); }
            }
            activity.finish();
        }
    }

    /** A MainActivity in one of the sample connection states with sample files, trays and history. */
    private static MainActivity prepare(String state, String theme) throws Exception {
        android.content.Context context = org.robolectric.RuntimeEnvironment.getApplication();
        context.getSharedPreferences("workshop-settings", 0).edit().clear().putInt("theme", theme.equals("dark") ? 2 : 1).putInt("page", 0)
            .putBoolean("cloudControlUnderstood", !state.equals("cloud-agree") && !state.equals("offline")).commit();
        PrinterService service = Robolectric.setupService(PrinterService.class);
        ((org.robolectric.shadows.ShadowApplication) org.robolectric.shadow.api.Shadow.extract(context)).setComponentNameAndServiceForBindService(
            new android.content.ComponentName(context, PrinterService.class), service.onBind(null));
        MainActivity activity = Robolectric.buildActivity(MainActivity.class).setup().get();
        Field printer = MainActivity.class.getDeclaredField("printer"); printer.setAccessible(true); printer.set(activity, service);
        Thread.sleep(500); org.robolectric.shadows.ShadowLooper.idleMainLooper();
        boolean cloud = state.startsWith("cloud"), local = state.startsWith("local"), busy = state.endsWith("printing");
        JSONObject status = busy ? printing() : idle();
        if (cloud) {
            service.cloudSignedIn = true; service.cloudSerial = "F01ABC0000R818"; service.cloudName = "Bedroom"; service.cloudModel = "Centauri Carbon 2";
            service.cloudOnline = 1; service.cloudCheckedAt = System.currentTimeMillis() - 4000; service.cloudStatus = status;
        }
        if (local) {
            Field wanted = PrinterService.class.getDeclaredField("wanted"); wanted.setAccessible(true); wanted.setBoolean(service, true);
            Cc2Session session = new Cc2Session("192.168.1.50", "123456", null);
            Field ready = Cc2Session.class.getDeclaredField("ready"); ready.setAccessible(true); ready.setBoolean(session, true);
            Field at = Cc2Session.class.getDeclaredField("statusAt"); at.setAccessible(true); at.setLong(session, System.nanoTime());
            Field sessionField = PrinterService.class.getDeclaredField("session"); sessionField.setAccessible(true); sessionField.set(service, session);
            service.status = status; service.connection = "Connected to 192.168.1.50";
            service.attributes = new JSONObject().put("hostname", "Bedroom").put("machine_model", "Centauri Carbon 2").put("software_version", new JSONObject().put("ota_version", "01.03.02.15"));
        }
        if (local || cloud && !state.equals("cloud-agree")) {
            service.filePage = new JSONObject("{\"total\":3,\"file_list\":[{\"filename\":\"Benchy_PLA_0.2mm.gcode\",\"size\":4823044,\"layer\":212},{\"filename\":\"Calibration cube.gcode\",\"size\":912331,\"layer\":150},{\"filename\":\"Phone stand v3.gcode\",\"size\":2433102,\"layer\":340}]}");
            service.filesAt = System.nanoTime(); service.fileMessage = "Files received from printer.";
            service.disk = new JSONObject().put("used_bytes", 3_200_000_000L).put("total_bytes", 8_000_000_000L);
            service.history = new JSONObject("{\"history_task_list\":[{\"task_name\":\"Benchy.gcode\",\"task_status\":1,\"begin_time\":1,\"end_time\":9000,\"time_lapse_video_status\":2}]}");
        }
        if (cloud || local) service.canvas = new JSONObject("{\"auto_refill\":true,\"active_canvas_id\":0,\"active_tray_id\":1,\"canvas_list\":[{\"canvas_id\":0,\"connected\":1,\"tray_list\":["
            + "{\"tray_id\":0,\"filament_type\":\"PLA\",\"filament_name\":\"PLA Matte\",\"filament_color\":\"#D02828\",\"min_nozzle_temp\":190,\"max_nozzle_temp\":230},"
            + "{\"tray_id\":1,\"filament_type\":\"PLA\",\"filament_name\":\"PLA\",\"filament_color\":\"#F0F0F0\",\"min_nozzle_temp\":190,\"max_nozzle_temp\":230}]}]}");
        Field canvasAt = PrinterService.class.getDeclaredField("canvasAt"); canvasAt.setAccessible(true); canvasAt.setLong(service, System.nanoTime());
        return activity;
    }

    private static Bitmap draw(View root, int width, int height, File file) throws Exception {
        root.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY));
        root.layout(0, 0, width, height);
        Bitmap bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
        root.draw(new Canvas(bitmap)); file.getParentFile().mkdirs();
        try (FileOutputStream stream = new FileOutputStream(file)) { bitmap.compress(Bitmap.CompressFormat.PNG, 100, stream); }
        return bitmap;
    }

    /** The printer-file dialog and Print setup, local idle, cloud idle and not usable (printing): -Dscreenshots=DIR writes dialog-<state>-<file|setup>-<theme>.png. */
    @Test public void renderDialogs() throws Exception {
        String out = System.getProperty("screenshots", "");
        Assume.assumeFalse("Screenshots are opt-in", out.isEmpty());
        for (String theme : new String[] {"light", "dark"}) for (String state : new String[] {"local-idle", "cloud-idle", "local-printing"}) {
            android.content.Context context = org.robolectric.RuntimeEnvironment.getApplication();
            MainActivity activity = prepare(state, theme);
            // Calibration cube carries a stored two-tool plan from the Slice screen; Benchy has none.
            context.getSharedPreferences(SliceActivity.TRAY_PLANS, 0).edit().putString("Calibration cube.gcode", new TrayPlan(2, java.util.Arrays.asList(new TrayPlan.Tool(0, 0, 1), new TrayPlan.Tool(1, 0, 0))).toJson()).commit();
            Method render = MainActivity.class.getDeclaredMethod("render"); render.setAccessible(true); render.invoke(activity);
            Method actions = MainActivity.class.getDeclaredMethod("fileActions", JSONObject.class, String.class); actions.setAccessible(true);
            Method setup = MainActivity.class.getDeclaredMethod("startDialog", JSONObject.class, String.class); setup.setAccessible(true);
            Field printer = MainActivity.class.getDeclaredField("printer"); printer.setAccessible(true); PrinterService service = (PrinterService) printer.get(activity);
            JSONObject file = service.filePage.getJSONArray("file_list").getJSONObject(1);
            actions.invoke(activity, file, "local");
            android.app.AlertDialog dialog = org.robolectric.shadows.ShadowAlertDialog.getLatestAlertDialog();
            draw(dialog.getWindow().getDecorView(), 1080, 2200, new File(out, "dialog-" + state + "-file-" + theme + ".png"));
            dialog.dismiss();
            setup.invoke(activity, file, "local");
            dialog = org.robolectric.shadows.ShadowAlertDialog.getLatestAlertDialog();
            if (dialog != null && dialog.isShowing()) draw(dialog.getWindow().getDecorView(), 1080, 4600, new File(out, "dialog-" + state + "-setup-" + theme + ".png"));
            activity.finish();
        }
    }

    /** The toolpath viewer's controls with the Benchy-sized fixture; the WebGL area (blank here) is recorded in viewer-<theme>.json. */
    @Test public void renderViewer() throws Exception {
        String out = System.getProperty("screenshots", "");
        Assume.assumeFalse("Screenshots are opt-in", out.isEmpty());
        android.content.Context context = org.robolectric.RuntimeEnvironment.getApplication();
        File gcode = new File(context.getCacheDir(), "Benchy_PLA_0.2mm.gcode");
        try (java.io.InputStream in = getClass().getResourceAsStream("/gcode/tolerance-cc2.gcode")) { java.nio.file.Files.copy(in, gcode.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING); }
        for (String theme : new String[] {"light", "dark"}) {
            context.getSharedPreferences("workshop-settings", 0).edit().putInt("theme", theme.equals("dark") ? 2 : 1).commit();
            android.content.Intent intent = new android.content.Intent(context, GcodeViewerActivity.class)
                .putExtra(GcodeViewerActivity.EXTRA_FILE, gcode.getAbsolutePath()).putExtra(GcodeViewerActivity.EXTRA_NAME, "ElegooToleranceTest.gcode");
            GcodeViewerActivity activity = Robolectric.buildActivity(GcodeViewerActivity.class, intent).setup().get();
            long deadline = System.currentTimeMillis() + 30_000;
            java.lang.reflect.Field pathField = GcodeViewerActivity.class.getDeclaredField("path"); pathField.setAccessible(true);
            while (pathField.get(activity) == null && System.currentTimeMillis() < deadline) { org.robolectric.shadows.ShadowLooper.idleMainLooper(); Thread.sleep(20); }
            java.lang.reflect.Method enable = GcodeViewerActivity.class.getDeclaredMethod("setControlsEnabled", boolean.class); enable.setAccessible(true); enable.invoke(activity, true);
            // Scrub to the middle of layer 20, as a user would.
            java.lang.reflect.Field layer = GcodeViewerActivity.class.getDeclaredField("layer"), move = GcodeViewerActivity.class.getDeclaredField("move");
            layer.setAccessible(true); move.setAccessible(true); layer.setInt(activity, 19);
            GcodeToolpath path = (GcodeToolpath) pathField.get(activity); move.setInt(activity, (path.layerEnd(19) - path.layerStart(19)) / 2);
            java.lang.reflect.Method sync = GcodeViewerActivity.class.getDeclaredMethod("syncBars"); sync.setAccessible(true); sync.invoke(activity);
            View root = activity.getWindow().getDecorView();
            int width = 1080, height = 2340;
            root.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY));
            root.layout(0, 0, width, height);
            Bitmap bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
            root.draw(new Canvas(bitmap));
            File file = new File(out, "viewer-" + theme + ".png"); file.getParentFile().mkdirs();
            try (FileOutputStream stream = new FileOutputStream(file)) { bitmap.compress(Bitmap.CompressFormat.PNG, 100, stream); }
            java.lang.reflect.Field webField = GcodeViewerActivity.class.getDeclaredField("web"); webField.setAccessible(true);
            View web = (View) webField.get(activity); int[] at = new int[2]; web.getLocationInWindow(at);
            java.nio.file.Files.write(new File(out, "viewer-" + theme + ".json").toPath(), new JSONObject().put("x", at[0]).put("y", at[1]).put("w", web.getWidth()).put("h", web.getHeight())
                .put("panelTop", panelTop(activity)).put("panelTopAfterHints", steadyPanelTop(context, intent)).put("screen", 2340).put("layerStart", path.layerStart(19)).put("layerEnd", path.layerEnd(19)).put("move", move.getInt(activity)).toString().getBytes("UTF-8"));
        }
    }

    private static void setField(Object target, String name, Object value) throws Exception {
        Field field = target.getClass().getDeclaredField(name); field.setAccessible(true); field.set(target, value);
    }

    /** Where the native panel starts, in px of the 1080x2340 render: everything above it is the 3D page. */
    private static int panelTop(android.app.Activity activity) {
        android.view.ViewGroup content = (android.view.ViewGroup) ((android.view.ViewGroup) activity.findViewById(android.R.id.content)).getChildAt(0);
        return content.getChildAt(content.getChildCount() - 1).getTop();
    }

    /** The panel's top once the one-time hints are gone (after the third visit), for the steady-state 3D share. */
    private static int steadyPanelTop(android.content.Context context, android.content.Intent intent) {
        context.getSharedPreferences("viewer-hints", 0).edit().putInt("shown", 3).commit();
        GcodeViewerActivity other = Robolectric.buildActivity(GcodeViewerActivity.class, intent).setup().get();
        try {
            Field pathField = GcodeViewerActivity.class.getDeclaredField("path"); pathField.setAccessible(true);
            long deadline = System.currentTimeMillis() + 30_000;
            while (pathField.get(other) == null && System.currentTimeMillis() < deadline) { org.robolectric.shadows.ShadowLooper.idleMainLooper(); Thread.sleep(20); }
        } catch (Exception e) { throw new IllegalStateException(e); }
        View root = other.getWindow().getDecorView();
        root.measure(View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(2340, View.MeasureSpec.EXACTLY));
        root.layout(0, 0, 1080, 2340);
        int top = panelTop(other); other.finish();
        context.getSharedPreferences("viewer-hints", 0).edit().clear().commit();
        return top;
    }

    private static void snapshot(android.app.Activity activity, File file) throws Exception {
        View root = activity.getWindow().getDecorView(); int width = 1080, height = 2340;
        root.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY));
        root.layout(0, 0, width, height);
        Bitmap bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888); root.draw(new Canvas(bitmap));
        file.getParentFile().mkdirs();
        try (FileOutputStream stream = new FileOutputStream(file)) { bitmap.compress(Bitmap.CompressFormat.PNG, 100, stream); }
    }

    /** The plate screen's native panel (the page above it is blank here): one model selected, then two with a problem. */
    @Test public void renderPlatePanel() throws Exception {
        String out = System.getProperty("screenshots", "");
        Assume.assumeFalse("Screenshots are opt-in", out.isEmpty());
        android.content.Context context = org.robolectric.RuntimeEnvironment.getApplication();
        JSONObject inspected = new JSONObject().put("files", new org.json.JSONArray().put(new JSONObject().put("objects", new org.json.JSONArray()
            .put(new JSONObject().put("name", "3DBenchy")).put(new JSONObject().put("name", "elegoo_cube")))));
        for (String theme : new String[] {"light", "dark"}) {
            context.getSharedPreferences("workshop-settings", 0).edit().putInt("theme", theme.equals("dark") ? 2 : 1).commit();
            android.content.Intent intent = new android.content.Intent(context, PlateActivity.class)
                .putExtra(PlateActivity.EXTRA_MODELS, new String[] {"/none/model.3mf"}).putExtra(PlateActivity.EXTRA_SELECTION, "{}").putExtra(PlateActivity.EXTRA_INSPECTED, inspected.toString());
            PlateActivity.prepareEnabled = false;
            PlateActivity activity = Robolectric.buildActivity(PlateActivity.class, intent).setup().get();
            org.json.JSONArray placements = new org.json.JSONArray()
                .put(new JSONObject().put("file", 0).put("object", 0).put("x", 120.5).put("y", 98.0).put("rotation", 45).put("scale", 1))
                .put(new JSONObject().put("file", 0).put("object", 1).put("x", 130.0).put("y", 100.0).put("rotation", 0).put("scale", 1));
            setField(activity, "placements", placements); setField(activity, "selected", 0);
            Method shown = PlateActivity.class.getDeclaredMethod("showSelected"); shown.setAccessible(true); shown.invoke(activity);
            Method buttons = PlateActivity.class.getDeclaredMethod("setButtons"); buttons.setAccessible(true); buttons.invoke(activity);
            Field status = PlateActivity.class.getDeclaredField("status"); status.setAccessible(true);
            ((android.widget.TextView) status.get(activity)).setText(PlateActivity.summarize(java.util.Arrays.asList(java.util.Arrays.asList("touching another copy"), java.util.Arrays.asList("touching another copy"))));
            snapshot(activity, new File(out, "plate-panel-" + theme + ".png"));
            Field webField = PlateActivity.class.getDeclaredField("web"); webField.setAccessible(true);
            View web = (View) webField.get(activity);
            java.nio.file.Files.write(new File(out, "plate-" + theme + ".json").toPath(), new JSONObject().put("panelTop", panelTop(activity)).put("screen", 2340).toString().getBytes("UTF-8"));
        }
    }

    /** Writes the viewer page's data files (meta.json, segments.bin, travels.bin) for the Playwright harness. */
    @Test public void dumpViewerData() throws Exception {
        String out = System.getProperty("screenshots", "");
        Assume.assumeFalse("Screenshots are opt-in", out.isEmpty());
        File gcode = new File(org.robolectric.RuntimeEnvironment.getApplication().getCacheDir(), "dump.gcode");
        try (java.io.InputStream in = getClass().getResourceAsStream("/gcode/tolerance-cc2.gcode")) { java.nio.file.Files.copy(in, gcode.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING); }
        // Some infill relabelled as support and prime tower, so the harness can show them.
        String text = new String(java.nio.file.Files.readAllBytes(gcode.toPath()), "UTF-8");
        int n = 0; StringBuilder sb = new StringBuilder();
        for (String line : text.split("\n", -1)) { if (line.equals(";TYPE:Sparse infill")) line = n++ % 3 == 0 ? ";TYPE:Support" : n % 3 == 1 ? ";TYPE:Prime tower" : line; sb.append(line).append('\n'); }
        java.nio.file.Files.write(gcode.toPath(), sb.toString().getBytes("UTF-8"));
        GcodeToolpath path = GcodeToolpath.read(gcode);
        File dir = new File(out, "viewer-data/data"); dir.mkdirs();
        java.nio.file.Files.write(new File(dir, "meta.json").toPath(), path.layersJson().getBytes("UTF-8"));
        java.nio.file.Files.write(new File(dir, "segments.bin").toPath(), path.segmentsBinary());
        java.nio.file.Files.write(new File(dir, "travels.bin").toPath(), path.travelsBinary());
    }

    private static void dialogShot(File out, String name) throws Exception {
        android.app.AlertDialog d = org.robolectric.shadows.ShadowAlertDialog.getLatestAlertDialog();
        draw(d.getWindow().getDecorView(), 1080, 1500, new File(out, name)); d.dismiss();
    }

    /** The plate's and the viewer's dialogs (More…, Scale, the problem check on Done, Show / hide), light and dark. */
    @Test public void renderToolDialogs() throws Exception {
        String dir = System.getProperty("screenshots", "");
        Assume.assumeFalse("Screenshots are opt-in", dir.isEmpty());
        File out = new File(dir, "dialogs");
        android.content.Context context = org.robolectric.RuntimeEnvironment.getApplication();
        JSONObject inspected = new JSONObject().put("files", new org.json.JSONArray().put(new JSONObject().put("objects", new org.json.JSONArray()
            .put(new JSONObject().put("name", "3DBenchy")).put(new JSONObject().put("name", "elegoo_cube")))));
        File gcode = new File(context.getCacheDir(), "dialogs.gcode");
        try (java.io.InputStream in = getClass().getResourceAsStream("/gcode/tolerance-cc2.gcode")) { java.nio.file.Files.copy(in, gcode.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING); }
        for (String theme : new String[] {"light", "dark"}) {
            context.getSharedPreferences("workshop-settings", 0).edit().putInt("theme", theme.equals("dark") ? 2 : 1).commit();
            android.content.Intent intent = new android.content.Intent(context, PlateActivity.class)
                .putExtra(PlateActivity.EXTRA_MODELS, new String[] {"/none/model.3mf"}).putExtra(PlateActivity.EXTRA_SELECTION, "{}").putExtra(PlateActivity.EXTRA_INSPECTED, inspected.toString());
            PlateActivity.prepareEnabled = false;
            PlateActivity plate = Robolectric.buildActivity(PlateActivity.class, intent).setup().get();
            setField(plate, "placements", new org.json.JSONArray()
                .put(new JSONObject().put("file", 0).put("object", 0).put("x", 120.5).put("y", 98.0).put("rotation", 45).put("scale", 1))
                .put(new JSONObject().put("file", 0).put("object", 1).put("x", 130.0).put("y", 100.0).put("rotation", 0).put("scale", 1)));
            setField(plate, "selected", 0); setField(plate, "problemCount", 2);
            Method shown = PlateActivity.class.getDeclaredMethod("showSelected"); shown.setAccessible(true); shown.invoke(plate);
            Method buttons = PlateActivity.class.getDeclaredMethod("setButtons"); buttons.setAccessible(true); buttons.invoke(plate);
            Field more = PlateActivity.class.getDeclaredField("more"); more.setAccessible(true); ((android.widget.Button) more.get(plate)).performClick();
            dialogShot(out, "plate-more-" + theme + ".png");
            Method scale = PlateActivity.class.getDeclaredMethod("scaleDialog"); scale.setAccessible(true); scale.invoke(plate);
            dialogShot(out, "plate-scale-" + theme + ".png");
            Field done = PlateActivity.class.getDeclaredField("done"); done.setAccessible(true); ((android.widget.Button) done.get(plate)).performClick();
            dialogShot(out, "plate-fixit-" + theme + ".png");
            android.content.Intent viewIntent = new android.content.Intent(context, GcodeViewerActivity.class)
                .putExtra(GcodeViewerActivity.EXTRA_FILE, gcode.getAbsolutePath()).putExtra(GcodeViewerActivity.EXTRA_NAME, "ElegooToleranceTest.gcode");
            GcodeViewerActivity viewer = Robolectric.buildActivity(GcodeViewerActivity.class, viewIntent).setup().get();
            Field pathField = GcodeViewerActivity.class.getDeclaredField("path"); pathField.setAccessible(true);
            long deadline = System.currentTimeMillis() + 30_000;
            while (pathField.get(viewer) == null && System.currentTimeMillis() < deadline) { org.robolectric.shadows.ShadowLooper.idleMainLooper(); Thread.sleep(20); }
            Method enable = GcodeViewerActivity.class.getDeclaredMethod("setControlsEnabled", boolean.class); enable.setAccessible(true); enable.invoke(viewer, true);
            Field viewerMore = GcodeViewerActivity.class.getDeclaredField("more"); viewerMore.setAccessible(true); ((android.widget.Button) viewerMore.get(viewer)).performClick();
            dialogShot(out, "viewer-more-" + theme + ".png");
            Method features = GcodeViewerActivity.class.getDeclaredMethod("featureDialog"); features.setAccessible(true); features.invoke(viewer);
            dialogShot(out, "viewer-showhide-" + theme + ".png");
            snapshot(viewer, new File(out, "viewer-panel-" + theme + ".png"));
        }
    }
}
