package com.jobbeacon.dto.message;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/** Asks the crawler to fetch a posting it already knows again, to notice an edit or an early removal. */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class RecrawlRequestMessage {
    private String url;
}
