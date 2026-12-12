package org.pocketworkstation.pckeyboard;

import android.content.Context;
import android.util.Log;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * High-performance spatial & fuzzy dictionary engine for Persian and English.
 * Loads 100,000+ words per language from merged frequency files, deduplicates normalized forms,
 * and combines 2-char prefix buckets, touch-proximity expansion, and weighted spatial
 * Damerau-Levenshtein scoring to predict completions and auto-correct adjacent/omitted/extra/
 * transposed keystrokes in real time.
 */
public class FastDictionary extends Dictionary {
    private static final String TAG = "FastDictionary";

    private static final String FILE_EN = "update_en_merged.txt";
    private static final String FILE_FA = "update_fa_merged.txt";

    private static final int MAX_RESULTS_TO_SEND = 20;
    private static final int SINGLE_CHAR_BUCKET_LIMIT = 220;
    private static final int TOP_WORDS_OMIT_FIRST_SCAN_LIMIT = 3500;
    private static final int EXACT_BUCKET_SCAN_LIMIT = 450;
    private static final int FUZZY_BUCKET_SCAN_LIMIT = 160;
    private static final int DOUBLE_FUZZY_BUCKET_SCAN_LIMIT = 90;

    private static final int RARE_WORD_OVERRIDE_THRESHOLD = 800;
    private static final int OVERRIDE_FREQ_RATIO = 50;

    private static class LangDict {
        String[] words;
        int[] freqs;
        int[] rawFreqs;
        // 2-character prefix index -> array of indices in words[] (sorted by freq desc)
        Map<String, int[]> prefixBuckets = new HashMap<String, int[]>();
        // 1-character prefix index -> array of top word indices in words[] (sorted by freq desc)
        Map<String, int[]> singleCharBuckets = new HashMap<String, int[]>();
        // Fast exact word existence & index lookup
        Map<String, Integer> wordIndexMap = new HashMap<String, Integer>(110000);
        volatile boolean isLoaded = false;
        int totalWords = 0;
        final CountDownLatch loadedLatch = new CountDownLatch(1);
    }

    private static final class ScoredCandidate {
        final int wordIdx;
        final String word;
        final int score;
        final int prefixMatchedLen;
        final boolean isPrefixCompletion;

        ScoredCandidate(int wordIdx, String word, int score, int prefixMatchedLen, boolean isPrefixCompletion) {
            this.wordIdx = wordIdx;
            this.word = word;
            this.score = score;
            this.prefixMatchedLen = prefixMatchedLen;
            this.isPrefixCompletion = isPrefixCompletion;
        }
    }

    private final LangDict mDictEn = new LangDict();
    private final LangDict mDictFa = new LangDict();

    private final Context mContext;
    private final ExecutorService mExecutor = Executors.newFixedThreadPool(2);

    public FastDictionary(Context context) {
        mContext = context.getApplicationContext();
        loadDictionariesAsync();
    }

    private void loadDictionariesAsync() {
        mExecutor.execute(new Runnable() {
            @Override
            public void run() {
                loadLanguage(FILE_FA, mDictFa, true);
            }
        });
        mExecutor.execute(new Runnable() {
            @Override
            public void run() {
                loadLanguage(FILE_EN, mDictEn, false);
            }
        });
    }

    /**
     * Waits for both language dictionaries to finish async loading (mainly for unit tests).
     */
    public boolean awaitLoaded(long timeoutMs) {
        try {
            boolean faOk = mDictFa.loadedLatch.await(timeoutMs, TimeUnit.MILLISECONDS);
            boolean enOk = mDictEn.loadedLatch.await(timeoutMs, TimeUnit.MILLISECONDS);
            return faOk && enOk;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    private void loadLanguage(String assetName, LangDict dict, boolean isPersian) {
        try {
            long startTime = System.currentTimeMillis();
            InputStream is = mContext.getAssets().open(assetName);
            BufferedReader reader = new BufferedReader(new InputStreamReader(is, StandardCharsets.UTF_8), 32768);

            ArrayList<String> wordList = new ArrayList<String>(100500);
            ArrayList<Integer> freqList = new ArrayList<Integer>(100500);
            ArrayList<Integer> rawFreqList = new ArrayList<Integer>(100500);
            Map<String, ArrayList<Integer>> tempBuckets = new HashMap<String, ArrayList<Integer>>(1500);
            Map<String, ArrayList<Integer>> tempSingleBuckets = new HashMap<String, ArrayList<Integer>>(100);

            String line;
            int index = 0;
            double maxFreq = 1.0;

            while ((line = reader.readLine()) != null) {
                line = line.trim();
                if (line.isEmpty()) continue;

                int spaceIdx = line.indexOf(' ');
                String word;
                int freq = 1;
                if (spaceIdx > 0) {
                    word = line.substring(0, spaceIdx).trim();
                    try {
                        freq = Integer.parseInt(line.substring(spaceIdx + 1).trim());
                    } catch (NumberFormatException e) {
                        freq = 1;
                    }
                } else {
                    word = line;
                }

                if (isPersian) {
                    word = normalizePersian(word);
                } else {
                    word = word.toLowerCase();
                }

                if (word.isEmpty()) continue;

                // Deduplicate normalized entries, retaining the highest-frequency occurrence
                if (dict.wordIndexMap.containsKey(word)) {
                    continue;
                }

                if (index == 0) {
                    maxFreq = Math.max(1.0, (double) freq);
                }

                int normalizedFreq = Math.max(1, (int) Math.round(255.0 * Math.log(freq + 1.0) / Math.log(maxFreq + 1.0)));

                wordList.add(word);
                freqList.add(normalizedFreq);
                rawFreqList.add(freq);
                dict.wordIndexMap.put(word, index);

                // Index 1-character prefix
                String c1 = word.substring(0, 1);
                ArrayList<Integer> singleList = tempSingleBuckets.get(c1);
                if (singleList == null) {
                    singleList = new ArrayList<Integer>(SINGLE_CHAR_BUCKET_LIMIT + 10);
                    tempSingleBuckets.put(c1, singleList);
                }
                if (singleList.size() < SINGLE_CHAR_BUCKET_LIMIT) {
                    singleList.add(index);
                }

                // Index 2-character prefix
                String c2 = word.length() >= 2 ? word.substring(0, 2) : c1;
                ArrayList<Integer> bucket = tempBuckets.get(c2);
                if (bucket == null) {
                    bucket = new ArrayList<Integer>();
                    tempBuckets.put(c2, bucket);
                }
                bucket.add(index);

                index++;
            }
            reader.close();

            dict.words = wordList.toArray(new String[wordList.size()]);
            dict.freqs = new int[freqList.size()];
            dict.rawFreqs = new int[rawFreqList.size()];
            for (int i = 0; i < freqList.size(); i++) {
                dict.freqs[i] = freqList.get(i);
                dict.rawFreqs[i] = rawFreqList.get(i);
            }

            for (Map.Entry<String, ArrayList<Integer>> entry : tempBuckets.entrySet()) {
                ArrayList<Integer> list = entry.getValue();
                int[] arr = new int[list.size()];
                for (int i = 0; i < list.size(); i++) {
                    arr[i] = list.get(i);
                }
                dict.prefixBuckets.put(entry.getKey(), arr);
            }

            for (Map.Entry<String, ArrayList<Integer>> entry : tempSingleBuckets.entrySet()) {
                ArrayList<Integer> list = entry.getValue();
                int[] arr = new int[list.size()];
                for (int i = 0; i < list.size(); i++) {
                    arr[i] = list.get(i);
                }
                dict.singleCharBuckets.put(entry.getKey(), arr);
            }

            dict.totalWords = index;
            dict.isLoaded = true;

            long elapsed = System.currentTimeMillis() - startTime;
            Log.i(TAG, "Loaded " + dict.totalWords + " unique words from " + assetName + " in " + elapsed + "ms");
        } catch (Throwable t) {
            Log.e(TAG, "Error loading " + assetName, t);
        } finally {
            dict.loadedLatch.countDown();
        }
    }

    @Override
    public void getWords(WordComposer composer, WordCallback callback, int[] nextLettersFrequencies) {
        if (composer == null || callback == null) return;

        CharSequence typedWord = composer.getTypedWord();
        if (typedWord == null || typedWord.length() == 0) return;

        String rawQuery = typedWord.toString();
        boolean isPersian = FontUtils.containsPersian(rawQuery);
        if (!isPersian && LatinIME.sKeyboardSettings != null
                && FontUtils.isPersianLocale(LatinIME.sKeyboardSettings.inputLocale)) {
            isPersian = true;
        }

        LangDict dict = isPersian ? mDictFa : mDictEn;
        if (!dict.isLoaded) {
            return;
        }

        String query = isPersian ? normalizePersian(rawQuery) : rawQuery.toLowerCase();
        int queryLen = query.length();
        if (queryLen == 0) return;

        boolean isFirstCap = !isPersian && Character.isUpperCase(rawQuery.charAt(0));
        boolean isAllUpper = !isPersian && rawQuery.length() > 1 && isAllUpperCase(rawQuery);

        SmartTouchEngine smartTouch = SmartTouchEngine.getInstance();
        if (!smartTouch.isEnabled()) {
            getWordsLegacy(dict, rawQuery, query, queryLen, isFirstCap, isAllUpper, callback, nextLettersFrequencies);
            return;
        }

        ArrayList<ScoredCandidate> results = new ArrayList<ScoredCandidate>(64);
        Set<Integer> seenWordIndices = new HashSet<Integer>(128);

        if (queryLen == 1) {
            collectSingleCharCandidates(dict, query, isPersian, smartTouch, seenWordIndices, results);
        } else {
            collectMultiCharCandidates(dict, composer, query, isPersian, smartTouch, seenWordIndices, results);
        }

        if (results.isEmpty()) {
            return;
        }

        Collections.sort(results, new Comparator<ScoredCandidate>() {
            @Override
            public int compare(ScoredCandidate a, ScoredCandidate b) {
                if (b.score != a.score) return Integer.compare(b.score, a.score);
                return Integer.compare(a.word.length(), b.word.length());
            }
        });

        float zwnjAccumPrior = 0f;
        int sent = 0;
        for (int i = 0; i < results.size() && sent < MAX_RESULTS_TO_SEND; i++) {
            ScoredCandidate cand = results.get(i);
            String candidate = cand.word;

            // Keep exact typed word out so Suggest slot 0 remains typedWord and slot 1 is #1 suggestion
            if (!candidate.equals(rawQuery) && !candidate.equals(query)) {
                String displayWord = candidate;
                if (isAllUpper) {
                    displayWord = candidate.toUpperCase();
                } else if (isFirstCap && candidate.length() > 0) {
                    displayWord = Character.toUpperCase(candidate.charAt(0))
                            + (candidate.length() > 1 ? candidate.substring(1) : "");
                }

                char[] chars = displayWord.toCharArray();
                boolean keepGoing = callback.addWord(chars, 0, chars.length, cand.score,
                        Suggest.DIC_MAIN, DataType.UNIGRAM);
                sent++;
                if (!keepGoing) {
                    break;
                }
            }

            if (nextLettersFrequencies != null && cand.prefixMatchedLen > 0
                    && cand.word.length() > cand.prefixMatchedLen) {
                char nextChar = cand.word.charAt(cand.prefixMatchedLen);
                int weight = Math.max(4, (cand.score - 20) / (i < 4 ? 3 : 7));
                if (nextChar == '\u200C') {
                    zwnjAccumPrior = Math.max(zwnjAccumPrior, Math.min(1f, weight / 80f));
                } else if (nextChar < nextLettersFrequencies.length) {
                    nextLettersFrequencies[nextChar] = Math.min(255, nextLettersFrequencies[nextChar] + weight);
                }
            }
        }
        smartTouch.setZwnjPrior(zwnjAccumPrior);
    }

    private void getWordsLegacy(LangDict dict, String rawQuery, String query, int queryLen,
            boolean isFirstCap, boolean isAllUpper, WordCallback callback, int[] nextLettersFrequencies) {
        int[] candidateIndices = (queryLen == 1)
                ? dict.singleCharBuckets.get(query)
                : dict.prefixBuckets.get(query.substring(0, 2));
        if (candidateIndices == null) return;

        int count = 0;
        for (int wIdx : candidateIndices) {
            String candidate = dict.words[wIdx];
            if (queryLen == 1 || candidate.startsWith(query)) {
                String displayWord = candidate;
                if (isAllUpper) {
                    displayWord = candidate.toUpperCase();
                } else if (isFirstCap && candidate.length() > 0) {
                    displayWord = Character.toUpperCase(candidate.charAt(0))
                            + (candidate.length() > 1 ? candidate.substring(1) : "");
                }
                char[] chars = displayWord.toCharArray();
                int score = dict.freqs[wIdx];
                if (candidate.equals(query)) {
                    score = Math.min(255, score + 40);
                }
                boolean keepGoing = callback.addWord(chars, 0, chars.length, score, Suggest.DIC_MAIN, DataType.UNIGRAM);
                if (nextLettersFrequencies != null && candidate.length() > queryLen) {
                    char nextChar = candidate.charAt(queryLen);
                    if (nextChar < nextLettersFrequencies.length) {
                        nextLettersFrequencies[nextChar] = Math.min(255, nextLettersFrequencies[nextChar] + 5);
                    }
                }
                count++;
                if (!keepGoing || count >= MAX_RESULTS_TO_SEND) break;
            }
        }
    }

    private void collectSingleCharCandidates(LangDict dict, String query, boolean isPersian,
            SmartTouchEngine smartTouch, Set<Integer> seen, ArrayList<ScoredCandidate> out) {
        char c0 = query.charAt(0);
        int[] exactBucket = dict.singleCharBuckets.get(query);
        if (exactBucket != null) {
            int limit = Math.min(exactBucket.length, SINGLE_CHAR_BUCKET_LIMIT);
            for (int i = 0; i < limit; i++) {
                int wIdx = exactBucket[i];
                if (!seen.add(wIdx)) continue;
                String w = dict.words[wIdx];
                int score = dict.freqs[wIdx] + 22;
                if (w.length() == 1) {
                    score += 10;
                } else if (w.length() > 5) {
                    score -= (w.length() - 5) * 2;
                }
                out.add(new ScoredCandidate(wIdx, w, score, 1, w.length() > 1));
            }
        }

        char[] adj = smartTouch.getAdjacentChars(c0, isPersian, 3);
        for (char nc : adj) {
            int[] bucket = dict.singleCharBuckets.get(String.valueOf(nc));
            if (bucket == null) continue;
            float subCost = substitutionCost(c0, nc, null, isPersian, smartTouch);
            int penalty = Math.round(subCost * 65f);
            int limit = Math.min(bucket.length, 30);
            for (int i = 0; i < limit; i++) {
                int wIdx = bucket[i];
                if (!seen.add(wIdx)) continue;
                String w = dict.words[wIdx];
                int score = dict.freqs[wIdx] - penalty;
                if (score >= 45) {
                    out.add(new ScoredCandidate(wIdx, w, score, 1, w.length() > 1));
                }
            }
        }
    }

    private void collectMultiCharCandidates(LangDict dict, WordComposer composer, String query,
            boolean isPersian, SmartTouchEngine smartTouch, Set<Integer> seen,
            ArrayList<ScoredCandidate> out) {
        final int L = query.length();
        final int[][] touchCodes = new int[L][];
        if (composer.size() == L) {
            for (int i = 0; i < L; i++) {
                touchCodes[i] = composer.getCodesAt(i);
            }
        }

        char q0 = query.charAt(0);
        char q1 = query.charAt(1);

        Set<String> exactAndNearBuckets = new LinkedHashSet<String>();
        Set<String> doubleFuzzyBuckets = new LinkedHashSet<String>();

        // 1. Exact 2-char prefix
        String exact2 = query.substring(0, 2);
        exactAndNearBuckets.add(exact2);

        // 2. Neighbors for char 0 and char 1
        char[] cands0 = collectNearbyChars(q0, touchCodes[0], isPersian, smartTouch, 7);
        char[] cands1 = collectNearbyChars(q1, touchCodes[1], isPersian, smartTouch, 7);

        for (char n1 : cands1) {
            exactAndNearBuckets.add(new String(new char[] { q0, n1 }));
        }
        for (char n0 : cands0) {
            exactAndNearBuckets.add(new String(new char[] { n0, q1 }));
        }
        // 3. Transposition of first two characters (e.g., "hte" -> "the", "اسلم" -> "سالم")
        if (q0 != q1) {
            exactAndNearBuckets.add(new String(new char[] { q1, q0 }));
        }
        // 4. Extra-char deletion at index 1 or index 0 (e.g., "سللام" -> "سلام")
        if (L >= 3) {
            char q2 = query.charAt(2);
            exactAndNearBuckets.add(new String(new char[] { q0, q2 }));
            exactAndNearBuckets.add(new String(new char[] { q1, q2 }));
        }

        // 5. Double adjacent slip on first 2 chars (e.g., "شلت" -> "سلام")
        int limit0 = Math.min(4, cands0.length);
        int limit1 = Math.min(4, cands1.length);
        for (int i = 0; i < limit0; i++) {
            for (int j = 0; j < limit1; j++) {
                String k = new String(new char[] { cands0[i], cands1[j] });
                if (!exactAndNearBuckets.contains(k)) {
                    doubleFuzzyBuckets.add(k);
                }
            }
        }

        // Scan exact prefix bucket first with larger limit
        int[] exactArr = dict.prefixBuckets.get(exact2);
        if (exactArr != null) {
            scoreBucket(dict, exactArr, EXACT_BUCKET_SCAN_LIMIT, query, touchCodes, isPersian, smartTouch, seen, out);
        }

        // Scan single-edit / transposition / deletion buckets
        for (String bKey : exactAndNearBuckets) {
            if (bKey.equals(exact2)) continue;
            int[] arr = dict.prefixBuckets.get(bKey);
            if (arr != null) {
                scoreBucket(dict, arr, FUZZY_BUCKET_SCAN_LIMIT, query, touchCodes, isPersian, smartTouch, seen, out);
            }
        }

        // Scan double-fuzzy buckets
        for (String bKey : doubleFuzzyBuckets) {
            int[] arr = dict.prefixBuckets.get(bKey);
            if (arr != null) {
                scoreBucket(dict, arr, DOUBLE_FUZZY_BUCKET_SCAN_LIMIT, query, touchCodes, isPersian, smartTouch, seen, out);
            }
        }

        // 6. Single-char bucket for omitted 2nd letter (e.g. "سام" -> "سلام")
        int[] singleArr = dict.singleCharBuckets.get(String.valueOf(q0));
        if (singleArr != null) {
            scoreBucket(dict, singleArr, SINGLE_CHAR_BUCKET_LIMIT, query, touchCodes, isPersian, smartTouch, seen, out);
        }

        // 7. Top frequent words scan for omitted 1st letter (e.g. "لام" -> "سلام")
        if (L >= 3) {
            int scanTop = Math.min(dict.totalWords, TOP_WORDS_OMIT_FIRST_SCAN_LIMIT);
            for (int wIdx = 0; wIdx < scanTop; wIdx++) {
                String w = dict.words[wIdx];
                int wLen = w.length();
                if (wLen < L || wLen > L + 1) continue;
                if (w.charAt(0) == q0) continue; // Already handled by buckets above
                char w1 = w.charAt(1);
                if (w1 == q0 || smartTouch.isSpatiallyClose(w1, q0, isPersian)) {
                    if (seen.add(wIdx)) {
                        evaluateAndAddCandidate(dict, wIdx, w, query, touchCodes, isPersian, smartTouch, out);
                    }
                }
            }
        }
    }

    private char[] collectNearbyChars(char c, int[] touchCodes, boolean isPersian,
            SmartTouchEngine smartTouch, int maxCount) {
        ArrayList<Character> list = new ArrayList<Character>(maxCount + 4);
        if (isPersian) {
            // Ensure Persian popup variants are always included
            if (c == 'ا') list.add('آ');
            else if (c == 'آ') list.add('ا');
            else if (c == 'ت') list.add('ث');
            else if (c == 'ث') list.add('ت');
            else if (c == 'ز') list.add('ژ');
            else if (c == 'ژ') list.add('ز');
            else if (c == 'د') list.add('ذ');
            else if (c == 'ذ') list.add('د');
            else if (c == 'ی') list.add('ئ');
            else if (c == 'و') list.add('ؤ');
        }
        if (touchCodes != null) {
            for (int code : touchCodes) {
                if (code <= 32) continue;
                char tc = isPersian
                        ? SmartTouchEngine.normalizeCharForLayout(code)
                        : Character.toLowerCase((char) code);
                if (tc != c && !list.contains(tc)) {
                    list.add(tc);
                }
            }
        }
        char[] adj = smartTouch.getAdjacentChars(c, isPersian, maxCount);
        for (char ac : adj) {
            if (ac != c && !list.contains(ac)) {
                list.add(ac);
            }
        }
        int limit = Math.min(maxCount, list.size());
        char[] out = new char[limit];
        for (int i = 0; i < limit; i++) {
            out[i] = list.get(i);
        }
        return out;
    }

    private void scoreBucket(LangDict dict, int[] bucket, int maxScan, String query,
            int[][] touchCodes, boolean isPersian, SmartTouchEngine smartTouch,
            Set<Integer> seen, ArrayList<ScoredCandidate> out) {
        int limit = Math.min(bucket.length, maxScan);
        for (int i = 0; i < limit; i++) {
            int wIdx = bucket[i];
            if (!seen.add(wIdx)) continue;
            evaluateAndAddCandidate(dict, wIdx, dict.words[wIdx], query, touchCodes, isPersian, smartTouch, out);
        }
    }

    private void evaluateAndAddCandidate(LangDict dict, int wIdx, String w, String query,
            int[][] touchCodes, boolean isPersian, SmartTouchEngine smartTouch,
            ArrayList<ScoredCandidate> out) {
        final int L = query.length();
        final int M = w.length();
        final int baseFreq = dict.freqs[wIdx];

        int bestScore = Integer.MIN_VALUE;
        int bestPrefixMatchedLen = L;
        boolean bestIsPrefix = false;

        // A. Full-word spatial Damerau-Levenshtein matching (for corrections & exact matches)
        if (Math.abs(M - L) <= 2 && Math.max(L, M) <= 18) {
            float maxCost = (L <= 3) ? 1.05f : (L <= 5 ? 1.50f : 2.10f);
            float fullCost = computeSpatialEditCost(query, w, M, touchCodes, isPersian, smartTouch);
            if (fullCost <= maxCost) {
                int s = baseFreq - Math.round(fullCost * 65.0f);
                if (fullCost == 0.0f) {
                    s += 48;
                } else if (M == L) {
                    s += 6;
                }
                if (s > bestScore) {
                    bestScore = s;
                    bestPrefixMatchedLen = M;
                    bestIsPrefix = false;
                }
            }
        }

        // B. Prefix completion matching (for partial typing like "سل" -> "سلام", or "شل" -> "سلام")
        if (M > L && M <= L + 6 && L <= 12) {
            if (w.startsWith(query)) {
                int lenPenalty = Math.max(0, (M - L - 2) * 3);
                int s = baseFreq + 24 - lenPenalty;
                if (s > bestScore) {
                    bestScore = s;
                    bestPrefixMatchedLen = L;
                    bestIsPrefix = true;
                }
            } else if (L >= 2) {
                // Fuzzy prefix: compare query against w[0..L] (and w[0..L+1] if missed char)
                float prefixCost = computeSpatialEditCost(query, w, L, touchCodes, isPersian, smartTouch);
                float maxPrefCost = (L <= 2) ? 0.45f : (L <= 4 ? 0.65f : 0.90f);
                if (prefixCost <= maxPrefCost) {
                    int s = baseFreq + 8 - Math.round(prefixCost * 65.0f) - Math.max(0, (M - L - 1) * 3);
                    if (s > bestScore) {
                        bestScore = s;
                        bestPrefixMatchedLen = L;
                        bestIsPrefix = true;
                    }
                }
                if (L >= 3 && M > L + 1 && w.charAt(0) == query.charAt(0)) {
                    float prefSkipCost = computeSpatialEditCost(query, w, L + 1, touchCodes, isPersian, smartTouch);
                    if (prefSkipCost <= 0.68f) {
                        int s = baseFreq + 6 - Math.round(prefSkipCost * 65.0f) - Math.max(0, (M - (L + 1) - 1) * 3);
                        if (s > bestScore) {
                            bestScore = s;
                            bestPrefixMatchedLen = L + 1;
                            bestIsPrefix = true;
                        }
                    }
                }
            }
        }

        if (bestScore >= 35) {
            out.add(new ScoredCandidate(wIdx, w, bestScore, bestPrefixMatchedLen, bestIsPrefix));
        }
    }

    /**
     * Weighted spatial Optimal String Alignment (Damerau-Levenshtein) cost between
     * {@code query} and {@code target[0..targetLen)}.
     */
    private float computeSpatialEditCost(String query, String target, int targetLen,
            int[][] touchCodes, boolean isPersian, SmartTouchEngine smartTouch) {
        final int n = query.length();
        final int m = targetLen;
        if (n == 0) return m;
        if (m == 0) return n;

        // Fast exact check when lengths match
        if (n == m && query.regionMatches(0, target, 0, n)) {
            return 0.0f;
        }

        final float[][] dp = new float[n + 1][m + 1];
        for (int i = 1; i <= n; i++) {
            dp[i][0] = dp[i - 1][0] + deletionCost(query, i - 1, isPersian, smartTouch);
        }
        for (int j = 1; j <= m; j++) {
            dp[0][j] = dp[0][j - 1] + insertionCost(target, j - 1);
        }

        for (int i = 1; i <= n; i++) {
            char qc = query.charAt(i - 1);
            int[] tCodes = (touchCodes != null && (i - 1) < touchCodes.length) ? touchCodes[i - 1] : null;
            for (int j = 1; j <= m; j++) {
                char wc = target.charAt(j - 1);
                float sub = substitutionCost(qc, wc, tCodes, isPersian, smartTouch);
                float cost = dp[i - 1][j - 1] + sub;

                float del = dp[i - 1][j] + deletionCost(query, i - 1, isPersian, smartTouch);
                if (del < cost) cost = del;

                float ins = dp[i][j - 1] + insertionCost(target, j - 1);
                if (ins < cost) cost = ins;

                // Adjacent transposition (e.g. "teh" -> "the")
                if (i > 1 && j > 1 && qc == target.charAt(j - 2) && query.charAt(i - 2) == wc) {
                    float trans = dp[i - 2][j - 2] + 0.50f;
                    if (trans < cost) cost = trans;
                }

                dp[i][j] = cost;
            }
        }
        return dp[n][m];
    }

    private float substitutionCost(char qChar, char wChar, int[] touchCodes,
            boolean isPersian, SmartTouchEngine smartTouch) {
        if (qChar == wChar) return 0.0f;
        if (isPersian && SmartTouchEngine.isVariantPair(qChar, wChar)) return 0.18f;

        if (touchCodes != null) {
            for (int rank = 1; rank < Math.min(4, touchCodes.length); rank++) {
                int code = touchCodes[rank];
                if (code <= 32) continue;
                char tc = isPersian ? normalizePersianChar((char) code) : Character.toLowerCase((char) code);
                if (tc == wChar) {
                    return 0.24f + (rank - 1) * 0.07f;
                }
            }
        }

        float dist = smartTouch.getKeyDistanceNorm(qChar, wChar, isPersian);
        if (dist <= 1.15f) {
            return 0.22f + 0.14f * dist; // ~0.36 for directly adjacent
        } else if (dist <= 1.55f) {
            return 0.48f; // diagonal neighbor
        } else if (dist <= 2.30f) {
            return 0.85f;
        }
        return 1.35f;
    }

    private float insertionCost(String target, int j) {
        char c = target.charAt(j);
        if (j > 0 && c == target.charAt(j - 1)) {
            return 0.26f; // omitted double letter (e.g. "helo" -> "hello")
        }
        if (isVowelOrGlide(c)) {
            return 0.56f; // omitted vowel/alef (e.g. "سلم" -> "سلام")
        }
        return 0.76f;
    }

    private float deletionCost(String query, int i, boolean isPersian, SmartTouchEngine smartTouch) {
        char c = query.charAt(i);
        if (i > 0 && c == query.charAt(i - 1)) {
            return 0.25f; // accidental double tap (e.g. "سللام" -> "سلام")
        }
        if ((i > 0 && smartTouch.isSpatiallyClose(c, query.charAt(i - 1), isPersian))
                || (i + 1 < query.length() && smartTouch.isSpatiallyClose(c, query.charAt(i + 1), isPersian))) {
            return 0.40f; // fat-finger neighbor brush
        }
        return 0.85f;
    }

    private static boolean isVowelOrGlide(char c) {
        return c == 'a' || c == 'e' || c == 'i' || c == 'o' || c == 'u'
                || c == 'ا' || c == 'آ' || c == 'و' || c == 'ی' || c == 'ه';
    }

    /**
     * Checks whether a valid but ultra-rare dictionary entry (e.g., "سلم"=10, "teh"=124,
     * "yoy"=93, "helo"=580) should yield to a vastly more common close correction
     * ("سلام"=52221, "the"=22.7M, "you"=28.7M, "hello"=405k).
     */
    public boolean shouldOverrideTypedWord(CharSequence typedWord, CharSequence topSuggestion) {
        if (typedWord == null || topSuggestion == null) return false;
        String typedStr = typedWord.toString();
        String topStr = topSuggestion.toString();
        if (typedStr.length() < 3) return false;

        int typedRaw = getWordRawFreq(typedStr);
        if (typedRaw <= 0) return true;
        if (typedRaw >= RARE_WORD_OVERRIDE_THRESHOLD) return false;

        int topRaw = getWordRawFreq(topStr);
        if (topRaw <= 0) return false;

        if (topStr.length() > typedStr.length() + 1) {
            return false;
        }
        return topRaw >= (long) typedRaw * OVERRIDE_FREQ_RATIO;
    }

    public int getWordRawFreq(CharSequence word) {
        if (word == null || word.length() == 0) return 0;
        String w = word.toString();
        boolean isPersian = FontUtils.containsPersian(w);
        LangDict dict = isPersian ? mDictFa : mDictEn;
        if (!dict.isLoaded) return 0;
        String key = isPersian ? normalizePersian(w) : w.toLowerCase();
        Integer idx = dict.wordIndexMap.get(key);
        if (idx == null || idx < 0 || idx >= dict.rawFreqs.length) return 0;
        return dict.rawFreqs[idx];
    }

    @Override
    public boolean isValidWord(CharSequence word) {
        if (word == null || word.length() == 0) return false;
        String w = word.toString();
        boolean isPersian = FontUtils.containsPersian(w);
        if (isPersian) {
            if (!mDictFa.isLoaded) return false;
            return mDictFa.wordIndexMap.containsKey(normalizePersian(w));
        } else {
            if (!mDictEn.isLoaded) return false;
            return mDictEn.wordIndexMap.containsKey(w.toLowerCase());
        }
    }

    public int getSize() {
        return mDictFa.totalWords + mDictEn.totalWords;
    }

    private static char normalizePersianChar(char c) {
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

    public static String normalizePersian(String input) {
        if (input == null) return "";
        final int len = input.length();
        StringBuilder sb = new StringBuilder(len);
        for (int i = 0; i < len; i++) {
            char c = input.charAt(i);
            switch (c) {
                case '\u064A':
                case '\u0649':
                    sb.append('\u06CC');
                    break;
                case '\u0643':
                    sb.append('\u06A9');
                    break;
                case '\u06C0':
                case '\u06C1':
                case '\u06C2':
                    sb.append('\u0647');
                    break;
                case '\u064B':
                case '\u064C':
                case '\u064D':
                case '\u064E':
                case '\u064F':
                case '\u0650':
                case '\u0651':
                case '\u0652':
                case '\u0654':
                    break;
                default:
                    sb.append(c);
                    break;
            }
        }
        return sb.toString();
    }

    private static boolean isAllUpperCase(String s) {
        for (int i = 0; i < s.length(); i++) {
            if (Character.isLetter(s.charAt(i)) && !Character.isUpperCase(s.charAt(i))) {
                return false;
            }
        }
        return true;
    }

    @Override
    public void close() {
        mExecutor.shutdown();
    }
}
