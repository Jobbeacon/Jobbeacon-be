package com.jobbeacon.assistant;

import java.text.Normalizer;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * The CV's own text, normalized, to check that a passage the model says it quotes from the CV is really there.
 * Case, spacing and punctuation are ignored; diacritics are kept, since they change Vietnamese words.
 */
final class CvQuotes {

    /** Shorter "quotes" ("Java", "team") would match by chance and prove nothing. */
    static final int MIN_QUOTE_LENGTH = 12;
    private static final Pattern NOT_WORD = Pattern.compile("[^\\p{L}\\p{N}]+");

    private final String corpus;

    private CvQuotes(String corpus) {
        this.corpus = corpus;
    }

    static CvQuotes of(String cvText) {
        return new CvQuotes(" " + normalize(cvText) + " ");
    }

    /** Whether {@code quote} is a real passage of the CV (not a paraphrase, not a fragment of a word). */
    boolean contains(String quote) {
        String normalized = normalize(quote);
        return normalized.length() >= MIN_QUOTE_LENGTH && corpus.contains(" " + normalized + " ");
    }

    static String normalize(String text) {
        if (text == null) {
            return "";
        }
        String composed = Normalizer.normalize(text, Normalizer.Form.NFC).toLowerCase(Locale.ROOT);
        return NOT_WORD.matcher(composed).replaceAll(" ").trim();
    }
}
