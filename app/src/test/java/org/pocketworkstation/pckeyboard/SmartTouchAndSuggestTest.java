package org.pocketworkstation.pckeyboard;

import android.content.Context;
import android.content.res.Configuration;
import android.content.res.Resources;
import androidx.test.core.app.ApplicationProvider;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.pocketworkstation.pckeyboard.Keyboard.Key;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import java.util.List;
import java.util.Locale;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 36)
public class SmartTouchAndSuggestTest {

    private Context mContext;
    private Suggest mSuggest;
    private FastDictionary mFastDict;

    @Before
    public void setUp() {
        mContext = ApplicationProvider.getApplicationContext();
        SmartTouchEngine.getInstance().resetForTest();
        SmartTouchEngine.getInstance().setEnabledForTest(true);
        LatinIME.sKeyboardSettings.inputLocale = new Locale("fa");
        mSuggest = new Suggest(mContext, (int[]) null);
        mSuggest.setCorrectionMode(Suggest.CORRECTION_FULL_BIGRAM);
        Dictionary mainDict = mSuggest.getMainDictionary();
        assertTrue(mainDict instanceof FastDictionary);
        mFastDict = (FastDictionary) mainDict;
        assertTrue("Dictionaries should finish loading", mFastDict.awaitLoaded(10000));
    }

    @After
    public void tearDown() {
        if (mSuggest != null) {
            mSuggest.close();
        }
        SmartTouchEngine.getInstance().resetForTest();
    }

    private WordComposer buildComposer(String typed) {
        WordComposer composer = new WordComposer();
        for (int i = 0; i < typed.length(); i++) {
            char c = typed.charAt(i);
            composer.add(c, new int[] { c });
        }
        return composer;
    }

    @Test
    public void persianPrefix_sal_predictsSalamAndBoostsAlefPrior() {
        WordComposer wc = buildComposer("سل");
        List<CharSequence> suggestions = mSuggest.getSuggestions(null, wc, false, null);
        assertNotNull(suggestions);
        assertTrue("Expected at least 2 suggestions for سل", suggestions.size() >= 2);
        assertEquals("سل", suggestions.get(0).toString());
        assertEquals("سلام", suggestions.get(1).toString());

        int[] freqs = mSuggest.getNextLettersFrequencies();
        assertTrue("Next letter 'ا' frequency should be boosted for Persian", freqs['ا'] > 0);
        SmartTouchEngine.getInstance().updateNextLetterPriors(freqs);
        assertTrue("SmartTouchEngine prior for 'ا' should be high",
                SmartTouchEngine.getInstance().getNextLetterPrior('ا') > 0.4f);
    }

    @Test
    public void persianTypos_autoCorrectToSalam() {
        String[] typos = { "سلم", "شلام", "سلتم", "سللام", "شلتم", "سلا" };
        for (String typo : typos) {
            WordComposer wc = buildComposer(typo);
            List<CharSequence> suggestions = mSuggest.getSuggestions(null, wc, false, null);
            assertTrue("Expected correction for " + typo, suggestions.size() >= 2);
            assertEquals("Expected typed word at index 0 for " + typo, typo, suggestions.get(0).toString());
            assertEquals("Expected سلام as top correction for " + typo, "سلام", suggestions.get(1).toString());
            assertFalse("Typo " + typo + " should allow auto-correction",
                    mSuggest.shouldConsiderTypedWordValid(typo, suggestions));
        }
    }

    @Test
    public void persianValidCommonWord_salem_isNotOverwritten() {
        WordComposer wc = buildComposer("سالم");
        List<CharSequence> suggestions = mSuggest.getSuggestions(null, wc, false, null);
        assertTrue(suggestions.size() >= 1);
        assertEquals("سالم", suggestions.get(0).toString());
        assertTrue("Valid common word سالم should remain valid",
                mSuggest.shouldConsiderTypedWordValid("سالم", suggestions));
    }

    @Test
    public void englishTypos_autoCorrectAccurately() {
        LatinIME.sKeyboardSettings.inputLocale = Locale.ENGLISH;
        String[][] cases = {
                { "teh", "the" },
                { "yoy", "you" },
                { "heloo", "hello" }
        };
        for (String[] pair : cases) {
            WordComposer wc = buildComposer(pair[0]);
            List<CharSequence> suggestions = mSuggest.getSuggestions(null, wc, false, null);
            assertTrue("Expected correction for " + pair[0], suggestions.size() >= 2);
            assertEquals(pair[0], suggestions.get(0).toString());
            assertEquals("Expected " + pair[1] + " for " + pair[0], pair[1], suggestions.get(1).toString());
            assertFalse("Rare typo " + pair[0] + " should yield to " + pair[1],
                    mSuggest.shouldConsiderTypedWordValid(pair[0], suggestions));
        }

        // "helo" has both "help" (freq 6.6M, o->p adjacent) and "hello" (freq 405k, double-l)
        WordComposer helo = buildComposer("helo");
        List<CharSequence> heloSuggs = mSuggest.getSuggestions(null, helo, false, null);
        assertTrue(heloSuggs.size() >= 3);
        String topHelo = heloSuggs.get(1).toString();
        assertTrue("Expected help or hello for helo, got " + topHelo,
                "help".equals(topHelo) || "hello".equals(topHelo));
        assertTrue("Expected hello in top suggestions for helo",
                containsSuggestion(heloSuggs, "hello"));
        assertFalse(mSuggest.shouldConsiderTypedWordValid("helo", heloSuggs));

        WordComposer hellp = buildComposer("hellp");
        List<CharSequence> hellpSuggs = mSuggest.getSuggestions(null, hellp, false, null);
        assertTrue(hellpSuggs.size() >= 2);
        String top = hellpSuggs.get(1).toString();
        assertTrue("Expected hello or help for hellp, got " + top,
                "hello".equals(top) || "help".equals(top));
        assertFalse(mSuggest.shouldConsiderTypedWordValid("hellp", hellpSuggs));

        WordComposer from = buildComposer("from");
        List<CharSequence> fromSuggs = mSuggest.getSuggestions(null, from, false, null);
        assertTrue("Valid word from must stay valid",
                mSuggest.shouldConsiderTypedWordValid("from", fromSuggs));
    }

    @Test
    public void persianAlefMadda_autoCorrectsMissingMaddaAndPreservesValidWords() {
        String[][] pairs = {
                { "اسمان", "آسمان" },
                { "ادرس", "آدرس" },
                { "ایا", "آیا" },
                { "اب", "آب" }
        };
        for (String[] pair : pairs) {
            WordComposer wc = buildComposer(pair[0]);
            List<CharSequence> suggestions = mSuggest.getSuggestions(null, wc, false, null);
            assertTrue("Expected suggestions for " + pair[0], suggestions.size() >= 2);
            assertEquals("Expected Alef-Madda upgrade for " + pair[0], pair[1], suggestions.get(1).toString());
            assertFalse("Missing Madda " + pair[0] + " should auto-correct to " + pair[1],
                    mSuggest.shouldConsiderTypedWordValid(pair[0], suggestions));
        }

        // High-freq valid word starting with alef must NOT be force-replaced
        WordComposer wcValid = buildComposer("ان");
        List<CharSequence> validSuggs = mSuggest.getSuggestions(null, wcValid, false, null);
        assertTrue("High-frequency word ان should stay valid",
                mSuggest.shouldConsiderTypedWordValid("ان", validSuggs));
    }

    @Test
    public void persianZwnj_isAcceptedAsValidAndSuggestsCompletions() {
        assertTrue("ZWNJ word می‌خوام should be considered valid", mFastDict.isValidWord("می\u200Cخوام"));
        WordComposer wc = buildComposer("می\u200Cخوام");
        List<CharSequence> suggs = mSuggest.getSuggestions(null, wc, false, null);
        assertTrue("User-typed ZWNJ word must stay valid",
                mSuggest.shouldConsiderTypedWordValid("می\u200Cخوام", suggs));

        WordComposer partial = buildComposer("می\u200Cخوا");
        List<CharSequence> partialSuggs = mSuggest.getSuggestions(null, partial, false, null);
        assertTrue("Partial ZWNJ input should predict می‌خوام/میخوام",
                containsSuggestion(partialSuggs, "میخوام"));
    }

    @Test
    public void missedSpace_splitsMergedPersianAndEnglishWords() {
        WordComposer faMerged = buildComposer("سلامخوبی");
        List<CharSequence> faSuggs = mSuggest.getSuggestions(null, faMerged, false, null);
        assertTrue("Expected split suggestion for سلامخوبی", faSuggs.size() >= 2);
        assertEquals("سلام خوبی", faSuggs.get(1).toString());
        assertFalse("Merged string سلامخوبی should auto-correct to سلام خوبی",
                mSuggest.shouldConsiderTypedWordValid("سلامخوبی", faSuggs));

        LatinIME.sKeyboardSettings.inputLocale = Locale.ENGLISH;
        WordComposer enMerged = buildComposer("thankyou");
        List<CharSequence> enSuggs = mSuggest.getSuggestions(null, enMerged, false, null);
        assertTrue("Expected split suggestion for thankyou", enSuggs.size() >= 2);
        assertEquals("thank you", enSuggs.get(1).toString());
        assertFalse("Merged string thankyou should auto-correct to thank you",
                mSuggest.shouldConsiderTypedWordValid("thankyou", enSuggs));
    }

    @Test
    public void persianQuestionMark_usedInSymbolsPopupAndLabel() {
        Configuration faConfig = new Configuration(mContext.getResources().getConfiguration());
        faConfig.setLocale(new Locale("fa"));
        Context faCtx = mContext.createConfigurationContext(faConfig);

        assertEquals("؟123", faCtx.getString(R.string.label_symbol_key));

        Keyboard faSymbols = new Keyboard(faCtx, 200, R.xml.kbd_symbols);
        boolean foundReversedQuestion = false;
        for (Key k : faSymbols.getKeys()) {
            if (k != null && k.codes != null && k.codes.length > 0 && k.codes[0] == '\u061F') {
                foundReversedQuestion = true;
                break;
            }
        }
        assertTrue("Persian kbd_symbols must contain reversed question mark ؟ (U+061F)", foundReversedQuestion);

        Keyboard faPunctPopup = new Keyboard(faCtx, 200, R.xml.popup_punctuation);
        boolean foundInPopup = false;
        boolean foundAsciiInPopup = false;
        for (Key k : faPunctPopup.getKeys()) {
            if (k != null && k.codes != null && k.codes.length > 0) {
                if (k.codes[0] == '\u061F') foundInPopup = true;
                if (k.codes[0] == '?') foundAsciiInPopup = true;
            }
        }
        assertTrue("Persian popup_punctuation must contain ؟", foundInPopup);
        assertFalse("Persian popup_punctuation should use ؟ rather than ?", foundAsciiInPopup);

        // Verify Key.getPopupKeyboard() honors LatinIME.sKeyboardSettings.inputLocale ("fa") even under English host locale
        LatinIME.sKeyboardSettings.inputLocale = new Locale("fa");
        Keyboard hostSymbols = new Keyboard(mContext, 200, R.xml.kbd_symbols, R.id.mode_symbols);
        Key dotKey = null;
        for (Key k : hostSymbols.getKeys()) {
            if (k != null && k.codes != null && k.codes.length > 0 && k.codes[0] == '.') {
                dotKey = k;
                break;
            }
        }
        assertNotNull("Symbols keyboard should have '.' key", dotKey);
        Keyboard resolvedPopup = dotKey.getPopupKeyboard(mContext, 0);
        assertNotNull(resolvedPopup);
        boolean resolvedHasPersianQ = false;
        for (Key k : resolvedPopup.getKeys()) {
            if (k != null && k.codes != null && k.codes.length > 0 && k.codes[0] == '\u061F') {
                resolvedHasPersianQ = true;
                break;
            }
        }
        assertTrue("Key.getPopupKeyboard() should resolve xml-fa popup when inputLocale is fa", resolvedHasPersianQ);
    }

    @Test
    public void bayesianTouch_borderlineSnapsToExpectedLetter_coreTapProtected() {
        Keyboard mockKbd = new Keyboard(mContext, 200, R.xml.kbd_qwerty);
        Key[] keys = new Key[4];
        int[] nearest = new int[] { 0, 1, 2, 3 };

        keys[0] = makeKey(mockKbd, 'ل', 400, 120, 100, 120);
        keys[1] = makeKey(mockKbd, 'ا', 500, 120, 100, 120);
        keys[2] = makeKey(mockKbd, 'ت', 600, 120, 100, 120);
        keys[3] = makeKey(mockKbd, LatinIME.ASCII_SPACE, 200, 240, 500, 120);
        keys[3].modifier = true;

        int[] priors = new int[SmartTouchEngine.NEXT_LETTERS_ARRAY_SIZE];
        priors['ا'] = 255;
        priors['ت'] = 0;

        SmartTouchEngine engine = SmartTouchEngine.getInstance();
        engine.updateNextLetterPriors(priors);

        int[] outCodes = new int[12];
        int borderIdx = engine.detectKeyIndexAndNearbyCodes(mockKbd, keys, 608, 180, nearest, true, 160 * 160, outCodes);
        assertEquals("Borderline tap near 'ا' should dynamically decode to 'ا'", 1, borderIdx);

        int coreIdx = engine.detectKeyIndexAndNearbyCodes(mockKbd, keys, 650, 180, nearest, true, 160 * 160, outCodes);
        assertEquals("Dead-center tap on 'ت' must NOT be stolen by 'ا'", 2, coreIdx);
    }

    @Test
    public void nonAlphabetKeyboard_preservesGeometryAndSkipsSpaceRescue() {
        SmartTouchEngine engine = SmartTouchEngine.getInstance();
        // First load a valid English alphabet layout
        Keyboard mockKbd = new Keyboard(mContext, 200, R.xml.kbd_qwerty);
        Key[] alphaKeys = new Key[26];
        for (int i = 0; i < 26; i++) {
            alphaKeys[i] = makeKey(mockKbd, 'a' + i, (i % 10) * 100, (i / 10) * 120, 100, 120);
        }
        engine.updateLayout(alphaKeys, false);
        assertTrue(engine.isCurrentLayoutAlphabet());

        // Now load a symbol-like layout (< 18 letters)
        Key[] symKeys = new Key[24];
        for (int i = 0; i < 23; i++) {
            symKeys[i] = makeKey(mockKbd, '1' + (i % 9), (i % 10) * 100, (i / 10) * 120, 100, 120);
        }
        symKeys[23] = makeKey(mockKbd, LatinIME.ASCII_SPACE, 200, 240, 600, 120);
        symKeys[23].modifier = true;

        int[] priors = new int[SmartTouchEngine.NEXT_LETTERS_ARRAY_SIZE];
        priors['1'] = 255;
        engine.updateNextLetterPriors(priors);
        engine.updateLayout(symKeys, false);

        assertFalse("Symbol keyboard must not be flagged as alphabet layout", engine.isCurrentLayoutAlphabet());
        // Previously loaded priors cleared, and spacebar rescue disabled on symbol layout
        int idx = engine.detectKeyIndexAndNearbyCodes(mockKbd, symKeys, 550, 248,
                new int[] { 23, 5 }, true, 160 * 160, null);
        assertEquals("Spacebar top edge must stay Spacebar on symbol layout", 23, idx);
    }

    @Test
    public void spacebarTopEdgeRescue_activatesWhenComposingWithBottomRowPrior() {
        Keyboard mockKbd = new Keyboard(mContext, 200, R.xml.kbd_qwerty);
        Key[] keys = new Key[2];
        int[] nearest = new int[] { 0, 1 };

        keys[0] = makeKey(mockKbd, 'و', 500, 120, 100, 120);
        keys[1] = makeKey(mockKbd, LatinIME.ASCII_SPACE, 200, 240, 600, 120);
        keys[1].modifier = true;

        SmartTouchEngine engine = SmartTouchEngine.getInstance();
        int[] priors = new int[SmartTouchEngine.NEXT_LETTERS_ARRAY_SIZE];
        priors['و'] = 220;
        engine.updateNextLetterPriors(priors);

        int rescued = engine.detectKeyIndexAndNearbyCodes(mockKbd, keys, 550, 248, nearest, true, 160 * 160, null);
        assertEquals("Top edge of spacebar below high-prior 'و' should rescue 'و'", 0, rescued);

        engine.updateNextLetterPriors(null);
        int normalSpace = engine.detectKeyIndexAndNearbyCodes(mockKbd, keys, 550, 248, nearest, true, 160 * 160, null);
        assertEquals("Without priors, spacebar tap should remain Spacebar", 1, normalSpace);
    }

    @Test
    public void continuousTouchCoords_andPerLanguageEmaBias_isolatedBetweenFaAndEn() {
        Keyboard mockKbd = new Keyboard(mContext, 200, R.xml.kbd_qwerty);
        Key[] enKeys = new Key[26];
        for (int i = 0; i < 26; i++) {
            enKeys[i] = makeKey(mockKbd, 'a' + i, (i % 10) * 100, (i / 10) * 120, 100, 120);
        }
        SmartTouchEngine engine = SmartTouchEngine.getInstance();
        engine.updateLayout(enKeys, false);

        // Near right edge of 'a' (center 50) toward 'b' (center 150) at x=95
        float costToA = engine.getTouchSubstitutionCost(95, 60, 'a', false);
        float costToB = engine.getTouchSubstitutionCost(95, 60, 'b', false);
        float costToF = engine.getTouchSubstitutionCost(95, 60, 'f', false);
        assertTrue("Continuous touch cost to nearby 'a' should be valid", costToA >= 0f);
        assertTrue("Touch shifted toward 'b' should make 'b' much cheaper than distant 'f'",
                costToB >= 0f && (costToF < 0f || costToB < costToF));

        // Learn English bias (+x) without disturbing Persian bias
        for (int i = 0; i < 30; i++) {
            engine.recordTouchSample('a', 70, 72, false);
        }
        assertTrue("EN bias X should drift positive", engine.getBiasXRatio(false) > 0.08f);
        assertEquals("FA bias X should stay isolated at 0", 0f, engine.getBiasXRatio(true), 0.0001f);

        float prevEnX = engine.getBiasXRatio(false);
        engine.recordTouchSample('a', 450, 60, false);
        assertEquals("Outlier touch must not perturb learned EMA bias", prevEnX, engine.getBiasXRatio(false), 0.0001f);

        // Persist and reload from SharedPreferences
        engine.persistBiases(mContext);
        engine.resetForTest();
        engine.loadBiasesIfNeeded(mContext);
        assertEquals("Persisted EN bias X should reload", prevEnX, engine.getBiasXRatio(false), 0.001f);
        assertEquals("Persisted FA bias X should remain 0", 0f, engine.getBiasXRatio(true), 0.0001f);
    }

    @Test
    public void contextualBigrams_predictNextWordAndLearnUserPhrases() {
        List<CharSequence> faNext = mSuggest.getNextWordPredictions("سلام", true, 3);
        assertFalse("Expected curated next-word predictions after سلام", faNext.isEmpty());
        assertTrue("Expected عزیزم or خوبی after سلام",
                containsSuggestion(faNext, "عزیزم") || containsSuggestion(faNext, "خوبی"));

        List<CharSequence> enNext = mSuggest.getNextWordPredictions("thank", false, 3);
        assertFalse("Expected curated next-word prediction after thank", enNext.isEmpty());
        assertEquals("you", enNext.get(0).toString());

        // Typing 'خ' with prevWord='سلام' boosts 'خوبی' via bigram
        WordComposer wc = buildComposer("خ");
        List<CharSequence> boosted = mSuggest.getSuggestions(null, wc, false, "سلام");
        assertTrue("Typing خ after سلام should suggest خوبی", containsSuggestion(boosted, "خوبی"));

        // Adaptive user phrase learning prioritizes newly repeated pair
        mSuggest.learnBigram("برنامه", "نویسی");
        mSuggest.learnBigram("برنامه", "نویسی");
        List<CharSequence> learned = mSuggest.getNextWordPredictions("برنامه", true, 3);
        assertTrue("Learned bigram برنامه -> نویسی should appear in next-word predictions",
                containsSuggestion(learned, "نویسی"));
    }

    @Test
    public void longSentenceTyping_remainsFastAndAccurate() {
        String[] words = { "سلام", "خوبی", "چه", "خبر", "بیا", "بریم" };
        // Warm up JIT / caches
        mSuggest.getSuggestions(null, buildComposer("سلام"), false, null);

        long startNs = System.nanoTime();
        String prev = null;
        for (int round = 0; round < 6; round++) {
            for (String word : words) {
                for (int len = 1; len <= word.length(); len++) {
                    String prefix = word.substring(0, len);
                    List<CharSequence> suggs = mSuggest.getSuggestions(null, buildComposer(prefix), false, prev);
                    assertNotNull(suggs);
                    assertFalse(suggs.isEmpty());
                    assertEquals(prefix, suggs.get(0).toString());
                }
                assertTrue("Word " + word + " should remain valid", mFastDict.isValidWord(word));
                prev = word;
            }
        }
        long elapsedMs = (System.nanoTime() - startNs) / 1_000_000L;
        // 6 rounds x 6 words x ~4 chars = ~138 full suggestion queries should stay well within budget
        assertTrue("Long sentence suggestion queries took too long: " + elapsedMs + "ms", elapsedMs < 4000L);
    }

    @Test
    public void editingUtil_getPreviousWord_handlesWhitespaceAndSeparators() {
        assertPreviousWord("سلام ", null, ".,!?");
        assertPreviousWord("سلام خوب", "سلام", ".,!?");
        assertPreviousWord("سلام خوبی ", "سلام", ".,!?");
        assertPreviousWord("  سلام   خوبی  ", "سلام", ".,!?");
        assertPreviousWord("سلام. خوبی", null, ".,!?");
        assertPreviousWord("سلام خوبی چه", "خوبی", ".,!?");
    }

    private static void assertPreviousWord(final String textBeforeCursor, String expected, String separators) {
        android.view.inputmethod.BaseInputConnection mockIc =
                new android.view.inputmethod.BaseInputConnection(
                        new android.view.View(ApplicationProvider.getApplicationContext()), false) {
                    @Override
                    public CharSequence getTextBeforeCursor(int n, int flags) {
                        int start = Math.max(0, textBeforeCursor.length() - n);
                        return textBeforeCursor.substring(start);
                    }
                };
        CharSequence actual = EditingUtil.getPreviousWord(mockIc, separators);
        assertEquals(expected, actual != null ? actual.toString() : null);
    }

    private static boolean containsSuggestion(List<CharSequence> suggestions, String target) {
        for (CharSequence cs : suggestions) {
            if (target.equals(cs.toString())) return true;
        }
        return false;
    }

    private static Key makeKey(Keyboard parent, int code, int x, int y, int w, int h) {
        Key k = new Key(new Keyboard.Row(parent));
        k.codes = new int[] { code };
        k.x = x;
        k.y = y;
        k.width = w;
        k.height = h;
        k.modifier = false;
        return k;
    }
}
