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
import android.os.Process;
import android.util.Log;
import android.util.Range;
import android.util.Size;
import android.widget.Button;
import android.widget.ImageView;
import android.widget.TextView;

import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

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
    /**
     * AE fps range requested from CamX. In FSIN trigger mode this is NOT the output frame
     * rate (that is qcom,fsin-rate-hz / cam_fsin_gen rate_hz). CamX must keep the frame
     * length (VTS) at its minimum (1064 lines, 16.7 ms); a lower fps makes CamX stretch VTS
     * and the sensor then misses triggers (e.g. [30,30] at FSIN 60 Hz -> only 20 fps).
     *
     * The logical camera only advertises ranges up to 30, so the range is forced instead of
     * picked from the advertised list. CamX clamps it to the sensor mode max (60). Same
     * value as the OpenCamera test app (HIGH_FPS_RANGE), verified 60.0 fps on cameras 3/4/5.
     */
    private static final Range<Integer> FORCED_AE_FPS_RANGE = new Range<>(120, 120);
    private static final int TARGET_FPS = 60;
    private static final int MAX_WIDTH = 1280;
    private static final long UI_INTERVAL_NS = 100_000_000L; // preview refresh 10 Hz
    private static final int REQ_CAMERA = 1;

    private CameraManager mManager;
    private HandlerThread mCamThread;
    private Handler mCamHandler;
    private Executor mCamExecutor;
    private final Handler mUi = new Handler(Looper.getMainLooper());
    /** File writing / PNG encoding, off the camera thread and at background priority. */
    private final ExecutorService mSaveExecutor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(() -> {
            Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND);
            r.run();
        }, "cvsync-save");
        t.setDaemon(true);
        return t;
    });

    private ImageView[] mViews;
    private TextView mStatus;
    private Button mStartBtn;
    private Button mSaveBtn;

    // Camera state (camera thread)
    private CameraDevice mDevice;
    private CameraCaptureSession mSession;
    private final ImageReader[] mReaders = new ImageReader[2];
    private final long[] mFrameCount = new long[2];

    // Timestamp-matched preview (camera thread)
    /** Drop a half-built preview pair if the other side is this far behind (3 frames @60). */
    private static final long PREVIEW_GIVE_UP_NS = 50_000_000L;
    private long mLastUiNs;
    private long mPreviewRefTs = -1;
    private int mPreviewRefSide = -1;
    private Bitmap mPreviewRefBmp;
    private volatile String mPreviewInfo = "";

    // Timestamp-matched "Save pair" (camera thread)
    private static final int SAVE_RING_DEPTH = 6;          // ~100 ms of frames per side
    private static final int SAVE_TIMEOUT_FRAMES = 240;    // ~2 s of L+R frames at 60 Hz
    @SuppressWarnings("unchecked")
    private final ArrayDeque<LumaFrame>[] mSaveRing = new ArrayDeque[] {
            new ArrayDeque<LumaFrame>(), new ArrayDeque<LumaFrame>() };
    private boolean mSavePending;
    private int mSaveFramesLeft;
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
                    + mStats.summary()
                    + (mPreviewInfo.isEmpty() ? "" : "\n" + mPreviewInfo)
                    + (mError.isEmpty() ? "" : "\nERROR: " + mError));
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
            mSaveRing[0].clear();
            mSaveRing[1].clear();
            mSaveFramesLeft = SAVE_TIMEOUT_FRAMES;
            mSavePending = true;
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

    @Override
    protected void onDestroy() {
        mSaveExecutor.shutdown(); // lets pending saves finish
        super.onDestroy();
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
            mFrameCount[i] = 0;
            mSaveRing[i].clear();
        }
        mSavePending = false;
        mPreviewRefTs = -1;
        mPreviewRefBmp = null;
        mPreviewInfo = "";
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
            Range<Integer> advertised = pickFpsRange(mLogicalId); // logged only
            Range<Integer> fps = FORCED_AE_FPS_RANGE;
            b.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, fps);
            Log.i(TAG, "Start repeating on camera " + mLogicalId + " fps=" + fps
                    + " (forced; best advertised=" + advertised + ")");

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

    /**
     * Capture results are only logged. Sync statistics use Image.getTimestamp() of the two
     * physical streams (see onImage) because the LogicalCV HAL currently does not deliver
     * capture results; feeding both would count every frame twice.
     */
    private void onResult(TotalCaptureResult result) {
        Map<String, CaptureResult> phys = result.getPhysicalCameraResults();
        CaptureResult l = phys.get(mPhysIds[0]);
        CaptureResult r = phys.get(mPhysIds[1]);
        Log.v(TAG, "result frame=" + result.getFrameNumber()
                + " L=" + (l != null ? l.get(CaptureResult.SENSOR_TIMESTAMP) : null)
                + " R=" + (r != null ? r.get(CaptureResult.SENSOR_TIMESTAMP) : null));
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
            // Otherwise the highest range not above TARGET_FPS (shortest frame length).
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

    /**
     * Called on the camera thread for every frame of either physical stream.
     *
     * The two streams are processed by separate pipelines and arrive with different
     * latency, so "latest left" and "latest right" are usually NOT the same FSIN trigger
     * (they differ by whole 16.7 ms frames). Preview and Save pair therefore match frames
     * by sensor timestamp (|L-R| <= MATCH_WINDOW_NS) instead of taking the latest/next one.
     * Every frame is consumed (acquireNextImage) so no timestamp is skipped.
     */
    private void onImage(int idx, ImageReader reader) {
        Image img = reader.acquireNextImage();
        if (img == null) {
            return;
        }
        try {
            long ts = img.getTimestamp();
            mStats.onTimestamp(idx, ts, ++mFrameCount[idx]);
            if (mSavePending) {
                handleSave(idx, img, ts);
            }
            handlePreview(idx, img, ts);
        } finally {
            img.close();
        }
    }

    /** Buffers frames of both sides until an L/R pair from the same trigger is found. */
    private void handleSave(int idx, Image img, long ts) {
        LumaFrame f = new LumaFrame(ts, img.getWidth(), img.getHeight(), copyLuma(img));
        LumaFrame match = null;
        for (LumaFrame o : mSaveRing[1 - idx]) {
            if (Math.abs(o.ts - ts) <= SyncStats.MATCH_WINDOW_NS) {
                match = o;
                break;
            }
        }
        if (match != null) {
            LumaFrame l = idx == 0 ? f : match;
            LumaFrame r = idx == 0 ? match : f;
            mSavePending = false;
            mSaveRing[0].clear();
            mSaveRing[1].clear();
            Log.i(TAG, "Save pair L=" + l.ts + " R=" + r.ts
                    + " skew_us=" + String.format("%.1f", (l.ts - r.ts) / 1000.0));
            mSaveExecutor.execute(() -> {
                writeLumaFiles(0, l.w, l.h, l.ts, l.luma);
                writeLumaFiles(1, r.w, r.h, r.ts, r.luma);
            });
            return;
        }
        mSaveRing[idx].addLast(f);
        while (mSaveRing[idx].size() > SAVE_RING_DEPTH) {
            mSaveRing[idx].removeFirst();
        }
        if (--mSaveFramesLeft <= 0) {
            mSavePending = false;
            mSaveRing[0].clear();
            mSaveRing[1].clear();
            setError("Save pair: no L/R frames with matching timestamps");
        }
    }

    /**
     * Shows L and R only as a matched pair: the first side to arrive after the UI interval
     * becomes the reference, and the other side's frame with the same timestamp completes it.
     */
    private void handlePreview(int idx, Image img, long ts) {
        if (mPreviewRefTs < 0) {
            if (System.nanoTime() - mLastUiNs < UI_INTERVAL_NS) {
                return;
            }
            mPreviewRefTs = ts;
            mPreviewRefSide = idx;
            mPreviewRefBmp = lumaToBitmap(img, 2);
            return;
        }
        if (idx == mPreviewRefSide) {
            // Other side has not delivered the matching frame yet. If it is far behind
            // (dropped frame), restart from this newer frame.
            if (ts - mPreviewRefTs > PREVIEW_GIVE_UP_NS) {
                mPreviewRefTs = ts;
                mPreviewRefBmp = lumaToBitmap(img, 2);
            }
            return;
        }
        long d = ts - mPreviewRefTs;
        if (Math.abs(d) <= SyncStats.MATCH_WINDOW_NS) {
            Bitmap[] pair = new Bitmap[2];
            pair[mPreviewRefSide] = mPreviewRefBmp;
            pair[idx] = lumaToBitmap(img, 2);
            long l = idx == 0 ? ts : mPreviewRefTs;
            long r = idx == 0 ? mPreviewRefTs : ts;
            mPreviewInfo = String.format("preview pair L=%d R=%d skew=%.1f us", l, r,
                    (l - r) / 1000.0);
            mPreviewRefTs = -1;
            mPreviewRefBmp = null;
            mLastUiNs = System.nanoTime();
            mUi.post(() -> {
                mViews[0].setImageBitmap(pair[0]);
                mViews[1].setImageBitmap(pair[1]);
            });
        } else if (d > SyncStats.MATCH_WINDOW_NS) {
            // This side is already past the reference frame: the match was dropped.
            mPreviewRefTs = -1;
            mPreviewRefBmp = null;
        }
        // d < -window: this side is still behind; wait for its later frames.
    }

    private static final class LumaFrame {
        final long ts;
        final int w;
        final int h;
        final byte[] luma;

        LumaFrame(long ts, int w, int h, byte[] luma) {
            this.ts = ts;
            this.w = w;
            this.h = h;
            this.luma = luma;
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

    /**
     * Copies the full-resolution Y plane into a tightly packed w*h array (removes row padding).
     * This is the only save work done on the camera thread: a ~1.3 MB copy, about 1 ms.
     */
    private static byte[] copyLuma(Image img) {
        Image.Plane y = img.getPlanes()[0];
        ByteBuffer buf = y.getBuffer();
        int w = img.getWidth();
        int h = img.getHeight();
        int rowStride = y.getRowStride();
        int pixStride = y.getPixelStride();
        byte[] out = new byte[w * h];
        if (pixStride == 1) {
            for (int r = 0; r < h; r++) {
                buf.position(r * rowStride);
                buf.get(out, r * w, w);
            }
        } else {
            byte[] row = new byte[rowStride];
            for (int r = 0; r < h; r++) {
                int pos = r * rowStride;
                buf.position(pos);
                buf.get(row, 0, Math.min(rowStride, buf.capacity() - pos));
                for (int c = 0; c < w; c++) {
                    out[r * w + c] = row[c * pixStride];
                }
            }
        }
        return out;
    }

    /**
     * Writes files/cv_<L|R>_<sensorTimestampNs>.pgm (raw, lossless) and .png (viewable on the
     * phone). Runs on the low-priority save thread, never on the camera thread.
     */
    private void writeLumaFiles(int idx, int w, int h, long ts, byte[] luma) {
        File dir = getExternalFilesDir(null);
        String base = "cv_" + (idx == 0 ? "L" : "R") + "_" + ts;

        File pgm = new File(dir, base + ".pgm");
        try (FileOutputStream os = new FileOutputStream(pgm)) {
            os.write(("P5\n" + w + " " + h + "\n255\n").getBytes());
            os.write(luma);
            Log.i(TAG, "Saved " + pgm.getAbsolutePath());
        } catch (IOException e) {
            Log.e(TAG, "Save PGM failed: " + e);
        }

        int[] px = new int[w * h];
        for (int i = 0; i < px.length; i++) {
            int v = luma[i] & 0xff;
            px[i] = 0xff000000 | (v << 16) | (v << 8) | v;
        }
        Bitmap bmp = Bitmap.createBitmap(px, w, h, Bitmap.Config.ARGB_8888);
        File png = new File(dir, base + ".png");
        try (OutputStream os = new BufferedOutputStream(new FileOutputStream(png))) {
            bmp.compress(Bitmap.CompressFormat.PNG, 100, os);
            Log.i(TAG, "Saved " + png.getAbsolutePath());
        } catch (IOException e) {
            Log.e(TAG, "Save PNG failed: " + e);
        } finally {
            bmp.recycle();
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
