package ai.spendguard;

import ai.spendguard.shared.config.SpendGuardProperties;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;

@SpringBootApplication
@EnableConfigurationProperties(SpendGuardProperties.class)
public class SpendGuardApplication {

    public static void main(String[] args) {
        SpringApplication.run(SpendGuardApplication.class, args);
    }
}
