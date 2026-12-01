package com.jobbeacon.service.impl;

import com.jobbeacon.dto.response.SkillSuggestion;
import com.jobbeacon.repository.SkillAliasRepository;
import com.jobbeacon.repository.SkillAliasRepository.AliasNameRow;
import com.jobbeacon.repository.SkillRepository;
import com.jobbeacon.repository.SkillRepository.SkillJobCountRow;
import com.jobbeacon.repository.SkillRepository.SkillNameRow;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.QueryTimeoutException;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class SkillLookupServiceImplSuggestTest {

    private static final UUID KE_TOAN = UUID.fromString("00000000-0000-0000-0000-000000000001");
    private static final UUID KE_TOAN_THUE = UUID.fromString("00000000-0000-0000-0000-000000000002");
    private static final UUID TOAN_ROI_RAC = UUID.fromString("00000000-0000-0000-0000-000000000003");
    private static final UUID JAVA = UUID.fromString("00000000-0000-0000-0000-000000000004");
    private static final UUID JAVASCRIPT = UUID.fromString("00000000-0000-0000-0000-000000000005");
    private static final UUID KUBERNETES = UUID.fromString("00000000-0000-0000-0000-000000000006");

    @Mock
    private SkillRepository skillRepository;
    @Mock
    private SkillAliasRepository skillAliasRepository;

    private final List<SkillNameRow> skills = new ArrayList<>();
    private final List<AliasNameRow> aliases = new ArrayList<>();
    private final List<SkillJobCountRow> counts = new ArrayList<>();
    private SkillLookupServiceImpl service;

    @BeforeEach
    void setUp() {
        skill(KE_TOAN, "Kế toán", "kế toán");
        skill(KE_TOAN_THUE, "Kế toán thuế", "kế toán thuế");
        skill(TOAN_ROI_RAC, "Toán rời rạc", "toán rời rạc");
        skill(JAVA, "Java", "java");
        skill(JAVASCRIPT, "JavaScript", "javascript");
        skill(KUBERNETES, "Kubernetes", "kubernetes");
        alias("k8s", KUBERNETES, "Kubernetes");
        alias("js", JAVASCRIPT, "JavaScript");
        alias("javascript es6", JAVASCRIPT, "JavaScript");
        count(KE_TOAN, 5);
        count(KE_TOAN_THUE, 12);
        count(JAVA, 3);
        count(JAVASCRIPT, 40);

        lenient().when(skillRepository.findAllNameRowsOrderByIdAsc()).thenReturn(skills);
        lenient().when(skillAliasRepository.findAllNameRowsOrderBySkillIdAsc()).thenReturn(aliases);
        lenient().when(skillRepository.countJobsBySkill()).thenReturn(counts);
        Clock clock = Clock.fixed(Instant.parse("2026-11-30T00:00:00Z"), ZoneOffset.UTC);
        service = new SkillLookupServiceImpl(skillRepository, skillAliasRepository, Duration.ofMinutes(10), clock);
    }

    @Test
    void unaccentedQueryMatchesAccentedSkillExactlyFirst() {
        List<SkillSuggestion> result = service.suggest("ke toan", 10);

        assertThat(result).extracting(SkillSuggestion::name)
                .containsExactly("Kế toán", "Kế toán thuế");
        assertThat(result.get(0)).isEqualTo(new SkillSuggestion(KE_TOAN, "Kế toán", 5));
    }

    @Test
    void wordPrefixMatchesAndRanksAboveContains() {
        List<SkillSuggestion> result = service.suggest("toan", 10);

        assertThat(result).extracting(SkillSuggestion::name)
                .containsExactly("Kế toán thuế", "Kế toán", "Toán rời rạc");
    }

    @Test
    void aliasMatchReturnsCanonicalSkill() {
        List<SkillSuggestion> result = service.suggest("K8S", 10);

        assertThat(result).containsExactly(new SkillSuggestion(KUBERNETES, "Kubernetes", 0));
    }

    @Test
    void sameRankSortedByJobCountThenZeroCountLast() {
        skill(UUID.fromString("00000000-0000-0000-0000-000000000007"), "Javaee", "javaee");

        List<SkillSuggestion> result = service.suggest("jav", 10);

        assertThat(result).extracting(SkillSuggestion::name)
                .containsExactly("JavaScript", "Java", "Javaee");
        assertThat(result).extracting(SkillSuggestion::count).containsExactly(40L, 3L, 0L);
    }

    @Test
    void skillMatchedByNameAndAliasesIsReturnedOnceWithBestRank() {
        List<SkillSuggestion> result = service.suggest("javascript", 10);

        assertThat(result).extracting(SkillSuggestion::id).containsExactly(JAVASCRIPT);
    }

    @Test
    void shortOrBlankQueryReturnsEmptyWithoutLoading() {
        assertThat(service.suggest(null, 10)).isEmpty();
        assertThat(service.suggest("  ", 10)).isEmpty();
        assertThat(service.suggest("đ", 10)).isEmpty();
        assertThat(service.suggest("--a--", 10)).isEmpty();

        verifyNoInteractions(skillRepository, skillAliasRepository);
    }

    @Test
    void limitIsClamped() {
        assertThat(service.suggest("toan", 0)).hasSize(1);
        for (int i = 0; i < 15; i++) {
            skill(UUID.fromString("00000000-0000-0000-0001-%012d".formatted(i)), "Toán " + i, "toán " + i);
        }
        SkillLookupServiceImpl fresh = new SkillLookupServiceImpl(skillRepository, skillAliasRepository,
                Duration.ofMinutes(10), Clock.systemUTC());

        assertThat(fresh.suggest("toan", 100)).hasSize(10);
    }

    @Test
    void countsAreCachedWithinTtl() {
        service.suggest("ke toan", 10);
        service.suggest("java", 10);
        service.nameIndex();

        verify(skillRepository, times(1)).countJobsBySkill();
        verify(skillRepository, times(1)).findAllNameRowsOrderByIdAsc();
    }

    @Test
    void nameIndexAndSearchNeverQueryCounts() {
        assertThat(service.nameIndex()).containsKey("kế toán");
        assertThat(service.search("java", 10)).isNotEmpty();

        verify(skillRepository, never()).countJobsBySkill();
    }

    @Test
    void failingCountQueryDoesNotBreakLookupAndSuggestReturnsZeroCounts() {
        when(skillRepository.countJobsBySkill()).thenThrow(new QueryTimeoutException("boom"));

        List<SkillSuggestion> result = service.suggest("ke toan", 10);

        assertThat(result).containsExactly(
                new SkillSuggestion(KE_TOAN, "Kế toán", 0),
                new SkillSuggestion(KE_TOAN_THUE, "Kế toán thuế", 0));
        assertThat(service.nameIndex()).containsKey("kế toán");
        assertThat(service.search("java", 10)).isNotEmpty();
        verify(skillRepository, times(1)).countJobsBySkill();
    }

    @Test
    void previousCountsAreKeptWhenReloadFails() {
        MutableClock clock = new MutableClock(Instant.parse("2026-11-30T00:00:00Z"));
        SkillLookupServiceImpl timed = new SkillLookupServiceImpl(skillRepository, skillAliasRepository,
                Duration.ofMinutes(10), clock);
        assertThat(timed.suggest("ke toan", 10)).extracting(SkillSuggestion::count).containsExactly(5L, 12L);

        when(skillRepository.countJobsBySkill()).thenThrow(new QueryTimeoutException("boom"));
        clock.advance(Duration.ofMinutes(11));

        assertThat(timed.suggest("ke toan", 10)).extracting(SkillSuggestion::count).containsExactly(5L, 12L);
        assertThat(timed.suggest("ke toan", 10)).extracting(SkillSuggestion::count).containsExactly(5L, 12L);
        verify(skillRepository, times(2)).countJobsBySkill();
    }

    private void skill(UUID id, String name, String normalizedName) {
        skills.add(new SkillNameRow() {
            @Override
            public UUID getId() {
                return id;
            }

            @Override
            public String getName() {
                return name;
            }

            @Override
            public String getNormalizedName() {
                return normalizedName;
            }
        });
    }

    private void alias(String normalizedAlias, UUID skillId, String skillName) {
        aliases.add(new AliasNameRow() {
            @Override
            public String getNormalizedAlias() {
                return normalizedAlias;
            }

            @Override
            public UUID getSkillId() {
                return skillId;
            }

            @Override
            public String getSkillName() {
                return skillName;
            }
        });
    }

    private void count(UUID skillId, long jobCount) {
        counts.add(new SkillJobCountRow() {
            @Override
            public UUID getSkillId() {
                return skillId;
            }

            @Override
            public Long getJobCount() {
                return jobCount;
            }
        });
    }

    private static final class MutableClock extends Clock {
        private Instant now;

        MutableClock(Instant now) {
            this.now = now;
        }

        void advance(Duration duration) {
            now = now.plus(duration);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }
}
