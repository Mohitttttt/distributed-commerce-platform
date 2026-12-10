package com.dcp.messaging.inbox;

import com.dcp.messaging.tracing.MessageTracing;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.amqp.core.AcknowledgeMode;
import org.springframework.amqp.rabbit.connection.ConnectionFactory;
import org.springframework.amqp.rabbit.listener.SimpleMessageListenerContainer;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

/**
 * Enabled by {@code dcp.inbox.consumer} when the service defines an {@link InboxHandlers} bean.
 * The listener container consumes with the service's own broker identity, in manual
 * acknowledgement mode, and checks its queues passively at start: a missing queue stops the
 * service from starting (topology is declared only by the administrator, §7.5).
 */
@AutoConfiguration(afterName = {
        "org.springframework.boot.jdbc.autoconfigure.DataSourceTransactionManagerAutoConfiguration",
        "org.springframework.boot.jdbc.autoconfigure.JdbcTemplateAutoConfiguration",
        "org.springframework.boot.hibernate.autoconfigure.HibernateJpaAutoConfiguration",
        "org.springframework.boot.rabbitmq.autoconfigure.RabbitAutoConfiguration",
        "org.springframework.boot.jackson.autoconfigure.JacksonAutoConfiguration"})
@ConditionalOnProperty("dcp.inbox.consumer")
@EnableConfigurationProperties(InboxProperties.class)
public class InboxAutoConfiguration {

    @Bean
    @ConditionalOnBean(InboxHandlers.class)
    InboxDispatcher inboxDispatcher(InboxHandlers handlers, JdbcTemplate jdbc,
                                    PlatformTransactionManager transactionManager, JsonMapper json,
                                    InboxProperties properties, ObjectProvider<MeterRegistry> meters,
                                    ObjectProvider<MessageTracing> tracing) {
        return new InboxDispatcher(handlers, jdbc, new TransactionTemplate(transactionManager), json,
                properties.consumer(), meters.getIfAvailable(), tracing.getIfAvailable(() -> MessageTracing.NONE));
    }

    @Bean
    @ConditionalOnBean({InboxDispatcher.class, ConnectionFactory.class})
    SimpleMessageListenerContainer inboxListenerContainer(ConnectionFactory connectionFactory,
                                                          InboxDispatcher dispatcher, InboxProperties properties) {
        SimpleMessageListenerContainer container = new SimpleMessageListenerContainer(connectionFactory);
        container.setQueueNames(properties.queues().toArray(String[]::new));
        container.setAcknowledgeMode(AcknowledgeMode.MANUAL);
        container.setDefaultRequeueRejected(false);
        container.setConcurrentConsumers(properties.concurrency());
        container.setPrefetchCount(properties.prefetch());
        container.setMissingQueuesFatal(true);
        container.setMessageListener(dispatcher);
        container.setAutoStartup(properties.listenerEnabled());
        return container;
    }
}
