package eu.arvicom.cvcamsync;

import android.Manifest;
import android.app.Activity;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.ImageFormat;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.CaptureResult;
import android.hardware.camera2.TotalCaptureResult;
import android.hardware.camera2.params.OutputConfiguration;
import android.hardware.camera2.params.SessionConfiguration;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.media.Image;
import android.media.ImageReader;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.util.Log;
import android.util.Range;
import android.util.Size;
import android.widget.Button;
import android.widget.ImageView;
import android.widget.Switch;
import android.widget.TextView;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executor;

/**
 * Opens the hardware frame-synced CV stereo pair and measures L/R sync.
 *
 * Mode 1 (default): logical camera "6" (LogicalCV) with one YUV stream per
 *   physical camera ("4" = CVLeft, "5" = CVRight) in a single session.
 * Mode 2: open "4" and "5" as two independent cameras (fallback if the
 *   logical camera / physical streams are not available). The FSIN hardware
 *   trigger still syncs them; pairing is done by timestamp.
 *
 * logcat tag: CVSYNC
 */
public class MainActivity extends Activity {
    private static final String TAG = SyncStats.TAG;

    private static final String LOGICAL_ID = "5";
    private static final String[] PHYS_IDS = { "3", "4" }; // LEFT, RIGHT
    private static final int TARGET_FPS = 30;              // must match qcom,fsin-rate-hz
    private static final int MAX_WIDTH = 1280;
    private static final long UI_INTERVAL_NS = 100_000_000L; // preview refresh 10 Hz
    private static final int REQ_CAMERA = 1;

    private CameraManager mManager;
    private HandlerThread mCamThread;
    private Handler mCamHandler;
    private Executor mCamExecutor;
    private final Handler mUi = new Handler(Looper.getMainLooper());

    private ImageView[] mViews;
    private TextView mStatus;
    private Button mStartBtn;
    private Button mSaveBtn;
    private Switch mLogicalSwitch;

    // Camera state (camera thread)
    private final CameraDevice[] mDevices = new CameraDevice[2]; // logical mode uses [0]
    private final CameraCaptureSession[] mSessions = new CameraCaptureSession[2];
    private final ImageReader[] mReaders = new ImageReader[2];
    private final long[] mLastUiNs = new long[2];
    private final boolean[] mSaveNext = new boolean[2];
    private boolean mLogicalMode;
    private volatile boolean mRunning;
    private int mOpenedCount;

    private final SyncStats mStats = new SyncStats();
    private volatile String mError = "";

    private final Runnable mStatusUpdater = new Runnable() {
        @Override
        public void run() {
            String mode = mLogicalMode ? "logical cam " + LOGICAL_ID
                    : "dual open " + PHYS_IDS[0] + "+" + PHYS_IDS[1];
            mStatus.setText((mRunning ? "RUNNING " : "STOPPED ") + "[" + mode + "]\n"
                    + mStats.summary() + (mError.isEmpty() ? "" : "\nERROR: " + mError));
            mUi.postDelayed(this, 500);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        mViews = new ImageView[] { findViewById(R.id.view_left), findViewById(R.id.view_right) };
        mStatus = findViewById(R.id.status);
        mStartBtn = findViewById(R.id.btn_start);
        mSaveBtn = findViewById(R.id.btn_save);
        mLogicalSwitch = findViewById(R.id.sw_logical);

        mManager = getSystemService(CameraManager.class);

        mStartBtn.setOnClickListener(v -> {
            if (mRunning) {
                stopCameras();
            } else {
                startCameras();
            }
        });
        mSaveBtn.setOnClickListener(v -> mCamHandler.post(() -> {
            mSaveNext[0] = true;
            mSaveNext[1] = true;
        }));

        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[] { Manifest.permission.CAMERA }, REQ_CAMERA);
        }
        Log.i(TAG, "Visible camera ids: " + listCameraIds());
    }

    @Override
    protected void onResume() {
        super.onResume();
        mCamThread = new HandlerThread("cvsync-cam");
        mCamThread.start();
        mCamHandler = new Handler(mCamThread.getLooper());
        mCamExecutor = mCamHandler::post;
        mUi.post(mStatusUpdater);
    }

    @Override
    protected void onPause() {
        stopCameras();
        mUi.removeCallbacks(mStatusUpdater);
        mCamThread.quitSafely();
        try {
            mCamThread.join();
        } catch (InterruptedException ignored) {
        }
        super.onPause();
    }

    // --------------------------------------------------------------- start / stop

    private void startCameras() {
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            setError("CAMERA permission not granted");
            return;
        }
        mLogicalMode = mLogicalSwitch.isChecked();
        mLogicalSwitch.setEnabled(false);
        mStartBtn.setText(R.string.stop);
        mSaveBtn.setEnabled(true);
        mError = "";
        mStats.reset();
        mRunning = true;
        mCamHandler.post(mLogicalMode ? this::openLogical : this::openDual);
    }

    private void stopCameras() {
        mRunning = false;
        if (mCamHandler != null) {
            mCamHandler.post(this::closeAll);
        }
        mUi.post(() -> {
            mStartBtn.setText(R.string.start);
            mSaveBtn.setEnabled(false);
            mLogicalSwitch.setEnabled(true);
        });
    }

    private void closeAll() {
        for (int i = 0; i < 2; i++) {
            if (mSessions[i] != null) {
                mSessions[i].close();
                mSessions[i] = null;
            }
            if (mDevices[i] != null) {
                mDevices[i].close();
                mDevices[i] = null;
            }
            if (mReaders[i] != null) {
                mReaders[i].close();
                mReaders[i] = null;
            }
        }
        mOpenedCount = 0;
        Log.i(TAG, "Cameras closed. " + mStats.summary().replace('\n', ' '));
    }

    // --------------------------------------------------------------- logical mode

    private void openLogical() {
        try {
            CameraCharacteristics lc = mManager.getCameraCharacteristics(LOGICAL_ID);
            Set<String> phys = lc.getPhysicalCameraIds();
            int[] caps = lc.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES);
            boolean isLogical = caps != null && Arrays.stream(caps).anyMatch(c -> c
                    == CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_LOGICAL_MULTI_CAMERA);
            Log.i(TAG, "Camera " + LOGICAL_ID + " logical=" + isLogical + " physical=" + phys);
            if (!isLogical || !phys.contains(PHYS_IDS[0]) || !phys.contains(PHYS_IDS[1])) {
                fail("Camera " + LOGICAL_ID + " is not a logical camera of " + Arrays.toString(PHYS_IDS)
                        + " (physical=" + phys + "). Use dual-open mode.");
                return;
            }
            for (int i = 0; i < 2; i++) {
                mReaders[i] = createReader(i, PHYS_IDS[i]);
            }
            mManager.openCamera(LOGICAL_ID, mCamExecutor, new CameraDevice.StateCallback() {
                @Override
                public void onOpened(CameraDevice device) {
                    mDevices[0] = device;
                    Log.i(TAG, "Opened logical camera " + LOGICAL_ID);
                    createLogicalSession(device);
                }

                @Override
                public void onDisconnected(CameraDevice device) {
                    device.close();
                    fail("Camera " + LOGICAL_ID + " disconnected");
                }

                @Override
                public void onError(CameraDevice device, int error) {
                    device.close();
                    fail("Camera " + LOGICAL_ID + " error " + error);
                }
            });
        } catch (CameraAccessException | IllegalArgumentException | SecurityException e) {
            fail("openLogical: " + e);
        }
    }

    private void createLogicalSession(CameraDevice device) {
        List<OutputConfiguration> outputs = new ArrayList<>();
        for (int i = 0; i < 2; i++) {
            OutputConfiguration oc = new OutputConfiguration(mReaders[i].getSurface());
            oc.setPhysicalCameraId(PHYS_IDS[i]);
            outputs.add(oc);
        }
        SessionConfiguration config = new SessionConfiguration(SessionConfiguration.SESSION_REGULAR,
                outputs, mCamExecutor, new CameraCaptureSession.StateCallback() {
            @Override
            public void onConfigured(CameraCaptureSession session) {
                mSessions[0] = session;
                startRepeating(session, device, LOGICAL_ID, new int[] { 0, 1 });
            }

            @Override
            public void onConfigureFailed(CameraCaptureSession session) {
                fail("Logical session configure failed");
            }
        });
        try {
            try {
                if (!device.isSessionConfigurationSupported(config)) {
                    Log.w(TAG, "HAL reports physical stream combination unsupported, trying anyway");
                }
            } catch (UnsupportedOperationException ignored) {
                // HAL does not implement the query.
            }
            device.createCaptureSession(config);
        } catch (CameraAccessException e) {
            fail("createLogicalSession: " + e);
        }
    }

    // --------------------------------------------------------------- dual mode

    private void openDual() {
        try {
            for (int i = 0; i < 2; i++) {
                mReaders[i] = createReader(i, PHYS_IDS[i]);
            }
            for (int i = 0; i < 2; i++) {
                final int idx = i;
                mManager.openCamera(PHYS_IDS[i], mCamExecutor, new CameraDevice.StateCallback() {
                    @Override
                    public void onOpened(CameraDevice device) {
                        mDevices[idx] = device;
                        Log.i(TAG, "Opened camera " + PHYS_IDS[idx]);
                        if (++mOpenedCount == 2) {
                            // Create both sessions back to back so streaming starts close together.
                            createSingleSession(0);
                            createSingleSession(1);
                        }
                    }

                    @Override
                    public void onDisconnected(CameraDevice device) {
                        device.close();
                        fail("Camera " + PHYS_IDS[idx] + " disconnected");
                    }

                    @Override
                    public void onError(CameraDevice device, int error) {
                        device.close();
                        fail("Camera " + PHYS_IDS[idx] + " error " + error);
                    }
                });
            }
        } catch (CameraAccessException | IllegalArgumentException | SecurityException e) {
            fail("openDual: " + e);
        }
    }

    private void createSingleSession(int idx) {
        CameraDevice device = mDevices[idx];
        List<OutputConfiguration> outputs = new ArrayList<>();
        outputs.add(new OutputConfiguration(mReaders[idx].getSurface()));
        SessionConfiguration config = new SessionConfiguration(SessionConfiguration.SESSION_REGULAR,
                outputs, mCamExecutor, new CameraCaptureSession.StateCallback() {
            @Override
            public void onConfigured(CameraCaptureSession session) {
                mSessions[idx] = session;
                startRepeating(session, device, PHYS_IDS[idx], new int[] { idx });
            }

            @Override
            public void onConfigureFailed(CameraCaptureSession session) {
                fail("Session configure failed for camera " + PHYS_IDS[idx]);
            }
        });
        try {
            device.createCaptureSession(config);
        } catch (CameraAccessException e) {
            fail("createSingleSession " + PHYS_IDS[idx] + ": " + e);
        }
    }

    // --------------------------------------------------------------- requests

    /**
     * @param readerIdx readers (0 = left, 1 = right) targeted by this session.
     *                  Logical session: {0,1}; dual-open: {i}.
     */
    private void startRepeating(CameraCaptureSession session, CameraDevice device,
                                String cameraId, int[] readerIdx) {
        try {
            CaptureRequest.Builder b = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW);
            for (int i : readerIdx) {
                b.addTarget(mReaders[i].getSurface());
            }
            Range<Integer> fps = pickFpsRange(cameraId);
            if (fps != null) {
                b.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, fps);
            }
            Log.i(TAG, "Start repeating on camera " + cameraId + " fps=" + fps
                    + " targets=" + Arrays.toString(readerIdx));

            session.setRepeatingRequest(b.build(), new CameraCaptureSession.CaptureCallback() {
                @Override
                public void onCaptureCompleted(CameraCaptureSession s, CaptureRequest r,
                                               TotalCaptureResult result) {
                    onResult(cameraId, readerIdx, result);
                }
            }, mCamHandler);
        } catch (CameraAccessException | IllegalStateException e) {
            fail("startRepeating " + cameraId + ": " + e);
        }
    }

    private void onResult(String cameraId, int[] readerIdx, TotalCaptureResult result) {
        long frame = result.getFrameNumber();
        if (readerIdx.length == 2) {
            // Logical camera: one result carries both physical results.
            Map<String, CaptureResult> phys = result.getPhysicalCameraResults();
            for (int i = 0; i < 2; i++) {
                CaptureResult pr = phys.get(PHYS_IDS[i]);
                Long ts = pr != null ? pr.get(CaptureResult.SENSOR_TIMESTAMP) : null;
                if (ts == null && i == 0) {
                    ts = result.get(CaptureResult.SENSOR_TIMESTAMP); // primary = CVLeft
                }
                if (ts != null) {
                    mStats.onTimestamp(i, ts, frame);
                }
            }
        } else {
            Long ts = result.get(CaptureResult.SENSOR_TIMESTAMP);
            if (ts != null) {
                mStats.onTimestamp(readerIdx[0], ts, frame);
            }
        }
    }

    private Range<Integer> pickFpsRange(String cameraId) throws CameraAccessException {
        Range<Integer>[] ranges = mManager.getCameraCharacteristics(cameraId)
                .get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES);
        if (ranges == null) {
            return null;
        }
        Range<Integer> best = null;
        for (Range<Integer> r : ranges) {
            if (r.getLower() == TARGET_FPS && r.getUpper() == TARGET_FPS) {
                return r;
            }
            // Otherwise the highest fixed-ish range not above the FSIN rate.
            if (r.getUpper() <= TARGET_FPS && (best == null || r.getUpper() > best.getUpper())) {
                best = r;
            }
        }
        return best;
    }

    // --------------------------------------------------------------- images

    private ImageReader createReader(int idx, String physId) throws CameraAccessException {
        StreamConfigurationMap map = mManager.getCameraCharacteristics(physId)
                .get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
        Size size = new Size(MAX_WIDTH, 1024);
        if (map != null) {
            Size[] sizes = map.getOutputSizes(ImageFormat.YUV_420_888);
            if (sizes != null && sizes.length > 0) {
                Size best = null;
                for (Size s : sizes) {
                    if (s.getWidth() <= MAX_WIDTH
                            && (best == null || s.getWidth() * s.getHeight()
                            > best.getWidth() * best.getHeight())) {
                        best = s;
                    }
                }
                size = best != null ? best : sizes[0];
            }
        }
        Log.i(TAG, "Camera " + physId + " YUV stream " + size);
        ImageReader reader = ImageReader.newInstance(size.getWidth(), size.getHeight(),
                ImageFormat.YUV_420_888, 4);
        reader.setOnImageAvailableListener(r -> onImage(idx, r), mCamHandler);
        return reader;
    }

    private void onImage(int idx, ImageReader reader) {
        Image img = reader.acquireLatestImage();
        if (img == null) {
            return;
        }
        try {
            if (mSaveNext[idx]) {
                mSaveNext[idx] = false;
                savePgm(idx, img);
            }
            long now = System.nanoTime();
            if (now - mLastUiNs[idx] >= UI_INTERVAL_NS) {
                mLastUiNs[idx] = now;
                Bitmap bmp = lumaToBitmap(img, 2);
                mUi.post(() -> mViews[idx].setImageBitmap(bmp));
            }
        } finally {
            img.close();
        }
    }

    /** Grayscale preview from the Y plane, downscaled by {@code step}. */
    private static Bitmap lumaToBitmap(Image img, int step) {
        Image.Plane y = img.getPlanes()[0];
        ByteBuffer buf = y.getBuffer();
        int rowStride = y.getRowStride();
        int pixStride = y.getPixelStride();
        int w = img.getWidth() / step;
        int h = img.getHeight() / step;
        int[] px = new int[w * h];
        byte[] row = new byte[rowStride];
        for (int r = 0; r < h; r++) {
            int pos = r * step * rowStride;
            int len = Math.min(rowStride, buf.capacity() - pos);
            buf.position(pos);
            buf.get(row, 0, len);
            for (int c = 0; c < w; c++) {
                int v = row[c * step * pixStride] & 0xff;
                px[r * w + c] = 0xff000000 | (v << 16) | (v << 8) | v;
            }
        }
        return Bitmap.createBitmap(px, w, h, Bitmap.Config.ARGB_8888);
    }

    /** Saves the full-resolution Y plane as PGM: files/cv_<L|R>_<sensorTimestampNs>.pgm */
    private void savePgm(int idx, Image img) {
        Image.Plane y = img.getPlanes()[0];
        ByteBuffer buf = y.getBuffer();
        int w = img.getWidth();
        int h = img.getHeight();
        int rowStride = y.getRowStride();
        int pixStride = y.getPixelStride();
        File f = new File(getExternalFilesDir(null),
                "cv_" + (idx == 0 ? "L" : "R") + "_" + img.getTimestamp() + ".pgm");
        byte[] row = new byte[rowStride];
        byte[] out = new byte[w];
        try (FileOutputStream os = new FileOutputStream(f)) {
            os.write(("P5\n" + w + " " + h + "\n255\n").getBytes());
            for (int r = 0; r < h; r++) {
                int pos = r * rowStride;
                buf.position(pos);
                buf.get(row, 0, Math.min(rowStride, buf.capacity() - pos));
                for (int c = 0; c < w; c++) {
                    out[c] = row[c * pixStride];
                }
                os.write(out);
            }
            Log.i(TAG, "Saved " + f.getAbsolutePath());
        } catch (IOException e) {
            Log.e(TAG, "Save failed: " + e);
        }
    }

    // --------------------------------------------------------------- helpers

    private String listCameraIds() {
        try {
            return Arrays.toString(mManager.getCameraIdList());
        } catch (CameraAccessException e) {
            return "error " + e;
        }
    }

    private void setError(String msg) {
        Log.e(TAG, msg);
        mError = msg;
    }

    private void fail(String msg) {
        setError(msg + " | visible ids=" + listCameraIds());
        stopCameras();
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(requestCode, permissions, results);
        if (requestCode == REQ_CAMERA
                && (results.length == 0 || results[0] != PackageManager.PERMISSION_GRANTED)) {
            setError("CAMERA permission denied");
        }
    }
}
