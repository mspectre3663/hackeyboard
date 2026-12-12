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
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * High-performance spatial, fuzzy, and contextual dictionary engine for Persian and English.
 * Loads 100,000+ words per language from merged frequency files, deduplicates normalized forms,
 * tolerates ZWNJ (\u200C), fuses continuous touch coordinates with Damerau-Levenshtein scoring,
 * rescues missed spaces ("سلامخوبی" -> "سلام خوبی"), upgrades missing Alef-Madda ("اسمان" -> "آسمان"),
 * and provides curated + adaptive bigram next-word prediction.
 */
public class FastDictionary extends Dictionary {
    private static final String TAG = "FastDictionary";

    private static final String FILE_EN = "update_en_merged.txt";
    private static final String FILE_FA = "update_fa_merged.txt";

    private static final int MAX_RESULTS_TO_SEND = 20;
    private static final int SINGLE_CHAR_BUCKET_LIMIT = 240;
    private static final int TOP_WORDS_OMIT_FIRST_SCAN_LIMIT = 2500;
    private static final int EXACT_BUCKET_SCAN_LIMIT = 1000;
    private static final int FUZZY_BUCKET_SCAN_LIMIT = 220;
    private static final int DOUBLE_FUZZY_BUCKET_SCAN_LIMIT = 80;

    private static final int RARE_WORD_OVERRIDE_THRESHOLD = 800;
    private static final int OVERRIDE_FREQ_RATIO = 50;
    private static final int MAX_LEARNED_BIGRAM_PREV_WORDS = 256;

    private static final Map<String, String[]> STATIC_FA_BIGRAMS = new HashMap<String, String[]>();
    private static final Map<String, String[]> STATIC_EN_BIGRAMS = new HashMap<String, String[]>();

    static {
        initStaticBigrams();
    }

    private static void initStaticBigrams() {
        // Common Persian conversational bigrams
        STATIC_FA_BIGRAMS.put("سلام", new String[] { "عزیزم", "خوبی", "دوستان", "علیکم", "صبح" });
        STATIC_FA_BIGRAMS.put("صبح", new String[] { "بخیر", "شما", "زیبا" });
        STATIC_FA_BIGRAMS.put("شب", new String[] { "بخیر", "خوش", "آرام" });
        STATIC_FA_BIGRAMS.put("روز", new String[] { "بخیر", "خوش", "خوبی" });
        STATIC_FA_BIGRAMS.put("عصر", new String[] { "بخیر", "شما" });
        STATIC_FA_BIGRAMS.put("خسته", new String[] { "نباشید", "شدم", "هستم" });
        STATIC_FA_BIGRAMS.put("ممنون", new String[] { "از", "شما", "که" });
        STATIC_FA_BIGRAMS.put("مرسی", new String[] { "از", "شما", "عزیزم" });
        STATIC_FA_BIGRAMS.put("خیلی", new String[] { "ممنون", "خوب", "زیبا", "خوشحالم" });
        STATIC_FA_BIGRAMS.put("چطوری", new String[] { "خوبی", "رفیق" });
        STATIC_FA_BIGRAMS.put("حالت", new String[] { "چطوره", "خوبه" });
        STATIC_FA_BIGRAMS.put("حال", new String[] { "شما", "حاضر", "من" });
        STATIC_FA_BIGRAMS.put("ببخشید", new String[] { "میشه", "ولی", "که" });
        STATIC_FA_BIGRAMS.put("لطفا", new String[] { "بهم", "این", "بگو" });
        STATIC_FA_BIGRAMS.put("خدا", new String[] { "حافظ", "شکر", "نگهدار" });
        STATIC_FA_BIGRAMS.put("خداحافظ", new String[] { "مراقب", "تا" });
        STATIC_FA_BIGRAMS.put("مراقب", new String[] { "خودت", "باش" });
        STATIC_FA_BIGRAMS.put("دوست", new String[] { "دارم", "عزیز", "خوب" });
        STATIC_FA_BIGRAMS.put("تولدت", new String[] { "مبارک" });
        STATIC_FA_BIGRAMS.put("عید", new String[] { "مبارک", "شما" });
        STATIC_FA_BIGRAMS.put("کار", new String[] { "میکنی", "دارم", "خوب" });
        STATIC_FA_BIGRAMS.put("چیکار", new String[] { "میکنی", "کنم" });
        STATIC_FA_BIGRAMS.put("کجا", new String[] { "هستی", "میری", "بودی" });
        STATIC_FA_BIGRAMS.put("کی", new String[] { "میای", "میاد", "بود" });
        STATIC_FA_BIGRAMS.put("من", new String[] { "هم", "به", "دارم", "میخوام" });
        STATIC_FA_BIGRAMS.put("تو", new String[] { "هم", "خوبی", "چطوری" });
        STATIC_FA_BIGRAMS.put("شما", new String[] { "چطورید", "خوبید", "هم" });
        STATIC_FA_BIGRAMS.put("به", new String[] { "نام", "نظر", "شما", "من" });
        STATIC_FA_BIGRAMS.put("از", new String[] { "شما", "این", "من", "کجا" });
        STATIC_FA_BIGRAMS.put("در", new String[] { "مورد", "حال", "این", "واقع" });
        STATIC_FA_BIGRAMS.put("برای", new String[] { "اینکه", "شما", "من", "همه" });
        STATIC_FA_BIGRAMS.put("امیدوارم", new String[] { "حالت", "که", "همیشه" });
        STATIC_FA_BIGRAMS.put("موفق", new String[] { "باشید", "باشی" });

        // Common English conversational bigrams
        STATIC_EN_BIGRAMS.put("thank", new String[] { "you", "god" });
        STATIC_EN_BIGRAMS.put("thanks", new String[] { "for", "a", "so" });
        STATIC_EN_BIGRAMS.put("how", new String[] { "are", "is", "do", "to", "about", "much" });
        STATIC_EN_BIGRAMS.put("are", new String[] { "you", "we", "they" });
        STATIC_EN_BIGRAMS.put("good", new String[] { "morning", "night", "luck", "job", "idea" });
        STATIC_EN_BIGRAMS.put("i", new String[] { "am", "have", "love", "think", "want", "will" });
        STATIC_EN_BIGRAMS.put("i'm", new String[] { "sorry", "good", "fine", "sure" });
        STATIC_EN_BIGRAMS.put("you", new String[] { "are", "can", "have", "know", "want" });
        STATIC_EN_BIGRAMS.put("see", new String[] { "you", "what", "if" });
        STATIC_EN_BIGRAMS.put("nice", new String[] { "to", "day", "work" });
        STATIC_EN_BIGRAMS.put("have", new String[] { "a", "you", "to", "been" });
        STATIC_EN_BIGRAMS.put("want", new String[] { "to", "you", "some" });
        STATIC_EN_BIGRAMS.put("going", new String[] { "to", "home", "well" });
        STATIC_EN_BIGRAMS.put("what", new String[] { "is", "are", "do", "about", "time" });
        STATIC_EN_BIGRAMS.put("where", new String[] { "are", "is", "do" });
        STATIC_EN_BIGRAMS.put("happy", new String[] { "birthday", "new", "to" });
        STATIC_EN_BIGRAMS.put("please", new String[] { "let", "help", "send" });
        STATIC_EN_BIGRAMS.put("looking", new String[] { "forward", "for", "at" });
        STATIC_EN_BIGRAMS.put("let", new String[] { "me", "us", "know" });
        STATIC_EN_BIGRAMS.put("talk", new String[] { "to", "soon" });
        STATIC_EN_BIGRAMS.put("on", new String[] { "the", "my", "your" });
        STATIC_EN_BIGRAMS.put("in", new String[] { "the", "a", "my" });
        STATIC_EN_BIGRAMS.put("for", new String[] { "the", "you", "me" });
    }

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
        final float fullEditCost;

        ScoredCandidate(int wordIdx, String word, int score, int prefixMatchedLen,
                boolean isPrefixCompletion, float fullEditCost) {
            this.wordIdx = wordIdx;
            this.word = word;
            this.score = score;
            this.prefixMatchedLen = prefixMatchedLen;
            this.isPrefixCompletion = isPrefixCompletion;
            this.fullEditCost = fullEditCost;
        }
    }

    private static final class IntSeenSet {
        private int[] mTable;
        private int mMask;
        private int mSize;

        IntSeenSet(int initialCapacityPow2) {
            mTable = new int[initialCapacityPow2];
            java.util.Arrays.fill(mTable, -1);
            mMask = initialCapacityPow2 - 1;
        }

        void clear() {
            if (mSize > 0) {
                java.util.Arrays.fill(mTable, -1);
                mSize = 0;
            }
        }

        boolean add(int val) {
            if ((mSize + 1) * 2 >= mTable.length) {
                rehash();
            }
            int idx = mix(val) & mMask;
            while (true) {
                int cur = mTable[idx];
                if (cur == -1) {
                    mTable[idx] = val;
                    mSize++;
                    return true;
                }
                if (cur == val) {
                    return false;
                }
                idx = (idx + 1) & mMask;
            }
        }

        private void rehash() {
            int[] old = mTable;
            int newCap = old.length * 2;
            mTable = new int[newCap];
            java.util.Arrays.fill(mTable, -1);
            mMask = newCap - 1;
            mSize = 0;
            for (int v : old) {
                if (v != -1) {
                    add(v);
                }
            }
        }

        private static int mix(int x) {
            x ^= (x >>> 16);
            x *= 0x85ebca6b;
            x ^= (x >>> 13);
            return x;
        }
    }

    private static final class DpScratch {
        static final int MAX_DIM = 24;
        final float[][] dp = new float[MAX_DIM][MAX_DIM];
        final float[] delCosts = new float[MAX_DIM];
        final float[] insCosts = new float[MAX_DIM];
        final IntSeenSet seenSet = new IntSeenSet(4096);
    }

    private static final ThreadLocal<DpScratch> sScratch = new ThreadLocal<DpScratch>() {
        @Override
        protected DpScratch initialValue() {
            return new DpScratch();
        }
    };

    private final LangDict mDictEn = new LangDict();
    private final LangDict mDictFa = new LangDict();
    private final ConcurrentHashMap<String, LinkedHashMap<String, Integer>> mLearnedBigrams =
            new ConcurrentHashMap<String, LinkedHashMap<String, Integer>>();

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
                // Filter out isolated punctuation / diacritic / digit / trailing-punctuation corpus tokens
                char firstCh = word.charAt(0);
                char lastCh = word.charAt(word.length() - 1);
                if (!Character.isLetter(firstCh) || !Character.isLetter(lastCh)) {
                    continue;
                }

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

        DpScratch scratch = sScratch.get();
        IntSeenSet seenWordIndices = scratch.seenSet;
        seenWordIndices.clear();
        ArrayList<ScoredCandidate> results = new ArrayList<ScoredCandidate>(64);

        if (queryLen == 1) {
            collectSingleCharCandidates(dict, query, isPersian, smartTouch, seenWordIndices, results);
        } else {
            collectMultiCharCandidates(dict, composer, query, isPersian, smartTouch, seenWordIndices, results);
            // Missed-space split rescue (e.g., "سلامخوبی" -> "سلام خوبی", "thankyou" -> "thank you")
            if (queryLen >= 5) {
                tryAddSpaceSplitCandidates(dict, query, isPersian, results);
            }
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
            boolean sameAsTyped = candidate.equals(rawQuery) || candidate.equals(query);
            if (!sameAsTyped) {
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

    @Override
    public void getBigrams(WordComposer composer, CharSequence previousWord,
            WordCallback callback, int[] nextLettersFrequencies) {
        if (previousWord == null || callback == null) return;
        String rawPrev = previousWord.toString().trim();
        if (rawPrev.isEmpty()) return;

        boolean isPersian = FontUtils.containsPersian(rawPrev);
        if (!isPersian && LatinIME.sKeyboardSettings != null
                && FontUtils.isPersianLocale(LatinIME.sKeyboardSettings.inputLocale)) {
            isPersian = true;
        }

        List<String> predictions = getNextWordPredictions(rawPrev, isPersian, 12);
        if (predictions.isEmpty()) return;

        char typedFirst = (composer != null && composer.size() > 0)
                ? normalizeCharForKey(composer.getTypedWord().charAt(0), isPersian) : 0;

        int rank = 0;
        for (String nextWord : predictions) {
            int bigramFreq = Math.max(45, Suggest.MAXIMUM_BIGRAM_FREQUENCY - rank * 12);
            char firstChar = nextWord.charAt(0);
            if (typedFirst == 0 || normalizeCharForKey(firstChar, isPersian) == typedFirst
                    || SmartTouchEngine.getInstance().isSpatiallyClose(typedFirst, firstChar, isPersian)) {
                char[] chars = nextWord.toCharArray();
                callback.addWord(chars, 0, chars.length, bigramFreq, Suggest.DIC_MAIN, DataType.BIGRAM);
            }
            if (nextLettersFrequencies != null && firstChar < nextLettersFrequencies.length) {
                int boost = Math.max(12, 48 - rank * 6);
                nextLettersFrequencies[firstChar] = Math.min(255, nextLettersFrequencies[firstChar] + boost);
            }
            rank++;
        }
    }

    /**
     * Returns contextual next-word predictions following {@code prevWord} using both
     * user-learned bigrams and curated conversational bigrams.
     */
    public List<String> getNextWordPredictions(CharSequence prevWord, boolean isPersian, int maxCount) {
        if (prevWord == null || maxCount <= 0) return Collections.emptyList();
        String raw = prevWord.toString().trim();
        if (raw.isEmpty()) return Collections.emptyList();

        boolean persian = isPersian || FontUtils.containsPersian(raw);
        String key = persian ? normalizePersianWithoutZwnj(raw) : raw.toLowerCase();
        if (key.isEmpty()) return Collections.emptyList();

        LinkedHashSet<String> out = new LinkedHashSet<String>();

        // 1. Learned personal bigrams (sorted by highest count first)
        LinkedHashMap<String, Integer> learned = mLearnedBigrams.get(key);
        if (learned != null && !learned.isEmpty()) {
            List<Map.Entry<String, Integer>> sorted =
                    new ArrayList<Map.Entry<String, Integer>>(learned.entrySet());
            Collections.sort(sorted, new Comparator<Map.Entry<String, Integer>>() {
                @Override
                public int compare(Map.Entry<String, Integer> a, Map.Entry<String, Integer> b) {
                    return Integer.compare(b.getValue(), a.getValue());
                }
            });
            for (Map.Entry<String, Integer> e : sorted) {
                out.add(e.getKey());
                if (out.size() >= maxCount) break;
            }
        }

        // 2. Curated static bigrams
        if (out.size() < maxCount) {
            String[] statics = persian ? STATIC_FA_BIGRAMS.get(key) : STATIC_EN_BIGRAMS.get(key);
            if (statics == null && persian) {
                statics = STATIC_FA_BIGRAMS.get(normalizePersian(raw));
            }
            if (statics != null) {
                for (String w : statics) {
                    out.add(w);
                    if (out.size() >= maxCount) break;
                }
            }
        }

        return new ArrayList<String>(out);
    }

    /**
     * Records an observed consecutive word pair to adapt predictions to the user's phrasing style.
     */
    public void learnBigram(CharSequence prevWord, CharSequence word) {
        if (prevWord == null || word == null) return;
        String p = prevWord.toString().trim();
        String w = word.toString().trim();
        if (p.isEmpty() || w.isEmpty() || p.length() > 24 || w.length() > 24) return;
        if (w.indexOf(' ') >= 0 || !Character.isLetter(p.charAt(0)) || !Character.isLetter(w.charAt(0))) {
            return;
        }

        boolean persian = FontUtils.containsPersian(w) || FontUtils.containsPersian(p);
        String pKey = persian ? normalizePersianWithoutZwnj(p) : p.toLowerCase();
        String wVal = persian ? normalizePersian(w) : w.toLowerCase();
        if (pKey.isEmpty() || wVal.isEmpty() || pKey.equals(wVal)) return;

        if (mLearnedBigrams.size() >= MAX_LEARNED_BIGRAM_PREV_WORDS && !mLearnedBigrams.containsKey(pKey)) {
            return;
        }
        LinkedHashMap<String, Integer> map = mLearnedBigrams.get(pKey);
        if (map == null) {
            map = new LinkedHashMap<String, Integer>();
            LinkedHashMap<String, Integer> prev = mLearnedBigrams.putIfAbsent(pKey, map);
            if (prev != null) map = prev;
        }
        synchronized (map) {
            Integer cur = map.get(wVal);
            int nextCount = (cur == null ? 1 : Math.min(500, cur + 1));
            map.put(wVal, nextCount);
            if (map.size() > 16) {
                String oldestKey = map.keySet().iterator().next();
                map.remove(oldestKey);
            }
        }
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
            SmartTouchEngine smartTouch, IntSeenSet seen, ArrayList<ScoredCandidate> out) {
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
                out.add(new ScoredCandidate(wIdx, w, score, 1, w.length() > 1, 99f));
            }
        }

        char[] adj = smartTouch.getAdjacentChars(c0, isPersian, 3);
        for (char nc : adj) {
            int[] bucket = dict.singleCharBuckets.get(String.valueOf(nc));
            if (bucket == null) continue;
            float subCost = substitutionCost(c0, nc, null,
                    LatinKeyboardBaseView.NOT_A_TOUCH_COORDINATE,
                    LatinKeyboardBaseView.NOT_A_TOUCH_COORDINATE,
                    isPersian, smartTouch);
            int penalty = Math.round(subCost * 65f);
            int limit = Math.min(bucket.length, 30);
            for (int i = 0; i < limit; i++) {
                int wIdx = bucket[i];
                if (!seen.add(wIdx)) continue;
                String w = dict.words[wIdx];
                int score = dict.freqs[wIdx] - penalty;
                if (score >= 45) {
                    out.add(new ScoredCandidate(wIdx, w, score, 1, w.length() > 1, subCost));
                }
            }
        }
    }

    private void collectMultiCharCandidates(LangDict dict, WordComposer composer, String query,
            boolean isPersian, SmartTouchEngine smartTouch, IntSeenSet seen,
            ArrayList<ScoredCandidate> out) {
        final int L = query.length();
        final int[][] touchCodes = new int[L][];
        final int[] touchXs = new int[L];
        final int[] touchYs = new int[L];
        final boolean hasComposer = (composer.size() == L);
        if (hasComposer) {
            for (int i = 0; i < L; i++) {
                touchCodes[i] = composer.getCodesAt(i);
                touchXs[i] = composer.getTouchXAt(i);
                touchYs[i] = composer.getTouchYAt(i);
            }
        } else {
            for (int i = 0; i < L; i++) {
                touchXs[i] = LatinKeyboardBaseView.NOT_A_TOUCH_COORDINATE;
                touchYs[i] = LatinKeyboardBaseView.NOT_A_TOUCH_COORDINATE;
            }
        }

        String searchQuery = isPersian ? normalizePersianWithoutZwnj(query) : query;
        if (searchQuery.length() < 2) {
            searchQuery = query;
        }

        char q0 = searchQuery.charAt(0);
        char q1 = searchQuery.charAt(1);

        Set<String> exactAndNearBuckets = new LinkedHashSet<String>();
        Set<String> doubleFuzzyBuckets = new LinkedHashSet<String>();

        // 1. Exact 2-char prefix (after stripping ZWNJ for indexing)
        String exact2 = searchQuery.substring(0, 2);
        exactAndNearBuckets.add(exact2);

        // 2. Neighbors for char 0 and char 1
        char[] cands0 = collectNearbyChars(q0, touchCodes[0], isPersian, smartTouch, 7);
        int idx1InRaw = (query.length() > 1 && query.charAt(1) == '\u200C' && query.length() > 2) ? 2 : 1;
        int[] tc1 = (idx1InRaw < touchCodes.length) ? touchCodes[idx1InRaw] : null;
        char[] cands1 = collectNearbyChars(q1, tc1, isPersian, smartTouch, 7);

        for (char n1 : cands1) {
            exactAndNearBuckets.add(new String(new char[] { q0, n1 }));
        }
        for (char n0 : cands0) {
            exactAndNearBuckets.add(new String(new char[] { n0, q1 }));
        }
        // 3. Transposition of first two characters (e.g., "teh" -> "the", "اسلم" -> "سالم")
        if (q0 != q1) {
            exactAndNearBuckets.add(new String(new char[] { q1, q0 }));
        }
        // 4. Extra-char deletion at index 1 or index 0 (e.g., "سللام" -> "سلام")
        if (searchQuery.length() >= 3) {
            char q2 = searchQuery.charAt(2);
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

        // Scan exact prefix bucket deeply with pre-DP length/prefix guard beyond top 350
        int[] exactArr = dict.prefixBuckets.get(exact2);
        if (exactArr != null) {
            scoreBucket(dict, exactArr, EXACT_BUCKET_SCAN_LIMIT, true, query, searchQuery,
                    touchCodes, touchXs, touchYs, isPersian, smartTouch, seen, out);
        }

        // Scan single-edit / transposition / deletion buckets
        for (String bKey : exactAndNearBuckets) {
            if (bKey.equals(exact2)) continue;
            int[] arr = dict.prefixBuckets.get(bKey);
            if (arr != null) {
                scoreBucket(dict, arr, FUZZY_BUCKET_SCAN_LIMIT, false, query, searchQuery,
                        touchCodes, touchXs, touchYs, isPersian, smartTouch, seen, out);
            }
        }

        // Scan double-fuzzy buckets
        for (String bKey : doubleFuzzyBuckets) {
            int[] arr = dict.prefixBuckets.get(bKey);
            if (arr != null) {
                scoreBucket(dict, arr, DOUBLE_FUZZY_BUCKET_SCAN_LIMIT, false, query, searchQuery,
                        touchCodes, touchXs, touchYs, isPersian, smartTouch, seen, out);
            }
        }

        // 6. Single-char bucket for omitted 2nd letter (e.g. "سام" -> "سلام")
        int[] singleArr = dict.singleCharBuckets.get(String.valueOf(q0));
        if (singleArr != null) {
            scoreBucket(dict, singleArr, SINGLE_CHAR_BUCKET_LIMIT, false, query, searchQuery,
                    touchCodes, touchXs, touchYs, isPersian, smartTouch, seen, out);
        }

        // 7. Top frequent words scan for omitted 1st letter (e.g. "لام" -> "سلام")
        if (searchQuery.length() >= 3 && searchQuery.length() <= 8) {
            int scanTop = Math.min(dict.totalWords, TOP_WORDS_OMIT_FIRST_SCAN_LIMIT);
            int minLen = searchQuery.length();
            int maxLen = minLen + 1;
            for (int wIdx = 0; wIdx < scanTop; wIdx++) {
                String w = dict.words[wIdx];
                int wLen = w.length();
                if (wLen < minLen || wLen > maxLen) continue;
                if (w.charAt(0) == q0) continue; // Already handled by buckets above
                char w1 = w.charAt(1);
                if (w1 == q0 || smartTouch.isSpatiallyClose(w1, q0, isPersian)) {
                    if (seen.add(wIdx)) {
                        evaluateAndAddCandidate(dict, wIdx, w, query, searchQuery,
                                touchCodes, touchXs, touchYs, isPersian, smartTouch, out);
                    }
                }
            }
        }
    }

    /**
     * Detects missed spacebar taps between two common words (e.g., "سلامخوبی" -> "سلام خوبی",
     * "thankyou" -> "thank you") or an accidental bottom-row key instead of spacebar.
     */
    private void tryAddSpaceSplitCandidates(LangDict dict, String query, boolean isPersian,
            ArrayList<ScoredCandidate> out) {
        String clean = isPersian ? normalizePersianWithoutZwnj(query) : query;
        final int L = clean.length();
        if (L < 5 || L > 22) return;

        // Only split if typed string is NOT already a dominant single word in dictionary
        Integer exactIdx = dict.wordIndexMap.get(clean);
        int existingRaw = (exactIdx != null) ? dict.rawFreqs[exactIdx] : 0;
        if (existingRaw >= 5000) {
            return;
        }

        // Do not split if a genuine close alternative single-word edit (<= 0.72, e.g. heloo->hello, اسمان->آسمان) exists
        for (ScoredCandidate sc : out) {
            if (!sc.isPrefixCompletion && !sc.word.equals(clean) && sc.fullEditCost <= 0.72f) {
                return;
            }
        }

        String bestPair = null;
        int bestPairScore = 0;

        for (int k = 2; k <= L - 2; k++) {
            String left = clean.substring(0, k);
            String right = clean.substring(k);
            Integer idxL = dict.wordIndexMap.get(left);
            Integer idxR = dict.wordIndexMap.get(right);
            if (idxL != null && idxR != null) {
                int rawL = dict.rawFreqs[idxL];
                int rawR = dict.rawFreqs[idxR];
                boolean leftStrong = (left.length() >= 3 && rawL >= 1000) || (left.length() == 2 && rawL >= 50000);
                boolean rightStrong = (right.length() >= 3 && rawR >= 1000) || (right.length() == 2 && rawR >= 50000);
                boolean dominatesMerged = (existingRaw == 0)
                        || (rawL >= (long) existingRaw * 25L && rawR >= (long) existingRaw * 25L);
                if (leftStrong && rightStrong && dominatesMerged && ((long) rawL + rawR) >= 4000L) {
                    int score = (dict.freqs[idxL] + dict.freqs[idxR]) / 2 + 12;
                    if (score > bestPairScore) {
                        bestPairScore = score;
                        bestPair = left + " " + right;
                    }
                }
            }
        }

        // Also check 1 fat-finger bottom-row char instead of Space between two strong words
        if (bestPair == null && existingRaw < 400 && L >= 7) {
            for (int k = 3; k <= L - 4; k++) {
                char mid = clean.charAt(k);
                if (!isBottomRowSpaceAdjacent(mid, isPersian)) continue;
                String left = clean.substring(0, k);
                String right = clean.substring(k + 1);
                Integer idxL = dict.wordIndexMap.get(left);
                Integer idxR = dict.wordIndexMap.get(right);
                if (idxL != null && idxR != null) {
                    if (dict.rawFreqs[idxL] >= 2000 && dict.rawFreqs[idxR] >= 2000) {
                        int score = (dict.freqs[idxL] + dict.freqs[idxR]) / 2 + 2;
                        if (score > bestPairScore) {
                            bestPairScore = score;
                            bestPair = left + " " + right;
                        }
                    }
                }
            }
        }

        if (bestPair != null && bestPairScore >= 135) {
            out.add(new ScoredCandidate(-1, bestPair, bestPairScore, L, false, 0.80f));
        }
    }

    private static boolean isBottomRowSpaceAdjacent(char c, boolean isPersian) {
        if (isPersian) {
            return c == 'پ' || c == 'و' || c == 'د' || c == 'ر' || c == 'ز' || c == 'ک' || c == 'ب';
        }
        return c == 'c' || c == 'v' || c == 'b' || c == 'n' || c == 'm';
    }

    private char[] collectNearbyChars(char c, int[] touchCodes, boolean isPersian,
            SmartTouchEngine smartTouch, int maxCount) {
        char[] buf = new char[Math.min(16, maxCount + 4)];
        int count = 0;
        if (isPersian) {
            char variant = 0;
            if (c == 'ا') variant = 'آ';
            else if (c == 'آ') variant = 'ا';
            else if (c == 'ت') variant = 'ث';
            else if (c == 'ث') variant = 'ت';
            else if (c == 'ز') variant = 'ژ';
            else if (c == 'ژ') variant = 'ز';
            else if (c == 'د') variant = 'ذ';
            else if (c == 'ذ') variant = 'د';
            else if (c == 'ی') variant = 'ئ';
            else if (c == 'و') variant = 'ؤ';
            if (variant != 0) buf[count++] = variant;
        }
        if (touchCodes != null) {
            for (int code : touchCodes) {
                if (code <= 32) continue;
                char tc = isPersian
                        ? SmartTouchEngine.normalizeCharForLayout(code)
                        : Character.toLowerCase((char) code);
                if (tc != c && !containsChar(buf, count, tc)) {
                    buf[count++] = tc;
                    if (count >= buf.length) break;
                }
            }
        }
        if (count < maxCount) {
            char[] adj = smartTouch.getAdjacentChars(c, isPersian, maxCount);
            for (char ac : adj) {
                if (ac != c && !containsChar(buf, count, ac)) {
                    buf[count++] = ac;
                    if (count >= maxCount || count >= buf.length) break;
                }
            }
        }
        int limit = Math.min(maxCount, count);
        char[] out = new char[limit];
        System.arraycopy(buf, 0, out, 0, limit);
        return out;
    }

    private static boolean containsChar(char[] arr, int len, char target) {
        for (int i = 0; i < len; i++) {
            if (arr[i] == target) return true;
        }
        return false;
    }

    private void scoreBucket(LangDict dict, int[] bucket, int maxScan, boolean exactBucketMode,
            String query, String searchQuery, int[][] touchCodes, int[] touchXs, int[] touchYs,
            boolean isPersian, SmartTouchEngine smartTouch, IntSeenSet seen,
            ArrayList<ScoredCandidate> out) {
        final int L = query.length();
        final int Ls = searchQuery.length();
        final int maxLenDiff = (Ls >= 5) ? 2 : 1;
        final int limit = Math.min(bucket.length, maxScan);
        for (int i = 0; i < limit; i++) {
            int wIdx = bucket[i];
            String w = dict.words[wIdx];
            int M = w.length();
            boolean canFullMatch = Math.abs(M - Ls) <= maxLenDiff && Math.max(L, M) <= 18;
            boolean canPrefixMatch = M > Ls && M <= Ls + 7 && Ls <= 12
                    && (w.startsWith(searchQuery) || (Ls >= 2 && L == Ls));
            if (!canFullMatch && !canPrefixMatch) {
                continue;
            }
            if (exactBucketMode && i >= 350) {
                if (Math.abs(M - Ls) > 2 && !(M > Ls && w.startsWith(searchQuery))) {
                    continue;
                }
            }
            if (!seen.add(wIdx)) continue;
            evaluateAndAddCandidate(dict, wIdx, w, query, searchQuery,
                    touchCodes, touchXs, touchYs, isPersian, smartTouch, out);
        }
    }

    private void evaluateAndAddCandidate(LangDict dict, int wIdx, String w, String query,
            String searchQuery, int[][] touchCodes, int[] touchXs, int[] touchYs,
            boolean isPersian, SmartTouchEngine smartTouch, ArrayList<ScoredCandidate> out) {
        final int L = query.length();
        final int Ls = searchQuery.length();
        final int M = w.length();
        final int baseFreq = dict.freqs[wIdx];

        int bestScore = Integer.MIN_VALUE;
        int bestPrefixMatchedLen = Ls;
        boolean bestIsPrefix = false;
        float bestFullCost = 99f;

        // A. Full-word spatial Damerau-Levenshtein matching (for corrections & exact matches)
        int maxLenDiff = (Ls >= 5) ? 2 : 1;
        if (Math.abs(M - Ls) <= maxLenDiff && Math.max(L, M) <= 18) {
            float maxCost = (L <= 3) ? 1.05f : (L <= 5 ? 1.50f : 2.10f);
            float fullCost = computeSpatialEditCost(query, w, M, touchCodes, touchXs, touchYs,
                    isPersian, smartTouch, maxCost);
            if (fullCost <= maxCost) {
                int s = baseFreq - Math.round(fullCost * 95.0f);
                if (fullCost == 0.0f) {
                    s += 48;
                } else {
                    if (fullCost <= 0.15f) {
                        s += 24; // Same physical key variant (e.g. 'ا' vs 'آ')
                    }
                    if (M == Ls) {
                        s += 6;
                    }
                }
                if (s > bestScore) {
                    bestScore = s;
                    bestPrefixMatchedLen = M;
                    bestIsPrefix = false;
                    bestFullCost = fullCost;
                }
            }
        }

        // B. Prefix completion matching (for partial typing like "سل" -> "سلام", or "شل" -> "سلام")
        if (M > Ls && M <= Ls + 7 && Ls <= 12) {
            if (w.startsWith(searchQuery)) {
                int lenPenalty = Math.max(0, (M - Ls - 2) * 3);
                int s = baseFreq + 24 - lenPenalty;
                if (s > bestScore) {
                    bestScore = s;
                    bestPrefixMatchedLen = Ls;
                    bestIsPrefix = true;
                }
            } else if (Ls >= 2 && L == Ls) {
                // At 2 chars only same-key variants (e.g. "اب"->"آبی") fuzzy-complete; >=3 chars allow neighbor slips
                float maxPrefCost = (Ls == 2) ? 0.20f : (L <= 4 ? 0.65f : 0.90f);
                float prefixCost = computeSpatialEditCost(query, w, L, touchCodes, touchXs, touchYs,
                        isPersian, smartTouch, maxPrefCost);
                if (prefixCost <= maxPrefCost) {
                    int s = baseFreq - Math.round(prefixCost * 95.0f) - Math.max(0, (M - L - 1) * 4);
                    if (s > bestScore) {
                        bestScore = s;
                        bestPrefixMatchedLen = L;
                        bestIsPrefix = true;
                    }
                }
                if (L >= 3 && M > L + 1 && w.charAt(0) == query.charAt(0)) {
                    float prefSkipCost = computeSpatialEditCost(query, w, L + 1, touchCodes, touchXs, touchYs,
                            isPersian, smartTouch, 0.68f);
                    if (prefSkipCost <= 0.68f) {
                        int s = baseFreq - Math.round(prefSkipCost * 95.0f) - Math.max(0, (M - (L + 1) - 1) * 4);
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
            out.add(new ScoredCandidate(wIdx, w, bestScore, bestPrefixMatchedLen, bestIsPrefix, bestFullCost));
        }
    }

    /**
     * Weighted spatial Optimal String Alignment (Damerau-Levenshtein) cost between
     * {@code query} and {@code target[0..targetLen)}, with zero-allocation scratch DP buffers
     * and early lower-bound pruning when minimum row cost exceeds {@code maxCost}.
     */
    private float computeSpatialEditCost(String query, String target, int targetLen,
            int[][] touchCodes, int[] touchXs, int[] touchYs,
            boolean isPersian, SmartTouchEngine smartTouch, float maxCost) {
        final int n = query.length();
        final int m = targetLen;
        if (n == 0) return m;
        if (m == 0) return n;

        // Fast exact check when lengths match
        if (n == m && query.regionMatches(0, target, 0, n)) {
            return 0.0f;
        }

        final DpScratch scratch = sScratch.get();
        final boolean useScratch = (n < DpScratch.MAX_DIM && m < DpScratch.MAX_DIM);
        final float[][] dp = useScratch ? scratch.dp : new float[n + 1][m + 1];
        final float[] delCosts = useScratch ? scratch.delCosts : new float[n];
        final float[] insCosts = useScratch ? scratch.insCosts : new float[m];

        dp[0][0] = 0f;
        for (int i = 1; i <= n; i++) {
            float dCost = deletionCost(query, i - 1, isPersian, smartTouch);
            delCosts[i - 1] = dCost;
            dp[i][0] = dp[i - 1][0] + dCost;
        }
        for (int j = 1; j <= m; j++) {
            float iCost = insertionCost(target, j - 1);
            insCosts[j - 1] = iCost;
            dp[0][j] = dp[0][j - 1] + iCost;
        }

        float prevRowMin = 0f;
        for (int i = 1; i <= n; i++) {
            final char qc = query.charAt(i - 1);
            final char qPrev = (i > 1) ? query.charAt(i - 2) : 0;
            final float delCostI = delCosts[i - 1];
            final int[] tCodes = (touchCodes != null && (i - 1) < touchCodes.length) ? touchCodes[i - 1] : null;
            final int tx = (touchXs != null && (i - 1) < touchXs.length)
                    ? touchXs[i - 1] : LatinKeyboardBaseView.NOT_A_TOUCH_COORDINATE;
            final int ty = (touchYs != null && (i - 1) < touchYs.length)
                    ? touchYs[i - 1] : LatinKeyboardBaseView.NOT_A_TOUCH_COORDINATE;

            final float[] dpRow = dp[i];
            final float[] dpPrev = dp[i - 1];
            final float[] dpPrev2 = (i > 1) ? dp[i - 2] : null;

            float curRowMin = dpRow[0];
            for (int j = 1; j <= m; j++) {
                char wc = target.charAt(j - 1);
                float sub = substitutionCost(qc, wc, tCodes, tx, ty, isPersian, smartTouch);
                float cost = dpPrev[j - 1] + sub;

                float del = dpPrev[j] + delCostI;
                if (del < cost) cost = del;

                float ins = dpRow[j - 1] + insCosts[j - 1];
                if (ins < cost) cost = ins;

                // Adjacent transposition (e.g. "teh" -> "the")
                if (i > 1 && j > 1 && qc == target.charAt(j - 2) && qPrev == wc) {
                    float trans = dpPrev2[j - 2] + 0.50f;
                    if (trans < cost) cost = trans;
                }

                dpRow[j] = cost;
                if (cost < curRowMin) {
                    curRowMin = cost;
                }
            }
            if (i >= 2 && curRowMin > maxCost && prevRowMin > maxCost) {
                return maxCost + 1.0f;
            }
            prevRowMin = curRowMin;
        }
        return dp[n][m];
    }

    private float substitutionCost(char qChar, char wChar, int[] touchCodes, int touchX, int touchY,
            boolean isPersian, SmartTouchEngine smartTouch) {
        if (qChar == wChar) return 0.0f;
        // Persian popup variants on the same key (e.g. 'ا' vs 'آ', 'ت' vs 'ث', 'ز' vs 'ژ')
        if (isPersian && SmartTouchEngine.isVariantPair(qChar, wChar)) return 0.10f;

        float continuousCost = smartTouch.getTouchSubstitutionCost(touchX, touchY, wChar, isPersian);

        float proxRankCost = -1f;
        if (touchCodes != null) {
            for (int rank = 1; rank < Math.min(4, touchCodes.length); rank++) {
                int code = touchCodes[rank];
                if (code <= 32) continue;
                char tc = isPersian ? normalizePersianChar((char) code) : Character.toLowerCase((char) code);
                if (tc == wChar) {
                    proxRankCost = 0.24f + (rank - 1) * 0.07f;
                    break;
                }
            }
        }

        if (continuousCost >= 0f && proxRankCost >= 0f) {
            return 0.65f * continuousCost + 0.35f * proxRankCost;
        }
        if (continuousCost >= 0f) {
            return continuousCost;
        }
        if (proxRankCost >= 0f) {
            return proxRankCost;
        }

        float dist = smartTouch.getKeyDistanceNorm(qChar, wChar, isPersian);
        if (dist <= 1.15f) {
            return 0.22f + 0.14f * dist;
        } else if (dist <= 1.55f) {
            return 0.58f;
        } else if (dist <= 2.30f) {
            return 0.85f;
        }
        return 1.35f;
    }

    private float insertionCost(String target, int j) {
        char c = target.charAt(j);
        if (!Character.isLetter(c)) {
            return 1.05f; // Punctuation insertion (e.g. '-' in "thank-you") should not beat missed space
        }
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
        if (c == '\u200C') {
            return 0.08f; // ZWNJ omission tolerance against corpus
        }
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
     * "yoy"=93, "helo"=580) or missing Alef-Madda spelling ("اسمان", "ادرس", "ایا", "اب")
     * should yield to a vastly more common close correction.
     */
    public boolean shouldOverrideTypedWord(CharSequence typedWord, CharSequence topSuggestion) {
        if (typedWord == null || topSuggestion == null) return false;
        String typedStr = typedWord.toString();
        String topStr = topSuggestion.toString();
        if (typedStr.length() < 2) return false;

        // Missing Alef-Madda at start (e.g. "اب"->"آب", "ایا"->"آیا", "ادرس"->"آدرس", "اسمان"->"آسمان")
        if (isAlefMaddaUpgrade(typedStr, topStr)) {
            int typedRaw = getWordRawFreq(typedStr);
            int topRaw = getWordRawFreq(topStr);
            if (typedRaw <= 0) return true;
            if (typedRaw < 1200 && topRaw >= (long) typedRaw * 6L) {
                return true;
            }
        }

        if (typedStr.length() < 3) return false;

        int typedRaw = getWordRawFreq(typedStr);
        if (typedRaw <= 0) return true;

        // Space-split rescue overriding rare concatenated corpus tokens when both halves dominate
        if (typedRaw < 5000 && isDominantSpaceSplit(typedStr, topStr, typedRaw)) {
            return true;
        }

        if (typedRaw >= RARE_WORD_OVERRIDE_THRESHOLD) return false;

        int topRaw = getWordRawFreq(topStr);
        if (topRaw <= 0) return false;

        if (topStr.length() > typedStr.length() + 1) {
            return false;
        }
        return topRaw >= (long) typedRaw * OVERRIDE_FREQ_RATIO;
    }

    private static boolean isAlefMaddaUpgrade(String typedStr, String topStr) {
        String a = normalizePersianWithoutZwnj(typedStr);
        String b = normalizePersianWithoutZwnj(topStr);
        if (a.length() < 2 || a.length() != b.length()) return false;
        if (a.charAt(0) != 'ا' || b.charAt(0) != 'آ') return false;
        return a.regionMatches(1, b, 1, a.length() - 1);
    }

    private boolean isDominantSpaceSplit(String typedStr, String topStr, int typedRaw) {
        int sp = topStr.indexOf(' ');
        if (sp <= 0 || sp >= topStr.length() - 1) return false;
        String left = topStr.substring(0, sp);
        String right = topStr.substring(sp + 1);
        if (!typedStr.equalsIgnoreCase(left + right)) {
            // Also allow bottom-row fat-finger char removed (length + 0)
            if (typedStr.length() != topStr.length()) return false;
            if (!typedStr.regionMatches(true, 0, left, 0, left.length())
                    || !typedStr.regionMatches(true, left.length() + 1, right, 0, right.length())) {
                return false;
            }
        }
        if (typedRaw < 400) return true;
        int rawL = getWordRawFreq(left);
        int rawR = getWordRawFreq(right);
        return rawL >= (long) typedRaw * 25L && rawR >= (long) typedRaw * 25L;
    }

    public int getWordRawFreq(CharSequence word) {
        if (word == null || word.length() == 0) return 0;
        String w = word.toString();
        boolean isPersian = FontUtils.containsPersian(w);
        LangDict dict = isPersian ? mDictFa : mDictEn;
        if (!dict.isLoaded) return 0;
        String key = isPersian ? normalizePersian(w) : w.toLowerCase();
        Integer idx = dict.wordIndexMap.get(key);
        if (idx == null && isPersian) {
            idx = dict.wordIndexMap.get(normalizePersianWithoutZwnj(w));
        }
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
            String norm = normalizePersian(w);
            if (!norm.isEmpty() && mDictFa.wordIndexMap.containsKey(norm)) {
                return true;
            }
            String noZwnj = normalizePersianWithoutZwnj(w);
            return !noZwnj.isEmpty() && mDictFa.wordIndexMap.containsKey(noZwnj);
        } else {
            if (!mDictEn.isLoaded) return false;
            return mDictEn.wordIndexMap.containsKey(w.toLowerCase());
        }
    }

    public int getSize() {
        return mDictFa.totalWords + mDictEn.totalWords;
    }

    private static char normalizeCharForKey(char c, boolean isPersian) {
        return isPersian ? normalizePersianChar(c) : Character.toLowerCase(c);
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

    public static String normalizePersianWithoutZwnj(String input) {
        String s = normalizePersian(input);
        if (s.indexOf('\u200C') < 0) return s;
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c != '\u200C') {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    public static String normalizePersian(String input) {
        if (input == null) return "";
        final int len = input.length();
        boolean needsChange = false;
        for (int i = 0; i < len; i++) {
            char c = input.charAt(i);
            if (c == '\u064A' || c == '\u0649' || c == '\u0643'
                    || (c >= '\u06C0' && c <= '\u06C2')
                    || (c >= '\u064B' && c <= '\u0652')
                    || c == '\u0654') {
                needsChange = true;
                break;
            }
        }
        if (!needsChange) {
            return input;
        }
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
