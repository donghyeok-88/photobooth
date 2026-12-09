package com.dongy.photobooth;

import android.Manifest;
import android.app.Activity;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.hardware.usb.UsbConstants;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbDeviceConnection;
import android.hardware.usb.UsbEndpoint;
import android.hardware.usb.UsbInterface;
import android.hardware.usb.UsbManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.provider.MediaStore;
import android.util.Base64;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.webkit.JavascriptInterface;
import android.webkit.PermissionRequest;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import androidx.webkit.WebViewAssetLoader;

import org.json.JSONObject;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;

/**
 * 매장용 포토부스 키오스크 "페이퍼컷".
 * 화면은 assets/index.html(웹)로 그리고, 카메라 권한·프린터 전송·화면 고정 같은
 * 기기 기능은 이 액티비티가 window.Android 로 제공한다.
 */
public class MainActivity extends Activity {

    private static final String HOST = "appassets.androidplatform.net";
    private static final String ACTION_USB_PERMISSION = "com.dongy.photobooth.USB_PERMISSION";
    private static final int REQ_CAMERA = 10;
    private static final int REQ_FILE = 11;
    private ValueCallback<Uri[]> pendingFile;

    private WebView web;
    private PermissionRequest pendingWebPermission;

    // USB 권한을 기다리는 동안 보관하는 출력 작업
    private int pendingUsbId = -1;
    private byte[] pendingUsbData;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        web = new WebView(this);
        web.setBackgroundColor(0xFF000000);
        setContentView(web);

        // 키보드가 올라오면 그만큼 아래 여백 주기 (관리자 설정 입력용)
        web.setOnApplyWindowInsetsListener((v, insets) -> {
            if (Build.VERSION.SDK_INT >= 30) {
                android.graphics.Insets ime = insets.getInsets(WindowInsets.Type.ime());
                v.setPadding(0, 0, 0, ime.bottom);
            }
            return insets;
        });

        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setMediaPlaybackRequiresUserGesture(false);
        s.setAllowFileAccess(false);

        final WebViewAssetLoader loader = new WebViewAssetLoader.Builder()
                .addPathHandler("/assets/", new WebViewAssetLoader.AssetsPathHandler(this))
                .build();

        web.setWebViewClient(new WebViewClient() {
            @Override
            public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
                return loader.shouldInterceptRequest(request.getUrl());
            }

            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                // 키오스크에서는 다른 사이트로 나가지 않음
                return !HOST.equals(request.getUrl().getHost());
            }
        });

        web.setWebChromeClient(new WebChromeClient() {
            // 관리자 메뉴에서 로고·내 프레임 이미지 고르기
            @Override
            public boolean onShowFileChooser(WebView view, ValueCallback<Uri[]> callback, FileChooserParams params) {
                if (pendingFile != null) pendingFile.onReceiveValue(null);
                pendingFile = callback;
                Intent i = new Intent(Intent.ACTION_GET_CONTENT);
                i.addCategory(Intent.CATEGORY_OPENABLE);
                i.setType("image/*");
                try {
                    startActivityForResult(Intent.createChooser(i, "이미지 선택"), REQ_FILE);
                    return true;
                } catch (Exception e) {
                    pendingFile = null;
                    return false;
                }
            }

            @Override
            public void onPermissionRequest(final PermissionRequest request) {
                runOnUiThread(() -> {
                    boolean wantsCamera = false;
                    for (String r : request.getResources()) {
                        if (PermissionRequest.RESOURCE_VIDEO_CAPTURE.equals(r)) wantsCamera = true;
                    }
                    if (!wantsCamera) { request.deny(); return; }
                    if (hasCameraPermission()) {
                        request.grant(new String[]{PermissionRequest.RESOURCE_VIDEO_CAPTURE});
                    } else {
                        pendingWebPermission = request;
                        requestPermissions(new String[]{Manifest.permission.CAMERA}, REQ_CAMERA);
                    }
                });
            }
        });

        web.addJavascriptInterface(new Bridge(), "Android");

        IntentFilter f = new IntentFilter(ACTION_USB_PERMISSION);
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(usbReceiver, f, Context.RECEIVER_NOT_EXPORTED);
        } else {
            registerReceiver(usbReceiver, f);
        }

        if (!hasCameraPermission()) {
            requestPermissions(new String[]{Manifest.permission.CAMERA}, REQ_CAMERA);
        }

        web.loadUrl("https://" + HOST + "/assets/index.html");
        hideSystemBars();
    }

    private boolean hasCameraPermission() {
        return checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED;
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != REQ_FILE || pendingFile == null) return;
        Uri[] result = null;
        if (resultCode == RESULT_OK && data != null && data.getData() != null) result = new Uri[]{data.getData()};
        pendingFile.onReceiveValue(result);
        pendingFile = null;
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode != REQ_CAMERA) return;
        boolean ok = grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED;
        if (pendingWebPermission != null) {
            if (ok) pendingWebPermission.grant(new String[]{PermissionRequest.RESOURCE_VIDEO_CAPTURE});
            else pendingWebPermission.deny();
            pendingWebPermission = null;
        } else if (ok) {
            web.evaluateJavascript("typeof startCamera==='function'&&startCamera()", null);
        }
    }

    /* ---------------- 전체 화면 ---------------- */

    @SuppressWarnings("deprecation")
    private void hideSystemBars() {
        if (Build.VERSION.SDK_INT >= 30) {
            getWindow().setDecorFitsSystemWindows(false);
            WindowInsetsController c = getWindow().getInsetsController();
            if (c != null) {
                c.hide(WindowInsets.Type.systemBars());
                c.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
            }
        } else {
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
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) hideSystemBars();
    }

    @Override
    protected void onResume() {
        super.onResume();
        web.onResume();
        hideSystemBars();
    }

    @Override
    protected void onPause() {
        web.onPause();
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        try { unregisterReceiver(usbReceiver); } catch (Exception ignored) { }
        web.destroy();
        super.onDestroy();
    }

    @Override
    @SuppressWarnings("deprecation")
    public void onBackPressed() {
        // 손님이 뒤로가기로 앱을 나가지 못하게 막음 (관리자 메뉴의 "앱 종료"로만 종료)
    }

    /* ---------------- 출력 결과를 웹으로 돌려주기 ---------------- */

    private void reply(final int id, final boolean ok, final String msg) {
        runOnUiThread(() -> web.evaluateJavascript(
                "window.__printResult(" + id + "," + ok + "," + JSONObject.quote(msg) + ")", null));
    }

    /* ---------------- 랜(네트워크) 프린터 ---------------- */

    private void sendLan(int id, String host, int port, byte[] data) {
        new Thread(() -> {
            try (Socket sock = new Socket()) {
                sock.connect(new InetSocketAddress(host, port), 4000);
                sock.setSoTimeout(8000);
                OutputStream os = sock.getOutputStream();
                for (int off = 0; off < data.length; off += 4096) {
                    os.write(data, off, Math.min(4096, data.length - off));
                }
                os.flush();
                Thread.sleep(300); // 프린터가 받기를 마칠 시간
                reply(id, true, "");
            } catch (Exception e) {
                reply(id, false, "프린터(" + host + ")에 연결할 수 없어요");
            }
        }).start();
    }

    /* ---------------- USB 프린터 ---------------- */

    private UsbManager usb() {
        return (UsbManager) getSystemService(Context.USB_SERVICE);
    }

    /** 데이터를 보낼 수 있는(Bulk OUT) USB 장치를 찾는다. 프린터 클래스(7)를 우선. */
    private UsbDevice findPrinter() {
        UsbManager m = usb();
        if (m == null) return null;
        UsbDevice fallback = null;
        for (UsbDevice d : m.getDeviceList().values()) {
            for (int i = 0; i < d.getInterfaceCount(); i++) {
                UsbInterface itf = d.getInterface(i);
                if (bulkOut(itf) == null) continue;
                if (itf.getInterfaceClass() == UsbConstants.USB_CLASS_PRINTER) return d;
                if (fallback == null) fallback = d;
            }
        }
        return fallback;
    }

    private static UsbEndpoint bulkOut(UsbInterface itf) {
        for (int e = 0; e < itf.getEndpointCount(); e++) {
            UsbEndpoint ep = itf.getEndpoint(e);
            if (ep.getType() == UsbConstants.USB_ENDPOINT_XFER_BULK
                    && ep.getDirection() == UsbConstants.USB_DIR_OUT) return ep;
        }
        return null;
    }

    private void sendUsb(int id, byte[] data) {
        UsbDevice dev = findPrinter();
        if (dev == null) { reply(id, false, "USB 프린터를 찾을 수 없어요"); return; }
        UsbManager m = usb();
        if (!m.hasPermission(dev)) {
            pendingUsbId = id;
            pendingUsbData = data;
            Intent i = new Intent(ACTION_USB_PERMISSION).setPackage(getPackageName());
            int flags = Build.VERSION.SDK_INT >= 31 ? PendingIntent.FLAG_MUTABLE : 0;
            m.requestPermission(dev, PendingIntent.getBroadcast(this, 0, i, flags));
            return;
        }
        new Thread(() -> writeUsb(id, dev, data)).start();
    }

    private void writeUsb(int id, UsbDevice dev, byte[] data) {
        UsbInterface itf = null;
        UsbEndpoint ep = null;
        for (int i = 0; i < dev.getInterfaceCount() && ep == null; i++) {
            UsbInterface cand = dev.getInterface(i);
            UsbEndpoint e = bulkOut(cand);
            if (e != null) { itf = cand; ep = e; }
        }
        if (ep == null) { reply(id, false, "USB 프린터에 보낼 수 없어요"); return; }
        UsbDeviceConnection conn = usb().openDevice(dev);
        if (conn == null) { reply(id, false, "USB 프린터를 열 수 없어요"); return; }
        try {
            conn.claimInterface(itf, true);
            for (int off = 0; off < data.length; ) {
                int len = Math.min(16384, data.length - off);
                int n = conn.bulkTransfer(ep, data, off, len, 5000);
                if (n < 0) { reply(id, false, "USB 전송 실패"); return; }
                off += n;
            }
            reply(id, true, "");
        } finally {
            try { conn.releaseInterface(itf); } catch (Exception ignored) { }
            conn.close();
        }
    }

    private final BroadcastReceiver usbReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context ctx, Intent intent) {
            if (!ACTION_USB_PERMISSION.equals(intent.getAction())) return;
            int id = pendingUsbId;
            byte[] data = pendingUsbData;
            pendingUsbId = -1;
            pendingUsbData = null;
            if (id < 0 || data == null) return;
            UsbDevice dev = findPrinter();
            if (dev != null && usb().hasPermission(dev)) {
                new Thread(() -> writeUsb(id, dev, data)).start();
            } else {
                reply(id, false, "USB 사용 권한이 거부됐어요");
            }
        }
    };

    /* ---------------- 웹에서 부르는 기능 (window.Android) ---------------- */

    private class Bridge {

        @JavascriptInterface
        public void printLan(int id, String host, int port, String base64) {
            sendLan(id, host, port, Base64.decode(base64, Base64.DEFAULT));
        }

        @JavascriptInterface
        public void printUsb(int id, String base64) {
            final byte[] data = Base64.decode(base64, Base64.DEFAULT);
            runOnUiThread(() -> sendUsb(id, data));
        }

        @JavascriptInterface
        public String usbStatus() {
            UsbManager m = usb();
            if (m == null || m.getDeviceList().isEmpty()) return "연결된 USB 장치가 없어요. 케이블과 OTG 젠더를 확인해 주세요.";
            UsbDevice d = findPrinter();
            if (d == null) return "USB 장치는 있지만 프린터로 쓸 수 있는 장치가 없어요.";
            String name = d.getProductName() != null ? d.getProductName() : "이름 없음";
            return "USB 프린터 찾음: " + name
                    + String.format(" (VID %04X / PID %04X)", d.getVendorId(), d.getProductId())
                    + (m.hasPermission(d) ? " · 사용 권한 있음" : " · 첫 출력 때 권한을 물어봐요");
        }

        @JavascriptInterface
        public String saveImage(String base64, String name) {
            try {
                byte[] bytes = Base64.decode(base64, Base64.DEFAULT);
                if (Build.VERSION.SDK_INT >= 29) {
                    ContentValues cv = new ContentValues();
                    cv.put(MediaStore.Images.Media.DISPLAY_NAME, name);
                    cv.put(MediaStore.Images.Media.MIME_TYPE, "image/png");
                    cv.put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/페이퍼컷");
                    Uri uri = getContentResolver().insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, cv);
                    if (uri == null) throw new IllegalStateException();
                    try (OutputStream os = getContentResolver().openOutputStream(uri)) {
                        if (os == null) throw new IllegalStateException();
                        os.write(bytes);
                    }
                    return "갤러리(Pictures/페이퍼컷)에 저장했어요";
                }
                return "이 기기에서는 저장을 지원하지 않아요 (안드로이드 10 이상 필요)";
            } catch (Exception e) {
                return "저장하지 못했어요";
            }
        }

        @JavascriptInterface
        public void setKiosk(boolean on) {
            runOnUiThread(() -> {
                try {
                    if (on) startLockTask(); else stopLockTask();
                } catch (Exception ignored) { }
            });
        }

        @JavascriptInterface
        public void exitApp() {
            runOnUiThread(() -> {
                try { stopLockTask(); } catch (Exception ignored) { }
                finishAndRemoveTask();
            });
        }
    }
}
