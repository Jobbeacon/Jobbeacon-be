package com.jobbeacon.llm;

import com.google.genai.types.Content;
import com.google.genai.types.FunctionResponse;
import com.google.genai.types.Part;

import java.net.URI;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Keeps the links of a chatbot reply to what the tools returned. The prompt asks for links to {@code /jobs/<id>}
 * only, with ids taken from tool results; nothing else checks it, and the model sometimes invents or garbles an id
 * or copies a URL out of a job description.
 * <ul>
 *     <li>A Markdown link to {@code /jobs/<id>} stays when a tool result of the session holds that id.</li>
 *     <li>Any other Markdown link is replaced by its text.</li>
 *     <li>A bare {@code http(s)} URL is replaced by its host, which the prompt allows naming.</li>
 * </ul>
 */
public final class ChatReplyGrounding {

    private static final Pattern UUID_PATTERN = Pattern.compile(
            "[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}");

    /** {@code [text](href)} or {@code [text](href "title")}; the text has no brackets, as in the prompt's format. */
    private static final Pattern MARKDOWN_LINK = Pattern.compile("\\[([^\\[\\]\\n]*)]\\(\\s*<?([^\\s()<>]*)>?(?:\\s+\"[^\"]*\")?\\s*\\)");

    private static final Pattern JOB_PATH = Pattern.compile("/jobs/(" + UUID_PATTERN.pattern() + ")/?");

    private static final Pattern BARE_URL = Pattern.compile("(?i)\\bhttps?://[^\\s<>()\\[\\]]+");

    private static final Pattern TRAILING_PUNCTUATION = Pattern.compile("[.,;:!?'\"]+$");

    private ChatReplyGrounding() {
    }

    /**
     * @param text            the reply as written by the model
     * @param removedLinks    links that were taken out
     */
    public record Result(String text, int removedLinks) {

        public boolean changed() {
            return removedLinks > 0;
        }
    }

    /** Every UUID found in the function responses of {@code contents}: the job ids the model may link to. */
    public static Set<String> knownIds(List<Content> contents) {
        Set<String> ids = new HashSet<>();
        for (Content content : contents) {
            for (Part part : content.parts().orElse(List.of())) {
                part.functionResponse()
                        .flatMap(FunctionResponse::response)
                        .ifPresent(response -> collectIds(response, ids));
            }
        }
        return ids;
    }

    public static Result ground(String text, Set<String> knownIds) {
        if (text == null || text.isEmpty()) {
            return new Result(text, 0);
        }
        int[] removed = {0};
        String linked = MARKDOWN_LINK.matcher(text).replaceAll(match -> {
            String label = match.group(1);
            String href = match.group(2);
            if (isKnownJobLink(href, knownIds)) {
                return Matcher.quoteReplacement(match.group());
            }
            removed[0]++;
            return Matcher.quoteReplacement(label.isBlank() ? "" : label);
        });
        String grounded = BARE_URL.matcher(linked).replaceAll(match -> {
            String url = match.group();
            Matcher trailing = TRAILING_PUNCTUATION.matcher(url);
            String suffix = trailing.find() ? trailing.group() : "";
            String bare = url.substring(0, url.length() - suffix.length());
            removed[0]++;
            return Matcher.quoteReplacement(host(bare) + suffix);
        });
        return new Result(grounded, removed[0]);
    }

    private static boolean isKnownJobLink(String href, Set<String> knownIds) {
        Matcher job = JOB_PATH.matcher(href);
        return job.matches() && knownIds.contains(job.group(1).toLowerCase(Locale.ROOT));
    }

    private static String host(String url) {
        try {
            String host = URI.create(url).getHost();
            if (host != null && !host.isBlank()) {
                return host.startsWith("www.") ? host.substring(4) : host;
            }
        } catch (IllegalArgumentException ignored) {
            // Falls through to the text without the scheme.
        }
        String withoutScheme = url.replaceFirst("(?i)^https?://", "");
        int slash = withoutScheme.indexOf('/');
        return slash < 0 ? withoutScheme : withoutScheme.substring(0, slash);
    }

    private static void collectIds(Object value, Set<String> ids) {
        if (value instanceof Map<?, ?> map) {
            map.values().forEach(child -> collectIds(child, ids));
        } else if (value instanceof Collection<?> collection) {
            collection.forEach(child -> collectIds(child, ids));
        } else if (value instanceof CharSequence sequence) {
            Matcher matcher = UUID_PATTERN.matcher(sequence);
            while (matcher.find()) {
                ids.add(matcher.group().toLowerCase(Locale.ROOT));
            }
        }
    }
}
