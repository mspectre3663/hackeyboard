package org.pocketworkstation.pckeyboard;

import org.pocketworkstation.pckeyboard.Keyboard.Key;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Bayesian spatial touch decoder, dynamic hit-target adapter, and keyboard-geometry
 * engine inspired by modern Gboard and iOS touch-model keyboards.
 *
 * <p>Core capabilities:
 * <ul>
 *   <li>Live 2D spatial layout geometry map + static Persian/English QWERTY fallback</li>
 *   <li>Full-Unicode (including Persian 0x0600..0x06FF) next-letter language prior table</li>
 *   <li>2D Gaussian spatial likelihood + bounded dynamic hitbox expansion on key borders</li>
 *   <li>Spacebar top-edge anti-misfire while composing words</li>
 *   <li>EMA personal thumb drift calibration learned from confirmed words</li>
 * </ul>
 */
public class SmartTouchEngine {
    public static final int NEXT_LETTERS_ARRAY_SIZE = 2048;

    private static final float DEFAULT_THUMB_Y_BIAS = -0.04f;
    private static final float MAX_BIAS_RATIO = 0.14f;
    private static final float BIAS_EMA_ALPHA = 0.06f;

    // 2D Gaussian weight (sigma ~ 0.58 key half-widths -> 0.5 / sigma^2 = 1.486)
    private static final float SPATIAL_WEIGHT = 1.48f;
    // Language prior log-boost weight (shifts border hitbox by up to ~23% without hijacking center)
    private static final float PRIOR_WEIGHT = 1.35f;
    // Inner core threshold (normDistSq < 0.28 => inside inner ~53% of key, never overridden)
    private static final float INNER_CORE_NORM_DIST_SQ = 0.28f;

    private static final SmartTouchEngine sInstance = new SmartTouchEngine();

    public static SmartTouchEngine getInstance() {
        return sInstance;
    }

    public static final class KeyGeometry {
        public final char ch;
        public final float normX;
        public final float normY;
        public final float rawCenterX;
        public final float rawCenterY;
        public final float rawWidth;
        public final float rawHeight;

        KeyGeometry(char ch, float normX, float normY,
                float rawCenterX, float rawCenterY, float rawWidth, float rawHeight) {
            this.ch = ch;
            this.normX = normX;
            this.normY = normY;
            this.rawCenterX = rawCenterX;
            this.rawCenterY = rawCenterY;
            this.rawWidth = rawWidth;
            this.rawHeight = rawHeight;
        }
    }

    private static final Map<Character, KeyGeometry> STATIC_FA_GEOMETRY = new HashMap<Character, KeyGeometry>();
    private static final Map<Character, KeyGeometry> STATIC_EN_GEOMETRY = new HashMap<Character, KeyGeometry>();
    private static final Map<Character, char[]> STATIC_FA_ADJ = new HashMap<Character, char[]>();
    private static final Map<Character, char[]> STATIC_EN_ADJ = new HashMap<Character, char[]>();

    static {
        initStaticGeometries();
    }

    private static void initStaticGeometries() {
        // Persian layout from res/xml-fa/kbd_qwerty.xml
        String[] faRows = {
            "ضصقفغعهخحج",
            "شیبلاـتنمچ".replace("ـ", ""), // placeholder removed below
            "ظطزردپوکگ"
        };
        faRows[1] = "شیبلاتنمچ";
        // Row 1 exact order: ش س ی ب ل ا ت ن م چ
        faRows[1] = "شسیبلاتنمچ";
        for (int r = 0; r < faRows.length; r++) {
            String row = faRows[r];
            for (int c = 0; c < row.length(); c++) {
                char ch = row.charAt(c);
                STATIC_FA_GEOMETRY.put(ch, new KeyGeometry(ch, c + 0.5f, r + 0.5f, 0f, 0f, 1f, 1f));
            }
        }
        // Popup variants share parent key coordinate
        putAlias(STATIC_FA_GEOMETRY, 'آ', 'ا');
        putAlias(STATIC_FA_GEOMETRY, 'أ', 'ا');
        putAlias(STATIC_FA_GEOMETRY, 'إ', 'ا');
        putAlias(STATIC_FA_GEOMETRY, 'ء', 'ا');
        putAlias(STATIC_FA_GEOMETRY, 'ث', 'ت');
        putAlias(STATIC_FA_GEOMETRY, 'ة', 'ت');
        putAlias(STATIC_FA_GEOMETRY, 'ژ', 'ز');
        putAlias(STATIC_FA_GEOMETRY, 'ذ', 'د');
        putAlias(STATIC_FA_GEOMETRY, 'ئ', 'ی');
        putAlias(STATIC_FA_GEOMETRY, 'ؤ', 'و');
        putAlias(STATIC_FA_GEOMETRY, '\u200C', 'پ');

        // English QWERTY layout from res/xml/kbd_qwerty.xml (row 1 staggered +0.5)
        String[] enRows = { "qwertyuiop", "asdfghjkl", "zxcvbnm" };
        float[] enOffsets = { 0.5f, 1.0f, 2.0f };
        for (int r = 0; r < enRows.length; r++) {
            String row = enRows[r];
            for (int c = 0; c < row.length(); c++) {
                char ch = row.charAt(c);
                STATIC_EN_GEOMETRY.put(ch, new KeyGeometry(ch, c + enOffsets[r], r + 0.5f, 0f, 0f, 1f, 1f));
            }
        }

        buildAdjacencyMap(STATIC_FA_GEOMETRY, STATIC_FA_ADJ);
        buildAdjacencyMap(STATIC_EN_GEOMETRY, STATIC_EN_ADJ);
    }

    private static void putAlias(Map<Character, KeyGeometry> map, char alias, char target) {
        KeyGeometry tg = map.get(target);
        if (tg != null) {
            map.put(alias, new KeyGeometry(alias, tg.normX, tg.normY,
                    tg.rawCenterX, tg.rawCenterY, tg.rawWidth, tg.rawHeight));
        }
    }

    private static void buildAdjacencyMap(final Map<Character, KeyGeometry> geoMap,
                                          final Map<Character, char[]> outAdj) {
        outAdj.clear();
        List<Map.Entry<Character, KeyGeometry>> entries =
                new ArrayList<Map.Entry<Character, KeyGeometry>>(geoMap.entrySet());
        for (Map.Entry<Character, KeyGeometry> src : entries) {
            final char c = src.getKey();
            final KeyGeometry gA = src.getValue();
            List<Map.Entry<Character, Float>> neighbors = new ArrayList<Map.Entry<Character, Float>>();
            for (Map.Entry<Character, KeyGeometry> dst : entries) {
                char other = dst.getKey();
                if (other == c) continue;
                KeyGeometry gB = dst.getValue();
                float dist = (float) Math.hypot(gA.normX - gB.normX, gA.normY - gB.normY);
                if (dist <= 1.75f) {
                    neighbors.add(new java.util.AbstractMap.SimpleEntry<Character, Float>(other, dist));
                }
            }
            Collections.sort(neighbors, new Comparator<Map.Entry<Character, Float>>() {
                @Override
                public int compare(Map.Entry<Character, Float> a, Map.Entry<Character, Float> b) {
                    return Float.compare(a.getValue(), b.getValue());
                }
            });
            int limit = Math.min(10, neighbors.size());
            char[] arr = new char[limit];
            for (int i = 0; i < limit; i++) {
                arr[i] = neighbors.get(i).getKey();
            }
            outAdj.put(c, arr);
        }
    }

    private volatile Map<Character, KeyGeometry> mLiveFaGeometry = STATIC_FA_GEOMETRY;
    private volatile Map<Character, KeyGeometry> mLiveEnGeometry = STATIC_EN_GEOMETRY;
    private volatile Map<Character, char[]> mLiveFaAdj = STATIC_FA_ADJ;
    private volatile Map<Character, char[]> mLiveEnAdj = STATIC_EN_ADJ;
    private volatile Map<Character, KeyGeometry> mCurrentLivePixels = Collections.emptyMap();

    private volatile float mAvgKeyWidth = 100f;
    private volatile float mAvgKeyHeight = 120f;

    private final float[] mNextPriors = new float[NEXT_LETTERS_ARRAY_SIZE];
    private volatile float mZwnjPrior = 0f;
    private volatile boolean mHasPriors = false;

    // Personal EMA thumb drift calibration in key units
    private volatile float mBiasXRatio = 0f;
    private volatile float mBiasYRatio = 0f;

    private volatile Boolean mEnabledOverride = null;

    // Reusable working buffers on UI thread for zero-allocation touch decoding
    private final int[] mCandidateIndices = new int[32];
    private final float[] mCandidateScores = new float[32];
    private final int[] mCandidateRawDists = new int[32];

    public boolean isEnabled() {
        Boolean ov = mEnabledOverride;
        if (ov != null) return ov.booleanValue();
        return LatinIME.sKeyboardSettings == null || LatinIME.sKeyboardSettings.smartTouchEnabled;
    }

    public void setEnabledForTest(Boolean enabled) {
        mEnabledOverride = enabled;
    }

    public void resetForTest() {
        mEnabledOverride = null;
        mBiasXRatio = 0f;
        mBiasYRatio = 0f;
        Arrays.fill(mNextPriors, 0f);
        mZwnjPrior = 0f;
        mHasPriors = false;
        mLiveFaGeometry = STATIC_FA_GEOMETRY;
        mLiveEnGeometry = STATIC_EN_GEOMETRY;
        mLiveFaAdj = STATIC_FA_ADJ;
        mLiveEnAdj = STATIC_EN_ADJ;
        mCurrentLivePixels = Collections.emptyMap();
    }

    public static char normalizeCharForLayout(int code) {
        if (code <= 0) return 0;
        char c = Character.toLowerCase((char) code);
        switch (c) {
            case '\u064A':
            case '\u0649':
                return '\u06CC';
            case '\u0643':
                return '\u06A9';
            case '\u06C0':
            case '\u06C1':
            case '\u06C2':
                return '\u0647';
            default:
                return c;
        }
    }

    public static boolean isVariantPair(char a, char b) {
        if (a == b) return true;
        return (isAlefGroup(a) && isAlefGroup(b))
                || ((a == 'ت' || a == 'ث' || a == 'ة') && (b == 'ت' || b == 'ث' || b == 'ة'))
                || ((a == 'ز' || a == 'ژ') && (b == 'ز' || b == 'ژ'))
                || ((a == 'د' || a == 'ذ') && (b == 'د' || b == 'ذ'))
                || ((a == 'ی' || a == 'ئ') && (b == 'ی' || b == 'ئ'))
                || ((a == 'و' || a == 'ؤ') && (b == 'و' || b == 'ؤ'));
    }

    private static boolean isAlefGroup(char c) {
        return c == 'ا' || c == 'آ' || c == 'أ' || c == 'إ' || c == 'ء';
    }

    /**
     * Updates live spatial geometry when a main keyboard layout is loaded.
     * Skips small mini-popup keyboards (< 20 keys).
     */
    public synchronized void updateLayout(Key[] keys, boolean isPersian) {
        if (keys == null || keys.length < 20) return;

        float sumW = 0f;
        float sumH = 0f;
        int count = 0;
        for (Key k : keys) {
            if (k != null && k.codes != null && k.codes.length > 0 && k.codes[0] > 32 && !k.modifier) {
                sumW += Math.max(1, k.width);
                sumH += Math.max(1, k.height);
                count++;
            }
        }
        if (count == 0) return;

        float avgW = sumW / count;
        float avgH = sumH / count;
        mAvgKeyWidth = avgW;
        mAvgKeyHeight = avgH;

        Map<Character, KeyGeometry> newGeo = new HashMap<Character, KeyGeometry>();
        for (Key k : keys) {
            if (k == null || k.codes == null || k.codes.length == 0) continue;
            int code = k.codes[0];
            if (code <= 32) continue;
            char ch = normalizeCharForLayout(code);
            float cx = k.x + k.width * 0.5f;
            float cy = k.y + k.height * 0.5f;
            KeyGeometry g = new KeyGeometry(ch, cx / avgW, cy / avgH, cx, cy, k.width, k.height);
            newGeo.put(ch, g);

            // Map popup alternate characters to the same key coordinate
            if (k.popupCharacters != null) {
                for (int i = 0; i < k.popupCharacters.length(); i++) {
                    char pc = normalizeCharForLayout(k.popupCharacters.charAt(i));
                    if (pc > 32 && Character.isLetter(pc) && !newGeo.containsKey(pc)) {
                        newGeo.put(pc, new KeyGeometry(pc, cx / avgW, cy / avgH, cx, cy, k.width, k.height));
                    }
                }
            }
        }

        if (isPersian) {
            // Preserve popup aliases if popupCharacters wasn't populated
            if (!newGeo.containsKey('آ')) putAlias(newGeo, 'آ', 'ا');
            if (!newGeo.containsKey('ث')) putAlias(newGeo, 'ث', 'ت');
            if (!newGeo.containsKey('ژ')) putAlias(newGeo, 'ژ', 'ز');
            if (!newGeo.containsKey('ذ')) putAlias(newGeo, 'ذ', 'د');
            if (!newGeo.containsKey('ئ')) putAlias(newGeo, 'ئ', 'ی');
            if (!newGeo.containsKey('ؤ')) putAlias(newGeo, 'ؤ', 'و');

            Map<Character, char[]> adj = new HashMap<Character, char[]>();
            buildAdjacencyMap(newGeo, adj);
            mLiveFaGeometry = newGeo;
            mLiveFaAdj = adj;
        } else {
            Map<Character, char[]> adj = new HashMap<Character, char[]>();
            buildAdjacencyMap(newGeo, adj);
            mLiveEnGeometry = newGeo;
            mLiveEnAdj = adj;
        }
        mCurrentLivePixels = newGeo;
    }

    public float getKeyDistanceNorm(char a, char b, boolean isPersian) {
        char ca = normalizeCharForLayout(a);
        char cb = normalizeCharForLayout(b);
        if (ca == cb) return 0.0f;
        if (isPersian && isVariantPair(ca, cb)) return 0.15f;

        Map<Character, KeyGeometry> geo = isPersian ? mLiveFaGeometry : mLiveEnGeometry;
        KeyGeometry gA = geo.get(ca);
        KeyGeometry gB = geo.get(cb);
        if (gA == null || gB == null) {
            Map<Character, KeyGeometry> fallback = isPersian ? STATIC_FA_GEOMETRY : STATIC_EN_GEOMETRY;
            gA = fallback.get(ca);
            gB = fallback.get(cb);
        }
        if (gA == null || gB == null) return 3.5f;
        return (float) Math.hypot(gA.normX - gB.normX, gA.normY - gB.normY);
    }

    public boolean isSpatiallyClose(char a, char b, boolean isPersian) {
        return getKeyDistanceNorm(a, b, isPersian) <= 1.55f;
    }

    public char[] getAdjacentChars(char c, boolean isPersian, int maxCount) {
        char nc = normalizeCharForLayout(c);
        Map<Character, char[]> adj = isPersian ? mLiveFaAdj : mLiveEnAdj;
        char[] res = adj.get(nc);
        if (res == null) {
            adj = isPersian ? STATIC_FA_ADJ : STATIC_EN_ADJ;
            res = adj.get(nc);
        }
        if (res == null) return new char[0];
        if (res.length <= maxCount) return res;
        return Arrays.copyOf(res, maxCount);
    }

    public void updateNextLetterPriors(int[] frequencies) {
        if (frequencies == null) {
            Arrays.fill(mNextPriors, 0f);
            mZwnjPrior = 0f;
            mHasPriors = false;
            return;
        }
        int maxVal = 0;
        int len = Math.min(frequencies.length, NEXT_LETTERS_ARRAY_SIZE);
        for (int i = 0; i < len; i++) {
            if (frequencies[i] > maxVal) {
                maxVal = frequencies[i];
            }
        }
        if (maxVal <= 0) {
            Arrays.fill(mNextPriors, 0f);
            mZwnjPrior = 0f;
            mHasPriors = false;
            return;
        }
        float denom = Math.max(40.0f, (float) maxVal);
        for (int i = 0; i < len; i++) {
            int f = frequencies[i];
            mNextPriors[i] = f > 0 ? Math.min(1.0f, f / denom) : 0f;
        }
        if (len < NEXT_LETTERS_ARRAY_SIZE) {
            Arrays.fill(mNextPriors, len, NEXT_LETTERS_ARRAY_SIZE, 0f);
        }
        mHasPriors = true;
    }

    public void setZwnjPrior(float prior) {
        mZwnjPrior = Math.max(0f, Math.min(1f, prior));
    }

    public float getNextLetterPrior(int charCode) {
        if (!mHasPriors) return 0f;
        if (charCode == 0x200C) return mZwnjPrior;
        char norm = normalizeCharForLayout(charCode);
        if (norm > 0 && norm < NEXT_LETTERS_ARRAY_SIZE) {
            return mNextPriors[norm];
        }
        if (charCode > 0 && charCode < NEXT_LETTERS_ARRAY_SIZE) {
            return mNextPriors[charCode];
        }
        return 0f;
    }

    public boolean hasActivePriors() {
        return mHasPriors;
    }

    /**
     * Learns systematic personal thumb offset via bounded EMA from accepted words.
     */
    public void learnFromWord(WordComposer composer, CharSequence committedWord) {
        if (!isEnabled() || composer == null || committedWord == null) return;
        int len = Math.min(composer.size(), committedWord.length());
        if (len <= 0) return;
        for (int i = 0; i < len; i++) {
            int tx = composer.getTouchXAt(i);
            int ty = composer.getTouchYAt(i);
            if (tx != LatinKeyboardBaseView.NOT_A_TOUCH_COORDINATE
                    && ty != LatinKeyboardBaseView.NOT_A_TOUCH_COORDINATE) {
                recordTouchSample(committedWord.charAt(i), tx, ty);
            }
        }
    }

    public void recordTouchSample(int expectedChar, int rawX, int rawY) {
        if (!isEnabled() || expectedChar <= 32) return;
        char nc = normalizeCharForLayout(expectedChar);
        KeyGeometry g = mCurrentLivePixels.get(nc);
        if (g == null || g.rawWidth <= 0f || g.rawHeight <= 0f) return;

        float errX = (rawX - g.rawCenterX) / g.rawWidth;
        float errY = (rawY - g.rawCenterY) / g.rawHeight;

        // Ignore outliers (slides, wrong taps)
        if (Math.abs(errX) > 0.65f || Math.abs(errY) > 0.65f) return;

        mBiasXRatio = clamp(mBiasXRatio * (1f - BIAS_EMA_ALPHA) + errX * BIAS_EMA_ALPHA,
                -MAX_BIAS_RATIO, MAX_BIAS_RATIO);
        mBiasYRatio = clamp(mBiasYRatio * (1f - BIAS_EMA_ALPHA) + errY * BIAS_EMA_ALPHA,
                -MAX_BIAS_RATIO, MAX_BIAS_RATIO);
    }

    public float getBiasXRatio() {
        return mBiasXRatio;
    }

    public float getBiasYRatio() {
        return mBiasYRatio;
    }

    private static float clamp(float val, float min, float max) {
        return Math.max(min, Math.min(max, val));
    }

    /**
     * Decodes a touch point into the most probable primary key index and fills {@code allKeys}
     * with surrounding candidate keycodes sorted by Bayesian spatial-linguistic score.
     *
     * @return key index in {@code keys}, or {@link LatinKeyboardBaseView#NOT_A_KEY} if none
     */
    public int detectKeyIndexAndNearbyCodes(Keyboard keyboard, Key[] keys,
            int touchX, int touchY, int[] nearestKeyIndices,
            boolean proximityCorrectOn, int proximityThresholdSquare, int[] allKeys) {
        if (keys == null || nearestKeyIndices == null) {
            return LatinKeyboardBaseView.NOT_A_KEY;
        }

        int geometricIndex = LatinKeyboardBaseView.NOT_A_KEY;
        float geometricNormDistSq = Float.MAX_VALUE;
        for (int i = 0; i < nearestKeyIndices.length; i++) {
            int idx = nearestKeyIndices[i];
            if (idx < 0 || idx >= keys.length) continue;
            Key k = keys[idx];
            if (k.isInside(touchX, touchY)) {
                geometricIndex = idx;
                float cx = k.x + k.width * 0.5f;
                float cy = k.y + k.height * 0.5f;
                float dx = (touchX - cx) / Math.max(1f, k.width * 0.5f);
                float dy = (touchY - cy) / Math.max(1f, k.height * 0.5f);
                geometricNormDistSq = dx * dx + dy * dy;
                break;
            }
        }

        // Preserve non-letter functional keys (Shift, Delete, Enter, Mode), except check Spacebar top edge
        if (geometricIndex != LatinKeyboardBaseView.NOT_A_KEY) {
            Key geoKey = keys[geometricIndex];
            int primary = (geoKey.codes != null && geoKey.codes.length > 0) ? geoKey.codes[0] : 0;
            if (primary == LatinIME.ASCII_SPACE) {
                if (mHasPriors && (touchY - geoKey.y) <= geoKey.height * 0.15f) {
                    int rescued = findBottomRowLetterRescue(keys, nearestKeyIndices, touchX, touchY);
                    if (rescued != LatinKeyboardBaseView.NOT_A_KEY) {
                        fillAllKeysFromCandidate(keys, rescued, allKeys);
                        return rescued;
                    }
                }
                return geometricIndex;
            }
            if (primary <= 32 || geoKey.modifier) {
                return geometricIndex;
            }
        }

        // Bias-compensated coordinates
        float adjX = touchX - mBiasXRatio * mAvgKeyWidth;
        float adjY = touchY - (mBiasYRatio + DEFAULT_THUMB_Y_BIAS) * mAvgKeyHeight;

        int candCount = 0;
        int bestBayesIndex = LatinKeyboardBaseView.NOT_A_KEY;
        float bestBayesScore = -Float.MAX_VALUE;
        float bestBayesNormDistSq = Float.MAX_VALUE;

        int closestRawIndex = LatinKeyboardBaseView.NOT_A_KEY;
        int closestRawDist = proximityThresholdSquare + 1;

        for (int i = 0; i < nearestKeyIndices.length; i++) {
            int idx = nearestKeyIndices[i];
            if (idx < 0 || idx >= keys.length) continue;
            final Key key = keys[idx];
            if (key.codes == null || key.codes.length == 0) continue;

            final boolean isInside = (idx == geometricIndex) || key.isInside(touchX, touchY);
            final int rawDist = key.squaredDistanceFrom(touchX, touchY);

            if (key.codes[0] <= 32 || key.modifier) {
                if (isInside && geometricIndex == LatinKeyboardBaseView.NOT_A_KEY) {
                    geometricIndex = idx;
                }
                continue;
            }

            float cx = key.x + key.width * 0.5f;
            float cy = key.y + key.height * 0.5f;
            float dx = (adjX - cx) / Math.max(1f, key.width * 0.5f);
            float dy = (adjY - cy) / Math.max(1f, key.height * 0.5f);
            float normDistSq = dx * dx + dy * dy;

            boolean withinProx = (proximityCorrectOn && rawDist < proximityThresholdSquare)
                    || isInside || normDistSq <= 3.6f;
            if (!withinProx) continue;

            if (rawDist < closestRawDist) {
                closestRawDist = rawDist;
                closestRawIndex = idx;
            }

            float spatialScore = -normDistSq * SPATIAL_WEIGHT;
            float prior = getNextLetterPrior(key.codes[0]);
            float bayesScore = spatialScore + prior * PRIOR_WEIGHT;

            if (bayesScore > bestBayesScore) {
                bestBayesScore = bayesScore;
                bestBayesIndex = idx;
                bestBayesNormDistSq = normDistSq;
            }

            if (candCount < mCandidateIndices.length) {
                mCandidateIndices[candCount] = idx;
                mCandidateScores[candCount] = bayesScore;
                mCandidateRawDists[candCount] = rawDist;
                candCount++;
            }
        }

        // Populate allKeys[] sorted by Bayesian score descending
        if (allKeys != null && candCount > 0) {
            // Simple insertion sort for tiny N (<= 16)
            for (int i = 1; i < candCount; i++) {
                int cIdx = mCandidateIndices[i];
                float cScore = mCandidateScores[i];
                int cRaw = mCandidateRawDists[i];
                int j = i - 1;
                while (j >= 0 && mCandidateScores[j] < cScore) {
                    mCandidateIndices[j + 1] = mCandidateIndices[j];
                    mCandidateScores[j + 1] = mCandidateScores[j];
                    mCandidateRawDists[j + 1] = mCandidateRawDists[j];
                    j--;
                }
                mCandidateIndices[j + 1] = cIdx;
                mCandidateScores[j + 1] = cScore;
                mCandidateRawDists[j + 1] = cRaw;
            }

            int pos = 0;
            for (int i = 0; i < candCount && pos < allKeys.length; i++) {
                int[] kCodes = keys[mCandidateIndices[i]].codes;
                for (int kCode : kCodes) {
                    if (kCode <= 32) continue;
                    boolean dup = false;
                    for (int p = 0; p < pos; p++) {
                        if (allKeys[p] == kCode) {
                            dup = true;
                            break;
                        }
                    }
                    if (!dup && pos < allKeys.length) {
                        allKeys[pos++] = kCode;
                    }
                }
            }
        }

        // Core protection rule: never override an unmistakable dead-center tap
        if (geometricIndex != LatinKeyboardBaseView.NOT_A_KEY) {
            if (geometricNormDistSq < INNER_CORE_NORM_DIST_SQ) {
                return geometricIndex;
            }
            if (bestBayesIndex != LatinKeyboardBaseView.NOT_A_KEY && bestBayesNormDistSq <= 2.1f) {
                return bestBayesIndex;
            }
            return geometricIndex;
        }

        if (bestBayesIndex != LatinKeyboardBaseView.NOT_A_KEY && bestBayesNormDistSq <= 2.4f) {
            return bestBayesIndex;
        }
        return closestRawIndex;
    }

    private int findBottomRowLetterRescue(Key[] keys, int[] nearestKeyIndices, int touchX, int touchY) {
        int bestIdx = LatinKeyboardBaseView.NOT_A_KEY;
        float bestPrior = 0.25f;
        for (int idx : nearestKeyIndices) {
            if (idx < 0 || idx >= keys.length) continue;
            Key k = keys[idx];
            if (k.codes == null || k.codes.length == 0 || k.codes[0] <= 32 || k.modifier) continue;
            float cx = k.x + k.width * 0.5f;
            float bottom = k.y + k.height;
            if (Math.abs(touchX - cx) <= k.width * 0.52f && (touchY - bottom) <= k.height * 0.35f) {
                float p = getNextLetterPrior(k.codes[0]);
                if (p > bestPrior) {
                    bestPrior = p;
                    bestIdx = idx;
                }
            }
        }
        return bestIdx;
    }

    private void fillAllKeysFromCandidate(Key[] keys, int idx, int[] allKeys) {
        if (allKeys == null || idx < 0 || idx >= keys.length) return;
        int[] kCodes = keys[idx].codes;
        if (kCodes == null) return;
        int n = Math.min(kCodes.length, allKeys.length);
        System.arraycopy(kCodes, 0, allKeys, 0, n);
    }
}
