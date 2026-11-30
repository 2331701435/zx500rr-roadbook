package dev.zx500rr.test;

import java.net.URLConnection;
import java.util.Locale;

/** Cache directives for a single displayed raster tile. All timestamps here are wall-clock ms. */
final class TileHttpPolicy {
    static final long WEEK = 7L * 86400 * 1000;
    final long expires;
    final boolean noStore;

    private TileHttpPolicy(long expires, boolean noStore) {
        this.expires = expires;
        this.noStore = noStore;
    }

    static TileHttpPolicy response(URLConnection c, String fallbackControl, long now) {
        String control = c.getHeaderField("Cache-Control");
        if (control == null) control = fallbackControl == null ? "" : fallbackControl;
        long lifetime = -1;
        boolean noStore = false, revalidate = false;
        for (String raw : control.toLowerCase(Locale.ROOT).split(",")) {
            String d = raw.trim();
            if ("no-store".equals(d)) noStore = true;
            if ("no-cache".equals(d) || d.startsWith("no-cache=")) revalidate = true;
            if (d.startsWith("max-age=")) {
                long seconds = seconds(d.substring(8).replace("\"", "").trim());
                if (seconds >= 0) lifetime = seconds * 1000;
            }
        }
        long date = c.getHeaderFieldDate("Date", now);
        long age = Math.max(Math.max(0, seconds(c.getHeaderField("Age"))) * 1000, Math.max(0, now - date));
        long until = c.getHeaderFieldDate("Expires", -1);
        if (lifetime < 0 && until >= 0) lifetime = Math.max(0, until - date);
        if (lifetime < 0) { lifetime = WEEK; age = 0; }
        return new TileHttpPolicy(now + (revalidate ? 0 : Math.max(0, lifetime - age)), noStore);
    }

    static long retryDelay(URLConnection c, long now) {
        String value = c.getHeaderField("Retry-After");
        long s = seconds(value);
        if (s >= 0) return Math.max(1000, s * 1000);
        return Math.max(60_000, c.getHeaderFieldDate("Retry-After", 0) - now);
    }

    private static long seconds(String value) {
        if (value == null) return -1;
        try {
            long n = Long.parseLong(value.trim());
            return n < 0 ? -1 : Math.min(n, Integer.MAX_VALUE);
        } catch (NumberFormatException e) { return -1; }
    }
}
