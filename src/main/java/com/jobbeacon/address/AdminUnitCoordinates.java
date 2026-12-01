package com.jobbeacon.address;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.util.HashMap;
import java.util.Map;

/**
 * Centre points of the 2025 wards and provinces, read from {@code /address/vn-admin-2025.json}
 * (vietnamadminunits, MIT). Ward points come with the data set; a province is placed on the ward
 * that holds its administrative centre, since a geometric centroid can fall in the mountains.
 */
public final class AdminUnitCoordinates {

    public record Point(String code, String name, String provinceCode, String provinceName, double lat, double lon) {
    }

    /** Province code to the ward code of its administrative centre. */
    private static final Map<String, String> PROVINCE_CENTRES = Map.ofEntries(
            Map.entry("01", "00070"), Map.entry("04", "01273"), Map.entry("08", "02215"), Map.entry("11", "03127"),
            Map.entry("12", "03408"), Map.entry("14", "03646"), Map.entry("15", "04252"), Map.entry("19", "05443"),
            Map.entry("20", "05983"), Map.entry("22", "06688"), Map.entry("24", "07210"), Map.entry("25", "07900"),
            Map.entry("31", "11311"), Map.entry("33", "11953"), Map.entry("37", "14329"), Map.entry("38", "14797"),
            Map.entry("40", "16681"), Map.entry("42", "18073"), Map.entry("44", "18880"), Map.entry("46", "19789"),
            Map.entry("48", "20242"), Map.entry("51", "21025"), Map.entry("52", "21583"), Map.entry("56", "22366"),
            Map.entry("66", "24133"), Map.entry("68", "24781"), Map.entry("75", "26041"), Map.entry("79", "26740"),
            Map.entry("80", "27694"), Map.entry("82", "28249"), Map.entry("86", "29551"), Map.entry("91", "30742"),
            Map.entry("92", "31135"), Map.entry("96", "32002")
    );

    private static final AdminUnitCoordinates INSTANCE = load();

    private final Map<String, Point> wards;
    private final Map<String, Point> provinces;

    private AdminUnitCoordinates(Map<String, Point> wards, Map<String, Point> provinces) {
        this.wards = wards;
        this.provinces = provinces;
    }

    /** Centre of a ward, or null when the code is unknown. */
    public static Point ward(String code) {
        return code == null ? null : INSTANCE.wards.get(code);
    }

    /** Administrative centre of a province, or null when the code is unknown. */
    public static Point province(String code) {
        return code == null ? null : INSTANCE.provinces.get(code);
    }

    private static AdminUnitCoordinates load() {
        try (InputStream source = AdminUnitCoordinates.class.getResourceAsStream("/address/vn-admin-2025.json")) {
            if (source == null) {
                throw new IllegalStateException("Missing /address/vn-admin-2025.json");
            }
            JsonNode root = new ObjectMapper().readTree(source);
            Map<String, String> provinceNames = new HashMap<>();
            for (JsonNode province : root.path("provinces")) {
                provinceNames.put(province.path("code").asText(), province.path("short").asText());
            }
            Map<String, Point> wards = new HashMap<>();
            root.path("wards").fields().forEachRemaining(entry -> {
                String provinceCode = entry.getKey();
                for (JsonNode node : entry.getValue()) {
                    // [code, full name, short name, lat, lon, km2]
                    String code = node.get(0).asText();
                    wards.put(code, new Point(code, node.get(2).asText(), provinceCode, provinceNames.get(provinceCode),
                            node.get(3).asDouble(), node.get(4).asDouble()));
                }
            });
            Map<String, Point> provinces = new HashMap<>();
            PROVINCE_CENTRES.forEach((provinceCode, wardCode) -> {
                Point centre = wards.get(wardCode);
                if (centre != null) {
                    String name = provinceNames.get(provinceCode);
                    provinces.put(provinceCode, new Point(provinceCode, name, provinceCode, name, centre.lat(), centre.lon()));
                }
            });
            return new AdminUnitCoordinates(Map.copyOf(wards), Map.copyOf(provinces));
        } catch (IOException exception) {
            throw new UncheckedIOException(exception);
        }
    }
}
