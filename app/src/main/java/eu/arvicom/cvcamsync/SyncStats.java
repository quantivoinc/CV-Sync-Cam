package eu.arvicom.cvcamsync;

import android.util.Log;

import java.util.ArrayDeque;
import java.util.Iterator;

/**
 * Pairs left/right sensor timestamps (start of exposure, ns) and tracks skew.
 *
 * Fed with Image.getTimestamp() of each physical stream (the two streams arrive
 * independently and with different pipeline latency), paired by nearest timestamp
 * within MATCH_WINDOW_NS.
 */
final class SyncStats {
    static final String TAG = "CVSYNC";
    static final int LEFT = 0;
    static final int RIGHT = 1;

    /**
     * Max |L-R| for two frames to count as the same FSIN trigger. Must stay well below
     * half the trigger period (60 Hz -> 8.3 ms), otherwise neighbouring frames get paired.
     * Also used by MainActivity for preview / save pairing.
     */
    static final long MATCH_WINDOW_NS = 2_000_000L;
    private static final int QUEUE_DEPTH = 8;

    @SuppressWarnings("unchecked")
    private final ArrayDeque<Long>[] mPending = new ArrayDeque[] {
            new ArrayDeque<Long>(), new ArrayDeque<Long>() };
    private final long[] mFrames = new long[2];
    private final long[] mLastTs = new long[2];
    private final long[] mFpsStartTs = new long[2];
    private final long[] mFpsStartFrames = new long[2];
    private final double[] mFps = new double[2];

    private long mPairs;
    private long mUnmatched;
    private long mLastSkewNs;
    private long mMaxAbsSkewNs;
    private double mSumAbsSkewNs;

    synchronized void reset() {
        for (int i = 0; i < 2; i++) {
            mPending[i].clear();
            mFrames[i] = 0;
            mLastTs[i] = 0;
            mFpsStartTs[i] = 0;
            mFpsStartFrames[i] = 0;
            mFps[i] = 0;
        }
        mPairs = 0;
        mUnmatched = 0;
        mLastSkewNs = 0;
        mMaxAbsSkewNs = 0;
        mSumAbsSkewNs = 0;
    }

    synchronized void onTimestamp(int cam, long ts, long frameNumber) {
        mFrames[cam]++;
        mLastTs[cam] = ts;
        updateFps(cam, ts);

        int other = 1 - cam;
        Long best = null;
        long bestDiff = Long.MAX_VALUE;
        for (Long t : mPending[other]) {
            long d = Math.abs(t - ts);
            if (d < bestDiff) {
                bestDiff = d;
                best = t;
            }
        }

        if (best != null && bestDiff <= MATCH_WINDOW_NS) {
            // Drop everything older than the match on the other side: unmatched frames.
            Iterator<Long> it = mPending[other].iterator();
            while (it.hasNext()) {
                long t = it.next();
                if (t < best) {
                    mUnmatched++;
                    it.remove();
                }
            }
            mPending[other].remove(best);

            long left = (cam == LEFT) ? ts : best;
            long right = (cam == LEFT) ? best : ts;
            long skew = left - right;
            mPairs++;
            mLastSkewNs = skew;
            mSumAbsSkewNs += Math.abs(skew);
            mMaxAbsSkewNs = Math.max(mMaxAbsSkewNs, Math.abs(skew));
        } else {
            mPending[cam].addLast(ts);
            while (mPending[cam].size() > QUEUE_DEPTH) {
                mPending[cam].removeFirst();
                mUnmatched++;
            }
        }
    }

    private void updateFps(int cam, long ts) {
        if (mFpsStartTs[cam] == 0) {
            mFpsStartTs[cam] = ts;
            mFpsStartFrames[cam] = mFrames[cam];
            return;
        }
        long dt = ts - mFpsStartTs[cam];
        if (dt >= 1_000_000_000L) {
            mFps[cam] = (mFrames[cam] - mFpsStartFrames[cam]) * 1e9 / dt;
            mFpsStartTs[cam] = ts;
            mFpsStartFrames[cam] = mFrames[cam];
        }
    }

    synchronized String summary() {
        double avg = mPairs > 0 ? mSumAbsSkewNs / mPairs / 1000.0 : 0;
        return String.format(
                "frames L=%d R=%d  fps L=%.1f R=%.1f  pairs=%d unmatched=%d%n"
                        + "skew(L-R) last=%.1f us  avg|.|=%.1f us  max|.|=%.1f us",
                mFrames[LEFT], mFrames[RIGHT], mFps[LEFT], mFps[RIGHT], mPairs, mUnmatched,
                mLastSkewNs / 1000.0, avg, mMaxAbsSkewNs / 1000.0);
    }
}
