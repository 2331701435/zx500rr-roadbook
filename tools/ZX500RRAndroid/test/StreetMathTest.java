package dev.zx500rr.test;

/** Plain JVM checks for map positioning, viewport clipping, touches and MBTiles row orientation. */
public final class StreetMathTest {
    private static void near(double a,double b,double epsilon) {
        if(!(Math.abs(a-b)<=epsilon)) throw new AssertionError(a+" != "+b);
    }
    private static void check(boolean ok) { if(!ok) throw new AssertionError(); }
    public static void main(String[] args) {
        near(StreetMath.x(0),.5,1e-14);
        near(StreetMath.y(0),.5,1e-14);
        near(StreetMath.y(StreetMath.LIMIT),0,1e-12);
        near(StreetMath.y(-StreetMath.LIMIT),1,1e-12);
        near(StreetMath.shortDelta(StreetMath.x(-179.99)-StreetMath.x(179.99)),.02/360,1e-12);
        check(StreetMath.wrapColumn(-1,8)==7 && StreetMath.wrapColumn(8,8)==0);
        check(StreetMath.tmsRow(2,0)==3 && StreetMath.tmsRow(2,3)==0);
        check(StreetMath.tileFloor(-.01)==-1);
        double[] pos=StreetMath.atPixel(22.3,114.2,16,125,-60);
        check(pos[0]>22.3 && pos[1]>114.2);
        near((StreetMath.x(pos[1])-StreetMath.x(114.2))*StreetMath.worldPixels(16),125,1e-6);
        near((StreetMath.y(pos[0])-StreetMath.y(22.3))*StreetMath.worldPixels(16),-60,1e-6);
        near(StreetMath.atPixel(0,179,1,256,0)[1],-1,1e-10);
        near(StreetMath.atPixel(0,0,1,0,-4096)[0],StreetMath.LIMIT,1e-10);
        double[] line={-2,-2,802,402};
        check(StreetMath.clip(line,800,400));
        for(int i=0;i<4;i++) check(line[i]>=0 && line[i]<=(i%2==0?800:400));
        double[] h={-2,8,900,8};
        check(StreetMath.clip(h,800,400)); near(h[0],0,1e-14);near(h[2],800,1e-14);
        check(!StreetMath.clip(new double[]{-2,12,-1,11},800,400));
        check(!StreetMath.clip(new double[]{-10,1,1,-10},800,400));
        check(StreetMath.clip(new double[]{20,20,20,20},800,400));
        System.out.println("PASS Web Mercator, TMS, antimeridian, tap projection, clipped route geometry");
    }
}
