package io.github.thelastfrogrammer.elink;

import android.content.Context;
import org.json.JSONException;
import org.json.JSONObject;
import org.json.JSONTokener;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.Proxy;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.net.ssl.SSLException;

/** Read-only, opt-in side channel. It never changes the printer profile or command route. */
final class CompanionClient {
    private CompanionClient() {}
    private static final String SECRET = "pi-companion:v1";
    private static final Pattern ADDRESS = Pattern.compile("(?i)(?:(https?)://)?([0-9]{1,3}(?:[.][0-9]{1,3}){3})(?::([0-9]{1,5}))?/?");
    private static final int LIMIT = 128 * 1024;
    private static final String INVALID = "Enter a private IPv4 address and optional port, for example 192.168.1.25:8765.";

    /** Literal addresses only. Avoid DNS lookups and prevent user info, query strings or paths in the base. */
    static String normalize(String base) throws IOException {
        Matcher m = ADDRESS.matcher(base == null ? "" : base.trim());
        if (!m.matches()) throw new IOException(INVALID);
        String[] parts = m.group(2).split("[.]");
        for (String part : parts) {
            if ((part.length() > 1 && part.startsWith("0")) || Integer.parseInt(part) > 255)
                throw new IOException(INVALID);
        }
        int a = Integer.parseInt(parts[0]), b = Integer.parseInt(parts[1]);
        if (!(a == 10 || a == 127 || (a == 172 && b >= 16 && b <= 31) || (a == 192 && b == 168)
                || (a == 100 && b >= 64 && b <= 127))) throw new IOException(INVALID);
        int port = m.group(3) == null ? 8765 : Integer.parseInt(m.group(3));
        if (port < 1 || port > 65535) throw new IOException("Choose a port between 1 and 65535.");
        String scheme = m.group(1) == null ? "http" : m.group(1).toLowerCase(Locale.ROOT);
        return scheme + "://" + m.group(2) + ":" + port;
    }

    private static void checkPassword(String password) throws IOException {
        if (password == null || !password.matches("[ -~]{16,256}"))
            throw new IOException("Use the companion password, 16 to 256 printable ASCII characters.");
    }

    /** Keep address and password in one encrypted record so a failed edit cannot mix two hosts. */
    static boolean save(Context context, String base, String password) {
        try {
            checkPassword(password);
            String record = new JSONObject().put("base", normalize(base)).put("password", password).toString();
            new CredentialStore(context).saveSecret(SECRET, record);
            return true;
        } catch (Exception unavailable) { return false; }
    }
    private static String saved(Context context, String field) {
        try {
            String record = new CredentialStore(context).load(SECRET);
            if (record.isEmpty()) return "";
            JSONObject data = new JSONObject(record);
            checkPassword(data.getString("password"));
            String base = normalize(data.getString("base"));
            return "base".equals(field) ? base : data.getString("password");
        } catch (Exception unreadable) { return ""; }
    }
    static String savedBase(Context context) { return saved(context, "base"); }
    static String savedPassword(Context context) { return saved(context, "password"); }
    static void forget(Context context) { new CredentialStore(context).forget(SECRET); }

    /** Only our own errors reach the UI. Server text, network exceptions and headers can contain private data. */
    private static final class Problem extends IOException {
        Problem(String text) { super(text); }
    }

    static JSONObject read(String base, String password) throws IOException {
        return fetch(base, password, false);
    }
    static JSONObject readHistory(String base, String password) throws IOException {
        return fetch(base, password, true);
    }
    private static JSONObject fetch(String base, String password, boolean history) throws IOException {
        String endpoint = normalize(base) + (history ? "/v1/history" : "/v1/status");
        int limit = history ? 512 * 1024 : LIMIT;
        checkPassword(password);
        HttpURLConnection c = null;
        long start = System.nanoTime();
        try {
            c = (HttpURLConnection) new URL(endpoint).openConnection(Proxy.NO_PROXY);
            c.setInstanceFollowRedirects(false);
            c.setUseCaches(false);
            c.setConnectTimeout(3000);
            c.setReadTimeout(4000);
            c.setRequestProperty("Accept", "application/json");
            c.setRequestProperty("Cache-Control", "no-cache");
            c.setRequestProperty("Authorization", "Basic " + Base64.getEncoder().encodeToString(
                    ("workshop:" + password).getBytes(StandardCharsets.US_ASCII)));
            int code = c.getResponseCode();
            if (code == 401 || code == 403) throw new Problem("Access refused. Check the companion password.");
            if (code >= 300 && code < 400) throw new Problem("Redirect blocked. Enter the companion address directly.");
            if (code == 404) throw new Problem(history ? "Start the Pi companion with --history to keep recent readings." : "Endpoint missing. Check the address and update the Pi companion.");
            if (code != 200) throw new Problem("Companion unavailable (HTTP " + code + ").");
            if (c.getContentLengthLong() > limit) throw new Problem("Companion response too large.");
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            try (InputStream in = c.getInputStream()) {
                for (int n; (n = in.read(buf)) != -1;) {
                    if (Thread.currentThread().isInterrupted() || System.nanoTime()-start > TimeUnit.SECONDS.toNanos(8))
                        throw new SocketTimeoutException();
                    if (out.size() + n > limit) throw new Problem("Companion response too large.");
                    out.write(buf, 0, n);
                }
            }
            String body = new String(out.toByteArray(), StandardCharsets.UTF_8);
            return history ? object(body) : parse(body, TimeUnit.NANOSECONDS.toMillis(System.nanoTime()-start));
        } catch (Problem e) { throw e; }
        catch (SSLException e) { throw new IOException("Secure connection failed. Check the companion certificate."); }
        catch (SocketTimeoutException e) { throw new IOException("Companion timed out. Check its address and network."); }
        catch (IOException | RuntimeException e) { throw new IOException("Cannot reach the companion. Check its service, Wi-Fi or VPN."); }
        finally { if (c != null) c.disconnect(); }
    }

    private static long count(Object value) throws JSONException {
        if (!(value instanceof Number)) throw new JSONException("number");
        Number n = (Number)value;
        if (n.longValue() < 0 || n.doubleValue() != n.longValue()) throw new JSONException("counter");
        return n.longValue();
    }
    private static boolean validTemperature(Object n) {
        if (!(n instanceof Number)) return false;
        double value = ((Number)n).doubleValue();
        return value >= -60 && value <= 2000;
    }
    private static boolean live(JSONObject source, long limit, long transit) throws JSONException {
        Object age = source.get("age_ms");
        long ms = age == JSONObject.NULL ? -1 : count(age);
        if (ms >= 0) {
            ms += Math.min(transit, Long.MAX_VALUE-ms);
            source.put("age_ms", ms);
        }
        if (!"live".equals(source.get("state"))) return false;
        if (ms >= 0 && ms < limit) return true;
        source.put("state", "stale");
        return false;
    }

    private static JSONObject object(String text) throws IOException {
        try {
            JSONTokener reader = new JSONTokener(text);
            JSONObject data = new JSONObject(reader);
            if (reader.nextClean() != 0) throw new JSONException("trailing data");
            return data;
        } catch (JSONException | RuntimeException | StackOverflowError bad) {
            throw new Problem("Invalid companion response. Check the address and companion version.");
        }
    }

    /** A channel can go stale independently of the other. Do not render old values as live data. */
    static JSONObject parse(String text, long transit) throws IOException {
        try {
            JSONObject data = object(text);
            if (!(data.get("simulated") instanceof Boolean)) throw new JSONException("schema");
            if (count(data.get("version")) != 1) throw new Problem("Unsupported companion version. Update the app and Pi together.");
            JSONObject t = data.getJSONObject("thermal"), p = data.getJSONObject("printer");
            if (!t.getString("state").matches("live|waiting|disabled|stale")
                    || !p.getString("state").matches("live|connecting|disabled|stale|rejected|disconnected"))
                throw new JSONException("state");
            count(t.get("frame"));
            Object center = t.get("center_c"), peak = t.get("maximum_c");
            if (live(t, 5000, transit)) {
                if (!validTemperature(center) || !validTemperature(peak)
                        || ((Number)center).doubleValue() > ((Number)peak).doubleValue()) throw new JSONException("temperature");
            } else {
                t.put("center_c", JSONObject.NULL).put("maximum_c", JSONObject.NULL);
            }
            JSONObject status = p.getJSONObject("status");
            if (live(p, 45000, transit)) {
                count(status.getJSONObject("machine_status").get("status"));
            } else p.put("status", new JSONObject());
            return data;
        } catch (JSONException | RuntimeException | StackOverflowError bad) {
            throw new Problem("Unexpected companion data. Check the address and companion version.");
        }
    }
}
