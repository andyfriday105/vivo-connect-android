package com.vivoconnect.android;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.Surface;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.inputmethod.InputMethodManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import com.vivoconnect.android.protocol.MirrorDisplay;
import com.vivoconnect.android.protocol.MirrorProtocol;
import com.vivoconnect.android.protocol.ProtocolUtil;
import com.vivoconnect.android.protocol.SsdpProtocol;

import java.util.ArrayList;
import java.util.List;

/** Chinese-language UI for the independent vivo LAN screen-mirror / control client. */
public final class MainActivity extends Activity implements SurfaceHolder.Callback {
    private EditText ipInput;
    private Button connectBtn;
    private Button disconnectBtn;
    private Button discoverBtn;
    private Button diagnoseBtn;
    private Button privacyBtn;
    private LinearLayout deviceList;
    private TextView logView;
    private TextView mirrorInfo;
    private TextView videoPlaceholder;
    private TextView fullscreenStatus;
    private ScrollView logScroll;
    private ScrollView mainScroll;
    private FrameLayout fullscreenContainer;
    private LinearLayout overlayControls;
    private SurfaceView mirrorSurface;

    private VivoSession session;
    private final List<SsdpProtocol.Device> lastDiscovered = new ArrayList<>();
    private final StringBuilder logBuffer = new StringBuilder();
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable hideOverlayTask = () -> hideOverlay();
    private long downTimeMs;
    private float downX;
    private float downY;
    private long lastTapTimeMs;
    private float lastTapX;
    private float lastTapY;
    private boolean scanning;
    private boolean fullscreen;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        ipInput = findViewById(R.id.ipInput);
        connectBtn = findViewById(R.id.connectBtn);
        disconnectBtn = findViewById(R.id.disconnectBtn);
        discoverBtn = findViewById(R.id.discoverBtn);
        diagnoseBtn = findViewById(R.id.diagnoseBtn);
        privacyBtn = findViewById(R.id.privacyBtn);
        deviceList = findViewById(R.id.deviceList);
        logView = findViewById(R.id.logView);
        mirrorInfo = findViewById(R.id.mirrorInfo);
        videoPlaceholder = findViewById(R.id.videoPlaceholder);
        fullscreenStatus = findViewById(R.id.fullscreenStatus);
        logScroll = findViewById(R.id.logScroll);
        mainScroll = findViewById(R.id.mainScroll);
        fullscreenContainer = findViewById(R.id.fullscreenContainer);
        overlayControls = findViewById(R.id.overlayControls);
        mirrorSurface = findViewById(R.id.mirrorSurface);
        mirrorSurface.getHolder().addCallback(this);
        // Keep the main screen scrolled to the top on launch and avoid auto-focusing the IP box.
        mainScroll.setFocusableInTouchMode(true);
        mainScroll.post(() -> {
            mainScroll.requestFocus();
            mainScroll.scrollTo(0, 0);
        });

        String androidId = Settings.Secure.getString(getContentResolver(), Settings.Secure.ANDROID_ID);
        String pcDeviceId = ProtocolUtil.buildPcDeviceId(androidId);

        session = new VivoSession(pcDeviceId, new VivoSession.Ui() {
            @Override public void log(String line) { appendLog(line); }
            @Override public void state(String text) {
                runOnUiThread(() -> {
                    mirrorInfo.setText("状态：" + text);
                    fullscreenStatus.setText("全屏投屏 · " + text + " · 双击/点边缘唤出控制条");
                    fullscreenContainer.post(MainActivity.this::updateMirrorRect);
                });
            }
            @Override public void onConnected(String deviceName, int w, int h) {
                runOnUiThread(() -> {
                    videoPlaceholder.setVisibility(View.GONE);
                    mirrorInfo.setText("已连接 " + deviceName + " (" + w + "x" + h + ") · 触摸投屏区域或点击下方按钮控制");
                    appendLog("握手完成：可触摸投屏区域进行点击/滑动/长按控制");
                    updateMirrorRect();
                    showOverlay();
                });
            }
            @Override public void onDisconnected(String reason, boolean error) {
                runOnUiThread(() -> {
                    videoPlaceholder.setVisibility(View.VISIBLE);
                    if (error) {
                        appendLog("提示：" + reason);
                        // Return to the main screen so the full staged diagnostic log is visible.
                        if (fullscreen) exitFullscreen();
                        Toast.makeText(MainActivity.this, reason, Toast.LENGTH_LONG).show();
                    }
                });
            }
        });

        appendLog("vivo 投屏控制 v" + BuildConfig.VERSION_NAME + "（非官方）。仅支持局域网直连；首次使用需同 Wi-Fi 并在 vivo 手机上允许授权。");
        appendLog("本机标识 pcDeviceId=" + pcDeviceId + "（SSDP 与握手共用）");
        appendLog("安全提示：TLS 自签跳过校验且允许明文，请仅在可信局域网使用。");

        connectBtn.setOnClickListener(v -> {
            String ip = ipInput.getText().toString();
            if (ip.trim().isEmpty()) {
                appendLog("错误：请先输入 vivo 手机 IP，或点击「SSDP 发现」");
                Toast.makeText(this, "请先输入 vivo 手机 IP", Toast.LENGTH_SHORT).show();
                return;
            }
            InputMethodManager imm = (InputMethodManager) getSystemService(Context.INPUT_METHOD_SERVICE);
            if (imm != null) imm.hideSoftInputFromWindow(ipInput.getWindowToken(), 0);
            ipInput.clearFocus();
            for (SsdpProtocol.Device d : lastDiscovered) {
                if (!ip.trim().equals(d.ip)) {
                    appendLog("IP 提示：当前输入 " + ip.trim() + "，SSDP 发现的设备是 " + d.ip
                        + "；若握手超时，请点击设备列表改用 " + d.ip);
                }
            }
            enterFullscreen(false);
            Surface s = mirrorSurface.getHolder().getSurface();
            session.connect(ip, s != null && s.isValid() ? s : null);
        });

        disconnectBtn.setOnClickListener(v -> doDisconnect());

        discoverBtn.setOnClickListener(v -> startDiscovery());

        diagnoseBtn.setOnClickListener(v -> startDiagnostics());

        findViewById(R.id.copyLogBtn).setOnClickListener(v -> copyLogs());
        findViewById(R.id.shareLogBtn).setOnClickListener(v -> shareLogs());
        findViewById(R.id.fullscreenPreviewBtn).setOnClickListener(v -> {
            enterFullscreen(true);
            appendLog("全屏预览：SurfaceView 已铺满全屏，等比 fit + letterbox 黑边；点「退出全屏」或系统返回键返回主界面");
        });

        bindControl(R.id.backBtn, MirrorProtocol.KEYCODE_BACK, "返回键");
        bindControl(R.id.homeBtn, MirrorProtocol.KEYCODE_HOME, "主页键");
        bindControl(R.id.recentsBtn, MirrorProtocol.KEYCODE_RECENTS, "多任务键");
        bindControl(R.id.volUpBtn, MirrorProtocol.KEYCODE_VOLUME_UP, "音量+");
        bindControl(R.id.volDownBtn, MirrorProtocol.KEYCODE_VOLUME_DOWN, "音量-");
        bindControl(R.id.ovBack, MirrorProtocol.KEYCODE_BACK, "返回键");
        bindControl(R.id.ovHome, MirrorProtocol.KEYCODE_HOME, "主页键");
        bindControl(R.id.ovRecents, MirrorProtocol.KEYCODE_RECENTS, "多任务键");
        bindControl(R.id.ovVolUp, MirrorProtocol.KEYCODE_VOLUME_UP, "音量+");
        bindControl(R.id.ovVolDown, MirrorProtocol.KEYCODE_VOLUME_DOWN, "音量-");

        findViewById(R.id.ovDisconnect).setOnClickListener(v -> {
            doDisconnect();
            exitFullscreen();
            appendLog("悬浮控制条「断开」：已断开并退出全屏返回主界面");
        });
        findViewById(R.id.ovExitFull).setOnClickListener(v -> {
            exitFullscreen();
            appendLog("已退出全屏，连接保持（如需断开请点「断开」）");
        });

        findViewById(R.id.keyframeBtn).setOnClickListener(v -> {
            if (!session.isActive()) { notConnected(); return; }
            session.sendControl(MirrorProtocol.buildRequestKeyframe());
            session.sendControl(MirrorProtocol.buildResolutionSettings(2, session.getSessionId()));
            appendLog("已发送关键帧/分辨率请求（best-effort，取决于设备固件支持）");
        });

        findViewById(R.id.screenshotBtn).setOnClickListener(v -> {
            if (!session.isActive()) { notConnected(); return; }
            session.sendControl(MirrorProtocol.buildPhoneScreenshot(session.getSessionId()));
            appendLog("已发送 PHONE_SCREENSHOT 指令（结果由手机端回传）");
        });

        privacyBtn.setOnClickListener(v -> {
            if (!session.isActive()) { notConnected(); return; }
            session.togglePrivacy();
            privacyBtn.setText("隐私:" + (session.isPrivacyEnabled() ? "开" : "关"));
        });

        overlayControls.setOnTouchListener((v, ev) -> {
            showOverlay();
            return true; // control bar region is never forwarded as mirror touch
        });
        fullscreenStatus.setOnTouchListener((v, ev) -> true);
        fullscreenContainer.setOnTouchListener(this::onMirrorTouch);
    }

    private void doDisconnect() {
        session.disconnect();
        appendLog("已断开连接并释放解码器");
        videoPlaceholder.setVisibility(View.VISIBLE);
        mirrorInfo.setText("状态：未连接");
        privacyBtn.setText("隐私:关");
    }

    private void bindControl(int id, int keycode, String label) {
        findViewById(id).setOnClickListener(v -> {
            if (!session.isActive()) { notConnected(); return; }
            session.tapKey(keycode);
            appendLog("发送" + label + " (KEYCODE_EVENT keycode=" + keycode + ")");
        });
    }

    private void notConnected() {
        appendLog("提示：尚未连接 vivo 手机，请先输入 IP 并点击「连接」");
        Toast.makeText(this, "尚未连接 vivo 手机", Toast.LENGTH_SHORT).show();
    }

    // ------------------------------------------------------------------
    // Full-screen immersive mirroring + letterbox touch mapping
    // ------------------------------------------------------------------

    private void enterFullscreen(boolean preview) {
        fullscreen = true;
        mainScroll.setVisibility(View.GONE);
        fullscreenContainer.setVisibility(View.VISIBLE);
        applyImmersive(true);
        fullscreenStatus.setText(preview
            ? "全屏预览 · 双击或点击屏幕边缘唤出控制条"
            : "全屏投屏 · 连接中，请看 vivo 手机屏幕点「允许」");
        showOverlay();
        fullscreenContainer.post(this::updateMirrorRect);
    }

    private void exitFullscreen() {
        fullscreen = false;
        hideOverlay();
        fullscreenContainer.setVisibility(View.GONE);
        mainScroll.setVisibility(View.VISIBLE);
        applyImmersive(false);
        updateMirrorRect();
    }

    private void applyImmersive(boolean on) {
        if (android.os.Build.VERSION.SDK_INT >= 30) {
            WindowInsetsController c = getWindow().getInsetsController();
            if (c != null) {
                if (on) {
                    c.hide(WindowInsets.Type.statusBars() | WindowInsets.Type.navigationBars());
                    c.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
                } else {
                    c.show(WindowInsets.Type.statusBars() | WindowInsets.Type.navigationBars());
                }
            }
        } else {
            getWindow().getDecorView().setSystemUiVisibility(on
                ? View.SYSTEM_UI_FLAG_FULLSCREEN | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                    | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                    | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                : 0);
        }
    }

    private void showOverlay() {
        overlayControls.setVisibility(View.VISIBLE);
        fullscreenStatus.setVisibility(View.VISIBLE);
        handler.removeCallbacks(hideOverlayTask);
        handler.postDelayed(hideOverlayTask, 4000L);
    }

    private void hideOverlay() {
        overlayControls.setVisibility(View.GONE);
        fullscreenStatus.setVisibility(View.GONE);
    }

    private void updateMirrorRect() {
        if (fullscreenContainer.getWidth() <= 0 || fullscreenContainer.getHeight() <= 0) return;
        int srcW = session != null && session.getFrameWidth() > 0 ? session.getFrameWidth() : 720;
        int srcH = session != null && session.getFrameHeight() > 0 ? session.getFrameHeight() : 1280;
        int[] r = MirrorDisplay.fitRect(
            fullscreenContainer.getWidth(), fullscreenContainer.getHeight(), srcW, srcH);
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(r[2], r[3], Gravity.TOP | Gravity.LEFT);
        lp.leftMargin = r[0];
        lp.topMargin = r[1];
        mirrorSurface.setLayoutParams(lp);
    }

    @Override public void surfaceCreated(SurfaceHolder holder) {
        Surface s = holder.getSurface();
        if (session != null) session.updateSurface(s);
        fullscreenContainer.post(this::updateMirrorRect);
    }

    @Override public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {
        if (session != null) session.updateSurface(holder.getSurface());
        updateMirrorRect();
    }

    @Override public void surfaceDestroyed(SurfaceHolder holder) {
        if (session != null) session.clearSurface();
        appendLog("Surface 已销毁（旋转/离开全屏），等待重建后恢复解码");
    }

    @Override
    public void onConfigurationChanged(android.content.res.Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        fullscreenContainer.post(this::updateMirrorRect);
        appendLog("屏幕方向变化：" + (newConfig.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE
            ? "横屏" : "竖屏") + "，已重算等比显示矩形");
    }

    @Override
    public void onBackPressed() {
        if (fullscreen) {
            exitFullscreen();
            appendLog("系统返回键：先退出全屏（连接保持）；再按一次退出应用");
            return;
        }
        super.onBackPressed();
    }

    private boolean onMirrorTouch(View v, MotionEvent ev) {
        int action = ev.getActionMasked();
        float x = ev.getX();
        float y = ev.getY();
        int w = v.getWidth();
        int h = v.getHeight();
        boolean edge = y < 72f || y > h - 72f;
        if (action == MotionEvent.ACTION_DOWN) {
            long now = System.currentTimeMillis();
            boolean doubleTap = now - lastTapTimeMs < 320L
                && Math.hypot(x - lastTapX, y - lastTapY) < 40f;
            lastTapTimeMs = now;
            lastTapX = x;
            lastTapY = y;
            if (doubleTap || edge) {
                showOverlay();
                if (!session.isActive() || doubleTap || edge) return true;
            }
            if (!session.isActive()) {
                notConnected();
                return true;
            }
            downTimeMs = now;
            downX = x;
            downY = y;
            int srcW = session.getFrameWidth() > 0 ? session.getFrameWidth() : session.getDeviceWidth();
            int srcH = session.getFrameHeight() > 0 ? session.getFrameHeight() : session.getDeviceHeight();
            double[] rel = MirrorDisplay.toSourceCoords(x, y, w, h, srcW, srcH);
            if (rel == null) {
                appendLog("触摸位于 letterbox 黑边，已忽略");
                return true;
            }
            session.sendTouch(MirrorProtocol.MOUSE_DOWN, rel[0], rel[1]);
        } else if (action == MotionEvent.ACTION_MOVE || action == MotionEvent.ACTION_UP
            || action == MotionEvent.ACTION_CANCEL) {
            if (!session.isActive()) return true;
            int srcW = session.getFrameWidth() > 0 ? session.getFrameWidth() : session.getDeviceWidth();
            int srcH = session.getFrameHeight() > 0 ? session.getFrameHeight() : session.getDeviceHeight();
            double[] rel = MirrorDisplay.toSourceCoords(x, y, w, h, srcW, srcH);
            if (rel == null) return true;
            int protoAction = action == MotionEvent.ACTION_MOVE ? MirrorProtocol.MOUSE_MOVE
                : MirrorProtocol.MOUSE_UP;
            session.sendTouch(protoAction, rel[0], rel[1]);
            if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                long held = System.currentTimeMillis() - downTimeMs;
                float dist = (float) Math.hypot(x - downX, y - downY);
                String kind = dist > 24 ? "滑动" : held >= 500 ? "长按" : "点击";
                appendLog("触摸" + kind + " → (" + Math.round(rel[0] * 100) + "%, "
                    + Math.round(rel[1] * 100) + "%)（已扣除黑边/等比缩放）耗时 " + held + "ms");
            }
        }
        return true;
    }

    // ------------------------------------------------------------------
    // SSDP / diagnostics / log sharing
    // ------------------------------------------------------------------

    private void startDiscovery() {
        if (scanning) {
            appendLog("SSDP 发现正在进行中…");
            return;
        }
        scanning = true;
        discoverBtn.setEnabled(false);
        appendLog("开始 SSDP 发现（UDP 239.255.255.250:2200，NT:vivo_connect，deviceId="
            + session.getPcDeviceId() + "，6 秒）");
        new Thread(() -> {
            List<SsdpProtocol.Device> devices = new ArrayList<>();
            try {
                devices = SsdpDiscovery.scan(this, session.getPcDeviceId(), 6000,
                    line -> runOnUiThread(() -> appendLog(line)));
            } catch (Exception e) {
                runOnUiThread(() -> appendLog("SSDP 发现异常: " + e.getClass().getSimpleName() + ": " + e.getMessage()));
            }
            final List<SsdpProtocol.Device> result = devices;
            runOnUiThread(() -> {
                scanning = false;
                discoverBtn.setEnabled(true);
                deviceList.removeAllViews();
                lastDiscovered.clear();
                lastDiscovered.addAll(result);
                if (result.isEmpty()) {
                    appendLog("未发现 vivo 设备（云手机/无 vivo 设备环境属正常）。请手动输入 vivo 手机局域网 IP。");
                    Toast.makeText(this, "未发现 vivo 设备，请手动输入 IP", Toast.LENGTH_SHORT).show();
                    return;
                }
                for (SsdpProtocol.Device d : result) {
                    TextView row = new TextView(this);
                    row.setText(d.deviceName + " · " + d.ip + " (" + d.deviceType + ")");
                    row.setTextSize(13);
                    row.setTextColor(0xFF111827);
                    row.setPadding(10, 12, 10, 12);
                    row.setBackgroundResource(android.R.drawable.list_selector_background);
                    row.setOnClickListener(v -> {
                        ipInput.setText(d.ip);
                        appendLog("已填入发现的设备 IP: " + d.ip + "，请点「连接」唤醒并授权");
                    });
                    deviceList.addView(row, new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
                }
            });
        }, "vivo-ssdp").start();
    }

    private void startDiagnostics() {
        String ip = ipInput.getText().toString();
        diagnoseBtn.setEnabled(false);
        appendLog("开始连接诊断…");
        new Thread(() -> {
            try {
                ConnectionDiagnostics.run(ip, session.getPcDeviceId(), this::appendLog);
            } catch (Exception e) {
                appendLog("诊断异常: " + e.getClass().getSimpleName() + ": " + e.getMessage());
            }
            runOnUiThread(() -> diagnoseBtn.setEnabled(true));
        }, "vivo-diag").start();
    }

    private void copyLogs() {
        ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        if (cm == null) return;
        cm.setPrimaryClip(ClipData.newPlainText("vivo-connect-log", logBuffer.toString()));
        Toast.makeText(this, "已复制 " + logBuffer.length() + " 字符日志（token 已脱敏）", Toast.LENGTH_SHORT).show();
        appendLog("已复制状态日志到剪贴板，可发给开发者定位问题");
    }

    private void shareLogs() {
        Intent intent = new Intent(Intent.ACTION_SEND);
        intent.setType("text/plain");
        intent.putExtra(Intent.EXTRA_SUBJECT, "vivo-connect-android 连接诊断日志 v" + BuildConfig.VERSION_NAME);
        intent.putExtra(Intent.EXTRA_TEXT, logBuffer.toString());
        try {
            startActivity(Intent.createChooser(intent, "分享连接诊断日志"));
        } catch (Exception e) {
            Toast.makeText(this, "无可用分享应用，请改用「复制日志」", Toast.LENGTH_SHORT).show();
        }
    }

    private void appendLog(String line) {
        runOnUiThread(() -> {
            logBuffer.append(line).append('\n');
            while (logBuffer.length() > 16000) {
                int cut = logBuffer.indexOf("\n");
                if (cut < 0) break;
                logBuffer.delete(0, cut + 1);
            }
            logView.setText(logBuffer.toString());
            logScroll.post(() -> logScroll.fullScroll(ScrollView.FOCUS_DOWN));
        });
    }

    @Override
    protected void onDestroy() {
        handler.removeCallbacks(hideOverlayTask);
        if (session != null) session.disconnect();
        super.onDestroy();
    }
}
