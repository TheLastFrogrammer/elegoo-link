package io.github.thelastfrogrammer.elink;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ComponentName;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.SharedPreferences;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.database.Cursor;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.provider.OpenableColumns;
import android.text.InputType;
import android.view.View;
import android.widget.*;
import java.io.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Slices STL/3MF/OBJ/Draco/STEP models on the phone with ElegooSlicer's engine (NativeSlicer) and the Elegoo presets,
 * then hands the G-code to the Files tab (RESULT_FILE/RESULT_NAME) or saves it. Several filament slots can be filled from
 * the printer's CANVAS trays; the slot-to-tray plan is kept per file name (TRAY_PLANS) for the print setup dialog.
 */
public final class SliceActivity extends Activity {
    static final String RESULT_FILE = "slicedFile", RESULT_NAME = "slicedName", RESULT_PRINT_SETUP = "printSetup", TRAY_PLANS = "tray-plans";
    static final int ALL_PLATES = -1;
    static final String EXTRA_OPEN = "open";
    /** Model files kept in Projects (paths under files/projects/assets), opened from a project. */
    static final String EXTRA_MODEL_PATHS = "modelPaths";
    /** A tuning request (Tuning.request): settings changes for a file, from a recording's findings, shown and applied before slicing. */
    static final String EXTRA_TUNE = "tune";
    private static final int PICK_MODELS = 1, SAVE = 2, SETTINGS = 3, PLATE = 4, FILAMENT_SETTINGS = 5, OBJECT_SETTINGS = 6, FIND_MODELS = 7;
    private static final int PREVIEW_TRIANGLES = 150_000;
    private static final String DEFAULT_PRINTER = "Elegoo Centauri Carbon 2 0.4 nozzle";
    private static final Set<String> MODEL_TYPES = new HashSet<>(Arrays.asList("stl", "3mf", "obj", "drc", "step", "stp", "amf"));

    // One engine per process: loading the presets takes seconds, and the engine must stay on one thread.
    private static NativeSlicer engine;
    private static final ExecutorService worker = Executors.newSingleThreadExecutor(runnable ->
        new Thread(null, runnable, "slicer", 64L * 1024 * 1024)); // libslic3r recurses deeply; give it a desktop-sized stack

    /** The slicer thread; every engine call runs on it. */
    static ExecutorService worker() { return worker; }

    /** The shared engine with the Elegoo presets, opened on first use. Call on worker(). */
    static NativeSlicer engine(android.content.Context context) throws IOException {
        if (engine == null) {
            long started = System.currentTimeMillis();
            engine = NativeSlicer.open(context.getApplicationContext(), "Elegoo");
            Diagnostics.note(Diagnostics.SLICER, String.format(Locale.ROOT, "presets loaded in %.1f s · %s", (System.currentTimeMillis() - started) / 1000.0, Diagnostics.memory()));
        }
        return engine;
    }

    private final Handler main = new Handler(Looper.getMainLooper());
    // A slice outlives the screen that started it (rotation, theme change): its progress and result go to whichever
    // Slice screen is current, and any of them can cancel it.
    private static final AtomicBoolean cancelRequested = new AtomicBoolean();
    private static SliceActivity current;
    private static volatile boolean slicing;
    private static int slicingPercent;
    private static String slicingText = "Slicing…";
    private Bundle restored;
    private final List<File> slicedFiles = new ArrayList<>();
    private final List<String> slicedNames = new ArrayList<>();
    private Button uploadPrint, objectButton, printerFix;
    private TextView printerHint, sliceHint;
    private Runnable hintAction;   // what a tap on the reason under Slice does, when it can fix it
    // What the model files hold (engine inspect: objects, 3MF plates, project settings, preview meshes).
    private org.json.JSONObject inspected;
    private int plate;                        // 3MF plate, 1-based; 0 = the first
    private boolean projectSettings = true;   // apply a project's own process settings
    private final Map<String, String> customOverrides = new LinkedHashMap<>(); // from the settings screen
    // Settings for single objects, keyed "file,object" (0-based), from the settings screen in object mode.
    private final Map<String, Map<String, String>> objectSettings = new LinkedHashMap<>();
    private org.json.JSONArray placements;    // the plate view's layout, or null to arrange automatically
    private org.json.JSONArray supportBoxes;  // the plate view's support blockers and enforcers (with its layout only)
    /** The Supports choices; the last two make supports only inside enforcers added in the Layout screen. */
    static final String[] SUPPORT_CHOICES = {"From profile", "Off", "Normal (auto)", "Tree (auto)", "Normal, only where enforced", "Tree, only where enforced"};
    private String calibration;               // a calibration print instead of models (engine mode), or null
    private double[] calibrationRange = new double[3];
    private TextView calibrationLabel;
    private Button calibrate, backToModels;
    private boolean largeConfirmed;
    private LinearLayout projectBox;
    private TextView layoutLabel, settingsSummary;
    private Button editPlate, autoLayout, allSettings;
    private Button modelExtras;                 // collapsible header: model settings and calibration
    private LinearLayout modelExtrasBody;
    private String restoredPrinter, restoredProcess;
    private SharedPreferences settings;
    private boolean dark, busy;
    private int ink, muted, teal, background, surface, buttonColor, error;
    private LinearLayout content, actionBar;
    private ScrollView scroll;
    private SectionJumps jumps;
    private final ExecutorService pictures = Executors.newSingleThreadExecutor();
    private volatile int modelGeneration;
    private final android.util.LruCache<String, android.graphics.Bitmap> modelImages =
            new android.util.LruCache<String, android.graphics.Bitmap>(4*1024*1024) {
                @Override protected int sizeOf(String key, android.graphics.Bitmap value) { return value.getByteCount(); }
            };
    private TextView modelsLabel, status, resultText;
    private Spinner printerSpinner, processSpinner, supportSpinner, brimSpinner, smoothCorner, smoothWait;
    private Switch smoothSwitch, smoothCompare;
    private LinearLayout slotList, modelAssign;
    private Button addSlot, removeSlot, fillTrays;
    private TextView traysNote;
    private String[] filamentPresets = new String[0];
    /** Why the printer's print or filament profiles did not load (null when they did, or have not been asked for yet). */
    private String presetProblem;
    private final List<Slot> slots = new ArrayList<>();
    private final List<Integer> modelSlots = new ArrayList<>(); // per model: 1-based slot, 0 = as in the 3MF
    private PrinterService printer;
    private boolean bound;
    private final ServiceConnection connection = new ServiceConnection() {
        @Override public void onServiceConnected(ComponentName name, IBinder binder) { if (binder instanceof PrinterService.LocalBinder) { printer = ((PrinterService.LocalBinder) binder).service(); refreshTrays(); } }
        @Override public void onServiceDisconnected(ComponentName name) { printer = null; }
    };

    /** One filament slot: preset, optional CANVAS tray and colour. Slot k is G-code tool k - 1. */
    private final class Slot {
        LinearLayout row, details; TextView title, detail, swatch; Spinner preset, tray; Button settings;
        String colour, wanted; TrayPlan.Tray source; List<TrayPlan.Tray> trayChoices = new ArrayList<>();
        final Map<String, String> edits = new LinkedHashMap<>(); // this slot's filament settings changes
        /** The spool passport offer: the spool's calibration results, Use, and Keep (changes made here, kept with the spool). */
        LinearLayout passportBox; TextView passportLine; Button passportUse, passportKeep;
    }
    private EditText infill;
    private LinearLayout modelRows, printerDetails; private TextView printerSummary; private Button moreModels;
    private Button chooseModels, removeModels, findModels, slice, cancel, useInFiles, saveCopy, restoreLast;
    private boolean choosePrimary = true;     // filled only while nothing is loaded: Slice is the main action after that
    private ProgressBar progress;
    private ImageView preview;
    private LinearLayout resultCard, resultPlateBox;
    private Spinner resultPlate;
    private final List<File> models = new ArrayList<>();
    private File sliced;
    private String slicedName;

    @Override protected void onCreate(Bundle saved) {
        settings = getSharedPreferences("workshop-settings", MODE_PRIVATE);
        int appearance = settings.getInt("theme", 0);
        dark = appearance == 2 || appearance == 0 && (getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES;
        setTheme(dark ? R.style.WorkshopDark : R.style.WorkshopLight);
        super.onCreate(saved);
        sweepOldInputs(getCacheDir());
        ink = dark ? 0xffe6eef1 : 0xff17252c; muted = dark ? 0xff9fb3bb : 0xff5a6d76; teal = dark ? 0xff5fd4c4 : 0xff00796b;
        background = dark ? 0xff0e1417 : 0xfff2f5f6; surface = dark ? 0xff182227 : Color.WHITE; buttonColor = dark ? 0xff21343a : 0xffe2efed;
        error = dark ? 0xffffb4ab : 0xffba1a1a;
        LinearLayout root = new LinearLayout(this); root.setOrientation(LinearLayout.VERTICAL); root.setBackgroundColor(background); root.setFitsSystemWindows(true);
        scroll = new ScrollView(this); scroll.setBackgroundColor(background);
        content = new LinearLayout(this); content.setOrientation(LinearLayout.VERTICAL);
        // The form takes the first focus, so the infill box is not focused (keyboard, cursor) when the screen opens.
        content.setFocusableInTouchMode(true); content.setDescendantFocusability(android.view.ViewGroup.FOCUS_BEFORE_DESCENDANTS); content.setPadding(dp(16), dp(16), dp(16), dp(24)); scroll.addView(content);
        root.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1));
        // The slice controls stay on screen below the form.
        actionBar = new LinearLayout(this); actionBar.setOrientation(LinearLayout.VERTICAL); actionBar.setPadding(dp(16), dp(8), dp(16), dp(12));
        actionBar.setBackgroundColor(surface); actionBar.setElevation(dp(8)); root.addView(actionBar, new LinearLayout.LayoutParams(-1, -2));
        actionBar.setVisibility(View.GONE);
        setContentView(root);
        label(content, "Slice a model", 22, ink, true);
        label(content, "Slices on this phone with ElegooSlicer and Elegoo presets.", 13, muted, false);
        Diagnostics.init(getFilesDir()); Crashes.install(this);
        current = this;
        if (!NativeSlicer.available(this)) {
            LinearLayout card = card("Slicer not included");
            label(card, "This build of Link Workshop does not include the slicer. To add it, run slicer/scripts/install-into-app.sh before building the app.", 14, ink, false);
            return;
        }
        build();
        if (Build.VERSION.SDK_INT >= 33) getOnBackInvokedDispatcher().registerOnBackInvokedCallback(android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT, this::leave);
        bound = bindService(new Intent(this, PrinterService.class), connection, BIND_AUTO_CREATE);
        if (saved != null) restore(saved);
        else {
            List<Uri> incoming = incomingModels(getIntent());
            // Only the project copies kept by this app, never other paths.
            String[] kept = getIntent().getStringArrayExtra(EXTRA_MODEL_PATHS);
            if (kept != null) for (String path : kept) {
                try {
                    File f = new File(path).getCanonicalFile(), keptRoot = new File(new File(getFilesDir(), "projects"), "assets").getCanonicalFile();
                    if (f.isFile() && f.getPath().startsWith(keptRoot.getPath() + File.separator)) incoming.add(Uri.fromFile(f));
                } catch (java.io.IOException ignored) { }
            }
            if (!incoming.isEmpty()) chooseFromZips(incoming);
            // Opened from "Find a feature" or a launcher shortcut straight to one of this screen's tools.
            String open = getIntent().getStringExtra(EXTRA_OPEN);
            if ("find".equals(open)) startActivityForResult(new Intent(this, ModelSearchActivity.class), FIND_MODELS);
            else if ("calibration".equals(open)) getWindow().getDecorView().post(this::chooseCalibration);
            else if ("selftest".equals(open)) getWindow().getDecorView().post(this::setUpSelfTest);
            Tuning.Trial request = Tuning.parse(getIntent().getStringExtra(EXTRA_TUNE));
            if (request != null && !request.changes.isEmpty()) startTuning(request);
        }
        if (slicing) { busy = true; keepAwake(true); progress.setVisibility(View.VISIBLE); progress.setProgress(slicingPercent); status.setText(slicingText); updateButtons(); }
        else checkInterrupted();
        loadPresets();
    }

    // A file that exists only while a slice runs: still there at the next start means Android closed the app mid-slice.
    private File runningMarker() { return new File(getFilesDir(), "slice-running.txt"); }
    private void markRunning(String setup) {
        try (java.io.Writer out = new java.io.OutputStreamWriter(new FileOutputStream(runningMarker()), "UTF-8")) { out.write(setup); } catch (IOException ignored) { }
    }
    private void clearRunning() { runningMarker().delete(); selectionFile().delete(); hasSavedSelection = false; }
    // The models and settings of the slice that is running, kept beside the marker so a killed app can offer them back.
    private File selectionFile() { return new File(getFilesDir(), "slice-selection.bin"); }
    private boolean hasSavedSelection;
    private void saveSelection() {
        if (slotList == null) return;
        Bundle state = new Bundle(); saveState(state);
        android.os.Parcel parcel = android.os.Parcel.obtain();
        try { state.writeToParcel(parcel, 0); try (OutputStream out = new FileOutputStream(selectionFile())) { out.write(parcel.marshall()); } hasSavedSelection = true; }
        catch (IOException | RuntimeException ignored) { }
        finally { parcel.recycle(); }
    }
    private Bundle loadSelection() {
        File file = selectionFile(); if (!file.isFile()) return null;
        android.os.Parcel parcel = android.os.Parcel.obtain();
        try {
            byte[] bytes = java.nio.file.Files.readAllBytes(file.toPath());
            parcel.unmarshall(bytes, 0, bytes.length); parcel.setDataPosition(0);
            return Bundle.CREATOR.createFromParcel(parcel);
        } catch (IOException | RuntimeException failure) { return null; }
        finally { parcel.recycle(); }
    }
    private void restoreLastSelection() {
        Bundle saved = loadSelection(); selectionFile().delete(); hasSavedSelection = false;
        if (saved == null) { status.setText("The earlier models and settings could not be restored."); status.setTextColor(error); updateButtons(); return; }
        restore(saved); loadPresets();
        status.setTextColor(ink); status.setText(models.isEmpty() ? "Settings restored. The earlier model files are no longer on the phone: choose them again." : "Restored your last models and settings.");
    }
    private void keepAwake(boolean on) {
        if (on) getWindow().addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON); else getWindow().clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
    }
    private void checkInterrupted() {
        File marker = runningMarker();
        if (!marker.isFile()) return;
        String setup = "";
        try (InputStream in = new FileInputStream(marker); ByteArrayOutputStream bytes = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[4096]; int count; while ((count = in.read(buffer)) != -1) bytes.write(buffer, 0, count); setup = bytes.toString("UTF-8");
        } catch (IOException ignored) { }
        marker.delete();
        hasSavedSelection = selectionFile().isFile();
        boolean reading = setup.startsWith("Reading model files");
        Diagnostics.note(Diagnostics.SLICER, "the previous " + (reading ? "model import" : "slice") + " did not finish: the app was closed (" + setup + ")");
        status.setText(reading ? "The last model could not be read: Android closed the app while it was reading it, most likely for memory. Try a smaller or simpler model."
            : "The last slice did not finish: Android closed the app while it was slicing, most likely for memory. Try fewer copies, a smaller scale or a thicker layer height.");
        status.setTextColor(error);
    }

    /** Models handed over by another app: "Open with" (VIEW) or "Share" (SEND, SEND_MULTIPLE). */
    static List<Uri> incomingModels(Intent intent) {
        List<Uri> uris = new ArrayList<>();
        if (intent == null || intent.getAction() == null) return uris;
        switch (intent.getAction()) {
            case Intent.ACTION_VIEW: if (intent.getData() != null) uris.add(intent.getData()); break;
            case Intent.ACTION_SEND: { Uri uri = intent.getParcelableExtra(Intent.EXTRA_STREAM); if (uri != null) uris.add(uri); break; }
            case Intent.ACTION_SEND_MULTIPLE: { ArrayList<Uri> list = intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM); if (list != null) for (Uri uri : list) if (uri != null) uris.add(uri); break; }
            default: break;
        }
        if (uris.isEmpty() && intent.getClipData() != null)
            for (int i = 0; i < intent.getClipData().getItemCount(); i++) if (intent.getClipData().getItemAt(i).getUri() != null) uris.add(intent.getClipData().getItemAt(i).getUri());
        return uris;
    }

    /** A ZIP by its name or MIME type (a 3MF is a ZIP too, but is recognised as a model before this is asked). */
    static boolean isZip(String name, String mime) {
        String type = mime == null ? "" : mime.toLowerCase(Locale.ROOT);
        return name != null && name.toLowerCase(Locale.ROOT).endsWith(".zip") || type.equals("application/zip") || type.equals("application/x-zip-compressed");
    }
    /** A file unpacked from a ZIP, renamed to the characters a slice (and later the printer) accepts. */
    private static File sliceSafe(File model) {
        String name = model.getName(), extension = ModelSites.extension(name);
        String safe = name.substring(0, name.length() - extension.length() - 1).replaceAll("[^A-Za-z0-9 _.-]", "_");
        if (safe.isEmpty()) safe = "model"; if (safe.length() > 80) safe = safe.substring(0, 80);
        File target = new File(model.getParentFile(), safe + "." + extension);
        for (int n = 2; !target.equals(model) && target.exists(); n++) target = new File(model.getParentFile(), safe + "_" + n + "." + extension);
        return target.equals(model) || model.renameTo(target) ? target : model;
    }

    /** The model file extension from its name, or else from its MIME type (apps often share without one); "" if neither. */
    static String modelExtension(String name, String mime) {
        String extension = name != null && name.contains(".") ? name.substring(name.lastIndexOf('.') + 1).toLowerCase(Locale.ROOT) : "";
        if (MODEL_TYPES.contains(extension)) return extension;
        String type = mime == null ? "" : mime.toLowerCase(Locale.ROOT);
        switch (type) {
            case "model/stl": case "model/x.stl-binary": case "model/x.stl-ascii": case "application/sla": case "application/vnd.ms-pki.stl": case "application/x-navistyle": return "stl";
            case "model/3mf": case "application/vnd.ms-package.3dmanufacturing-3dmodel+xml": return "3mf";
            case "model/obj": return "obj";
            case "model/step": case "application/step": case "application/x-step": case "model/x.step": return "step";
            case "model/amf": case "application/x-amf": return "amf";
            default: return "";
        }
    }

    @Override protected void onSaveInstanceState(Bundle state) { super.onSaveInstanceState(state); saveState(state); }
    private void saveState(Bundle state) {
        if (slotList == null) return; // slicer not included
        ArrayList<String> paths = new ArrayList<>(); for (File file : models) paths.add(file.getAbsolutePath());
        state.putStringArrayList("models", paths);
        int[] assigned = new int[modelSlots.size()]; for (int i = 0; i < assigned.length; i++) assigned[i] = modelSlots.get(i);
        state.putIntArray("modelSlots", assigned);
        org.json.JSONArray list = new org.json.JSONArray();
        try {
            for (Slot slot : slots) {
                org.json.JSONObject item = new org.json.JSONObject().put("preset", selected(slot.preset) != null ? selected(slot.preset) : slot.wanted == null ? "" : slot.wanted)
                    .put("colour", slot.colour == null ? "" : slot.colour).put("edits", new org.json.JSONObject(slot.edits));
                if (slot.source != null) item.put("tray", new org.json.JSONObject().put("canvas_id", slot.source.canvasId).put("tray_id", slot.source.trayId)
                    .put("type", slot.source.type).put("name", slot.source.name).put("brand", slot.source.brand).put("colour", slot.source.colour == null ? "" : slot.source.colour));
                list.put(item);
            }
        } catch (org.json.JSONException impossible) { throw new IllegalStateException(impossible); }
        state.putString("slots", list.toString());
        state.putString("printer", selected(printerSpinner) != null ? selected(printerSpinner) : restoredPrinter);
        state.putString("process", selected(processSpinner) != null ? selected(processSpinner) : restoredProcess);
        state.putString("infill", infill.getText().toString());
        state.putInt("support", supportSpinner.getSelectedItemPosition()); state.putInt("brim", brimSpinner.getSelectedItemPosition());
        ArrayList<String> files = new ArrayList<>(); for (File file : slicedFiles) files.add(file.getAbsolutePath());
        state.putStringArrayList("slicedFiles", files); state.putStringArrayList("slicedNames", new ArrayList<>(slicedNames));
        if (sliced != null && resultCard.getVisibility() == View.VISIBLE) {
            state.putStringArrayList("plateFacts",new ArrayList<>(plateFacts));
            state.putString("sliced", sliced.getAbsolutePath()); state.putString("resultText", resultText.getText().toString());
        }
        state.putString("slicedName", slicedName);
        if (inspected != null) state.putString("inspected", inspected.toString());
        state.putInt("plate", plate); state.putBoolean("projectSettings", projectSettings);
        if (calibration != null) { state.putString("calibration", calibration); state.putDoubleArray("calibrationRange", calibrationRange); state.putStringArray("calibrationSpec", calibrationSpec); }
        state.putString("customOverrides", new org.json.JSONObject(customOverrides).toString());
        org.json.JSONObject perObject = new org.json.JSONObject();
        try { for (Map.Entry<String, Map<String, String>> entry : objectSettings.entrySet()) perObject.put(entry.getKey(), new org.json.JSONObject(entry.getValue())); }
        catch (org.json.JSONException impossible) { throw new IllegalStateException(impossible); }
        state.putString("objectSettings", perObject.toString());
        if (placements != null) state.putString("placements", placements.toString());
        if (supportBoxes != null) state.putString("supportBoxes", supportBoxes.toString());
        state.putInt("bandStart", bandStart);
        double[] changes = new double[bandChanges.size() * 2]; for (int i = 0; i < bandChanges.size(); i++) { changes[i * 2] = bandChanges.get(i)[0]; changes[i * 2 + 1] = bandChanges.get(i)[1]; }
        state.putDoubleArray("bandChanges", changes);
        if (!slicing && !busy) state.putString("status", status.getText().toString());
        if (tune != null) try { state.putString("tune", tune.json().toString()); state.putBoolean("tuneFound", tuneFound); } catch (org.json.JSONException impossible) { throw new IllegalStateException(impossible); }
    }

    /** Puts back what onSaveInstanceState kept: models, filament slots, quick settings and the last result. */
    private void restore(Bundle saved) {
        restored = saved;
        ArrayList<String> paths = saved.getStringArrayList("models");
        // Only the cache's pick folders are this screen's to clean up, never the models kept with slices or projects.
        if (paths != null) for (String path : paths) { File file = new File(path); if (file.isFile()) { models.add(file); if (file.getAbsolutePath().startsWith(getCacheDir().getAbsolutePath() + File.separator)) ownFolders.add(file.getParentFile()); } }
        int[] assigned = saved.getIntArray("modelSlots");
        if (assigned != null && assigned.length == models.size()) for (int value : assigned) modelSlots.add(value);
        try {
            org.json.JSONArray list = new org.json.JSONArray(saved.getString("slots", "[]"));
            if (list.length() > 0) while (slots.size() > 0) { Slot slot = slots.remove(slots.size() - 1); slotList.removeView(slot.row); }
            for (int i = 0; i < list.length() && i < TrayPlan.MAX_TOOLS; i++) {
                org.json.JSONObject item = list.getJSONObject(i), tray = item.optJSONObject("tray");
                addSlot(tray == null ? null : new TrayPlan.Tray(tray.getInt("canvas_id"), tray.getInt("tray_id"), tray.optString("type"), tray.optString("name"),
                    tray.optString("brand"), TrayPlan.colour(tray.optString("colour"))));
                Slot slot = slots.get(slots.size() - 1);
                slot.wanted = item.optString("preset").isEmpty() ? null : item.optString("preset");
                slot.colour = TrayPlan.colour(item.optString("colour")); showSwatch(slot);
                org.json.JSONObject edits = item.optJSONObject("edits");
                if (edits != null) for (Iterator<String> keys = edits.keys(); keys.hasNext(); ) { String key = keys.next(); slot.edits.put(key, edits.getString(key)); }
                showSlotSettings(slot);
            }
        } catch (org.json.JSONException ignored) { }
        restoredPrinter = saved.getString("printer"); restoredProcess = saved.getString("process");
        infill.setText(saved.getString("infill", ""));
        supportSpinner.setSelection(saved.getInt("support", 0)); brimSpinner.setSelection(saved.getInt("brim", 0));
        slicedName = saved.getString("slicedName");
        String path = saved.getString("sliced");
        if (path != null && new File(path).isFile()) {
            if (saved.getStringArrayList("plateFacts") != null) plateFacts.addAll(saved.getStringArrayList("plateFacts"));
            sliced = new File(path); resultText.setText(saved.getString("resultText", "")); resultCard.setVisibility(View.VISIBLE);
            ArrayList<String> files = saved.getStringArrayList("slicedFiles"), names = saved.getStringArrayList("slicedNames");
            if (files != null && names != null && files.size() == names.size()) for (int i = 0; i < files.size(); i++) { slicedFiles.add(new File(files.get(i))); slicedNames.add(names.get(i)); }
            if (slicedFiles.isEmpty()) { slicedFiles.add(sliced); slicedNames.add(slicedName); }
            uploadPrint.setText(slicedFiles.size() > 1 ? "Upload all " + slicedFiles.size() + " project plates" : "Upload and print…");
            showResultPlates(Math.max(0, slicedFiles.indexOf(sliced)));
        }
        try {
            if (saved.getString("inspected") != null) inspected = new org.json.JSONObject(saved.getString("inspected"));
            if (saved.getString("placements") != null) placements = new org.json.JSONArray(saved.getString("placements"));
            if (saved.getString("supportBoxes") != null) supportBoxes = new org.json.JSONArray(saved.getString("supportBoxes"));
            org.json.JSONObject custom = new org.json.JSONObject(saved.getString("customOverrides", "{}"));
            for (Iterator<String> keys = custom.keys(); keys.hasNext(); ) { String key = keys.next(); customOverrides.put(key, custom.getString(key)); }
            org.json.JSONObject perObject = new org.json.JSONObject(saved.getString("objectSettings", "{}"));
            for (Iterator<String> ids = perObject.keys(); ids.hasNext(); ) {
                String id = ids.next(); org.json.JSONObject values = perObject.getJSONObject(id); Map<String, String> map = new LinkedHashMap<>();
                for (Iterator<String> keys = values.keys(); keys.hasNext(); ) { String key = keys.next(); map.put(key, values.getString(key)); }
                objectSettings.put(id, map);
            }
            showObjectSettings();
        } catch (org.json.JSONException ignored) { }
        plate = saved.getInt("plate", 0); projectSettings = saved.getBoolean("projectSettings", true);
        bandStart = saved.getInt("bandStart", 1); bandChanges.clear();
        double[] changes = saved.getDoubleArray("bandChanges");
        for (int i = 0; changes != null && i + 1 < changes.length; i += 2) bandChanges.add(new double[] {changes[i], changes[i + 1]});
        showBands();
        if (saved.getString("calibration") != null && saved.getStringArray("calibrationSpec") != null) {
            calibration = saved.getString("calibration"); calibrationRange = saved.getDoubleArray("calibrationRange"); calibrationSpec = saved.getStringArray("calibrationSpec"); showCalibration();
        }
        showModels(); showProject(); showLayout(); showSettingsSummary();
        if (saved.getString("status") != null) status.setText(saved.getString("status"));
        Tuning.Trial kept = Tuning.parse(saved.getString("tune"));
        if (kept != null) { tune = kept; showTune(saved.getBoolean("tuneFound", true)); }
    }

    // ------------------------------------------------------------------ tuning
    /** The tuning request being sliced (shown at the top until the slice is done), or null. */
    private Tuning.Trial tune;
    private LinearLayout tuneCard;
    /**
     * Starts from what the file was sliced from (when this phone kept it) and puts the requested changes on top of the
     * presets, as if set by hand: the presets stay as they are, and nothing is sliced until Slice is tapped.
     */
    private void startTuning(Tuning.Trial request) {
        Bundle recipe = SliceRecipe.load(this, request.file);
        if (recipe != null) restore(recipe);
        Map<String, String> process = new LinkedHashMap<>(customOverrides);
        for (Tuning.Change change : request.changes) {
            if (SliceSettingsActivity.FILAMENT_KEYS.contains(change.key)) {
                String[] values = change.to.split(",");
                for (int i = 0; i < slots.size(); i++) { slots.get(i).edits.put(change.key, values[Math.min(i, values.length - 1)].trim()); showSlotSettings(slots.get(i)); }
            } else process.put(change.key, change.to);
        }
        takeOverrides(process);
        tune = request; showTune(recipe != null);
        Diagnostics.note(Diagnostics.SLICER, "tuning: " + request.changes.size() + " change(s), " + (recipe != null ? "from the kept slice" : "no kept slice"));
    }
    private void showTune(boolean found) {
        if (tuneCard != null) content.removeView(tuneCard);
        tuneCard = card("Tuning " + tune.file);
        content.removeView(tuneCard); content.addView(tuneCard, Math.min(2, content.getChildCount()));
        label(tuneCard, "Set from " + (tune.basedOnName.isEmpty() ? "an earlier print" : tune.basedOnName) + ": " + tune.changeWords() + ".", 14, ink, false);
        label(tuneCard, (found ? "Everything else is as that file was sliced. " : "This phone did not keep what that file was sliced from: choose the model again (the changes stay set). ")
            + "The changes are on top of the profiles, which stay as they are; check them in the filament's Settings… and All print settings, then tap Slice. "
            + "The next print of this file is then set against the earlier one.", 12, muted, false);
        tuneFound = found; getIntent().removeExtra(EXTRA_TUNE);
    }
    private boolean tuneFound;

    /** Back: while a slice runs, leaving would cancel it and lose it, so ask first. */
    void leave() {
        if (!slicing) { finish(); return; }
        new AlertDialog.Builder(this).setTitle("Stop slicing?").setMessage("Going back stops the slice that is running, and its result is lost.")
            .setNegativeButton("Keep slicing", null).setPositiveButton("Stop and leave", (d, w) -> { cancelRequested.set(true); finish(); }).show();
    }
    /** Phones before Android 13 have no back-gesture callback API; the system calls this instead. */
    @SuppressWarnings("deprecation") @android.annotation.SuppressLint("GestureBackNavigation")
    @Override public void onBackPressed() { if (Build.VERSION.SDK_INT >= 33) super.onBackPressed(); else leave(); }

    @Override protected void onDestroy() {
        if (current == this) current = null;
        if (isFinishing() && !isChangingConfigurations()) cancelRequested.set(true);
        if (bound) unbindService(connection);
        modelGeneration++; pictures.shutdownNow();
        plateRequest++; plateChecks.shutdownNow();
        super.onDestroy();
    }

    private void build() {
        jumps = new SectionJumps(this,scroll,dark);
        ((LinearLayout)scroll.getParent()).addView(jumps,0,new LinearLayout.LayoutParams(-1,-2));
        LinearLayout modelCard = card("1 · Models");
        modelsLabel = label(modelCard, "STL, 3MF, OBJ, STEP or Draco files, or a ZIP of them. All models share one layout.", 14, muted, false);
        chooseModels = button(modelCard, "Choose model files", () -> {
            Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT); intent.setType("*/*"); intent.addCategory(Intent.CATEGORY_OPENABLE);
            intent.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true); startActivityForResult(intent, PICK_MODELS);
        }, true);
        // The models as rows (tap one for its filament or to remove it), then two short rows of actions; the rarer ones
        // (arranging, model settings, calibration prints, removing several) sit in More…. Their buttons stay as hidden
        // holders, so their state and wording keep working, and the More menu lists the ones that apply.
        modelRows = new LinearLayout(this); modelRows.setOrientation(LinearLayout.VERTICAL); modelCard.addView(modelRows);
        restoreLast = button(modelCard, "Restore your last models and settings", this::restoreLastSelection, false); restoreLast.setVisibility(View.GONE);
        projectBox = new LinearLayout(this); projectBox.setOrientation(LinearLayout.VERTICAL); modelCard.addView(projectBox);
        layoutLabel = label(modelCard, "", 13, muted, false); layoutLabel.setVisibility(View.GONE);
        calibrationLabel = label(modelCard, "", 13, teal, false); calibrationLabel.setVisibility(View.GONE);
        // While a calibration print is chosen, the way back is on the card itself (the Calibration button sits in More…).
        backToModels = button(modelCard, "Back to my models", () -> { calibration = null; showCalibration(); updateButtons(); }, false); backToModels.setVisibility(View.GONE);
        LinearLayout modelActions = buttonRow(); modelCard.addView(modelActions);
        ((LinearLayout) chooseModels.getParent()).removeView(chooseModels);
        LinearLayout.LayoutParams chooseLayout = modelActions.getOrientation() == LinearLayout.VERTICAL ? new LinearLayout.LayoutParams(-1, -2) : new LinearLayout.LayoutParams(0, -2, 1);
        chooseLayout.topMargin = dp(6); modelActions.addView(chooseModels, chooseLayout);   // in line with Edit layout beside it
        editPlate = rowButton(modelActions, "Edit layout…", this::openPlate, false);
        LinearLayout moreActions = buttonRow(); modelCard.addView(moreActions);
        findModels = rowButton(moreActions, "Find online…", () -> startActivityForResult(new Intent(this, ModelSearchActivity.class), FIND_MODELS), false);
        findModels.setContentDescription("Find models online");
        moreModels = rowButton(moreActions, "More…", this::modelMenu, false);
        moreModels.setContentDescription("More: arrange, model settings, calibration prints, remove models");
        LinearLayout holders = new LinearLayout(this); holders.setOrientation(LinearLayout.VERTICAL); holders.setVisibility(View.GONE); modelCard.addView(holders);
        removeModels = button(holders, "Remove models…", this::removeModelsDialog, false); removeModels.setVisibility(View.GONE);
        autoLayout = button(holders, "Drop my layout, arrange automatically", () -> { placements = null; supportBoxes = null; showLayout(); }, false);
        autoLayout.setVisibility(View.GONE);
        arrangeOptions = button(holders, "", this::arrangeDialog, false); showArrangeOptions();
        LinearLayout modelExtrasBox = new LinearLayout(this);
        objectButton = button(modelExtrasBox, "Model settings…", this::chooseObjectSettings, false);
        bandsButton = button(modelExtrasBox, "", this::colourBandsDialog, false); showBands();
        calibrate = button(modelExtrasBox, "Calibration print…", () -> { if (calibration != null) { calibration = null; showCalibration(); updateButtons(); } else chooseCalibration(); }, false);
        modelExtrasBody = modelExtrasBox; modelExtras = section(holders, "Model settings and calibration", modelExtrasBox);

        LinearLayout filamentCard = card("2 · Printer and filaments");
        // The printer and print profile in one line; tap it to change either.
        printerDetails = new LinearLayout(this); printerDetails.setOrientation(LinearLayout.VERTICAL);
        printerSummary = summaryRow(filamentCard, "Printer and print profile", () -> toggle(printerDetails, printerSummary));
        filamentCard.addView(printerDetails); printerDetails.setVisibility(View.GONE);
        label(printerDetails, "Printer", 12, muted, false); printerSpinner = spinner(printerDetails);
        label(printerDetails, "Print profile", 12, muted, false); processSpinner = spinner(printerDetails);
        printerSpinner.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override public void onItemSelected(AdapterView<?> parent, View view, int position, long id) { loadCompatible(selected(printerSpinner)); }
            @Override public void onNothingSelected(AdapterView<?> parent) { }
        });
        TextView filamentsHeading = label(filamentCard, "Filaments", 14, ink, true); ((LinearLayout.LayoutParams) filamentsHeading.getLayoutParams()).topMargin = dp(14);
        label(filamentCard, "Filament 1 is T0, 2 is T1, and so on. Tap one to change it.", 13, muted, false);
        traysNote = label(filamentCard, "", 12, muted, false); traysNote.setVisibility(View.GONE);
        slotList = new LinearLayout(this); slotList.setOrientation(LinearLayout.VERTICAL); filamentCard.addView(slotList);
        LinearLayout slotButtons = buttonRow(); filamentCard.addView(slotButtons);
        addSlot = rowButton(slotButtons, "Add filament", () -> { addSlot(null); showModels(); updateButtons(); }, false); addSlot.setContentDescription("Add a filament");
        removeSlot = rowButton(slotButtons, "Remove last", () -> { removeLastSlot(); showModels(); updateButtons(); }, false); removeSlot.setContentDescription("Remove the last filament");
        fillTrays = button(filamentCard, "Fill from the CANVAS trays", this::fillFromTrays, false);
        modelAssign = new LinearLayout(this); modelAssign.setOrientation(LinearLayout.VERTICAL); filamentCard.addView(modelAssign);
        addSlot(null);

        LinearLayout settingsCard = card("3 · Print settings");
        label(settingsCard, "Leave these on “From profile” to use the print profile's own value.", 13, muted, false);
        // Infill, brim and supports one under the other: side by side, "From profile" wrapped onto two lines in the brim box.
        boolean narrow = true;
        LinearLayout quick = new LinearLayout(this); quick.setOrientation(narrow ? LinearLayout.VERTICAL : LinearLayout.HORIZONTAL); settingsCard.addView(quick, new LinearLayout.LayoutParams(-1, -2));
        LinearLayout infillColumn = column(quick, narrow, 0), brimColumn = column(quick, narrow, dp(12));
        TextView infillLabel = label(infillColumn, "Infill density (%)", 12, muted, false);
        infill = new EditText(this); A11y.labelFor(infillLabel, infill); infill.setHint("From profile"); infill.setHintTextColor(muted); infill.setTextColor(ink); infill.setSingleLine(true);
        infill.setInputType(InputType.TYPE_CLASS_NUMBER); infill.setBackgroundTintList(ColorStateList.valueOf(teal)); infill.setTextSize(16); infill.setMinHeight(dp(52)); infillColumn.addView(infill, new LinearLayout.LayoutParams(-1, -2));
        label(brimColumn, "Brim", 12, muted, false);
        brimSpinner = spinner(brimColumn); fill(brimSpinner, Arrays.asList("From profile", "Off", "Auto", "Outer only"), "From profile");
        label(settingsCard, "Supports", 12, muted, false);
        supportSpinner = spinner(settingsCard); fill(supportSpinner, Arrays.asList(SUPPORT_CHOICES), SUPPORT_CHOICES[0]);
        // Smooth timelapse: the head parks at a corner at each layer change, and the recording takes its picture then.
        android.content.SharedPreferences workshop = getSharedPreferences("workshop-settings", MODE_PRIVATE);
        smoothSwitch = new Switch(this); smoothSwitch.setText("Smooth timelapse: park the head for each layer's picture"); smoothSwitch.setTextColor(ink); smoothSwitch.setTextSize(15);
        smoothSwitch.setMinHeight(dp(52)); smoothSwitch.setSwitchPadding(dp(16)); WorkshopUi.switchColours(smoothSwitch, teal, dark);
        settingsCard.addView(smoothSwitch, new LinearLayout.LayoutParams(-1, -2));
        LinearLayout smoothBox = new LinearLayout(this); smoothBox.setOrientation(LinearLayout.VERTICAL); settingsCard.addView(smoothBox);
        label(smoothBox, "At each layer change the head lifts 0.6 mm, moves to this corner, waits, and returns to exactly where it was. The print's recording takes the picture while it waits (connected on your network). Adds the wait to every layer. Experimental: watch the first layers of a small print.", 12, muted, false);
        label(smoothBox, "Park at", 12, muted, false);
        smoothCorner = spinner(smoothBox); fill(smoothCorner, Arrays.asList(SmoothTimelapse.CORNERS), SmoothTimelapse.CORNERS[Math.max(0, Math.min(SmoothTimelapse.FARTHEST, workshop.getInt("smoothCorner", SmoothTimelapse.FARTHEST)))]);
        label(smoothBox, "Wait there", 12, muted, false);
        List<String> waits = new ArrayList<>(); for (int ms : SmoothTimelapse.WAITS_MS) waits.add(ms / 1000 + " s");
        smoothWait = spinner(smoothBox); fill(smoothWait, waits, waits.get(Math.max(0, Math.min(waits.size() - 1, workshop.getInt("smoothWait", 1)))));
        WorkshopUi.chipsFor(smoothWait, teal, buttonColor, ink, dark);
        smoothCompare = new Switch(this); smoothCompare.setText("Also take a set with the head far from the camera, to compare"); smoothCompare.setTextColor(ink); smoothCompare.setTextSize(14);
        smoothCompare.setMinHeight(dp(52)); smoothCompare.setSwitchPadding(dp(16)); WorkshopUi.switchColours(smoothCompare, teal, dark);
        smoothCompare.setChecked(workshop.getBoolean("smoothCompare", false));
        smoothCompare.setOnCheckedChangeListener((v, on) -> { if (!selfTest) workshop.edit().putBoolean("smoothCompare", on).apply(); });
        smoothBox.addView(smoothCompare, new LinearLayout.LayoutParams(-1, -2));
        label(smoothBox, "Each layer then gets two pictures: one parked, and one while it prints with the head at the far side of the layer. The recording keeps them as two sets, each with its own timelapse video.", 12, muted, false);
        smoothSwitch.setOnCheckedChangeListener((v, on) -> { smoothBox.setVisibility(on ? View.VISIBLE : View.GONE); if (!selfTest) workshop.edit().putBoolean("smoothTimelapse", on).apply(); updateButtons(); });
        smoothSwitch.setChecked(workshop.getBoolean("smoothTimelapse", false)); smoothBox.setVisibility(smoothSwitch.isChecked() ? View.VISIBLE : View.GONE);
        settingsSummary = label(settingsCard, "", 13, muted, false);
        // Every other setting, one tap away (a fold around this single button only added a tap).
        allSettings = button(settingsCard, "All print settings…", this::openSettings, false);
        showSettingsSummary();

        LinearLayout sliceCard = actionBar; actionBar.setVisibility(View.VISIBLE);
        status = A11y.polite(label(sliceCard, "Loading profiles…", 14, ink, false)); status.setPadding(0, dp(2), 0, dp(2)); status.setMaxLines(5); // the Slice bar stays on screen whatever the message
        progress = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal); progress.setMax(100); progress.setProgressTintList(ColorStateList.valueOf(teal));
        progress.setVisibility(View.GONE); sliceCard.addView(progress, new LinearLayout.LayoutParams(-1, dp(12)));
        sliceHint = label(sliceCard, "", 12, muted, false); sliceHint.setVisibility(View.GONE); sliceHint.setMinHeight(dp(48)); sliceHint.setGravity(android.view.Gravity.CENTER_VERTICAL);
        sliceHint.setOnClickListener(v -> { if (hintAction != null) hintAction.run(); });
        LinearLayout row = buttonRow(); sliceCard.addView(row);
        slice = rowButton(row, "Slice", this::startSlice, true);
        cancel = rowButton(row, "Cancel", () -> { cancelRequested.set(true); status.setText("Cancelling…"); }, false);

        resultCard = card("4 · Result"); resultCard.setVisibility(View.GONE);
        preview = new ImageView(this); preview.setContentDescription("Preview image embedded in the G-code"); preview.setScaleType(ImageView.ScaleType.FIT_CENTER);
        preview.setVisibility(View.GONE); // added below the actions, so Upload and print stays near the summary

        resultPlateBox = new LinearLayout(this); resultPlateBox.setOrientation(LinearLayout.VERTICAL); resultPlateBox.setVisibility(View.GONE); resultCard.addView(resultPlateBox);
        label(resultPlateBox, "Project plate to preview, save or send", 12, muted, false);
        resultPlate = spinner(resultPlateBox);
        resultPlate.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override public void onItemSelected(AdapterView<?> p, View v, int position, long id) { if (position >= 0 && position < slicedFiles.size() && !slicedFiles.get(position).equals(sliced)) showResultPlate(position); }
            @Override public void onNothingSelected(AdapterView<?> p) { }
        });
        plateSummary = label(resultCard,"",18,teal,true);
        plateNotes = label(resultCard,"",13,ink,false);
        plateNotes.setVisibility(View.GONE);
        resultText = label(resultCard,"",14,ink,false); resultText.setTextIsSelectable(true);
        // Keep warnings above the upload action even for multiple plates.
        uploadPrint = button(resultCard, "Upload and print…", this::uploadAndPrint, true);
        printerHint = label(resultCard, "", 12, muted, false);
        printerFix = button(resultCard, "Open Settings (the file waits in Files)", this::openSettingsTab, false);
        LinearLayout look = buttonRow(); resultCard.addView(look);
        rowButton(look, "Preview toolpath", () -> startActivity(new Intent(this, GcodeViewerActivity.class)
            .putExtra(GcodeViewerActivity.EXTRA_FILE, sliced.getAbsolutePath()).putExtra(GcodeViewerActivity.EXTRA_NAME, slicedName)), false);
        rowButton(look, "Layer charts", () -> { if (sliced != null && sliced.isFile()) startActivity(new Intent(this, LayerChartsActivity.class).putExtra(LayerChartsActivity.EXTRA_FILE, sliced.getAbsolutePath()).putExtra(LayerChartsActivity.EXTRA_NAME, slicedName)); }, false);
        LinearLayout keep = buttonRow(); resultCard.addView(keep);
        saveCopy = rowButton(keep, "Save to phone…", () -> {
            Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT); intent.addCategory(Intent.CATEGORY_OPENABLE);
            intent.setType("application/octet-stream"); intent.putExtra(Intent.EXTRA_TITLE, slicedName); startActivityForResult(intent, SAVE);
        }, false);
        useInFiles = rowButton(keep, "Send to Files", () -> {
            Intent handOver = new Intent().putExtra(RESULT_FILE, sliced.getAbsolutePath()).putExtra(RESULT_NAME, slicedName);
            if (getCallingActivity() != null) setResult(RESULT_OK, handOver);
            else startActivity(handOver.setClass(this, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP)); // opened from another app
            finish();
        }, false);
        useInFiles.setContentDescription("Send to the Files tab");
        resultCard.addView(preview, new LinearLayout.LayoutParams(-1, dp(160)));
        jumps.add("Models",modelCard,null);
        jumps.add("Filament",filamentCard,null);
        jumps.add("Settings",settingsCard,null);
        jumps.add("Result",resultCard,null);

        updateButtons();
    }

    private void loadPresets() {
        busy = true; updateButtons();
        worker.execute(() -> {
            try {
                engine(getApplicationContext());
                String[] printers = engine.presets(NativeSlicer.PRINTER, null);
                main.post(() -> {
                    if (isDestroyed()) return;
                    busy = slicing;
                    if (!slicing && (restored == null || restored.getString("status") == null)) status.setText("Ready.");
                    fill(printerSpinner, Arrays.asList(printers), restoredPrinter != null && Arrays.asList(printers).contains(restoredPrinter) ? restoredPrinter : settings.getString("slicePrinter", DEFAULT_PRINTER));
                    updateButtons();
                });
            } catch (Exception failure) {
                Diagnostics.note(Diagnostics.SLICER, "presets failed to load: " + failure.getMessage());
                main.post(() -> { if (!isDestroyed()) { busy = false; status.setText("The slicer could not start: " + failure.getMessage()); status.setTextColor(error); updateButtons(); } });
            }
        });
    }

    private void loadCompatible(String printer) {
        if (printer == null) return;
        busy = true; updateButtons();
        worker.execute(() -> {
            String[] processes, filaments; String problem = null;
            try { processes = engine.presets(NativeSlicer.PROCESS, printer); filaments = engine.presets(NativeSlicer.FILAMENT, printer); }
            catch (RuntimeException failure) {
                processes = new String[0]; filaments = new String[0];
                problem = "The profiles for " + printer + " could not be loaded" + (failure.getMessage() == null ? "." : ": " + failure.getMessage());
                Diagnostics.note(Diagnostics.SLICER, "compatible presets failed to load: " + failure.getClass().getSimpleName());
            }
            if (problem == null && (processes.length == 0 || filaments.length == 0)) {
                problem = "The slicer found no " + (processes.length == 0 ? "print" : "filament") + " profiles for " + printer + ".";
                Diagnostics.note(Diagnostics.SLICER, "compatible presets empty: " + processes.length + " print, " + filaments.length + " filament");
            }
            String[] p = processes, f = filaments; String why = problem;
            main.post(() -> {
                if (isDestroyed()) return;
                busy = slicing; presetProblem = why;
                String process = restoredProcess != null && Arrays.asList(p).contains(restoredProcess) ? restoredProcess : remembered(p, "sliceProcess", "0.20mm Standard");
                restoredProcess = null;
                fill(processSpinner, Arrays.asList(p), process);
                filamentPresets = f;
                for (int i = 0; i < slots.size(); i++) {
                    Slot slot = slots.get(i); String current = selected(slot.preset);
                    String preferred = slot.wanted != null && Arrays.asList(f).contains(slot.wanted) ? slot.wanted : slot.source != null ? TrayPlan.preset(slot.source, Arrays.asList(f), null) : null;
                    slot.wanted = null;
                    if (preferred == null) preferred = current != null && Arrays.asList(f).contains(current) ? current : remembered(f, i == 0 ? "sliceFilament" : "sliceFilament" + (i + 1), "Elegoo PLA @");
                    fill(slot.preset, Arrays.asList(f), preferred);
                }
                updateButtons();
            });
        });
    }

    /** Set up for the self-test print: its choices are for this slice only, so the person's own defaults are left as they were. */
    private boolean selfTest;
    /** The self-test print (SelfTest): its block, with every measured feature on. Slicing and printing stay the person's taps. */
    private void setUpSelfTest() {
        if (isDestroyed()) return;
        File block;
        try { block = SelfTest.model(new File(getFilesDir(), "selftest")); }
        catch (IOException failed) { status.setText("The self-test block could not be written: " + failed.getClass().getSimpleName()); status.setTextColor(error); return; }
        selfTest = true;
        smoothSwitch.setChecked(true); smoothCompare.setChecked(true);
        smoothCorner.setSelection(SmoothTimelapse.FARTHEST); smoothWait.setSelection(1);
        infill.setText(String.valueOf(SelfTest.INFILL)); supportSpinner.setSelection(1);
        importModels(new ArrayList<>(Collections.singletonList(Uri.fromFile(block))));
        new AlertDialog.Builder(this).setTitle("Self-test print").setMessage(SelfTest.ABOUT + "\n\nSmooth timelapse, the comparison set, the position probe (layer " + (SelfTest.PROBE_LAYER + 1) + "), 15 % infill and no supports are set for this slice only.")
            .setPositiveButton("OK", null).show();
    }

    /** The park corner (0-3): the one chosen, or the one farthest from the camera that takes the pictures (its position as set). */
    private int smoothCornerNow() {
        int choice = Math.max(0, smoothCorner.getSelectedItemPosition());
        if (choice != SmoothTimelapse.FARTHEST) return choice;
        double[] camera = GcodeViewerActivity.cameraFor(getSharedPreferences("viewer-hints", MODE_PRIVATE), 0, PictureSettings.camera(this));
        return SmoothTimelapse.farthestCorner(camera[0], camera[1]);
    }
    /** The quick settings as config overrides, or null when one is invalid (the status line says why). */
    private Map<String, String> quickOverrides() {
        Map<String, String> overrides = new LinkedHashMap<>();
        String density = infill.getText().toString().trim();
        if (!density.isEmpty()) {
            int value; try { value = Integer.parseInt(density); } catch (NumberFormatException e) { value = -1; }
            if (value < 0 || value > 100) { status.setText("Infill density must be 0 to 100."); status.setTextColor(error); return null; }
            overrides.put("sparse_infill_density", value + "%");
        }
        switch (supportSpinner.getSelectedItemPosition()) {
            case 1: overrides.put("enable_support", "0"); break;
            case 2: overrides.put("enable_support", "1"); overrides.put("support_type", "normal(auto)"); break;
            case 3: overrides.put("enable_support", "1"); overrides.put("support_type", "tree(auto)"); break;
            case 4: overrides.put("enable_support", "1"); overrides.put("support_type", "normal(manual)"); break;
            case 5: overrides.put("enable_support", "1"); overrides.put("support_type", "tree(manual)"); break;
            default: break;
        }
        if (smoothSwitch != null && smoothSwitch.isChecked()) {
            int choice = Math.max(0, smoothCorner.getSelectedItemPosition()), corner = smoothCornerNow(), wait = SmoothTimelapse.WAITS_MS[Math.max(0, smoothWait.getSelectedItemPosition())];
            if (!selfTest) getSharedPreferences("workshop-settings", MODE_PRIVATE).edit().putInt("smoothCorner", choice).putInt("smoothWait", Math.max(0, smoothWait.getSelectedItemPosition())).apply();
            overrides.put("time_lapse_gcode", SmoothTimelapse.gcode(corner, wait) + (selfTest ? "\n" + SelfTest.probeGcode() : ""));
        }
        switch (brimSpinner.getSelectedItemPosition()) {
            case 1: overrides.put("brim_type", "no_brim"); break;
            case 2: overrides.put("brim_type", "auto_brim"); break;
            case 3: overrides.put("brim_type", "outer_only"); break;
            default: break;
        }
        return overrides;
    }

    /** Settings from the settings screen go back into the quick settings where those can show them. */
    private void takeOverrides(Map<String, String> overrides) {
        customOverrides.clear(); customOverrides.putAll(overrides);
        String density = customOverrides.get("sparse_infill_density");
        if (density != null && density.matches("\\d{1,3}%")) { infill.setText(density.substring(0, density.length() - 1)); customOverrides.remove("sparse_infill_density"); }
        else infill.setText("");
        String support = customOverrides.get("enable_support"), type = customOverrides.get("support_type");
        int supportChoice = 0;
        if ("0".equals(support) && type == null) supportChoice = 1;
        else if ("1".equals(support) && "normal(auto)".equals(type)) supportChoice = 2;
        else if ("1".equals(support) && "tree(auto)".equals(type)) supportChoice = 3;
        else if ("1".equals(support) && "normal(manual)".equals(type)) supportChoice = 4;
        else if ("1".equals(support) && "tree(manual)".equals(type)) supportChoice = 5;
        if (supportChoice > 0) { customOverrides.remove("enable_support"); customOverrides.remove("support_type"); }
        supportSpinner.setSelection(supportChoice);
        int brimChoice = Arrays.asList("", "no_brim", "auto_brim", "outer_only").indexOf(customOverrides.getOrDefault("brim_type", ""));
        if (brimChoice > 0) customOverrides.remove("brim_type");
        brimSpinner.setSelection(Math.max(0, brimChoice));
        showSettingsSummary();
    }

    private void showSettingsSummary() {
        settingsSummary.setText(customOverrides.isEmpty() ? "Everything else follows the print profile." : (customOverrides.size() == 1 ? "1 more setting" : customOverrides.size() + " more settings") + " changed in All print settings.");
        settingsSummary.setTextColor(customOverrides.isEmpty() ? muted : teal);
    }

    /** What to slice: presets, filament slots, settings, 3MF plate and the layout. Null when something is missing or invalid. */
    private NativeSlicer.Selection selection(boolean withPlacements) {
        String printer = selected(printerSpinner), process = selected(processSpinner);
        List<String> filaments = new ArrayList<>();
        for (Slot slot : slots) filaments.add(selected(slot.preset));
        if (printer == null || process == null || filaments.contains(null)) return null;
        Map<String, String> quick = quickOverrides();
        if (quick == null) return null;
        NativeSlicer.Selection selection = new NativeSlicer.Selection(printer, process, filaments);
        for (Slot slot : slots) selection.colours.add(slot.colour);
        int[] assignment = new int[models.size()];
        for (int i = 0; i < assignment.length; i++) assignment[i] = slots.size() > 1 && i < modelSlots.size() ? modelSlots.get(i) : 0;
        selection.modelFilaments = assignment;
        selection.overrides.putAll(customOverrides); selection.overrides.putAll(quick);
        for (Slot slot : slots) selection.filamentOverrides.add(new LinkedHashMap<>(slot.edits));
        if (calibration == null) for (Map.Entry<String, Map<String, String>> entry : objectSettings.entrySet()) selection.objectSettings.put(entry.getKey(), new LinkedHashMap<>(entry.getValue()));
        if (calibration != null) { selection.calibration = calibration; selection.calibrationStart = calibrationRange[0]; selection.calibrationEnd = calibrationRange[1]; selection.calibrationStep = calibrationRange[2]; }
        selection.plate = plate == ALL_PLATES ? 1 : plate; selection.projectSettings = projectSettings && project() != null;
        selection.arrangeRotate = settings.getBoolean("arrangeRotate", false); selection.arrangeShrink = settings.getBoolean("arrangeShrink", false);
        selection.arrangeMinScale = settings.getInt("arrangeMinPercent", 50) / 100.0; selection.arrangeSpacing = settings.getFloat("arrangeSpacing", -1);
        if (withPlacements && placements != null)
            for (int i = 0; i < placements.length(); i++) {
                org.json.JSONObject p = placements.optJSONObject(i);
                org.json.JSONArray down = p.optJSONArray("down"), stretch = p.optJSONArray("stretch");
                selection.placements.add(new double[] {p.optInt("file"), p.optInt("object"), p.optDouble("x"), p.optDouble("y"), p.optDouble("rotation"), p.optDouble("scale", 1),
                    down == null ? 0 : down.optDouble(0), down == null ? 0 : down.optDouble(1), down == null ? 0 : down.optDouble(2),
                    stretch == null ? 1 : stretch.optDouble(0, 1), stretch == null ? 1 : stretch.optDouble(1, 1), stretch == null ? 1 : stretch.optDouble(2, 1),
                    Math.min(p.optInt("slot", 0), slots.size())});
            }
        if (withPlacements && placements != null && supportBoxes != null) selection.supportBoxes.addAll(supportBoxes(supportBoxes));
        if (calibration == null) selection.heightRanges.addAll(bands(bandStart, bandChanges));
        return selection;
    }

    // ------------------------------------------------------------------ Colour by height
    /** Colour by height: the filament to start with (1-based), and each change {height mm, filament} going up. */
    private int bandStart = 1;
    private final List<double[]> bandChanges = new ArrayList<>();
    private Button bandsButton;
    /** Above the tallest model: the last band goes to the top (the engine stops it at each model's height). */
    static final double TOP = 10_000;

    /** The bands for the engine, {from, to, filament}, from a start filament and changes going up. Pure, for tests. */
    static List<double[]> bands(int start, List<double[]> changes) {
        List<double[]> out = new ArrayList<>();
        if (changes.isEmpty()) return out;
        List<double[]> sorted = new ArrayList<>(changes); sorted.sort((a, b) -> Double.compare(a[0], b[0]));
        double from = 0; int slot = start;
        for (double[] change : sorted) {
            if (change[0] > from) out.add(new double[] {from, change[0], slot});
            from = Math.max(from, change[0]); slot = (int) change[1];
        }
        out.add(new double[] {from, TOP, slot});
        return out;
    }

    private void showBands() {
        if (bandsButton == null) return;
        if (bandChanges.isEmpty()) { bandsButton.setText("Colour by height…"); return; }
        StringBuilder words = new StringBuilder("Colour by height: filament ").append(bandStart);
        List<double[]> sorted = new ArrayList<>(bandChanges); sorted.sort((a, b) -> Double.compare(a[0], b[0]));
        for (double[] c : sorted) words.append(", ").append((int) c[1]).append(" at ").append(trimNumber(c[0])).append(" mm");
        bandsButton.setText(words.append("…"));
    }

    /** Start filament and the changes going up; every model on the plate changes at the same heights from its own bottom. */
    private void colourBandsDialog() {
        if (slots.size() < 2) {
            new AlertDialog.Builder(this).setTitle("Colour by height")
                .setMessage("Each height band prints in its own filament, so set up at least two filaments first (2 · Printer and filaments, Add).")
                .setPositiveButton("OK", null).show();
            return;
        }
        List<String> names = new ArrayList<>();
        for (int i = 0; i < slots.size(); i++) { String preset = selected(slots.get(i).preset); names.add("Filament " + (i + 1) + (preset == null ? "" : " · " + preset.replaceFirst(" @.*$", ""))); }
        LinearLayout body = new LinearLayout(this); body.setOrientation(LinearLayout.VERTICAL); body.setPadding(dp(20), dp(8), dp(20), 0);
        label(body, "Heights are from the bottom of each model; every model on the plate changes at the same heights. The slicer makes the filament change at the nearest layer.", 13, muted, false);
        label(body, "Start with", 12, muted, false);
        Spinner start = spinner(body); fill(start, names, names.get(Math.max(0, Math.min(names.size() - 1, bandStart - 1))));
        LinearLayout rows = new LinearLayout(this); rows.setOrientation(LinearLayout.VERTICAL); body.addView(rows);
        List<EditText> heights = new ArrayList<>(); List<Spinner> picks = new ArrayList<>();
        java.util.function.BiConsumer<Double, Integer> addRow = (height, slot) -> {
            LinearLayout row = new LinearLayout(this); row.setOrientation(LinearLayout.HORIZONTAL); row.setGravity(android.view.Gravity.CENTER_VERTICAL);
            TextView at = new TextView(this); at.setText("At"); at.setTextColor(ink); row.addView(at);
            EditText mm = new EditText(this); mm.setInputType(android.text.InputType.TYPE_CLASS_NUMBER | android.text.InputType.TYPE_NUMBER_FLAG_DECIMAL);
            mm.setText(height == null ? "" : trimNumber(height)); mm.setTextColor(ink); mm.setMinWidth(dp(72)); mm.setContentDescription("Height in millimetres");
            row.addView(mm);
            TextView then = new TextView(this); then.setText("mm →"); then.setTextColor(ink); row.addView(then);
            Spinner pick = new Spinner(this); pick.setBackgroundTintList(ColorStateList.valueOf(teal)); row.addView(pick, new LinearLayout.LayoutParams(0, dp(48), 1));
            fill(pick, names, names.get(Math.max(0, Math.min(names.size() - 1, slot - 1)))); A11y.name(pick, () -> "Filament from that height");
            Button remove = new Button(this); remove.setText("✕"); remove.setAllCaps(false); remove.setContentDescription("Remove this change");
            remove.setOnClickListener(v -> { int i = heights.indexOf(mm); if (i >= 0) { heights.remove(i); picks.remove(i); } rows.removeView(row); });
            row.addView(remove, new LinearLayout.LayoutParams(dp(48), dp(48)));
            heights.add(mm); picks.add(pick); rows.addView(row);
        };
        List<double[]> sorted = new ArrayList<>(bandChanges); sorted.sort((a, b) -> Double.compare(a[0], b[0]));
        for (double[] c : sorted) addRow.accept(c[0], (int) c[1]);
        Button add = new Button(this); add.setText("Add a change"); add.setAllCaps(false);
        add.setOnClickListener(v -> {
            double last = 0; for (EditText e : heights) try { last = Math.max(last, Double.parseDouble(e.getText().toString().trim())); } catch (NumberFormatException ignored) { }
            int next = picks.isEmpty() ? start.getSelectedItemPosition() + 2 : picks.get(picks.size() - 1).getSelectedItemPosition() + 2;
            addRow.accept(last + 2, next > names.size() ? 1 : next);
        });
        body.addView(add);
        if (sorted.isEmpty()) addRow.accept(2.0, Math.min(2, names.size()));
        ScrollView scroll = new ScrollView(this); scroll.addView(body);
        AlertDialog dialog = new AlertDialog.Builder(this).setTitle("Colour by height").setView(scroll)
            .setNeutralButton("Turn off", (d, w) -> { bandChanges.clear(); showBands(); })
            .setNegativeButton("Cancel", null).setPositiveButton("Save", null).create();
        dialog.setOnShowListener(d -> dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            List<double[]> read = new ArrayList<>();
            for (int i = 0; i < heights.size(); i++) {
                double h; try { h = Double.parseDouble(heights.get(i).getText().toString().trim().replace(',', '.')); } catch (NumberFormatException bad) { h = -1; }
                if (!(h > 0)) { heights.get(i).setError("A height above 0 mm"); return; }
                read.add(new double[] {h, picks.get(i).getSelectedItemPosition() + 1});
            }
            bandStart = start.getSelectedItemPosition() + 1;
            bandChanges.clear(); bandChanges.addAll(read); showBands(); dialog.dismiss();
        }));
        dialog.show();
    }

    /** The plate view's boxes as the engine's {enforcer, center x, y, z, size x, y, z}; malformed ones are left out. */
    static List<double[]> supportBoxes(org.json.JSONArray boxes) {
        List<double[]> out = new ArrayList<>();
        for (int i = 0; boxes != null && i < boxes.length(); i++) {
            org.json.JSONObject b = boxes.optJSONObject(i); if (b == null) continue;
            org.json.JSONArray c = b.optJSONArray("center"), k = b.optJSONArray("size");
            if (c == null || k == null || c.length() != 3 || k.length() != 3) continue;
            double[] box = {"enforcer".equals(b.optString("kind")) ? 1 : 0, c.optDouble(0), c.optDouble(1), c.optDouble(2), k.optDouble(0), k.optDouble(1), k.optDouble(2)};
            boolean fine = true; for (int j = 1; j < 7; j++) fine &= Double.isFinite(box[j]) && (j < 4 || box[j] >= 0.1);
            if (fine) out.add(box);
        }
        return out;
    }

    /** Rough peak memory of this slice, or null before the models were inspected. */
    private SliceEstimate estimate(NativeSlicer.Selection selection) {
        if (inspected == null) return null;
        Map<String, Double> scales = null;
        if (!selection.placements.isEmpty()) {
            scales = new HashMap<>();
            for (double[] p : selection.placements) scales.merge((int) p[0] + ":" + (int) p[1], p[5] * (p.length >= 12 ? Math.max(p[9], Math.max(p[10], p[11])) : 1), Math::max);
        }
        double layer = 0.2;
        try { if (selection.overrides.containsKey("layer_height")) layer = Double.parseDouble(selection.overrides.get("layer_height")); } catch (NumberFormatException ignored) { }
        return SliceEstimate.of(inspected, scales, layer);
    }

    private void startSlice() {
        NativeSlicer.Selection selection = selection(true);
        if ((models.isEmpty() && calibration == null) || selection == null) return;
        // Model files can disappear from the phone's cache (Android clears it when storage runs low): say so instead of failing to load.
        List<String> gone = new ArrayList<>(); if (calibration == null) for (File model : models) if (!model.isFile() || model.length() == 0) gone.add(model.getName());
        if (!gone.isEmpty()) {
            status.setText("These model files are no longer on the phone: " + String.join(", ", gone) + ". Remove them and choose them again (Choose model files).");
            status.setTextColor(error); return;
        }
        String printer = selection.printer, process = selection.process;
        List<String> filaments = new ArrayList<>(selection.filaments), colours = new ArrayList<>(selection.colours);
        TrayPlan plan = plan();
        // Warn before a slice that likely needs more memory than the phone has free; Android would close the app.
        SliceEstimate need = calibration != null ? null : estimate(selection);
        android.app.ActivityManager.MemoryInfo memory = new android.app.ActivityManager.MemoryInfo();
        ((android.app.ActivityManager) getSystemService(ACTIVITY_SERVICE)).getMemoryInfo(memory);
        if (need != null && need.risky(memory.availMem) && !largeConfirmed) {
            new AlertDialog.Builder(this).setTitle("This is a big slice")
                .setMessage(String.format(Locale.getDefault(), "Slicing these models may need %s of memory; the phone has about %d MB free. Android may close the app while it slices.\n\nClose other apps, use fewer copies or a smaller scale, or try anyway.",
                    need.describe(), memory.availMem / (1024 * 1024)))
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Slice anyway", (d, w) -> { largeConfirmed = true; startSlice(); largeConfirmed = false; }).show();
            return;
        }
        SharedPreferences.Editor remember = settings.edit().putString("slicePrinter", printer).putString("sliceProcess", process);
        for (int i = 0; i < filaments.size(); i++) remember.putString(i == 0 ? "sliceFilament" : "sliceFilament" + (i + 1), filaments.get(i));
        remember.apply();
        String base = calibration != null ? "calibration_" + calibrationSpec[0] + (calibrationSpec[2].isEmpty() ? "" : "_" + trimNumber(calibrationRange[0]) + "-" + trimNumber(calibrationRange[1]))
            : models.get(0).getName().replaceFirst("\\.[^.]+$", "");
        slicedName = (models.size() > 1 && calibration == null ? base + "_plate" : base) + ".gcode";
        File outputDir = new File(getCacheDir(), "sliced"); outputDir.mkdirs();
        // One plate, or every plate of the project with a G-code each.
        List<Integer> plates = new ArrayList<>();
        if (plate == ALL_PLATES && calibration == null) for (int p = 1; p <= projectPlates(); p++) plates.add(p); else plates.add(plate == ALL_PLATES ? 1 : plate);
        List<String> names = new ArrayList<>(); List<File> outputs = new ArrayList<>();
        for (int p : plates) {
            String fileName = plates.size() > 1 ? base + "_plate" + p + ".gcode" : slicedName;
            names.add(fileName); outputs.add(new File(outputDir, fileName));
        }
        List<File> input = calibration != null ? new ArrayList<>() : new ArrayList<>(models);
        busy = true; cancelRequested.set(false); clearResult(); progress.setProgress(0); progress.setVisibility(View.VISIBLE);
        status.setTextColor(ink); status.setText("Slicing…"); updateButtons();
        slicing = true; slicingPercent = 0; slicingText = "Slicing…";
        StringBuilder inputs = new StringBuilder();
        for (File model : input) inputs.append(inputs.length() > 0 ? ", " : "").append(model.getName()).append(" (").append(size(model.length())).append(")");
        String setup = inputs + " · " + process + " · " + filaments.size() + " filament(s)" + (selection.overrides.isEmpty() ? "" : " · " + selection.overrides.size() + " override(s)")
            + (plate == ALL_PLATES ? " · all " + plates.size() + " project plates" : selection.plate > 0 ? " · project plate " + selection.plate : "") + (selection.placements.isEmpty() ? "" : " · " + selection.placements.size() + " placed cop(ies)")
            + (need == null ? "" : " · estimated " + need.describe());
        markRunning(setup); saveSelection(); keepAwake(true);
        // What this slice is made from, kept with it so it can be sliced again with changes (Tuning).
        Bundle recipe = calibration == null && !selfTest ? new Bundle() : null;
        if (recipe != null) saveState(recipe);
        long started = System.currentTimeMillis();
        worker.execute(() -> {
            try {
                List<NativeSlicer.Result> results = new ArrayList<>();
                for (int i = 0; i < plates.size(); i++) {
                    String prefix = plates.size() > 1 ? "Project plate " + plates.get(i) + " of " + plates.size() + " · " : "";
                    int part = i, count = plates.size();
                    if (plates.size() > 1 || plate == ALL_PLATES) selection.plate = plates.get(i);
                    results.add(engine.slice(input, selection, outputs.get(i), (percent, text) -> {
                        int overall = (part * 100 + percent) / count;
                        main.post(() -> {
                            slicingPercent = overall; if (!cancelRequested.get()) slicingText = prefix + percent + "% · " + text;
                            SliceActivity screen = current;
                            if (screen != null && !screen.isDestroyed()) { screen.progress.setProgress(overall); if (!cancelRequested.get()) screen.status.setText(slicingText); }
                        });
                        return !cancelRequested.get();
                    }));
                }
                long elapsed = System.currentTimeMillis() - started;
                double seconds = 0, grams = 0; for (NativeSlicer.Result r : results) { seconds += r.printSeconds; grams += r.filamentGrams; }
                Diagnostics.note(Diagnostics.SLICER, String.format(Locale.ROOT, "sliced in %.1f s · %s · estimate %s, %.1f g · %s",
                    elapsed / 1000.0, setup, duration(seconds), grams, Diagnostics.memory()));
                clearRunning();
                // Out of the cache at once: a clean-up, a kill or a failed upload later cannot take a finished slice away.
                List<File> kept = new ArrayList<>();
                for (int i = 0; i < results.size(); i++) {
                    try { kept.add(SliceStore.keep(getApplicationContext(), results.get(i).gcode, names.get(i))); }
                    catch (IOException failure) { kept.add(results.get(i).gcode); }
                }
                // Grams per filament from each file's closing notes, for spool tracking in print setup.
                List<double[]> toolGrams = new ArrayList<>(); for (File file : kept) toolGrams.add(SlicedMaterials.gramsFromTail(file));
                main.post(() -> { slicing = false; SliceActivity screen = current; if (screen != null && !screen.isDestroyed()) screen.finished(results, kept, plates, names, elapsed, printer, process, filaments, colours, plan, toolGrams); });
                if (recipe != null) SliceRecipe.keep(getApplicationContext(), names, recipe, input);
            } catch (IOException failure) {
                long elapsed = System.currentTimeMillis() - started;
                boolean cancelled = cancelRequested.get();
                Diagnostics.note(Diagnostics.SLICER, String.format(Locale.ROOT, "%s after %.1f s · %s · %s", cancelled ? "cancelled" : "failed: " + failure.getMessage(), elapsed / 1000.0, setup, Diagnostics.memory()));
                clearRunning();
                main.post(() -> {
                    slicing = false;
                    SliceActivity screen = current;
                    if (screen == null || screen.isDestroyed()) return;
                    screen.busy = false; screen.progress.setVisibility(View.GONE);
                    screen.status.setText(cancelled ? "Slicing cancelled." : "Slicing failed: " + failure.getMessage());
                    screen.status.setTextColor(cancelled ? screen.ink : screen.error); screen.updateButtons();
                });
            }
        });
    }

    /** The filament price set on History (0 = none). */
    private double pricePerKg() { try { return Double.parseDouble(getSharedPreferences("workshop-settings", MODE_PRIVATE).getString("filamentPricePerKg", "0")); } catch (NumberFormatException none) { return 0; } }
    private void finished(List<NativeSlicer.Result> results, List<File> files, List<Integer> plates, List<String> names, long elapsedMs, String printer, String process,
                          List<String> filaments, List<String> colours, TrayPlan plan, List<double[]> grams) {
        busy = false; progress.setVisibility(View.GONE);
        slicedFiles.clear(); slicedNames.clear(); plateFacts.clear();
        for (NativeSlicer.Result r : results) plateFacts.add(describePlate(r,pricePerKg()));
        for (int i = 0; i < results.size(); i++) { slicedFiles.add(files.get(i)); slicedNames.add(names.get(i)); }
        sliced = slicedFiles.get(0); slicedName = slicedNames.get(0);
        // The print setup dialog offers this plan for a printer file of the same name.
        SharedPreferences.Editor plans = getSharedPreferences(TRAY_PLANS, MODE_PRIVATE).edit();
        TrayPlan withNeeds = plan.withNeeds(filaments, colours);
        for (int i = 0; i < names.size(); i++) plans.putString(GcodeLibrary.safeName(names.get(i)), withNeeds.withGrams(i < grams.size() ? grams.get(i) : null).toJson());
        plans.apply();
        // The recording looks for the head at this corner to take each layer's picture (or forgets an earlier park for these names).
        boolean smooth = smoothSwitch != null && smoothSwitch.isChecked();
        SmoothTimelapse.remember(this, names, smoothCornerNow(), SmoothTimelapse.WAITS_MS[Math.max(0, smoothWait.getSelectedItemPosition())], smooth,
            smooth && smoothCompare != null && smoothCompare.isChecked());
        status.setText(String.format(Locale.getDefault(), "Sliced %sin %.1f s.", results.size() > 1 ? results.size() + " project plates " : "", elapsedMs / 1000.0));
        StringBuilder text = new StringBuilder();
        for (int i = 0; i < results.size(); i++) {
            NativeSlicer.Result result = results.get(i);
            if (results.size() > 1) text.append("Project plate ").append(plates.get(i)).append(": ");
            text.append(names.get(i)).append("\n");
            text.append("Estimated print time: ").append(duration(result.printSeconds)).append("\n");
            String cost = PrintStats.cost(result.filamentGrams, pricePerKg());
            text.append(String.format(Locale.getDefault(), "Filament: %.1f g (%.2f m)%s\n", result.filamentGrams, result.filamentMm / 1000.0, cost.isEmpty() ? "" : " · about " + cost));
            for (String warning : result.warnings) text.append("Warning: ").append(warning).append("\n");
            if (results.size() > 1) text.append("\n");
        }
        text.append(printer).append("\n").append(process);
        for (int i = 0; i < filaments.size(); i++) {
            TrayPlan.Tool tool = plan.tool(i);
            text.append("\n").append(filaments.size() > 1 ? "T" + i + ": " : "").append(filaments.get(i));
            if (colours.get(i) != null) text.append(" · ").append(WorkshopUi.colourName(colours.get(i)) == null ? colours.get(i) : WorkshopUi.colourName(colours.get(i)));
            if (tool != null) text.append(" · CANVAS ").append(tool.canvasId).append(" tray ").append(tool.trayId);
        }
        if (calibration != null && calibrationSpec != null) text.insert(0, "How to read it: " + calibrationSpec[5] + "\n\n");
        resultText.setText(text.toString());
        uploadPrint.setText(slicedFiles.size() > 1 ? "Upload all " + slicedFiles.size() + " project plates" : "Upload and print…");
        resultCard.setVisibility(View.VISIBLE);
        scroll.post(() -> scroll.smoothScrollTo(0, resultCard.getTop() - dp(12)));
        showResultPlates(0);
        if (tune != null) {
            Tuning.Trial trial = tune; tune = null;
            trial.at = System.currentTimeMillis(); if (!names.contains(trial.file)) trial.file = names.get(0);
            Tuning.remember(this, trial);
            if (tuneCard != null) { content.removeView(tuneCard); tuneCard = null; }
            status.append(" Kept as a tuning try for " + trial.file + ": its next recording is set against the earlier print.");
        }
        updateButtons();
    }

    /** The plate chooser of a multi-plate result (hidden for one plate); Preview, Save and Send act on the chosen plate. */
    private void showResultPlates(int chosen) {
        List<String> labels = new ArrayList<>();
        for (int i = 0; i < slicedNames.size(); i++) labels.add("Project plate " + (i + 1) + " · " + slicedNames.get(i));
        resultPlateBox.setVisibility(slicedFiles.size() > 1 ? View.VISIBLE : View.GONE);
        fill(resultPlate, labels, labels.get(chosen));
        showResultPlate(chosen);
    }

    private final List<String> plateFacts = new ArrayList<>();
    private TextView plateSummary, plateNotes;
    private volatile int plateRequest;
    private final ExecutorService plateChecks = Executors.newSingleThreadExecutor();

    static String describePlate(NativeSlicer.Result r, double price) {
        List<String> values = new ArrayList<>();
        if (Double.isFinite(r.printSeconds) && r.printSeconds > 0) values.add(duration(r.printSeconds));
        if (Double.isFinite(r.filamentGrams) && r.filamentGrams >= 0) {
            values.add(String.format(Locale.getDefault(),"%.1f g",r.filamentGrams));
            String cost = PrintStats.cost(r.filamentGrams,price);
            if (!cost.isEmpty()) values.add(cost);
        }
        return String.join(" · ",values);
    }
    /** A previous plate's report or thumbnail may arrive after another plate is selected or re-sliced under the same name. */
    private void clearResult() {
        plateRequest++;
        resultCard.setVisibility(View.GONE);
        preview.setImageDrawable(null);
        plateNotes.setText("");
        plateFacts.clear();
        slicedFiles.clear(); slicedNames.clear(); sliced = null;
    }
    private void showResultPlate(int index) {
        int request = ++plateRequest;
        plateNotes.setVisibility(View.GONE);
        plateNotes.setText("");
        String info = index < plateFacts.size() ? plateFacts.get(index) : "";
        plateSummary.setText(info.isEmpty() ? "" : (slicedFiles.size()>1 ? "Plate " + (index+1) + " · " : "") + info);
        plateSummary.setVisibility(info.isEmpty() ? View.GONE : View.VISIBLE);
        sliced = slicedFiles.get(index); slicedName = slicedNames.get(index);
        useInFiles.setText(slicedFiles.size() > 1 ? "Send plate " + (index + 1) + " to Files" : "Send to Files");
        useInFiles.setContentDescription(slicedFiles.size() > 1 ? "Send project plate " + (index + 1) + " to the Files tab" : "Send to the Files tab");
        preview.setVisibility(View.GONE); showPreview(sliced,request); firstLayerNote(sliced,request);
    }
    /** Adds to the result which layers run near the filament's flow limit, and how the bed (its last kept mesh) lies under the first layer. */
    private void firstLayerNote(File gcode,int request) {
        File dir = BedMesh.directory(getFilesDir());
        plateChecks.execute(() -> {
            if (request != plateRequest) return;
            String words;
            try {
                // How hard the file pushes the hot end, then (with a kept bed mesh) the bed under its first layer.
                List<String> notes = new ArrayList<>();
                String flow = FlowCheck.sliceWords(LayerProfile.read(gcode)); if (!flow.isEmpty()) notes.add(flow);
                List<BedMesh.Mesh> kept = BedMesh.list(dir);
                BedMesh.FirstLayer first = kept.isEmpty() ? null : BedMesh.firstLayer(kept.get(0), GcodeToolpath.read(gcode));
                if (first != null) notes.add(BedMesh.firstLayerWords(kept.get(0), first));
                if (notes.isEmpty()) return;
                words = String.join("\n\n", notes);
            } catch (IOException | RuntimeException | OutOfMemoryError unreadable) { return; }
            main.post(() -> {
                if (isDestroyed() || request != plateRequest || !gcode.equals(sliced)) return;
                plateNotes.setText(words); plateNotes.setVisibility(View.VISIBLE);
            });
        });
    }

    /**
     * Opens the Settings tab of the main screen, where the connection and cloud control are turned on. The sliced file
     * goes to the Files tab first (as Send to Files does), so it is waiting there once the printer is connected.
     */
    private void openSettingsTab() {
        Intent handOver = new Intent().putExtra(MainActivity.EXTRA_PAGE, FeatureIndex.SETTINGS);
        if (sliced != null && sliced.isFile()) handOver.putExtra(RESULT_FILE, sliced.getAbsolutePath()).putExtra(RESULT_NAME, slicedName);
        if (getCallingActivity() != null) setResult(RESULT_OK, handOver);
        else startActivity(handOver.setClass(this, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP));
        finish();
    }

    /** Uploads the result (locally, or through the cloud); for one file, Print setup opens when it is on the printer. */
    private void uploadAndPrint() {
        if (printer == null || slicedFiles.isEmpty()) return;
        boolean cloud = !printer.ready() && printer.cloudUploadReady() && settings.getBoolean("cloudControlUnderstood", false);
        if (!cloud && (!printer.ready() || printer.pinProbe())) { status.setText("Uploading needs a connection to the printer, or cloud control turned on. Open Settings, or use Send to Files."); status.setTextColor(error); return; }
        for (File file : slicedFiles) if (!file.isFile()) { status.setText("The sliced file is gone; slice again."); status.setTextColor(error); return; }
        if (!printer.uploadFiles(new ArrayList<>(slicedFiles), new ArrayList<>(slicedNames))) return;
        Intent back = new Intent();
        if (slicedFiles.size() == 1) back.putExtra(RESULT_PRINT_SETUP, slicedName);
        if (getCallingActivity() != null) setResult(RESULT_OK, back);
        else startActivity(back.setClass(this, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP));
        finish();
    }

    /** Plates in the loaded project, or 0. */
    private int projectPlates() {
        org.json.JSONObject file = project();
        org.json.JSONArray plates = file == null ? null : file.optJSONArray("plates");
        return plates == null ? 0 : plates.length();
    }

    /** Shows the preview image the engine embedded (the one the printer's file list will show). */
    private void showPreview(File gcode,int request) {
        worker.execute(() -> {
            if (request != plateRequest) return;
            android.graphics.Bitmap image = null;
            try { GcodeInspector.Report report = GcodeInspector.inspect(gcode); image = ThumbnailDecoder.decode(report.thumbnail); } catch (Exception ignored) { }
            android.graphics.Bitmap shown = image;
            main.post(() -> { if (!isDestroyed() && request == plateRequest && shown != null && gcode.equals(sliced)) { preview.setImageBitmap(shown); preview.setVisibility(View.VISIBLE); } });
        });
    }

    @Override protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (result != RESULT_OK || data == null) return;
        if (request == SETTINGS) {
            try {
                org.json.JSONObject changed = new org.json.JSONObject(data.getStringExtra(SliceSettingsActivity.EXTRA_OVERRIDES));
                Map<String, String> map = new LinkedHashMap<>();
                for (Iterator<String> keys = changed.keys(); keys.hasNext(); ) { String key = keys.next(); map.put(key, changed.getString(key)); }
                takeOverrides(map);
            } catch (org.json.JSONException | NullPointerException ignored) { }
            return;
        }
        if (request == FILAMENT_SETTINGS) {
            int index = data.getIntExtra(SliceSettingsActivity.EXTRA_FILAMENT_SLOT, -1);
            if (index >= 0 && index < slots.size()) try {
                org.json.JSONObject changed = new org.json.JSONObject(data.getStringExtra(SliceSettingsActivity.EXTRA_OVERRIDES));
                Slot slot = slots.get(index); slot.edits.clear();
                for (Iterator<String> keys = changed.keys(); keys.hasNext(); ) { String key = keys.next(); slot.edits.put(key, changed.getString(key)); }
                showSlotSettings(slot);
            } catch (org.json.JSONException | NullPointerException ignored) { }
            return;
        }
        if (request == PLATE) {
            try { placements = new org.json.JSONArray(data.getStringExtra(PlateActivity.EXTRA_PLACEMENTS)); } catch (org.json.JSONException | NullPointerException ignored) { }
            try { supportBoxes = data.hasExtra(PlateActivity.EXTRA_SUPPORTS) ? new org.json.JSONArray(data.getStringExtra(PlateActivity.EXTRA_SUPPORTS)) : supportBoxes; } catch (org.json.JSONException | NullPointerException ignored) { }
            if (supportBoxes != null && supportBoxes.length() == 0) supportBoxes = null;
            int mode = data.getIntExtra(PlateActivity.EXTRA_SUPPORT_CHOICE, -1);
            if (mode > 0 && mode < SUPPORT_CHOICES.length) supportSpinner.setSelection(mode);
            showLayout();
            int[] edit = data.getIntArrayExtra(PlateActivity.EXTRA_EDIT_OBJECT);
            if (edit != null && edit.length == 2) openObjectSettings(edit[0], edit[1], data.getStringExtra(PlateActivity.EXTRA_EDIT_NAME));
            return;
        }
        if (request == OBJECT_SETTINGS) {
            int[] id = data.getIntArrayExtra(SliceSettingsActivity.EXTRA_OBJECT);
            if (id != null && id.length == 2) try {
                org.json.JSONObject changed = new org.json.JSONObject(data.getStringExtra(SliceSettingsActivity.EXTRA_OVERRIDES));
                Map<String, String> map = new LinkedHashMap<>();
                for (Iterator<String> keys = changed.keys(); keys.hasNext(); ) { String key = keys.next(); map.put(key, changed.getString(key)); }
                if (map.isEmpty()) objectSettings.remove(id[0] + "," + id[1]); else objectSettings.put(id[0] + "," + id[1], map);
                showObjectSettings();
            } catch (org.json.JSONException | NullPointerException ignored) { }
            return;
        }
        if (request == FIND_MODELS) {
            ArrayList<String> paths = data.getStringArrayListExtra(ModelSearchActivity.RESULT_PATHS);
            List<Uri> uris = new ArrayList<>();
            if (paths != null) for (String path : paths) { File file = new File(path); if (file.isFile() && file.getAbsolutePath().startsWith(getCacheDir().getAbsolutePath())) uris.add(Uri.fromFile(file)); }
            if (!uris.isEmpty()) importModels(uris);
            return;
        }
        if (request == PICK_MODELS) {
            List<Uri> uris = new ArrayList<>();
            if (data.getClipData() != null) for (int i = 0; i < data.getClipData().getItemCount(); i++) uris.add(data.getClipData().getItemAt(i).getUri());
            else if (data.getData() != null) uris.add(data.getData());
            chooseFromZips(uris);
        } else if (request == SAVE && data.getData() != null && sliced != null) {
            File source = sliced; Uri target = data.getData();
            worker.execute(() -> {
                String message;
                try (InputStream in = new FileInputStream(source); OutputStream out = getContentResolver().openOutputStream(target)) {
                    if (out == null) throw new IOException("Cannot write there");
                    byte[] buffer = new byte[65536]; int count; while ((count = in.read(buffer)) != -1) out.write(buffer, 0, count);
                    message = "Saved " + slicedName + ".";
                } catch (IOException failure) { message = "Saving failed: " + failure.getMessage(); }
                String shown = message; main.post(() -> { if (!isDestroyed()) status.setText(shown); });
            });
        }
    }

    private boolean largeImportConfirmed;
    /** Bytes of a model before it is read: a file:// path or the provider's reported size. 0 when unknown. */
    private long sizeOf(Uri uri) {
        if ("file".equals(uri.getScheme()) && uri.getPath() != null) return new File(uri.getPath()).length();
        try (Cursor cursor = getContentResolver().query(uri, new String[] {OpenableColumns.SIZE}, null, null, null)) {
            if (cursor != null && cursor.moveToFirst() && !cursor.isNull(0)) return cursor.getLong(0);
        } catch (RuntimeException ignored) { }
        return 0;
    }
    /** Memory the engine needs just to read these files, guessed from their size: binary STL is 50 bytes a triangle; other formats are compressed or textual, so 40 bytes is used as a rough guide. */
    static SliceEstimate importEstimate(long stlBytes, long otherBytes) { return new SliceEstimate(stlBytes / 50 + otherBytes / 40, 0, 0.2); }
    /**
     * A ZIP with several model files (a kit's parts, or one model in several versions) asks which to load, all ticked; a ZIP
     * with one model, and every other file, goes straight to importModels. The chosen files are unpacked under the cache.
     */
    private void chooseFromZips(List<Uri> uris) {
        boolean anyZip = false;
        for (Uri uri : uris) { String type = null; try { type = getContentResolver().getType(uri); } catch (RuntimeException ignored) { } anyZip |= modelExtension(displayName(uri), type).isEmpty() && isZip(displayName(uri), type); }
        if (!anyZip) { importModels(uris); return; }
        status.setText("Opening the ZIP…"); status.setTextColor(ink);
        File root = new File(getCacheDir(), "zip-pick"); deleteTree(root);
        worker.execute(() -> {
            List<Uri> direct = new ArrayList<>(); List<File> unpacked = new ArrayList<>(); String problem = null;
            for (Uri uri : uris) {
                String name = displayName(uri), type = null;
                try { type = getContentResolver().getType(uri); } catch (RuntimeException ignored) { }
                if (!(modelExtension(name, type).isEmpty() && isZip(name, type))) { direct.add(uri); continue; }
                File folder = new File(root, Long.toString(System.nanoTime())); folder.mkdirs();
                File zip = new File(folder, "download.zip");
                try (InputStream in = getContentResolver().openInputStream(uri)) {
                    if (in == null) throw new IOException("Cannot open " + name);
                    ModelSites.save(in, zip, 512L * 1024 * 1024, -1, (done, total) -> true);
                    List<File> found = ModelSites.unzipModels(zip, folder);
                    if (found.isEmpty()) problem = name + " has no STL, 3MF, OBJ, STEP or AMF file in it.";
                    unpacked.addAll(found);
                } catch (IOException failure) { problem = name + ": " + failure.getMessage(); }
                finally { zip.delete(); }
            }
            String why = problem;
            main.post(() -> {
                if (isDestroyed()) return;
                if (unpacked.size() <= 1) {   // nothing to choose between
                    List<Uri> all = new ArrayList<>(direct); for (File f : unpacked) all.add(Uri.fromFile(f));
                    if (all.isEmpty()) { status.setText(why == null ? "No model was added." : why); status.setTextColor(error); return; }
                    importModels(all); return;
                }
                String[] names = new String[unpacked.size()]; boolean[] chosen = new boolean[unpacked.size()];
                for (int i = 0; i < names.length; i++) { names[i] = unpacked.get(i).getName() + " · " + size(unpacked.get(i).length()); chosen[i] = true; }
                new AlertDialog.Builder(this).setTitle("Which files to load?")
                    .setMultiChoiceItems(names, chosen, (d, which, on) -> chosen[which] = on)
                    .setNegativeButton("Cancel", (d, w) -> status.setText(models.isEmpty() ? "" : "Ready."))
                    .setPositiveButton("Load", (d, w) -> {
                        List<Uri> all = new ArrayList<>(direct);
                        for (int i = 0; i < chosen.length; i++) if (chosen[i]) all.add(Uri.fromFile(unpacked.get(i)));
                        if (all.isEmpty()) { status.setText("Nothing was chosen."); return; }
                        importModels(all);
                    }).show();
            });
        });
    }

    private void importModels(List<Uri> uris) {
        if (!largeImportConfirmed) {
            long stl = 0, other = 0;
            for (Uri uri : uris) { String name = displayName(uri); long size = sizeOf(uri); if ("stl".equals(modelExtension(name, null))) stl += size; else other += size; }
            // The models already chosen are read again together with the new ones.
            for (File kept : models) { if ("stl".equals(modelExtension(kept.getName(), null))) stl += kept.length(); else other += kept.length(); }
            SliceEstimate guess = importEstimate(stl, other);
            android.app.ActivityManager.MemoryInfo memory = new android.app.ActivityManager.MemoryInfo();
            ((android.app.ActivityManager) getSystemService(ACTIVITY_SERVICE)).getMemoryInfo(memory);
            if (guess.risky(memory.availMem)) {
                new AlertDialog.Builder(this).setTitle("This is a big model")
                    .setMessage(String.format(Locale.getDefault(), "Reading these files may need about %.0f MB of memory; the phone has about %d MB free. Android may close the app while it reads them. Your current models and settings are kept.\n\nClose other apps, or try anyway.",
                        guess.megabytes, memory.availMem / (1024 * 1024)))
                    .setNegativeButton("Cancel", null)
                    .setPositiveButton("Read anyway", (d, w) -> { largeImportConfirmed = true; importModels(uris); largeImportConfirmed = false; }).show();
                return;
            }
        }
        // Reading and inspecting a model is as memory-hungry as slicing it, so it is covered by the same marker.
        markRunning("Reading model files: " + uris.size() + " file(s)"); if (!models.isEmpty()) saveSelection();
        busy = true; status.setText("Reading model files…"); status.setTextColor(ink); updateButtons();
        File inputRoot = new File(getCacheDir(), "slice-input"), meshRoot = new File(getCacheDir(), "slice-meshes");
        // Each pick gets its own folders, so a pick that fails leaves the models and previews already chosen untouched.
        String stamp = Long.toString(System.nanoTime());
        File inputDir = new File(inputRoot, stamp), meshDir = new File(meshRoot, stamp);
        List<File> earlier = new ArrayList<>(models); boolean customLayout = placements != null;
        ownFolders.add(inputDir); ownFolders.add(meshDir);
        worker.execute(() -> {
            List<File> imported = new ArrayList<>(); String problem = null;
            inputDir.mkdirs(); meshDir.mkdirs();
            for (Uri uri : uris) {
                String name = displayName(uri), type = null;
                try { type = getContentResolver().getType(uri); } catch (RuntimeException ignored) { }
                String extension = modelExtension(name, type);
                if (extension.isEmpty() && isZip(name, type)) {
                    // Model sites download a model's files as one ZIP: its model files are what is read (other files are skipped).
                    File zip = new File(inputDir, "download-" + System.nanoTime() + ".zip");
                    try (InputStream in = getContentResolver().openInputStream(uri)) {
                        if (in == null) throw new IOException("Cannot open " + name);
                        ModelSites.save(in, zip, 512L * 1024 * 1024, -1, (done, total) -> true);
                        List<File> found = ModelSites.unzipModels(zip, inputDir);
                        if (found.isEmpty()) problem = name + " has no STL, 3MF, OBJ, STEP or AMF file in it.";
                        for (File model : found) imported.add(sliceSafe(model));
                    } catch (IOException failure) { problem = name + ": " + failure.getMessage(); }
                    finally { zip.delete(); }
                    continue;
                }
                if (extension.isEmpty()) { problem = name + " is not an STL, 3MF, OBJ, Draco or STEP file."; continue; }
                // libslic3r picks the reader by extension; keep it, and a filename the printer accepts later.
                String stem = name.toLowerCase(Locale.ROOT).endsWith("." + extension) ? name.substring(0, name.length() - extension.length() - 1) : name;
                String safe = stem.replaceAll("[^A-Za-z0-9 _.-]", "_");
                if (safe.isEmpty()) safe = "model"; if (safe.length() > 80) safe = safe.substring(0, 80);
                File file = new File(inputDir, safe + "." + extension);
                for (int n = 2; file.exists(); n++) file = new File(inputDir, safe + "_" + n + "." + extension);
                try (InputStream in = getContentResolver().openInputStream(uri); OutputStream out = new FileOutputStream(file)) {
                    if (in == null) throw new IOException("Cannot open " + name);
                    byte[] buffer = new byte[65536]; int count; long total = 0;
                    while ((count = in.read(buffer)) != -1) { total += count; if (total > 512L * 1024 * 1024) throw new IOException(name + " is larger than 512 MiB"); out.write(buffer, 0, count); }
                    imported.add(file);
                } catch (IOException failure) { problem = failure.getMessage(); file.delete(); }
            }
            // What the files hold: objects, 3MF plates and project settings, and simplified meshes for the plate view.
            org.json.JSONObject read = null;
            boolean unreadable = false;
            // New picks are added after the models already chosen (still in their own folders), and all are read together.
            List<File> all = new ArrayList<>(); for (File kept : earlier) if (kept.isFile()) all.add(kept); all.addAll(imported);
            if (!imported.isEmpty()) {
                try { read = engine(getApplicationContext()).inspect(all, meshDir, PREVIEW_TRIANGLES); }
                catch (IOException failure) {
                    unreadable = true;
                    problem = unreadableMessage(imported, failure.getMessage());
                }
            }
            clearRunning();
            boolean keepPrevious = unreadable || imported.isEmpty();
            if (keepPrevious) { deleteTree(inputDir); deleteTree(meshDir); }
            else cleanOwn(all, meshDir);
            String shownProblem = problem;
            org.json.JSONObject shownRead = read;
            main.post(() -> {
                if (isDestroyed()) return;
                busy = slicing;
                if (keepPrevious) {
                    // Nothing new could be used: the earlier models, layout and settings stay as they were.
                    status.setText((shownProblem == null ? "No model was added." : shownProblem) + (models.isEmpty() ? "" : " Your earlier models are still selected.")); status.setTextColor(error); updateButtons();
                    return;
                }
                // Earlier models keep their place, filament and per-object settings; a hand-made layout starts again so the new ones are placed too.
                boolean added = !models.isEmpty();
                if (!added) { plate = 0; projectSettings = true; objectSettings.clear(); }
                inspected = shownRead; placements = null; supportBoxes = null; showObjectSettings();
                models.clear(); models.addAll(all); showModels(); showProject(); showLayout();
                String done = added ? "Added " + imported.size() + " model file" + (imported.size() == 1 ? "" : "s") + "; " + models.size() + " in all." + (customLayout ? " The layout is arranged automatically again; edit it to place the new ones." : "") : "Ready.";
                status.setText(shownProblem != null ? shownProblem : done); status.setTextColor(shownProblem != null ? error : ink);
                clearResult(); updateButtons();
            });
        });
    }

    /** Names the file the engine rejected: the engine's own message does not say which one of several it was. Runs on the slicer thread. */
    private String unreadableMessage(List<File> files, String engineMessage) {
        String reason = engineMessage == null || engineMessage.isEmpty() ? "it could not be read" : engineMessage;
        if (files.size() > 1) for (File file : files) {
            try { engine(getApplicationContext()).inspect(Collections.singletonList(file), null, 1); }
            catch (IOException failure) { return file.getName() + " could not be read: " + failure.getMessage(); }
        }
        return files.get(0).getName() + " could not be read: " + reason;
    }

    /** Ticks the models to take off the list; the rest are read again, and per-object settings and the layout start over. */
    private void removeModelsDialog() {
        if (models.isEmpty() || busy) return;
        String[] names = new String[models.size()]; boolean[] chosen = new boolean[models.size()];
        for (int i = 0; i < names.length; i++) names[i] = models.get(i).getName() + " · " + size(models.get(i).length());
        new AlertDialog.Builder(this).setTitle("Remove which models?").setMultiChoiceItems(names, chosen, (d, which, on) -> chosen[which] = on)
            .setNegativeButton("Cancel", null).setPositiveButton("Remove", (d, w) -> removeModels(chosen)).show();
    }
    /** Takes the chosen models off the plate; the rest are read again (the layout and per-model settings start over). */
    private void removeModels(boolean[] chosen) {
        if (models.isEmpty() || busy || chosen.length != models.size()) return;
        {
            {
                List<File> keep = new ArrayList<>(); List<Integer> keepSlots = new ArrayList<>();
                for (int i = 0; i < chosen.length; i++) if (!chosen[i]) { keep.add(models.get(i)); if (i < modelSlots.size()) keepSlots.add(modelSlots.get(i)); }
                if (keep.size() == models.size()) return;
                placements = null; supportBoxes = null; objectSettings.clear(); showObjectSettings();
                if (keep.isEmpty()) { clearResult(); models.clear(); modelSlots.clear(); inspected = null; plate = 0; showModels(); showProject(); showLayout(); status.setText(""); updateButtons(); return; }
                busy = true; status.setText("Reading the remaining models…"); status.setTextColor(ink); updateButtons();
                File meshRoot = new File(getCacheDir(), "slice-meshes"), meshDir = new File(meshRoot, Long.toString(System.nanoTime()));
                ownFolders.add(meshDir);
                worker.execute(() -> {
                    org.json.JSONObject read = null; String problem = null;
                    meshDir.mkdirs();
                    try { read = engine(getApplicationContext()).inspect(keep, meshDir, PREVIEW_TRIANGLES); } catch (IOException failure) { problem = failure.getMessage(); }
                    if (read != null) cleanOwn(keep, meshDir); else { deleteTree(meshDir); ownFolders.remove(meshDir); }
                    org.json.JSONObject shownRead = read; String why = problem;
                    main.post(() -> {
                        if (isDestroyed()) return;
                        busy = slicing;
                        if (shownRead == null) { status.setText("The remaining models could not be read again: " + why); status.setTextColor(error); updateButtons(); return; }
                        inspected = shownRead; plate = 0; models.clear(); models.addAll(keep); modelSlots.clear(); modelSlots.addAll(keepSlots);
                        clearResult(); showModels(); showProject(); showLayout(); status.setText("Removed. " + models.size() + " model file" + (models.size() == 1 ? "" : "s") + " left."); status.setTextColor(ink); updateButtons();
                    });
                });
            }
        }
    }
    /**
     * Pick and preview folders this screen made or took over. Only these are cleaned up by it: another Slice screen (opened
     * from another app, say) may be using the rest, and deleting its models left it slicing empty files.
     */
    private final Set<File> ownFolders = Collections.synchronizedSet(new HashSet<>());
    /** Deletes this screen's folders that hold none of `models` and are not `meshes`. */
    private void cleanOwn(List<File> models, File meshes) {
        synchronized (ownFolders) {
            for (java.util.Iterator<File> it = ownFolders.iterator(); it.hasNext(); ) {
                File folder = it.next(); boolean used = folder.equals(meshes);
                for (File file : models) used |= folder.equals(file.getParentFile());
                if (!used) { deleteTree(folder); it.remove(); }
            }
        }
    }
    /** Pick and preview folders no screen has touched for three days: left by a closed app. */
    static void sweepOldInputs(File cache) {
        long old = System.currentTimeMillis() - 3 * 24 * 3600_000L;
        for (String name : new String[] {"slice-input", "slice-meshes"}) {
            File[] children = new File(cache, name).listFiles();
            if (children != null) for (File child : children) if (child.lastModified() < old) deleteTree(child);
        }
    }
    private void showModels() {
        modelGeneration++;
        modelAssign.removeAllViews(); modelRows.removeAllViews(); modelsLabel.setVisibility(View.VISIBLE);
        while (modelSlots.size() > models.size()) modelSlots.remove(modelSlots.size() - 1);
        // New models: 3MF files keep their own assignment; others take the next slot in turn.
        while (modelSlots.size() < models.size()) { int i = modelSlots.size(); modelSlots.add(is3mf(models.get(i)) ? 0 : i % Math.max(1, slots.size()) + 1); }
        if (models.isEmpty()) { modelsLabel.setText("STL, 3MF, OBJ, STEP or Draco files, or a ZIP of them. All models share one layout."); modelsLabel.setTextColor(muted); return; }
        modelsLabel.setVisibility(View.GONE);
        for (int i = 0; i < models.size(); i++) {
            File model = models.get(i); int index = i;
            String detail = size(model.length());
            if (slots.size() >= 2) {
                int slot = Math.min(modelSlots.get(i), slots.size());
                detail += " · " + (is3mf(model) && slot == 0 ? "its own colours and parts" : "Filament " + Math.max(slot, 1) + slotSummary(Math.max(slot, 1)));
            }
            modelRow(model, detail, () -> modelDialog(index));
        }
    }
    /** One model's row: its name, size and filament, tappable. */
    private void modelRow(File model, String detail, Runnable action) {
        String name = model.getName();
        LinearLayout row = new LinearLayout(this); row.setOrientation(LinearLayout.VERTICAL); row.setMinimumHeight(dp(56)); row.setGravity(android.view.Gravity.CENTER_VERTICAL);
        row.setPadding(0, dp(6), 0, dp(6));
        TextView title = new TextView(this); title.setText(name); title.setTextColor(ink); title.setTextSize(15); title.setSingleLine(true); title.setEllipsize(android.text.TextUtils.TruncateAt.MIDDLE);
        TextView line = new TextView(this); line.setText(detail); line.setTextColor(muted); line.setTextSize(12);
        LinearLayout text = new LinearLayout(this); text.setOrientation(LinearLayout.VERTICAL); text.addView(title); text.addView(line);
        TextView chevron = new TextView(this); chevron.setText("›"); chevron.setTextColor(muted); chevron.setTextSize(22); chevron.setPadding(dp(12), 0, 0, 0);
        chevron.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        row.setOrientation(LinearLayout.HORIZONTAL);
        String ext = ModelSites.extension(name);
        if ((ext.equals("stl") || ext.equals("3mf")) && modelRows.getChildCount() < 23) {
            ImageView thumb = new ImageView(this);
            thumb.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
            GradientDrawable shape = new GradientDrawable(); shape.setCornerRadius(dp(10)); shape.setColor(buttonColor);
            thumb.setBackground(shape); thumb.setPadding(dp(3),dp(3),dp(3),dp(3));
            thumb.setImageResource(R.drawable.ic_nav_files);
            thumb.setImageTintList(ColorStateList.valueOf(teal));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(dp(54),dp(54));
            lp.rightMargin = dp(10); row.addView(thumb,lp);
            int request = modelGeneration;
            pictures.execute(() -> {
                if (request != modelGeneration) return;
                String key = model.getPath()+":"+model.length()+":"+model.lastModified();
                android.graphics.Bitmap cached = modelImages.get(key);
                if (cached == null) {
                    cached = ProjectThumb.read(model,ext);
                    if (cached == null) return;
                    modelImages.put(key,cached);
                }
                android.graphics.Bitmap image = cached;
                main.post(() -> {
                    if (request != modelGeneration || isDestroyed()) return;
                    thumb.setImageTintList(null); thumb.setImageBitmap(image);
                });
            });
        }
        row.addView(text, new LinearLayout.LayoutParams(0, -2, 1)); row.addView(chevron);
        row.setOnClickListener(v -> action.run()); A11y.button(row); row.setContentDescription(name + ", " + detail + ". Change");
        if (modelRows.getChildCount() > 0) { View hairline = new View(this); hairline.setBackgroundColor(dark ? 0xff2a3a40 : 0xffdbe6e6); modelRows.addView(hairline, new LinearLayout.LayoutParams(-1, Math.max(1, dp(1)))); }
        modelRows.addView(row, new LinearLayout.LayoutParams(-1, -2));
    }
    /** A model's choices: which filament it prints with (with two or more), or remove it from the plate. */
    private void modelDialog(int index) {
        if (busy || index >= models.size()) return;
        File model = models.get(index);
        AlertDialog.Builder builder = new AlertDialog.Builder(this).setTitle(model.getName()).setNegativeButton("Close", null)
            .setNeutralButton("Remove this model", (d, w) -> { boolean[] chosen = new boolean[models.size()]; chosen[index] = true; removeModels(chosen); });
        if (slots.size() >= 2) {
            List<String> choices = new ArrayList<>();
            choices.add(is3mf(model) ? "As in the 3MF (painting and parts)" : "Filament 1" + slotSummary(1));
            for (int k = is3mf(model) ? 1 : 2; k <= slots.size(); k++) choices.add("Filament " + k + slotSummary(k));
            int slot = Math.min(modelSlots.get(index), slots.size());
            int checked = is3mf(model) ? slot : Math.max(slot, 1) - 1;
            builder.setSingleChoiceItems(choices.toArray(new String[0]), checked, (d, position) -> {
                modelSlots.set(index, is3mf(model) ? position : position + 1); d.dismiss(); showModels();
            });
        } else builder.setMessage(size(model.length()) + ". With two or more filaments, choose here which one this model prints with.");
        builder.show();
    }

    /** The first model file that is a 3MF project (plates or settings), or null. */
    private org.json.JSONObject project() {
        org.json.JSONArray files = inspected == null ? null : inspected.optJSONArray("files");
        if (files == null) return null;
        for (int f = 0; f < files.length(); f++) {
            org.json.JSONObject file = files.optJSONObject(f);
            if (file.has("project") || file.optJSONArray("plates") != null && file.optJSONArray("plates").length() > 0) return file;
        }
        return null;
    }

    /** A 3MF project's plate choice, its settings and its filaments. */
    private void showProject() {
        projectBox.removeAllViews();
        org.json.JSONObject file = project();
        if (file == null) return;
        TextView heading = label(projectBox, "3MF project", 14, ink, true);
        ((LinearLayout.LayoutParams) heading.getLayoutParams()).topMargin = dp(10);
        org.json.JSONArray plates = file.optJSONArray("plates");
        if (plates != null && plates.length() > 1) {
            if (models.size() > 1) label(projectBox, "With other model files added, the project's objects are arranged with them; pick its project plate below.", 12, muted, false);
            List<String> names = new ArrayList<>();
            for (int i = 0; i < plates.length(); i++) {
                org.json.JSONObject entry = plates.optJSONObject(i);
                int count = entry.optJSONArray("objects") == null ? 0 : entry.optJSONArray("objects").length();
                String name = entry.optString("name");
                names.add("Project plate " + (i + 1) + (name.isEmpty() ? "" : " · " + name) + " · " + count + " object" + (count == 1 ? "" : "s"));
            }
            names.add("All " + plates.length() + " project plates · one G-code each");
            label(projectBox, "Project plate to slice", 12, muted, false);
            Spinner plates_ = spinner(projectBox); fill(plates_, names, names.get(plate == ALL_PLATES ? names.size() - 1 : Math.max(0, Math.min(plate, names.size() - 1) - 1)));
            plates_.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
                @Override public void onItemSelected(AdapterView<?> p, View v, int position, long id) {
                    int chosen = position == names.size() - 1 ? ALL_PLATES : position + 1;
                    if (chosen != (plate == 0 ? 1 : plate)) { plate = chosen; placements = null; supportBoxes = null; showLayout(); }
                    updateButtons();
                }
                @Override public void onNothingSelected(AdapterView<?> p) { }
            });
        }
        org.json.JSONObject settingsOf = file.optJSONObject("project");
        if (settingsOf != null) {
            Switch use = new Switch(this); use.setText("Use the project's print settings"); use.setTextColor(ink); WorkshopUi.switchColours(use, teal, dark);
            use.setChecked(projectSettings); use.setOnCheckedChangeListener((v, checked) -> projectSettings = checked); projectBox.addView(use);
            String printer = settingsOf.optString("printer");
            label(projectBox, "Saved with " + settingsOf.optString("process") + (settingsOf.has("layer_height") ? String.format(Locale.getDefault(), " (%.2f mm layers)", settingsOf.optDouble("layer_height")) : "")
                + (printer.isEmpty() ? "" : " for " + printer) + ". They apply on top of the print profile; your changes below still win.", 12, muted, false);
            org.json.JSONArray filaments = settingsOf.optJSONArray("filaments");
            if (filaments != null && filaments.length() > 0)
                button(projectBox, "Use the project's " + filaments.length() + " filament" + (filaments.length() == 1 ? "" : "s"), this::useProjectFilaments, false);
        }
    }

    /** One slot per project filament, with its preset (when this printer has it) and colour. */
    private void useProjectFilaments() {
        org.json.JSONObject file = project(); if (file == null || file.optJSONObject("project") == null) return;
        org.json.JSONArray names = file.optJSONObject("project").optJSONArray("filaments"), colours = file.optJSONObject("project").optJSONArray("colours");
        if (names == null || names.length() == 0) return;
        while (slots.size() > 1) removeLastSlot();
        for (int i = 1; i < names.length() && i < TrayPlan.MAX_TOOLS; i++) addSlot(null);
        List<String> missing = new ArrayList<>();
        for (int i = 0; i < slots.size(); i++) {
            Slot slot = slots.get(i); String name = names.optString(i);
            if (Arrays.asList(filamentPresets).contains(name)) fill(slot.preset, Arrays.asList(filamentPresets), name); else missing.add(name);
            slot.colour = colours == null ? null : TrayPlan.colour(colours.optString(i)); showSwatch(slot);
        }
        for (int i = 0; i < modelSlots.size(); i++) if (is3mf(models.get(i))) modelSlots.set(i, 0);
        showModels(); updateButtons();
        String filaments = slots.size() + " filament" + (slots.size() == 1 ? "" : "s");
        status.setText(missing.isEmpty() ? "Set up " + filaments + " from the project." : "Set up " + filaments + "; this printer has no filament profile named " + String.join(", ", missing) + ", so those filaments keep their profile.");
        status.setTextColor(missing.isEmpty() ? ink : error);
    }

    /** Automatic placement, or the plate view's layout. */
    // ------------------------------------------------------------------ Arrange options
    private Button arrangeOptions;
    private static final int[] MIN_PERCENT = {90, 75, 50, 30};
    private static final float[] SPACING = {-1, 2, 5, 10};
    private void showArrangeOptions() {
        List<String> on = new ArrayList<>();
        if (settings.getBoolean("arrangeRotate", false)) on.add("turn to fit");
        if (settings.getBoolean("arrangeShrink", false)) on.add("shrink to " + settings.getInt("arrangeMinPercent", 50) + " %");
        float gap = settings.getFloat("arrangeSpacing", -1); if (gap >= 0) on.add(Math.round(gap) + " mm apart");
        arrangeOptions.setText("Arrange options" + (on.isEmpty() ? "" : ": " + String.join(", ", on)) + "…");
    }
    /** How automatic arranging (and Arrange all in the layout) places models: turning them, shrinking them all to fit, the gap. */
    private void arrangeDialog() {
        LinearLayout body = new LinearLayout(this); body.setOrientation(LinearLayout.VERTICAL); body.setPadding(dp(24), dp(8), dp(24), 0);
        label(body, "Used when the app arranges models for you: when you slice without your own layout, and by Arrange all.", 13, muted, false);
        Switch rotate = new Switch(this); rotate.setText("Turn models to fit more on the bed"); rotate.setTextColor(ink); rotate.setMinHeight(dp(48)); WorkshopUi.switchColours(rotate, teal, dark);
        rotate.setChecked(settings.getBoolean("arrangeRotate", false)); body.addView(rotate);
        Switch shrink = new Switch(this); shrink.setText("Shrink all models together until they fit"); shrink.setTextColor(ink); shrink.setMinHeight(dp(48)); WorkshopUi.switchColours(shrink, teal, dark);
        shrink.setChecked(settings.getBoolean("arrangeShrink", false)); body.addView(shrink);
        label(body, "No smaller than", 13, muted, false);
        Spinner least = spinner(body); List<String> percents = new ArrayList<>(); for (int p : MIN_PERCENT) percents.add(p + " % of their size");
        fill(least, percents, settings.getInt("arrangeMinPercent", 50) + " % of their size");
        label(body, "Gap between models", 13, muted, false);
        Spinner gap = spinner(body); List<String> gaps = Arrays.asList("Printer default", "2 mm", "5 mm", "10 mm");
        float now = settings.getFloat("arrangeSpacing", -1); int at = 0; for (int i = 0; i < SPACING.length; i++) if (SPACING[i] == now) at = i;
        fill(gap, gaps, gaps.get(at));
        label(body, "Shrinking scales every model by the same amount, so parts made to fit together still match. The result says how much.", 12, muted, false);
        ScrollView scroll = new ScrollView(this); scroll.addView(body);
        new AlertDialog.Builder(this).setTitle("Arrange options").setView(scroll).setNegativeButton("Cancel", null).setPositiveButton("Save", (d, w) -> {
            settings.edit().putBoolean("arrangeRotate", rotate.isChecked()).putBoolean("arrangeShrink", shrink.isChecked())
                .putInt("arrangeMinPercent", MIN_PERCENT[Math.max(0, least.getSelectedItemPosition())]).putFloat("arrangeSpacing", SPACING[Math.max(0, gap.getSelectedItemPosition())]).apply();
            showArrangeOptions();
        }).show();
    }
    private void showLayout() {
        boolean custom = placements != null;
        layoutLabel.setVisibility(models.isEmpty() ? View.GONE : View.VISIBLE);
        int boxes = custom && supportBoxes != null ? supportBoxes.length() : 0;
        layoutLabel.setText(custom ? "Your layout: " + placements.length() + " cop" + (placements.length() == 1 ? "y" : "ies") + " placed in the Layout screen."
            + (boxes == 0 ? "" : " " + boxes + " support blocker" + (boxes == 1 ? "" : "s") + "/enforcer" + (boxes == 1 ? "" : "s") + ".")
            : project() != null && models.size() == 1 ? "Placed as in the project." : "Placed automatically.");
        layoutLabel.setTextColor(custom ? teal : muted);
        autoLayout.setVisibility(custom ? View.VISIBLE : View.GONE);
        updateButtons();
    }

    private void openPlate() {
        NativeSlicer.Selection selection = selection(false);
        if (selection == null || inspected == null) return;
        String[] paths = new String[models.size()]; for (int i = 0; i < paths.length; i++) paths[i] = models.get(i).getAbsolutePath();
        String[] colours = new String[slots.size()]; for (int i = 0; i < colours.length; i++) colours[i] = slots.get(i).colour != null ? slots.get(i).colour : "#F2754E";
        Intent intent = new Intent(this, PlateActivity.class).putExtra(PlateActivity.EXTRA_MODELS, paths).putExtra(PlateActivity.EXTRA_SELECTION, selection.toJson())
            .putExtra(PlateActivity.EXTRA_INSPECTED, inspected.toString()).putExtra(PlateActivity.EXTRA_COLOURS, colours).putExtra(PlateActivity.EXTRA_SLOTS, selection.modelFilaments);
        if (placements != null) intent.putExtra(PlateActivity.EXTRA_PLACEMENTS, placements.toString());
        if (placements != null && supportBoxes != null) intent.putExtra(PlateActivity.EXTRA_SUPPORTS, supportBoxes.toString());
        intent.putExtra(PlateActivity.EXTRA_SUPPORT_CHOICE, supportSpinner.getSelectedItemPosition());
        startActivityForResult(intent, PLATE);
    }

    /** The objects of the loaded files as {file, object, name}, in file order. */
    private List<Object[]> objectList() {
        List<Object[]> list = new ArrayList<>();
        org.json.JSONArray files = inspected == null ? null : inspected.optJSONArray("files");
        for (int f = 0; files != null && f < files.length(); f++) {
            org.json.JSONArray objects = files.optJSONObject(f).optJSONArray("objects");
            for (int o = 0; objects != null && o < objects.length(); o++) {
                String name = objects.optJSONObject(o).optString("name", "");
                if (name.isEmpty()) name = models.size() > f ? models.get(f).getName() : "Model " + (f + 1);
                list.add(new Object[] {f, o, name});
            }
        }
        return list;
    }

    private void chooseObjectSettings() {
        List<Object[]> objects = objectList();
        if (objects.isEmpty()) return;
        if (objects.size() == 1) { openObjectSettings(0, 0, (String) objects.get(0)[2]); return; }
        String[] names = new String[objects.size()];
        for (int i = 0; i < names.length; i++) {
            Map<String, String> own = objectSettings.get(objects.get(i)[0] + "," + objects.get(i)[1]);
            names[i] = objects.get(i)[2] + (own == null || own.isEmpty() ? "" : " · " + own.size() + " changed");
        }
        new android.app.AlertDialog.Builder(this).setTitle("Settings for one model")
            .setItems(names, (d, which) -> openObjectSettings((int) objects.get(which)[0], (int) objects.get(which)[1], (String) objects.get(which)[2]))
            .setNegativeButton("Cancel", null).show();
    }

    private void openObjectSettings(int file, int object, String name) {
        NativeSlicer.Selection selection = selection(false);
        if (selection == null || file < 0 || file >= models.size()) return;
        String[] paths = new String[models.size()]; for (int i = 0; i < paths.length; i++) paths[i] = models.get(i).getAbsolutePath();
        startActivityForResult(new Intent(this, SliceSettingsActivity.class).putExtra(SliceSettingsActivity.EXTRA_SELECTION, selection.toJson())
            .putExtra(SliceSettingsActivity.EXTRA_OBJECT, new int[] {file, object}).putExtra(SliceSettingsActivity.EXTRA_OBJECT_NAME, name)
            .putExtra(SliceSettingsActivity.EXTRA_MODELS, new String[0]), OBJECT_SETTINGS);
    }

    private void showObjectSettings() {
        if (objectButton == null) return;
        int changed = 0; for (Map<String, String> values : objectSettings.values()) if (!values.isEmpty()) changed++;
        objectButton.setText(changed == 0 ? "Model settings…" : "Model settings… (" + changed + ")");
        objectButton.setTextColor(changed == 0 ? ColorStateList.valueOf(teal) : ColorStateList.valueOf(dark ? 0xffffd27a : 0xff8a5300));
        if (changed > 0 && modelExtras != null) setSection(modelExtras, modelExtrasBody, true);
    }

    private void openFilamentSettings(int index) {
        NativeSlicer.Selection selection = selection(false);
        if (selection == null || index < 0) return;
        startActivityForResult(new Intent(this, SliceSettingsActivity.class).putExtra(SliceSettingsActivity.EXTRA_SELECTION, selection.toJson())
            .putExtra(SliceSettingsActivity.EXTRA_FILAMENT_SLOT, index).putExtra(SliceSettingsActivity.EXTRA_MODELS, new String[0]), FILAMENT_SETTINGS);
    }

    private void showSlotSettings(Slot slot) {
        slot.settings.setText(slot.edits.isEmpty() ? "Settings…" : "Settings · " + slot.edits.size() + " changed");
        slot.settings.setTextColor(slot.edits.isEmpty() ? ColorStateList.valueOf(teal) : ColorStateList.valueOf(dark ? 0xffffd27a : 0xff8a5300));
        showPassport(slot);
    }

    // ------------------------------------------------------------------ calibration prints
    /** ElegooSlicer's calibration prints for filament slot 1, with the ranges its Calibration menu starts from. */
    private static final String[][] CALIBRATIONS = {
        // mode, title, start label, end label, step label, how to read the result
        {"temperature", "Temperature tower", "Hottest (°C, bottom)", "Coolest (°C, top)", "", "Each 10 mm block is 5 °C cooler than the one below, starting from the bottom. Pick the best-looking block, open the filament's Settings… on this screen, set its nozzle temperature to that value, and slice again. The heater controls on the Monitor tab do not change the slice."},
        {"flow", "Flow rate (pass 1)", "", "", "", "Each square changes the flow ratio by the number printed on it. Pick the smoothest top surface and add its number to the filament's flow ratio (the filament's Settings…). Then print pass 2 for a finer step."},
        {"flow2", "Flow rate (pass 2, finer)", "", "", "", "As pass 1, in finer steps: add the number on the smoothest square to the filament's flow ratio."},
        {"pressure_advance", "Pressure advance tower", "Start", "End", "Step per mm", "Pressure advance rises by the step for every millimetre of height. Find the height where the corners look best and set pressure advance = start + step × height (mm)."},
        {"max_flow", "Max volumetric speed", "Start (mm³/s)", "End (mm³/s)", "Step per mm", "The flow rises by the step for every millimetre of height. Find the height where the walls start to fail and set max volumetric speed = start + step × height (mm), a little lower to be safe."},
        {"retraction", "Retraction tower", "Start (mm)", "End (mm)", "Step per mm", "Retraction grows by the step for every millimetre above the 1.4 mm base. Find the lowest section without strings and set retraction length = start + step × (height − 1.4 mm)."},
        {"pa_line", "Pressure advance lines", "Start", "End", "Step per line", "One short line per value, pressure advance rising by the step from the front line, with values printed beside them. Pick the line whose width stays even where the speed changes and set the filament's pressure advance to its value (the filament's Settings…)."},
        {"pa_pattern", "Pressure advance pattern", "Start", "End", "Step per pattern", "Nested corners, pressure advance rising by the step from left to right, values printed above. Pick the sharpest corner without a bulge or gap and set the filament's pressure advance to its value (the filament's Settings…)."},
        {"shaping_freq", "Input shaping frequency", "Start (Hz)", "End (Hz)", "Damping (0 = printer's)", "The shaper frequency rises from start at the bottom to end at the top of the 60 mm tower. Find the height with the least ringing after corners: frequency = start + (end − start) × height ÷ 60. Then print the damping test with it. The printer must accept Klipper's SET_INPUT_SHAPER; not yet tried on a CC2."},
        {"shaping_damp", "Input shaping damping", "Start", "End", "Frequency (Hz)", "The damping ratio rises from start at the bottom to end at the top of the 60 mm tower, at the frequency you found. Find the height with the least ringing: damping = start + (end − start) × height ÷ 60. The printer must accept Klipper's SET_INPUT_SHAPER; not yet tried on a CC2."},
    };

    private double[] calibrationDefaults(String mode) {
        String filament = slots.isEmpty() ? "" : String.valueOf(selected(slots.get(0).preset)).toUpperCase(Locale.ROOT);
        switch (mode) {
            case "temperature":
                if (filament.contains("PETG")) return new double[] {260, 230, 5};
                if (filament.contains("ABS") || filament.contains("ASA")) return new double[] {270, 240, 5};
                if (filament.contains("TPU")) return new double[] {240, 210, 5};
                if (filament.contains("PC")) return new double[] {280, 250, 5};
                return new double[] {230, 190, 5};
            case "pressure_advance": return new double[] {0, 0.1, 0.002};
            case "max_flow": return new double[] {5, 25, 0.5};
            case "retraction": return new double[] {0, 2, 0.1};
            case "pa_line": return new double[] {0, 0.1, 0.002};
            case "pa_pattern": return new double[] {0, 0.08, 0.005};
            case "shaping_freq": return new double[] {15, 110, 0};
            case "shaping_damp": return new double[] {0, 0.4, 30};
            default: return new double[] {1, 0, 0};
        }
    }

    private void chooseCalibration() {
        String[] titles = new String[CALIBRATIONS.length];
        for (int i = 0; i < titles.length; i++) titles[i] = CALIBRATIONS[i][1];
        new AlertDialog.Builder(this).setTitle("Calibration print").setItems(titles, (d, which) -> configureCalibration(CALIBRATIONS[which])).setNegativeButton("Cancel", null).show();
    }

    private void configureCalibration(String[] spec) {
        String mode = spec[0].equals("flow2") ? "flow" : spec[0];
        double[] range = spec[0].equals("flow2") ? new double[] {2, 0, 0} : calibrationDefaults(mode);
        if (spec[2].isEmpty()) { startCalibration(mode, range, spec); return; }
        LinearLayout body = new LinearLayout(this); body.setOrientation(LinearLayout.VERTICAL); body.setPadding(dp(20), dp(8), dp(20), 0);
        EditText[] fields = new EditText[3];
        for (int i = 0; i < 3; i++) {
            if (spec[2 + i].isEmpty()) continue;
            TextView name = new TextView(this); name.setText(spec[2 + i]); name.setTextColor(muted); body.addView(name);
            fields[i] = new EditText(this); fields[i].setSingleLine(true); fields[i].setInputType(InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_FLAG_DECIMAL);
            fields[i].setText(range[i] == Math.rint(range[i]) ? String.valueOf((long) range[i]) : String.valueOf(range[i])); body.addView(fields[i]);
        }
        new AlertDialog.Builder(this).setTitle(spec[1]).setMessage("Prints with filament 1 (" + (slots.isEmpty() ? "" : selected(slots.get(0).preset)) + ").").setView(body)
            .setNegativeButton("Cancel", null).setPositiveButton("Use", (d, w) -> {
                double[] chosen = range.clone();
                try { for (int i = 0; i < 3; i++) if (fields[i] != null) chosen[i] = Double.parseDouble(fields[i].getText().toString().trim()); }
                catch (NumberFormatException e) { status.setText("Enter numbers for the calibration range."); status.setTextColor(error); return; }
                startCalibration(mode, chosen, spec);
            }).show();
    }

    private String[] calibrationSpec;
    private void startCalibration(String mode, double[] range, String[] spec) {
        calibration = mode; calibrationRange = range; calibrationSpec = spec; placements = null; supportBoxes = null;
        showCalibration(); updateButtons();
        status.setText("Ready to slice the " + spec[1].toLowerCase(Locale.ROOT) + "."); status.setTextColor(ink);
    }

    private void showCalibration() {
        boolean on = calibration != null;
        calibrationLabel.setVisibility(on ? View.VISIBLE : View.GONE);
        if (on) {
            String range = calibrationSpec[2].isEmpty() ? "" : String.format(Locale.getDefault(), " · %s → %s%s", trimNumber(calibrationRange[0]), trimNumber(calibrationRange[1]),
                calibrationSpec[4].isEmpty() ? "" : calibrationSpec[4].startsWith("Step") ? ", step " + trimNumber(calibrationRange[2])
                    : ", " + calibrationSpec[4].replaceFirst(" \\(.*", "").toLowerCase(Locale.ROOT) + " " + trimNumber(calibrationRange[2]));
            calibrationLabel.setText("Calibration: " + calibrationSpec[1] + range + "\nHow to read it: " + calibrationSpec[5] + "\nYour models are kept: Back to my models, below, returns to them.");
        }
        calibrate.setText(on ? "Back to my models" : "Calibration print…");
        if (backToModels != null) backToModels.setVisibility(on ? View.VISIBLE : View.GONE);
        if (on && modelExtras != null) setSection(modelExtras, modelExtrasBody, true);
    }

    private static String trimNumber(double value) { return value == Math.rint(value) ? String.valueOf((long) value) : String.valueOf(value); }

    private void openSettings() {
        NativeSlicer.Selection selection = selection(false);
        if (selection == null) return;
        String[] paths = new String[models.size()]; for (int i = 0; i < paths.length; i++) paths[i] = models.get(i).getAbsolutePath();
        startActivityForResult(new Intent(this, SliceSettingsActivity.class).putExtra(SliceSettingsActivity.EXTRA_SELECTION, selection.toJson())
            .putExtra(SliceSettingsActivity.EXTRA_MODELS, project() != null && projectSettings ? paths : new String[0]), SETTINGS);
    }

    private static boolean is3mf(File file) { return file.getName().toLowerCase(Locale.ROOT).endsWith(".3mf"); }
    private String slotSummary(int k) {
        Slot slot = slots.get(k - 1); String preset = selected(slot.preset);
        return preset == null ? "" : " · " + preset.replaceFirst(" @.*$", "");
    }

    private void addSlot(TrayPlan.Tray tray) {
        if (slots.size() >= TrayPlan.MAX_TOOLS) return;
        Slot slot = new Slot(); int number = slots.size() + 1;
        slot.row = new LinearLayout(this); slot.row.setOrientation(LinearLayout.VERTICAL); slot.row.setPadding(0, dp(6), 0, dp(6));
        LinearLayout header = new LinearLayout(this); header.setOrientation(LinearLayout.HORIZONTAL); header.setGravity(android.view.Gravity.CENTER_VERTICAL);
        LinearLayout names = new LinearLayout(this); names.setOrientation(LinearLayout.VERTICAL); names.setMinimumHeight(dp(48)); names.setGravity(android.view.Gravity.CENTER_VERTICAL);
        slot.title = new TextView(this); slot.title.setText("Filament " + number + " · T" + (number - 1)); slot.title.setTextColor(ink); slot.title.setTextSize(14); slot.title.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        names.addView(slot.title);
        slot.detail = new TextView(this); slot.detail.setTextColor(muted); slot.detail.setTextSize(12); names.addView(slot.detail);
        header.addView(names, new LinearLayout.LayoutParams(0, -2, 1));
        // Its profile and tray open under it on a tap; closed, the line under the name says what they are.
        names.setOnClickListener(v -> toggle(slot.details, null)); A11y.button(names);
        names.setContentDescription(slot.title.getText() + ", change its filament profile or tray");
        slot.swatch = new TextView(this);
        slot.swatch.setOnClickListener(view -> chooseColour(slot)); slot.swatch.setContentDescription("Filament " + number + " colour"); A11y.button(slot.swatch);
        header.addView(slot.swatch, new LinearLayout.LayoutParams(dp(48), dp(48)));
        slot.settings = styled("Settings…", () -> openFilamentSettings(slots.indexOf(slot)), false);
        LinearLayout.LayoutParams settingsLayout = new LinearLayout.LayoutParams(-2, -2); settingsLayout.leftMargin = dp(8); header.addView(slot.settings, settingsLayout);
        slot.row.addView(header);
        slot.details = new LinearLayout(this); slot.details.setOrientation(LinearLayout.VERTICAL); slot.row.addView(slot.details); slot.details.setVisibility(View.GONE);
        slot.passportBox = new LinearLayout(this); slot.passportBox.setOrientation(LinearLayout.VERTICAL); slot.row.addView(slot.passportBox); slot.passportBox.setVisibility(View.GONE);
        slot.passportLine = A11y.polite(label(slot.passportBox, "", 12, muted, false));
        LinearLayout passportButtons = buttonRow(); slot.passportBox.addView(passportButtons);
        slot.passportUse = rowButton(passportButtons, "Use the spool's passport", () -> usePassport(slot), false);
        slot.passportKeep = rowButton(passportButtons, "Keep with the spool…", () -> keepPassport(slot), false);
        slot.preset = spinner(slot.details); A11y.name(slot.preset, () -> slot.title.getText() + " filament profile");
        slot.preset.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override public void onItemSelected(AdapterView<?> p, View v, int position, long id) { if (slots.size() > 1 && !models.isEmpty()) showModels(); updateButtons(); }
            @Override public void onNothingSelected(AdapterView<?> p) { }
        });
        slot.tray = spinner(slot.details); A11y.name(slot.tray, () -> slot.title.getText() + " tray"); ((LinearLayout.LayoutParams) slot.tray.getLayoutParams()).topMargin = dp(4);
        slot.tray.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override public void onItemSelected(AdapterView<?> p, View v, int position, long id) {
                TrayPlan.Tray chosen = position > 0 && position <= slot.trayChoices.size() ? slot.trayChoices.get(position - 1) : null;
                if (chosen == slot.source) return; // set by code, or unchanged
                if (chosen == null && slot.source != null && slot.trayChoices.isEmpty()) return; // trays not reported right now: keep the plan
                applyTray(slot, chosen); showModels(); updateButtons();
            }
            @Override public void onNothingSelected(AdapterView<?> p) { }
        });
        slots.add(slot); slotList.addView(slot.row);
        if (filamentPresets.length > 0)
            fill(slot.preset, Arrays.asList(filamentPresets), remembered(filamentPresets, slots.size() == 1 ? "sliceFilament" : "sliceFilament" + slots.size(), "Elegoo PLA @"));
        fillTrayChoices(slot);
        applyTray(slot, tray);
    }

    private void removeLastSlot() {
        if (slots.size() <= 1) return;
        Slot slot = slots.remove(slots.size() - 1); slotList.removeView(slot.row);
        for (int i = 0; i < modelSlots.size(); i++) if (modelSlots.get(i) > slots.size()) modelSlots.set(i, slots.size());
    }

    /** Takes a tray's material and colour (null clears the tray, keeping the preset and colour). */
    private void applyTray(Slot slot, TrayPlan.Tray tray) {
        TrayPlan.Tray match = null;
        if (tray != null) for (TrayPlan.Tray choice : slot.trayChoices) if (choice.same(tray.canvasId, tray.trayId)) match = choice;
        slot.source = match != null ? match : tray;
        if (tray != null) {
            slot.colour = tray.colour;
            String preset = TrayPlan.preset(tray, Arrays.asList(filamentPresets), null);
            if (preset != null) fill(slot.preset, Arrays.asList(filamentPresets), preset);
        }
        if (tray != null && match == null) fillTrayChoices(slot); // not among the reported trays: list it so the plan shows
        else { int index = match == null ? 0 : slot.trayChoices.indexOf(match) + 1; if (slot.tray.getSelectedItemPosition() != index) slot.tray.setSelection(index); }
        showSwatch(slot);
        showPassport(slot);
    }

    // ------------------------------------------------------------------ spool passport
    private SpoolStore spoolStore() { return SpoolStore.at(new File(getFilesDir(), "spools.json")); }
    private SpoolStore.Spool spoolOf(Slot slot) { return slot.source == null ? null : spoolStore().inSlot(SpoolStore.slot(slot.source)); }
    /** The spool in the slot's tray: its passport, whether this slot uses it, and whether changes made here could be kept with it. */
    private void showPassport(Slot slot) {
        if (slot.passportBox == null) return;
        SpoolStore.Spool spool = spoolOf(slot);
        boolean has = spool != null && !spool.passport.isEmpty(), applied = has && SpoolPassport.applied(spool.passport, slot.edits);
        boolean keep = spool != null && SpoolPassport.differs(spool.passport, slot.edits);
        slot.passportBox.setVisibility(has || keep ? View.VISIBLE : View.GONE);
        if (!has && !keep) return;
        String text = !has ? "This filament's flow, temperature or pressure advance differs from its profile. Keep them with the spool in this tray, and they are offered whenever it is chosen."
            : applied ? "✓ Using this spool's passport: " + SpoolPassport.words(spool.passport) + "."
            : "This spool's passport: " + SpoolPassport.words(spool.passport) + "." + (keep ? " Your changes here differ from it." : "");
        slot.passportLine.setText(text); slot.passportLine.setTextColor(applied ? teal : muted);
        slot.passportUse.setVisibility(has && !applied ? View.VISIBLE : View.GONE);
        slot.passportKeep.setVisibility(keep ? View.VISIBLE : View.GONE);
    }
    /** Sets the passport's values as this filament's changes (only on this tap; the profile itself is not changed). */
    private void usePassport(Slot slot) {
        SpoolStore.Spool spool = spoolOf(slot); if (spool == null || spool.passport.isEmpty()) return;
        slot.edits.putAll(SpoolPassport.changes(spool.passport)); showSlotSettings(slot);
        status.setText("Filament " + (slots.indexOf(slot) + 1) + " uses the spool's passport: " + SpoolPassport.words(spool.passport) + "."); status.setTextColor(ink);
    }
    /** Keeps this filament's flow, temperature and the like with the spool in its tray, after saying what changes. */
    private void keepPassport(Slot slot) {
        SpoolStore.Spool spool = spoolOf(slot); if (spool == null) return;
        Map<String, String> merged = new LinkedHashMap<>(spool.passport); merged.putAll(SpoolPassport.from(slot.edits));
        new AlertDialog.Builder(this).setTitle("Keep with the spool")
            .setMessage("The " + spool.material() + " spool in this tray will keep: " + SpoolPassport.words(merged) + "." + (spool.passport.isEmpty() ? "" : "\n\nBefore: " + SpoolPassport.words(spool.passport) + "."))
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Keep", (d, w) -> { spoolStore().setPassport(spool.id, merged, System.currentTimeMillis()); showPassport(slot); })
            .show();
    }

    /** A plain colour chip; its hex is only in the description. Without a colour, the preset's own colour applies. */
    private void showSwatch(Slot slot) {
        GradientDrawable shape = new GradientDrawable(); shape.setCornerRadius(dp(10)); shape.setStroke(dp(1), slot.colour != null ? muted : teal);
        int number = slots.indexOf(slot) + 1;
        if (slot.colour != null) { shape.setColor(Color.parseColor(slot.colour)); slot.swatch.setContentDescription("Filament " + number + " colour: " + colourWords(slot.colour)); }
        else { shape.setColor(buttonColor); slot.swatch.setContentDescription("Filament colour from the filament profile for filament " + number); }
        slot.swatch.setBackground(new android.graphics.drawable.InsetDrawable(shape, dp(4))); // a 40dp chip in the 48dp target
    }

    private void chooseColour(Slot slot) {
        if (busy) return;
        EditText hex = new EditText(this); hex.setSingleLine(true); hex.setHint("#RRGGBB"); hex.setText(slot.colour == null ? "" : slot.colour);
        LinearLayout body = new LinearLayout(this); body.setOrientation(LinearLayout.VERTICAL); body.setPadding(dp(20), dp(8), dp(20), 0); body.addView(hex);
        new AlertDialog.Builder(this).setTitle("Filament " + (slots.indexOf(slot) + 1) + " colour")
            .setMessage("Used for the preview image, the filament colours in the G-code, and the flushing between colours.").setView(body)
            .setNegativeButton("Cancel", null)
            .setNeutralButton("Filament profile colour", (d, w) -> { slot.colour = null; showSwatch(slot); showModels(); })
            .setPositiveButton("Use", (d, w) -> {
                String colour = TrayPlan.colour(hex.getText().toString());
                if (colour == null) { status.setText("Enter a colour as six hex digits, like #D02828."); status.setTextColor(error); return; }
                slot.colour = colour; showSwatch(slot); showModels();
            }).show();
    }

    /** The trays the printer reported last (possibly stale), or an empty list. */
    private List<TrayPlan.Tray> reportedTrays() { return printer == null ? new ArrayList<>() : TrayPlan.trays(printer.canvas); }

    /** A tray's dropdown text without its hex colour, which the swatch shows. */
    private static String trayChoice(TrayPlan.Tray tray) { return tray.material() + " · " + tray.where(); }

    private void fillTrayChoices(Slot slot) {
        slot.trayChoices = reportedTrays();
        // Keep a planned tray when the printer has not reported trays (yet).
        if (slot.source != null) {
            TrayPlan.Tray match = null;
            for (TrayPlan.Tray tray : slot.trayChoices) if (tray.same(slot.source.canvasId, slot.source.trayId)) match = tray;
            if (match == null) slot.trayChoices.add(slot.source); else slot.source = match;
        }
        showTrayChoices(slot);
    }

    /** The tray dropdown: a colour dot per tray, so trays of one material tell apart by colour. */
    private void showTrayChoices(Slot slot) {
        List<String> choices = new ArrayList<>(), colours = new ArrayList<>();
        choices.add(slot.trayChoices.isEmpty() && slot.source == null ? "No trays reported (choose at print start)" : "No tray (choose at print start)"); colours.add(null);
        for (TrayPlan.Tray tray : slot.trayChoices) { choices.add(trayChoice(tray)); colours.add(tray.colour); }
        fillColoured(slot.tray, choices, colours, slot.source == null ? choices.get(0) : trayChoice(slot.source));
    }

    private void refreshTrays() {
        if (isDestroyed() || slotList == null) return;
        for (Slot slot : slots) fillTrayChoices(slot);
        List<TrayPlan.Tray> trays = reportedTrays();
        boolean fresh = printer != null && printer.canvasFresh();
        traysNote.setVisibility(View.VISIBLE);
        traysNote.setText(trays.isEmpty() ? "No CANVAS trays reported. Connect to the printer (Print tab) to fill filaments from its trays."
            : trays.size() + " loaded tray(s) reported" + (fresh ? "." : "; refresh status on the Print tab for the latest."));
        updateButtons();
    }

    private void fillFromTrays() {
        if (printer != null) printer.refresh();
        List<TrayPlan.Tray> trays = reportedTrays();
        if (trays.isEmpty()) { refreshTrays(); status.setText("No loaded CANVAS trays reported yet. Connect to the printer, wait for its status, then try again."); status.setTextColor(error); return; }
        // A fresh screen has one filament with nothing chosen: nothing to lose, so no question.
        boolean changed = slots.size() > 1;
        for (Slot slot : slots) if (slot.source != null || !slot.edits.isEmpty()) changed = true;
        if (!changed) { replaceWithTrays(trays); return; }
        new AlertDialog.Builder(this).setTitle("Replace these filaments with the trays?")
            .setMessage("The filaments set up here, with their trays and any filament settings you changed, will be replaced by the CANVAS trays loaded in the printer.")
            .setNegativeButton("Cancel", null).setPositiveButton("Replace", (dialog, which) -> replaceWithTrays(trays)).show();
    }

    private void replaceWithTrays(List<TrayPlan.Tray> trays) {
        while (slots.size() > 1) removeLastSlot();
        for (Slot slot : slots) fillTrayChoices(slot);
        applyTray(slots.get(0), trays.get(0));
        for (int i = 1; i < trays.size() && i < TrayPlan.MAX_TOOLS; i++) addSlot(trays.get(i));
        refreshTrays();
        status.setText("Filled " + slots.size() + " filament(s) from the CANVAS trays. Check each filament's profile."); status.setTextColor(ink);
        showModels(); updateButtons();
    }

    /** The slot-to-tray plan for the print setup dialog. */
    private TrayPlan plan() {
        List<TrayPlan.Tool> tools = new ArrayList<>();
        for (int i = 0; i < slots.size(); i++) { TrayPlan.Tray tray = slots.get(i).source; if (tray != null) tools.add(new TrayPlan.Tool(i, tray.canvasId, tray.trayId)); }
        return new TrayPlan(slots.size(), tools);
    }

    private void updateButtons() {
        if (slice == null) return;
        if (jumps != null) jumps.track();
        boolean presetsReady = selected(printerSpinner) != null && selected(processSpinner) != null;
        for (Slot slot : slots) presetsReady &= selected(slot.preset) != null;
        slice.setEnabled(!busy && (!models.isEmpty() || calibration != null) && presetsReady);
        boolean slicing = busy && progress.getVisibility() == View.VISIBLE;
        cancel.setEnabled(slicing); cancel.setVisibility(slicing ? View.VISIBLE : View.GONE); slice.setVisibility(slicing ? View.GONE : View.VISIBLE);
        boolean loaded = processSpinner.getAdapter() != null && processSpinner.getAdapter().getCount() > 0; // presets have arrived, not still loading
        // Slice off always says why, and the line leads to the fix when there is one.
        String reason = null; hintAction = null;
        Slot unset = null; for (Slot slot : slots) if (unset == null && selected(slot.preset) == null) unset = slot;
        if (busy) reason = null;   // the status line says what is going on
        else if (models.isEmpty() && calibration == null) {
            reason = "Tap to choose models, or use More… for calibration.";
            hintAction = () -> chooseModels.performClick();
        }
        else if (presetProblem != null) { reason = presetProblem + " Tap here to try again."; hintAction = () -> loadCompatible(selected(printerSpinner)); }
        else if (selected(printerSpinner) == null) reason = "Choose a printer profile to slice.";
        else if (!loaded) { reason = "The print profiles are not loaded yet. Tap here to load them."; hintAction = () -> loadCompatible(selected(printerSpinner)); }
        else if (selected(processSpinner) == null) reason = "Choose a print profile to slice.";
        else if (unset != null) {
            Slot open = unset;
            reason = open.title.getText() + " has no filament profile. Tap here to choose one.";
            hintAction = () -> { open.details.setVisibility(View.VISIBLE); scroll.post(() -> scroll.smoothScrollTo(0, Math.max(0, top(open.row) - dp(24)))); open.preset.performClick(); };
        }
        sliceHint.setText(reason == null ? "" : reason); sliceHint.setVisibility(reason == null ? View.GONE : View.VISIBLE);
        sliceHint.setTextColor(presetProblem != null ? error : hintAction != null ? teal : muted);
        sliceHint.setClickable(hintAction != null); if (hintAction != null) A11y.button(sliceHint);
        restoreLast.setVisibility(!busy && models.isEmpty() && calibration == null && hasSavedSelection ? View.VISIBLE : View.GONE);
        keepAwake(SliceActivity.slicing);
        chooseModels.setEnabled(!busy); if (findModels != null) findModels.setEnabled(!busy); chooseModels.setText(models.isEmpty() ? "Choose model files" : "Add more models…");
        removeModels.setVisibility(models.isEmpty() ? View.GONE : View.VISIBLE); removeModels.setEnabled(!busy);
        boolean primary = models.isEmpty() && calibration == null;
        if (primary != choosePrimary) { choosePrimary = primary; restyle(chooseModels, primary); }
        printerSpinner.setEnabled(!busy); processSpinner.setEnabled(!busy);
        for (Slot slot : slots) { slot.preset.setEnabled(!busy); slot.tray.setEnabled(!busy); slot.swatch.setEnabled(!busy); }
        editPlate.setEnabled(!busy && presetsReady && inspected != null && !models.isEmpty() && plate != ALL_PLATES); autoLayout.setEnabled(!busy);
        objectButton.setEnabled(!busy && presetsReady && inspected != null && !models.isEmpty() && calibration == null);
        objectButton.setVisibility(models.isEmpty() || calibration != null ? View.GONE : View.VISIBLE);
        boolean local = printer != null && printer.ready() && !printer.pinProbe(), cloud = printer != null && printer.cloudUploadReady() && settings.getBoolean("cloudControlUnderstood", false);
        boolean canUpload = local || cloud;
        if (uploadPrint != null) uploadPrint.setEnabled(!busy && canUpload && !slicedFiles.isEmpty());
        if (printerHint != null) printerHint.setText(local ? "Uploads over the local connection." : cloud ? "Uploads through the Elegoo cloud."
            : printer != null && printer.cloudUploadReady() ? "Cloud control is off. Turn it on in Settings to upload."
            : printer != null && !printer.ready() && printer.usingCloud() ? (printer.cloudOnline == 0 ? "The Elegoo cloud reports the printer offline. Upload works once it is back online."
                : "Waiting for a fresh status from the printer through the Elegoo cloud. Upload works once it arrives.")
            : "Not connected to the printer. Connect in Settings to upload.");
        if (printerFix != null) printerFix.setVisibility(local || cloud ? View.GONE : View.VISIBLE);
        allSettings.setEnabled(!busy && presetsReady);
        addSlot.setEnabled(!busy && slots.size() < TrayPlan.MAX_TOOLS); removeSlot.setEnabled(!busy && slots.size() > 1); fillTrays.setEnabled(!busy);
        for (int i = 0; i < modelAssign.getChildCount(); i++) modelAssign.getChildAt(i).setEnabled(!busy);
        moreModels.setEnabled(!busy); findModels.setVisibility(View.VISIBLE);
        for (int i = 0; i < modelRows.getChildCount(); i++) modelRows.getChildAt(i).setEnabled(!busy);
        // One line per closed group: what is chosen now.
        String printerNow = selected(printerSpinner), processNow = selected(processSpinner);
        String summary = printerNow == null ? "Loading profiles…" : printerNow.replaceFirst("^Elegoo ", "") + (processNow == null ? "" : " · " + processNow.replaceFirst(" @.*$", ""));
        if (!summary.contentEquals(printerSummary.getText())) printerSummary.setText(summary);
        for (Slot slot : slots) {
            String preset = selected(slot.preset), tray = slot.tray.getSelectedItemPosition() > 0 ? selected(slot.tray) : null;
            String line = (preset == null ? "No filament profile" : preset.replaceFirst(" @.*$", "")) + (tray == null ? "" : " · " + tray);
            if (!line.contentEquals(slot.detail.getText())) slot.detail.setText(line);
            ((View) slot.title.getParent()).setEnabled(!busy);
        }
    }
    /** One column of a two-column row (or a full-width block when `stacked`). */
    private LinearLayout column(LinearLayout row, boolean stacked, int gap) {
        LinearLayout c = new LinearLayout(this); c.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams layout = stacked ? new LinearLayout.LayoutParams(-1, -2) : new LinearLayout.LayoutParams(0, -2, 1);
        if (!stacked) layout.leftMargin = gap; row.addView(c, layout); return c;
    }
    /** Opens or closes a group under its summary line. */
    private void toggle(View body, TextView summary) {
        boolean open = body.getVisibility() != View.VISIBLE;
        body.setVisibility(open ? View.VISIBLE : View.GONE);
        if (summary != null) A11y.expandable(summary, open);
    }
    /** A tappable one-line summary with a small caption above it and a chevron. */
    private TextView summaryRow(LinearLayout parent, String caption, Runnable action) {
        label(parent, caption, 12, muted, false);
        TextView line = new TextView(this); line.setTextColor(ink); line.setTextSize(15); line.setMinHeight(dp(48)); line.setGravity(android.view.Gravity.CENTER_VERTICAL);
        line.setCompoundDrawablePadding(dp(8)); line.setText("Loading profiles…"); line.setOnClickListener(v -> action.run()); A11y.button(line);
        TextView chevron = new TextView(this); chevron.setText("▾"); chevron.setTextColor(muted); chevron.setTextSize(16);
        LinearLayout row = new LinearLayout(this); row.setGravity(android.view.Gravity.CENTER_VERTICAL);
        row.addView(line, new LinearLayout.LayoutParams(0, -2, 1)); row.addView(chevron); row.setOnClickListener(v -> action.run());
        parent.addView(row, new LinearLayout.LayoutParams(-1, -2));
        return line;
    }
    /** The rarer model actions that apply now, as one menu (each opens what its button opened). */
    private void modelMenu() {
        List<String> names = new ArrayList<>(); List<Button> actions = new ArrayList<>();
        for (Button b : new Button[] {autoLayout, arrangeOptions, objectButton, bandsButton, calibrate, removeModels})
            if (b.getVisibility() == View.VISIBLE && b.isEnabled() && b.getText().length() > 0) { names.add(b.getText().toString()); actions.add(b); }
        if (names.isEmpty()) return;
        new AlertDialog.Builder(this).setTitle("More for the models").setItems(names.toArray(new String[0]), (d, which) -> actions.get(which).performClick()).setNegativeButton("Close", null).show();
    }

    private String displayName(Uri uri) {
        try (Cursor cursor = getContentResolver().query(uri, new String[] {OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (cursor != null && cursor.moveToFirst() && cursor.getString(0) != null) return cursor.getString(0);
        } catch (RuntimeException ignored) { }
        String path = uri.getLastPathSegment(); return path != null ? path : "model";
    }

    private static void deleteTree(File file) { File[] children = file.listFiles(); if (children != null) for (File child : children) deleteTree(child); file.delete(); }
    /** Removes everything in `root` except `keep` (the previous pick's folders and any flat files from older versions). */
    /** The last used preset when this printer offers it, otherwise the first one containing `fallback`. */
    private String remembered(String[] values, String key, String fallback) {
        String saved = settings.getString(key, null);
        if (saved != null && Arrays.asList(values).contains(saved)) return saved;
        return firstContaining(values, fallback);
    }
    private static String firstContaining(String[] values, String part) { for (String value : values) if (value.contains(part)) return value; return values.length > 0 ? values[0] : ""; }
    private static String size(long bytes) { return bytes >= 1 << 20 ? String.format(Locale.getDefault(), "%.1f MB", bytes / 1048576.0) : (bytes + 1023) / 1024 + " KB"; }
    private static String duration(double seconds) {
        long total = Math.round(seconds), hours = total / 3600, minutes = (total % 3600) / 60;
        return hours > 0 ? hours + " h " + minutes + " min" : minutes > 0 ? minutes + " min " + total % 60 + " s" : total + " s";
    }

    /** A view's top within the scrolled page. */
    private int top(View view) { int y = 0; for (View v = view; v != null && v != content; v = (View) v.getParent()) y += v.getTop(); return y; }
    private static String selected(Spinner spinner) { Object item = spinner == null ? null : spinner.getSelectedItem(); return item == null ? null : item.toString(); }
    private void fill(Spinner spinner, List<String> values, String preferred) {
        ArrayAdapter<String> adapter = new ArrayAdapter<String>(this, android.R.layout.simple_spinner_item, values) {
            @Override public View getView(int position, View convert, android.view.ViewGroup parent) { TextView view = (TextView) super.getView(position, convert, parent); view.setTextColor(ink); view.setTextSize(16);
                view.setSingleLine(false); view.setMaxLines(Integer.MAX_VALUE); return view; } // preset names are long: wrap instead of cutting them off
            @Override public View getDropDownView(int position, View convert, android.view.ViewGroup parent) { TextView view = (TextView) super.getDropDownView(position, convert, parent); view.setSingleLine(false); view.setMaxLines(Integer.MAX_VALUE); return view; }
        };
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        spinner.setAdapter(adapter);
        int index = values.indexOf(preferred); if (index >= 0) spinner.setSelection(index);
    }
    private Spinner spinner(LinearLayout parent) {
        Spinner spinner = new Spinner(this); spinner.setBackgroundTintList(ColorStateList.valueOf(teal));
        spinner.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override public void onItemSelected(AdapterView<?> p, View v, int position, long id) { updateButtons(); }
            @Override public void onNothingSelected(AdapterView<?> p) { }
        });
        spinner.setMinimumHeight(dp(48)); parent.addView(spinner, new LinearLayout.LayoutParams(-1, -2)); A11y.nameFromCaption(spinner, parent); return spinner;
    }
    private LinearLayout card(String title) {
        LinearLayout card = new LinearLayout(this); card.setOrientation(LinearLayout.VERTICAL); card.setPadding(dp(16), dp(14), dp(16), dp(14));
        GradientDrawable shape = new GradientDrawable(); shape.setColor(surface); shape.setCornerRadius(dp(20)); card.setBackground(shape);
        LinearLayout.LayoutParams layout = new LinearLayout.LayoutParams(-1, -2); layout.topMargin = dp(16); content.addView(card, layout);
        if (title != null) A11y.heading(label(card, title, 17, ink, true));
        return card;
    }
    private TextView label(LinearLayout parent, String text, int size, int color, boolean bold) {
        TextView view = new TextView(this); view.setText(text); view.setTextSize(size); view.setTextColor(color); if (bold) view.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        view.setPadding(0, dp(5), 0, dp(7)); parent.addView(view, new LinearLayout.LayoutParams(-1, -2)); return view;
    }
    private Button button(LinearLayout parent, String text, Runnable action, boolean primary) {
        Button button = styled(text, action, primary); LinearLayout.LayoutParams layout = new LinearLayout.LayoutParams(-1, -2); layout.topMargin = dp(6); parent.addView(button, layout); return button;
    }
    /** Buttons side by side; stacked at large font sizes, so a label wraps by word instead of being squeezed into half a row. */
    private LinearLayout buttonRow() {
        LinearLayout row = new LinearLayout(this); row.setOrientation(getResources().getConfiguration().fontScale >= 1.5f ? LinearLayout.VERTICAL : LinearLayout.HORIZONTAL);
        return row;
    }
    private Button rowButton(LinearLayout row, String text, Runnable action, boolean primary) {
        Button button = styled(text, action, primary); boolean stacked = row.getOrientation() == LinearLayout.VERTICAL;
        LinearLayout.LayoutParams layout = stacked ? new LinearLayout.LayoutParams(-1, -2) : new LinearLayout.LayoutParams(0, -2, 1); layout.topMargin = dp(6);
        if (row.getChildCount() > 0 && !stacked) layout.leftMargin = dp(8); row.addView(button, layout); return button;
    }
    /** A collapsible group under parent: its header button shows or hides body. */
    private Button section(LinearLayout parent, String title, LinearLayout body) {
        body.setOrientation(LinearLayout.VERTICAL);
        Button toggle = button(parent, title, () -> { }, false); toggle.setTag(title);
        toggle.setOnClickListener(view -> setSection(toggle, body, body.getVisibility() != View.VISIBLE));
        parent.addView(body, new LinearLayout.LayoutParams(-1, -2));
        setSection(toggle, body, false);
        return toggle;
    }
    /** Opens or closes a section; the header says what a tap does, and A11y.expandable speaks the state. */
    private void setSection(Button toggle, LinearLayout body, boolean open) {
        String title = (String) toggle.getTag();
        body.setVisibility(open ? View.VISIBLE : View.GONE);
        toggle.setText(open ? "Hide " + title.toLowerCase(Locale.ROOT) + " ▴" : title + " ▾");
        toggle.setContentDescription(title); A11y.expandable(toggle, open);
    }
    private Button styled(String text, Runnable action, boolean primary) {
        Button button = new A11y.DimButton(this); button.setText(text); button.setAllCaps(false); button.setMinHeight(dp(48)); button.setPadding(dp(10), dp(8), dp(10), dp(8));
        restyle(button, primary); button.setOnClickListener(view -> action.run()); return button;
    }
    /** Filled teal (primary) or the soft secondary look, in place: the button keeps its text, listener and place. */
    private void restyle(Button button, boolean primary) {
        ColorStateList disabledAware = new ColorStateList(new int[][] {new int[] {-android.R.attr.state_enabled}, new int[] {}}, new int[] {muted, primary ? (dark ? 0xff00201c : Color.WHITE) : teal});
        GradientDrawable shape = new GradientDrawable(); shape.setCornerRadius(dp(24));
        shape.setColor(primary ? new ColorStateList(new int[][] {new int[] {-android.R.attr.state_enabled}, new int[] {}}, new int[] {buttonColor, teal}) : ColorStateList.valueOf(buttonColor));
        button.setBackground(new RippleDrawable(ColorStateList.valueOf(dark ? 0x4463d5c7 : 0x33006b65), shape, null));
        button.setTextColor(disabledAware);
    }

    /** Like fill(), with a colour per row; selects by text as fill() does. */
    private void fillColoured(Spinner spinner, List<String> values, List<String> colours, String preferred) {
        spinner.setAdapter(new WorkshopUi.DottedAdapter(this, ink, muted, values, colours));
        int index = values.indexOf(preferred); if (index >= 0) spinner.setSelection(index);
    }
    private static String colourWords(String hex) { String name = WorkshopUi.colourName(hex); return name == null ? "custom" : name; }
    private int dp(int value) { return Math.round(value * getResources().getDisplayMetrics().density); }
}
