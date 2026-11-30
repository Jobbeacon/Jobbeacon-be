package com.jobbeacon.configuration;

import org.springframework.amqp.core.Binding;
import org.springframework.amqp.core.BindingBuilder;
import org.springframework.amqp.core.Queue;
import org.springframework.amqp.core.TopicExchange;
import org.springframework.amqp.support.converter.Jackson2JsonMessageConverter;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class RabbitMQConfiguration {

    @Value("${app.rabbitmq.job-posting.queue}")
    private String jobPostingQueueName;

    @Value("${app.rabbitmq.events.exchange}")
    private String eventsExchangeName;

    @Value("${app.rabbitmq.recrawl-request.exchange}")
    private String recrawlRequestExchangeName;

    @Value("${app.rabbitmq.recrawl-request.queue}")
    private String recrawlRequestQueueName;

    @Value("${app.rabbitmq.recrawl-request.routing-key}")
    private String recrawlRequestRoutingKey;

    @Value("${app.rabbitmq.job-removed.queue}")
    private String jobRemovedQueueName;

    @Bean
    public Queue jobPostingQueue() {
        return new Queue(jobPostingQueueName, true);
    }

    /** Shared exchange for integration events (user.upserted, ...); consumers bind their own queues to it. */
    @Bean
    public TopicExchange eventsExchange() {
        return new TopicExchange(eventsExchangeName, true, false);
    }

    /** BE is the producer here: the crawler's RecrawlRequestListener binds to this exchange. */
    @Bean
    public TopicExchange recrawlRequestExchange() {
        return new TopicExchange(recrawlRequestExchangeName, true, false);
    }

    @Bean
    public Queue recrawlRequestQueue() {
        return new Queue(recrawlRequestQueueName, true);
    }

    @Bean
    public Binding recrawlRequestBinding(Queue recrawlRequestQueue, TopicExchange recrawlRequestExchange) {
        return BindingBuilder.bind(recrawlRequestQueue).to(recrawlRequestExchange).with(recrawlRequestRoutingKey);
    }

    /** The crawler is the producer here (its own RabbitMqConfig declares the exchange and binding). */
    @Bean
    public Queue jobRemovedQueue() {
        return new Queue(jobRemovedQueueName, true);
    }

    @Bean
    public Jackson2JsonMessageConverter jackson2JsonMessageConverter() {
        return new Jackson2JsonMessageConverter();
    }
}
