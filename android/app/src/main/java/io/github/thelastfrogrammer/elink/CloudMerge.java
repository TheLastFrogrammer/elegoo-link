package io.github.thelastfrogrammer.elink;

import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * The status kept while cloud live updates are connected, when a periodic status read arrives. Live updates carry only
 * the fields that changed, so the status they built is newer than the cloud's stored copy of most fields; seen on a CC2,
 * the stored progress and time left stayed at 0 for a whole print while live updates moved them on, and taking the read
 * whole reset them every minute. So a field keeps its live value unless the read's copy was reported after that field's last live
 * update; fields live updates never sent come from the read. Pure.
 */
final class CloudMerge {
    /** A few seconds' allowance for the cloud's clock against the phone's. */
    static final long SKEW_MS = 2_000;

    /**
     * `live`: the status live updates built. `polled`: the read, its fields' report times in `fieldAt` ("group.key" →
     * epoch ms or s). `liveAt`: when the last live update arrived (phone ms). Returns a new status; neither input changes.
     */
    static JSONObject newest(JSONObject live, JSONObject polled, Map<String, Long> fieldAt, long liveAt) throws JSONException {
        return merge(live, polled, fieldAt, liveAt, new HashMap<>());
    }

    // Owned by the service main thread. Store only field names and timestamps, never printer data.
    private final Map<String, Long> newerThan = new HashMap<>();
    void reset() { newerThan.clear(); }
    void received(JSONObject partial, long now) {
        for (Iterator<String> it = partial.keys(); it.hasNext(); ) {
            String group = it.next();
            JSONObject fields = partial.optJSONObject(group);
            if (fields == null) continue;
            for (Iterator<String> keys = fields.keys(); keys.hasNext(); )
                newerThan.put(group + "." + keys.next(), now + SKEW_MS);
        }
    }
    JSONObject reconcile(JSONObject current, JSONObject poll, Map<String, Long> times) throws JSONException {
        return merge(current, poll, times, 0, newerThan);
    }
    private static JSONObject merge(JSONObject live, JSONObject polled, Map<String, Long> fieldAt,
                                    long fallback, Map<String, Long> clocks) throws JSONException {
        JSONObject out = new JSONObject(live.toString());
        for (Iterator<String> groups = polled.keys(); groups.hasNext(); ) {
            String group = groups.next();
            Object value = polled.get(group);
            if (!(value instanceof JSONObject)) { if (!out.has(group)) out.put(group, value); continue; }
            JSONObject fields = (JSONObject) value, mine = out.optJSONObject(group);
            if (mine == null) { mine = new JSONObject(); out.put(group, mine); }
            for (Iterator<String> keys = fields.keys(); keys.hasNext(); ) {
                String key = keys.next();
                String path = group + "." + key;
                Long at = fieldAt.get(path);
                long ms = at == null ? 0 : at > 100_000_000_000L ? at : at * 1000;
                Long threshold = clocks.get(path);
                if (!mine.has(key) || (threshold == null ? fallback == 0 || ms > fallback + SKEW_MS : ms > threshold)) {
                    mine.put(key, fields.get(key));
                    if (ms > 0) clocks.put(path, ms);
                }
            }
        }
        return out;
    }

    CloudMerge() { }
}
