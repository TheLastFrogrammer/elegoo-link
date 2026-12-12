package io.github.thelastfrogrammer.elink;

import android.graphics.*;
import java.io.*;
import java.nio.*;
import java.util.*;
import java.util.zip.*;

/** Small local previews. Called only on the gallery worker, never resolves a linked URI. */
final class ProjectThumb {
    static final int SIDE = 240;
    static Bitmap read(File f, String ext) {
        if (f == null || !f.isFile()) return null;
        try {
            if (ext.equals("stl")) return stl(f);
            if (ext.equals("gcode")) {
                EmbeddedThumbnail t = EmbeddedThumbnail.fromFile(f);
                if (t == null) return null;
                Bitmap b = ThumbnailDecoder.decode(t);
                if (b == null) return null;
                float scale = Math.min(1f, SIDE / (float)Math.max(b.getWidth(), b.getHeight()));
                return Bitmap.createScaledBitmap(b, Math.max(1, Math.round(b.getWidth()*scale)), Math.max(1, Math.round(b.getHeight()*scale)), true);
            }
            if (ext.equals("3mf")) {
                try (ZipFile z = new ZipFile(f)) {
                    for (String name : new String[]{"Metadata/thumbnail.png","Metadata/plate_1.png","Metadata/plate_1_small.png","Thumbnails/thumbnail.png"}) {
                        ZipEntry entry = z.getEntry(name);
                        if (entry == null || entry.getSize() <= 0 || entry.getSize() > 2000000) continue;
                        byte[] png = new byte[(int)entry.getSize()];
                        try (DataInputStream in = new DataInputStream(z.getInputStream(entry))) { in.readFully(png); }
                        Bitmap b = image(png);
                        if (b != null) return b;
                    }
                }
            } else if (ext.matches("png|jpe?g|webp") && f.length() <= 8000000) {
                return image(java.nio.file.Files.readAllBytes(f.toPath()));
            }
        } catch (Exception unreadable) { /* The tile still has its name and file type. */ }
        return null;
    }

    private static Bitmap image(byte[] data) {
        BitmapFactory.Options o = new BitmapFactory.Options();
        o.inJustDecodeBounds = true;
        BitmapFactory.decodeByteArray(data, 0, data.length, o);
        if (o.outWidth <= 0 || o.outHeight <= 0 || Math.max(o.outWidth, o.outHeight) > 16384) return null;
        o.inJustDecodeBounds = false;
        o.inSampleSize = 1;
        while (Math.max(o.outWidth, o.outHeight) / o.inSampleSize > SIDE * 2) o.inSampleSize *= 2;
        return BitmapFactory.decodeByteArray(data, 0, data.length, o);
    }

    // Orthographic view from above and in front. Sort by mean depth for an inexpensive thumbnail.
    private static Bitmap stl(File f) throws IOException {
        if (f.length() < 84 || f.length() > 10000084) return null;
        ArrayList<float[]> faces = new ArrayList<>();
        try (RandomAccessFile in = new RandomAccessFile(f, "r")) {
            in.seek(80);
            int n = Integer.reverseBytes(in.readInt());
            if (n > 0 && 84L + 50L*n == f.length()) {
                ByteBuffer buf = ByteBuffer.allocate(50).order(ByteOrder.LITTLE_ENDIAN);
                for (int i = 0; i < n; i++) {
                    in.readFully(buf.array());
                    buf.position(12);
                    float[] face = new float[9];
                    for (int k = 0; k < 9; k++) face[k] = buf.getFloat();
                    project(face, faces);
                }
            } else if (f.length() <= 4000000) {

                float[] face = new float[9]; int k = 0;
                try (BufferedReader reader = new BufferedReader(new FileReader(f))) {
                    for (String line; (line = reader.readLine()) != null;) {
                        String v = line.trim();
                        if (!v.startsWith("vertex")) continue;
                        String[] xyz = v.split("\\s+");
                        if (xyz.length != 4) return null;
                        for (int j = 1; j <= 3; j++) face[k++] = Float.parseFloat(xyz[j]);
                        if (k == 9) { project(face, faces); face = new float[9]; k = 0; }
                    }
                }
            }
        }
        if (faces.isEmpty()) return null;
        float left = Float.MAX_VALUE, right = -left, top = left, bottom = right;
        for (float[] a : faces) for (int j = 0; j < 6; j += 2) {
            left = Math.min(left,a[j]); right = Math.max(right,a[j]);
            top = Math.min(top,a[j+1]); bottom = Math.max(bottom,a[j+1]);
        }
        float span = Math.max(right-left,bottom-top);
        if (span < 0.00001f) return null;
        faces.sort(Comparator.comparingDouble(a -> a[6]));
        Bitmap b = Bitmap.createBitmap(SIDE,SIDE,Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(b);
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        p.setStyle(Paint.Style.FILL_AND_STROKE); p.setStrokeWidth(0.9f); p.setStrokeJoin(Paint.Join.ROUND);
        Path path = new Path();
        float scale = (SIDE-24)/span;
        for (float[] a : faces) {
            path.rewind();
            for (int j = 0; j < 6; j += 2) {
                float x = SIDE/2f + (a[j]-(left+right)/2)*scale;
                float y = SIDE/2f + (a[j+1]-(top+bottom)/2)*scale;
                if (j == 0) path.moveTo(x,y); else path.lineTo(x,y);
            }
            path.close();
            int shade = (int)(a[7]*140);
            p.setColor(Color.rgb(19+shade/2,84+shade,93+shade));
            c.drawPath(path,p);
        }
        return b;
    }

    private static void project(float[] a, List<float[]> faces) {
        for (float v : a) if (!Float.isFinite(v) || Math.abs(v)>1000000) return;
        float ux=a[3]-a[0], uy=a[4]-a[1], uz=a[5]-a[2];
        float vx=a[6]-a[0], vy=a[7]-a[1], vz=a[8]-a[2];
        float x=uy*vz-uz*vy, y=uz*vx-ux*vz, z=ux*vy-uy*vx;
        double length = Math.sqrt(x*x+y*y+z*z);
        if (length == 0) return;
        float light = (float)(Math.abs(-.25*x-.48*y+.84*z)/length);
        float depth=0;
        for (int i=0;i<3;i++) {
            float u=a[i*3], v=a[i*3+1], w=a[i*3+2];
            a[i*2]=.8f*u+.6f*v;
            a[i*2+1]=.3f*u-.4f*v-.866f*w;
            depth+=.52f*u-.693f*v+.5f*w;
        }
        a[6]=depth; a[7]=light;
        faces.add(a);
    }
}
