package io.codeguard;

import java.nio.file.Path;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.ExitCodeGenerator;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.web.servlet.context.ServletWebServerApplicationContext;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

/** Spring HTTP 已就绪后前台运行一次审查。异步提交与状态机留给 M5。 */
@Component
@ConditionalOnProperty(name = "CODEGUARD_M4_ENABLED", havingValue = "true")
final class M4ReviewCommand implements ApplicationRunner, ExitCodeGenerator {
    private static final Logger LOG = LoggerFactory.getLogger(M4ReviewCommand.class);
    private final M4ReviewTools tools;
    private final Environment env;
    private final ObjectMapper json;
    private final ServletWebServerApplicationContext context;
    private int exitCode = 1;

    M4ReviewCommand(M4ReviewTools tools, Environment env, ObjectMapper json, ServletWebServerApplicationContext context) {
        this.tools = tools;
        this.env = env;
        this.json = json;
        this.context = context;
    }

    @Override
    public void run(ApplicationArguments args) throws Exception {
        Path script = Path.of(env.getProperty("CODEGUARD_RUNTIME_DIR", "agent-runtime"))
                .toAbsolutePath().resolve("dist/full-review-main.js");
        var result = new AgentProcess(json).run(tools.active, script, env.getProperty("CODEGUARD_NODE", "node"),
                context.getWebServer().getPort(), env.getRequiredProperty("CODEGUARD_LOCAL_TOKEN"), tools.maxRequests, tools.maxTools);
        exitCode = result.success() ? 0 : 1;
        LOG.info("m4_review_finished reviewId={} success={} reason={} elapsedMillis={} directory={}",
                tools.active.id(), result.success(), result.reason(), result.elapsedMillis(), tools.active.directory());
    }

    @Override public int getExitCode() { return exitCode; }
}
