package com.bankrun.ledger.internal;

import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.SQLErrorCodeSQLExceptionTranslator;

/**
 * Installs {@link LockFailureSqlExceptionTranslator} on Boot's JdbcTemplate (the one JdbcClient wraps), so every
 * statement that can wait on a lock (FOR UPDATE, inserts waiting on a unique index) maps lock timeouts and
 * deadlocks to PessimisticLockingFailureException subtypes. Boot's auto-configuration is untouched.
 */
@Configuration(proxyBeanMethods = false)
class LedgerJdbcConfiguration {

    @Bean
    static BeanPostProcessor lockFailureTranslatorInstaller() {
        return new BeanPostProcessor() {
            @Override
            public Object postProcessAfterInitialization(Object bean, String beanName) {
                if (bean instanceof JdbcTemplate template && template.getDataSource() != null) {
                    template.setExceptionTranslator(new LockFailureSqlExceptionTranslator(
                            new SQLErrorCodeSQLExceptionTranslator(template.getDataSource())));
                }
                return bean;
            }
        };
    }
}
