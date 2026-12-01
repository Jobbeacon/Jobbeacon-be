package com.jobbeacon.search;

import co.elastic.clients.elasticsearch._types.mapping.RuntimeField;
import co.elastic.clients.elasticsearch._types.mapping.RuntimeFieldType;
import co.elastic.clients.json.JsonData;

/**
 * Salary of a job as one number, VND per month, computed at search time so the {@code jobs} index needs no extra
 * field. Used by the market statistics and to sort search results by salary.
 */
public final class SalaryRuntimeField {

    /** Name of the runtime field (see {@link #SCRIPT}). */
    public static final String NAME = "salary_month_vnd";
    /** Monthly salaries outside this range are typos or a wrong period, and are left out. */
    public static final long MIN_MONTHLY_SALARY = 2_000_000L;
    public static final long MAX_MONTHLY_SALARY = 300_000_000L;

    /**
     * Middle of the salary range (or the one end given), converted to VND and to a month: 22 working days, 176 hours.
     * Jobs without a salary, or 0 for "negotiable", emit nothing, so they have no value (missing) rather than 0.
     * An index without {@code currency} or {@code salary_period} mapped reads as VND per month.
     */
    public static final String SCRIPT = """
            double lo = doc['min_salary'].size() == 0 ? 0 : doc['min_salary'].value;
            double hi = doc['max_salary'].size() == 0 ? 0 : doc['max_salary'].value;
            if (lo <= 0 && hi <= 0) { return; }
            double mid = lo > 0 && hi > 0 ? (lo + hi) / 2.0 : Math.max(lo, hi);
            if (doc.containsKey('currency') && doc['currency'].size() > 0 && doc['currency'].value == 'USD') { mid *= params.usd; }
            String period = doc.containsKey('salary_period') && doc['salary_period'].size() > 0 ? doc['salary_period'].value : 'MONTH';
            if (period == 'YEAR') { mid /= 12; } else if (period == 'DAY') { mid *= 22; } else if (period == 'HOUR') { mid *= 176; }
            if (mid >= params.min && mid <= params.max) { emit(mid); }
            """;

    private SalaryRuntimeField() {
    }

    /**
     * Keeps only salaries from {@link #MIN_MONTHLY_SALARY} to {@link #MAX_MONTHLY_SALARY}, as the market statistics
     * need.
     *
     * @param usdVndRate VND per USD
     */
    public static RuntimeField of(double usdVndRate) {
        return of(usdVndRate, MIN_MONTHLY_SALARY, MAX_MONTHLY_SALARY);
    }

    /**
     * @param usdVndRate       VND per USD
     * @param minMonthlySalary smallest monthly salary kept, in VND; smaller ones have no value (missing)
     * @param maxMonthlySalary largest monthly salary kept, in VND; larger ones have no value (missing)
     */
    public static RuntimeField of(double usdVndRate, long minMonthlySalary, long maxMonthlySalary) {
        return RuntimeField.of(field -> field
                .type(RuntimeFieldType.Double)
                .script(script -> script
                        .source(SCRIPT)
                        .params("usd", JsonData.of(usdVndRate))
                        .params("min", JsonData.of(minMonthlySalary))
                        .params("max", JsonData.of(maxMonthlySalary))));
    }
}
