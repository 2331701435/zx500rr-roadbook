package dev.zx500rr.test;

import java.net.URL;
import java.net.URLConnection;
import java.util.HashMap;
import java.util.Map;

public final class TileHttpPolicyTest {
    private static final class Reply extends URLConnection {
        final Map<String,String> fields=new HashMap<>();
        final Map<String,Long> dates=new HashMap<>();
        Reply() throws Exception {super(new URL("https://example.invalid/"));}
        public void connect() {}
        @Override public String getHeaderField(String name) {return fields.get(name);}
        @Override public long getHeaderFieldDate(String name,long fallback){return dates.getOrDefault(name,fallback);}
    }
    private static void check(boolean ok){if (!ok) throw new AssertionError();}
    public static void main(String[] args) throws Exception {
        Reply r=new Reply(); long now=1_000_000_000L;
        check(TileHttpPolicy.response(r,null,now).expires==now+7L*86400*1000);
        r.fields.put("Cache-Control","public, max-age=1209600");
        r.fields.put("Age","36");
        check(TileHttpPolicy.response(r,null,now).expires==now+(1209600L-36)*1000);
        r.fields.put("Cache-Control","no-store, max-age=120");
        check(TileHttpPolicy.response(r,null,now).noStore);
        r.fields.put("Cache-Control","no-cache, max-age=120");
        check(TileHttpPolicy.response(r,null,now).expires==now);
        r.fields.clear();
        check(TileHttpPolicy.response(r,"max-age=800000",now).expires==now+800000_000L);
        r.dates.put("Date",now-1000);r.dates.put("Expires",now+50000);
        check(TileHttpPolicy.response(r,null,now).expires==now+50000);
        r.fields.put("Retry-After","180");
        check(TileHttpPolicy.retryDelay(r,now)==180_000);
        r.fields.clear();r.dates.put("Retry-After",now+150000);
        check(TileHttpPolicy.retryDelay(r,now)==150000);
        System.out.println("PASS tile caching: header TTL, 7-day fallback, Age, no-store, no-cache, 304 fallback, Expires, Retry-After.");
    }
}
