package dev.zx500rr.test;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Typeface;

/** Shared by instrument and phone preview. Caller supplies a Canvas in logical 800 x 400 pixels. */
final class StreetMapRenderer {
    private static final int W=800, H=400, CX=400, CY=200;
    private static final int INK=0xff132e34, PANEL=0xf51c3035, PAPER=0xfff7fbfa;
    private final Paint p=new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint bmp=new Paint(Paint.FILTER_BITMAP_FLAG);
    private final RectF rect=new RectF();
    private final Path path=new Path();
    private final double[] line=new double[4];
    private double[] previousRoute, projectedRoute;
    private boolean centerAvailable;

    /** Ready at the actual viewport center, useful for distinguishing surrounding tiles from GPS coverage. */
    boolean centerLoaded() { return centerAvailable; }

    /** Reverse a preview pan or touch. dx/dy are offset from (400,200) in logical map pixels. */
    static double[] atPixel(double centerLat,double centerLon,int zoom,double dx,double dy) {
        return StreetMath.atPixel(centerLat,centerLon,zoom,dx,dy);
    }

    int draw(Canvas c,TileSource source,double lat,double lon,float bearing,float accuracyMeters,
             double[] routeLatLon,int zoom,String guidance) {
        return drawViewed(c,source,lat,lon,lat,lon,bearing,accuracyMeters,routeLatLon,zoom,guidance);
    }

    int drawViewed(Canvas c,TileSource source,double centerLat,double centerLon,double gpsLat,double gpsLon,
                   float bearing,float accuracyMeters,double[] routeLatLon,int requestedZoom,String guidance) {
        int saved=c.save();
        centerAvailable=false;
        try {
            c.clipRect(0,0,W,H);
            c.drawColor(0xffd9e5e5);
            if (!valid(centerLat,centerLon)) {
                pill(c,"等待地图中心位置",CX-105,CY-22,210,42,20,true);
                return 0;
            }
            int z=source==null?Math.max(0,Math.min(StreetMath.MAX_ZOOM,requestedZoom)):source.zoomFor(requestedZoom);
            int count=1<<z;
            double world=StreetMath.worldPixels(z);
            double centerX=StreetMath.x(centerLon), centerY=StreetMath.y(centerLat);
            double left=centerX*world-CX, top=centerY*world-CY;
            int centerCol=StreetMath.tileFloor(centerX*count);
            int centerRow=Math.max(0,Math.min(count-1,StreetMath.tileFloor(centerY*count)));
            int minCol=StreetMath.tileFloor(left/StreetMath.TILE);
            int minRow=Math.max(0,StreetMath.tileFloor(top/StreetMath.TILE));
            int maxCol=(int)Math.ceil((left+W)/StreetMath.TILE)-1;
            int maxRow=Math.min(count-1,(int)Math.ceil((top+H)/StreetMath.TILE)-1);
            int shown=0;
            boolean centerLoaded=false;
            if(source!=null) {
                source.beginFrame();
                try {
                    for(int row=minRow;row<=maxRow;row++) for(int col=minCol;col<=maxCol;col++) {
                        int x=(int)Math.round(col*(double)StreetMath.TILE-left);
                        int y=(int)Math.round(row*(double)StreetMath.TILE-top);
                        Bitmap tile=source.tile(z,StreetMath.wrapColumn(col,count),row);
                        if(tile==null){ missingTile(c,x,y); continue; }
                        rect.set(x,y,x+StreetMath.TILE,y+StreetMath.TILE);
                        c.drawBitmap(tile,null,rect,bmp);
                        shown++;
                        if(col==centerCol && row==centerRow) centerLoaded=true;
                    }
                } finally { source.endFrame(); }
            }
            centerAvailable=centerLoaded;
            route(c,routeLatLon,centerX,centerY,world);
            if(valid(gpsLat,gpsLon)) {
                float x=(float)(CX+StreetMath.shortDelta(StreetMath.x(gpsLon)-centerX)*world);
                float y=(float)(CY+(StreetMath.y(gpsLat)-centerY)*world);
                if(x>=-18 && x<=W+18 && y>=-18 && y<=H+18) {
                    double metersPerPixel=metersPerPixel(gpsLat,world);
                    marker(c,x,y,bearing,accuracyMeters,metersPerPixel);
                }
            }
            if (guidance!=null && !guidance.trim().isEmpty())
                label(c,guidance,10,10,734,32,19,true);
            pill(c,"北",748,10,42,32,18,true);
            if(!centerLoaded) {
                String msg=source==null?"未选择街道底图":source.status();
                if(msg==null || msg.trim().isEmpty()) msg="此处底图尚未就绪";
                label(c,msg,10,H-71,555,29,16,false);
            }
            scale(c,metersPerPixel(centerLat,world));
            if(source!=null) attribution(c,source.attribution());
            return shown;
        } finally { c.restoreToCount(saved); }
    }
    private static boolean valid(double lat,double lon) {
        return Double.isFinite(lat) && Double.isFinite(lon) && Math.abs(lat)<=90 && Math.abs(lon)<=180;
    }
    private static double metersPerPixel(double lat,double world) {
        return Math.cos(Math.toRadians(Math.min(StreetMath.LIMIT,Math.abs(lat))))*40075016.68557849/world;
    }
    private void fill(int color) { p.setStyle(Paint.Style.FILL);p.setColor(color); }
    private void stroke(int color,float width) {
        p.setStyle(Paint.Style.STROKE);p.setStrokeWidth(width);p.setColor(color);
        p.setStrokeCap(Paint.Cap.ROUND);p.setStrokeJoin(Paint.Join.ROUND);
    }
    private void missingTile(Canvas c,int x,int y) {
        // Deliberately plain. No generated roads or invented street labels for unfetched areas.
        stroke(0xffc3d0d0,1);
        c.drawLine(x,y,x+StreetMath.TILE,y,p); c.drawLine(x,y,x,y+StreetMath.TILE,p);
    }
    private void cacheRoute(double[] route) {
        if(route==previousRoute) return;
        previousRoute=route;
        projectedRoute=null;
        if(route==null || route.length<4) return;
        double[] xy=new double[route.length & ~1];
        for(int i=0;i<xy.length;i+=2) {
            if(valid(route[i],route[i+1])) {
                xy[i]=StreetMath.x(route[i+1]); xy[i+1]=StreetMath.y(route[i]);
            } else {xy[i]=Double.NaN;xy[i+1]=Double.NaN;}
        }
        projectedRoute=xy;
    }
    private void route(Canvas c,double[] route,double centerX,double centerY,double world) {
        cacheRoute(route);
        double[] xy=projectedRoute;
        if(xy==null) return;
        path.rewind();
        double lastX=Double.NaN,lastY=Double.NaN;
        for(int i=2;i<xy.length;i+=2) {
            if(!Double.isFinite(xy[i-2]) || !Double.isFinite(xy[i])) continue;
            line[0]=CX+StreetMath.shortDelta(xy[i-2]-centerX)*world;
            line[1]=CY+(xy[i-1]-centerY)*world;
            line[2]=line[0]+StreetMath.shortDelta(xy[i]-xy[i-2])*world;
            line[3]=CY+(xy[i+1]-centerY)*world;
            if(!StreetMath.clip(line,W,H)) continue;
            if(line[0]!=lastX || line[1]!=lastY) path.moveTo((float)line[0],(float)line[1]);
            path.lineTo((float)line[2],(float)line[3]);
            lastX=line[2]; lastY=line[3];
        }
        stroke(0xfff5ffff,9); c.drawPath(path,p);
        stroke(0xff0069af,5); c.drawPath(path,p);
        int i=xy.length-2;
        float x=(float)(CX+StreetMath.shortDelta(xy[i]-centerX)*world);
        float y=(float)(CY+(xy[i+1]-centerY)*world);
        if(x>=-8 && x<W+8 && y>=-8 && y<H+8) {
            fill(PAPER); c.drawCircle(x,y,8,p); fill(0xff9c2d36); c.drawCircle(x,y,5,p);
        }
    }
    private void marker(Canvas c,float x,float y,float bearing,float accuracy,double metersPerPixel) {
        if(Float.isFinite(accuracy) && accuracy>0) {
            float radius=(float)Math.min(1100,accuracy/metersPerPixel);
            fill(0x22005aa3);c.drawCircle(x,y,radius,p);
        }
        if(!Float.isFinite(bearing)){
            fill(PAPER);c.drawCircle(x,y,11,p);fill(0xff0074b5);c.drawCircle(x,y,7,p);return;
        }
        int save=c.save();
        c.translate(x,y);c.rotate(bearing);
        path.rewind();path.moveTo(0,-17);path.lineTo(12,12);path.lineTo(0,7);path.lineTo(-12,12);path.close();
        stroke(PAPER,5);c.drawPath(path,p);fill(0xff0074b5);c.drawPath(path,p);
        c.restoreToCount(save);
    }
    private void textStyle(float size,boolean bold){
        fill(PAPER);p.setTypeface(bold?Typeface.DEFAULT_BOLD:Typeface.DEFAULT);
        p.setTextSize(size);p.setTextAlign(Paint.Align.LEFT);
    }
    private void pill(Canvas c,String text,float x,float y,float width,float height,float size,boolean bold) {
        fill(PANEL); c.drawRoundRect(x,y,x+width,y+height,8,8,p);
        textStyle(size,bold);
        float baseline=y+(height-p.ascent()-p.descent())*.5f;
        c.drawText(text,x+(width-p.measureText(text))*.5f,baseline,p);
    }
    private void label(Canvas c,String s,float x,float y,float maxWidth,float h,float size,boolean bold) {
        String text=s.replace('\n',' ').trim();
        textStyle(size,bold);
        if(p.measureText(text)>maxWidth-20) {
            int cut=p.breakText(text,true,maxWidth-20-p.measureText("…"),null);
            if(cut>0 && Character.isHighSurrogate(text.charAt(cut-1))) cut--;
            text=text.substring(0,cut)+"…";
        }
        float width=Math.min(maxWidth,p.measureText(text)+20);
        pill(c,text,x,y,width,h,size,bold);
    }
    private void scale(Canvas c,double metersPerPixel) {
        double max=94*metersPerPixel, power=Math.pow(10,Math.floor(Math.log10(max)));
        double factor=max/power;
        double length=(factor>=5?5:factor>=2?2:1)*power;
        float px=(float)(length/metersPerPixel);
        String value=length>=1000?Math.round(length/1000)+" km":length>=1?Math.round(length)+" m":"<1 m";
        float left=12, top=365, w=Math.max(66,px+18);
        fill(0xedf7fbfa);c.drawRoundRect(left,top,left+w,393,5,5,p);
        textStyle(13,true);p.setColor(INK);c.drawText(value,left+8,top+13,p);
        stroke(INK,2);
        c.drawLine(left+8,top+21,left+8+px,top+21,p);
        c.drawLine(left+8,top+17,left+8,top+21,p);
        c.drawLine(left+8+px,top+17,left+8+px,top+21,p);
    }
    private void attribution(Canvas c,String value) {
        if(value==null || value.trim().isEmpty()) return;
        String s=value.trim();
        textStyle(14,false);
        float maxWidth=640;
        // Preserve textual credits in normal-length map packages, including inline HTML converted at import.
        int chars=p.breakText(s,true,maxWidth,null);
        if(chars>0 && chars<s.length() && Character.isHighSurrogate(s.charAt(chars-1))) chars--;
        String first=s.substring(0,chars), rest=s.substring(chars).trim();
        int rows=rest.isEmpty()?1:2;
        float width=Math.min(maxWidth,Math.max(p.measureText(first),p.measureText(rest)))+16;
        float top=394-rows*19,left=W-width-8;
        fill(0xf5ffffff);c.drawRoundRect(left,top,W-8,395,4,4,p);
        textStyle(14,false);p.setColor(INK);c.drawText(first,left+8,top+15,p);
        if(rows==2){
            if(p.measureText(rest)>maxWidth) {
                int cut=p.breakText(rest,true,maxWidth-p.measureText("…"),null);
                if(cut>0 && Character.isHighSurrogate(rest.charAt(cut-1))) cut--;
                rest=rest.substring(0,cut)+"…";
            }
            c.drawText(rest,left+8,top+34,p);
        }
    }
}
