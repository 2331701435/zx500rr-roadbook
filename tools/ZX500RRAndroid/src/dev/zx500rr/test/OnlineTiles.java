package dev.zx500rr.test;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.os.SystemClock;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Interactive street tiles. Only the current visible viewport is queued; a single worker does all I/O. */
final class OnlineTiles implements TileSource {
    private static final int MAX_IMAGE_BYTES = 512 * 1024;
    private static final long MAX_DISK_BYTES = 96L * 1024 * 1024;
    private static final String USER_AGENT = "ZX500RR-Roadbook/0.2 (Android; dev.zx500rr.test)";
    private final File cacheFile;
    private final ConnectivityManager connectivity;
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final LinkedHashMap<Long, Tile> memory = new LinkedHashMap<>(64, .75f, true);
    private final ThreadLocal<LinkedHashSet<Long>> drawn =
            ThreadLocal.withInitial(LinkedHashSet::new);
    private final LinkedHashSet<Long> queued = new LinkedHashSet<>();
    private final LinkedHashSet<Long> visibleLast = new LinkedHashSet<>();
    private Long fetching;
    private long lastFrame;
    private boolean draining;
    private volatile boolean closed;
    private volatile HttpURLConnection connection;
    private volatile String state = "正在载入在线底图";

    // Only accessed by the worker, including on close.
    private SQLiteDatabase db;
    private int writes;
    private long networkRetry;

    private static final class Tile {
        Bitmap image;
        long expires, retryAt;
        boolean transientOnly;
    }
    private static final class Stored {
        byte[] png;
        long expires;
        String etag, modified, control;
    }

    OnlineTiles(Context context) {
        Context app = context.getApplicationContext();
        connectivity = app.getSystemService(ConnectivityManager.class);
        cacheFile = new File(app.getCacheDir(), "osm-street-v1.db");
    }
    @Override public int minZoom() { return 0; }
    @Override public int maxZoom() { return 19; }
    @Override public String attribution() { return "© OpenStreetMap contributors"; }
    @Override public String status() { return state; }
    @Override public void beginFrame() { drawn.get().clear(); }

    @Override public synchronized Bitmap tile(int z, int x, int y) {
        if (closed || z < 0 || z > maxZoom() || x < 0 || y < 0 || x >= (1<<z) || y >= (1<<z)) return null;
        long id = ((long)z << 48) | ((long)x << 24) | y;
        drawn.get().add(id);
        Tile t = memory.get(id);
        if (t == null) { t = new Tile(); memory.put(id,t); }
        if (!visibleLast.contains(id) && !t.transientOnly && t.expires <= System.currentTimeMillis())
            t.image = null;
        return t.image;
    }
    @Override public synchronized void endFrame() {
        if (closed) return;
        LinkedHashSet<Long> visible = drawn.get();
        queued.clear();
        lastFrame = SystemClock.elapsedRealtime();
        long now = System.currentTimeMillis();
        for (Long id : visible) {
            Tile t = memory.get(id);
            if (t != null && !id.equals(fetching) && t.retryAt <= lastFrame &&
                    (t.image == null || (!t.transientOnly && t.expires <= now))) queued.add(id);
        }
        visibleLast.clear();
        visibleLast.addAll(visible);
        // All callers borrow Bitmaps; drop references, never recycle a bitmap somebody could be drawing.
        Iterator<Map.Entry<Long,Tile>> it = memory.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<Long,Tile> e = it.next();
            if (!visible.contains(e.getKey()) && (e.getValue().transientOnly || memory.size() > 56)) it.remove();
        }
        if (!queued.isEmpty() && !draining) {
            draining = true;
            worker.execute(this::drain);
        }
    }

    private void drain() {
        while (true) {
            long id;
            synchronized (this) {
                if (closed || queued.isEmpty() || SystemClock.elapsedRealtime() - lastFrame > 3000) {
                    queued.clear(); draining = false; fetching = null;
                    return;
                }
                Iterator<Long> next = queued.iterator();
                id = next.next(); next.remove(); fetching = id;
            }
            try { load(id); }
            catch (IOException | RuntimeException e) {
                if (!closed) {
                    state = "在线底图暂未载入，请检查互联网";
                    networkRetry = Math.max(networkRetry, SystemClock.elapsedRealtime() + 4000);
                    retry(id, 12_000);
                }
            } finally {
                synchronized (this) { fetching = null; }
            }
        }
    }

    private synchronized void result(long id, Bitmap bitmap, TileHttpPolicy policy) {
        Tile t = memory.get(id);
        if (t == null || closed) return;
        t.image=bitmap; t.expires=policy.expires; t.transientOnly=policy.noStore;
        t.retryAt=SystemClock.elapsedRealtime()+(policy.expires<=System.currentTimeMillis()?60_000:2000);
        state="正在载入在线底图";
    }
    private synchronized void fromDisk(long id, Bitmap bitmap, long expiry) {
        Tile t = memory.get(id);
        if (t == null || closed) return;
        t.image=bitmap; t.expires=expiry; t.transientOnly=false; t.retryAt=0;
        state="正在载入在线底图";
    }
    private synchronized void retry(long id, long delay) {
        Tile t = memory.get(id);
        if (t != null) t.retryAt=SystemClock.elapsedRealtime()+delay;
    }

    private SQLiteDatabase database() {
        if (db == null) {
            db = SQLiteDatabase.openOrCreateDatabase(cacheFile, null);
            db.execSQL("CREATE TABLE IF NOT EXISTS tiles(id INTEGER PRIMARY KEY, png BLOB NOT NULL,"+
                    "expiry INTEGER NOT NULL, etag TEXT, modified TEXT, control TEXT, used INTEGER NOT NULL)");
        }
        return db;
    }
    private Stored stored(long id) {
        String[] args = {Long.toString(id)};
        try (Cursor c=database().rawQuery("SELECT png,expiry,etag,modified,control FROM tiles WHERE id=?",args)) {
            if (!c.moveToFirst()) return null;
            Stored s = new Stored();
            s.png=c.getBlob(0); s.expires=c.getLong(1); s.etag=c.getString(2); s.modified=c.getString(3); s.control=c.getString(4);
            return s;
        }
    }
    private void store(long id, Stored s) {
        ContentValues v=new ContentValues();
        v.put("id",id); v.put("png",s.png); v.put("expiry",s.expires); v.put("etag",s.etag);
        v.put("modified",s.modified); v.put("control",s.control); v.put("used",System.currentTimeMillis());
        database().insertWithOnConflict("tiles",null,v,SQLiteDatabase.CONFLICT_REPLACE);
        if ((writes++ & 31) == 0) {
            long total;
            try (Cursor c=db.rawQuery("SELECT coalesce(sum(length(png)),0) FROM tiles",null)) {
                c.moveToFirst(); total=c.getLong(0);
            }
            if (total>MAX_DISK_BYTES)
                db.execSQL("DELETE FROM tiles WHERE id IN (SELECT id FROM tiles ORDER BY used LIMIT 192)");
        }
    }

    static Network internet(Context context) {
        return internet(context.getSystemService(ConnectivityManager.class));
    }
    private static Network internet(ConnectivityManager connectivity) {
        if (connectivity == null) return null;
        Network selected=connectivity.getActiveNetwork();
        NetworkCapabilities current=selected==null?null:connectivity.getNetworkCapabilities(selected);
        if (usable(current)) return selected;
        if (current!=null && current.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) return null;
        for (Network n:connectivity.getAllNetworks())
            if (usable(connectivity.getNetworkCapabilities(n))) return n;
        return null;
    }
    private static boolean usable(NetworkCapabilities n) {
        return n!=null && n.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                n.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED);
    }
    private void load(long id) throws IOException {
        Stored s=stored(id);
        long now=System.currentTimeMillis();
        if (s!=null && s.expires>now) {
            Bitmap b=decode(s.png);
            if (b!=null) {
                database().execSQL("UPDATE tiles SET used=? WHERE id=?",new Object[]{now,id});
                fromDisk(id,b,s.expires); return;
            }
            database().delete("tiles","id=?",new String[]{Long.toString(id)});
            s=null;
        }
        long delay=networkRetry-SystemClock.elapsedRealtime();
        if (delay>0) {retry(id,delay);return;}
        Network n=internet(connectivity);
        if (n==null) {
            state="没有可用的互联网，请检查手机数据网络";
            retry(id,4000); return;
        }
        int z=(int)(id>>>48), x=(int)((id>>>24)&0xffffff), y=(int)(id&0xffffff);
        URL address=new URL("https://tile.openstreetmap.org/"+z+"/"+x+"/"+y+".png");
        HttpURLConnection c=(HttpURLConnection)n.openConnection(address);
        connection=c;
        try {
            if (closed) return;
            c.setConnectTimeout(5500); c.setReadTimeout(8000); c.setInstanceFollowRedirects(false);
            c.setRequestProperty("User-Agent",USER_AGENT); c.setRequestProperty("Accept","image/png");
            if (s!=null && s.etag!=null) c.setRequestProperty("If-None-Match",s.etag);
            if (s!=null && s.modified!=null) c.setRequestProperty("If-Modified-Since",s.modified);
            int code=c.getResponseCode();
            if (code!=200 && (code!=304 || s==null)) {
                long wait=code==404 ? 86400_000 : code==403 ? 3600_000 : TileHttpPolicy.retryDelay(c,now);
                if (code==403 || code==429 || code>=500)
                    networkRetry=SystemClock.elapsedRealtime()+wait;
                state=code==429 ? "底图服务暂缓，请稍后再试" : "在线底图未返回图像（HTTP "+code+"）";
                retry(id,wait);return;
            }
            if (code==200) {
                if (c.getContentLengthLong()>MAX_IMAGE_BYTES) throw new IOException("图幅过大");
                s=new Stored();
                try (InputStream in=c.getInputStream(); ByteArrayOutputStream out=new ByteArrayOutputStream(16384)) {
                    byte[] buffer=new byte[8192]; int count;
                    while ((count=in.read(buffer))!=-1) {
                        if (out.size()+count>MAX_IMAGE_BYTES) throw new IOException("图幅过大");
                        out.write(buffer,0,count);
                    }
                    s.png=out.toByteArray();
                }
            }
            Bitmap b=decode(s.png);
            if (b==null) {
                database().delete("tiles","id=?",new String[]{Long.toString(id)});
                throw new IOException("在线图幅不是有效的 256 像素地图");
            }
            TileHttpPolicy policy=TileHttpPolicy.response(c,s.control,System.currentTimeMillis());
            s.expires=policy.expires;
            if (c.getHeaderField("ETag")!=null) s.etag=c.getHeaderField("ETag");
            if (c.getHeaderField("Last-Modified")!=null) s.modified=c.getHeaderField("Last-Modified");
            if (c.getHeaderField("Cache-Control")!=null) s.control=c.getHeaderField("Cache-Control");
            if (policy.noStore) database().delete("tiles","id=?",new String[]{Long.toString(id)});
            else store(id,s);
            result(id,b,policy);
        } finally {
            c.disconnect();
            connection=null;
        }
    }
    private static Bitmap decode(byte[] png) {
        if (png==null || png.length==0 || png.length>MAX_IMAGE_BYTES) return null;
        BitmapFactory.Options options=new BitmapFactory.Options();
        options.inJustDecodeBounds=true; BitmapFactory.decodeByteArray(png,0,png.length,options);
        if (options.outWidth!=256 || options.outHeight!=256) return null;
        options.inJustDecodeBounds=false; return BitmapFactory.decodeByteArray(png,0,png.length,options);
    }

    @Override public void close() {
        HttpURLConnection running;
        synchronized (this) {
            if (closed) return;
            closed=true; queued.clear(); memory.clear(); running=connection;
            worker.execute(()->{ if (db!=null) {db.close();db=null;} });
            worker.shutdown();
        }
        if (running!=null) {
            Thread cancel = new Thread(running::disconnect, "cancel-online-map");
            cancel.setDaemon(true);
            cancel.start();
        }
    }
}
