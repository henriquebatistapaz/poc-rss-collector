package dev.henrique.rsscollector.api;

import io.swagger.v3.oas.models.Components;
import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.info.Info;
import io.swagger.v3.oas.models.responses.ApiResponse;
import io.swagger.v3.oas.models.security.SecurityRequirement;
import io.swagger.v3.oas.models.security.SecurityScheme;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.util.Map;
import org.springdoc.core.customizers.OpenApiCustomizer;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;

/** Liga o porteiro da API interna e descreve o acesso no Swagger. */
@Configuration
public class InternalApiConfiguration {
    private static final int MAX_REQUESTS_PER_MINUTE = 120;
    private static final long MAX_BODY_BYTES = 100_000;
    private static final Map<String, String> GUARD_RESPONSES = Map.of(
            "401", "Chave ausente, inválida ou vencida",
            "403", "Chave só de leitura",
            "413", "Corpo acima de 100 mil bytes ou sem Content-Length",
            "429", "Mais de 120 pedidos por minuto");

    @Bean
    FilterRegistrationBean<InternalApiGuard> internalApiGuard(@Value("${internal-api.credential:}") String credential)
            throws NoSuchAlgorithmException {
        var registration = new FilterRegistrationBean<>(
                new InternalApiGuard(credential, MAX_REQUESTS_PER_MINUTE, MAX_BODY_BYTES, Clock.systemUTC()));
        registration.setOrder(Ordered.HIGHEST_PRECEDENCE);
        return registration;
    }

    @Bean
    OpenAPI internalOpenApi() {
        return new OpenAPI()
                .info(new Info().title("poc-rss-collector").version("v1").description("API interna. Todo pedido exige a chave."))
                .components(new Components()
                        .addSecuritySchemes("bearerAuth",
                                new SecurityScheme().type(SecurityScheme.Type.HTTP).scheme("bearer"))
                        .addSecuritySchemes("apiKey", new SecurityScheme().type(SecurityScheme.Type.APIKEY)
                                .in(SecurityScheme.In.HEADER).name("X-API-Key")))
                .addSecurityItem(new SecurityRequirement().addList("bearerAuth"))
                .addSecurityItem(new SecurityRequirement().addList("apiKey"));
    }

    @Bean
    OpenApiCustomizer guardResponses() {
        return api -> api.getPaths().values().stream()
                .flatMap(path -> path.readOperations().stream())
                .forEach(operation -> GUARD_RESPONSES.forEach((status, description) ->
                        operation.getResponses().putIfAbsent(status, new ApiResponse().description(description))));
    }
}
