package invalid.lena.scrcpy;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

// LOCAL PATCH: list of connection sources shown on the home screen. A source
// is either an ntfy topic that publishes the target's LAN IP as a
// "local=<ip>" line (tap = read the newest line, then connect), or a fixed
// IP address ("192.168.68.52:5555", port optional) that is connected to
// directly. Both can carry a nickname.
public final class NtfySources {

    public static final String DEFAULT = "https://ntfy.sh/8f2a91c4e7b603d5a12f48bc";

    private static final String KEY = "ntfy_sources";
    private static final int MAX_BODY = 1024 * 1024;
    private static final Pattern LOCAL =
            Pattern.compile("(?:^|\\s)local=([0-9a-fA-F:.]+)");

    private NtfySources() {}

    // One ntfy topic plus an optional nickname chosen by the user.
    public static final class Source {
        public final String url;
        public final String name;

        Source(String url, String name) {
            this.url = url;
            this.name = name == null ? "" : name.trim();
        }

        public String label() {
            return name.isEmpty() ? url : name;
        }

        // A fixed address ("host:port") as opposed to an ntfy topic URL.
        public boolean isFixed() {
            return !url.startsWith("https://");
        }
    }

    public static synchronized List<Source> load(Context ctx) {
        List<Source> out = new ArrayList<>();
        String raw = Settings.prefs(ctx).getString(KEY, null);
        if (raw == null) {
            out.add(new Source(DEFAULT, ""));
            return out;
        }
        try {
            JSONArray a = new JSONArray(raw);
            for (int i = 0; i < a.length(); i++) {
                Object item = a.get(i);
                String url;
                String name = "";
                if (item instanceof JSONObject) {          // current format
                    url = normalize(((JSONObject) item).optString("url"));
                    name = ((JSONObject) item).optString("name");
                } else {                                     // older format: plain URL
                    url = normalize(String.valueOf(item));
                }
                if (url != null && indexOf(out, url) < 0) out.add(new Source(url, name));
            }
        } catch (Exception e) {
            Log.w("ntfy: unreadable source list: %s", e);
            out.clear();
            out.add(new Source(DEFAULT, ""));
        }
        return out;
    }

    public static synchronized List<Source> add(Context ctx, String input, String name) {
        String url = normalize(input);
        if (url == null) throw new IllegalArgumentException("invalid ntfy address or IP");
        List<Source> list = load(ctx);
        int at = indexOf(list, url);
        Source next = new Source(url, name);
        if (at < 0) list.add(next);
        else if (!next.name.isEmpty()) list.set(at, next);   // re-adding renames
        save(ctx, list);
        return list;
    }

    public static synchronized List<Source> rename(Context ctx, String url, String name) {
        List<Source> list = load(ctx);
        int at = indexOf(list, url);
        if (at >= 0) list.set(at, new Source(url, name));
        save(ctx, list);
        return list;
    }

    public static synchronized List<Source> remove(Context ctx, String url) {
        List<Source> list = load(ctx);
        int at = indexOf(list, url);
        if (at >= 0) list.remove(at);
        save(ctx, list);
        return list;
    }

    private static int indexOf(List<Source> list, String url) {
        for (int i = 0; i < list.size(); i++) {
            if (list.get(i).url.equals(url)) return i;
        }
        return -1;
    }

    private static void save(Context ctx, List<Source> list) {
        JSONArray a = new JSONArray();
        try {
            for (Source s : list) {
                a.put(new JSONObject().put("url", s.url).put("name", s.name));
            }
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
        Settings.prefs(ctx).edit().putString(KEY, a.toString()).apply();
    }

    private static final Pattern IPV4 =
            Pattern.compile("(\\d{1,3})\\.(\\d{1,3})\\.(\\d{1,3})\\.(\\d{1,3})");

    // A fixed IP, as "host:port" (IPv6 bracketed). Accepts "192.168.68.52",
    // "192.168.68.52:5555", "fe80::1" and "[fe80::1]:5555"; the port defaults
    // to 5555. Host names are not accepted here: a bare word is an ntfy
    // topic. Returns null when the input is not an IP literal.
    static String normalizeFixed(String s) {
        String t = s;
        if (!t.startsWith("[")) {
            int first = t.indexOf(':');
            if (first >= 0 && first != t.lastIndexOf(':')) {
                t = "[" + t + "]:5555";              // bare IPv6, no port
            } else if (first < 0) {
                t = t + ":5555";                      // bare IPv4
            }
        } else if (t.indexOf("]:") < 0) {
            if (!t.endsWith("]")) return null;
            t = t + ":5555";                          // "[v6]" without a port
        }
        Devices.Device d = Devices.parseAddress(t);
        if (d == null) return null;
        if (d.host.indexOf(':') >= 0) {
            if (!d.host.matches("[0-9a-fA-F:.]+")) return null;
        } else {
            Matcher m = IPV4.matcher(d.host);
            if (!m.matches()) return null;
            for (int i = 1; i <= 4; i++) {
                if (Integer.parseInt(m.group(i)) > 255) return null;
            }
        }
        return d.toString();
    }

    // Accepts a fixed IP (see normalizeFixed), a full ntfy URL
    // (https://ntfy.sh/topic, also a self-hosted server) or a bare topic
    // name (-> https://ntfy.sh/<topic>). Returns the canonical key of the
    // source, or null when it is not usable.
    public static String normalize(String input) {
        if (input == null) return null;
        String s = input.trim();
        if (s.isEmpty() || s.length() > 300) return null;
        String fixed = normalizeFixed(s);
        if (fixed != null) return fixed;
        if (s.indexOf("://") < 0) {
            return s.matches("[A-Za-z0-9_-]{1,64}") ? "https://ntfy.sh/" + s : null;
        }
        try {
            URI u = new URI(s);
            if (!"https".equalsIgnoreCase(u.getScheme())) return null;
            if (u.getHost() == null || u.getUserInfo() != null) return null;
            String path = u.getPath() == null ? "" : u.getPath();
            for (String tail : new String[] {"/json", "/sse", "/raw", "/"}) {
                while (path.endsWith(tail)) path = path.substring(0, path.length() - tail.length());
            }
            if (path.isEmpty()) return null;
            String port = u.getPort() < 0 ? "" : ":" + u.getPort();
            return "https://" + u.getHost().toLowerCase(java.util.Locale.ROOT) + port + path;
        } catch (Exception e) {
            return null;
        }
    }

    // Newest "local=<ip>" published on the topic (ntfy keeps ~12 h).
    // Blocking network call: run off the UI thread.
    public static String fetchIp(String base) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(base + "/json?poll=1&since=all")
                .openConnection();
        c.setConnectTimeout(10_000);
        c.setReadTimeout(15_000);
        c.setRequestProperty("Accept", "application/x-ndjson");
        try {
            int code = c.getResponseCode();
            if (code != 200) throw new IOException("ntfy answered HTTP " + code);
            String last = null;
            int total = 0;
            try (BufferedReader r = new BufferedReader(
                    new InputStreamReader(c.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = r.readLine()) != null) {
                    total += line.length() + 1;
                    if (total > MAX_BODY) break;
                    if (line.isEmpty()) continue;
                    try {
                        JSONObject o = new JSONObject(line);
                        if (!"message".equals(o.optString("event"))) continue;
                        Matcher m = LOCAL.matcher(o.optString("message"));
                        while (m.find()) last = m.group(1);
                    } catch (Exception ignored) {
                        // not a JSON line; skip
                    }
                }
            }
            if (last == null) throw new IOException("nenhuma linha local=IP nesse tópico ntfy");
            return last;
        } finally {
            c.disconnect();
        }
    }
}
