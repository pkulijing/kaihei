package local.meetingroom;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.hardware.Camera;
import android.net.Uri;
import android.os.Bundle;
import android.view.Gravity;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;
import com.google.zxing.BarcodeFormat;
import com.google.zxing.BinaryBitmap;
import com.google.zxing.DecodeHintType;
import com.google.zxing.PlanarYUVLuminanceSource;
import com.google.zxing.ReaderException;
import com.google.zxing.common.HybridBinarizer;
import com.google.zxing.qrcode.QRCodeReader;
import java.io.IOException;
import java.util.Collections;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

@SuppressWarnings("deprecation")
public final class ScanActivity extends Activity implements SurfaceHolder.Callback {
    private static final int CAMERA_PERMISSION = 1;
    private final ExecutorService decoder = Executors.newSingleThreadExecutor();
    private SurfaceView preview;
    private TextView instructions;
    private Camera camera;
    private boolean active;
    private boolean surfaceReady;

    @Override
    public void onCreate(Bundle state) {
        super.onCreate(state);
        LinearLayout panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setFitsSystemWindows(true);
        int padding = (int) (16 * getResources().getDisplayMetrics().density);
        panel.setPadding(padding, padding, padding, padding);
        Button cancel = new Button(this);
        cancel.setText("取消扫码");
        cancel.setOnClickListener(view -> finish());
        panel.addView(cancel);
        instructions = new TextView(this);
        instructions.setGravity(Gravity.CENTER);
        instructions.setText("将房主显示的房间二维码对准摄像头");
        instructions.setPadding(0, padding, 0, padding);
        panel.addView(instructions);
        preview = new SurfaceView(this);
        preview.getHolder().addCallback(this);
        panel.addView(preview, new LinearLayout.LayoutParams(-1, 0, 1));
        setContentView(panel);
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[] {Manifest.permission.CAMERA}, CAMERA_PERMISSION);
        }
    }

    @Override
    public void onRequestPermissionsResult(int request, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(request, permissions, results);
        if (request != CAMERA_PERMISSION) return;
        if (results.length > 0 && results[0] == PackageManager.PERMISSION_GRANTED) startCamera();
        else instructions.setText("没有相机权限，可以返回并输入 4 位房间号。");
    }

    @Override
    protected void onResume() {
        super.onResume();
        active = true;
        startCamera();
    }

    @Override
    protected void onPause() {
        active = false;
        stopCamera();
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        decoder.shutdownNow();
        super.onDestroy();
    }

    @Override
    public void surfaceCreated(SurfaceHolder holder) {
        surfaceReady = true;
        startCamera();
    }

    @Override public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {}

    @Override
    public void surfaceDestroyed(SurfaceHolder holder) {
        surfaceReady = false;
        stopCamera();
    }

    private void startCamera() {
        if (!active || !surfaceReady || camera != null
                || checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) return;
        try {
            Camera.CameraInfo info = new Camera.CameraInfo();
            int device = 0;
            for (int i = 0; i < Camera.getNumberOfCameras(); i++) {
                Camera.getCameraInfo(i, info);
                if (info.facing == Camera.CameraInfo.CAMERA_FACING_BACK) {
                    device = i;
                    break;
                }
            }
            Camera.getCameraInfo(device, info);
            camera = Camera.open(device);
            int angle = info.facing == Camera.CameraInfo.CAMERA_FACING_FRONT ? (360 - info.orientation) % 360
                    : info.orientation;
            camera.setDisplayOrientation(angle);
            Camera.Parameters config = camera.getParameters();
            if (config.getSupportedFocusModes() != null
                    && config.getSupportedFocusModes().contains(Camera.Parameters.FOCUS_MODE_CONTINUOUS_PICTURE)) {
                config.setFocusMode(Camera.Parameters.FOCUS_MODE_CONTINUOUS_PICTURE);
                camera.setParameters(config);
            }
            camera.setPreviewDisplay(preview.getHolder());
            camera.startPreview();
            scanFrame();
        } catch (IOException | RuntimeException failure) {
            stopCamera();
            instructions.setText("无法打开相机，可以返回并输入 4 位房间号。");
        }
    }

    private void scanFrame() {
        Camera source = camera;
        if (source == null || !active) return;
        Camera.Size size = source.getParameters().getPreviewSize();
        source.setOneShotPreviewCallback((frame, current) -> {
            if (current != camera || frame == null) return;
            decoder.execute(() -> {
                String value = decode(frame, size.width, size.height);
                runOnUiThread(() -> {
                    if (current != camera || !active) return;
                    if (value != null) {
                        Uri invitation = Uri.parse(value);
                        if (MainActivity.roomOrigin(invitation) != null) {
                            setResult(RESULT_OK, new Intent().setData(invitation));
                            finish();
                            return;
                        }
                        instructions.setText("这不是房间二维码，请扫房主 App 显示的二维码。");
                    }
                    preview.postDelayed(() -> {
                        if (current == camera) scanFrame();
                    }, 120);
                });
            });
        });
    }

    private String decode(byte[] frame, int width, int height) {
        try {
            PlanarYUVLuminanceSource data = new PlanarYUVLuminanceSource(
                    frame, width, height, 0, 0, width, height, false);
            BinaryBitmap image = new BinaryBitmap(new HybridBinarizer(data));
            QRCodeReader reader = new QRCodeReader();
            com.google.zxing.Result result = reader.decode(image, Collections.singletonMap(DecodeHintType.TRY_HARDER, true));
            return result.getBarcodeFormat() == BarcodeFormat.QR_CODE ? result.getText() : null;
        } catch (ReaderException | IllegalArgumentException failure) {
            return null;
        }
    }

    private void stopCamera() {
        Camera closing = camera;
        camera = null;
        if (closing != null) closing.release();
    }
}
