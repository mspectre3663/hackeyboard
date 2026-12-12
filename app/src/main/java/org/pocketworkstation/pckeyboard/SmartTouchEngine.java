package org.pocketworkstation.pckeyboard;

import android.content.Context;
import android.content.SharedPreferences;
import android.preference.PreferenceManager;

import org.pocketworkstation.pckeyboard.Keyboard.Key;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Bayesian spatial touch decoder, continuous touch-to-word fusion scorer, dynamic hit-target
 * adapter, and per-language keyboard-geometry engine inspired by modern Gboard and iOS
 * touch-model keyboards.
 *
 * <p>Core capabilities:
 * <ul>
 *   <li>Live 2D spatial layout geometry map + static Persian/English QWERTY fallback (protected against non-alphabet symbol/phone layouts)</li>
 *   <li>Full-Unicode (including Persian 0x0600..0x06FF) next-letter language prior table + ZWNJ support</li>
 *   <li>2D Gaussian spatial likelihood + bounded dynamic hitbox expansion on key borders</li>
 *   <li>Continuous touch-coordinate substitution cost for word-level Bayesian auto-correction</li>
 *   <li>Spacebar top-edge anti-misfire while composing on alphabet keyboards</li>
 *   <li>Separate per-language (Persian / English) EMA personal thumb drift calibration with persistence</li>
 * </ul>
 */
public class SmartTouchEngine {
    public static final int NEXT_LETTERS_ARRAY_SIZE = 2048;

    private static final String PREF_FA_BIAS_X = "smart_touch_fa_bias_x";
    private static final String PREF_FA_BIAS_Y = "smart_touch_fa_bias_y";
    private static final String PREF_EN_BIAS_X = "smart_touch_en_bias_x";
    private static final String PREF_EN_BIAS_Y = "smart_touch_en_bias_y";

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

    private static final char[] EMPTY_CHAR_ARRAY = new char[0];

    private static final class GeoTables {
        final KeyGeometry[] asciiGeo = new KeyGeometry[128];
        final KeyGeometry[] arabicGeo = new KeyGeometry[256];
        KeyGeometry zwnjGeo;
        final char[][] asciiAdj = new char[128][];
        final char[][] arabicAdj = new char[256][];
        final Map<Character, KeyGeometry> mapGeo;
        final Map<Character, char[]> mapAdj;
        final boolean isEmpty;

        GeoTables(Map<Character, KeyGeometry> geo, Map<Character, char[]> adj) {
            this.mapGeo = geo;
            this.mapAdj = adj;
            this.isEmpty = geo.isEmpty();
            for (Map.Entry<Character, KeyGeometry> e : geo.entrySet()) {
                char ch = e.getKey();
                if (ch < 128) {
                    asciiGeo[ch] = e.getValue();
                } else if (ch >= 0x0600 && ch <= 0x06FF) {
                    arabicGeo[ch - 0x0600] = e.getValue();
                } else if (ch == '\u200C') {
                    zwnjGeo = e.getValue();
                }
            }
            if (adj != null) {
                for (Map.Entry<Character, char[]> e : adj.entrySet()) {
                    char ch = e.getKey();
                    if (ch < 128) {
                        asciiAdj[ch] = e.getValue();
                    } else if (ch >= 0x0600 && ch <= 0x06FF) {
                        arabicAdj[ch - 0x0600] = e.getValue();
                    }
                }
            }
        }

        KeyGeometry getGeo(char ch) {
            if (ch < 128) return asciiGeo[ch];
            if (ch >= 0x0600 && ch <= 0x06FF) return arabicGeo[ch - 0x0600];
            if (ch == '\u200C') return zwnjGeo;
            return mapGeo.get(ch);
        }

        char[] getAdj(char ch) {
            if (ch < 128) return asciiAdj[ch];
            if (ch >= 0x0600 && ch <= 0x06FF) return arabicAdj[ch - 0x0600];
            return mapAdj != null ? mapAdj.get(ch) : null;
        }
    }

    private static final Map<Character, KeyGeometry> STATIC_FA_GEOMETRY = new HashMap<Character, KeyGeometry>();
    private static final Map<Character, KeyGeometry> STATIC_EN_GEOMETRY = new HashMap<Character, KeyGeometry>();
    private static final Map<Character, char[]> STATIC_FA_ADJ = new HashMap<Character, char[]>();
    private static final Map<Character, char[]> STATIC_EN_ADJ = new HashMap<Character, char[]>();
    private static final GeoTables STATIC_FA_TABLES;
    private static final GeoTables STATIC_EN_TABLES;
    private static final GeoTables EMPTY_TABLES = new GeoTables(
            Collections.<Character, KeyGeometry>emptyMap(),
            Collections.<Character, char[]>emptyMap());

    static {
        initStaticGeometries();
        STATIC_FA_TABLES = new GeoTables(STATIC_FA_GEOMETRY, STATIC_FA_ADJ);
        STATIC_EN_TABLES = new GeoTables(STATIC_EN_GEOMETRY, STATIC_EN_ADJ);
    }

    private static void initStaticGeometries() {
        // Persian layout from res/xml-fa/kbd_qwerty.xml
        String[] faRows = {
            "ضصقفغعهخحج",
            "شسیبلاتنمچ",
            "ظطزردپوکگ"
        };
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

    private volatile GeoTables mLiveFaTables = STATIC_FA_TABLES;
    private volatile GeoTables mLiveEnTables = STATIC_EN_TABLES;
    private volatile GeoTables mFaLivePixTables = EMPTY_TABLES;
    private volatile GeoTables mEnLivePixTables = EMPTY_TABLES;

    private volatile boolean mCurrentLayoutIsAlphabet = true;
    private volatile boolean mCurrentLayoutIsPersian = false;

    private volatile float mFaAvgKeyWidth = 100f;
    private volatile float mFaAvgKeyHeight = 120f;
    private volatile float mEnAvgKeyWidth = 100f;
    private volatile float mEnAvgKeyHeight = 120f;

    private final float[] mNextPriors = new float[NEXT_LETTERS_ARRAY_SIZE];
    private volatile float mZwnjPrior = 0f;
    private volatile boolean mHasPriors = false;

    // Separate per-language personal EMA thumb drift calibration in key units
    private volatile float mFaBiasXRatio = 0f;
    private volatile float mFaBiasYRatio = 0f;
    private volatile float mEnBiasXRatio = 0f;
    private volatile float mEnBiasYRatio = 0f;
    private volatile boolean mBiasesLoaded = false;
    private int mLearnSampleCount = 0;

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
        mFaBiasXRatio = 0f;
        mFaBiasYRatio = 0f;
        mEnBiasXRatio = 0f;
        mEnBiasYRatio = 0f;
        mBiasesLoaded = false;
        mLearnSampleCount = 0;
        Arrays.fill(mNextPriors, 0f);
        mZwnjPrior = 0f;
        mHasPriors = false;
        mLiveFaTables = STATIC_FA_TABLES;
        mLiveEnTables = STATIC_EN_TABLES;
        mFaLivePixTables = EMPTY_TABLES;
        mEnLivePixTables = EMPTY_TABLES;
        mCurrentLayoutIsAlphabet = true;
        mCurrentLayoutIsPersian = false;
    }

    public void loadBiasesIfNeeded(Context context) {
        if (mBiasesLoaded || context == null) return;
        mBiasesLoaded = true;
        try {
            SharedPreferences sp = PreferenceManager.getDefaultSharedPreferences(context.getApplicationContext());
            mFaBiasXRatio = clamp(sp.getFloat(PREF_FA_BIAS_X, 0f), -MAX_BIAS_RATIO, MAX_BIAS_RATIO);
            mFaBiasYRatio = clamp(sp.getFloat(PREF_FA_BIAS_Y, 0f), -MAX_BIAS_RATIO, MAX_BIAS_RATIO);
            mEnBiasXRatio = clamp(sp.getFloat(PREF_EN_BIAS_X, 0f), -MAX_BIAS_RATIO, MAX_BIAS_RATIO);
            mEnBiasYRatio = clamp(sp.getFloat(PREF_EN_BIAS_Y, 0f), -MAX_BIAS_RATIO, MAX_BIAS_RATIO);
        } catch (Throwable ignored) {
        }
    }

    public void persistBiases(Context context) {
        if (context == null) return;
        try {
            SharedPreferences sp = PreferenceManager.getDefaultSharedPreferences(context.getApplicationContext());
            sp.edit()
                    .putFloat(PREF_FA_BIAS_X, mFaBiasXRatio)
                    .putFloat(PREF_FA_BIAS_Y, mFaBiasYRatio)
                    .putFloat(PREF_EN_BIAS_X, mEnBiasXRatio)
                    .putFloat(PREF_EN_BIAS_Y, mEnBiasYRatio)
                    .apply();
        } catch (Throwable ignored) {
        }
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
     * Updates live spatial geometry when a main alphabet keyboard layout is loaded.
     * Protects letter geometry from being overwritten by symbol, phone, or mini-popup layouts.
     */
    public synchronized void updateLayout(Key[] keys, boolean isPersian) {
        if (keys == null || keys.length < 20) {
            mCurrentLayoutIsAlphabet = false;
            return;
        }

        int letterCount = 0;
        float sumW = 0f;
        float sumH = 0f;
        int count = 0;
        for (Key k : keys) {
            if (k != null && k.codes != null && k.codes.length > 0 && k.codes[0] > 32 && !k.modifier) {
                sumW += Math.max(1, k.width);
                sumH += Math.max(1, k.height);
                count++;
                if (Character.isLetter(k.codes[0])) {
                    letterCount++;
                }
            }
        }
        if (count == 0 || letterCount < 18) {
            // Non-alphabet keyboard (e.g. ?123 symbols or phone pad): preserve letter geometry!
            mCurrentLayoutIsAlphabet = false;
            updateNextLetterPriors(null);
            return;
        }

        mCurrentLayoutIsAlphabet = true;
        mCurrentLayoutIsPersian = isPersian;

        float avgW = sumW / count;
        float avgH = sumH / count;
        if (isPersian) {
            mFaAvgKeyWidth = avgW;
            mFaAvgKeyHeight = avgH;
        } else {
            mEnAvgKeyWidth = avgW;
            mEnAvgKeyHeight = avgH;
        }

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
            if (!newGeo.containsKey('آ')) putAlias(newGeo, 'آ', 'ا');
            if (!newGeo.containsKey('ث')) putAlias(newGeo, 'ث', 'ت');
            if (!newGeo.containsKey('ژ')) putAlias(newGeo, 'ژ', 'ز');
            if (!newGeo.containsKey('ذ')) putAlias(newGeo, 'ذ', 'د');
            if (!newGeo.containsKey('ئ')) putAlias(newGeo, 'ئ', 'ی');
            if (!newGeo.containsKey('ؤ')) putAlias(newGeo, 'ؤ', 'و');
            if (!newGeo.containsKey('\u200C')) putAlias(newGeo, '\u200C', 'پ');

            Map<Character, char[]> adj = new HashMap<Character, char[]>();
            buildAdjacencyMap(newGeo, adj);
            GeoTables liveTables = new GeoTables(newGeo, adj);
            mLiveFaTables = liveTables;
            mFaLivePixTables = liveTables;
        } else {
            Map<Character, char[]> adj = new HashMap<Character, char[]>();
            buildAdjacencyMap(newGeo, adj);
            GeoTables liveTables = new GeoTables(newGeo, adj);
            mLiveEnTables = liveTables;
            mEnLivePixTables = liveTables;
        }
    }

    public boolean isCurrentLayoutAlphabet() {
        return mCurrentLayoutIsAlphabet;
    }

    public float getKeyDistanceNorm(char a, char b, boolean isPersian) {
        char ca = normalizeCharForLayout(a);
        char cb = normalizeCharForLayout(b);
        if (ca == cb) return 0.0f;
        if (isPersian && isVariantPair(ca, cb)) return 0.15f;

        GeoTables tables = isPersian ? mLiveFaTables : mLiveEnTables;
        KeyGeometry gA = tables.getGeo(ca);
        KeyGeometry gB = tables.getGeo(cb);
        if (gA == null || gB == null) {
            GeoTables fallback = isPersian ? STATIC_FA_TABLES : STATIC_EN_TABLES;
            gA = fallback.getGeo(ca);
            gB = fallback.getGeo(cb);
        }
        if (gA == null || gB == null) return 3.5f;
        float dx = gA.normX - gB.normX;
        float dy = gA.normY - gB.normY;
        return (float) Math.sqrt(dx * dx + dy * dy);
    }

    public boolean isSpatiallyClose(char a, char b, boolean isPersian) {
        char ca = normalizeCharForLayout(a);
        char cb = normalizeCharForLayout(b);
        if (ca == cb) return true;
        if (isPersian && isVariantPair(ca, cb)) return true;

        GeoTables tables = isPersian ? mLiveFaTables : mLiveEnTables;
        KeyGeometry gA = tables.getGeo(ca);
        KeyGeometry gB = tables.getGeo(cb);
        if (gA == null || gB == null) {
            GeoTables fallback = isPersian ? STATIC_FA_TABLES : STATIC_EN_TABLES;
            gA = fallback.getGeo(ca);
            gB = fallback.getGeo(cb);
        }
        if (gA == null || gB == null) return false;
        float dx = gA.normX - gB.normX;
        float dy = gA.normY - gB.normY;
        return (dx * dx + dy * dy) <= (1.55f * 1.55f);
    }

    /**
     * Computes a continuous spatial edit substitution cost directly from recorded (touchX, touchY)
     * coordinates to the candidate character {@code expectedChar}'s key center.
     *
     * @return cost in [0.10, 0.90], or -1f if touch coordinates or live pixel geometry are unavailable
     */
    public float getTouchSubstitutionCost(int touchX, int touchY, char expectedChar, boolean isPersian) {
        if (!isEnabled()
                || touchX == LatinKeyboardBaseView.NOT_A_TOUCH_COORDINATE
                || touchY == LatinKeyboardBaseView.NOT_A_TOUCH_COORDINATE) {
            return -1f;
        }
        GeoTables pix = isPersian ? mFaLivePixTables : mEnLivePixTables;
        if (pix.isEmpty) return -1f;

        char norm = normalizeCharForLayout(expectedChar);
        KeyGeometry g = pix.getGeo(norm);
        if (g == null || g.rawWidth <= 0f || g.rawHeight <= 0f) return -1f;

        float avgW = isPersian ? mFaAvgKeyWidth : mEnAvgKeyWidth;
        float avgH = isPersian ? mFaAvgKeyHeight : mEnAvgKeyHeight;
        float biasX = isPersian ? mFaBiasXRatio : mEnBiasXRatio;
        float biasY = isPersian ? mFaBiasYRatio : mEnBiasYRatio;

        float adjX = touchX - biasX * avgW;
        float adjY = touchY - (biasY + DEFAULT_THUMB_Y_BIAS) * avgH;

        float dx = (adjX - g.rawCenterX) / Math.max(1f, g.rawWidth * 0.5f);
        float dy = (adjY - g.rawCenterY) / Math.max(1f, g.rawHeight * 0.5f);
        float normDistSq = dx * dx + dy * dy;
        if (normDistSq > 2.45f * 2.45f) {
            return -1f;
        }
        float normDist = (float) Math.sqrt(normDistSq);

        if (normDist <= 1.0f) {
            return 0.10f + 0.14f * normDist; // 0.10 .. 0.24
        } else if (normDist <= 1.65f) {
            return 0.24f + 0.20f * (normDist - 1.0f); // 0.24 .. 0.37
        } else {
            return 0.37f + 0.30f * (normDist - 1.65f); // 0.37 .. 0.61
        }
    }

    public char[] getAdjacentChars(char c, boolean isPersian, int maxCount) {
        char nc = normalizeCharForLayout(c);
        GeoTables tables = isPersian ? mLiveFaTables : mLiveEnTables;
        char[] res = tables.getAdj(nc);
        if (res == null) {
            GeoTables fallback = isPersian ? STATIC_FA_TABLES : STATIC_EN_TABLES;
            res = fallback.getAdj(nc);
        }
        if (res == null) return EMPTY_CHAR_ARRAY;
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
     * Learns systematic personal thumb offset via bounded per-language EMA from accepted words.
     */
    public void learnFromWord(WordComposer composer, CharSequence committedWord) {
        learnFromWord(null, composer, committedWord);
    }

    public void learnFromWord(Context context, WordComposer composer, CharSequence committedWord) {
        if (!isEnabled() || composer == null || committedWord == null) return;
        int len = Math.min(composer.size(), committedWord.length());
        if (len <= 0) return;
        boolean wordIsPersian = FontUtils.containsPersian(committedWord) || mCurrentLayoutIsPersian;
        boolean updated = false;
        for (int i = 0; i < len; i++) {
            int tx = composer.getTouchXAt(i);
            int ty = composer.getTouchYAt(i);
            if (tx != LatinKeyboardBaseView.NOT_A_TOUCH_COORDINATE
                    && ty != LatinKeyboardBaseView.NOT_A_TOUCH_COORDINATE) {
                recordTouchSample(committedWord.charAt(i), tx, ty, wordIsPersian);
                updated = true;
            }
        }
        if (updated && context != null) {
            mLearnSampleCount++;
            if (mLearnSampleCount % 8 == 0) {
                persistBiases(context);
            }
        }
    }

    public void recordTouchSample(int expectedChar, int rawX, int rawY) {
        boolean isFa = (expectedChar >= 0x0600 && expectedChar <= 0x06FF) || mCurrentLayoutIsPersian;
        recordTouchSample(expectedChar, rawX, rawY, isFa);
    }

    public void recordTouchSample(int expectedChar, int rawX, int rawY, boolean isPersian) {
        if (!isEnabled() || expectedChar <= 32) return;
        char nc = normalizeCharForLayout(expectedChar);
        GeoTables pix = isPersian ? mFaLivePixTables : mEnLivePixTables;
        KeyGeometry g = pix.getGeo(nc);
        if (g == null || g.rawWidth <= 0f || g.rawHeight <= 0f) return;

        float errX = (rawX - g.rawCenterX) / g.rawWidth;
        float errY = (rawY - g.rawCenterY) / g.rawHeight;

        // Ignore outliers (slides, wrong taps)
        if (Math.abs(errX) > 0.65f || Math.abs(errY) > 0.65f) return;

        if (isPersian) {
            mFaBiasXRatio = clamp(mFaBiasXRatio * (1f - BIAS_EMA_ALPHA) + errX * BIAS_EMA_ALPHA,
                    -MAX_BIAS_RATIO, MAX_BIAS_RATIO);
            mFaBiasYRatio = clamp(mFaBiasYRatio * (1f - BIAS_EMA_ALPHA) + errY * BIAS_EMA_ALPHA,
                    -MAX_BIAS_RATIO, MAX_BIAS_RATIO);
        } else {
            mEnBiasXRatio = clamp(mEnBiasXRatio * (1f - BIAS_EMA_ALPHA) + errX * BIAS_EMA_ALPHA,
                    -MAX_BIAS_RATIO, MAX_BIAS_RATIO);
            mEnBiasYRatio = clamp(mEnBiasYRatio * (1f - BIAS_EMA_ALPHA) + errY * BIAS_EMA_ALPHA,
                    -MAX_BIAS_RATIO, MAX_BIAS_RATIO);
        }
    }

    public float getBiasXRatio() {
        return mCurrentLayoutIsPersian ? mFaBiasXRatio : mEnBiasXRatio;
    }

    public float getBiasYRatio() {
        return mCurrentLayoutIsPersian ? mFaBiasYRatio : mEnBiasYRatio;
    }

    public float getBiasXRatio(boolean isPersian) {
        return isPersian ? mFaBiasXRatio : mEnBiasXRatio;
    }

    public float getBiasYRatio(boolean isPersian) {
        return isPersian ? mFaBiasYRatio : mEnBiasYRatio;
    }

    private static float clamp(float val, float min, float max) {
        return Math.max(min, Math.min(max, val));
    }

    /**
     * Decodes a touch point into the most probable primary key index and fills {@code allKeys}
     * with surrounding candidate keycodes sorted by Bayesian spatial-linguistic score.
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

        // Preserve non-letter functional keys (Shift, Delete, Enter, Mode), except check Spacebar top edge on alphabet layouts
        if (geometricIndex != LatinKeyboardBaseView.NOT_A_KEY) {
            Key geoKey = keys[geometricIndex];
            int primary = (geoKey.codes != null && geoKey.codes.length > 0) ? geoKey.codes[0] : 0;
            if (primary == LatinIME.ASCII_SPACE) {
                if (mCurrentLayoutIsAlphabet && mHasPriors
                        && (touchY - geoKey.y) <= geoKey.height * 0.15f) {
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

        // Bias-compensated coordinates for active language
        final float avgW = mCurrentLayoutIsPersian ? mFaAvgKeyWidth : mEnAvgKeyWidth;
        final float avgH = mCurrentLayoutIsPersian ? mFaAvgKeyHeight : mEnAvgKeyHeight;
        final float biasX = mCurrentLayoutIsPersian ? mFaBiasXRatio : mEnBiasXRatio;
        final float biasY = mCurrentLayoutIsPersian ? mFaBiasYRatio : mEnBiasYRatio;
        float adjX = touchX - biasX * avgW;
        float adjY = touchY - (biasY + DEFAULT_THUMB_Y_BIAS) * avgH;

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
            float prior = mCurrentLayoutIsAlphabet ? getNextLetterPrior(key.codes[0]) : 0f;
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
