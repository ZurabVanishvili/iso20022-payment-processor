package dev.payments.iso20022;

import java.time.Clock;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;
import org.springframework.context.annotation.Bean;
import org.springframework.scheduling.annotation.EnableScheduling;

@SpringBootApplication
@ConfigurationPropertiesScan
@EnableScheduling
public class PaymentProcessorApplication {

    public static void main(String[] args) {
        SpringApplication.run(PaymentProcessorApplication.class, args);
    }

    /**
     * The application clock, injected so tests can pin it. Used only for stamps, never decisions:
     * everything a decision depends on ({@code received_at}, {@code next_attempt_at},
     * {@code occurred_at}) comes from the database, so instances cannot disagree about what is due.
     */
    @Bean
    Clock clock() {
        return Clock.systemUTC();
    }
}
