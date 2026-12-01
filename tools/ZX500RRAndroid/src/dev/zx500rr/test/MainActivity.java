package dev.zx500rr.test;

import android.Manifest;
import android.app.Activity;
import android.app.NotificationManager;
import android.app.StatusBarManager;
import android.content.*;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.graphics.*;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.Icon;
import android.media.projection.MediaProjectionManager;
import android.net.Uri;
import android.os.*;
import android.provider.Settings;
import android.util.DisplayMetrics;
import android.view.*;
import android.widget.*;
import java.io.*;
import java.util.ArrayList;
import java.util.function.Supplier;

public final class MainActivity extends Activity {
    private static final int PAPER=0xffeef3f0, INK=0xff122a26, MUTED=0xff445e57, TEAL=0xff006b59;
    private static final int PICK=20, PERMS=21, SHARE=24, OVERLAY=25, LANDSCAPE_OVERLAY=27;
    private final Handler main=new Handler(Looper.getMainLooper());
    private LinearLayout page, runCard, extraTools;
    private TextView routeInfo, linkInfo, activityInfo, totals;
    private Button pick, scan, useJoined, navigate, pattern, rehearsal, hints, peek, stop;
    private TextView hintResult;
    private Button mirrorStart, mirrorTrial, mirrorPanel, mirrorResume, addTile, corner, autoPanel, expandTools;
    private TextView mirrorInfo, shareHelp, tripInfo;
    private Switch rootSharing, floatingStop, shareLandscape;
    private Button speedSend, speedPreview;
    private View speedDisplay;
    private Intent pendingMirror;
    private PeerPicker peers;
    private MapControls street;
    private Runnable afterPermissions, whenVisible;
    private Runnable refreshRecordDialog;
    private boolean visible, importing, starting;
    private String routeDescription="";
    private enum Output {
        SPEED, GPX, STREET, HINTS, TEST;
        boolean usesGps() { return this==SPEED || this==GPX || this==STREET; }
    }
    private static long routeEdit;
    static synchronized long beginRouteEdit(){return ++routeEdit;}
    static synchronized boolean currentRouteEdit(long token){return token==routeEdit;}
    static synchronized boolean saveRoute(Context context,File tmp,long token) throws Exception {
        if(token!=routeEdit)return false;
        File target=RideService.routeFile(context);
        if(tmp!=null)android.system.Os.rename(tmp.getAbsolutePath(),target.getAbsolutePath());
        else if(target.exists() && !target.delete())throw new IOException("清除路线失败");
        return true;
    }
    private final Runnable refresh=new Runnable() {
        @Override public void run() {
            updateState();
            if (refreshRecordDialog!=null) refreshRecordDialog.run();
            if (visible) main.postDelayed(this, 650);
        }
    };

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        if (state != null) pendingMirror = state.getParcelable("pendingMirror");
        getWindow().setStatusBarColor(PAPER);
        getWindow().setNavigationBarColor(PAPER);
        getWindow().getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR|View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR);
        ScrollView scroll=new ScrollView(this);
        scroll.setBackgroundColor(PAPER);
        page=new LinearLayout(this);
        page.setOrientation(LinearLayout.VERTICAL);
        page.setPadding(dp(18),dp(16),dp(18),dp(24));
        scroll.addView(page);
        scroll.setOnApplyWindowInsetsListener((v,insets)->{
            if (Build.VERSION.SDK_INT>=35) {
                android.graphics.Insets b=insets.getInsets(WindowInsets.Type.systemBars()|WindowInsets.Type.displayCutout());
                v.setPadding(b.left,b.top,b.right,b.bottom);
            }
            return insets;
        });
        setContentView(scroll);
        text(page,"500RR 路书",30,INK,true);
        text(page,"2025 款 ZX500RR 原车仪表",15,MUTED,false);

        LinearLayout trip=card(page,"高德摩托导航");
        tripInfo=text(trip,"",15,MUTED,false);
        button(trip,"打开高德地图",true,this::openAmap);
        LinearLayout shortcuts=new LinearLayout(this);
        trip.addView(shortcuts);
        Button check=button(shortcuts,"出发检查",false,this::checkDeparture);
        Button report=button(shortcuts,"上次投屏",false,this::showLastShare);
        check.setLayoutParams(new LinearLayout.LayoutParams(0,-2,1));
        report.setLayoutParams(new LinearLayout.LayoutParams(0,-2,1));

        LinearLayout speedBox=card(page,"GPS 测速仪");
        speedDisplay=new View(this) {
            @Override protected void onMeasure(int widthSpec,int heightSpec) {
                int w=MeasureSpec.getSize(widthSpec);
                setMeasuredDimension(w,w/2);
            }
            @Override protected void onDraw(Canvas canvas) {
                Speedometer model=RideService.speedometer;
                if (model!=null) model.draw(canvas,getWidth(),getHeight());
            }
        };
        speedBox.addView(speedDisplay,new LinearLayout.LayoutParams(-1,-2));
        text(speedBox,"用手机 GPS 测速，车速直接显示在仪表上。",15,MUTED,false);
        speedSend=button(speedBox,"发送车速到仪表",true,()->requestStart(Output.SPEED,false));
        speedPreview=button(speedBox,"仅在手机预览",false,()->{
            if (RideService.speedometer!=null)
                startService(new Intent(this,RideService.class).setAction(RideService.STOP));
            else requestStart(Output.SPEED,true);
        });

        runCard=card(page,"运行状态");
        activityInfo=text(runCard,"",17,INK,true);
        totals=text(runCard,"",15,MUTED,false);
        stop=button(runCard,"停止本次运行",false,()->startService(new Intent(this,RideService.class).setAction(RideService.STOP)));

        LinearLayout group=card(page,"仪表连接");
        linkInfo=text(group,"已在系统设置连上仪表 Wi-Fi 时，可直接选择当前网络。",15,MUTED,false);
        peers=new PeerPicker(this, s->{
            ConnectionRecord.noteStatus(this,s);
            message(s);
            starting=false;
            refreshDeparture();
        });
        useJoined=button(group,"使用已连的仪表 Wi-Fi",false,this::chooseJoinedWifi);
        scan=button(group,"查找并连接仪表",false,()->{
            peers.invalidate();
            ConnectionRecord.begin(this,ConnectionRecord.P2P);
            withPermissions(true,false,peers::scan);
        });
        button(group,"查看连接记录",false,this::showConnectionRecord);
        LinearLayout mirrorBox=card(page,"投屏与关面板");
        rootSharing=new Switch(this);
        rootSharing.setText("使用 root 一键共享整屏");
        rootSharing.setChecked(directShareEnabled(this));
        mirrorBox.addView(rootSharing,new LinearLayout.LayoutParams(-1,-2));
        shareHelp=text(mirrorBox,"",15,MUTED,false);
        shareLandscape=new Switch(this);
        shareLandscape.setText("从本页投屏时固定横屏");
        mirrorBox.addView(shareLandscape,new LinearLayout.LayoutParams(-1,-2));
        text(mirrorBox,"固定横屏需要悬浮窗权限。停止共享后恢复手机原方向。",15,MUTED,false);
        shareLandscape.setOnClickListener(v->chooseOverlayOption(shareLandscape,ShareStopControl.LANDSCAPE_PREFERENCE,LANDSCAPE_OVERLAY));
        mirrorStart=button(mirrorBox,"发送高德原画面",true,()->requestMirror(false));
        mirrorTrial=button(mirrorBox,"无车试关面板 · 15 秒自动恢复",false,()->requestMirror(true));
        addTile=button(mirrorBox,"添加「500RR 投屏」快捷开关",false,this::addQuickTile);
        autoPanel=button(mirrorBox,"",false,this::chooseAutoPanel);
        mirrorInfo=text(mirrorBox,"待首帧就绪，可在本页或通知里关面板。",15,MUTED,false);
        mirrorResume=button(mirrorBox,"继续共享",true,()->{
            MirrorRide current=RideService.mirror;
            if (current!=null) requestResume(RideService.resumeIntent(this,RideService.class,current));
        });
        mirrorPanel=button(mirrorBox,"8 秒后仅关面板",false,()->startService(new Intent(this,RideService.class).setAction(RideService.PANEL)));
        floatingStop=new Switch(this);
        floatingStop.setText("共享时显示悬浮「结束」按钮");
        mirrorBox.addView(floatingStop,new LinearLayout.LayoutParams(-1,-2));
        corner=button(mirrorBox,"",false,this::chooseCorner);
        text(mirrorBox,"停止键可能出现在仪表画面里，可以选一个避开转向提示的位置。",15,MUTED,false);
        floatingStop.setOnClickListener(v->chooseOverlayOption(floatingStop,ShareStopControl.PREFERENCE,OVERLAY));
        rootSharing.setOnCheckedChangeListener((button,checked)->{
            getPreferences(0).edit().putBoolean("directScreen",checked).apply();
            updateShareLabels();
        });
        updateShareLabels();
        expandTools=button(page,"",false,()->setToolsExpanded(extraTools.getVisibility()!=View.VISIBLE));
        extraTools=new LinearLayout(this);
        extraTools.setOrientation(LinearLayout.VERTICAL);
        page.addView(extraTools);
        setToolsExpanded(state!=null && state.getBoolean("expandedTools"));
        street=new MapControls(this,card(extraTools,"全屏导航地图"));
        LinearLayout maps=card(extraTools,"地图导航提示");
        hintResult=text(maps,"在高德、百度或 Google 地图中开始导航。本页可检查地图向仪表提供的文字提示。",15,MUTED,false);
        peek=button(maps,"检查地图当前提示",false,()->withMapAccess(()->{
            GuideFrame f=MapHints.preview(this);
            hintResult.setText(f.distance+"\n"+f.title+"\n"+f.detail);
        }));
        hints=button(maps,"发送地图提示到仪表",true,()->withMapAccess(()->requestStart(Output.HINTS,false)));

        LinearLayout gpx=card(extraTools,"离线 GPX 路书");
        routeInfo=text(gpx,"",15,MUTED,false);
        pick=button(gpx,"选择 GPX 路书",false,()->{
            Intent i=new Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*");
            try { startActivityForResult(i,PICK); } catch(ActivityNotFoundException e){message("系统没有可用的文件选择器");}
        });
        navigate=button(gpx,"开始仪表路书导航",true,()->requestStart(Output.GPX,false));
        rehearsal=button(gpx,"无车验证熄屏定位",false,()->requestStart(Output.GPX,true));
        pattern=button(card(extraTools,"仪表测试"),"发送动态测试图",false,()->requestStart(Output.TEST,false));
        routeDescription=getPreferences(0).getString("route","");
        updateState();
    }
    int dp(int n){return Math.round(getResources().getDisplayMetrics().density*n);}
    private LinearLayout card(LinearLayout parent,String title){
        LinearLayout box=new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams lp=new LinearLayout.LayoutParams(-1,-2);
        lp.topMargin=dp(12);
        parent.addView(box,lp);
        GradientDrawable bg=new GradientDrawable();
        bg.setColor(0xffffffff);bg.setCornerRadius(dp(15));
        box.setBackground(bg);box.setPadding(dp(16),dp(13),dp(16),dp(12));
        TextView heading=text(box,title,19,INK,true);
        if(Build.VERSION.SDK_INT>=28) heading.setAccessibilityHeading(true);
        return box;
    }
    TextView text(LinearLayout parent,String caption,int size,int color,boolean bold){
        TextView v=new TextView(this);v.setText(caption);v.setTextColor(color);v.setTextSize(size);
        v.setTypeface(Typeface.create("sans-serif",bold?Typeface.BOLD:Typeface.NORMAL));
        v.setPadding(0,dp(2),0,dp(4));parent.addView(v);return v;
    }
    Button button(LinearLayout parent,String label,boolean primary,Runnable action){
        Button b=new Button(this);b.setAllCaps(false);b.setText(label);b.setTextSize(16);
        int[][] states=new int[][]{new int[]{-android.R.attr.state_enabled},new int[]{}};
        b.setTextColor(new ColorStateList(states,new int[]{0xff81928c,primary?0xffffffff:TEAL}));
        b.setBackgroundTintList(new ColorStateList(states,new int[]{0xffe7edea,primary?TEAL:0xffe1f1e9}));
        b.setOnClickListener(v->action.run());parent.addView(b,new LinearLayout.LayoutParams(-1,-2));return b;
    }
    private void message(String s){linkInfo.setText(s);}
    private void setToolsExpanded(boolean expanded) {
        extraTools.setVisibility(expanded ? View.VISIBLE : View.GONE);
        expandTools.setText(expanded ? "收起地图、GPX 与测试工具" : "展开地图、GPX 与测试工具");
    }
    private void refreshDeparture() {
        tripInfo.setText(DepartureCheck.summary(this));
    }
    private void chooseJoinedWifi() {
        peers.invalidate();
        ConnectionRecord.begin(this,ConnectionRecord.WIFI);
        JoinedWifi.choose(this,s->{
            ConnectionRecord.noteStatus(this,s);
            message(s);
        },this::refreshDeparture);
    }
    private void currentRoute(PeerPicker.Ready ready) {
        if (!JoinedWifi.selected(this)) {
            peers.current(ready);
            return;
        }
        try {
            ready.run(JoinedWifi.resolve(this));
        } catch (IOException e) {
            starting=false;
            message(e.getMessage());
            refreshDeparture();
            updateState();
        }
    }
    private void openAmap() {
        Intent launch=getPackageManager().getLaunchIntentForPackage("com.autonavi.minimap");
        if (launch!=null) {
            try { startActivity(launch); return; }
            catch (ActivityNotFoundException | SecurityException ignored) { }
        }
        new android.app.AlertDialog.Builder(this).setTitle("无法打开高德地图")
                .setMessage("请确认这台手机已安装并启用高德地图。")
                .setPositiveButton("知道了",null).show();
    }
    private void checkDeparture() {
        DepartureCheck.show(this,()->{
            if (scan.isEnabled()) scan.performClick();
            else Toast.makeText(this,"当前操作结束后可重新选择仪表",Toast.LENGTH_SHORT).show();
        },this::chooseJoinedWifi,()->{
            reveal(floatingStop);
            if (floatingStop.isEnabled() && !floatingStop.isChecked()) floatingStop.performClick();
        },this::shareNotificationSettings,()->reveal(rootSharing),this::addQuickTile);
    }
    private void reveal(View target) {
        target.requestRectangleOnScreen(new Rect(0,0,target.getWidth(),target.getHeight()),false);
        target.requestFocusFromTouch();
    }
    private void chooseCorner() {
        String[] labels=ShareStopControl.cornerLabels();
        new android.app.AlertDialog.Builder(this).setTitle("悬浮停止键的位置")
                .setSingleChoiceItems(labels,ShareStopControl.selectedCorner(this),(dialog,index)->{
                    ShareStopControl.selectCorner(this,index);
                    refreshCorner();
                    dialog.dismiss();
                }).setNegativeButton("取消",null).show();
    }
    private void refreshCorner() {
        corner.setText("停止键位置 · "+ShareStopControl.cornerLabels()[ShareStopControl.selectedCorner(this)]);
    }
    private void chooseAutoPanel() {
        MirrorRide.AutoPanel[] choices=MirrorRide.AutoPanel.values();
        String[] labels=new String[choices.length];
        for (int i=0;i<choices.length;i++) labels[i]=choices[i].label;
        new android.app.AlertDialog.Builder(this).setTitle("整屏投到仪表、发出首帧后")
                .setSingleChoiceItems(labels,MirrorRide.AutoPanel.selected(this).ordinal(),(dialog,index)->{
                    choices[index].save(this);
                    updateShareLabels();
                    InstrumentTileService.refresh(this);
                    dialog.dismiss();
                }).setNegativeButton("取消",null).show();
    }
    private void showLastShare() {
        showRecord("上次投屏",()->LastShare.summary(this),"完成一次高德投屏或无车试关后，这里会显示帧数、时长和结束原因。");
    }
    private void showConnectionRecord() {
        showRecord("连接记录",()->ConnectionRecord.summary(this),"在车旁选择仪表 Wi-Fi 或查找仪表后，这里会保留最近一次连接步骤。");
    }
    private void showRecord(String title,Supplier<String> readRecord,String empty) {
        android.app.AlertDialog dialog=new android.app.AlertDialog.Builder(this).setTitle(title)
                .setMessage(empty).setPositiveButton("关闭",null)
                .setNeutralButton("复制摘要",(d,w)->{
                    String latest=readRecord.get();
                    if(latest==null) return;
                    getSystemService(ClipboardManager.class).setPrimaryClip(ClipData.newPlainText("500RR "+title,latest));
                    if(Build.VERSION.SDK_INT<33) Toast.makeText(this,"已复制摘要",Toast.LENGTH_SHORT).show();
                }).show();
        TextView body=dialog.findViewById(android.R.id.message);
        Runnable refreshText=()->{
            String latest=readRecord.get();
            String display=latest==null ? empty : latest;
            if(!android.text.TextUtils.equals(body.getText(),display)) dialog.setMessage(display);
            dialog.getButton(DialogInterface.BUTTON_NEUTRAL).setEnabled(latest!=null);
        };
        refreshRecordDialog=refreshText;
        dialog.setOnDismissListener(d->{if(refreshRecordDialog==refreshText) refreshRecordDialog=null;});
        refreshText.run();
    }
    private void chooseOverlayOption(Switch option,String preference,int request) {
        if (!option.isChecked() || Settings.canDrawOverlays(this)) {
            getPreferences(0).edit().putBoolean(preference,option.isChecked()).apply();
            return;
        }
        if (request==LANDSCAPE_OVERLAY) getPreferences(0).edit().putBoolean(preference,true).apply();
        else option.setChecked(false);
        try {
            startActivityForResult(new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:"+getPackageName())),request);
        } catch (ActivityNotFoundException e) {
            message("请在系统设置允许「500RR 路书」显示悬浮窗，再打开此选项");
        }
    }
    static boolean directShareEnabled(Context context) {
        // Same preferences as MainActivity.getPreferences(), including existing 0.4.0 installs.
        return context.getSharedPreferences(MainActivity.class.getSimpleName(),MODE_PRIVATE)
                .getBoolean("directScreen",true);
    }
    private void addQuickTile() {
        if (Build.VERSION.SDK_INT < 33) {
            new android.app.AlertDialog.Builder(this).setTitle("添加快捷开关")
                    .setMessage("展开下拉快捷设置，点「编辑」，将「500RR 投屏」拖到常用区域。")
                    .setPositiveButton("知道了",null).show();
            return;
        }
        try {
            getSystemService(StatusBarManager.class).requestAddTileService(
                    new ComponentName(this,InstrumentTileService.class),"500RR 投屏",
                    Icon.createWithResource(this,R.drawable.ic_tile_500rr),getMainExecutor(),result->{
                        String text;
                        if (result==StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ADDED) text="已添加「500RR 投屏」";
                        else if (result==StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ALREADY_ADDED) text="快捷设置中已有「500RR 投屏」";
                        else text="也可以展开快捷设置，点「编辑」添加「500RR 投屏」";
                        Toast.makeText(this,text,Toast.LENGTH_LONG).show();
                    });
        } catch (RuntimeException e) {
            Toast.makeText(this,"请展开快捷设置，点「编辑」添加「500RR 投屏」",Toast.LENGTH_LONG).show();
        }
    }
    private void updateShareLabels() {
        boolean root=rootSharing.isChecked();
        mirrorStart.setText(root ? "一键共享到仪表" : "发送高德原画面");
        autoPanel.setText("从本页整屏投屏 · "+MirrorRide.AutoPanel.selected(this).label);
        shareHelp.setText(root
                ? "共享整个手机画面，包括通知。在高德开始导航后，下拉点「500RR 投屏」。"
                : "用系统选择器共享画面。可选单应用时，选择最近任务中正在导航的那张高德地图。");
    }
    private void updateState(){
        boolean working=RideService.active;
        boolean editable=!importing && !starting && !street.busy();
        boolean idle=!working && editable;
        Speedometer speed=RideService.speedometer;
        boolean measuring=working && speed!=null;
        speedSend.setEnabled(idle || (editable && RideService.phoneSpeedPreview));
        speedPreview.setEnabled(idle || measuring);
        speedPreview.setText(measuring ? "结束测速" : "仅在手机预览");
        speedDisplay.setVisibility(measuring ? View.VISIBLE : View.GONE);
        if (measuring) {
            speedDisplay.setContentDescription(speed.readableStatus());
            speedDisplay.invalidate();
        }
        mirrorStart.setEnabled(idle); mirrorTrial.setEnabled(idle);
        rootSharing.setEnabled(idle);
        shareLandscape.setEnabled(idle);
        floatingStop.setEnabled(idle && rootSharing.isChecked());
        corner.setEnabled(idle && rootSharing.isChecked());
        autoPanel.setEnabled(idle && rootSharing.isChecked());
        addTile.setEnabled(idle && rootSharing.isChecked());
        MirrorRide mirror=RideService.mirror;
        mirrorResume.setVisibility(mirror!=null && mirror.pausedForLock() ? View.VISIBLE : View.GONE);
        mirrorPanel.setEnabled(mirror != null && mirror.mayToggle());
        mirrorPanel.setText(mirror == null || mirror.phase() == MirrorRide.Panel.LIT ? "8 秒后仅关面板" : "取消关屏 / 恢复面板");
        mirrorInfo.setText(mirror != null ? mirror.panelStatus() : RideService.lastMirror ? RideService.status :
                "仅关面板可持续显示高德。按电源键锁屏会暂停地图，解锁后可继续共享。");
        boolean hasRoute=RideService.routeFile(this).isFile();
        routeInfo.setText(importing?"正在读取路线…":hasRoute?(routeDescription.isEmpty()?"路书已导入":routeDescription):"选择一条 GPX 轨迹或路线，沿线显示位置、方向和剩余距离。");
        scan.setEnabled(idle || (editable && (RideService.phoneMapPreview || RideService.phoneSpeedPreview)));
        useJoined.setEnabled(scan.isEnabled());
        pick.setEnabled(idle || (editable && RideService.phoneMapPreview));
        street.observe(idle,editable);
        navigate.setEnabled(idle&&hasRoute);rehearsal.setEnabled(idle);pattern.setEnabled(idle);
        runCard.setVisibility(working || !"尚未开始".equals(RideService.status) ? View.VISIBLE : View.GONE);
        stop.setVisibility(working ? View.VISIBLE : View.GONE);
        hints.setEnabled(idle);peek.setEnabled(idle);
        String line=RideService.status;
        GuideFrame g=GuideFrame.current();
        if(working && !measuring && !RideService.lastMirror && g.navigation) line+="\n"+g.title+"  "+g.distance+"\n"+g.detail;
        activityInfo.setText(line);
        if (RideService.lastMirror) {
            String verb=RideService.lastTrial ? "已编码" : "已发送";
            totals.setText("原画面"+verb+" "+RideService.frames+" 帧\n关面板后"+verb+" "+RideService.darkFrames+" 帧");
        } else totals.setText("定位 "+RideService.fixes+" 次　已发送 "+RideService.frames+" 帧\n熄屏期间　定位 "+RideService.darkFixes+" 次 · 已发送 "+RideService.darkFrames+" 帧"
                + (mapsLastRun()?"\n地图提示更新 "+MapHints.changes+" 次 · 熄屏时更新 "+MapHints.darkChanges+" 次":"")
                + (getPreferences(0).getBoolean("wasStreet",false)?"\n熄屏地图绘制位移 "+RideMap.darkMoves+" 次":""));
    }
    private boolean mapsLastRun(){ return getPreferences(0).getBoolean("mapSession",false); }
    private void addPerm(ArrayList<String> list,String p){
        if(checkSelfPermission(p)!=PackageManager.PERMISSION_GRANTED && !list.contains(p)) list.add(p);
    }
    private void withPermissions(boolean p2p,boolean nav,Runnable ok){
        ArrayList<String> needed=new ArrayList<>();
        if(p2p && Build.VERSION.SDK_INT>=33) addPerm(needed,Manifest.permission.NEARBY_WIFI_DEVICES);
        if((p2p && Build.VERSION.SDK_INT<33)||nav){
            addPerm(needed,Manifest.permission.ACCESS_COARSE_LOCATION);
            addPerm(needed,Manifest.permission.ACCESS_FINE_LOCATION);
        }
        if(Build.VERSION.SDK_INT>=33 && !getPreferences(0).getBoolean("askedNotify",false)){
            addPerm(needed,Manifest.permission.POST_NOTIFICATIONS);
            getPreferences(0).edit().putBoolean("askedNotify",true).apply();
        }
        if(needed.isEmpty()) {ok.run();return;}
        afterPermissions=ok;
        requestPermissions(needed.toArray(new String[0]),PERMS);
    }
    @Override public void onRequestPermissionsResult(int code,String[] perms,int[] results){
        super.onRequestPermissionsResult(code,perms,results);
        if(code!=PERMS) return;
        Runnable pending=afterPermissions;afterPermissions=null;
        if(pending==null) return;
        if(perms.length==0 || perms.length!=results.length){
            ConnectionRecord.noteStatus(this,ConnectionRecord.CANCELLED);
            return;
        }
        for(int i=0;i<perms.length;i++){
            if(!perms[i].equals(Manifest.permission.POST_NOTIFICATIONS) && results[i]!=PackageManager.PERMISSION_GRANTED){
                ConnectionRecord.noteStatus(this,ConnectionRecord.PERMISSION);
                String permissionHint="请在系统设置允许所需权限。测速和导航需要精确位置，查找仪表需要附近设备权限。";
                message(permissionHint);
                Toast.makeText(this,permissionHint,Toast.LENGTH_LONG).show();
                return;
            }
        }
        if(visible) pending.run(); else whenVisible=pending;
    }
    private void withMapAccess(Runnable action) {
        if(MapHints.enabled(this)) {action.run();return;}
        new android.app.AlertDialog.Builder(this).setTitle("允许读取地图导航提示")
                .setMessage("这是可选的系统通知使用权。本应用只在你检查或投送时处理三款地图发布的导航提示，不保存通知。GPX 路书无需此权限。")
                .setPositiveButton("去设置",(d,w)->{
                    try {startActivity(new Intent(android.provider.Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS));}
                    catch(ActivityNotFoundException e){hintResult.setText("请在系统设置中查找「通知使用权」，允许 500RR 地图导航提示");}
                }).setNegativeButton("取消",null).show();
    }
    void startStreet(boolean phone){requestStart(Output.STREET,phone);}
    private void requestMirror(boolean trial) {
        boolean direct=rootSharing.isChecked();
        if (shareLandscape.isChecked() && !Settings.canDrawOverlays(this)) {
            chooseOverlayOption(shareLandscape,ShareStopControl.LANDSCAPE_PREFERENCE,LANDSCAPE_OVERLAY);
            return;
        }
        withPermissions(!trial && !JoinedWifi.selected(this),false,()->{
            if (direct && !RideService.shareNoticeVisible(this)) {
                openShareNotificationSettings();
                return;
            }
            if (trial) { askToShare(null,direct); return; }
            starting=true;
            message("正在核对 500RR 仪表连接…");
            updateState();
            currentRoute(route->askToShare(route,direct));
        });
    }
    private void openShareNotificationSettings() {
        new android.app.AlertDialog.Builder(this).setTitle("开启整屏共享通知")
                .setMessage("关面板后，可以从运行通知恢复面板或停止共享。请开启「仪表连接与熄屏导航」通知，再点一次开始。")
                .setPositiveButton("通知设置",(d,w)->shareNotificationSettings()).setNegativeButton("取消",null).show();
    }
    private void shareNotificationSettings() {
        NotificationManager mgr=getSystemService(NotificationManager.class);
        boolean channel=mgr.areNotificationsEnabled() && mgr.getNotificationChannel(RideService.CHANNEL)!=null;
        Intent settings=new Intent(channel ? Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS : Settings.ACTION_APP_NOTIFICATION_SETTINGS);
        settings.putExtra(Settings.EXTRA_APP_PACKAGE,getPackageName());
        if (channel) settings.putExtra(Settings.EXTRA_CHANNEL_ID,RideService.CHANNEL);
        try {startActivity(settings);} catch(ActivityNotFoundException | SecurityException e){message("请在系统设置中打开本应用的通知");}
    }
    private void requestResume(Intent request) {
        if (!RideService.matchesPause(request) || pendingMirror!=null) return;
        if (getSystemService(android.app.KeyguardManager.class).isKeyguardLocked()
                || !getSystemService(PowerManager.class).isInteractive()) {
            message("请先解锁手机，再点继续共享");
            return;
        }
        MirrorRide current=RideService.mirror;
        if (current==null) return;
        Intent command=RideService.resumeIntent(this,RideService.class,current);
        if (current.usesRootCapture()) { sendResume(command); return; }
        pendingMirror=command;
        try {
            startActivityForResult(getSystemService(MediaProjectionManager.class).createScreenCaptureIntent(),SHARE);
        } catch (RuntimeException e) {
            pendingMirror=null;
            message("无法打开系统共享选择器，仪表保持暂停");
        }
    }
    private void sendResume(Intent command) {
        try { startService(command); }
        catch (RuntimeException failure) { message("系统未能继续共享，请返回路书再点一次"); }
    }
    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        if (visible) main.post(this::handleLaunchAction);
    }
    @Override protected void onPostResume() {
        super.onPostResume();
        handleLaunchAction();
    }
    private void handleLaunchAction() {
        Intent launch=getIntent();
        if (launch==null || !visible) return;
        String action=launch.getAction();
        if (RideService.RESUME_MIRROR.equals(action)) {
            setIntent(new Intent(this,MainActivity.class));
            MirrorRide current=RideService.mirror;
            if (current!=null && !current.usesRootCapture()) requestResume(launch);
        } else if ("android.service.quicksettings.action.QS_TILE_PREFERENCES".equals(action)) {
            setIntent(new Intent(this,MainActivity.class));
            reveal(shareLandscape);
            if (RideService.active) return;
            String[] options={"固定横屏","跟随手机"};
            int selected=getPreferences(0).contains(ShareStopControl.LANDSCAPE_PREFERENCE)
                    ? (shareLandscape.isChecked()?0:1) : -1;
            new android.app.AlertDialog.Builder(this).setTitle("投屏方向")
                    .setSingleChoiceItems(options,selected,(dialog,index)->{
                        dialog.dismiss();
                        shareLandscape.setChecked(index==0);
                        chooseOverlayOption(shareLandscape,ShareStopControl.LANDSCAPE_PREFERENCE,LANDSCAPE_OVERLAY);
                    }).setNegativeButton("取消",null).show();
        }
    }
    private void askToShare(PeerPicker.RouteInfo route,boolean direct) {
        starting=false;
        if (!visible || RideService.active) return;
        Intent start=new Intent(this,RideService.class).putExtra("mirror",true).putExtra("phone",route == null);
        DisplayMetrics metrics=new DisplayMetrics();
        getWindowManager().getDefaultDisplay().getRealMetrics(metrics);
        start.putExtra("width", metrics.widthPixels).putExtra("height", metrics.heightPixels);
        if (route != null) {
            start.putExtra("peer",route.host.getAddress()).putExtra("local",route.local.getAddress());
            if(route.network!=null) start.putExtra("network",route.network);
        }
        if (direct) {
            start.putExtra("rootCapture",true);
            startSharedRide(start,false);
            return;
        }
        MediaProjectionManager manager=getSystemService(MediaProjectionManager.class);
        pendingMirror=start;
        try { startActivityForResult(manager.createScreenCaptureIntent(),SHARE); }
        catch (RuntimeException e) { pendingMirror=null; message("无法打开系统屏幕共享 · "+e.getMessage()); }
    }
    private void requestStart(Output mode,boolean phone){
        if(mode==Output.GPX && !phone && !RideService.routeFile(this).isFile()){message("请先选择 GPX 路书");return;}
        long previewId=!phone && ((mode==Output.SPEED && RideService.phoneSpeedPreview) ||
                (mode==Output.STREET && RideService.phoneMapPreview)) ? RideService.previewId : 0;
        withPermissions(!phone && !JoinedWifi.selected(this),mode.usesGps(),()->{
            if(phone){launch(mode,true,null,0);return;}
            message("正在核对所选仪表网络及本地接口…");
            starting=true;
            updateState();
            currentRoute(info->launch(mode,false,info,previewId));
        });
    }
    private void launch(Output mode,boolean phone,PeerPicker.RouteInfo route,long previewId) {
        starting=false;
        boolean streets=mode==Output.STREET;
        boolean map=mode==Output.HINTS;
        boolean attach=previewId!=0;
        if (attach && previewId!=RideService.previewId) return;
        if(!visible || (RideService.active && !attach)) return;
        DisplayMetrics m=new DisplayMetrics();
        getWindowManager().getDefaultDisplay().getRealMetrics(m);
        Intent start=new Intent(this,RideService.class)
                .putExtra("nav",mode.usesGps()).putExtra("phone",phone).putExtra("mapHints",map)
                .putExtra("width",m.widthPixels).putExtra("height",m.heightPixels)
                .putExtra("speedometer",mode==Output.SPEED).putExtra("streets",streets);
        if (streets) start.putExtra("offline",street.offline()).putExtra("zoom",street.zoom());
        if(attach)start.setAction(RideService.ATTACH).putExtra("previewId",previewId);
        if(route!=null){
            start.putExtra("peer",route.host.getAddress()).putExtra("local",route.local.getAddress());
            if(route.network!=null) start.putExtra("network",route.network);
            linkInfo.setText("已选择仪表 · "+route.host.getHostAddress());
        }
        try {
            if (attach) startService(start); else startForegroundService(start);
            getPreferences(0).edit().putBoolean("mapSession",map).putBoolean("wasStreet",streets).apply();
        }
        catch(RuntimeException e){message("启动失败 · "+e.getMessage());}
    }
    @Override protected void onActivityResult(int req,int result,Intent data){
        super.onActivityResult(req,result,data);
        if (req==OVERLAY || req==LANDSCAPE_OVERLAY) {
            boolean allowed=Settings.canDrawOverlays(this);
            boolean landscape=req==LANDSCAPE_OVERLAY;
            if (!landscape) {
                getPreferences(0).edit().putBoolean(ShareStopControl.PREFERENCE,allowed).apply();
                floatingStop.setChecked(allowed);
            }
            if (!allowed) message(landscape?"固定横屏需要悬浮窗权限，也可以关闭固定横屏以跟随手机":"未开启悬浮按钮，仍可从运行通知停止共享");
            return;
        }
        if (req==SHARE) {
            Intent start=pendingMirror;
            pendingMirror=null;
            if (start!=null && RideService.RESUME_MIRROR.equals(start.getAction())) {
                if (result==RESULT_OK && data!=null && RideService.matchesPause(start)) {
                    start.putExtra("projectionGrant",data);
                    sendResume(start);
                } else if (RideService.matchesPause(start)) message("未重新授权，仪表保持暂停");
                return;
            }
            if (result!=RESULT_OK || data==null || start==null) { message("屏幕共享未开始，可重新选择高德地图"); return; }
            start.putExtra("projectionGrant",data);
            // Selecting one app can return this result with AMap already in the foreground.
            startSharedRide(start,true);
            return;
        }
        if((req!=PICK && req!=MapControls.PICK_ATLAS) || result!=RESULT_OK || data==null || data.getData()==null) return;
        Uri uri=data.getData();
        if(!ContentResolver.SCHEME_CONTENT.equals(uri.getScheme())){message("请选择系统文件选择器提供的 GPX");return;}
        if(req==MapControls.PICK_ATLAS){street.importAtlas(uri);return;}
        importing=true;updateState();
        long token=beginRouteEdit();
        new Thread(()->importRoute(uri,token),"GPX-import").start();
    }
    private void startSharedRide(Intent start, boolean mayRetry) {
        if (RideService.active) return;
        try {
            startForegroundService(start);
            message(start.getBooleanExtra("rootCapture",false) ? "正在启动整屏共享，首次使用请留意 root 管理器授权" :
                    "屏幕共享已授权，可从最近任务返回高德导航");
        } catch (IllegalStateException e) {
            if (mayRetry && !visible) {
                message("系统要求先打开本应用一次以启动投屏");
                whenVisible=()->startSharedRide(start,false);
            } else message("启动原画面投屏失败 · "+e.getMessage());
        } catch (RuntimeException e) { message("启动原画面投屏失败 · "+e.getMessage()); }
    }
    private void importRoute(Uri uri,long token){
        File tmp=null;
        try {
            tmp=File.createTempFile("route-",".tmp",getFilesDir());
            try (InputStream in=getContentResolver().openInputStream(uri); OutputStream out=new FileOutputStream(tmp)){
                if(in==null) throw new IOException("无法读取所选文件");
                byte[] buf=new byte[8192]; int total=0,n;
                while((n=in.read(buf))!=-1){
                    total+=n;if(total>4*1024*1024)throw new IOException("文件超过 4 MiB");
                    out.write(buf,0,n);
                }
            }
            Route parsed;
            try(InputStream in=new FileInputStream(tmp)){parsed=Route.read(in);}
            if(saveRoute(this,tmp,token))runOnUiThread(()->{
                if(currentRouteEdit(token)){routeImported(parsed);message("路书已导入");}
            });
        } catch(Exception e){runOnUiThread(()->message("导入失败 · "+e.getMessage()));}
        finally{if(tmp!=null && tmp.exists())tmp.delete();runOnUiThread(()->{importing=false;updateState();});}
    }
    void routeImported(Route route){
        routeDescription=route==null?"":route.description();getPreferences(0).edit().putString("route",routeDescription).apply();
        RideMap m=RideMap.current;if(m!=null)m.setRoute(route);
    }
    @Override protected void onSaveInstanceState(Bundle state) {
        super.onSaveInstanceState(state);
        state.putBoolean("expandedTools",extraTools.getVisibility()==View.VISIBLE);
        if (pendingMirror!=null) state.putParcelable("pendingMirror",pendingMirror);
    }
    @Override protected void onResume(){super.onResume();visible=true;starting=false;
        peers.resume();
        if (!Settings.canDrawOverlays(this)) getPreferences(0).edit()
                .remove(ShareStopControl.PREFERENCE).apply();
        floatingStop.setChecked(getPreferences(0).getBoolean(ShareStopControl.PREFERENCE,false));
        shareLandscape.setChecked(getPreferences(0).getBoolean(ShareStopControl.LANDSCAPE_PREFERENCE,false));
        refreshDeparture();
        refreshCorner();
        routeDescription=getPreferences(0).getString("route","");
        main.removeCallbacks(refresh);refresh.run();
        if(whenVisible!=null){Runnable task=whenVisible;whenVisible=null;task.run();}
    }
    @Override protected void onPause(){visible=false;peers.pause();main.removeCallbacks(refresh);super.onPause();}
    @Override protected void onDestroy(){
        peers.dispose();
        ConnectionRecord.closeSelection(this);
        refreshRecordDialog=null;
        super.onDestroy();
    }
}
