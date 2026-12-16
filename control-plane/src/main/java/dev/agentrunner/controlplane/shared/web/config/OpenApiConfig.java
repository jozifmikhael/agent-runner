package dev.agentrunner.controlplane.shared.web.config;

import java.util.Arrays;
import java.util.List;

import org.springdoc.core.customizers.OpenApiCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import dev.agentrunner.controlplane.shared.web.model.ProblemType;
import io.swagger.v3.oas.models.Components;
import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.info.Info;
import io.swagger.v3.oas.models.media.Content;
import io.swagger.v3.oas.models.media.MediaType;
import io.swagger.v3.oas.models.media.Schema;
import io.swagger.v3.oas.models.responses.ApiResponse;
import io.swagger.v3.oas.models.security.SecurityRequirement;
import io.swagger.v3.oas.models.security.SecurityScheme;
import io.swagger.v3.oas.models.servers.Server;

@Configuration
public class OpenApiConfig {

    private static final String API_TITLE = "agent-runner control plane";
    private static final String API_VERSION = "v1";
    // The generated default is the request's own URL, host and port included, which would make
    // the committed openapi.json differ on every run and machine.
    private static final String RELATIVE_SERVER_URL = "/";
    private static final String BEARER_AUTH = "bearerAuth";
    private static final String PROBLEM_JSON = "application/problem+json";
    private static final String PROBLEM_SCHEMA_REF = "#/components/schemas/ProblemResponse";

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

    // Security answers every operation before the controller runs, so the two responses are added
    // here once instead of annotating each endpoint.
    @Bean
    public OpenApiCustomizer authenticationResponsesCustomizer() {
        return (openApi) -> openApi.getPaths().values().forEach((pathItem) -> pathItem
                .readOperations()
                .forEach((operation) -> operation.getResponses()
                        .addApiResponse("401", problemResponse(ProblemType.UNAUTHENTICATED))
                        .addApiResponse("403", problemResponse(ProblemType.FORBIDDEN))));
    }

    // The size filter answers on any method and path, before the controller runs.
    @Bean
    public OpenApiCustomizer requestLimitResponsesCustomizer() {
        return (openApi) -> openApi.getPaths().values().forEach((pathItem) -> pathItem
                .readOperations()
                .forEach((operation) -> operation.getResponses()
                        .addApiResponse("411", problemResponse(ProblemType.LENGTH_REQUIRED))
                        .addApiResponse("413", problemResponse(ProblemType.PAYLOAD_TOO_LARGE))));
    }

    @Bean
    public OpenAPI openApi() {
        return new OpenAPI()
                .info(new Info().title(API_TITLE).version(API_VERSION))
                .servers(List.of(new Server().url(RELATIVE_SERVER_URL)))
                .components(new Components().addSecuritySchemes(BEARER_AUTH,
                        new SecurityScheme().type(SecurityScheme.Type.HTTP).scheme("bearer")))
                .addSecurityItem(new SecurityRequirement().addList(BEARER_AUTH));
    }

    private static ApiResponse problemResponse(final ProblemType type) {
        var schema = new Schema<>().$ref(PROBLEM_SCHEMA_REF);

        return new ApiResponse()
                .description(slug(type))
                .content(new Content().addMediaType(PROBLEM_JSON, new MediaType().schema(schema)));
    }

    private static String slug(final ProblemType type) {
        var uri = type.uri().toString();

        return uri.substring(uri.lastIndexOf(':') + 1);
    }
}
