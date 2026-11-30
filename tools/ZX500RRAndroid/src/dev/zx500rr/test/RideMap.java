package dev.zx500rr.test;

import android.content.Context;
import android.graphics.Canvas;
import android.location.Location;
import android.os.PowerManager;
import android.os.SystemClock;
import java.io.File;

/** One map and GNSS stream per ride. The phone preview and the encoder each own their renderer. */
final class RideMap implements AutoCloseable {
    static volatile RideMap current;
    static volatile int darkMoves;
    static File atlasFile(Context c) { return new File(c.getFilesDir(), "streets.mbtiles"); }
    private final TileSource source;
    private final PowerManager power;
    private Route route;
    private Location fix, renderedFix;
    private GuideFrame guide = GuideFrame.message("等待卫星定位", "");
    private boolean closed;
    private int zoom;
    volatile int visibleTiles = -1;
    RideMap(Context context, TileSource source, Route route, int zoom) {
        this.source=source;
        this.power=context.getSystemService(PowerManager.class);
        this.route=route;
        setZoom(zoom);
        darkMoves=0;
    }
    synchronized int setZoom(int level) {
        zoom=source.zoomFor(Math.max(source.minZoom(),Math.min(source.maxZoom(),level)));
        return zoom;
    }
    synchronized int zoom() {return zoom;}
    synchronized Location freshFix() {
        return fix==null || age()>15000 ? null : new Location(fix);
    }
    private long age(){return SystemClock.elapsedRealtime() - fix.getElapsedRealtimeNanos()/1000000L;}
    synchronized double[] center() {
        if(fix!=null) return new double[]{fix.getLatitude(),fix.getLongitude()};
        if(route!=null) return new double[]{route.latitude(0),route.longitude(0)};
        return null;
    }
    synchronized void setRoute(Route next) {
        route=next;
        if(fix!=null) update(fix);
    }
    synchronized void update(Location point) {
        if(closed)return;
        fix=new Location(point);
        guide=route==null ? GuideFrame.message("当前位置","尚未设置路线") :
            route.locate(fix.getLatitude(),fix.getLongitude(),bearing(),fix.hasAccuracy()?fix.getAccuracy():Float.NaN);
        GuideFrame.publish(guide);
    }
    private float bearing(){
        return fix.hasBearing() && fix.hasSpeed() && fix.getSpeed()>=1 ? fix.getBearing() : Float.NaN;
    }
    synchronized boolean draw(StreetMapRenderer renderer, Canvas canvas, double[] viewCenter, boolean instrument) {
        if(closed)return false;
        double[] center=viewCenter!=null?viewCenter:center();
        if(center==null)return false;
        boolean stale=fix!=null && age()>15000;
        String info;
        if(fix==null) info="路线起点预览 · 等待卫星定位";
        else if(stale) info="定位已中断 · 显示上次位置";
        else if(route==null) info="当前位置 · 自由跟随";
        else info=guide.title+"  "+guide.distance+"  "+guide.detail;
        int painted=renderer.drawViewed(canvas,source,center[0],center[1],
                fix==null?Double.NaN:fix.getLatitude(),fix==null?Double.NaN:fix.getLongitude(),
                fix==null || stale ? Float.NaN:bearing(),fix==null||!fix.hasAccuracy()?Float.NaN:fix.getAccuracy(),
                route==null?null:route.mapPath(),zoom,info);
        if(instrument || viewCenter==null) visibleTiles=painted;
        if(instrument && renderer.centerLoaded() && !stale && fix!=null) {
            if(renderedFix==null) renderedFix=new Location(fix);
            else if(renderedFix.distanceTo(fix)>=3f) {
                if(!power.isInteractive()) darkMoves++;
                renderedFix=new Location(fix);
            }
        }
        return true;
    }
    @Override public synchronized void close() {
        if(closed)return;
        closed=true;
        if(current==this)current=null;
        source.close();
    }
}
