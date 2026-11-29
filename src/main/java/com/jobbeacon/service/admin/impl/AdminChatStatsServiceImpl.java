package com.jobbeacon.service.admin.impl;

import com.jobbeacon.dto.response.admin.AdminChatStatsResponse;
import com.jobbeacon.dto.response.admin.AdminChatStatsResponse.DayStat;
import com.jobbeacon.dto.response.admin.AdminChatStatsResponse.SearchFilters;
import com.jobbeacon.repository.admin.AdminChatStatsQueryRepository;
import com.jobbeacon.repository.admin.AdminChatStatsQueryRepository.DayRow;
import com.jobbeacon.service.admin.AdminChatStatsService;
import com.jobbeacon.utils.AdminTime;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

@Service
@RequiredArgsConstructor
public class AdminChatStatsServiceImpl implements AdminChatStatsService {

  private static final int MAX_DAYS = 366;
  private static final int TOP_VALUES = 10;
  private static final int TOP_ZERO_RESULTS = 20;

  private final AdminChatStatsQueryRepository repository;

  @Override
  @Transactional(readOnly = true)
  public AdminChatStatsResponse stats(int days) {
    int window = Math.max(1, Math.min(days, MAX_DAYS));
    LocalDate today = AdminTime.today();
    LocalDate firstDay = today.minusDays(window - 1L);
    Instant from = AdminTime.startOf(firstDay);

    Map<LocalDate, DayRow> byDay = repository.daily(from).stream()
        .collect(Collectors.toMap(DayRow::date, Function.identity()));
    List<DayStat> daily = new ArrayList<>(window);
    for (LocalDate date = firstDay; !date.isAfter(today); date = date.plusDays(1)) {
      DayRow row = byDay.get(date);
      daily.add(row == null
          ? new DayStat(date, 0, 0, 0)
          : new DayStat(date, row.turns(), row.users(), row.failedTurns()));
    }

    SearchFilters filters = new SearchFilters(
        repository.topSearchValues(from, "province", TOP_VALUES),
        repository.topSearchValues(from, "categories", TOP_VALUES),
        repository.topSearchValues(from, "skills", TOP_VALUES),
        repository.topSearchValues(from, "keywords", TOP_VALUES));

    return new AdminChatStatsResponse(
        today,
        window,
        repository.summary(from),
        repository.outcomes(from),
        daily,
        repository.tools(from),
        repository.models(from),
        filters,
        repository.zeroResultSearches(from, TOP_ZERO_RESULTS));
  }
}
