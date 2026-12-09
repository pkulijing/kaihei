package local.meetingroom;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Intent;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Insets;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.ConnectivityManager;
import android.net.LinkAddress;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.Uri;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.InputFilter;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.webkit.CookieManager;
import android.webkit.URLUtil;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;
import com.google.zxing.BarcodeFormat;
import com.google.zxing.WriterException;
import com.google.zxing.common.BitMatrix;
import com.google.zxing.qrcode.QRCodeWriter;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.URL;
import java.net.URLDecoder;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class MainActivity extends Activity {
    private static final String RELEASES_URL = "https://github.com/pkulijing/kaihei/releases";
    private static final int PICK_FILES = 100;
    private static final int SAVE_FILE = 101;
    private static final int SCAN_ROOM = 102;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService roomWorker = Executors.newSingleThreadExecutor();
    private HostedRoom hostedRoom;
    private WebView web;
    private NsdManager nsd;
    private WifiManager wifi;
    private NsdManager.DiscoveryListener discovery;
    private WifiManager.MulticastLock discoveryLock;
    private Runnable discoveryTimeout;
    private ValueCallback<Uri[]> filePicker;
    private Download pendingDownload;
    private boolean pickingDocument;
    private boolean booting;
    private boolean disposed;
    private LinearLayout home;
    private TextView homeStatus;
    private Button createButton;
    private EditText roomNumber;
    private String shortRoomUrl;
    private boolean nightMode;
    private int background;
    private int panelColor;
    private int textColor;
    private int mutedColor;
    private int accentColor;

    @Override
    public void onCreate(Bundle state) {
        super.onCreate(state);
        if (Build.VERSION.SDK_INT >= 30) getWindow().setDecorFitsSystemWindows(false);
        updatePalette(getResources().getConfiguration());
        getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
        nsd = getSystemService(NsdManager.class);
        wifi = getApplicationContext().getSystemService(WifiManager.class);
        File cache = new File(getCacheDir(), "rooms");
        roomWorker.execute(() -> {
            File[] rooms = cache.listFiles();
            if (rooms != null) for (File room : rooms) {
                File[] descendants = room.listFiles();
                if (descendants != null) for (File file : descendants) file.delete();
                room.delete();
            }
        });
        showHome();
    }

    private void showHome() {
        ScrollView scrolling = new ScrollView(this);
        scrolling.setFillViewport(true);
        home = column();
        home.setPadding(dp(22), dp(34), dp(22), dp(20));
        scrolling.addView(home);
        showContent(scrolling);

        add(home, label("开黑", 32, textColor, true), 6);
        add(home, label("同一局域网内互发消息、图片和文件。", 15, mutedColor, false), 28);

        LinearLayout panel = column();
        panel.setPadding(dp(16), dp(18), dp(16), dp(12));
        panel.setBackground(box(panelColor, 18));
        createButton = button("创建房间", true, () -> startHosting(cacheDirectory()));
        add(panel, createButton, 6);
        TextView description = label("开房后会显示电脑可直接输入的网址。", 13, mutedColor, false);
        add(panel, description, 0);
        add(home, panel, 25);

        add(home, label("加入房间", 21, textColor, true), 10);
        EditText number = input("4 位房间号");
        roomNumber = number;
        number.setInputType(InputType.TYPE_CLASS_NUMBER);
        number.setFilters(new InputFilter[] {new InputFilter.LengthFilter(4)});
        add(home, number, 8);
        Button joinButton = button("查找并加入", false, () -> {
            String value = number.getText().toString().trim();
            if (!value.matches("[0-9]{4}")) {
                number.setError("请输入 4 位房间号");
                return;
            }
            discover(value);
        });
        add(home, joinButton, 6);
        add(home, button("扫码加入", false, () -> {
            if (booting) return;
            stopDiscovery();
            startActivityForResult(new Intent(this, ScanActivity.class), SCAN_ROOM);
        }), 6);
        add(home, button("输入房间网址", false, this::promptForAddress), 8);
        homeStatus = label("", 14, mutedColor, false);
        homeStatus.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        add(home, homeStatus, 0);
    }

    private File cacheDirectory() {
        return new File(new File(getCacheDir(), "rooms"), UUID.randomUUID().toString());
    }

    private void startHosting(File directory) {
        if (booting || hostedRoom != null) return;
        stopDiscovery();
        Inet4Address local = lanAddress();
        if (local == null) {
            homeStatus.setText("请先连接 Wi-Fi 或有线局域网（IPv4）。");
            return;
        }
        booting = true;
        createButton.setEnabled(false);
        homeStatus.setText("正在创建房间…");
        String defaultName = Build.MODEL;
        roomWorker.execute(() -> {
            HostedRoom candidate = new HostedRoom(local, directory, path -> getAssets().open("web/" + path));
            try {
                candidate.start();
            } catch (IOException | RuntimeException failure) {
                candidate.close();
                main.post(() -> {
                    if (disposed) return;
                    booting = false;
                    createButton.setEnabled(true);
                    homeStatus.setText("无法开启房间，请确认 Wi-Fi 已连接后重试。");
                });
                return;
            }
            String shortUrl;
            try {
                shortUrl = candidate.advertise(local, wifi);
            } catch (IOException | RuntimeException failure) {
                shortUrl = null;
            }
            final String address = shortUrl;
            main.post(() -> {
                if (disposed) {
                    new Thread(candidate::close, "room-close").start();
                    return;
                }
                booting = false;
                hostedRoom = candidate;
                displayRoom(candidate.ipUrl(), defaultName, address);
            });
        });
    }

    private Inet4Address lanAddress() {
        ConnectivityManager manager = getSystemService(ConnectivityManager.class);
        for (Network network : manager.getAllNetworks()) {
            NetworkCapabilities capabilities = manager.getNetworkCapabilities(network);
            if (capabilities == null || (!capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
                    && !capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET))) continue;
            LinkProperties link = manager.getLinkProperties(network);
            if (link == null) continue;
            for (LinkAddress info : link.getLinkAddresses()) {
                InetAddress address = info.getAddress();
                if (address instanceof Inet4Address && !address.isLinkLocalAddress()) return (Inet4Address) address;
            }
        }
        return null;
    }

    private void discover(String number) {
        if (booting) return;
        stopDiscovery();
        if (lanAddress() == null) {
            homeStatus.setText("请先连接房主所在的局域网。");
            return;
        }
        homeStatus.setText("正在查找房间…");
        if (Build.VERSION.SDK_INT < 34) {
            discoveryLock = wifi.createMulticastLock("meeting-room-join");
            discoveryLock.setReferenceCounted(false);
            discoveryLock.acquire();
        }
        NsdManager.DiscoveryListener listener = new RoomDiscovery(number);
        discovery = listener;
        discoveryTimeout = () -> {
            stopDiscovery();
            homeStatus.setText("没有找到这个房间。检查房间号和 Wi-Fi，或扫码加入。");
        };
        main.postDelayed(discoveryTimeout, 10_000);
        try {
            nsd.discoverServices(HostedRoom.SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, listener);
        } catch (RuntimeException e) {
            discoveryTimeout.run();
        }
    }

    private void stopDiscovery() {
        if (discoveryTimeout != null) {
            main.removeCallbacks(discoveryTimeout);
            discoveryTimeout = null;
        }
        NsdManager.DiscoveryListener listener = discovery;
        discovery = null;
        if (listener != null) {
            try {
                nsd.stopServiceDiscovery(listener);
            } catch (IllegalArgumentException ignored) {
                // The discovery callback may already have ended this request.
            }
        }
        if (discoveryLock != null) {
            if (discoveryLock.isHeld()) discoveryLock.release();
            discoveryLock = null;
        }
    }

    private void promptForAddress() {
        if (booting) return;
        stopDiscovery();
        EditText address = input("http://room1234.local:8888");
        address.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        AlertDialog dialog = new AlertDialog.Builder(this).setTitle("房间网址").setView(address)
                .setPositiveButton("打开", null).setNegativeButton("取消", null).create();
        dialog.setOnShowListener(ignored -> dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            String value = address.getText().toString().trim();
            if (!value.contains("://")) value = "http://" + value;
            String origin = roomOrigin(Uri.parse(value));
            if (origin == null) {
                address.setError("请使用房主显示的局域网网址");
                return;
            }
            dialog.dismiss();
            displayRoom(origin, Build.MODEL, null);
        }));
        dialog.show();
    }

    private void displayRoom(String base, String name, String shortUrl) {
        shortRoomUrl = shortUrl;
        LinearLayout layout = column();
        if (hostedRoom != null) {
            getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            showHostDetails(layout, base, shortUrl);
        } else {
            add(layout, button("返回房间列表", false, this::exitRoom), 0);
        }

        web = new WebView(this);
        WebSettings settings = web.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setAllowFileAccess(false);
        settings.setAllowContentAccess(false);
        settings.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);
        web.setBackgroundColor(background);
        web.setWebViewClient(new WebViewClient() {
            @Override
            public void onPageFinished(WebView view, String url) {
                if (view == web) syncWebTheme();
            }

            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                Uri url = request.getUrl();
                if (sameOrigin(base, url)) return false;
                if (request.isForMainFrame() && request.hasGesture() && RELEASES_URL.equals(url.toString())) {
                    try {
                        startActivity(new Intent(Intent.ACTION_VIEW, url));
                    } catch (ActivityNotFoundException unavailable) {
                        Toast.makeText(MainActivity.this, "未找到可以打开下载页的浏览器", Toast.LENGTH_SHORT).show();
                    }
                }
                return true;
            }

            @Override
            public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
                if (sameOrigin(base, request.getUrl())) return null;
                return new WebResourceResponse("text/plain", "UTF-8", null);
            }
        });
        web.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onShowFileChooser(WebView view, ValueCallback<Uri[]> callback, FileChooserParams params) {
                return chooseFiles(callback, params.getMode() == FileChooserParams.MODE_OPEN_MULTIPLE);
            }
        });
        CookieManager.getInstance().setAcceptThirdPartyCookies(web, false);
        web.setDownloadListener((url, agent, disposition, type, length) -> {
            Uri target = Uri.parse(url);
            if (sameOrigin(base, target) && target.getPath() != null
                    && target.getPath().matches("/api/files/[a-f0-9-]{36}")) {
                requestSave(url, disposition, type);
            }
        });

        layout.addView(web, new LinearLayout.LayoutParams(-1, 0, 1));
        showContent(layout);
        String limitedName = name.substring(0, Math.min(32, name.length()));
        web.loadUrl(base + "/#name=" + Uri.encode(limitedName));
    }

    private void showHostDetails(LinearLayout layout, String base, String shortUrl) {
        LinearLayout info = column();
        info.setPadding(dp(16), dp(10), dp(16), dp(7));
        info.setBackgroundColor(panelColor);
        add(info, label("在电脑浏览器的地址栏输入", 13, mutedColor, false), 5);
        TextView address = label(shortUrl == null ? base : shortUrl, 17, accentColor, true);
        address.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        address.setTextIsSelectable(true);
        add(info, address, 4);
        if (shortUrl != null) {
            TextView roomNumber = label("房间号  " + hostedRoom.number, 16, textColor, true);
            roomNumber.setTextIsSelectable(true);
            add(info, roomNumber, 4);
            TextView fallback = label("IP 备用地址  " + base, 12, mutedColor, false);
            fallback.setTextIsSelectable(true);
            add(info, fallback, 2);
        } else {
            add(info, label("短网址不可用，请使用上面的 IP 地址。", 12, mutedColor, false), 2);
        }
        LinearLayout actions = new LinearLayout(this);
        actions.setGravity(Gravity.END);
        actions.addView(button("复制网址", false, () -> {
            ClipboardManager clipboard = getSystemService(ClipboardManager.class);
            clipboard.setPrimaryClip(ClipData.newPlainText("房间网址", shortUrl == null ? base : shortUrl));
        }));
        actions.addView(button("显示二维码", false, () -> showQr(base)));
        actions.addView(button("关闭房间", false, this::confirmClose));
        info.addView(actions);
        layout.addView(info, 0);
    }

    private void showQr(String base) {
        int size = dp(208);
        try {
            BitMatrix qr = new QRCodeWriter().encode(base + "/", BarcodeFormat.QR_CODE, size, size);
            int[] pixels = new int[size * size];
            for (int y = 0; y < size; y++) {
                for (int x = 0; x < size; x++) pixels[y * size + x] = qr.get(x, y) ? Color.BLACK : Color.WHITE;
            }
            ImageView image = new ImageView(this);
            image.setImageBitmap(Bitmap.createBitmap(pixels, size, size, Bitmap.Config.ARGB_8888));
            image.setContentDescription("房间二维码");
            LinearLayout content = column();
            content.setGravity(Gravity.CENTER);
            content.setPadding(dp(12), dp(16), dp(12), dp(10));
            content.addView(image, new LinearLayout.LayoutParams(size, size));
            TextView instruction = label("用安卓 App「扫码加入」，或用手机相机打开。", 13, mutedColor, false);
            instruction.setGravity(Gravity.CENTER);
            add(content, instruction, 0);
            new AlertDialog.Builder(this).setTitle("扫码加入房间").setView(content)
                    .setPositiveButton("完成", null).show();
        } catch (WriterException failure) {
            Toast.makeText(this, "二维码生成失败，可以使用房间网址。", Toast.LENGTH_SHORT).show();
        }
    }

    static String roomOrigin(Uri uri) {
        String host = uri.getHost();
        if (!"http".equals(uri.getScheme()) || host == null || uri.getUserInfo() != null
                || !host.matches("(?i)(room[0-9]{4}\\.local|[0-9]{1,3}(\\.[0-9]{1,3}){3})")
                || (uri.getPort() != -1 && uri.getPort() != RoomServer.PORT)
                || uri.getQuery() != null || uri.getFragment() != null
                || (uri.getPath() != null && !uri.getPath().isEmpty() && !"/".equals(uri.getPath()))) return null;
        return HostedRoom.url(host);
    }

    private static boolean sameOrigin(String base, Uri candidate) {
        Uri expected = Uri.parse(base);
        return "http".equals(candidate.getScheme()) && candidate.getUserInfo() == null
                && expected.getHost().equalsIgnoreCase(candidate.getHost()) && expected.getPort() == candidate.getPort();
    }

    private boolean chooseFiles(ValueCallback<Uri[]> callback, boolean multiple) {
        if (filePicker != null) filePicker.onReceiveValue(null);
        filePicker = callback;
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT).setType("*/*").addCategory(Intent.CATEGORY_OPENABLE);
        intent.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, multiple);
        try {
            pickingDocument = true;
            startActivityForResult(intent, PICK_FILES);
        } catch (RuntimeException e) {
            pickingDocument = false;
            filePicker = null;
            callback.onReceiveValue(null);
        }
        return true;
    }

    private void requestSave(String url, String disposition, String type) {
        if (pendingDownload != null) return;
        String filename = URLUtil.guessFileName(url, disposition, type);
        if (disposition != null && disposition.contains("filename*=UTF-8''")) {
            try {
                filename = URLDecoder.decode(disposition.split("filename\\*=UTF-8''", 2)[1], "UTF-8");
            } catch (IOException | IllegalArgumentException ignored) {
                // Retain Android's suggested filename if the header cannot be decoded.
            }
        }
        pendingDownload = new Download(url, CookieManager.getInstance().getCookie(url));
        Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT).setType("application/octet-stream")
                .addCategory(Intent.CATEGORY_OPENABLE).putExtra(Intent.EXTRA_TITLE, filename);
        try {
            pickingDocument = true;
            startActivityForResult(intent, SAVE_FILE);
        } catch (RuntimeException e) {
            pickingDocument = false;
            pendingDownload = null;
            Toast.makeText(this, "无法打开系统文件选择器", Toast.LENGTH_SHORT).show();
        }
    }

    @Override
    protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (request == SCAN_ROOM && result == RESULT_OK && data != null && data.getData() != null) {
            Uri invitation = data.getData();
            String origin = roomOrigin(invitation);
            if (origin != null) displayRoom(origin, Build.MODEL, null);
        }
        if (request == PICK_FILES && filePicker != null) {
            pickingDocument = false;
            ValueCallback<Uri[]> callback = filePicker;
            filePicker = null;
            Uri[] files = WebChromeClient.FileChooserParams.parseResult(result, data);
            if (files != null) for (Uri file : files) {
                if (!"content".equals(file.getScheme())) {
                    files = null;
                    break;
                }
            }
            callback.onReceiveValue(files);
        }
        if (request == SAVE_FILE) {
            pickingDocument = false;
            Download task = pendingDownload;
            pendingDownload = null;
            if (result == RESULT_OK && data != null && data.getData() != null && task != null) {
                Uri destination = data.getData();
                new Thread(() -> save(task, destination), "room-download").start();
            }
        }
    }

    private void save(Download task, Uri destination) {
        HttpURLConnection connection = null;
        String status;
        try {
            connection = (HttpURLConnection) new URL(task.url).openConnection();
            connection.setConnectTimeout(8000);
            connection.setReadTimeout(15_000);
            connection.setInstanceFollowRedirects(false);
            if (task.cookie != null) connection.setRequestProperty("Cookie", task.cookie);
            if (connection.getResponseCode() != 200) throw new IOException("HTTP response");
            long expected = connection.getContentLengthLong();
            long received = 0;
            try (InputStream input = connection.getInputStream();
                    OutputStream output = getContentResolver().openOutputStream(destination)) {
                if (output == null) throw new IOException("No destination");
                byte[] buffer = new byte[32 * 1024];
                int count;
                while ((count = input.read(buffer)) != -1) {
                    output.write(buffer, 0, count);
                    received += count;
                }
            }
            if (expected >= 0 && expected != received) throw new IOException("Incomplete download");
            status = "文件已保存";
        } catch (IOException | SecurityException e) {
            try {
                android.provider.DocumentsContract.deleteDocument(getContentResolver(), destination);
            } catch (IOException | RuntimeException ignored) {
                // The selected provider may not permit deleting incomplete documents.
            }
            status = "保存失败，请检查房间连接后重试";
        } finally {
            if (connection != null) connection.disconnect();
        }
        final String message = status;
        runOnUiThread(() -> {
            if (!disposed) Toast.makeText(this, message, Toast.LENGTH_LONG).show();
        });
    }

    private void confirmClose() {
        new AlertDialog.Builder(this).setTitle("关闭房间？")
                .setMessage("所有人会断开，房间内的临时文件将被清除。")
                .setNegativeButton("取消", null).setPositiveButton("关闭房间", (dialog, which) -> exitRoom()).show();
    }

    private void exitRoom() {
        releaseRoom();
        showHome();
    }

    private void releaseRoom() {
        if (filePicker != null) {
            filePicker.onReceiveValue(null);
            filePicker = null;
        }
        pendingDownload = null;
        pickingDocument = false;
        if (web != null) {
            web.stopLoading();
            if (web.getParent() instanceof LinearLayout) ((LinearLayout) web.getParent()).removeView(web);
            web.destroy();
            web = null;
        }
        if (hostedRoom != null) {
            HostedRoom room = hostedRoom;
            hostedRoom = null;
            roomWorker.execute(room::close);
        }
        getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
    }

    @Override
    public void onBackPressed() {
        if (booting) return;
        if (hostedRoom != null) confirmClose();
        else if (web != null) exitRoom();
        else if (discovery != null) {
            stopDiscovery();
            homeStatus.setText("");
        } else super.onBackPressed();
    }

    @Override
    protected void onStop() {
        super.onStop();
        stopDiscovery();
        if (!pickingDocument && web != null) web.onPause();
    }

    @Override
    protected void onStart() {
        super.onStart();
        if (web != null) web.onResume();
    }

    @Override
    protected void onDestroy() {
        disposed = true;
        stopDiscovery();
        releaseRoom();
        roomWorker.shutdown();
        super.onDestroy();
    }

    private LinearLayout column() {
        LinearLayout view = new LinearLayout(this);
        view.setOrientation(LinearLayout.VERTICAL);
        return view;
    }

    private void showContent(View root) {
        root.setBackgroundColor(background);
        if (Build.VERSION.SDK_INT >= 30) {
            root.setOnApplyWindowInsetsListener((view, insets) -> {
                Insets area = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout()
                        | WindowInsets.Type.ime());
                view.setPadding(area.left, area.top, area.right, area.bottom);
                return insets;
            });
        }
        setContentView(root);
        root.requestApplyInsets();
    }

    private void add(LinearLayout parent, View view, int margin) {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-1, -2);
        params.bottomMargin = dp(margin);
        parent.addView(view, params);
    }

    private TextView label(String text, int size, int color, boolean bold) {
        TextView view = new TextView(this);
        view.setText(text);
        view.setTextSize(size);
        view.setTextColor(color);
        if (bold) view.setTypeface(null, Typeface.BOLD);
        return view;
    }

    private EditText input(String hint) {
        EditText view = new EditText(this);
        view.setSingleLine();
        view.setTextColor(textColor);
        view.setHintTextColor(mutedColor);
        view.setTextSize(16);
        view.setHint(hint);
        view.setPadding(dp(12), dp(12), dp(12), dp(12));
        view.setBackground(box(panelColor, 10));
        return view;
    }

    private Button button(String title, boolean primary, Runnable onClick) {
        Button button = new Button(this);
        button.setText(title);
        button.setAllCaps(false);
        button.setTextColor(primary ? (nightMode ? Color.BLACK : Color.WHITE) : textColor);
        button.setBackgroundTintList(ColorStateList.valueOf(primary ? accentColor : panelColor));
        button.setOnClickListener(v -> onClick.run());
        return button;
    }

    private GradientDrawable box(int color, int radius) {
        GradientDrawable drawable = new GradientDrawable();
        drawable.setColor(color);
        drawable.setCornerRadius(dp(radius));
        return drawable;
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    @Override
    public void onConfigurationChanged(Configuration config) {
        super.onConfigurationChanged(config);
        boolean previous = nightMode;
        updatePalette(config);
        if (previous == nightMode) return;
        if (web == null) {
            String number = roomNumber.getText().toString();
            CharSequence status = homeStatus.getText();
            showHome();
            roomNumber.setText(number);
            homeStatus.setText(status);
            createButton.setEnabled(!booting);
        } else if (web.getParent() instanceof LinearLayout) {
            LinearLayout layout = (LinearLayout) web.getParent();
            layout.setBackgroundColor(background);
            if (hostedRoom != null) {
                layout.removeViewAt(0);
                showHostDetails(layout, hostedRoom.ipUrl(), shortRoomUrl);
            } else {
                View back = layout.getChildAt(0);
                back.setBackgroundTintList(ColorStateList.valueOf(panelColor));
                ((Button) back).setTextColor(textColor);
            }
            web.setBackgroundColor(background);
            syncWebTheme();
        }
    }

    private void updatePalette(Configuration config) {
        nightMode = (config.uiMode & Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES;
        background = nightMode ? 0xff101012 : 0xfff4f4f6;
        panelColor = nightMode ? 0xff242428 : Color.WHITE;
        textColor = nightMode ? 0xfff2f2f4 : 0xff17171b;
        mutedColor = nightMode ? 0xffafafb8 : 0xff606067;
        accentColor = nightMode ? 0xffefeff1 : 0xff1c1c20;
        getWindow().setStatusBarColor(background);
        getWindow().setNavigationBarColor(background);
        View decor = getWindow().getDecorView();
        if (Build.VERSION.SDK_INT >= 30) {
            int mask = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                    | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
            WindowInsetsController controller = decor.getWindowInsetsController();
            if (controller != null) controller.setSystemBarsAppearance(nightMode ? 0 : mask, mask);
        } else {
            int mask = View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR | View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
            int flags = decor.getSystemUiVisibility();
            decor.setSystemUiVisibility(nightMode ? flags & ~mask : flags | mask);
        }
    }

    private void syncWebTheme() {
        web.evaluateJavascript("document.documentElement.style.colorScheme = '"
                + (nightMode ? "dark" : "light") + "'", null);
    }

    private static final class Download {
        final String url;
        final String cookie;

        Download(String url, String cookie) {
            this.url = url;
            this.cookie = cookie;
        }
    }

    private final class RoomDiscovery implements NsdManager.DiscoveryListener {
        private final String expected;
        private boolean resolving;

        RoomDiscovery(String number) {
            this.expected = "Room-" + number;
        }

        @Override public void onDiscoveryStarted(String type) {}
        @Override public void onDiscoveryStopped(String type) {}
        @Override public void onServiceLost(NsdServiceInfo service) {}
        @Override public void onStopDiscoveryFailed(String type, int error) {}

        @Override
        public void onStartDiscoveryFailed(String type, int error) {
            runOnUiThread(() -> {
                if (discovery != this) return;
                discovery = null;
                stopDiscovery();
                homeStatus.setText("无法启动房间发现，可以扫码或输入房主显示的网址。");
            });
        }

        @Override
        public void onServiceFound(NsdServiceInfo service) {
            runOnUiThread(() -> {
                if (discovery != this || resolving || !expected.equals(service.getServiceName())) return;
                resolve(service);
            });
        }

        @SuppressWarnings("deprecation")
        private void resolve(NsdServiceInfo service) {
            resolving = true;
            nsd.resolveService(service, new NsdManager.ResolveListener() {
                @Override public void onResolveFailed(NsdServiceInfo room, int error) {
                    runOnUiThread(() -> resolving = false);
                }

                @Override public void onServiceResolved(NsdServiceInfo room) {
                    runOnUiThread(() -> {
                        if (discovery != RoomDiscovery.this || disposed) return;
                        resolving = false;
                        InetAddress host = room.getHost();
                        if (!(host instanceof Inet4Address) || room.getPort() != RoomServer.PORT) return;
                        stopDiscovery();
                        displayRoom(HostedRoom.url(host.getHostAddress()), Build.MODEL, null);
                    });
                }
            });
        }

    }
}
