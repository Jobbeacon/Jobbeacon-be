package com.jobbeacon.search;

import com.jobbeacon.address.AdminUnitCoordinates;
import com.jobbeacon.entity.Company;
import com.jobbeacon.entity.Job;
import com.jobbeacon.entity.JobLocation;
import com.jobbeacon.entity.JobSourceMapping;
import com.jobbeacon.entity.Province;
import com.jobbeacon.entity.Ward;
import com.jobbeacon.utils.HtmlTextUtils;
import com.jobbeacon.utils.dedup.JobTitleNormalizer;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

public final class JobSearchDocuments {

    /**
     * Shape of the payload. Raise it whenever a field is added or computed differently:
     * {@link JobSearchDocumentUpgrader} then rewrites every job once on the next start.
     * 2 = places (map pins).
     */
    public static final int VERSION = 2;

    /** Fields of {@link #VERSION} that Jobbeacon-sync must have mapped before documents carrying them are written. */
    public static final List<String> REQUIRED_MAPPED_FIELDS = List.of("places");

    private JobSearchDocuments() {
    }

    public static JobSearchDocument from(Job job, List<JobLocation> jobLocations) {
        Company company = job.getCompany();
        Map<String, String> provinces = new LinkedHashMap<>();
        if (jobLocations != null) {
            for (JobLocation jobLocation : jobLocations) {
                Province province = jobLocation.getProvince();
                if (province != null && province.getId() != null) {
                    provinces.putIfAbsent(province.getId(), province.getNameLocal());
                }
            }
        }

        List<JobSearchDocument.Ref> skills = sortedRefs(job.getSkills() == null ? List.of() : job.getSkills().stream()
                .map(skill -> new JobSearchDocument.Ref(skill.getId(), skill.getName()))
                .toList());
        List<JobSearchDocument.Ref> categories = sortedRefs(job.getCategories() == null ? List.of() : job.getCategories().stream()
                .map(category -> new JobSearchDocument.Ref(category.getId(), category.getName()))
                .toList());
        List<JobSearchDocument.SourceRef> sources = job.getJobSourceMappings() == null
                ? List.of()
                : job.getJobSourceMappings().stream()
                .map(JobSearchDocuments::sourceRef)
                .sorted(Comparator.comparing(JobSearchDocument.SourceRef::domain, Comparator.nullsLast(String.CASE_INSENSITIVE_ORDER)))
                .toList();

        return new JobSearchDocument(
                job.getId(),
                job.getTitle(),
                titleKey(job.getTitle()),
                HtmlTextUtils.toPlainText(job.getDescription()),
                HtmlTextUtils.toPlainText(job.getBenefits()),
                company == null ? null : company.getId(),
                company == null ? null : company.getName(),
                company == null ? null : company.getLogoUrl(),
                skills,
                categories,
                job.getLocation() == null ? List.of() : List.copyOf(job.getLocation()),
                List.copyOf(provinces.keySet()),
                provinces.values().stream().toList(),
                job.getEmploymentType(),
                job.getExperienceMonths(),
                job.getMinSalary(),
                job.getMaxSalary(),
                job.getCurrency(),
                job.getSalaryPeriod(),
                job.getPostedDate(),
                job.getExpiredDate(),
                sources,
                places(jobLocations)
        );
    }

    private static String titleKey(String title) {
        String key = JobTitleNormalizer.normalize(title);
        return key.isEmpty() ? null : key;
    }

    /**
     * One place per ward, or per province when the job names only the province. A province-only entry is
     * dropped when the job already has a ward in that province: it would add a vaguer pin for the same spot.
     */
    public static List<JobSearchDocument.Place> places(List<JobLocation> jobLocations) {
        if (jobLocations == null || jobLocations.isEmpty()) {
            return List.of();
        }
        Set<String> provincesWithWard = new HashSet<>();
        for (JobLocation jobLocation : jobLocations) {
            Ward ward = jobLocation.getWard();
            if (ward != null && AdminUnitCoordinates.ward(ward.getId()) != null) {
                provincesWithWard.add(ward.getProvinceId());
            }
        }
        Map<String, JobSearchDocument.Place> places = new LinkedHashMap<>();
        for (JobLocation jobLocation : jobLocations) {
            Province province = jobLocation.getProvince();
            Ward ward = jobLocation.getWard();
            AdminUnitCoordinates.Point wardPoint = ward == null ? null : AdminUnitCoordinates.ward(ward.getId());
            if (wardPoint != null) {
                String provinceName = province == null ? wardPoint.provinceName() : province.getNameLocal();
                places.putIfAbsent("w:" + ward.getId(), new JobSearchDocument.Place(
                        "w:" + ward.getId(), ward.getId(), ward.getNameLocal(), ward.getProvinceId(), provinceName,
                        new JobSearchDocument.GeoPoint(wardPoint.lat(), wardPoint.lon()), "ward"));
                continue;
            }
            AdminUnitCoordinates.Point provincePoint = province == null ? null : AdminUnitCoordinates.province(province.getId());
            if (provincePoint != null && !provincesWithWard.contains(province.getId())) {
                places.putIfAbsent("p:" + province.getId(), new JobSearchDocument.Place(
                        "p:" + province.getId(), null, null, province.getId(), province.getNameLocal(),
                        new JobSearchDocument.GeoPoint(provincePoint.lat(), provincePoint.lon()), "province"));
            }
        }
        return new ArrayList<>(places.values());
    }

    private static List<JobSearchDocument.Ref> sortedRefs(List<JobSearchDocument.Ref> refs) {
        return refs.stream()
                .sorted(Comparator.comparing(JobSearchDocument.Ref::name, Comparator.nullsLast(String.CASE_INSENSITIVE_ORDER)))
                .toList();
    }

    private static JobSearchDocument.SourceRef sourceRef(JobSourceMapping mapping) {
        String domain = mapping.getSource() == null ? null : mapping.getSource().getDomain();
        return new JobSearchDocument.SourceRef(domain, mapping.getJobUrl());
    }
}
