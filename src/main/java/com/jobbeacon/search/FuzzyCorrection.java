package com.jobbeacon.search;

import com.jobbeacon.utils.dedup.TextNormalizer;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Builds the "did you mean" keyword from the words Elasticsearch highlighted in a fuzzy search.
 * Each keyword token is replaced by the highlighted word it is closest to, compared without accents,
 * so the suggestion keeps the accents and casing of the indexed text.
 */
public final class FuzzyCorrection {

    public static final String PRE_TAG = "<em>";
    public static final String POST_TAG = "</em>";

    private static final Pattern HIGHLIGHT = Pattern.compile(Pattern.quote(PRE_TAG) + "(.*?)" + Pattern.quote(POST_TAG));
    private static final Pattern WORD_EDGE = Pattern.compile("^[^\\p{L}\\p{N}]+|[^\\p{L}\\p{N}]+$");
    private static final int MAX_DISTANCE = 2;

    private FuzzyCorrection() {
    }

    /**
     * @return the corrected keyword, or {@code null} when nothing changed apart from accents and casing
     */
    public static String correct(String keyword, List<String> highlightFragments) {
        if (keyword == null || keyword.isBlank() || highlightFragments == null || highlightFragments.isEmpty()) {
            return null;
        }
        List<String> highlighted = highlightedWords(highlightFragments);
        if (highlighted.isEmpty()) {
            return null;
        }
        List<String> corrected = new ArrayList<>();
        for (String token : keyword.trim().split("\\s+")) {
            corrected.add(correctToken(token, highlighted));
        }
        String result = String.join(" ", corrected);
        return TextNormalizer.fold(result).equals(TextNormalizer.fold(keyword)) ? null : result;
    }

    private static String correctToken(String token, List<String> highlighted) {
        String folded = TextNormalizer.fold(token);
        if (folded.isEmpty()) {
            return token;
        }
        for (String word : highlighted) {
            if (TextNormalizer.fold(word).equals(folded)) {
                return word;
            }
        }
        int allowed = allowedDistance(folded.length());
        String best = null;
        int bestDistance = Integer.MAX_VALUE;
        for (String word : highlighted) {
            int distance = distance(folded, TextNormalizer.fold(word));
            if (distance <= allowed && distance < bestDistance) {
                best = word;
                bestDistance = distance;
            }
        }
        return best == null ? token : best;
    }

    /** Same edit budget as Elasticsearch's {@code fuzziness: AUTO}, capped at {@link #MAX_DISTANCE}. */
    private static int allowedDistance(int length) {
        if (length <= 2) {
            return 0;
        }
        return Math.min(length <= 5 ? 1 : 2, MAX_DISTANCE);
    }

    private static List<String> highlightedWords(List<String> fragments) {
        Set<String> words = new LinkedHashSet<>();
        for (String fragment : fragments) {
            if (fragment == null) {
                continue;
            }
            Matcher matcher = HIGHLIGHT.matcher(fragment);
            while (matcher.find()) {
                // A phrase can come back as one span, e.g. "<em>Kế toán</em>".
                for (String part : matcher.group(1).trim().split("\\s+")) {
                    String word = WORD_EDGE.matcher(part).replaceAll("");
                    if (!word.isEmpty()) {
                        words.add(word);
                    }
                }
            }
        }
        return List.copyOf(words);
    }

    /** Damerau–Levenshtein distance (optimal string alignment): a swap of two neighbours costs 1. */
    static int distance(String a, String b) {
        int[][] d = new int[a.length() + 1][b.length() + 1];
        for (int i = 0; i <= a.length(); i++) {
            d[i][0] = i;
        }
        for (int j = 0; j <= b.length(); j++) {
            d[0][j] = j;
        }
        for (int i = 1; i <= a.length(); i++) {
            for (int j = 1; j <= b.length(); j++) {
                int cost = a.charAt(i - 1) == b.charAt(j - 1) ? 0 : 1;
                d[i][j] = Math.min(Math.min(d[i - 1][j] + 1, d[i][j - 1] + 1), d[i - 1][j - 1] + cost);
                if (i > 1 && j > 1 && a.charAt(i - 1) == b.charAt(j - 2) && a.charAt(i - 2) == b.charAt(j - 1)) {
                    d[i][j] = Math.min(d[i][j], d[i - 2][j - 2] + 1);
                }
            }
        }
        return d[a.length()][b.length()];
    }
}
