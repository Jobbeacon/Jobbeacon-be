package com.jobbeacon.service;

import com.jobbeacon.dto.message.JobPostingMessage;
import com.jobbeacon.entity.Category;

import java.util.Collection;
import java.util.Optional;

public interface CategoryClassificationService {

    /** Classifies a crawled posting. Gemini is not waited for: see {@link Outcome.Status#UNAVAILABLE}. */
    Outcome classify(JobPostingMessage message);

    /** Same as {@link #classify(JobPostingMessage)}, from the fields of a stored job. */
    Outcome classify(String title, Collection<String> skills, String industry, String description);

    record Outcome(Status status, Category category) {

        public enum Status {
            /** {@link #category()} is the deepest category the posting fits. */
            CLASSIFIED,
            /** The posting fits no category well enough, or has no text: nothing to do later. */
            UNCLASSIFIED,
            /** Gemini cannot be used now (quota used up, overload): classify again later. */
            UNAVAILABLE,
            /** Gemini failed for another reason: classify again later, a limited number of times. */
            FAILED
        }

        public static Outcome classified(Category category) {
            return new Outcome(Status.CLASSIFIED, category);
        }

        public static Outcome of(Status status) {
            return new Outcome(status, null);
        }

        public Optional<Category> categoryIfAny() {
            return Optional.ofNullable(category);
        }

        /** The category is still to be chosen. */
        public boolean pending() {
            return status == Status.UNAVAILABLE || status == Status.FAILED;
        }
    }
}
