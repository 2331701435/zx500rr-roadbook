package dev.zx500rr.test;

import android.Manifest;
import android.app.*;
import android.content.*;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.hardware.display.DisplayManager;
import android.location.*;
import android.net.*;
import android.net.wifi.WifiManager;
import android.net.wifi.p2p.WifiP2pManager;
import android.os.*;
import android.util.DisplayMetrics;
import android.view.Display;
import android.widget.Toast;
import java.io.*;
import java.net.InetAddress;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class RideService extends Service implements LocationListener {
    static final String STOP = "dev.zx500rr.test.STOP";
    static final String ATTACH = "dev.zx500rr.test.ATTACH";
    static final String PANEL = "dev.zx500rr.test.PANEL";
    static final String RESUME_MIRROR = "dev.zx500rr.test.RESUME_MIRROR";
    static volatile long mirrorId;
    static final String TILE_START = "dev.zx500rr.test.TILE_START";
    static final String TILE_STOP = "dev.zx500rr.test.TILE_STOP";
    static final String CHANNEL = "ride";
    private static final int NOTIFICATION = 500;
    private static final int TILE_RESULT = 501;
    static volatile boolean active;
    static volatile boolean tileSession;
    static volatile String status = "尚未开始";
    static volatile int fixes, frames, darkFixes, darkFrames;
    static volatile MirrorRide mirror;
    static volatile boolean lastMirror, lastTrial;
    private boolean mirrorMode, rootCapture;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private volatile long generation;
    private boolean navigation, phoneOnly, mapHints, street;
    static volatile boolean phoneMapPreview;
    static volatile Speedometer speedometer;
    static volatile boolean phoneSpeedPreview;
    static volatile long previewId;
    private static long nextPreviewId = SystemClock.elapsedRealtimeNanos();
    private PowerManager power;
    private PowerManager.WakeLock cpu;
    private WifiManager.WifiLock wifi;
    private WifiP2pManager.Channel p2p;
    private LocationManager locations;
    private volatile InstrumentSession session;
    private RememberedPeer tilePeer;
    private ShareStopControl floatingStop;
    private LastShare shareToSave;
    private Route route;
    private long lastFix;
    private long darkSinceMs = -1, lastDarkStartMs = -1, lastDarkEndMs = -1;
    private final BroadcastReceiver screen = new BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent i) {
            long now = SystemClock.elapsedRealtime();
            if (mirror != null && Intent.ACTION_USER_BACKGROUND.equals(i.getAction())) {
                finishRide("已切换系统用户，整屏共享已停止");
                return;
            }
            if (mirror != null && Intent.ACTION_SCREEN_OFF.equals(i.getAction())) {
                mirror.screenOff();
            }
            if (Intent.ACTION_SCREEN_OFF.equals(i.getAction()) && darkSinceMs < 0) darkSinceMs = now;
            if (Intent.ACTION_SCREEN_ON.equals(i.getAction()) && darkSinceMs >= 0) {
                lastDarkStartMs = darkSinceMs; lastDarkEndMs = now; darkSinceMs = -1;
            }
        }
    };
    private final Runnable checkFix = new Runnable() {
        @Override public void run() {
            if (!active || !navigation) return;
            if (lastFix > 0 && SystemClock.elapsedRealtime() - lastFix > 15000)
                GuideFrame.publish(GuideFrame.message("定位信号中断", "等待新的卫星定位"));
            main.postDelayed(this, 3000);
        }
    };

    static File routeFile(Context c) { return new File(c.getFilesDir(), "ride.gpx"); }
    static boolean shareNoticeVisible(Context c) {
        NotificationManager manager = c.getSystemService(NotificationManager.class);
        NotificationChannel channel = manager.getNotificationChannel(CHANNEL);
        return manager.areNotificationsEnabled() &&
                (channel == null || channel.getImportance() != NotificationManager.IMPORTANCE_NONE);
    }
    @Override public void onCreate() {
        super.onCreate();
        power = getSystemService(PowerManager.class);
        locations = getSystemService(LocationManager.class);
        NotificationChannel ch = new NotificationChannel(CHANNEL, "仪表连接与熄屏导航", NotificationManager.IMPORTANCE_LOW);
        ch.setShowBadge(false);
        getSystemService(NotificationManager.class).createNotificationChannel(ch);
        IntentFilter events = new IntentFilter(Intent.ACTION_SCREEN_OFF);
        events.addAction(Intent.ACTION_SCREEN_ON);
        events.addAction(Intent.ACTION_USER_BACKGROUND);
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(screen, events, Context.RECEIVER_NOT_EXPORTED);
        else registerReceiver(screen, events);
    }

    @Override public int onStartCommand(Intent intent, int flags, int id) {
        if (intent == null || STOP.equals(intent.getAction())) {
            finishRide("已停止",false);
            return START_NOT_STICKY;
        }
        if (TILE_STOP.equals(intent.getAction())) {
            if (tileSession) finishRide("已从快捷开关停止投屏",false);
            else if (!active) stopSelf(id);
            return START_NOT_STICKY;
        }
        if (PANEL.equals(intent.getAction())) {
            if (active && mirror != null) mirror.togglePanel();
            else if (!active) stopSelf(id);
            return START_NOT_STICKY;
        }
        if (RESUME_MIRROR.equals(intent.getAction())) {
            if (matchesPause(intent)) {
                Intent grant=intent.getParcelableExtra("projectionGrant");
                intent.removeExtra("projectionGrant");
                try {
                    if (!mirror.resumeAfterUnlock(grant))
                        Toast.makeText(this,"请先解锁手机，再点继续共享",Toast.LENGTH_SHORT).show();
                } catch (Exception e) {
                    Toast.makeText(this,"继续共享失败 · "+reason(e),Toast.LENGTH_LONG).show();
                }
            } else if (!active) stopSelf(id);
            return START_NOT_STICKY;
        }
        if (ATTACH.equals(intent.getAction())) {
            if (!active) {
                stopSelf(id);
                return START_NOT_STICKY;
            }
            boolean attachSpeed = intent.getBooleanExtra("speedometer", false);
            long targetPreview = intent.getLongExtra("previewId", 0L);
            if (targetPreview != 0 && previewId == targetPreview && phoneOnly && (attachSpeed ? phoneSpeedPreview : street)) {
                try {
                    previewId=0;
                    phoneOnly=false;
                    phoneMapPreview=false;
                    phoneSpeedPreview=false;
                    promote();
                    openWifi();
                    status="正在连接仪表";
                    long token=generation;
                    worker.execute(()->runInstrument(intent,token));
                } catch(Exception e){finishRide(reason(e));}
            }
            return START_NOT_STICKY;
        }
        if (active) return START_NOT_STICKY;
        tileSession = TILE_START.equals(intent.getAction());
        boolean speedMode = !tileSession && intent.getBooleanExtra("speedometer", false);
        speedometer = speedMode ? new Speedometer() : null;
        navigation = speedMode || intent.getBooleanExtra("nav", false);
        mapHints = !speedMode && intent.getBooleanExtra("mapHints", false);
        phoneOnly = intent.getBooleanExtra("phone", false);
        street = !speedMode && intent.getBooleanExtra("streets",false);
        mirrorMode = tileSession || (!speedMode && intent.getBooleanExtra("mirror", false));
        rootCapture = tileSession || (mirrorMode && intent.getBooleanExtra("rootCapture", false));
        lastMirror = mirrorMode;
        lastTrial = mirrorMode && phoneOnly;
        if (mirrorMode) shareToSave = new LastShare(phoneOnly, tileSession);
        phoneMapPreview=street && phoneOnly;
        phoneSpeedPreview=speedMode && phoneOnly;
        previewId = phoneMapPreview || phoneSpeedPreview ? ++nextPreviewId : 0;
        fixes = frames = darkFixes = darkFrames = 0;
        lastFix = 0;
        darkSinceMs = power.isInteractive() ? -1 : SystemClock.elapsedRealtime();
        lastDarkStartMs = lastDarkEndMs = -1;
        long token = ++generation;
        try {
            status = tileSession ? "正在查找已选择的 500RR 仪表" : phoneSpeedPreview ? "手机 GPS 测速中"
                    : phoneOnly ? "手机独立验证中" : "正在连接仪表";
            promote();
            if (tileSession) {
                getSystemService(NotificationManager.class).cancel(TILE_RESULT);
                if (!MainActivity.directShareEnabled(this))
                    throw new IOException("请先在「500RR 路书」打开「使用 root 一键共享整屏」");
            }
            if (rootCapture && !shareNoticeVisible(this))
                throw new IOException("请开启运行通知，以便随时停止整屏共享");
            active = true;
            InstrumentTileService.refresh(this);
            if (mirrorMode) {
                mirrorId=SystemClock.elapsedRealtimeNanos();
                Intent grant = intent.getParcelableExtra("projectionGrant");
                mirror = new MirrorRide(this, grant, rootCapture, phoneOnly, tileSession, new MirrorRide.Listener() {
                    public void panelChanged() {
                        if (generation == token && active)
                            getSystemService(NotificationManager.class).notify(NOTIFICATION, notice());
                    }
                    public void ended(String reason) {
                        if (generation == token && active) finishRide(reason);
                    }
                    public boolean canDarken() {
                        InstrumentSession current = session;
                        return generation == token && active && (phoneOnly ||
                                (current != null && current.isNegotiatedAndOpen()));
                    }
                    public void panelFailed(String reason) {
                        if (generation == token && active)
                            Toast.makeText(RideService.this,reason,Toast.LENGTH_LONG).show();
                    }
                });
                // A projection consent token is consumed once by this service.
                intent.removeExtra("projectionGrant");
                SharedPreferences preferences = getSharedPreferences(MainActivity.class.getSimpleName(), MODE_PRIVATE);
                boolean showStop = rootCapture && preferences.getBoolean(ShareStopControl.PREFERENCE, false);
                // The root recorder owns the tile rotation lease; the overlay remains optional for manual sharing.
                boolean landscape = !tileSession && preferences.getBoolean(ShareStopControl.LANDSCAPE_PREFERENCE, false);
                if (showStop || landscape) {
                    floatingStop = new ShareStopControl(this, () -> {
                        if (landscape && generation == token && active)
                            finishRide("固定横屏所需的悬浮窗权限已关闭，投屏已结束");
                    });
                    try {
                        floatingStop.show(showStop ? () -> {
                            if (generation == token && active) finishRide("已通过悬浮按钮停止共享", false);
                        } : null, landscape);
                    } catch (RuntimeException failure) {
                        floatingStop.close();
                        floatingStop = null;
                        if (landscape) throw new IOException("无法固定横屏，请允许路书显示在其他应用上层，或选择跟随手机");
                        Toast.makeText(this,"悬浮按钮未显示，可从运行通知停止共享",Toast.LENGTH_LONG).show();
                    }
                }
            }
            cpu = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ZX500RR:Ride");
            cpu.setReferenceCounted(false);
            cpu.acquire();
            if (!phoneOnly) openWifi();
            if (!speedMode)
                GuideFrame.publish(navigation ? GuideFrame.message("等待卫星定位", "请在开阔处等待") : GuideFrame.TEST);
            if (mapHints) MapHints.startGuidance();
            if (tileSession) {
                resolveTilePeer(token);
            } else if (mirrorMode && phoneOnly) {
                MirrorRide trial = mirror;
                status = "无车验证 · 正在编码屏幕共享画面";
                worker.execute(() -> runMirrorTrial(trial, token));
            } else worker.execute(() -> startRide(intent, token));
        } catch (Exception e) { finishRide(reason(e)); }
        return START_NOT_STICKY;
    }
    private void resolveTilePeer(long token) {
        tilePeer = new RememberedPeer(this);
        tilePeer.start(route -> {
            if (generation != token || !tileSession) return;
            try {
                Display display = getSystemService(DisplayManager.class).getDisplay(Display.DEFAULT_DISPLAY);
                if (display == null) { finishRide("没有可共享的手机屏幕"); return; }
                DisplayMetrics size = new DisplayMetrics();
                display.getRealMetrics(size);
                Intent endpoint = new Intent().putExtra("width",size.widthPixels).putExtra("height",size.heightPixels)
                        .putExtra("peer",route.host.getAddress()).putExtra("local",route.local.getAddress());
                if (route.network != null) endpoint.putExtra("network",route.network);
                worker.execute(() -> runInstrument(endpoint, token));
            } catch (RuntimeException e) { finishRide(reason(e)); }
        }, error -> {
            if (generation == token && tileSession) finishRide(error);
        });
    }
    private void promote() {
        if (Build.VERSION.SDK_INT >= 29) {
            int types=phoneOnly ? 0 : ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE;
            boolean legacyPeerScan = tileSession && !JoinedWifi.selected(this) && Build.VERSION.SDK_INT < 33 &&
                    checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION)==PackageManager.PERMISSION_GRANTED;
            if(navigation || legacyPeerScan) types|=ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION;
            if (mirrorMode && !rootCapture) types |= ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION;
            if (rootCapture && phoneOnly && Build.VERSION.SDK_INT >= 34)
                types |= ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE;
            startForeground(NOTIFICATION,notice(),types);
        } else startForeground(NOTIFICATION,notice());
    }
    private synchronized void countMirror(MirrorRide current, long token, int count) {
        if (generation != token) return;
        frames = count;
        if (current.panelDark()) darkFrames++;
        if (count == 1) main.post(() -> {
            if (generation != token) return;
            current.firstPicture(rootCapture && !phoneOnly);
            InstrumentTileService.refresh(this);
        });
    }
    private void runMirrorTrial(MirrorRide trial, long token) {
        try {
            trial.stream(800, 400, 30, new TestEncoder.Sink() {
                int pictures;
                public boolean running() { return generation == token; }
                public void send(byte[] annexB, boolean picture) {
                    if (picture) countMirror(trial, token, ++pictures);
                }
            });
            main.post(() -> { if (generation == token) finishRide("无车屏幕共享已结束"); });
        } catch (Exception e) { main.post(() -> { if (generation == token) finishRide(reason(e)); }); }
    }
    private void openWifi() {
        WifiP2pManager direct=(WifiP2pManager)getSystemService(WIFI_P2P_SERVICE);
        if (!JoinedWifi.selected(this) && direct!=null) p2p=direct.initialize(getApplicationContext(),getMainLooper(),null);
        WifiManager mgr=(WifiManager)getApplicationContext().getSystemService(WIFI_SERVICE);
        wifi=mgr.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF,"ZX500RR:Instrument");
        wifi.setReferenceCounted(false);
        wifi.acquire();
    }

    private void startRide(Intent intent, long token) {
        try {
            if (navigation) {
                final Route loaded;
                if (speedometer != null || ((phoneOnly || street) && !routeFile(this).isFile())) loaded = null;
                else {
                    try (InputStream input = new FileInputStream(routeFile(this))) { loaded = Route.read(input); }
                }
                if(street) {
                    TileSource tiles=intent.getBooleanExtra("offline",false) ?
                            MapAtlas.open(RideMap.atlasFile(this)) : new OnlineTiles(getApplicationContext());
                    synchronized(this) {
                        if(generation!=token){tiles.close();return;}
                        RideMap.current=new RideMap(this,tiles,loaded,intent.getIntExtra("zoom",16));
                    }
                }
                main.post(() -> {
                    if (generation != token) return;
                    try {
                        if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED)
                            throw new IllegalStateException("请允许精确位置，再从首页启动");
                        if (locations == null || !locations.isProviderEnabled(LocationManager.GPS_PROVIDER))
                            throw new IllegalStateException("请先在系统设置打开定位");
                        route = loaded;
                        locations.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1000, 0, this, Looper.getMainLooper());
                        if (street || speedometer != null) {
                            Location known=locations.getLastKnownLocation(LocationManager.GPS_PROVIDER);
                            if (known!=null) onLocationChanged(known);
                        }
                        if (speedometer == null) main.post(checkFix);
                    } catch (Exception e) { finishRide(reason(e)); }
                });
            }
            if (!intent.getBooleanExtra("phone",false) && token==generation) runInstrument(intent,token);
        } catch (Exception e) {
            main.post(() -> { if (generation == token) finishRide(reason(e)); });
        }
    }
    private void runInstrument(Intent intent,long token) {
        try {
            if(token!=generation)return;
            InetAddress dest = InetAddress.getByAddress(intent.getByteArrayExtra("peer"));
            InetAddress local = InetAddress.getByAddress(intent.getByteArrayExtra("local"));
            Network network = intent.getParcelableExtra("network");
            MirrorRide current = mirror;
            InstrumentSession s = new InstrumentSession(dest, local, new InstrumentSession.Observer() {
                int lastCount;
                public void status(String value) {
                    synchronized (RideService.this) {
                        if (generation != token) return;
                        RideService.status = value;
                        ConnectionRecord.wireStatus(RideService.this, value);
                    }
                    if (tileSession && frames == 0) main.post(() -> {
                        if (generation == token && tileSession && frames == 0)
                            getSystemService(NotificationManager.class).notify(NOTIFICATION,notice());
                    });
                }
                public void frameCount(int value) {
                    if (value == 1) synchronized (RideService.this) {
                        if (generation != token) return;
                        ConnectionRecord.wireStatus(RideService.this, "首帧已发送");
                    }
                    if (current != null) { countMirror(current, token, value); return; }
                    synchronized (RideService.this) {
                        if (generation != token) return;
                        frames = value;
                        if (!power.isInteractive()) darkFrames += Math.max(0, value - lastCount);
                        lastCount = value;
                    }
                }
            }, network == null ? null : network::bindSocket);
            synchronized (this) {
                if (generation != token) { s.close(); return; }
                session = s;
                ConnectionRecord.wireStart(this);
            }
            try {
                int w = intent.getIntExtra("width", 0), h = intent.getIntExtra("height", 0);
                if (current == null) s.run(w, h); else s.run(w, h, current);
            }
            finally { s.close(); }
            main.post(() -> { if (generation == token) finishRide("仪表会话已结束"); });
        } catch (Exception e) {
            main.post(() -> { if (generation == token) finishRide(reason(e)); });
        }
    }

    static boolean matchesPause(Intent request) {
        MirrorRide current=mirror;
        long pause=request.getLongExtra("pauseId",0);
        return active && current!=null && pause!=0 && current.pauseId()==pause &&
                mirrorId!=0 && mirrorId==request.getLongExtra("mirrorId",0);
    }

    static Intent resumeIntent(Context context, Class<?> target, MirrorRide current) {
        long pause=current.pauseId();
        long sessionId=mirrorId;
        return new Intent(context,target).setAction(RESUME_MIRROR)
                .setData(Uri.parse("zx500rr://resume/"+sessionId+"/"+pause))
                .putExtra("mirrorId",sessionId).putExtra("pauseId",pause);
    }

    private Notification notice() {
        int immutable = PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT;
        PendingIntent open = PendingIntent.getActivity(this, 0, new Intent(this, MainActivity.class), immutable);
        PendingIntent stop = PendingIntent.getService(this, 1, new Intent(this, RideService.class).setAction(STOP), immutable);
        Notification.Builder builder = new Notification.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_menu_mylocation)
            .setContentTitle(mirrorMode ? (phoneOnly ? "500RR 无车试关面板" : "500RR 原画面投屏") : street ? "500RR 全屏地图导航运行中" : mapHints ? "500RR 地图导航提示运行中" : navigation ? "500RR 路书导航运行中" : "500RR 动态画面测试中")
            .setContentText(mirrorMode ? (mirror == null ? "准备屏幕共享" : mirror.panelStatus()) :
                    phoneOnly ? "正在手机上验证熄屏定位" : "查看仪表连接状态或停止")
            .setContentIntent(open).setOnlyAlertOnce(true).setOngoing(true);
        if (speedometer != null) {
            builder.setContentTitle(phoneOnly ? "GPS 车速 · 手机预览" : "GPS 车速 · 500RR 仪表")
                    .setContentText("正在使用手机 GPS，熄屏后继续测速");
        }
        if (rootCapture) {
            builder.setContentTitle(phoneOnly ? "整屏共享测试 · 仅本机" : "整屏共享 · 500RR 仪表");
            if (tileSession && frames == 0) builder.setContentText(status);
            if (Build.VERSION.SDK_INT >= 31)
                builder.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE);
        }
        if (mirrorMode && mirror != null && mirror.pausedForLock()) {
            builder.setContentText(mirror.panelStatus());
            PendingIntent resume;
            if (mirror.usesRootCapture()) {
                resume=PendingIntent.getService(this,3,resumeIntent(this,RideService.class,mirror),immutable);
            } else {
                Intent choose=resumeIntent(this,MainActivity.class,mirror)
                        .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
                resume=PendingIntent.getActivity(this,3,choose,immutable);
            }
            builder.addAction(new Notification.Action.Builder(null,"继续共享",resume).build());
        } else if (mirrorMode && mirror != null && mirror.mayToggle()) {
            PendingIntent panel = PendingIntent.getService(this, 2, new Intent(this, RideService.class).setAction(PANEL), immutable);
            String label = mirror.phase() == MirrorRide.Panel.LIT ? "8 秒后关面板" : "取消关屏 / 亮屏";
            builder.addAction(new Notification.Action.Builder(null, label, panel).build());
        }
        return builder.addAction(new Notification.Action.Builder(null, "停止", stop).build()).build();
    }

    @Override public void onLocationChanged(Location point) {
        if (!active || !navigation) return;
        Speedometer speed = speedometer;
        if (speed != null && !LocationManager.GPS_PROVIDER.equals(point.getProvider())) return;
        long now = SystemClock.elapsedRealtime();
        long age = now - point.getElapsedRealtimeNanos() / 1000000;
        if (age < 0 || age > 15000) return;
        lastFix = now - age;
        fixes++;
        if ((darkSinceMs >= 0 && lastFix >= darkSinceMs) ||
                (lastDarkStartMs >= 0 && lastFix >= lastDarkStartMs && lastFix < lastDarkEndMs)) darkFixes++;
        if (speed != null) {
            speed.update(point);
            return;
        }
        RideMap map=RideMap.current;
        if(street && map!=null){map.update(point);return;}
        float heading = point.hasBearing() && point.hasSpeed() && point.getSpeed() >= 1.0f ? point.getBearing() : Float.NaN;
        if (route == null) {
            String detail = point.hasAccuracy() ? "定位精度约 "+Math.round(point.getAccuracy())+" 米" : "已收到定位更新";
            GuideFrame.publish(GuideFrame.message("手机定位验证中", detail));
            return;
        }
        GuideFrame.publish(route.locate(point.getLatitude(), point.getLongitude(), heading,
                point.hasAccuracy() ? point.getAccuracy() : Float.NaN));
    }
    @Override public void onProviderDisabled(String provider) {
        if (!active || !navigation) return;
        Speedometer speed = speedometer;
        if (speed != null) {
            if (LocationManager.GPS_PROVIDER.equals(provider)) speed.unavailable();
        } else GuideFrame.publish(GuideFrame.message("系统定位已关闭", "请在手机上打开定位"));
    }
    @Override public void onProviderEnabled(String provider) {}
    @Override public void onStatusChanged(String provider, int availability, Bundle extras) {}

    private static String reason(Exception e) {
        return e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
    }
    private void finishRide(String message) { finishRide(message,true); }
    private void finishRide(String message, boolean showTileResult) {
        boolean result = tileSession && showTileResult;
        status = message;
        release(message);
        stopForeground(STOP_FOREGROUND_REMOVE);
        if (result) {
            Toast.makeText(this,message,Toast.LENGTH_LONG).show();
            if (shareNoticeVisible(this)) {
                Notification report = new Notification.Builder(this,CHANNEL).setSmallIcon(R.drawable.ic_tile_500rr)
                        .setContentTitle("500RR 快捷投屏已结束").setContentText(message)
                        .setStyle(new Notification.BigTextStyle().bigText(message))
                        .setContentIntent(PendingIntent.getActivity(this,0,new Intent(this,MainActivity.class),
                                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT))
                        .setAutoCancel(true).build();
                getSystemService(NotificationManager.class).notify(TILE_RESULT,report);
            }
        }
        stopSelf();
    }
    private void release(String message) {
        active = false;
        mirrorId = 0;
        InstrumentSession s;
        RideMap map;
        synchronized (this) { generation++; s = session; session = null; map=RideMap.current; RideMap.current=null; }
        if (shareToSave != null) {
            shareToSave.finish(this, frames, darkFrames, message);
            shareToSave = null;
        }
        if (floatingStop != null) { floatingStop.close(); floatingStop = null; }
        phoneMapPreview=false;
        phoneSpeedPreview=false;
        previewId=0;
        speedometer=null;
        main.removeCallbacks(checkFix);
        if (locations != null) { try { locations.removeUpdates(this); } catch (RuntimeException ignored) {} }
        tileSession=false;
        if (tilePeer != null) { tilePeer.close(); tilePeer=null; }
        InstrumentTileService.refresh(this);
        if (s != null) {
            ConnectionRecord.wireFailure(this, message);
            s.close();
        }
        MirrorRide old = mirror;
        mirror = null;
        if (old != null) old.close();
        if (map!=null) map.close();
        route = null;
        if (mapHints) MapHints.stopGuidance();
        if (wifi != null && wifi.isHeld()) wifi.release();
        if (cpu != null && cpu.isHeld()) cpu.release();
        if (p2p != null && Build.VERSION.SDK_INT >= 27) p2p.close();
        p2p = null;
        wifi = null;
        cpu = null;
    }
    @Override public void onDestroy() {
        release("投屏服务已结束");
        unregisterReceiver(screen);
        worker.shutdownNow();
        super.onDestroy();
    }
    @Override public void onTaskRemoved(Intent rootIntent) {
        // The quick-settings dispatcher removes its own short-lived task on every tap.
        boolean appDismissed = rootIntent != null && rootIntent.getComponent() != null &&
                MainActivity.class.getName().equals(rootIntent.getComponent().getClassName());
        if (rootCapture && active && appDismissed) finishRide("已关闭应用，整屏共享已停止",false);
        super.onTaskRemoved(rootIntent);
    }
    @Override public IBinder onBind(Intent intent) { return null; }
}
