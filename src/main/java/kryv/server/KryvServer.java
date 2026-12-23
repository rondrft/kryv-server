package kryv.server;

import java.time.Clock;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;
import org.springframework.context.annotation.Bean;
import org.springframework.scheduling.annotation.EnableScheduling;

@SpringBootApplication
@ConfigurationPropertiesScan
@EnableScheduling
public class KryvServer {
    public static void main(String[] args) {
        SpringApplication.run(KryvServer.class, args);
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

    @Bean
    Clock clock() {
        return Clock.systemUTC();
    }
}
