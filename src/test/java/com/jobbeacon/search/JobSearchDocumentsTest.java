package com.jobbeacon.search;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.jobbeacon.entity.Company;
import com.jobbeacon.entity.Job;
import com.jobbeacon.entity.JobLocation;
import com.jobbeacon.entity.JobSource;
import com.jobbeacon.entity.JobSourceMapping;
import com.jobbeacon.entity.Province;
import com.jobbeacon.entity.Skill;
import com.jobbeacon.entity.Ward;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class JobSearchDocumentsTest {

    @Test
    void buildsDenormalizedPayloadWithPlainTextAndProvince() {
        UUID jobId = UUID.fromString("01990000-0000-7000-8000-000000000001");
        UUID companyId = UUID.fromString("01990000-0000-7000-8000-000000000002");
        UUID skillId = UUID.fromString("01990000-0000-7000-8000-000000000003");
        UUID sourceId = UUID.fromString("01990000-0000-7000-8000-000000000004");

        Company company = new Company();
        company.setId(companyId);
        company.setName("Công ty A");
        company.setLogoUrl("https://cdn.example/logo.png");

        Skill skill = new Skill();
        skill.setId(skillId);
        skill.setName("Java");

        JobSource source = new JobSource();
        source.setId(sourceId);
        source.setDomain("topcv.vn");

        Job job = new Job();
        job.setId(jobId);
        job.setCompany(company);
        job.setTitle("Backend Java");
        job.setDescription("<p>Làm <b>API</b></p>");
        job.setBenefits("Bảo hiểm");
        job.setSkills(Set.of(skill));
        job.setCategories(Set.of());
        job.setLocation(List.of("Hà Nội"));
        job.setEmploymentType("FULL_TIME");
        job.setExperienceMonths(24);
        job.setMinSalary(20_000_000L);
        job.setMaxSalary(35_000_000L);
        job.setCurrency("VND");
        job.setSalaryPeriod("MONTH");
        job.setPostedDate(Instant.parse("2026-10-01T00:00:00Z"));

        JobSourceMapping mapping = new JobSourceMapping();
        mapping.setSource(source);
        mapping.setJobUrl("https://topcv.vn/job/1");
        job.setJobSourceMappings(Set.of(mapping));

        Province province = new Province();
        province.setId("01");
        province.setNameLocal("Hà Nội");
        JobLocation jobLocation = new JobLocation();
        jobLocation.setProvince(province);

        Map<?, ?> payload = snakeCaseMapper().convertValue(JobSearchDocuments.from(job, List.of(jobLocation)), Map.class);

        assertThat(payload.get("title")).isEqualTo("Backend Java");
        assertThat(payload.get("title_key")).isEqualTo("backend java");
        assertThat(payload.get("description")).isEqualTo("Làm API");
        assertThat(payload.get("company_name")).isEqualTo("Công ty A");
        assertThat(payload.get("province_ids")).isEqualTo(List.of("01"));
        assertThat(payload.get("province_names")).isEqualTo(List.of("Hà Nội"));
        assertThat(payload.get("posted_date")).isEqualTo("2026-10-01T00:00:00Z");
    }

    @Test
    void titleKeyStripsBracketsSalaryAndUrgencyNoise() {
        Job job = new Job();
        job.setTitle("Kế Toán Tổng Hợp - Lương 15tr [Gấp]");

        Map<?, ?> payload = snakeCaseMapper().convertValue(JobSearchDocuments.from(job, List.of()), Map.class);

        assertThat(payload.get("title")).isEqualTo("Kế Toán Tổng Hợp - Lương 15tr [Gấp]");
        assertThat(payload.get("title_key")).isEqualTo("ke toan tong hop");
    }

    @Test
    void titleKeyIsNullWhenTitleMissingOrOnlyNoise() {
        Job noTitle = new Job();
        Job noiseOnly = new Job();
        noiseOnly.setTitle("[Gấp] Hot");

        assertThat(JobSearchDocuments.from(noTitle, null).titleKey()).isNull();
        assertThat(JobSearchDocuments.from(noiseOnly, null).titleKey()).isNull();
        Map<String, Object> payload = snakeCaseMapper().convertValue(JobSearchDocuments.from(noTitle, null), new TypeReference<>() {
        });
        assertThat(payload).containsKey("title_key");
        assertThat(payload.get("title_key")).isNull();
    }

    private static ObjectMapper snakeCaseMapper() {
        return new ObjectMapper()
                .setPropertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE)
                .registerModule(new JavaTimeModule())
                .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
    }

    @Test
    void placesPinWardsAtTheirCentreAndProvinceOnlyJobsAtTheProvinceCentre() {
        Province hanoi = province("01", "Hà Nội");
        Province hcm = province("79", "Hồ Chí Minh");

        List<JobSearchDocument.Place> places = JobSearchDocuments.places(List.of(
                location(hanoi, ward("00070", "Hoàn Kiếm", "01")),
                location(hcm, null)
        ));

        assertThat(places).extracting(JobSearchDocument.Place::key).containsExactly("w:00070", "p:79");
        JobSearchDocument.Place ward = places.get(0);
        assertThat(ward.precision()).isEqualTo("ward");
        assertThat(ward.wardName()).isEqualTo("Hoàn Kiếm");
        assertThat(ward.provinceName()).isEqualTo("Hà Nội");
        assertThat(ward.location().lat()).isEqualTo(21.032);
        assertThat(ward.location().lon()).isEqualTo(105.85);
        JobSearchDocument.Place province = places.get(1);
        assertThat(province.precision()).isEqualTo("province");
        assertThat(province.wardId()).isNull();
        // Ho Chi Minh City is pinned on its centre, phường Sài Gòn.
        assertThat(province.location().lat()).isEqualTo(10.7805);
        assertThat(province.location().lon()).isEqualTo(106.704);
    }

    @Test
    void provinceOnlyPlaceIsDroppedWhenTheJobHasAWardThereAndDuplicatesCollapse() {
        Province hanoi = province("01", "Hà Nội");
        Ward hoanKiem = ward("00070", "Hoàn Kiếm", "01");

        List<JobSearchDocument.Place> places = JobSearchDocuments.places(List.of(
                location(hanoi, null),
                location(hanoi, hoanKiem),
                location(hanoi, hoanKiem)
        ));

        assertThat(places).extracting(JobSearchDocument.Place::key).containsExactly("w:00070");
    }

    @Test
    void unmappedOrMissingLocationsGiveNoPlace() {
        assertThat(JobSearchDocuments.places(List.of(location(null, null)))).isEmpty();
        assertThat(JobSearchDocuments.places(List.of())).isEmpty();
        assertThat(JobSearchDocuments.places(null)).isEmpty();
    }

    @Test
    void payloadCarriesPlacesWithAGeoPoint() {
        Job job = new Job();
        job.setId(UUID.randomUUID());
        job.setTitle("Tester");
        job.setSkills(Set.of());
        job.setCategories(Set.of());
        job.setJobSourceMappings(Set.of());
        ObjectMapper mapper = new ObjectMapper()
                .setPropertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE)
                .registerModule(new JavaTimeModule());

        Map<?, ?> payload = mapper.convertValue(JobSearchDocuments.from(job,
                List.of(location(province("01", "Hà Nội"), ward("00070", "Hoàn Kiếm", "01")))), Map.class);

        assertThat(payload.get("places")).isEqualTo(List.of(Map.of(
                "key", "w:00070",
                "ward_id", "00070",
                "ward_name", "Hoàn Kiếm",
                "province_id", "01",
                "province_name", "Hà Nội",
                "location", Map.of("lat", 21.032, "lon", 105.85),
                "precision", "ward"
        )));
    }

    private static Province province(String id, String name) {
        Province province = new Province();
        province.setId(id);
        province.setNameLocal(name);
        return province;
    }

    private static Ward ward(String id, String name, String provinceId) {
        Ward ward = new Ward();
        ward.setId(id);
        ward.setNameLocal(name);
        ward.setProvinceId(provinceId);
        return ward;
    }

    private static JobLocation location(Province province, Ward ward) {
        JobLocation location = new JobLocation();
        location.setProvince(province);
        location.setWard(ward);
        return location;
    }
}
