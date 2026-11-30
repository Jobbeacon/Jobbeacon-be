package com.jobbeacon.dto.response;

import java.util.List;
import lombok.Data;
import lombok.EqualsAndHashCode;
import lombok.NoArgsConstructor;
import lombok.ToString;

/** A page of jobs, saying whether it came from the fuzzy fallback and which keyword it matched. */
@Data
@NoArgsConstructor
@EqualsAndHashCode(callSuper = true)
@ToString(callSuper = true)
public class JobSearchPageResponse extends PageResponse<JobSummaryResponse> {

  /** True when the exact search found nothing and these jobs come from the fuzzy search. */
  private boolean fuzzy;

  /** The keyword corrected from what the fuzzy search matched, with accents; may be null when fuzzy. */
  private String didYouMean;

  public JobSearchPageResponse(List<JobSummaryResponse> content, int amount, boolean fuzzy, String didYouMean) {
    setContent(content);
    setAmount(amount);
    this.fuzzy = fuzzy;
    this.didYouMean = didYouMean;
  }

  public static JobSearchPageResponse exact(List<JobSummaryResponse> content, int amount) {
    return new JobSearchPageResponse(content, amount, false, null);
  }
}
