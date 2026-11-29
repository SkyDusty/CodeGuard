package io.codeguard;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

@SpringBootApplication
public class CodeGuardApplication {
    public static void main(String[] args) {
        var context = SpringApplication.run(CodeGuardApplication.class, args);
        if (context.getEnvironment().getProperty("CODEGUARD_M4_ENABLED", Boolean.class, false)) {
            System.exit(SpringApplication.exit(context));
        }
    }
}
