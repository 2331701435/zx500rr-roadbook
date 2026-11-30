package dev.zx500rr.test;

import android.app.AlertDialog;
import android.content.*;
import android.graphics.*;
import android.location.Location;
import android.net.Network;
import android.net.Uri;
import android.os.StatFs;
import android.text.InputType;
import android.view.*;
import android.widget.*;
import java.io.*;
import java.util.Locale;

/** Controls shared by parked planning, phone preview and sending the navigation map. */
final class MapControls {
    static final int PICK_ATLAS=26;
    private final MainActivity a;
    private final SharedPreferences prefs;
    private final TextView feedback;
    private final Button provider,preview,send,dest,clear;
    private final MapView view;
    private final LinearLayout tools;
    private boolean busy;

    MapControls(MainActivity activity,LinearLayout panel) {
        a=activity;
        prefs=a.getSharedPreferences("street-map",Context.MODE_PRIVATE);
        view=new MapView();
        panel.addView(view,new LinearLayout.LayoutParams(-1,-2));
        tools=new LinearLayout(a);tools.setOrientation(LinearLayout.HORIZONTAL);panel.addView(tools);
        smallButton("−",()->zoom(-1));smallButton("＋",()->zoom(1));
        smallButton("回到定位",()->{view.center=null;view.invalidate();});
        feedback=a.text(panel,"在线底图向 OpenStreetMap 请求可见区域。预览时拖动地图，长按可选终点。",14,0xff445e57,false);
        preview=a.button(panel,"手机预览地图",false,()->a.startStreet(true));
        send=a.button(panel,"发送导航地图到仪表",true,()->a.startStreet(false));
        dest=a.button(panel,"设置目的地",false,()->destination(null));
        clear=a.button(panel,"清除当前路线",false,()->{
            try {
                if(MainActivity.saveRoute(a,null,MainActivity.beginRouteEdit())){
                    a.routeImported(null);feedback.setText("已清除路线，可继续查看定位地图");
                }
            }catch(Exception e){feedback.setText(e.getMessage());}
        });
        provider=a.button(panel,"底图",false,this::chooseSource);
        TextView links=a.text(panel,"地图版权与数据纠错",13,0xff006b59,false);
        links.setOnClickListener(v->new AlertDialog.Builder(a).setItems(new String[]{"OpenStreetMap 贡献者与版权","修正地图数据"},
                (dialog,i)->{try{a.startActivity(new Intent(Intent.ACTION_VIEW,Uri.parse(i==0?
                        "https://www.openstreetmap.org/copyright":"https://www.openstreetmap.org/fixthemap")));}
                        catch(ActivityNotFoundException e){feedback.setText("未找到浏览器");}}).show());
    }
    private void smallButton(String label,Runnable task){
        Button b=new Button(a);b.setText(label);b.setAllCaps(false);b.setOnClickListener(v->task.run());
        tools.addView(b,new LinearLayout.LayoutParams(0,-2,1));
    }
    boolean offline(){return prefs.getBoolean("offline",false) && RideMap.atlasFile(a).isFile();}
    int zoom(){return prefs.getInt("zoom",16);}
    boolean busy(){return busy;}
    void observe(boolean idle,boolean editable){
        RideMap map=RideMap.current;
        preview.setEnabled(idle);send.setEnabled(editable && (idle || (map!=null && RideService.phoneMapPreview)));
        provider.setEnabled(idle);
        dest.setEnabled(editable && map!=null);
        clear.setVisibility(RideService.routeFile(a).isFile()?View.VISIBLE:View.GONE);
        clear.setEnabled(editable && (idle || map!=null));
        tools.setVisibility(map==null?View.GONE:View.VISIBLE);
        provider.setText(offline()?"底图 · 本地 MBTiles":"底图 · 在线 OpenStreetMap");
        if(view.isShown())view.invalidate();
    }
    private void zoom(int delta) {
        RideMap map=RideMap.current;if(map==null)return;
        int old=map.zoom(),level=old;
        for(int i=old+delta;i>=0 && i<=24 && level==old;i+=delta)level=map.setZoom(i);
        prefs.edit().putInt("zoom",level).apply();view.invalidate();
    }
    private void chooseSource() {
        boolean have=RideMap.atlasFile(a).isFile();
        String[] options=have?new String[]{"使用在线 OpenStreetMap","导入离线 MBTiles","使用已导入离线地图"}:
                new String[]{"使用在线 OpenStreetMap","导入离线 MBTiles"};
        new AlertDialog.Builder(a).setTitle("道路底图").setItems(options,(dialog,i)->{
            if(i==1){
                Intent pick=new Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*");
                try{a.startActivityForResult(pick,PICK_ATLAS);}catch(ActivityNotFoundException e){feedback.setText("没有文件选择器");}
            } else {
                prefs.edit().putBoolean("offline",i==2).apply();
                feedback.setText(i==2?"已选本地地图，位置须在图包覆盖范围内":"在线地图只向图源请求当前显示区域");
            }
        }).show();
    }
    void importAtlas(Uri uri){
        if(busy || RideService.active)return;
        busy=true;feedback.setText("正在校验并导入栅格地图…");
        new Thread(()->{
            File tmp=null;
            try{
                tmp=File.createTempFile("atlas-",".mbtiles",a.getFilesDir());
                try(InputStream in=a.getContentResolver().openInputStream(uri);OutputStream out=new BufferedOutputStream(new FileOutputStream(tmp))){
                    if(in==null)throw new IOException("地图无法读取");
                    byte[] b=new byte[65536];int n;long nextCheck=0;
                    while((n=in.read(b))!=-1){
                        if(nextCheck<=0){
                            if(new StatFs(a.getFilesDir().getPath()).getAvailableBytes()<32L*1024*1024)
                                throw new IOException("手机存储空间不足");
                            nextCheck=4L*1024*1024;
                        }
                        out.write(b,0,n);nextCheck-=n;
                    }
                }
                MapAtlas check=MapAtlas.open(tmp);
                String summary;
                try{summary="已导入离线底图 · 缩放 "+check.minZoom()+"–"+check.maxZoom();}finally{check.close();}
                android.system.Os.rename(tmp.getPath(),RideMap.atlasFile(a).getPath());
                prefs.edit().putBoolean("offline",true).apply();
                result(summary);
            }catch(Exception e){result("导入失败 · "+e.getMessage());}
            finally {if(tmp!=null && tmp.exists())tmp.delete();}
        },"500RR-map-import").start();
    }
    private void result(String message){a.runOnUiThread(()->{busy=false;feedback.setText(message);});}
    private void destination(double[] suggested){
        RideMap map=RideMap.current;
        if(busy || map==null)return;
        Location fix=map.freshFix();
        if(fix==null){feedback.setText("请先在开阔处取得新的 GPS 定位，再设置终点");return;}
        LinearLayout box=new LinearLayout(a);box.setOrientation(LinearLayout.VERTICAL);box.setPadding(a.dp(22),0,a.dp(22),0);
        EditText input=new EditText(a);input.setSingleLine(true);input.setTextSize(17);
        input.setInputType(InputType.TYPE_CLASS_TEXT|InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        input.setHint("终点纬度, 经度（WGS84）");
        if(suggested!=null) input.setText(String.format(Locale.ROOT,"%.6f, %.6f",suggested[0],suggested[1]));
        box.addView(input);
        a.text(box,"将起终点发送给 FOSSGIS，用 OSRM 和 © OpenStreetMap 贡献者的数据规划普通汽车路线。摩托车禁限行需自行核对。",14,0xff445e57,false);
        AlertDialog dlg=new AlertDialog.Builder(a).setTitle("规划到目的地").setView(box).setPositiveButton("计算路线",null)
                .setNegativeButton("取消",null).create();
        dlg.setOnShowListener(d->dlg.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v->{
            String[] p=input.getText().toString().trim().split("[\\s,，]+");
            try{
                if(p.length!=2)throw new NumberFormatException();
                double lat=Double.parseDouble(p[0]),lon=Double.parseDouble(p[1]);
                if(!Double.isFinite(lat)||Math.abs(lat)>85.05||!Double.isFinite(lon)||Math.abs(lon)>180)throw new NumberFormatException();
                Location from=map.freshFix();
                if(from==null){input.setError("等待当前 GPS 定位");return;}
                dlg.dismiss();plan(from,lat,lon);
            }catch(NumberFormatException e){input.setError("例如 22.2850, 114.1510");}
        }));
        dlg.show();
    }
    private void plan(Location start,double lat,double lon){
        long token=MainActivity.beginRouteEdit();
        busy=true;feedback.setText("正在规划道路路线…");
        new Thread(()->{
            File tmp=null;
            try{
                Network internet=OnlineTiles.internet(a);
                if(internet==null)throw new IOException("没有可用的互联网，GPX 可以离线导入");
                byte[] data=RoutePlanner.plan(start.getLatitude(),start.getLongitude(),lat,lon,internet::openConnection);
                Route next=Route.read(new ByteArrayInputStream(data));
                tmp=File.createTempFile("plan-",".tmp",a.getFilesDir());
                try(FileOutputStream out=new FileOutputStream(tmp)){out.write(data);}
                if(MainActivity.saveRoute(a,tmp,token)){
                    a.runOnUiThread(()->{
                        busy=false;
                        if(MainActivity.currentRouteEdit(token)){
                            a.routeImported(next);view.center=null;feedback.setText("路线已加载 · "+next.description());
                        }
                    });
                }else result("已采用更新的路线选择");
            }catch(Exception e){result("规划失败，已有路线保留 · "+e.getMessage());}
            finally{if(tmp!=null && tmp.exists())tmp.delete();}
        },"500RR-road-route").start();
    }

    private final class MapView extends View {
        private final Paint paint=new Paint(Paint.ANTI_ALIAS_FLAG);
        private final StreetMapRenderer renderer=new StreetMapRenderer();
        private final GestureDetector gestures;
        private double[] center;
        private RideMap previous;
        MapView(){
            super(a);setContentDescription("导航地图预览，拖动地图或长按选终点");
            gestures=new GestureDetector(a,new GestureDetector.SimpleOnGestureListener(){
                @Override public boolean onDown(MotionEvent e){return true;}
                @Override public boolean onScroll(MotionEvent first,MotionEvent now,float dx,float dy){
                    RideMap m=RideMap.current;
                    if(m==null||!RideService.phoneMapPreview)return false;
                    double[] c=center!=null?center:m.center();if(c==null)return false;
                    center=StreetMapRenderer.atPixel(c[0],c[1],m.zoom(),dx*800/getWidth(),dy*400/getHeight());
                    invalidate();return true;
                }
                @Override public void onLongPress(MotionEvent e){
                    RideMap m=RideMap.current;if(m==null)return;
                    double[] c=center!=null?center:m.center();if(c==null)return;
                    destination(StreetMapRenderer.atPixel(c[0],c[1],m.zoom(),e.getX()*800/getWidth()-400,e.getY()*400/getHeight()-200));
                }
            });
        }
        @Override protected void onMeasure(int w,int h){int width=MeasureSpec.getSize(w);setMeasuredDimension(width,width/2);}
        @Override public boolean onTouchEvent(MotionEvent e){
            if(RideMap.current==null)return false;
            if(e.getActionMasked()==MotionEvent.ACTION_DOWN)getParent().requestDisallowInterceptTouchEvent(true);
            boolean used=gestures.onTouchEvent(e);
            if(e.getActionMasked()==MotionEvent.ACTION_UP||e.getActionMasked()==MotionEvent.ACTION_CANCEL)
                getParent().requestDisallowInterceptTouchEvent(false);
            return used||e.getActionMasked()==MotionEvent.ACTION_MOVE;
        }
        @Override protected void onDraw(Canvas c){
            super.onDraw(c);
            RideMap m=RideMap.current;
            if(previous!=m||!RideService.phoneMapPreview){center=null;previous=m;}
            c.save();c.scale(getWidth()/800f,getHeight()/400f);
            if(m==null || !m.draw(renderer,c,center,false)){
                c.drawColor(0xff153b34);paint.setColor(0xffeffaf5);paint.setTextSize(35);paint.setTypeface(Typeface.DEFAULT_BOLD);
                c.drawText(m==null?"地图预览":"正在等待卫星定位",30,184,paint);
                paint.setTextSize(23);paint.setTypeface(Typeface.DEFAULT);
                c.drawText(m==null?"点「手机预览地图」可先在车外检查":"请在开阔处开启精确定位",30,235,paint);
            }
            c.restore();
        }
    }
}
