package com.jobbeacon.service.impl;

import com.jobbeacon.dto.response.SkillSuggestion;
import com.jobbeacon.dto.skill.SkillRef;
import com.jobbeacon.repository.SkillAliasRepository;
import com.jobbeacon.repository.SkillAliasRepository.AliasNameRow;
import com.jobbeacon.repository.SkillRepository;
import com.jobbeacon.repository.SkillRepository.SkillJobCountRow;
import com.jobbeacon.repository.SkillRepository.SkillNameRow;
import com.jobbeacon.service.SkillLookupService;
import com.jobbeacon.utils.SkillUtils;
import com.jobbeacon.utils.dedup.TextNormalizer;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

@Slf4j
@Service
public class SkillLookupServiceImpl implements SkillLookupService {

  private static final int MIN_SEARCH_LIMIT = 1;
  private static final int MAX_SEARCH_LIMIT = 20;
  private static final int RANK_EXACT = 0;
  private static final int RANK_PREFIX = 1;
  private static final int RANK_CONTAINS = 2;
  private static final int MAX_SUGGEST_LIMIT = 10;
  private static final int MIN_SUGGEST_QUERY_LENGTH = 2;
  private static final Comparator<RankedSkill> SEARCH_ORDER = Comparator
      .comparingInt(RankedSkill::rank)
      .thenComparingInt(r -> r.ref().name().length())
      .thenComparing(r -> r.ref().name(), String.CASE_INSENSITIVE_ORDER)
      .thenComparing(r -> r.ref().id().toString());
  private static final Comparator<SuggestedSkill> SUGGEST_ORDER = Comparator
      .comparingInt(SuggestedSkill::rank)
      .thenComparing(Comparator.comparingLong(SuggestedSkill::count).reversed())
      .thenComparing(s -> s.ref().name(), String.CASE_INSENSITIVE_ORDER)
      .thenComparing(s -> s.ref().id().toString());

  private final SkillRepository skillRepository;
  private final SkillAliasRepository skillAliasRepository;
  private final Duration ttl;
  private final Clock clock;
  private final Object reloadLock = new Object();
  private final Object countsLock = new Object();

  private volatile CachedIndex cache;
  private volatile CachedCounts countsCache;

  @Autowired
  public SkillLookupServiceImpl(
      SkillRepository skillRepository,
      SkillAliasRepository skillAliasRepository,
      @Value("${app.cv.skill-index-ttl:10m}") Duration ttl
  ) {
    this(skillRepository, skillAliasRepository, ttl, Clock.systemUTC());
  }

  SkillLookupServiceImpl(SkillRepository skillRepository, SkillAliasRepository skillAliasRepository,
      Duration ttl, Clock clock) {
    this.skillRepository = skillRepository;
    this.skillAliasRepository = skillAliasRepository;
    this.ttl = ttl;
    this.clock = clock;
  }

  @Override
  public Map<String, SkillRef> nameIndex() {
    return loadIndex().index();
  }

  @Override
  public List<SkillRef> search(String q, int limit) {
    String query = SkillUtils.normalizeSkill(q);
    if (query == null || query.isEmpty()) {
      return List.of();
    }
    int size = Math.max(MIN_SEARCH_LIMIT, Math.min(MAX_SEARCH_LIMIT, limit));
    Map<UUID, RankedSkill> best = new HashMap<>();
    for (Map.Entry<String, SkillRef> entry : nameIndex().entrySet()) {
      int rank = rank(entry.getKey(), query);
      if (rank < 0) {
        continue;
      }
      SkillRef ref = entry.getValue();
      best.merge(ref.id(), new RankedSkill(ref, rank),
          (current, candidate) -> candidate.rank() < current.rank() ? candidate : current);
    }
    return best.values().stream()
        .sorted(SEARCH_ORDER)
        .limit(size)
        .map(RankedSkill::ref)
        .toList();
  }

  @Override
  public List<SkillSuggestion> suggest(String q, int limit) {
    String query = TextNormalizer.fold(q);
    if (query.length() < MIN_SUGGEST_QUERY_LENGTH) {
      return List.of();
    }
    int size = Math.max(MIN_SEARCH_LIMIT, Math.min(MAX_SUGGEST_LIMIT, limit));
    CachedIndex current = loadIndex();
    Map<UUID, Long> jobCounts = loadJobCounts();
    Map<UUID, SuggestedSkill> best = new HashMap<>();
    for (Map.Entry<String, SkillRef> entry : current.foldedIndex().entrySet()) {
      int rank = foldedRank(entry.getKey(), query);
      if (rank < 0) {
        continue;
      }
      SkillRef ref = entry.getValue();
      long count = jobCounts.getOrDefault(ref.id(), 0L);
      best.merge(ref.id(), new SuggestedSkill(ref, rank, count),
          (existing, candidate) -> candidate.rank() < existing.rank() ? candidate : existing);
    }
    return best.values().stream()
        .sorted(SUGGEST_ORDER)
        .limit(size)
        .map(s -> new SkillSuggestion(s.ref().id(), s.ref().name(), s.count()))
        .toList();
  }

  private CachedIndex loadIndex() {
    CachedIndex current = cache;
    if (isFresh(current)) {
      return current;
    }
    synchronized (reloadLock) {
      current = cache;
      if (isFresh(current)) {
        return current;
      }
      long start = System.currentTimeMillis();
      List<SkillNameRow> skills = skillRepository.findAllNameRowsOrderByIdAsc();
      List<AliasNameRow> aliases = skillAliasRepository.findAllNameRowsOrderBySkillIdAsc();
      current = new CachedIndex(buildIndex(skills, aliases), buildFoldedIndex(skills, aliases), clock.instant());
      cache = current;
      log.info("(loadIndex) loaded skill index: {} names, {} folded keys in {} ms",
          current.index().size(), current.foldedIndex().size(), System.currentTimeMillis() - start);
      return current;
    }
  }

  /**
   * Job counts per skill, cached separately from the name index (same TTL) so a failing count query
   * never breaks {@link #nameIndex()} or {@link #search}. On failure the previous counts are kept
   * (empty when there were none) until the next TTL expiry, instead of retrying on every keystroke.
   */
  private Map<UUID, Long> loadJobCounts() {
    CachedCounts current = countsCache;
    if (isFresh(current)) {
      return current.counts();
    }
    synchronized (countsLock) {
      current = countsCache;
      if (isFresh(current)) {
        return current.counts();
      }
      Map<UUID, Long> counts;
      try {
        counts = buildJobCounts(skillRepository.countJobsBySkill());
        log.info("(loadJobCounts) loaded job counts for {} skills", counts.size());
      } catch (RuntimeException e) {
        counts = current != null ? current.counts() : Map.of();
        log.warn("(loadJobCounts) failed to count jobs per skill, keeping {} cached counts: {}",
            counts.size(), e.getMessage());
      }
      countsCache = new CachedCounts(counts, clock.instant());
      return counts;
    }
  }

  private static int foldedRank(String key, String query) {
    if (key.equals(query)) {
      return RANK_EXACT;
    }
    if (key.startsWith(query) || key.contains(" " + query)) {
      return RANK_PREFIX;
    }
    return key.contains(query) ? RANK_CONTAINS : -1;
  }

  private static int rank(String key, String query) {
    if (key.equals(query)) {
      return RANK_EXACT;
    }
    if (key.startsWith(query)) {
      return RANK_PREFIX;
    }
    return key.contains(query) ? RANK_CONTAINS : -1;
  }

  private boolean isFresh(CachedIndex current) {
    return current != null && isFresh(current.loadedAt());
  }

  private boolean isFresh(CachedCounts current) {
    return current != null && isFresh(current.loadedAt());
  }

  private boolean isFresh(Instant loadedAt) {
    return clock.instant().isBefore(loadedAt.plus(ttl));
  }

  private static Map<String, SkillRef> buildIndex(List<SkillNameRow> skills, List<AliasNameRow> aliases) {
    Map<String, SkillRef> index = new HashMap<>();
    for (SkillNameRow skill : skills) {
      String source = skill.getNormalizedName() != null ? skill.getNormalizedName() : skill.getName();
      put(index, source, new SkillRef(skill.getId(), skill.getName()));
    }
    for (AliasNameRow alias : aliases) {
      if (alias.getSkillName() != null) {
        put(index, alias.getNormalizedAlias(), new SkillRef(alias.getSkillId(), alias.getSkillName()));
      }
    }
    return Collections.unmodifiableMap(index);
  }

  private static Map<String, SkillRef> buildFoldedIndex(List<SkillNameRow> skills, List<AliasNameRow> aliases) {
    Map<String, SkillRef> index = new HashMap<>();
    for (SkillNameRow skill : skills) {
      SkillRef ref = new SkillRef(skill.getId(), skill.getName());
      putFolded(index, skill.getName(), ref);
      putFolded(index, skill.getNormalizedName(), ref);
    }
    for (AliasNameRow alias : aliases) {
      if (alias.getSkillName() != null) {
        putFolded(index, alias.getNormalizedAlias(), new SkillRef(alias.getSkillId(), alias.getSkillName()));
      }
    }
    return Collections.unmodifiableMap(index);
  }

  private static void putFolded(Map<String, SkillRef> index, String source, SkillRef ref) {
    String key = TextNormalizer.fold(source);
    if (!key.isEmpty()) {
      index.putIfAbsent(key, ref);
    }
  }

  private static Map<UUID, Long> buildJobCounts(List<SkillJobCountRow> rows) {
    Map<UUID, Long> counts = new HashMap<>();
    for (SkillJobCountRow row : rows) {
      if (row.getSkillId() != null && row.getJobCount() != null) {
        counts.put(row.getSkillId(), row.getJobCount());
      }
    }
    return Collections.unmodifiableMap(counts);
  }

  private static void put(Map<String, SkillRef> index, String source, SkillRef ref) {
    String key = SkillUtils.normalizeSkill(source);
    if (key != null && !key.isEmpty()) {
      index.putIfAbsent(key, ref);
    }
  }

  private record RankedSkill(SkillRef ref, int rank) {
  }

  private record SuggestedSkill(SkillRef ref, int rank, long count) {
  }

  private record CachedIndex(Map<String, SkillRef> index, Map<String, SkillRef> foldedIndex, Instant loadedAt) {
  }

  private record CachedCounts(Map<UUID, Long> counts, Instant loadedAt) {
  }
}
