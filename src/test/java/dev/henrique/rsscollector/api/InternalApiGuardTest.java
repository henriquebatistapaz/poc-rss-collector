package dev.henrique.rsscollector.api;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.HexFormat;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

class InternalApiGuardTest {
    private static final String KEY = "chave-de-teste-sem-valor-fora-daqui";
    private final AtomicReference<Instant> now = new AtomicReference<>(Instant.parse("2026-12-30T12:00:00Z"));
    private final Clock clock = new Clock() {
        @Override public ZoneOffset getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return this; }
        @Override public Instant instant() { return now.get(); }
    };

    @Test
    void acceptsTheKeyInEitherHeader() throws Exception {
        assertThat(call(guard("2026-12-31:total"), bearer("POST", KEY)).getStatus()).isEqualTo(200);
        var request = request("DELETE");
        request.addHeader("X-API-Key", KEY);
        assertThat(call(guard("2026-12-31:total"), request).getStatus()).isEqualTo(200);
    }

    @Test
    void refusesMissingWrongAndUnknownSchemes() throws Exception {
        var refused = call(guard("2026-12-31:total"), request("GET"));
        assertThat(refused.getStatus()).isEqualTo(401);
        assertThat(refused.getHeader("WWW-Authenticate")).startsWith("Basic");
        assertThat(refused.getContentAsString()).contains("Chave ausente").doesNotContain(KEY);
        assertThat(refused.getHeader("Cache-Control")).isEqualTo("no-store");
        assertThat(call(guard("2026-12-31:total"), bearer("GET", KEY + "x")).getStatus()).isEqualTo(401);
        assertThat(call(guard("2026-12-31:total"), authorization("GET", "Digest " + KEY)).getStatus()).isEqualTo(401);
    }

    @Test
    void browserPasswordOnlyReadsAndNeverFromAnotherSite() throws Exception {
        assertThat(call(guard("2026-12-31:total"), basic("GET", "postman:" + KEY)).getStatus()).isEqualTo(200);
        assertThat(call(guard("2026-12-31:total"), basic("POST", "postman:" + KEY)).getStatus()).isEqualTo(401);
        var crossSite = basic("GET", "postman:" + KEY);
        crossSite.addHeader("Sec-Fetch-Site", "cross-site");
        assertThat(call(guard("2026-12-31:total"), crossSite).getStatus()).isEqualTo(401);
        assertThat(call(guard("2026-12-31:total"), authorization("GET", "Basic %%%")).getStatus()).isEqualTo(401);
    }

    @Test
    void readOnlyKeyCannotWrite() throws Exception {
        assertThat(call(guard("2026-12-31:leitura"), bearer("GET", KEY)).getStatus()).isEqualTo(200);
        assertThat(call(guard("2026-12-31:leitura"), bearer("POST", KEY)).getStatus()).isEqualTo(403);
    }

    @Test
    void keyWorksUntilTheEndOfItsLastDay() throws Exception {
        var guard = guard("2026-12-30:total");
        assertThat(call(guard, bearer("GET", KEY)).getStatus()).isEqualTo(200);
        now.set(Instant.parse("2026-12-31T00:00:00Z"));
        assertThat(call(guard, bearer("GET", KEY)).getStatus()).isEqualTo(401);
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "sem-formato", "HASH:2026-99-99:total", "HASH:2026-12-31:admin"})
    void missingOrMalformedCredentialClosesTheApi(String credential) throws Exception {
        var guard = new InternalApiGuard(credential.replace("HASH", fingerprint(KEY)), 10, 100, clock);
        assertThat(call(guard, bearer("GET", KEY)).getStatus()).isEqualTo(401);
        assertThat(call(guard, bearer("GET", "")).getStatus()).isEqualTo(401);
    }

    @Test
    void shortKeyIsNeverAccepted() throws Exception {
        var guard = new InternalApiGuard(fingerprint("curta") + ":2026-12-31:total", 10, 100, clock);
        assertThat(call(guard, bearer("GET", "curta")).getStatus()).isEqualTo(401);
    }

    @Test
    void limitsRequestsPerAddressAndReopensNextMinute() throws Exception {
        var guard = new InternalApiGuard(fingerprint(KEY) + ":2026-12-31:total", 2, 100, clock);
        call(guard, bearer("GET", "chute"));
        call(guard, bearer("GET", "chute"));
        var blocked = call(guard, bearer("GET", KEY));
        assertThat(blocked.getStatus()).isEqualTo(429);
        assertThat(blocked.getHeader("Retry-After")).isEqualTo("60");
        var other = bearer("GET", KEY);
        other.setRemoteAddr("10.0.0.9");
        assertThat(call(guard, other).getStatus()).isEqualTo(200);
        now.set(now.get().plusSeconds(60));
        assertThat(call(guard, bearer("GET", KEY)).getStatus()).isEqualTo(200);
    }

    @Test
    void refusesLargeOrUndeclaredBodies() throws Exception {
        var large = bearer("POST", KEY);
        large.setContent(new byte[101]);
        assertThat(call(guard("2026-12-31:total"), large).getStatus()).isEqualTo(413);
        var chunked = bearer("POST", KEY);
        chunked.addHeader("Transfer-Encoding", "chunked");
        assertThat(call(guard("2026-12-31:total"), chunked).getStatus()).isEqualTo(413);
    }

    @Test
    void onlyExactHealthPathsAreOpen() throws Exception {
        for (String path : new String[] {"/actuator/health", "/actuator/health/liveness"}) {
            var health = request("GET");
            health.setRequestURI(path);
            assertThat(call(guard("2026-12-31:total"), health).getStatus()).isEqualTo(200);
        }
        for (String path : new String[] {"/actuator/health/../env", "/actuator/health;x", "//actuator/health", "/v3/api-docs"}) {
            var request = request("GET");
            request.setRequestURI(path);
            assertThat(call(guard("2026-12-31:total"), request).getStatus()).isEqualTo(401);
        }
    }

    private InternalApiGuard guard(String suffix) throws Exception {
        return new InternalApiGuard(fingerprint(KEY) + ":" + suffix, 10, 100, clock);
    }

    private static String fingerprint(String key) throws Exception {
        return HexFormat.of().formatHex(
                MessageDigest.getInstance("SHA-256").digest(key.getBytes(StandardCharsets.UTF_8)));
    }

    private static MockHttpServletRequest request(String method) {
        return new MockHttpServletRequest(method, "/v1/teste");
    }

    private static MockHttpServletRequest authorization(String method, String value) {
        var request = request(method);
        request.addHeader("Authorization", value);
        return request;
    }

    private static MockHttpServletRequest bearer(String method, String key) {
        return authorization(method, "Bearer " + key);
    }

    private static MockHttpServletRequest basic(String method, String pair) {
        return authorization(method, "Basic " + Base64.getEncoder().encodeToString(pair.getBytes(StandardCharsets.UTF_8)));
    }

    private static MockHttpServletResponse call(InternalApiGuard guard, MockHttpServletRequest request) throws Exception {
        var response = new MockHttpServletResponse();
        guard.doFilter(request, response, new MockFilterChain());
        return response;
    }
}
