package kr.visitor.kiosk;

import android.app.Activity;
import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.net.Uri;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import android.net.wifi.WifiManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.net.InetAddress;

/**
 * 방문자용 화면(/purpose)만 전체화면으로 보여 주는 앱.
 * - 서버(_qrserver._tcp)를 같은 Wi-Fi에서 자동으로 찾아 IP 주소로 접속한다 (안드로이드가 .local 주소를 못 여는 문제 회피)
 * - 연결할 리더기는 화면 오른쪽 위 '연결된 기기'를 눌러 고른다 (웹 화면 기능). 고른 리더기는 앱이 기억한다
 * - 설정 화면: 왼쪽 아래 모서리를 5번 연속으로 누른다
 */
public class MainActivity extends Activity {
    private static final int DEFAULT_PORT = 8000;

    private final Handler ui = new Handler(Looper.getMainLooper());
    private SharedPreferences prefs;

    private WebView web;
    private FrameLayout panel;
    private TextView status;
    private EditText input;
    private Button btnClose;

    private boolean pageOk = false;
    private boolean pageFailed = false;

    private NsdManager nsd;
    private NsdManager.DiscoveryListener discovery;
    private WifiManager.MulticastLock multicastLock;
    private boolean discovering = false;
    private boolean resolving = false;

    private int cornerTaps = 0;
    private long lastCornerTap = 0;

    private final Runnable discoveryTimeout = () -> finishDiscovery(
            "서버를 찾지 못했습니다. 같은 Wi-Fi에 연결돼 있는지 확인하거나 서버 주소를 직접 입력해 주세요.");

    private final Runnable retry = new Runnable() {
        @Override
        public void run() {
            if (panel.getVisibility() == View.VISIBLE && !pageOk) {
                if (prefs.getString("base", null) != null) {
                    loadServer();
                } else if (!discovering) {
                    startDiscovery();
                }
            }
            ui.postDelayed(this, 10000);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        prefs = getSharedPreferences("kiosk", MODE_PRIVATE);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.WHITE);

        web = new WebView(this);
        setupWebView();
        root.addView(web, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // 설정 화면을 여는 숨은 모서리 (왼쪽 아래, 5번 연속 누르기)
        View corner = new View(this);
        corner.setOnClickListener(v -> {
            long now = SystemClock.uptimeMillis();
            if (now - lastCornerTap > 1500) cornerTaps = 0;
            lastCornerTap = now;
            if (++cornerTaps >= 5) {
                cornerTaps = 0;
                input.setText(prefs.getString("base", ""));
                showPanel("서버 연결 설정", pageOk);
            }
        });
        root.addView(corner, new FrameLayout.LayoutParams(dp(96), dp(96), Gravity.BOTTOM | Gravity.START));

        buildPanel();
        root.addView(panel, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        setContentView(root);

        if (prefs.getString("base", null) == null) {
            showPanel("서버를 찾는 중입니다…", false);
            startDiscovery();
        } else {
            panel.setVisibility(View.GONE);
            loadServer();
        }
        ui.postDelayed(retry, 10000);
    }

    private void setupWebView() {
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setCacheMode(WebSettings.LOAD_NO_CACHE);   // 서버 화면을 고치면 바로 반영되도록
        s.setSupportZoom(false);
        web.setOverScrollMode(View.OVER_SCROLL_NEVER);
        web.setLongClickable(false);
        web.setOnLongClickListener(v -> true);
        web.setHapticFeedbackEnabled(false);

        web.setWebViewClient(new WebViewClient() {
            @Override
            public void onPageStarted(WebView view, String url, android.graphics.Bitmap favicon) {
                pageFailed = false;
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                if (pageFailed || url == null || !url.startsWith("http")) return;
                Uri u = Uri.parse(url);
                if ("/purpose".equals(u.getPath())) {
                    // 화면에서 고른 리더기(?device=ID)를 기억한다
                    String d = u.getQueryParameter("device");
                    prefs.edit().putString("device", d == null ? "" : d).apply();
                }
                pageOk = true;
                panel.setVisibility(View.GONE);
            }

            @Override
            public void onReceivedError(WebView view, WebResourceRequest request, WebResourceError error) {
                if (request.isForMainFrame()) {
                    pageFailed = true;
                    pageOk = false;
                    showPanel("서버에 연결할 수 없습니다. 서버를 다시 찾는 중입니다… (" + error.getDescription() + ")", false);
                    startDiscovery();
                }
            }

            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                String base = prefs.getString("base", null);
                if (base == null) return false;
                String host = Uri.parse(base).getHost();
                return host == null || !host.equals(request.getUrl().getHost());   // 서버 밖 주소는 열지 않는다
            }
        });
    }

    private void buildPanel() {
        panel = new FrameLayout(this);
        panel.setBackgroundColor(Color.WHITE);
        panel.setClickable(true);   // 뒤의 웹 화면으로 터치가 새지 않게
        int w = getResources().getDisplayMetrics().widthPixels;
        int side = Math.max(dp(24), (w - dp(460)) / 2);
        panel.setPadding(side, dp(24), side, dp(24));

        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        panel.addView(card, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER));

        TextView title = new TextView(this);
        title.setText("방문자 화면 연결");
        title.setTextSize(24);
        title.setTextColor(Color.parseColor("#0F172A"));
        card.addView(title);

        status = new TextView(this);
        status.setTextSize(16);
        status.setTextColor(Color.parseColor("#475569"));
        status.setPadding(0, dp(12), 0, dp(16));
        card.addView(status);

        input = new EditText(this);
        input.setHint("서버 주소 (예: 192.168.0.10:8000)");
        input.setSingleLine(true);
        input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        card.addView(input);

        card.addView(button("연결", v -> {
            String base = normalize(input.getText().toString());
            if (base == null) {
                status.setText("주소를 확인해 주세요. 예: 192.168.0.10:8000");
                return;
            }
            prefs.edit().putString("base", base).apply();
            status.setText("연결 중… " + base);
            loadServer();
        }));
        card.addView(button("서버 자동으로 찾기", v -> {
            status.setText("서버를 찾는 중입니다…");
            startDiscovery();
        }));
        card.addView(button("고른 리더기 초기화", v -> {
            prefs.edit().remove("device").apply();
            status.setText("고른 리더기를 초기화했습니다.");
            if (prefs.getString("base", null) != null) loadServer();
        }));
        btnClose = button("닫기", v -> panel.setVisibility(View.GONE));
        card.addView(btnClose);
    }

    private Button button(String text, View.OnClickListener l) {
        Button b = new Button(this);
        b.setText(text);
        b.setOnClickListener(l);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(52));
        lp.topMargin = dp(8);
        b.setLayoutParams(lp);
        return b;
    }

    private void showPanel(String message, boolean allowClose) {
        status.setText(message);
        btnClose.setVisibility(allowClose ? View.VISIBLE : View.GONE);
        panel.setVisibility(View.VISIBLE);
    }

    private void loadServer() {
        String base = prefs.getString("base", null);
        if (base == null) return;
        String dev = prefs.getString("device", "");
        String url = base + "/purpose" + (dev.isEmpty() ? "" : "?device=" + Uri.encode(dev));
        web.loadUrl(url);
    }

    /** "192.168.0.10:8000", "qr-server.local", "http://…" 어느 형태든 http://호스트:포트 로 정리 */
    private static String normalize(String s) {
        s = s == null ? "" : s.trim();
        if (s.isEmpty()) return null;
        if (!s.contains("://")) s = "http://" + s;
        Uri u = Uri.parse(s);
        String host = u.getHost();
        if (host == null || host.isEmpty()) return null;
        int port = u.getPort();
        if (port == -1) port = DEFAULT_PORT;
        return u.getScheme() + "://" + host + ":" + port;
    }

    // ---------- 서버 자동 찾기 (mDNS) ----------

    private void startDiscovery() {
        if (discovering) return;
        try {
            nsd = (NsdManager) getSystemService(Context.NSD_SERVICE);
            WifiManager wm = (WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
            if (wm != null) {
                multicastLock = wm.createMulticastLock("kiosk-nsd");
                multicastLock.setReferenceCounted(false);
                multicastLock.acquire();
            }
        } catch (Exception ignored) {
        }
        if (nsd == null) {
            status.setText("이 기기에서는 자동 찾기를 쓸 수 없습니다. 서버 주소를 직접 입력해 주세요.");
            return;
        }
        discovering = true;
        resolving = false;
        discovery = new NsdManager.DiscoveryListener() {
            @Override public void onStartDiscoveryFailed(String type, int code) {
                ui.post(() -> finishDiscovery("자동 찾기를 시작하지 못했습니다. 서버 주소를 직접 입력해 주세요."));
            }
            @Override public void onStopDiscoveryFailed(String type, int code) { }
            @Override public void onDiscoveryStarted(String type) { }
            @Override public void onDiscoveryStopped(String type) { }
            @Override public void onServiceLost(NsdServiceInfo info) { }

            @Override
            public void onServiceFound(NsdServiceInfo found) {
                String type = found.getServiceType();
                if (resolving || type == null || !type.contains("_qrserver")) return;
                resolving = true;
                try {
                    nsd.resolveService(found, new NsdManager.ResolveListener() {
                        @Override public void onResolveFailed(NsdServiceInfo info, int code) { resolving = false; }

                        @Override
                        public void onServiceResolved(NsdServiceInfo info) {
                            InetAddress host = info.getHost();
                            String addr = host == null ? null : host.getHostAddress();
                            if (addr == null || addr.contains(":")) {   // IPv4 주소만 사용
                                resolving = false;
                                return;
                            }
                            final String base = "http://" + addr + ":" + info.getPort();
                            ui.post(() -> onServerFound(base));
                        }
                    });
                } catch (Exception e) {
                    resolving = false;
                }
            }
        };
        try {
            nsd.discoverServices("_qrserver._tcp", NsdManager.PROTOCOL_DNS_SD, discovery);
        } catch (Exception e) {
            finishDiscovery("자동 찾기를 시작하지 못했습니다. 서버 주소를 직접 입력해 주세요.");
            return;
        }
        ui.postDelayed(discoveryTimeout, 20000);
    }

    private void stopDiscovery() {
        ui.removeCallbacks(discoveryTimeout);
        if (discovering && nsd != null && discovery != null) {
            try { nsd.stopServiceDiscovery(discovery); } catch (Exception ignored) { }
        }
        discovering = false;
        resolving = false;
        try {
            if (multicastLock != null && multicastLock.isHeld()) multicastLock.release();
        } catch (Exception ignored) { }
    }

    private void finishDiscovery(String message) {
        stopDiscovery();
        if (!pageOk) status.setText(message);
    }

    private void onServerFound(String base) {
        if (!discovering) return;
        stopDiscovery();
        prefs.edit().putString("base", base).apply();
        input.setText(base);
        status.setText("서버를 찾았습니다: " + base);
        loadServer();
    }

    // ---------- 기타 ----------

    private int dp(int v) {
        return (int) (v * getResources().getDisplayMetrics().density + 0.5f);
    }

    @Override
    @SuppressWarnings("deprecation")
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) {
            getWindow().getDecorView().setSystemUiVisibility(
                    View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                            | View.SYSTEM_UI_FLAG_FULLSCREEN
                            | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                            | View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                            | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                            | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION);
        }
    }

    @Override
    @SuppressWarnings("deprecation")
    public void onBackPressed() {
        // 방문자가 앱을 빠져나가지 못하게 뒤로 가기는 무시한다
    }

    @Override
    protected void onDestroy() {
        ui.removeCallbacksAndMessages(null);
        stopDiscovery();
        if (web != null) web.destroy();
        super.onDestroy();
    }
}
