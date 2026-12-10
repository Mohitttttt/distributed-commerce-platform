package com.dcp.messaging.outbox;

import com.dcp.messaging.tracing.MessageTracing;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import org.springframework.amqp.rabbit.connection.ConnectionFactory;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

/**
 * Enabled by {@code dcp.outbox.producer}. The relay uses its own {@link RabbitTemplate} (mandatory
 * flag, correlated confirms) over the service's connection factory, whose credentials are the
 * service's own broker identity (§9.2). Runs after the JDBC, AMQP and Jackson auto-configurations.
 */
@AutoConfiguration(afterName = {
        "org.springframework.boot.jdbc.autoconfigure.DataSourceTransactionManagerAutoConfiguration",
        "org.springframework.boot.jdbc.autoconfigure.JdbcTemplateAutoConfiguration",
        "org.springframework.boot.hibernate.autoconfigure.HibernateJpaAutoConfiguration",
        "org.springframework.boot.rabbitmq.autoconfigure.RabbitAutoConfiguration",
        "org.springframework.boot.jackson.autoconfigure.JacksonAutoConfiguration"})
@ConditionalOnProperty("dcp.outbox.producer")
@EnableConfigurationProperties(OutboxProperties.class)
public class OutboxAutoConfiguration {

    @Bean
    @ConditionalOnMissingBean
    OutboxWriter outboxWriter(JdbcTemplate jdbc, JsonMapper json, ObjectProvider<Clock> clock,
                              OutboxProperties properties, ObjectProvider<MessageTracing> tracing) {
        return new OutboxWriter(jdbc, json, clock.getIfAvailable(Clock::systemUTC), properties,
                tracing.getIfAvailable(() -> MessageTracing.NONE));
    }

    @Bean
    @ConditionalOnMissingBean
    OutboxStore outboxStore(JdbcTemplate jdbc, PlatformTransactionManager transactionManager, JsonMapper json,
                            OutboxProperties properties) {
        return new OutboxStore(jdbc, new TransactionTemplate(transactionManager), json, properties);
    }

    @Bean
    @ConditionalOnMissingBean
    @ConditionalOnBean(ConnectionFactory.class)
    OutboxRelay outboxRelay(OutboxStore store, ConnectionFactory connectionFactory, OutboxProperties properties,
                            ObjectProvider<MeterRegistry> meters, ObjectProvider<MessageTracing> tracing) {
        OutboxPublisher publisher = new OutboxPublisher(new RabbitTemplate(connectionFactory),
                properties.confirmTimeout(), tracing.getIfAvailable(() -> MessageTracing.NONE));
        return new OutboxRelay(store, publisher, properties, meters.getIfAvailable());
    }

    /** Registered on the service's meter registry when it has one (resolved lazily, so ordering is moot). */
    @Bean
    @ConditionalOnMissingBean
    OutboxGauges outboxGauges(JdbcTemplate jdbc, ObjectProvider<MeterRegistry> meters) {
        return new OutboxGauges(jdbc, meters.getIfAvailable());
    }

    @Bean
    @ConditionalOnBean(OutboxRelay.class)
    @ConditionalOnProperty(value = "dcp.outbox.relay-enabled", matchIfMissing = true)
    OutboxRelayScheduler outboxRelayScheduler(OutboxRelay relay, OutboxProperties properties) {
        return new OutboxRelayScheduler(relay, properties);
    }
}
