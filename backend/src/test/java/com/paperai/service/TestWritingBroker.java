package com.paperai.service;

import org.springframework.amqp.rabbit.annotation.EnableRabbit;
import org.springframework.amqp.rabbit.config.SimpleRabbitListenerContainerFactory;
import org.springframework.amqp.rabbit.connection.CachingConnectionFactory;
import org.springframework.amqp.rabbit.core.RabbitAdmin;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.amqp.support.converter.MessageConverter;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.transaction.annotation.EnableTransactionManagement;

/** Bind exclusively to the disposable broker created by the recovery workflow. */
@TestConfiguration(proxyBeanMethods = false)
@EnableRabbit
@EnableTransactionManagement
class TestWritingBroker {
    @Bean
    CachingConnectionFactory connectionFactory() {
        var factory = new CachingConnectionFactory("127.0.0.1", Integer.parseInt(System.getenv("TEST_RABBIT_PORT")));
        factory.setVirtualHost("ci_write");
        factory.setUsername("ci_user");
        factory.setPassword("ci_ephemeral");
        return factory;
    }

    @Bean
    RabbitAdmin rabbitAdmin(CachingConnectionFactory connection) {
        return new RabbitAdmin(connection);
    }

    @Bean
    RabbitTemplate rabbitTemplate(CachingConnectionFactory connection, MessageConverter converter) {
        var template = new RabbitTemplate(connection);
        template.setMessageConverter(converter);
        return template;
    }

    @Bean
    SimpleRabbitListenerContainerFactory rabbitListenerContainerFactory(
            CachingConnectionFactory connection, MessageConverter converter) {
        var factory = new SimpleRabbitListenerContainerFactory();
        factory.setConnectionFactory(connection);
        factory.setMessageConverter(converter);
        factory.setAutoStartup(false);
        return factory;
    }
}
