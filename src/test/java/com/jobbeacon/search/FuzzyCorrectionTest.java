package com.jobbeacon.search;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import org.junit.jupiter.api.Test;

class FuzzyCorrectionTest {

    @Test
    void replacesTheTypoAndTakesAccentsAndCasingFromTheHighlight() {
        // Tokens take the highlighted word as indexed, so "kế" becomes "Kế".
        assertThat(FuzzyCorrection.correct("kế tona", List.of("<em>Kế</em> <em>toán</em> tổng hợp")))
                .isEqualTo("Kế toán");
    }

    @Test
    void correctsEnglishTyposAcrossFields() {
        assertThat(FuzzyCorrection.correct("backend developr",
                List.of("Senior <em>Backend</em> <em>Developer</em>", "<em>Backend</em>")))
                .isEqualTo("Backend Developer");
    }

    @Test
    void readsWordsOfAPhraseHighlightedAsOneSpan() {
        assertThat(FuzzyCorrection.correct("ke tona", List.of("<em>Kế toán</em> tổng hợp"))).isEqualTo("Kế toán");
    }

    @Test
    void picksTheClosestHighlightedWord() {
        assertThat(FuzzyCorrection.correct("developr", List.of("<em>developers</em>", "<em>developer</em>")))
                .isEqualTo("developer");
    }

    @Test
    void keepsTokensWithoutACloseHighlightAndReturnsNullWhenNothingChanged() {
        assertThat(FuzzyCorrection.correct("xyzabc", List.of("<em>Developer</em>"))).isNull();
        assertThat(FuzzyCorrection.correct("java", List.of("Lava"))).isNull();
        assertThat(FuzzyCorrection.correct("kế tona", List.of())).isNull();
        assertThat(FuzzyCorrection.correct("kế tona", null)).isNull();
        assertThat(FuzzyCorrection.correct("  ", List.of("<em>Kế</em>"))).isNull();
    }

    @Test
    void returnsNullWhenTheKeywordIsAlreadyRightIgnoringAccents() {
        assertThat(FuzzyCorrection.correct("ke toan", List.of("<em>Kế</em> <em>toán</em>"))).isNull();
        assertThat(FuzzyCorrection.correct("Kế toán", List.of("<em>Kế</em> <em>toán</em>"))).isNull();
    }

    @Test
    void shortTokensNeedTheSameEditBudgetAsElasticsearch() {
        // Two letters allow no edit, three to five letters one edit.
        assertThat(FuzzyCorrection.correct("ab", List.of("<em>ac</em>"))).isNull();
        assertThat(FuzzyCorrection.correct("tona", List.of("<em>tiền</em>"))).isNull();
    }

    @Test
    void distanceCountsASwapAsOneEdit() {
        assertThat(FuzzyCorrection.distance("tona", "toan")).isEqualTo(1);
        assertThat(FuzzyCorrection.distance("developr", "developer")).isEqualTo(1);
        assertThat(FuzzyCorrection.distance("java", "lava")).isEqualTo(1);
        assertThat(FuzzyCorrection.distance("", "abc")).isEqualTo(3);
    }
}
