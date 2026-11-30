package dev.zx500rr.test;

import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteException;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.text.Html;
import android.util.LruCache;
import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Locale;

/** Read-only MBTiles raster archive. The public tile() API is XYZ; MBTiles stores TMS rows. */
final class MapAtlas implements TileSource {
    private static final int MAX_BLOB = 1024 * 1024;
    private static final String READ_DATA = "CASE WHEN length(tile_data) BETWEEN 1 AND "+MAX_BLOB+
            " THEN tile_data END";
    private final SQLiteDatabase db;
    private final int[] zooms;
    private final String credit;
    private final LruCache<Long,Bitmap> cache = new LruCache<Long,Bitmap>(12*1024*1024) {
        @Override protected int sizeOf(Long key,Bitmap value) { return value.getAllocationByteCount(); }
    };
    private final LruCache<Long,Boolean> absent = new LruCache<>(192);
    private boolean closed;
    private String message = "离线地图在此处或此缩放级别没有瓦片";

    private MapAtlas(SQLiteDatabase db,int[] zooms,String credit) {
        this.db=db; this.zooms=zooms; this.credit=credit;
    }
    static MapAtlas open(File file) throws IOException {
        if (!file.isFile()) throw new IOException("未找到离线地图文件");
        SQLiteDatabase db=null;
        try {
            db=SQLiteDatabase.openDatabase(file.getAbsolutePath(),null,
                    SQLiteDatabase.OPEN_READONLY | SQLiteDatabase.NO_LOCALIZED_COLLATORS,
                    damaged -> { /* Never remove the user's imported map on a read error. */ });
            String format=metadata(db,"format").toLowerCase(Locale.ROOT);
            if (!format.isEmpty() && !format.equals("png") && !format.equals("png8") &&
                    !format.equals("jpg") && !format.equals("jpeg") && !format.equals("webp"))
                throw new IOException("请选择含街道与文字的 PNG、JPEG 或 WebP 栅格 MBTiles");
            String scheme=metadata(db,"scheme");
            if (!scheme.isEmpty() && !scheme.equalsIgnoreCase("tms"))
                throw new IOException("离线地图需要采用标准 MBTiles（TMS 行号）");
            // Query the next indexed zoom rather than GROUP BY over every row in a large atlas.
            ArrayList<Integer> levels=new ArrayList<>();
            int next=0;
            while (next<=StreetMath.MAX_ZOOM) {
                try(Cursor c=db.rawQuery("SELECT zoom_level FROM tiles WHERE zoom_level>=CAST(? AS INTEGER) "+
                        "ORDER BY zoom_level LIMIT 1", new String[]{String.valueOf(next)})) {
                    if (!c.moveToFirst()) break;
                    int found=c.getInt(0);
                    if (found<next || found>StreetMath.MAX_ZOOM) break;
                    levels.add(found);
                    next=found+1;
                }
            }
            if (levels.isEmpty()) throw new IOException("离线地图内没有可用的缩放级别");
            boolean raster=false;
            try(Cursor c=db.rawQuery("SELECT "+READ_DATA+" FROM tiles WHERE zoom_level=CAST(? AS INTEGER) LIMIT 4",
                    new String[]{String.valueOf(levels.get(0))})) {
                while(c.moveToNext()) {
                    if(c.isNull(0)) continue;
                    byte[] bytes=c.getBlob(0);
                    BitmapFactory.Options options=options(bytes);
                    if(options==null) continue;
                    Bitmap candidate=BitmapFactory.decodeByteArray(bytes,0,bytes.length,options);
                    if(candidate!=null){
                        // This temporary probe has never been given to a Canvas or shared cache.
                        candidate.recycle();
                        raster=true; break;
                    }
                }
            }
            if (!raster) throw new IOException("地图样本无法解码，请使用每块不超过 1 MiB、边长至多 1024 像素的栅格瓦片");
            String credit=plain(metadata(db,"attribution"));
            if (credit.isEmpty()) credit=plain(metadata(db,"name"));
            if (credit.isEmpty()) credit="离线 MBTiles";
            int[] zooms=new int[levels.size()];
            for(int i=0;i<zooms.length;i++) zooms[i]=levels.get(i);
            MapAtlas result=new MapAtlas(db,zooms,credit);
            db=null;
            return result;
        } catch(SQLiteException | IllegalArgumentException e) {
            throw new IOException("无法读取标准 MBTiles 地图，请检查文件格式或重新导入",e);
        } finally { if(db!=null)db.close(); }
    }
    private static String metadata(SQLiteDatabase db,String name) {
        try(Cursor c=db.rawQuery("SELECT substr(value,1,2048) FROM metadata WHERE name=? LIMIT 1",new String[]{name})) {
            return c.moveToFirst() && !c.isNull(0)?c.getString(0).trim():"";
        }
    }
    private static String plain(String data) {
        return Html.fromHtml(data,Html.FROM_HTML_MODE_COMPACT).toString().replaceAll("\\s+"," ").trim();
    }
    private static BitmapFactory.Options options(byte[] data) {
        if(data==null || data.length==0 || data.length>MAX_BLOB) return null;
        BitmapFactory.Options o=new BitmapFactory.Options();
        o.inJustDecodeBounds=true;
        BitmapFactory.decodeByteArray(data,0,data.length,o);
        if (o.outWidth<1 || o.outWidth>1024 || o.outHeight!=o.outWidth ||
                !("image/png".equals(o.outMimeType) || "image/jpeg".equals(o.outMimeType) ||
                        "image/webp".equals(o.outMimeType))) return null;
        o.inJustDecodeBounds=false; o.inSampleSize=o.outWidth>512?2:1;
        return o;
    }
    @Override public synchronized Bitmap tile(int z,int x,int y) {
        if (closed || z<minZoom() || z>maxZoom() || x<0 || y<0 || x>=(1<<z) || y>=(1<<z)) return null;
        long key=((long)z<<48)|((long)x<<24)|y;
        Bitmap held=cache.get(key);
        if(held!=null) return held;
        if(absent.get(key)!=null) return null;
        String[] args={String.valueOf(z),String.valueOf(x),String.valueOf(StreetMath.tmsRow(z,y))};
        try(Cursor c=db.rawQuery("SELECT "+READ_DATA+" FROM tiles WHERE zoom_level=CAST(? AS INTEGER) "+
                "AND tile_column=CAST(? AS INTEGER) AND tile_row=CAST(? AS INTEGER) LIMIT 1",args)) {
            if(c.moveToFirst() && !c.isNull(0)){
                byte[] data=c.getBlob(0);
                BitmapFactory.Options o=options(data);
                if(o!=null) {
                    Bitmap tile=BitmapFactory.decodeByteArray(data,0,data.length,o);
                    if(tile!=null){cache.put(key,tile);return tile;}
                }
            }
        } catch(SQLiteException e) { message="离线瓦片读取失败，请检查地图文件"; }
        absent.put(key,Boolean.TRUE);
        return null;
    }
    @Override public int minZoom(){return zooms[0];}
    @Override public int maxZoom(){return zooms[zooms.length-1];}
    @Override public int zoomFor(int requested) {
        int best=zooms[0];
        for(int z:zooms) if(Math.abs(z-requested)<Math.abs(best-requested)) best=z;
        return best;
    }
    @Override public String attribution(){return credit;}
    @Override public synchronized String status(){return message;}
    @Override public synchronized void close() {
        if(closed) return;
        closed=true;
        cache.evictAll(); absent.evictAll(); db.close();
    }
}
