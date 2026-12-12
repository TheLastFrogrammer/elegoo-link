package io.github.thelastfrogrammer.elink;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.view.View;
import androidx.core.graphics.PathParser;

/** Small outline symbols for the main navigation lists. Leave file and job names alone. */
final class SectionIcon extends View {
    private final Path mark;
    private final Paint stroke = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint bg = new Paint(Paint.ANTI_ALIAS_FLAG);

    static String path(String name) {
        switch (name) {
            case "Pi companion": return "M5 5 H19 V19 H5 Z M9 9 H15 V15 H9 Z M9 2 V5 M15 2 V5 M9 19 V22 M15 19 V22 M2 9 H5 M2 15 H5 M19 9 H22 M19 15 H22";
            case "Printer connection": return "M2 8 Q12 -1 22 8 M5 12 Q12 5 19 12 M8 16 Q12 12 16 16 M12 20 h.1";
            case "Recording & alerts": return "M4 17 H20 L18 14 V9 A6 6 0 0 0 6 9 V14 Z M10 20 Q12 23 14 20 M12 2 V3";
            case "Automations & integrations": return "M3 3 H9 V9 H3 Z M15 15 H21 V21 H15 Z M9 6 H16 Q18 6 18 8 V15 M3 15 H9 V21 H3 Z M9 18 H15";
            case "Appearance": return "M12 3 A9 9 0 1 0 21 12 Q11 14 12 3 Z M18 2 V8 M15 5 H21";
            case "Storage & backup": return "M3 5 Q12 0 21 5 V19 Q12 24 3 19 Z M3 5 Q12 11 21 5 M3 12 Q12 18 21 12";
            case "Help & diagnostics": return "M3 12 A9 9 0 1 0 21 12 A9 9 0 1 0 3 12 M9 9 C9 5 16 5 15 10 Q15 11 12 13 V14 M12 18 h.1";
            case "About": return "M3 12 A9 9 0 1 0 21 12 A9 9 0 1 0 3 12 M12 7 h.1 M10 11 H12 V17 M10 17 H14";
            case "Projects": return "M3 5 H10 L12 8 H21 V20 H3 Z M3 10 H21";
            case "On this phone": return "M6 2 H18 V22 H6 Z M11 18 H13";
            case "On the printer": return "M6 8 V3 H18 V8 M6 17 H3 V8 H21 V17 H18 M6 14 H18 V21 H6 Z M17 11 h1";
            case "Temperatures, fans & speed": return "M9 14 V5 A3 3 0 0 1 15 5 V14 A5 5 0 1 1 9 14 Z M12 17 V9 M18 5 H21 M18 9 H20";
            case "Filament": return "M12 20 A9 9 0 1 1 21 11 Q21 20 12 20 H22 M12 14 A3 3 0 1 0 12 8 A3 3 0 1 0 12 14";
            case "Move & calibrate": return "M2 12 H22 M12 2 V22 M9 5 L12 2 L15 5 M9 19 L12 22 L15 19 M5 9 L2 12 L5 15 M19 9 L22 12 L19 15";
            case "Everything the printer reports": case "Statistics": return "M3 3 V21 H21 M8 16 V11 M13 16 V6 M18 16 V9";
            case "Local and cloud together": return "M6 18 A4 4 0 0 1 6 10 A6 6 0 0 1 18 10 A4 4 0 0 1 18 18 Z";
            default: return null;
        }
    }
    SectionIcon(Context context, String data, int ink, int surface) {
        super(context);
        mark = PathParser.createPathFromPathData(data);
        stroke.setStrokeWidth(1.8f);
        stroke.setStyle(Paint.Style.STROKE);
        stroke.setStrokeCap(Paint.Cap.ROUND);
        stroke.setStrokeJoin(Paint.Join.ROUND);
        stroke.setColor(ink);
        bg.setColor(surface);
        setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
    }
    @Override protected void onDraw(Canvas c) {
        float size = getWidth();
        c.drawRoundRect(0,0,size,size,size*.32f,size*.32f,bg);
        c.translate(size*.18f,size*.18f);
        c.scale(size*.64f/24,size*.64f/24);
        c.drawPath(mark,stroke);
    }
}
