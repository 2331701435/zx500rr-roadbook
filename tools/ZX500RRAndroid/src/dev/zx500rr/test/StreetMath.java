package dev.zx500rr.test;

/** All map geometry uses a north-up Web Mercator world in [0,1] before conversion to pixels. */
final class StreetMath {
    static final double LIMIT = 85.0511287798066;
    static final int TILE = 256;
    static final int MAX_ZOOM = 24;
    private StreetMath() {}

    static double x(double lon) { return (lon + 180) / 360; }
    static double y(double lat) {
        double sin = Math.sin(Math.toRadians(Math.max(-LIMIT, Math.min(LIMIT, lat))));
        return Math.max(0, Math.min(1, .5 - Math.log((1 + sin) / (1 - sin)) / (4 * Math.PI)));
    }
    static double shortDelta(double delta) { return delta - Math.floor(delta + .5); }
    static int wrapColumn(int x, int count) { return Math.floorMod(x, count); }
    static int tmsRow(int z, int y) { return (1 << z) - 1 - y; }
    static int tileFloor(double worldTiles) { return (int)Math.floor(worldTiles); }
    static double worldPixels(int z) { return (double)TILE * (1 << z); }

    static double[] atPixel(double lat,double lon,int zoom,double dx,double dy) {
        double world=worldPixels(Math.max(0,Math.min(MAX_ZOOM,zoom)));
        double column=x(lon)+dx/world;
        double row=Math.max(0,Math.min(1,y(lat)+dy/world));
        double newLon=(column-Math.floor(column))*360-180;
        double newLat=Math.toDegrees(Math.atan(Math.sinh(Math.PI*(1-2*row))));
        return new double[]{newLat,newLon};
    }

    /** Clip one segment to the viewport before conversion to Android Path floats. */
    static boolean clip(double[] line, double right, double bottom) {
        for (int i = 0; i < 5; i++) {
            double x0=line[0], y0=line[1], x1=line[2], y1=line[3];
            int a=outside(x0,y0,right,bottom), b=outside(x1,y1,right,bottom);
            if ((a | b)==0) return true;
            if ((a & b)!=0) return false;
            int side=a!=0?a:b;
            double x, y;
            if ((side & 1)!=0 || (side & 2)!=0) {
                x=(side & 1)!=0?0:right;
                y=y0+(y1-y0)*(x-x0)/(x1-x0);
            } else {
                y=(side & 4)!=0?0:bottom;
                x=x0+(x1-x0)*(y-y0)/(y1-y0);
            }
            int k=a!=0?0:2;
            line[k]=x; line[k+1]=y;
        }
        return false;
    }
    private static int outside(double x,double y,double right,double bottom) {
        return (x<0?1:x>right?2:0) | (y<0?4:y>bottom?8:0);
    }
}
