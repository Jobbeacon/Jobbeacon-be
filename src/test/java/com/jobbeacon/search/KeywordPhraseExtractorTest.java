package com.jobbeacon.search;

import static org.assertj.core.api.Assertions.assertThat;

import com.jobbeacon.dto.response.TitleSuggestion;
import java.util.List;
import org.junit.jupiter.api.Test;

class KeywordPhraseExtractorTest {

  private static final List<String> TEACHERS = List.of(
      "Giáo viên tiếng Anh - Lương 15tr [Gấp]",
      "GIÁO VIÊN TIẾNG ANH (Part-time)",
      "Tuyển giáo viên tiếng Anh tại Hà Nội",
      "Giáo viên tiếng Nhật",
      "Giáo viên tiếng Nhật N2",
      "Giáo viên mầm non",
      "Giáo viên mầm non",
      "Giáo viên Toán");

  @Test
  void cleansBracketsSalaryNoiseAndSeparators() {
    assertThat(KeywordPhraseExtractor.segments("Senior Java Developer - Lương 15tr [Gấp] / Hà Nội"))
        .extracting(segment -> segment.stream().map(KeywordPhraseExtractor.Token::original).toList())
        .containsExactly(List.of("Java", "Developer"), List.of("Hà", "Nội"));
    assertThat(KeywordPhraseExtractor.segments("Cần tuyển kế toán thu nhập 10 đến 15 triệu"))
        .extracting(segment -> segment.stream().map(KeywordPhraseExtractor.Token::original).toList())
        .containsExactly(List.of("kế", "toán"));
  }

  @Test
  void groupsPhrasesByFoldedFormWithAccentedLabels() {
    assertThat(KeywordPhraseExtractor.extract(TEACHERS, "giao vien", false, 10))
        .containsExactly(
            new TitleSuggestion("Giáo viên", 8),
            new TitleSuggestion("Giáo viên tiếng Anh", 3),
            new TitleSuggestion("Giáo viên mầm non", 2),
            new TitleSuggestion("Giáo viên tiếng Nhật", 2));
  }

  @Test
  void neverEndsAPhraseWithAStopWord() {
    assertThat(KeywordPhraseExtractor.extract(TEACHERS, "giao vien", false, 10))
        .extracting(TitleSuggestion::text)
        .doesNotContain("Giáo viên tiếng")
        .noneMatch(text -> text.endsWith(" tại"));
  }

  @Test
  void treatsTheLastWordAsAPrefixAndStartsAtTheMatch() {
    assertThat(KeywordPhraseExtractor.extract(List.of("Kế toán tổng hợp", "Nhân viên kế toán tổng hợp"), "toan to",
        false, 5)).extracting(TitleSuggestion::text).containsExactly("Toán tổng hợp");
  }

  @Test
  void followsTheCorrectedSpellingWhenFuzzy() {
    assertThat(KeywordPhraseExtractor.extract(TEACHERS, "goao vien", true, 2)).extracting(TitleSuggestion::text)
        .containsExactly("Giáo viên", "Giáo viên tiếng Anh");
    assertThat(KeywordPhraseExtractor.extract(TEACHERS, "goao vien", false, 2)).isEmpty();
  }

  @Test
  void keepsSingleTitlePhrasesOnlyWhenNothingElseRemains() {
    assertThat(KeywordPhraseExtractor.extract(List.of("Kế toán trưởng"), "ke toan", false, 5))
        .containsExactly(new TitleSuggestion("Kế toán trưởng", 1));
  }

  @Test
  void matchesTyposLikeElasticsearchAuto() {
    assertThat(KeywordPhraseExtractor.typo("tona", "toan")).isTrue();
    assertThat(KeywordPhraseExtractor.typo("ke", "kee")).isFalse();
    assertThat(KeywordPhraseExtractor.typo("goao", "giao")).isTrue();
    assertThat(KeywordPhraseExtractor.typo("aiao", "giao")).isFalse();
  }

  @Test
  void keepsPlusPlusAndSharpInWords() {
    assertThat(KeywordPhraseExtractor.extract(
        List.of("Lập trình viên C++ Embedded", "Lập trình viên C++", "Lập trình viên C# .NET", "Lập trình viên C#"),
        "lap trinh vien c", false, 10))
        .extracting(TitleSuggestion::text)
        .contains("Lập trình viên C++", "Lập trình viên C#")
        .doesNotContain("Lập trình viên C");
  }

  @Test
  void keepsShortAllCapsAcronyms() {
    assertThat(KeywordPhraseExtractor.extract(List.of("IT Helpdesk", "IT Support"), "it", false, 5))
        .extracting(TitleSuggestion::text).contains("IT");
    assertThat(KeywordPhraseExtractor.extract(List.of("KẾ TOÁN QA", "KẾ TOÁN QA"), "ke toan", false, 5))
        .extracting(TitleSuggestion::text).containsExactly("Kế toán QA");
  }

  @Test
  void phrasesAlsoGrowAroundSynonymsAsWholeWords() {
    List<String> titles = List.of(
        "Senior Java Developer",
        "Java Developer - Lương 20tr",
        "Backend Developer",
        "Backend Developer (Golang)",
        "DevOps Engineer",
        "DevOps Engineer",
        "Lập trình viên PHP");

    List<TitleSuggestion> suggestions =
        KeywordPhraseExtractor.extract(titles, "lap trinh vien", List.of("developer", "dev"), false, 10);

    assertThat(suggestions).extracting(TitleSuggestion::text)
        .contains("Developer", "Java Developer", "Backend Developer")
        // "dev" is a whole word: it must not cut "DevOps".
        .noneMatch(text -> text.startsWith("DevOps"));
    assertThat(suggestions).contains(new TitleSuggestion("Java Developer", 2));
  }
}
