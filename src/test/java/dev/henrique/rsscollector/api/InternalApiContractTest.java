package dev.henrique.rsscollector.api;

import static org.assertj.core.api.Assertions.assertThat;

import com.jayway.jsonpath.JsonPath;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;

/** Servidor real: tudo fechado sem chave, Swagger no ar com chave e coleção do Postman em dia. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class InternalApiContractTest {
    private static final Path COLLECTION = Path.of("postman/poc-rss-collector.postman_collection.json");
    @Value("${local.server.port}") int port;
    @Value("${test.internal-api.key}") String key;
    private final HttpClient client = HttpClient.newHttpClient();

    @Test
    void nothingAnswersWithoutTheKey() throws Exception {
        for (String path : List.of("/", "/v3/api-docs", "/swagger-ui/index.html", "/nao-existe")) {
            assertThat(get(path, null).statusCode()).as(path).isEqualTo(401);
        }
    }

    @Test
    void swaggerOpensWithTheKey() throws Exception {
        assertThat(get("/swagger-ui/index.html", key).body()).contains("swagger-ui");
        assertThat(get("/v3/api-docs/swagger-config", key).statusCode()).isEqualTo(200);
    }

    @Test
    void postmanCollectionCoversExactlyTheOpenApiOperations() throws Exception {
        String document = get("/v3/api-docs", key).body();
        Files.writeString(Path.of("target/openapi.json"), document);
        Map<String, Map<String, Object>> paths = JsonPath.read(document, "$.paths");
        var documented = new TreeSet<String>();
        paths.forEach((path, operations) -> operations.keySet()
                .forEach(method -> documented.add(method.toUpperCase() + " " + path)));

        assertThat(documented).isNotEmpty();
        List<String> requests = JsonPath.read(Files.readString(COLLECTION), "$.item[*].name");
        assertThat(new TreeSet<>(requests)).isEqualTo(documented);
        List<String> documentedStatuses = JsonPath.read(document, "$.paths.*.*.responses['401'].description");
        assertThat(documentedStatuses).hasSize(documented.size());
    }

    private HttpResponse<String> get(String path, String bearer) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path));
        if (bearer != null) request.header("Authorization", "Bearer " + bearer);
        return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }
}
