package com.jobbeacon.messaging;

import com.jobbeacon.dto.message.JobRemovedMessage;
import com.jobbeacon.service.JobService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.stereotype.Component;

@Slf4j
@Component
@RequiredArgsConstructor
public class JobRemovedListener {

    private final JobService jobService;

    @RabbitListener(queues = "${app.rabbitmq.job-removed.queue}")
    public void handleJobRemoved(JobRemovedMessage message) {
        log.info("Received job removed: {}", message.getUrl());
        try {
            jobService.processJobRemoved(message);
        } catch (Exception e) {
            log.error("Error processing job removed message: ", e);
        }
    }
}
