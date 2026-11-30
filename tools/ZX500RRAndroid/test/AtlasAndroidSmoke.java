package dev.zx500rr.test;

import android.database.sqlite.SQLiteDatabase;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;

/** Run with Android SQLite + graphics, either on a device or Robolectric native graphics. */
public final class AtlasAndroidSmoke {
    private static final int Z=2;
    private static void check(boolean truth,String name) {
        if(!truth) throw new AssertionError(name);
    }
    private static int color(int column,int row) {
        return 0xff000000 | ((45+column*42)<<16) | ((30+row*68)<<8) | 45;
    }
    private static byte[] tile(int color) {
        Bitmap b=Bitmap.createBitmap(64,64,Bitmap.Config.ARGB_8888);
        b.eraseColor(color);
        ByteArrayOutputStream png=new ByteArrayOutputStream();
        check(b.compress(Bitmap.CompressFormat.PNG,100,png),"PNG encoding");
        b.recycle();
        return png.toByteArray();
    }
    public static void run(File scratch) throws Exception {
        File f=File.createTempFile("zx-map-fixture-", ".mbtiles", scratch);
        try {
            try(SQLiteDatabase db=SQLiteDatabase.openOrCreateDatabase(f,null)) {
                db.execSQL("CREATE TABLE metadata(name TEXT, value TEXT)");
                db.execSQL("CREATE TABLE tiles(zoom_level INTEGER,tile_column INTEGER,tile_row INTEGER,tile_data BLOB, "+
                        "PRIMARY KEY(zoom_level,tile_column,tile_row))");
                db.execSQL("INSERT INTO metadata VALUES('format','png'), ('attribution','<b>Fixture Credit</b>')");
                for(int row=1;row<=2;row++) for(int col=0;col<4;col++) {
                    db.execSQL("INSERT INTO tiles VALUES(2,?,?,?)",new Object[]{col,3-row,tile(color(col,row))});
                }
            }
            MapAtlas atlas=MapAtlas.open(f);
            try {
                check(atlas.zoomFor(16)==Z && atlas.minZoom()==2 && atlas.maxZoom()==2,"single level archive");
                check(atlas.attribution().equals("Fixture Credit"),"tile attribution");
                check(atlas.tile(2,1,1).getPixel(30,30)==color(1,1),"north XYZ from opposite TMS row");
                check(atlas.tile(2,1,2).getPixel(30,30)==color(1,2),"south XYZ from opposite TMS row");
                check(atlas.tile(2,1,0)==null && atlas.tile(2,1,0)==null,"missing tile negative cache");
                Bitmap output=Bitmap.createBitmap(800,400,Bitmap.Config.ARGB_8888);
                Canvas canvas=new Canvas(output);
                StreetMapRenderer renderer=new StreetMapRenderer();
                double[] a=StreetMapRenderer.atPixel(0,0,Z,-200,-50);
                double[] b=StreetMapRenderer.atPixel(0,0,Z,0,-50);
                double[] gps=StreetMapRenderer.atPixel(0,0,Z,100,-50);
                double[] route={a[0],a[1],b[0],b[1]};
                int count=renderer.drawViewed(canvas,atlas,0,0,gps[0],gps[1],Float.NaN,0,route,Z,"");
                check(count==8,"full map coverage");
                check(output.getPixel(250,100)==color(1,1) && output.getPixel(250,260)==color(1,2),"tile placement on Canvas");
                check(output.getPixel(300,150)==0xff0069af && output.getPixel(400,150)==0xff9c2d36,"GPX line and finish over geographical points");
                check(output.getPixel(500,150)==0xff0074b5 && output.getPixel(400,200)!=0xff0074b5,"GPS independent from preview center");
                int before=output.getPixel(405,255);
                double[] next=StreetMapRenderer.atPixel(0,0,Z,105,0);
                renderer.draw(canvas,atlas,next[0],next[1],Float.NaN,0,route,Z,"");
                check(output.getPixel(400,200)==0xff0074b5 && output.getPixel(295,150)==0xff9c2d36,"follow GPS and move same route landmark");
                check(output.getPixel(300,255)==before,"fixed tile content moves with map");
                output.recycle();
            } finally {atlas.close();}
            try(SQLiteDatabase db=SQLiteDatabase.openOrCreateDatabase(f,null)){
                db.execSQL("UPDATE metadata SET value='pbf' WHERE name='format'");
            }
            boolean rejected=false;
            try { MapAtlas unexpected=MapAtlas.open(f); unexpected.close(); }
            catch(IOException expected) {rejected=true;}
            check(rejected,"vector archive rejected");
        } finally {SQLiteDatabase.deleteDatabase(f);}
    }
}
