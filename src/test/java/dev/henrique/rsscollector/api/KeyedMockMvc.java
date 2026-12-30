package dev.henrique.rsscollector.api;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.webmvc.test.autoconfigure.MockMvcBuilderCustomizer;
import org.springframework.stereotype.Component;
import org.springframework.test.web.servlet.setup.ConfigurableMockMvcBuilder;

/** Manda a chave de teste em todo pedido do MockMvc; a recusa sem chave é testada à parte. */
@Component
class KeyedMockMvc implements MockMvcBuilderCustomizer {
    private final String key;

    KeyedMockMvc(@Value("${test.internal-api.key}") String key) {
        this.key = key;
    }

    @Override
    public void customize(ConfigurableMockMvcBuilder<?> builder) {
        builder.defaultRequest(get("/").header("X-API-Key", key));
    }
}
