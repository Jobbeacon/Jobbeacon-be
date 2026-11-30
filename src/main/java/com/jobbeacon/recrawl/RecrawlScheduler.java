package com.jobbeacon.recrawl;

import com.jobbeacon.dto.message.RecrawlRequestMessage;
import com.jobbeacon.entity.JobSourceMapping;
import com.jobbeacon.repository.JobSourceMappingRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;

/**
 * Every night, asks the crawler to re-fetch every posting on file whose {@link JobSourceMapping#getNextRecrawlAt()}
 * has come due, so {@code JobPostingListener} (an edit) or {@code JobRemovedListener} (gone from its source) hears
 * about it. Off unless {@code app.recrawl.enabled=true}: it needs the recrawl exchange and the crawler's
 * {@code RecrawlRequestListener} deployed together with it.
 *
 * <p>Sending the request also schedules the posting's next check right away, from its current (unchanged)
 * {@code lastChangedAt}: the crawler stays silent when a recrawl finds nothing different (see
 * {@code CrawlWorker.handleRecrawl}), so nothing else would ever move this date forward. If the recrawl does find a
 * change, {@code JobServiceImpl} overwrites this with a tighter one once the update message arrives.
 */
@Slf4j
@Component
@RequiredArgsConstructor
@ConditionalOnProperty(name = "app.recrawl.enabled", havingValue = "true")
public class RecrawlScheduler {

    private static final ZoneId ZONE = ZoneId.of("Asia/Ho_Chi_Minh");

    private final JobSourceMappingRepository jobSourceMappingRepository;
    private final BackoffEngine backoffEngine;
    private final RabbitTemplate rabbitTemplate;

    @Value("${app.rabbitmq.recrawl-request.exchange}")
    private String exchange;

    @Value("${app.rabbitmq.recrawl-request.routing-key}")
    private String routingKey;

    @Scheduled(cron = "${app.recrawl.cron:0 0 0 * * *}", zone = "Asia/Ho_Chi_Minh")
    @Transactional
    public void requestDueRecrawls() {
        LocalDate today = LocalDate.now(ZONE);
        Instant now = Instant.now();
        List<JobSourceMapping> due = jobSourceMappingRepository.findDueForRecrawl(today);
        log.info("(requestDueRecrawls) {} posting(s) due for recrawl", due.size());
        for (JobSourceMapping mapping : due) {
            rabbitTemplate.convertAndSend(exchange, routingKey, new RecrawlRequestMessage(mapping.getJobUrl()));
            mapping.setNextRecrawlAt(
                    backoffEngine.nextRecrawlDate(mapping.getJob().getExpiredDate(), mapping.getLastChangedAt(), now));
        }
    }

    @Configuration
    @EnableScheduling
    @ConditionalOnProperty(name = "app.recrawl.enabled", havingValue = "true")
    static class Scheduling {
    }
}
