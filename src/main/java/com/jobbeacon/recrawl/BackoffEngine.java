package com.jobbeacon.recrawl;

import org.springframework.stereotype.Component;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;

/**
 * How often a posting already on file gets fetched again, so an edit or an early removal is noticed without
 * re-checking every posting every night. A posting past its own {@code expiredDate} is checked on its own, looser
 * schedule: employers extend that date, so passing it is not by itself evidence the posting is gone (see
 * {@code RecrawlScheduler} / {@code JobRemovedListener} for that).
 */
@Component
public class BackoffEngine {

    private static final ZoneId ZONE = ZoneId.of("Asia/Ho_Chi_Minh");

    /** Next date to recrawl this posting. */
    public LocalDate nextRecrawlDate(Instant expiredDate, Instant lastChangedAt, Instant now) {
        LocalDate today = LocalDate.ofInstant(now, ZONE);
        return today.plusDays(intervalDays(expiredDate, lastChangedAt, now, today));
    }

    private long intervalDays(Instant expiredDate, Instant lastChangedAt, Instant now, LocalDate today) {
        if (expiredDate != null && now.isAfter(expiredDate)) {
            long ageDays = daysBetween(expiredDate, today);
            return ageDays <= 60 ? 5 : 14;
        }
        long ageDays = daysBetween(lastChangedAt, today);
        if (ageDays <= 3) {
            return 1;
        }
        if (ageDays <= 14) {
            return 2;
        }
        return 5;
    }

    private long daysBetween(Instant from, LocalDate today) {
        return ChronoUnit.DAYS.between(LocalDate.ofInstant(from, ZONE), today);
    }
}
