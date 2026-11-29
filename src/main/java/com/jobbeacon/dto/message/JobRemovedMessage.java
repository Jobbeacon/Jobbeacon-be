package com.jobbeacon.dto.message;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;

/** A recrawl confirmed this posting is gone from its source (repeated 404 / "no longer available"), not merely past its own expired_date. */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class JobRemovedMessage {
    private String url;
    private LocalDateTime removedAt;
}
