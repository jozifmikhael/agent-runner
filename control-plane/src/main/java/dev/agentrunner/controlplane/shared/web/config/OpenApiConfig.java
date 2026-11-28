package dev.agentrunner.controlplane.shared.web.config;

import java.util.Arrays;
import java.util.List;

import org.springdoc.core.customizers.OpenApiCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import dev.agentrunner.controlplane.shared.web.model.ProblemType;
import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.info.Info;
import io.swagger.v3.oas.models.media.Schema;
import io.swagger.v3.oas.models.servers.Server;

@Configuration
public class OpenApiConfig {

    private static final String API_TITLE = "agent-runner control plane";
    private static final String API_VERSION = "v1";
    // The generated default is the request's own URL, host and port included, which would make
    // the committed openapi.json differ on every run and machine.
    private static final String RELATIVE_SERVER_URL = "/";

    // The slugs are listed from ProblemType, so the document can never drift from what the
    // handlers send.
    @Bean
    @SuppressWarnings("unchecked")
    public OpenApiCustomizer problemTypeEnumCustomizer() {
        return (openApi) -> {
            var problem = openApi.getComponents().getSchemas().get("ProblemResponse");
            var slugs = Arrays.stream(ProblemType.values())
                    .map((type) -> (Object) type.uri().toString())
                    .toList();
            var typeSchema = (Schema<Object>) problem.getProperties().get("type");
            typeSchema.setEnum(slugs);
        };
    }

    @Bean
    public OpenAPI openApi() {
        return new OpenAPI()
                .info(new Info().title(API_TITLE).version(API_VERSION))
                .servers(List.of(new Server().url(RELATIVE_SERVER_URL)));
    }
}
