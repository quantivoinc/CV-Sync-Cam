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
import android.widget.TextView;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executor;

/**
 * Opens the hardware frame-synced CV stereo pair and measures L/R sync.
 *
 * Uses the logical camera LogicalCV (public id "5") with one YUV stream per
 * physical camera in a single session. The physical ids are hidden ids
 * assigned by the HAL (halliday.xml: 0xF100013 = CVLeft, 0xF100014 = CVRight,
 * i.e. "252706835" / "252706836") and are read from the logical camera at
 * runtime, never hard-coded.
 *
 * logcat tag: CVSYNC
 */
public class MainActivity extends Activity {
    private static final String TAG = SyncStats.TAG;

    private static final String PREFERRED_LOGICAL_ID = "5";   // LogicalCV in halliday.xml
    private static final int MAX_PROBE_ID = 16;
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

    // Camera state (camera thread)
    private CameraDevice mDevice;
    private CameraCaptureSession mSession;
    private final ImageReader[] mReaders = new ImageReader[2];
    private final long[] mLastUiNs = new long[2];
    private final boolean[] mSaveNext = new boolean[2];
    private volatile String mLogicalId = PREFERRED_LOGICAL_ID;
    private final String[] mPhysIds = new String[2]; // [LEFT, RIGHT]
    private volatile boolean mRunning;

    private final SyncStats mStats = new SyncStats();
    private volatile String mError = "";

    private final Runnable mStatusUpdater = new Runnable() {
        @Override
        public void run() {
            String mode = "logical cam " + mLogicalId + " (" + mPhysIds[0] + "+" + mPhysIds[1] + ")";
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
        mStartBtn.setText(R.string.stop);
        mSaveBtn.setEnabled(true);
        mError = "";
        mStats.reset();
        mRunning = true;
        mCamHandler.post(this::openLogical);
    }

    private void stopCameras() {
        mRunning = false;
        if (mCamHandler != null) {
            mCamHandler.post(this::closeAll);
        }
        mUi.post(() -> {
            mStartBtn.setText(R.string.start);
            mSaveBtn.setEnabled(false);
        });
    }

    private void closeAll() {
        if (mSession != null) {
            mSession.close();
            mSession = null;
        }
        if (mDevice != null) {
            mDevice.close();
            mDevice = null;
        }
        for (int i = 0; i < 2; i++) {
            if (mReaders[i] != null) {
                mReaders[i].close();
                mReaders[i] = null;
            }
        }
        Log.i(TAG, "Cameras closed. " + mStats.summary().replace('\n', ' '));
    }

    // --------------------------------------------------------------- logical camera

    /**
     * Finds a logical camera with exactly two physical cameras.
     * Returns {logicalId, leftPhysId, rightPhysId}, or null if the HAL exposes none.
     * Ids missing from getCameraIdList() are probed too, because the Qualcomm framework
     * hides ids >= 2 from apps not listed in vendor.camera.aux.packagelist.
     */
    private String[] findStereoLogical() {
        Set<String> ids = new LinkedHashSet<>();
        ids.add(PREFERRED_LOGICAL_ID);
        try {
            ids.addAll(Arrays.asList(mManager.getCameraIdList()));
        } catch (CameraAccessException ignored) {
        }
        for (int i = 0; i < MAX_PROBE_ID; i++) {
            ids.add(Integer.toString(i));
        }
        for (String id : ids) {
            CameraCharacteristics c;
            try {
                c = mManager.getCameraCharacteristics(id);
            } catch (CameraAccessException | IllegalArgumentException e) {
                continue; // no such camera
            }
            int[] caps = c.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES);
            boolean logical = caps != null && Arrays.stream(caps).anyMatch(x -> x
                    == CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_LOGICAL_MULTI_CAMERA);
            Set<String> phys = c.getPhysicalCameraIds();
            Log.i(TAG, "Probe camera " + id + " logical=" + logical + " physical=" + phys);
            if (logical && phys.size() == 2) {
                List<String> p = new ArrayList<>(phys);
                // Numeric order: CVLeft (lower sensor slot) gets the lower id.
                p.sort((a, b) -> a.length() != b.length() ? a.length() - b.length() : a.compareTo(b));
                return new String[] { id, p.get(0), p.get(1) };
            }
        }
        return null;
    }

    private void openLogical() {
        String[] found = findStereoLogical();
        if (found == null) {
            fail("HAL exposes no logical stereo camera");
            return;
        }
        mLogicalId = found[0];
        mPhysIds[0] = found[1];
        mPhysIds[1] = found[2];
        Log.i(TAG, "Using logical camera " + mLogicalId + " L=" + mPhysIds[0] + " R=" + mPhysIds[1]);
        try {
            CameraCharacteristics lc = mManager.getCameraCharacteristics(mLogicalId);
            for (int i = 0; i < 2; i++) {
                mReaders[i] = createReader(i, mPhysIds[i], lc);
            }
            final String logicalId = mLogicalId;
            mManager.openCamera(logicalId, mCamExecutor, new CameraDevice.StateCallback() {
                @Override
                public void onOpened(CameraDevice device) {
                    mDevice = device;
                    Log.i(TAG, "Opened logical camera " + logicalId);
                    createLogicalSession(device);
                }

                @Override
                public void onDisconnected(CameraDevice device) {
                    device.close();
                    fail("Camera " + logicalId + " disconnected");
                }

                @Override
                public void onError(CameraDevice device, int error) {
                    device.close();
                    fail("Camera " + logicalId + " error " + error);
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
            oc.setPhysicalCameraId(mPhysIds[i]);
            outputs.add(oc);
        }
        SessionConfiguration config = new SessionConfiguration(SessionConfiguration.SESSION_REGULAR,
                outputs, mCamExecutor, new CameraCaptureSession.StateCallback() {
            @Override
            public void onConfigured(CameraCaptureSession session) {
                mSession = session;
                startRepeating(session, device);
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

    // --------------------------------------------------------------- requests

    private void startRepeating(CameraCaptureSession session, CameraDevice device) {
        try {
            CaptureRequest.Builder b = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW);
            for (ImageReader r : mReaders) {
                b.addTarget(r.getSurface());
            }
            Range<Integer> fps = pickFpsRange(mLogicalId);
            if (fps != null) {
                b.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, fps);
            }
            Log.i(TAG, "Start repeating on camera " + mLogicalId + " fps=" + fps);

            session.setRepeatingRequest(b.build(), new CameraCaptureSession.CaptureCallback() {
                @Override
                public void onCaptureCompleted(CameraCaptureSession s, CaptureRequest r,
                                               TotalCaptureResult result) {
                    onResult(result);
                }
            }, mCamHandler);
        } catch (CameraAccessException | IllegalStateException e) {
            fail("startRepeating " + mLogicalId + ": " + e);
        }
    }

    /** One logical result carries both physical results. */
    private void onResult(TotalCaptureResult result) {
        long frame = result.getFrameNumber();
        Map<String, CaptureResult> phys = result.getPhysicalCameraResults();
        for (int i = 0; i < 2; i++) {
            CaptureResult pr = phys.get(mPhysIds[i]);
            Long ts = pr != null ? pr.get(CaptureResult.SENSOR_TIMESTAMP) : null;
            if (ts == null && i == 0) {
                ts = result.get(CaptureResult.SENSOR_TIMESTAMP); // primary = CVLeft
            }
            if (ts != null) {
                mStats.onTimestamp(i, ts, frame);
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

    /** @param fallback characteristics to use if {@code physId} (a hidden physical id) can't be queried. */
    private ImageReader createReader(int idx, String physId, CameraCharacteristics fallback)
            throws CameraAccessException {
        StreamConfigurationMap map;
        try {
            map = mManager.getCameraCharacteristics(physId)
                    .get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
        } catch (IllegalArgumentException e) {
            // Unknown physical id, or the HAL publishes a vendor-only format (e.g. Raw8 0x123)
            // that the framework refuses to put into a StreamConfigurationMap.
            Log.w(TAG, "Physical camera " + physId + " stream map unusable (" + e.getMessage()
                    + "), using logical camera's");
            map = fallback.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
        }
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
