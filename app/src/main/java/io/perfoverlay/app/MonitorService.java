package io.perfoverlay.app;

import android.app.*;
import android.content.*;
import android.content.pm.ServiceInfo;
import android.content.res.Configuration;
import android.graphics.Insets;
import android.graphics.PixelFormat;
import android.graphics.Point;
import android.graphics.Rect;
import android.hardware.display.DisplayManager;
import android.os.*;
import android.provider.Settings;
import android.service.quicksettings.TileService;
import android.util.Log;
import android.view.*;
import android.widget.Toast;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class MonitorService extends Service implements android.content.SharedPreferences.OnSharedPreferenceChangeListener {
    public static final String START = "start", STOP = "stop", HIDE = "hide", PAUSE = "pause", REFRESH = "refresh";
    public static final String RECORD_START = "record_start", RECORD_STOP = "record_stop";
    private static final long OVERLAY_RETRY_DELAY_MS = 1000;
    private static final long MAX_OVERLAY_RETRY_DELAY_MS = 10000;
    public static volatile boolean running, hidden, paused;
    public static volatile String sessionToken = "";
    public static volatile Snapshot latest;
    public static volatile String message = "已停止";
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private Prefs prefs;
    private SharedPreferences monitorState;
    private ShizukuBridge bridge;
    private Collector collector;
    private History history;
    private String recordingNotice = "";
    private WindowManager windows;
    private Context windowContext;
    private OverlayView overlay;
    private WindowManager.LayoutParams params;
    private boolean attached, collecting, suspended, destroyed;
    private long overlayRetryDelay = OVERLAY_RETRY_DELAY_MS;
    private long lastConnect;
    private int availableWidth, availableHeight, fontSize;
    private boolean landscape;
    private OverlayPlacement placement = OverlayPlacement.TOP;
    private final Runnable reflow = () -> { if (!destroyed) resize(); };
    private final Runnable retryOverlay = this::showIfNeeded;
    private final ComponentCallbacks windowConfiguration = new ComponentCallbacks() {
        @Override public void onConfigurationChanged(Configuration config) {
            main.removeCallbacks(reflow); main.post(reflow);
        }
        @Override public void onLowMemory() { }
    };
    private final Runnable expired = () -> {
        if (destroyed || paused || suspended || !collecting) return;
        Snapshot unavailable = new Snapshot();
        unavailable.backend = "采集超时，等待恢复；可停止后重试";
        latest = unavailable; message = unavailable.backend;
        history.gap();
        resize();
    };
    private final Runnable sampleTick = new Runnable() {
        @Override public void run() {
            if (destroyed || paused || suspended) return;
            if (!Settings.canDrawOverlays(MonitorService.this)) { message = "悬浮窗权限已关闭"; stopSelf(); return; }
            if (prefs.shizuku() && SystemClock.elapsedRealtime() - lastConnect > 5000) {
                bridge.connect(); lastConnect = SystemClock.elapsedRealtime();
            }
            if (collecting) return;
            collecting = true;
            String recording = history.active;
            main.removeCallbacks(expired);
            main.postDelayed(expired, Math.max(5000, prefs.interval() * 3L));
            worker.execute(() -> {
                Snapshot result;
                try { result = collector.sample(!recording.isEmpty()); }
                catch (Exception e) { result = new Snapshot(); result.backend = "采样暂时失败"; }
                Snapshot completed = result;
                main.post(() -> {
                    collecting = false;
                    main.removeCallbacks(expired);
                    if (destroyed) return;
                    if (!paused && !suspended) {
                        latest = completed; message = completed.backend;
                        history.capture(completed, recording);
                        updateRecordingNotice();
                        resize();
                        main.removeCallbacks(sampleTick); main.postDelayed(sampleTick, prefs.interval());
                    }
                });
            });
        }
    };
    private final BroadcastReceiver languageChange = new BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) {
            resize();
            getSystemService(NotificationManager.class).createNotificationChannel(new NotificationChannel("monitor", I18n.t("性能监控"), NotificationManager.IMPORTANCE_LOW));
            if (running) getSystemService(NotificationManager.class).notify(10, notification());
            updateTile();
        }
    };
    private final BroadcastReceiver screen = new BroadcastReceiver() {
        @Override public void onReceive(Context c, Intent i) {
            suspended = !getSystemService(PowerManager.class).isInteractive() || getSystemService(KeyguardManager.class).isKeyguardLocked();
            main.removeCallbacks(sampleTick);
            if (suspended) { history.gap(); removeOverlay(); }
            else {
                showIfNeeded();
                if (running && !paused) main.post(sampleTick);
            }
        }
    };
    @Override public void onCreate() {
        super.onCreate();
        prefs = new Prefs(this); bridge = new ShizukuBridge(this); collector = new Collector(this, prefs, bridge);
        monitorState = getSharedPreferences("monitor_session", MODE_PRIVATE);
        history = History.get(this);
        Context visual = this;
        if (Build.VERSION.SDK_INT >= 30) {
            Display display = getSystemService(DisplayManager.class).getDisplay(Display.DEFAULT_DISPLAY);
            if (display != null) visual = createDisplayContext(display).createWindowContext(WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, null);
        }
        windows = visual.getSystemService(WindowManager.class);
        windowContext = visual;
        overlay = new OverlayView(visual, prefs);
        overlay.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
            @Override public void onViewAttachedToWindow(View view) {
                attached = true;
                main.removeCallbacks(retryOverlay);
            }
            @Override public void onViewDetachedFromWindow(View view) {
                attached = false;
                scheduleOverlayRetry();
            }
        });
        params = new WindowManager.LayoutParams(WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
                PixelFormat.TRANSLUCENT);
        params.gravity = Gravity.TOP | Gravity.CENTER_HORIZONTAL;
        params.alpha = OverlayView.safeWindowAlpha(this);
        params.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_NEVER;
        params.setTitle(I18n.t("MurasameRTSS 只读性能监控"));
        if (Build.VERSION.SDK_INT >= 30) params.setFitInsetsTypes(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
        prefs.store.registerOnSharedPreferenceChangeListener(this);
        IntentFilter filter = new IntentFilter();
        filter.addAction(Intent.ACTION_SCREEN_OFF); filter.addAction(Intent.ACTION_SCREEN_ON); filter.addAction(Intent.ACTION_USER_PRESENT);
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(screen, filter, Context.RECEIVER_NOT_EXPORTED);
        else registerReceiver(screen, filter);
        getSystemService(NotificationManager.class).createNotificationChannel(new NotificationChannel("monitor", I18n.t("性能监控"), NotificationManager.IMPORTANCE_LOW));
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(languageChange, new IntentFilter(MurasameApp.LANGUAGE_CHANGED), Context.RECEIVER_NOT_EXPORTED);
        else registerReceiver(languageChange, new IntentFilter(MurasameApp.LANGUAGE_CHANGED));
        windowContext.registerComponentCallbacks(windowConfiguration);
        resize();
    }
    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        boolean restoring = intent == null;
        String action = restoring ? null : intent.getAction();
        if (STOP.equals(action)) { stopSelf(); return START_NOT_STICKY; }
        // Stale notification actions must never resurrect monitoring after it was stopped.
        if (!running && !restoring && !START.equals(action)) { stopSelf(); return START_NOT_STICKY; }
        if (!Settings.canDrawOverlays(this)) { Toast.makeText(this, I18n.t("请先允许显示在其他应用上层"), Toast.LENGTH_LONG).show(); stopSelf(); return START_NOT_STICKY; }
        boolean newMonitoring = !running;
        if (newMonitoring) {
            running = true;
            hidden = restoring && monitorState.getBoolean(HIDE, false);
            paused = restoring && monitorState.getBoolean(PAUSE, false);
            latest = null;
        }
        if (HIDE.equals(action)) hidden = !hidden;
        if (PAUSE.equals(action)) { paused = !paused; history.gap(); }
        if (RECORD_START.equals(action)) history.begin();
        if (RECORD_STOP.equals(action)) history.end();
        if (RECORD_START.equals(action) || RECORD_STOP.equals(action)) main.postDelayed(this::updateRecordingNotice, 500);
        if (REFRESH.equals(action)) { bridge.close(); if (prefs.shizuku()) bridge.connect(); }
        try {
            if (Build.VERSION.SDK_INT >= 34) startForeground(10, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
            else startForeground(10, notification());
        } catch (RuntimeException e) {
            message = "系统拒绝启动前台服务";
            Toast.makeText(this, I18n.raw(message), Toast.LENGTH_LONG).show(); stopSelf(); return START_NOT_STICKY;
        }
        if ((newMonitoring && !restoring) || HIDE.equals(action) || PAUSE.equals(action)) {
            monitorState.edit().putBoolean(HIDE, hidden).putBoolean(PAUSE, paused).apply();
        }
        if (newMonitoring) {
            sessionToken = java.util.UUID.randomUUID().toString();
            if (!restoring) {
                if (prefs.autoRecord()) history.begin();
                if (prefs.batteryWithMonitor()) startLinkedBattery();
            }
        }
        suspended = !getSystemService(PowerManager.class).isInteractive() || getSystemService(KeyguardManager.class).isKeyguardLocked();
        if (prefs.shizuku()) bridge.connect();
        if (hidden || paused || suspended) removeOverlay(); else showIfNeeded();
        main.removeCallbacks(sampleTick);
        if (!paused && !suspended) main.post(sampleTick);
        updateTile();
        return START_STICKY;
    }
    private void startLinkedBattery() {
        if (!ShizukuBridge.authorized()) {
            AppBatteryService.status = "请先启动并授权 Shizuku";
            Toast.makeText(this, I18n.t("应用耗电未启动：请先启动并授权 Shizuku"), Toast.LENGTH_LONG).show();
            return;
        }
        try {
            startForegroundService(new Intent(this, AppBatteryService.class).setAction(AppBatteryService.START_LINKED)
                    .putExtra(AppBatteryService.SESSION, sessionToken));
        } catch (RuntimeException e) {
            AppBatteryService.status = "系统拒绝启动前台服务";
            Toast.makeText(this, I18n.t("应用耗电未启动：系统拒绝启动前台服务"), Toast.LENGTH_LONG).show();
        }
    }
    private Notification notification() {
        Intent launch = new Intent(this, MainActivity.class);
        PendingIntent open = PendingIntent.getActivity(this, 0, launch, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        return new Notification.Builder(this, "monitor")
                .setSmallIcon(R.drawable.ic_notification).setContentTitle("MurasameRTSS · " + (paused ? I18n.t("已暂停") : hidden ? I18n.t("浮窗已隐藏") : I18n.t("监控中")))
                .setContentText(history.active.isEmpty() ? I18n.t("点击打开设置 · 浮窗允许触摸穿透") : I18n.t("正在记录曲线 · 在应用的记录页结束并保存"))
                .setContentIntent(open).setOngoing(true).setOnlyAlertOnce(true).setShowWhen(false)
                .addAction(new Notification.Action.Builder(null, hidden ? I18n.t("显示") : I18n.t("隐藏"), action(HIDE, 1)).build())
                .addAction(new Notification.Action.Builder(null, paused ? I18n.t("继续") : I18n.t("暂停"), action(PAUSE, 2)).build())
                .addAction(new Notification.Action.Builder(null, I18n.t("停止"), action(STOP, 3)).build()).build();
    }
    private PendingIntent action(String action, int code) {
        return PendingIntent.getService(this, code, new Intent(this, MonitorService.class).setAction(action), PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }
    private void updateDisplayBounds() {
        if (Build.VERSION.SDK_INT >= 30) {
            WindowMetrics wm = windows.getCurrentWindowMetrics();
            Rect bounds = wm.getBounds();
            landscape = bounds.width() > bounds.height();
            placement = prefs.placement(landscape);
            WindowInsets insets = wm.getWindowInsets();
            // Keep wrapping stable when system bars hide, but match the live frame for gravity.
            Insets safe = insets.getInsetsIgnoringVisibility(params.getFitInsetsTypes());
            Insets visible = insets.getInsets(params.getFitInsetsTypes());
            availableWidth = placement.widthLimit(landscape, bounds.width(), safe.left, safe.right);
            availableHeight = Math.max(1, bounds.height() - safe.top - safe.bottom);
            params.x = placement.centerOffset(landscape, visible.left, visible.right);
            return;
        }

        // Android 10 reports usable metrics separately from the physical display and its cutout.
        Display display = windows.getDefaultDisplay();
        android.util.DisplayMetrics dm = new android.util.DisplayMetrics();
        display.getMetrics(dm);
        landscape = dm.widthPixels > dm.heightPixels;
        placement = prefs.placement(landscape);
        availableWidth = Math.max(1, dm.widthPixels);
        availableHeight = Math.max(1, dm.heightPixels);
        params.x = 0;
        if (landscape && placement.horizontal == 0) {
            Point size = new Point();
            display.getRealSize(size);
            DisplayCutout cutout = display.getCutout();
            int left = cutout == null ? 0 : cutout.getSafeInsetLeft();
            int right = cutout == null ? 0 : cutout.getSafeInsetRight();
            if (overlay.isAttachedToWindow()) {
                Rect frame = new Rect();
                overlay.getWindowVisibleDisplayFrame(frame);
                if (!frame.isEmpty() && frame.width() >= dm.widthPixels) {
                    left = Math.max(left, frame.left);
                    right = Math.max(right, size.x - frame.right);
                }
            }
            availableWidth = Math.min(availableWidth, placement.widthLimit(landscape, size.x, left, right));
            params.x = placement.centerOffset(landscape, left, right);
        }
    }
    private void resize() {
        int oldWidth = params.width, oldHeight = params.height, oldGravity = params.gravity;
        int oldX = params.x, oldY = params.y;
        float oldAlpha = params.alpha;
        updateDisplayBounds();
        fontSize = prefs.font(landscape);
        int topOffset = Math.round(prefs.offset() * overlay.getResources().getDisplayMetrics().density);
        params.y = placement.vertical < 0 ? Math.max(0, Math.min(topOffset, availableHeight - 1)) : 0;
        params.gravity = overlayGravity(placement);
        int fitHeight = availableHeight - params.y;
        overlay.configure(availableWidth, fitHeight, fontSize, placement.isStacked());
        overlay.update(latest == null ? new Snapshot() : latest);
        // Measure against the safe area to bypass the preferred dialog width of WRAP_CONTENT.
        overlay.measure(View.MeasureSpec.makeMeasureSpec(availableWidth, View.MeasureSpec.AT_MOST),
                View.MeasureSpec.makeMeasureSpec(fitHeight, View.MeasureSpec.AT_MOST));
        params.width = overlay.getMeasuredWidth();
        params.height = overlay.getMeasuredHeight();
        params.alpha = OverlayView.safeWindowAlpha(this);
        if (attached && (oldWidth != params.width || oldHeight != params.height || oldX != params.x || oldY != params.y
                || oldGravity != params.gravity || oldAlpha != params.alpha)) {
            try { windows.updateViewLayout(overlay, params); }
            catch (RuntimeException e) {
                Log.w("MurasameRTSS", "Could not update overlay layout", e);
                removeOverlay();
                scheduleOverlayRetry();
            }
        }
    }
    private static int overlayGravity(OverlayPlacement placement) {
        int horizontal = switch (placement.horizontal) {
            case -1 -> Gravity.LEFT;
            case 1 -> Gravity.RIGHT;
            default -> Gravity.CENTER_HORIZONTAL;
        };
        int vertical = switch (placement.vertical) {
            case -1 -> Gravity.TOP;
            case 1 -> Gravity.BOTTOM;
            default -> Gravity.CENTER_VERTICAL;
        };
        return horizontal | vertical;
    }
    private boolean shouldShowOverlay() {
        return running && !hidden && !paused && !suspended && !destroyed;
    }
    private void scheduleOverlayRetry() {
        if (shouldShowOverlay() && !main.hasCallbacks(retryOverlay)) {
            main.postDelayed(retryOverlay, overlayRetryDelay);
            overlayRetryDelay = Math.min(overlayRetryDelay * 2, MAX_OVERLAY_RETRY_DELAY_MS);
        }
    }
    private void showIfNeeded() {
        if (attached || !shouldShowOverlay()) return;
        main.removeCallbacks(retryOverlay);
        if (!Settings.canDrawOverlays(this)) {
            message = "悬浮窗权限已关闭";
            stopSelf();
            return;
        }
        try {
            resize();
            windows.addView(overlay, params);
            attached = true;
            overlayRetryDelay = OVERLAY_RETRY_DELAY_MS;
        }
        catch (RuntimeException e) {
            Log.w("MurasameRTSS", "Could not attach overlay", e);
            scheduleOverlayRetry();
        }
    }
    private void removeOverlay() {
        main.removeCallbacks(retryOverlay);
        if (!attached) return;
        attached = false;
        try { windows.removeViewImmediate(overlay); } catch (RuntimeException ignored) { }
    }
    @Override public void onConfigurationChanged(Configuration config) {
        super.onConfigurationChanged(config); main.removeCallbacks(reflow); main.post(reflow);
    }
    @Override public void onSharedPreferenceChanged(android.content.SharedPreferences p, String key) {
        if ("auto_record".equals(key) && running) {
            if (prefs.autoRecord()) history.begin(); else history.end();
            main.postDelayed(this::updateRecordingNotice, 500);
        }
        if ("shizuku".equals(key)) { bridge.close(); if (prefs.shizuku()) bridge.connect(); }
        resize();
        main.removeCallbacks(sampleTick);
        if (!paused && !suspended) main.post(sampleTick);
    }
    private void updateTile() { TileService.requestListeningState(this, new ComponentName(this, MonitorTile.class)); }
    private void updateRecordingNotice() {
        if (!destroyed && running && !recordingNotice.equals(history.active)) {
            recordingNotice = history.active;
            getSystemService(NotificationManager.class).notify(10, notification());
        }
    }
    @Override public void onDestroy() {
        String endedSession = sessionToken;
        sessionToken = "";
        if (!endedSession.isEmpty() && AppBatteryService.running) {
            try {
                startService(new Intent(this, AppBatteryService.class).setAction(AppBatteryService.STOP_LINKED)
                        .putExtra(AppBatteryService.SESSION, endedSession));
            } catch (RuntimeException ignored) { }
        }
        destroyed = true; main.removeCallbacksAndMessages(null); removeOverlay(); worker.shutdownNow();
        history.end();
        bridge.close(); prefs.store.unregisterOnSharedPreferenceChangeListener(this);
        windowContext.unregisterComponentCallbacks(windowConfiguration);
        try { unregisterReceiver(screen); unregisterReceiver(languageChange); } catch (RuntimeException ignored) { }
        running = false; hidden = false; paused = false; latest = null; message = "已停止";
        stopForeground(STOP_FOREGROUND_REMOVE); updateTile(); super.onDestroy();
    }
    @Override public IBinder onBind(Intent intent) { return null; }
    @Override protected void dump(java.io.FileDescriptor fd, java.io.PrintWriter writer, String[] args) {
        writer.println("MurasameRTSS running=" + running + " hidden=" + hidden + " paused=" + paused);
        writer.println("font=" + fontSize + " backgroundOpacity=" + prefs.opacity() + " windowAlpha=" + params.alpha);
        int[] location = new int[2]; overlay.getLocationOnScreen(location);
        writer.println("overlay attached=" + attached + " x=" + location[0] + " y=" + location[1]
                + " width=" + overlay.getWidth() + " height=" + overlay.getHeight());
        writer.println("layout availableWidth=" + availableWidth + " requestedWidth=" + params.width
                + " rows=" + overlay.rowCount() + " availableHeight=" + availableHeight
                + " orientation=" + (landscape ? "landscape" : "portrait") + " placement=" + placement
                + " stacked=" + overlay.isStacked() + " renderedTextPx=" + overlay.renderedTextSize());
        writer.println("history active=" + history.active + " status=" + history.status);
        writer.println("autoRecord=" + prefs.autoRecord());
        writer.println("batteryWithMonitor=" + prefs.batteryWithMonitor() + " session=" + sessionToken);
        Snapshot s = latest;
        if (s != null) {
            writer.println(s.backend);
            for (Metric m : Metric.values()) writer.println(m.name() + "=" + s.values.get(m) + " | " + s.reasons.get(m));
            writer.println(s.hardware.toString());
        }
    }
}
