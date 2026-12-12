package org.pocketworkstation.pckeyboard;

import android.content.Context;
import androidx.test.core.app.ApplicationProvider;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.pocketworkstation.pckeyboard.Keyboard.Key;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34)
public class SmartTouchAndSuggestTest {

    private Context mContext;
    private Suggest mSuggest;
    private FastDictionary mFastDict;

    @Before
    public void setUp() {
        mContext = ApplicationProvider.getApplicationContext();
        SmartTouchEngine.getInstance().resetForTest();
        SmartTouchEngine.getInstance().setEnabledForTest(true);
        mSuggest = new Suggest(mContext, (int[]) null);
        mSuggest.setCorrectionMode(Suggest.CORRECTION_FULL);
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

    private static boolean containsSuggestion(List<CharSequence> suggestions, String target) {
        for (CharSequence cs : suggestions) {
            if (target.equals(cs.toString())) return true;
        }
        return false;
    }

    @Test
    public void bayesianTouch_borderlineSnapsToExpectedLetter_coreTapProtected() {
        // Build mock row of 3 adjacent Persian keys: ل (x=400..500), ا (x=500..600), ت (x=600..700)
        Keyboard mockKbd = new Keyboard(mContext, 200, R.xml.kbd_qwerty);
        Key[] keys = new Key[4];
        int[] nearest = new int[] { 0, 1, 2, 3 };

        keys[0] = makeKey(mockKbd, 'ل', 400, 120, 100, 120);
        keys[1] = makeKey(mockKbd, 'ا', 500, 120, 100, 120);
        keys[2] = makeKey(mockKbd, 'ت', 600, 120, 100, 120);
        keys[3] = makeKey(mockKbd, LatinIME.ASCII_SPACE, 200, 240, 500, 120);
        keys[3].modifier = true;

        int[] priors = new int[SmartTouchEngine.NEXT_LETTERS_ARRAY_SIZE];
        priors['ا'] = 255; // strongly expect 'ا' (e.g. after typing "سل")
        priors['ت'] = 0;

        SmartTouchEngine engine = SmartTouchEngine.getInstance();
        engine.updateNextLetterPriors(priors);

        int[] outCodes = new int[12];
        // Tap 8px inside left border of 'ت' (x=608, y=180) -> should snap to 'ا'
        int borderIdx = engine.detectKeyIndexAndNearbyCodes(mockKbd, keys, 608, 180, nearest, true, 160 * 160, outCodes);
        assertEquals("Borderline tap near 'ا' should dynamically decode to 'ا'", 1, borderIdx);

        // Tap dead-center on 'ت' (x=650, y=180) -> inner core protection preserves 'ت'
        int coreIdx = engine.detectKeyIndexAndNearbyCodes(mockKbd, keys, 650, 180, nearest, true, 160 * 160, outCodes);
        assertEquals("Dead-center tap on 'ت' must NOT be stolen by 'ا'", 2, coreIdx);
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

        // Touch top 8px edge of spacebar directly under 'و' (y=248) while priors active
        int rescued = engine.detectKeyIndexAndNearbyCodes(mockKbd, keys, 550, 248, nearest, true, 160 * 160, null);
        assertEquals("Top edge of spacebar below high-prior 'و' should rescue 'و'", 0, rescued);

        // With priors cleared, same tap stays Spacebar
        engine.updateNextLetterPriors(null);
        int normalSpace = engine.detectKeyIndexAndNearbyCodes(mockKbd, keys, 550, 248, nearest, true, 160 * 160, null);
        assertEquals("Without priors, spacebar tap should remain Spacebar", 1, normalSpace);
    }

    @Test
    public void emaThumbDrift_learnsSystematicOffsetAndRejectsOutliers() {
        Keyboard mockKbd = new Keyboard(mContext, 200, R.xml.kbd_qwerty);
        Key[] keys = new Key[25];
        for (int i = 0; i < 25; i++) {
            keys[i] = makeKey(mockKbd, 'a' + i, (i % 10) * 100, (i / 10) * 120, 100, 120);
        }
        SmartTouchEngine engine = SmartTouchEngine.getInstance();
        engine.updateLayout(keys, false);

        // Consistently tap +20px right (+0.20 * width) and +12px low (+0.10 * height) of 'a' center (50, 60)
        for (int i = 0; i < 30; i++) {
            engine.recordTouchSample('a', 70, 72);
        }
        assertTrue("EMA bias X should drift positive", engine.getBiasXRatio() > 0.08f);
        assertTrue("EMA bias Y should drift positive", engine.getBiasYRatio() > 0.04f);

        float prevX = engine.getBiasXRatio();
        // Wild outlier (400px away) must be ignored
        engine.recordTouchSample('a', 450, 60);
        assertEquals("Outlier touch must not perturb learned EMA bias", prevX, engine.getBiasXRatio(), 0.0001f);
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
