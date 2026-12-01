package com.jobbeacon.search;

import com.jobbeacon.dto.response.TitleSuggestion;
import com.jobbeacon.utils.dedup.TextNormalizer;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Turns matching job titles into short keyword phrases (1-4 words) starting where the typed words match, e.g.
 * "giao vien" over "Giáo viên tiếng Anh - Lương 15tr [Gấp]" yields "Giáo viên" and "Giáo viên tiếng Anh". Phrases are
 * grouped accent-insensitively, counted by distinct titles and labelled with their most common accented form.
 */
public final class KeywordPhraseExtractor {

    private static final int MAX_WORDS = 4;
    private static final Locale VI = Locale.forLanguageTag("vi");
    private static final Pattern BRACKETS = Pattern.compile("\\[[^\\]]*]|\\([^)]*\\)|【[^】]*】");
    private static final Pattern WORD = Pattern.compile("[\\p{L}\\p{M}\\p{N}]+(?:\\+\\+|#)?");
    /** Trailing "++" or "#" of a word such as "C++" or "C#", kept so they do not fold into "C". */
    private static final Pattern SYMBOL_SUFFIX = Pattern.compile("(?:\\+\\+|#)$");
    private static final Pattern SEPARATOR = Pattern.compile("[-|/,;:–—&]");
    private static final Pattern NUMBER = Pattern.compile("\\d+(?:tr|trieu|m|k|usd|vnd|dong)?");
    private static final Set<String> UNITS = Set.of("tr", "trieu", "m", "k", "usd", "vnd", "dong", "den", "toi");
    private static final Set<String> SALARY = Set.of("luong", "salary", "upto", "thu nhap", "up to", "muc luong");
    private static final Set<String> NOISE = Set.of("senior", "junior", "intern", "internship", "fresher", "middle",
            "mid", "lead", "leader", "sr", "jr", "gap", "hot", "urgent", "urgently", "tuyen", "can tuyen",
            "tuyen dung", "tuyen gap", "can gap", "truong nhom", "thuc tap sinh", "thuc tap", "moi tot nghiep");
    private static final int MAX_NOISE_WORDS = 3;
    private static final int MAX_ACRONYM_LETTERS = 3;
    /** Words a phrase must not end with: they only make sense followed by something ("giáo viên tiếng"). */
    private static final Set<String> STOP_WORDS = Set.of("tieng", "va", "tai", "cho", "voi", "cua", "o", "ve", "kiem",
            "khu", "of", "and", "for", "in", "at", "to", "the", "with", "or");

    private KeywordPhraseExtractor() {
    }

    /**
     * Phrases of the titles starting where {@code query} matches. With {@code fuzzy} every typed word may have a typo
     * (same rules as Elasticsearch AUTO fuzziness with a 1-letter exact prefix); the last typed word may always be a
     * prefix.
     */
    public static List<TitleSuggestion> extract(List<String> titles, String query, boolean fuzzy, int size) {
        return extract(titles, query, List.of(), fuzzy, size);
    }

    /**
     * Like {@link #extract(List, String, boolean, int)}, but phrases may also be built around one of {@code synonyms}
     * (whole words, no typo, no prefix): starting at it, or ending at it with up to {@value #MAX_WORDS} words in all
     * since English titles put the head noun last. "lap trinh vien" with synonym "developer" thus yields "Developer",
     * "Java Developer", "Backend Developer". Labels keep the wording of the titles.
     */
    public static List<TitleSuggestion> extract(List<String> titles, String query, List<String> synonyms,
                                                boolean fuzzy, int size) {
        List<String> typed = words(query);
        if (typed.isEmpty() || titles == null || size <= 0) {
            return List.of();
        }
        List<List<String>> alternatives = new ArrayList<>();
        if (synonyms != null) {
            for (String synonym : synonyms) {
                List<String> words = words(synonym);
                if (!words.isEmpty() && !words.equals(typed) && !alternatives.contains(words)) {
                    alternatives.add(words);
                }
            }
        }
        Map<String, Group> groups = new LinkedHashMap<>();
        for (int t = 0; t < titles.size(); t++) {
            for (List<Token> segment : segments(titles.get(t))) {
                collect(segment, typed, fuzzy, true, t, groups);
                for (List<String> alternative : alternatives) {
                    collect(segment, alternative, false, false, t, groups);
                    collectEndingAt(segment, alternative, t, groups);
                }
            }
        }
        List<Group> all = new ArrayList<>(groups.values());
        List<Group> kept = all.stream().filter(group -> group.titles.size() >= 2).toList();
        if (kept.isEmpty()) {
            kept = all;
        }
        Set<String> keys = new HashSet<>();
        Map<String, Integer> counts = new HashMap<>();
        for (Group group : kept) {
            keys.add(group.key);
            counts.put(group.key, group.titles.size());
        }
        return kept.stream()
                .filter(group -> !shadowed(group, keys, counts))
                .sorted(Comparator.comparingInt((Group group) -> -group.titles.size())
                        .thenComparingInt(group -> group.words)
                        .thenComparing(group -> group.key))
                .limit(size)
                .map(group -> new TitleSuggestion(group.label(), group.titles.size()))
                .toList();
    }

    /** Folded words of a text, the same way {@code vi_text} splits and folds. */
    static List<String> words(String text) {
        String folded = TextNormalizer.fold(text);
        return folded.isEmpty() ? List.of() : Arrays.stream(folded.split(" ")).filter(w -> !w.isEmpty()).toList();
    }

    /**
     * Pieces of a cleaned title that a phrase may span: brackets, separators, salary parts and seniority/noise words
     * all end a piece.
     */
    static List<List<Token>> segments(String title) {
        List<List<Token>> segments = new ArrayList<>();
        if (title == null || title.isBlank()) {
            return segments;
        }
        String text = BRACKETS.matcher(Normalizer.normalize(title, Normalizer.Form.NFC)).replaceAll(" | ");
        List<Token> tokens = new ArrayList<>();
        List<Boolean> breakBefore = new ArrayList<>();
        Matcher matcher = WORD.matcher(text);
        int end = 0;
        while (matcher.find()) {
            String original = matcher.group();
            Matcher suffix = SYMBOL_SUFFIX.matcher(original);
            String symbols = suffix.find() ? suffix.group() : "";
            String folded = TextNormalizer.fold(original).replace(" ", "");
            if (!folded.isEmpty()) {
                folded += symbols;
            }
            if (!folded.isEmpty()) {
                breakBefore.add(SEPARATOR.matcher(text.substring(end, matcher.start())).find());
                tokens.add(new Token(original, folded));
            }
            end = matcher.end();
        }
        boolean[] dropped = dropped(tokens);
        List<Token> current = new ArrayList<>();
        for (int i = 0; i < tokens.size(); i++) {
            if (dropped[i] || breakBefore.get(i)) {
                if (!current.isEmpty()) {
                    segments.add(current);
                }
                current = new ArrayList<>();
            }
            if (!dropped[i]) {
                current.add(tokens.get(i));
            }
        }
        if (!current.isEmpty()) {
            segments.add(current);
        }
        return segments;
    }

    private static boolean[] dropped(List<Token> tokens) {
        boolean[] dropped = new boolean[tokens.size()];
        boolean salary = false;
        for (int i = 0; i < tokens.size(); i++) {
            String word = tokens.get(i).folded;
            if (NUMBER.matcher(word).matches()) {
                dropped[i] = true;
                salary = true;
                continue;
            }
            if (salary && UNITS.contains(word)) {
                dropped[i] = true;
                continue;
            }
            salary = false;
            for (int n = Math.min(MAX_NOISE_WORDS, tokens.size() - i); n >= 1; n--) {
                String words = join(tokens.subList(i, i + n));
                if (NOISE.contains(words) || SALARY.contains(words)) {
                    Arrays.fill(dropped, i, i + n, true);
                    salary = SALARY.contains(words);
                    i += n - 1;
                    break;
                }
            }
        }
        return dropped;
    }

    private static void collect(List<Token> segment, List<String> typed, boolean fuzzy, boolean prefix, int title,
                                Map<String, Group> groups) {
        for (int start = 0; start + typed.size() <= segment.size(); start++) {
            if (!matchesAt(segment, start, typed, fuzzy, prefix)) {
                continue;
            }
            int longest = Math.min(segment.size() - start, Math.max(MAX_WORDS, typed.size()));
            for (int length = typed.size(); length <= longest; length++) {
                List<Token> phrase = segment.subList(start, start + length);
                if (STOP_WORDS.contains(phrase.get(length - 1).folded)) {
                    continue;
                }
                String key = join(phrase);
                int words = length;
                groups.computeIfAbsent(key, k -> new Group(k, words)).add(title, phrase);
            }
        }
    }

    /** Phrases ending at an exact match of {@code words}, extended to the left within the segment. */
    private static void collectEndingAt(List<Token> segment, List<String> words, int title, Map<String, Group> groups) {
        for (int start = 0; start + words.size() <= segment.size(); start++) {
            if (!matchesAt(segment, start, words, false, false)) {
                continue;
            }
            int end = start + words.size();
            for (int from = start - 1; from >= 0 && end - from <= MAX_WORDS; from--) {
                List<Token> phrase = segment.subList(from, end);
                if (STOP_WORDS.contains(phrase.get(0).folded)) {
                    break;
                }
                String key = join(phrase);
                int length = phrase.size();
                groups.computeIfAbsent(key, k -> new Group(k, length)).add(title, phrase);
            }
        }
    }

    private static boolean matchesAt(List<Token> segment, int start, List<String> typed, boolean fuzzy,
                                     boolean prefix) {
        int last = typed.size() - 1;
        for (int j = 0; j <= last; j++) {
            String word = segment.get(start + j).folded;
            String query = typed.get(j);
            boolean match = word.equals(query)
                    || (prefix && j == last && word.startsWith(query))
                    || (fuzzy && typo(query, word));
            if (!match) {
                return false;
            }
        }
        return true;
    }

    /** Within Elasticsearch AUTO fuzziness (0 edits up to 2 letters, 1 up to 5, else 2), first letter exact. */
    static boolean typo(String query, String word) {
        if (query.isEmpty() || word.isEmpty() || query.charAt(0) != word.charAt(0)) {
            return false;
        }
        int allowed = query.length() <= 2 ? 0 : query.length() <= 5 ? 1 : 2;
        return Math.abs(query.length() - word.length()) <= allowed && distance(query, word) <= allowed;
    }

    /** Damerau-Levenshtein distance (optimal string alignment). */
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

    /** A phrase that is the start of a longer kept phrase found in exactly as many titles adds nothing. */
    private static boolean shadowed(Group group, Set<String> keys, Map<String, Integer> counts) {
        String prefix = group.key + " ";
        for (String key : keys) {
            if (key.startsWith(prefix) && counts.get(key).equals(group.titles.size())) {
                return true;
            }
        }
        return false;
    }

    private static String join(List<Token> tokens) {
        StringBuilder builder = new StringBuilder();
        for (Token token : tokens) {
            if (!builder.isEmpty()) {
                builder.append(' ');
            }
            builder.append(token.folded);
        }
        return builder.toString();
    }

    /** Lower-cases an all-caps form but keeps short unaccented acronyms such as "IT" or "QA" ("KẾ" is lowered). */
    private static String lowerExceptAcronyms(String form) {
        StringBuilder builder = new StringBuilder();
        for (String word : form.split(" ")) {
            if (!builder.isEmpty()) {
                builder.append(' ');
            }
            boolean acronym = word.length() <= MAX_ACRONYM_LETTERS
                    && word.equals(TextNormalizer.fold(word).toUpperCase(Locale.ROOT));
            builder.append(acronym ? word : word.toLowerCase(VI));
        }
        return builder.toString();
    }

    record Token(String original, String folded) {
    }

    private static final class Group {
        private final String key;
        private final int words;
        private final Set<Integer> titles = new HashSet<>();
        private final Map<String, Integer> forms = new LinkedHashMap<>();

        private Group(String key, int words) {
            this.key = key;
            this.words = words;
        }

        private void add(int title, List<Token> phrase) {
            if (titles.add(title)) {
                StringBuilder form = new StringBuilder();
                for (Token token : phrase) {
                    if (!form.isEmpty()) {
                        form.append(' ');
                    }
                    form.append(token.original);
                }
                forms.merge(form.toString(), 1, Integer::sum);
            }
        }

        /** Most common accented form, preferring forms not written in all caps; first letter capitalized. */
        private String label() {
            String best = null;
            int bestScore = -1;
            for (Map.Entry<String, Integer> entry : forms.entrySet()) {
                String form = entry.getKey();
                boolean allCaps = form.equals(form.toUpperCase(Locale.ROOT)) && !form.equals(form.toLowerCase(Locale.ROOT));
                int score = entry.getValue() + (allCaps ? 0 : 1_000_000);
                if (score > bestScore) {
                    best = form;
                    bestScore = score;
                }
            }
            if (best == null) {
                return key;
            }
            if (bestScore < 1_000_000) {
                best = lowerExceptAcronyms(best);
            }
            return best.substring(0, 1).toUpperCase(VI) + best.substring(1);
        }
    }
}
