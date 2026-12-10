package com.jobbeacon.search;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Reciprocal Rank Fusion: score(d) = sum over rankings of 1 / (k + rank), rank starting at 1. */
public final class RrfFusion {

    public static final int DEFAULT_K = 60;

    private RrfFusion() {
    }

    public static <T> List<T> fuse(List<List<T>> rankings) {
        return fuse(rankings, DEFAULT_K);
    }

    /** Fused order, best first; ties keep the order in which items were first seen. Duplicates in a ranking count once. */
    public static <T> List<T> fuse(List<List<T>> rankings, int k) {
        Map<T, Double> scores = new LinkedHashMap<>();
        if (rankings == null) {
            return List.of();
        }
        for (List<T> ranking : rankings) {
            if (ranking == null) {
                continue;
            }
            Map<T, Boolean> seen = new LinkedHashMap<>();
            int rank = 0;
            for (T item : ranking) {
                if (item == null || seen.putIfAbsent(item, Boolean.TRUE) != null) {
                    continue;
                }
                rank++;
                scores.merge(item, 1.0 / (k + rank), Double::sum);
            }
        }
        List<Map.Entry<T, Double>> entries = new ArrayList<>(scores.entrySet());
        entries.sort(Map.Entry.<T, Double>comparingByValue(Comparator.reverseOrder()));
        return entries.stream().map(Map.Entry::getKey).toList();
    }
}
