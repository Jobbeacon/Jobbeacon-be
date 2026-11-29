package com.jobbeacon.configuration;

import com.jobbeacon.assistant.AssistantProperties;
import com.jobbeacon.search.ElasticsearchProperties;
import com.jobbeacon.service.base.MessageService;
import com.jobbeacon.service.base.MessageServiceImpl;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.MessageSource;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
@EnableConfigurationProperties({GeocodeProperties.class, ElasticsearchProperties.class, MarketProperties.class, JobDedupProperties.class, AssistantProperties.class})
public class ServiceConfiguration {

  @Bean
  public MessageService messageService(MessageSource messageSource) {
    return new MessageServiceImpl(messageSource);
  }
}
