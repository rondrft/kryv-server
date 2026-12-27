package kryv.server;

import java.time.Clock;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;
import org.springframework.boot.flyway.autoconfigure.FlywayMigrationStrategy;
import org.springframework.boot.task.SimpleAsyncTaskSchedulerCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.scheduling.annotation.EnableScheduling;

@SpringBootApplication
@ConfigurationPropertiesScan
@EnableScheduling
public class KryvServer {
    public static void main(String[] args) {
        SpringApplication.run(KryvServer.class, args);
    }

    /** The usual one writes the whole error, which can have values of a row. The task runs again later. */
    @Bean
    SimpleAsyncTaskSchedulerCustomizer taskErrors() {
        return scheduler -> scheduler.setErrorHandler(error -> LoggerFactory.getLogger(KryvServer.class)
                .error("A scheduled task failed: {}", error.getClass().getName()));
    }

    /** Behind a proxy, everybody would have its address, so one person could use up the limits of all. */
    @Bean
    ApplicationRunner proxyWarning(Settings settings, @Value("${server.forward-headers-strategy}") String strategy) {
        return arguments -> {
            if ("https".equals(settings.publicUrl().getScheme()) && "none".equals(strategy)) {
                LoggerFactory.getLogger(KryvServer.class)
                        .warn("Every request will seem to come from the proxy: set KRYV_FORWARD_HEADERS=native");
            }
        };
    }

    /**
     * Changes the tables when the server starts, or only checks that they are the ones of this version, for
     * an installation whose server may not change them. A failure stops the start before any request.
     */
    @Bean
    FlywayMigrationStrategy migrations(@Value("${KRYV_MIGRATE:auto}") String mode) {
        return flyway -> {
            // With anything else it is better not to start than to change tables that somebody wanted to keep.
            switch (mode.strip()) {
                case "auto" -> flyway.migrate();
                case "check" -> flyway.validate();
                default -> throw new IllegalStateException("KRYV_MIGRATE has to be auto or check");
            }
        };
    }

    @Bean
    Clock clock() {
        return Clock.systemUTC();
    }
}
