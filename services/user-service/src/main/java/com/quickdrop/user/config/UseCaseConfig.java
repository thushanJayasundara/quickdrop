package com.quickdrop.user.config;

import com.quickdrop.user.application.port.in.ManageProfileUseCase;
import com.quickdrop.user.application.port.out.ProfileRepository;
import com.quickdrop.user.application.service.ProfileService;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;

/** Wires the framework-free application core into Spring. */
@Configuration
class UseCaseConfig {

    @Bean
    Clock clock() {
        return Clock.systemUTC();
    }

    @Bean
    ManageProfileUseCase manageProfileUseCase(ProfileRepository repository, Clock clock,
                                              PlatformTransactionManager transactionManager) {
        return new TransactionalManageProfileUseCase(
                new ProfileService(repository, clock), new TransactionTemplate(transactionManager));
    }
}
