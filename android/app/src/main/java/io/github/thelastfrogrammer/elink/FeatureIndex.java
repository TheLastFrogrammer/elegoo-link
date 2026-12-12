package io.github.thelastfrogrammer.elink;

import java.util.*;

/**
 * "Find a feature": every place in the app a hobbyist may look for, with the words they might use, ranked for a query.
 * Each feature names the tab it lives on and the visible text of the button or heading to bring into view; whether choosing
 * it presses that button is decided per feature (only for opening screens and dialogs, never for printer-changing actions).
 * Independent of Android.
 */
final class FeatureIndex {
    /**
     * The main screen's tabs, named for what you came to do: Print (the print in progress, with its camera), Printer (controls and
     * upkeep), Files (what to print), History (what was printed) and Settings.
     */
    static final int PRINT = 0, PRINTER = 1, FILES = 2, HISTORY = 3, SETTINGS = 4;
    static final String[] TABS = {"Print", "Printer", "Files", "History", "Settings"};
    /**
     * What has to happen before the target is visible, beyond opening the section of the tab that holds it (found by the
     * target's text, so features never name sections).
     */
    enum Prepare { NONE, SETTINGS_LOCAL, SETTINGS_CLOUD, ADVANCED_CONNECTION }

    static final class Feature {
        final String id, title, words; final int tab; final String target; final Prepare prepare; final boolean press;
        /** The card heading to show instead when the target is hidden (for example printer controls while it prints). */
        String fallback = "";
        Feature or(String heading) { fallback = heading; return this; }
        Feature(String id, String title, String words, int tab, String target, Prepare prepare, boolean press) {
            this.id = id; this.title = title; this.words = words; this.tab = tab; this.target = target; this.prepare = prepare; this.press = press;
        }
        String where() { return TABS[tab]; }
    }

    /** press = true only where the button opens a screen or a dialog that asks again before changing anything. */
    static final List<Feature> ALL = Collections.unmodifiableList(Arrays.asList(
        // Print
        new Feature("toolpath", "Live toolpath", "toolpath gcode viewer layers 3d preview live follow print", PRINT, "Live toolpath", Prepare.NONE, true),
        new Feature("camera", "Watch the camera", "camera video watch stream live view webcam", PRINT, "Camera", Prepare.NONE, false),
        new Feature("camera-3d", "Line up the camera in 3D", "camera line up align overlay 3d position lens", PRINT, "Line up the camera in 3D", Prepare.NONE, true),
        new Feature("snapshot", "Camera snapshot", "snapshot photo picture save image", PRINT, "Snapshot", Prepare.NONE, false),
        new Feature("light", "Printer light", "light lamp led illumination", PRINT, "Light o", Prepare.NONE, false).or("Controls"),
        // Printer
        new Feature("temperature", "Set heater temperatures", "temperature heat preheat nozzle bed hotend", PRINTER, "Set heater temperatures", Prepare.NONE, true).or("Temperatures, fans & speed"),
        new Feature("fan", "Fan setting", "fan cooling part fan aux chamber", PRINTER, "Fan setting", Prepare.NONE, true).or("Temperatures, fans & speed"),
        new Feature("speed", "Print speed mode", "speed silent sport ludicrous balanced", PRINTER, "Print speed mode", Prepare.NONE, true).or("Temperatures, fans & speed"),
        new Feature("load", "Load or unload filament", "filament load unload change spool feed retract", PRINTER, "Load filament", Prepare.NONE, false).or("Filament"),
        new Feature("tray", "CANVAS tray filament", "canvas tray multicolour multi colour ams refill", PRINTER, "Load or unload a CANVAS tray", Prepare.NONE, false).or("Filament"),
        new Feature("spools", "Spools and filament left", "spool spools filament left remaining weight grams inventory stock enough run out", PRINTER, "Spools", Prepare.NONE, false),
        new Feature("move", "Move axes or home", "move jog axis axes home x y z bed", PRINTER, "Move axes", Prepare.NONE, false).or("Move & calibrate"),
        new Feature("level", "Auto-level bed", "level leveling levelling mesh bed calibration probe", PRINTER, "Auto-level bed", Prepare.NONE, false).or("Move & calibrate"),
        new Feature("bedmesh", "Bed mesh: the shape of the bed", "bed mesh map shape flat flatness warped warp tilt probe heightmap height map compare", PRINTER, "Bed mesh…", Prepare.NONE, true).or("Move & calibrate"),
        new Feature("vibration", "Vibration test", "vibration input shaping resonance shaper calibration", PRINTER, "Vibration test", Prepare.NONE, false).or("Move & calibrate"),
        new Feature("ai", "Printer's own spaghetti detection", "ai detection spaghetti foreign object camera check printer", PRINTER, "The printer's own camera checks", Prepare.NONE, false).or("Printer status"),
        new Feature("emergency", "Emergency stop", "emergency stop halt kill abort urgent", PRINTER, "Emergency stop", Prepare.NONE, false).or("Printer status"),
        // Files
        new Feature("printer-files", "Files on the printer", "files gcode printer storage usb print start delete download", FILES, "On the printer", Prepare.NONE, false),
        new Feature("slice", "Slice a model", "slice slicer stl 3mf obj step model prepare", FILES, "Slice a model", Prepare.NONE, true),
        new Feature("find-models", "Find models online", "find download thingiverse printables makerworld cults myminifactory search models online browse browser firefox ad blocker ublock adblock", FILES, "Find models online", Prepare.NONE, true),
        new Feature("calibration", "Calibration prints", "calibration pressure advance pa flow temperature tower retraction input shaping test print", FILES, "Slice a model", Prepare.NONE, true),
        new Feature("recent", "Recent slices", "recent sliced previous last gcode", FILES, "All recent slices", Prepare.NONE, true),
        new Feature("upload", "Send a G-code file from the phone", "upload send gcode phone choose file", FILES, "Choose G-code", Prepare.NONE, true),
        // History
        new Feature("history", "Print history and Print again", "history past prints reprint print again details", HISTORY, "The printer's history", Prepare.NONE, false),
        new Feature("timelapse", "Timelapse videos", "timelapse video recording movie", HISTORY, "The printer's history", Prepare.NONE, false),
        new Feature("recordings", "Print recordings and charts", "recordings charts graphs log temperature progress csv pictures snapshots", HISTORY, "All print recordings…", Prepare.NONE, true),
        new Feature("stats", "Printing statistics", "statistics stats hours success rate how much filament used total summary", HISTORY, "Statistics", Prepare.NONE, false),
        new Feature("price", "Filament and energy prices, print cost", "cost price money spend filament per kg euro dollar energy electricity power watts kwh", HISTORY, "Prices", Prepare.NONE, true),
        new Feature("health", "Printer health over time", "health wear heater heating slower thermistor bed tilt drift flatness probe repeatability trend worn ageing aging", HISTORY, "Printer health…", Prepare.NONE, true),
        new Feature("maintenance", "Maintenance reminders", "maintenance reminder clean nozzle plate belts lubricate service upkeep hours", HISTORY, "Maintenance reminders…", Prepare.NONE, true),
        new Feature("phonestorage", "Phone storage used by recordings", "phone storage space free up delete pictures videos clean up limit size recordings", SETTINGS, "Storage…", Prepare.NONE, true),
        new Feature("storage", "Printer storage space", "storage space disk capacity free full", FILES, "Refresh storage", Prepare.NONE, false),
        // Settings
        new Feature("connect", "Connect on Wi-Fi", "connect local lan wifi ip access code printer address", SETTINGS, "Printer connection", Prepare.SETTINGS_LOCAL, false),
        new Feature("pi-companion", "Pi companion", "raspberry pi companion thermal flir monitor temperature readings", SETTINGS, "Pi companion", Prepare.NONE, true),
        new Feature("cloud", "Elegoo cloud sign-in", "cloud elegoo account sign in login remote away", SETTINGS, "Elegoo cloud", Prepare.SETTINGS_CLOUD, false),
        new Feature("vpn", "Remote access through a VPN", "vpn remote tailscale away route", SETTINGS, "Remote access setup", Prepare.ADVANCED_CONNECTION, true),
        new Feature("printers", "Saved printers", "saved printers profiles switch printer", SETTINGS, "Saved printers", Prepare.SETTINGS_LOCAL, true),
        new Feature("appearance", "Appearance (dark mode)", "appearance theme dark light night", SETTINGS, "Appearance", Prepare.NONE, true),
        new Feature("pictures", "Camera pictures during prints", "pictures snapshots interval photos timelapse recording camera", SETTINGS, "Recording pictures", Prepare.NONE, true),
        new Feature("alerts", "Notifications", "notifications alerts done finished fault first layer picture watch stuck stall failure temperature", SETTINGS, "Completion and new fault notifications", Prepare.NONE, false),
        new Feature("automations", "Automation workshop", "automation automations rules triggers webhook webhooks tasker ifttt ntfy discord light off after print last print of the day templates share", SETTINGS, "Automation workshop", Prepare.NONE, true),
        new Feature("addedcameras", "Add a camera", "camera cameras webcam add extra second aftermarket ip camera esp32 mjpeg snapshot go2rtc timelapse angle", PRINT, "Add a camera…", Prepare.NONE, false),
        new Feature("projects", "Projects", "projects project plan parts planned part bill of materials bom assembly files organize group link folder lid clips purchased tasks", FILES, "Projects", Prepare.NONE, false),
        new Feature("backup", "Back up and restore", "backup back up restore export import new phone transfer settings save move", SETTINGS, "Back up settings…", Prepare.NONE, true),
        new Feature("guardian", "Print guardian (beta)", "guardian failure detection spaghetti blob detached knocked camera ai watch print", SETTINGS, "Print guardian (beta)", Prepare.NONE, false),
        new Feature("probe", "Probe the printer", "probe diagnostics ports methods debug", SETTINGS, "Probe printer", Prepare.NONE, true),
        new Feature("fieldcheck", "Field check", "field test check hardware checklist report problems try verify", SETTINGS, "Field check", Prepare.NONE, true),
        new Feature("companion", "Serial access research", "uart console helper root shell firmware hook exact file journal timelapse logs", SETTINGS, "Serial access research…", Prepare.NONE, true),
        new Feature("print-options", "Print options", "print options pictures interval layer alert automations this print preview toolpath instead of camera", PRINT, "Print options…", Prepare.NONE, true).or("Controls"),
        new Feature("integrations", "Other apps: TV, dashboards, relay", "tv fire tv television tablet dashboard api other apps integration stream camera relay reddit server webhook watch remote browser", SETTINGS, "Other apps…", Prepare.NONE, true),
        new Feature("homeassistant", "Home Assistant", "home assistant mqtt broker dashboard sensors automation smart home", SETTINGS, "Send to Home Assistant", Prepare.NONE, false),
        new Feature("logs", "View logs", "logs log events history debug errors camera connection commands messages", SETTINGS, "View logs", Prepare.NONE, true),
        new Feature("cameracheck", "Camera check", "camera check test video not working diagnose stream cloud", PRINT, "Camera check", Prepare.NONE, false),
        new Feature("diagnostics", "Share diagnostics", "diagnostics logs report bug share", SETTINGS, "Share diagnostics", Prepare.NONE, true),
        new Feature("help", "Connection help", "help connection trouble lan only access code where", SETTINGS, "Connection help", Prepare.NONE, true),
        new Feature("about", "About and licences", "about licence license version open source", SETTINGS, "About & licenses", Prepare.NONE, true)));

    static Feature byId(String id) { for (Feature f : ALL) if (f.id.equals(id)) return f; return null; }

    /**
     * Features for a query, best first: a title starting with the query, then a word of the title, then a search word, then
     * anywhere; every word of the query must match somewhere. An empty query lists the recently used first, then the rest.
     */
    static List<Feature> search(String query, List<String> recent) {
        String q = query == null ? "" : query.trim().toLowerCase(Locale.ROOT);
        List<Feature> out = new ArrayList<>();
        if (q.isEmpty()) {
            for (String id : recent) { Feature f = byId(id); if (f != null && !out.contains(f)) out.add(f); }
            for (Feature f : ALL) if (!out.contains(f)) out.add(f);
            return out;
        }
        String[] terms = q.split("\\s+");
        List<Object[]> scored = new ArrayList<>();
        for (Feature f : ALL) {
            String title = f.title.toLowerCase(Locale.ROOT), words = f.words + " " + f.where().toLowerCase(Locale.ROOT);
            int score = 0; boolean all = true;
            for (String term : terms) {
                int s = title.startsWith(term) ? 40 : (" " + title).contains(" " + term) ? 30 : (" " + words + " ").contains(" " + term) ? 20 : title.contains(term) || words.contains(term) ? 10 : 0;
                if (s == 0) { all = false; break; }
                score += s;
            }
            if (!all) continue;
            int recency = recent.indexOf(f.id); if (recency >= 0) score += 5 - Math.min(4, recency);
            scored.add(new Object[] {score, f});
        }
        scored.sort((a, b) -> (Integer) b[0] - (Integer) a[0]);
        for (Object[] s : scored) out.add((Feature) s[1]);
        return out;
    }

    /** The recently used list after using `id`: it moves to the front; five are kept. */
    static List<String> used(List<String> recent, String id) {
        List<String> next = new ArrayList<>(recent); next.remove(id); next.add(0, id);
        while (next.size() > 5) next.remove(next.size() - 1);
        return next;
    }
}
