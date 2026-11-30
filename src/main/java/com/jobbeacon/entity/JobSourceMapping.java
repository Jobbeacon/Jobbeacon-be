package com.jobbeacon.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Embeddable;
import jakarta.persistence.EmbeddedId;
import jakarta.persistence.Entity;
import jakarta.persistence.FetchType;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.MapsId;
import jakarta.persistence.Table;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.io.Serializable;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Objects;
import java.util.UUID;

@Getter
@Setter
@Builder
@NoArgsConstructor
@AllArgsConstructor
@Entity
@Table(name = "job_source_mapping")
public class JobSourceMapping {

    @EmbeddedId
    @Builder.Default
    private JobSourceMappingId id = new JobSourceMappingId();

    @ManyToOne(fetch = FetchType.LAZY)
    @MapsId("jobId")
    @JoinColumn(name = "job_id")
    private Job job;

    @ManyToOne(fetch = FetchType.LAZY)
    @MapsId("sourceId")
    @JoinColumn(name = "source_id")
    private JobSource source;

    @Column(name = "job_url", length = 500)
    private String jobUrl;

    /** See {@link com.jobbeacon.utils.SourceJobKeys}. Unique within a source; null on copies stored before it existed. */
    @Column(name = "source_job_key", length = 500)
    private String sourceJobKey;

    @Column(name = "crawled_at")
    private Instant crawledAt;

    /** When this posting's content was last confirmed to have changed; the clock {@link com.jobbeacon.recrawl.BackoffEngine} ages from. */
    @Column(name = "last_changed_at")
    private Instant lastChangedAt;

    /** Next date to recrawl this posting, or null once it is {@link #confirmedRemovedAt confirmed removed}. */
    @Column(name = "next_recrawl_at")
    private LocalDate nextRecrawlAt;

    /** Set once a recrawl finds this posting gone from its source (not merely past its own expired_date). */
    @Column(name = "confirmed_removed_at")
    private Instant confirmedRemovedAt;

    @Getter
    @Setter
    @NoArgsConstructor
    @AllArgsConstructor
    @Embeddable
    public static class JobSourceMappingId implements Serializable {
        @Column(name = "job_id")
        private UUID jobId;

        @Column(name = "source_id")
        private UUID sourceId;

        @Override
        public boolean equals(Object o) {
            if (this == o) return true;
            if (o == null || getClass() != o.getClass()) return false;
            JobSourceMappingId that = (JobSourceMappingId) o;
            return Objects.equals(jobId, that.jobId) && Objects.equals(sourceId, that.sourceId);
        }

        @Override
        public int hashCode() {
            return Objects.hash(jobId, sourceId);
        }
    }
}
