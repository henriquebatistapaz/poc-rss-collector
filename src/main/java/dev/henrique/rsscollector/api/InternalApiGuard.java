package dev.henrique.rsscollector.api;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.DateTimeException;
import java.time.LocalDate;
import java.util.Base64;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Porteiro da API interna: nada responde sem a chave, exceto a verificação de saúde.
 *
 * <p>O servidor guarda só {@code <sha256 da chave>:<AAAA-MM-DD>:<total|leitura>}. Credencial ausente,
 * malformada ou vencida fecha a API. A chave vai em {@code Authorization: Bearer} ou {@code X-API-Key};
 * no navegador, em consultas, também vale como senha do aviso de login (Basic), nunca para gravar.
 */
public final class InternalApiGuard extends OncePerRequestFilter {
    private static final Pattern CREDENTIAL =
            Pattern.compile("([0-9a-f]{64}):(\\d{4}-\\d{2}-\\d{2}):(total|leitura)");
    private static final Set<String> HEALTH_PATHS =
            Set.of("/actuator/health", "/actuator/health/liveness", "/actuator/health/readiness");
    private static final Set<String> READ_METHODS = Set.of("GET", "HEAD");
    private static final long MINUTE_MILLIS = 60_000;
    private static final int MIN_KEY_LENGTH = 32;

    private final MessageDigest sha256;
    private final Credential credential;
    private final int maxRequestsPerMinute;
    private final long maxBodyBytes;
    private final Clock clock;
    private final Map<String, Integer> hits = new HashMap<>();
    private long currentMinute;

    public InternalApiGuard(String credential, int maxRequestsPerMinute, long maxBodyBytes, Clock clock)
            throws NoSuchAlgorithmException {
        this.sha256 = MessageDigest.getInstance("SHA-256");
        this.credential = Credential.parse(credential);
        this.maxRequestsPerMinute = maxRequestsPerMinute;
        this.maxBodyBytes = maxBodyBytes;
        this.clock = clock;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return HEALTH_PATHS.contains(request.getRequestURI());
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        response.setHeader("Cache-Control", "no-store");
        response.setHeader("X-Content-Type-Options", "nosniff");
        response.setHeader("X-Frame-Options", "DENY");
        response.setHeader("Referrer-Policy", "no-referrer");
        response.setHeader("Content-Security-Policy", "frame-ancestors 'none'; object-src 'none'; base-uri 'self'");
        try {
            Rejection rejection = evaluate(request);
            if (rejection == null) {
                chain.doFilter(request, response);
            } else {
                rejection.write(response);
            }
        } finally {
            // Sem corpo, filtros da consulta nem chave: só o necessário para auditar o uso.
            logger.info("api-interna metodo=" + request.getMethod() + " rota=" + request.getRequestURI()
                    + " status=" + response.getStatus() + " ip=" + request.getRemoteAddr());
        }
    }

    private Rejection evaluate(HttpServletRequest request) {
        if (exceedsRate(request.getRemoteAddr())) return Rejection.TOO_MANY_REQUESTS;
        boolean read = READ_METHODS.contains(request.getMethod());
        if (!accepts(suppliedKey(request, read))) return Rejection.UNAUTHORIZED;
        if (!read && credential.readOnly()) return Rejection.READ_ONLY_KEY;
        return exceedsBody(request) ? Rejection.BODY_TOO_LARGE : null;
    }

    private boolean accepts(String key) {
        return credential != null && key.length() >= MIN_KEY_LENGTH
                && MessageDigest.isEqual(credential.fingerprint(), fingerprint(key))
                && !LocalDate.now(clock).isAfter(credential.validUntil());
    }

    /** Conta antes de conferir a chave, para também segurar tentativa de adivinhação. */
    private synchronized boolean exceedsRate(String address) {
        long minute = clock.millis() / MINUTE_MILLIS;
        if (minute != currentMinute) {
            hits.clear();
            currentMinute = minute;
        }
        return hits.merge(address, 1, Integer::sum) > maxRequestsPerMinute;
    }

    /** Corpo sem tamanho declarado (chunked) é recusado, porque não dá para limitar antes de ler. */
    private boolean exceedsBody(HttpServletRequest request) {
        return request.getContentLengthLong() > maxBodyBytes || request.getHeader("Transfer-Encoding") != null;
    }

    private static String suppliedKey(HttpServletRequest request, boolean read) {
        String apiKey = request.getHeader("X-API-Key");
        if (apiKey != null) return apiKey;
        String authorization = request.getHeader("Authorization");
        if (authorization == null) return "";
        if (authorization.startsWith("Bearer ")) return authorization.substring("Bearer ".length());
        // O navegador reenvia o Basic sozinho: não vale para gravar nem em pedido disparado por outro site.
        boolean browserRead = read && !"cross-site".equals(request.getHeader("Sec-Fetch-Site"));
        return browserRead && authorization.startsWith("Basic ")
                ? basicPassword(authorization.substring("Basic ".length())) : "";
    }

    private static String basicPassword(String encoded) {
        try {
            String pair = new String(Base64.getDecoder().decode(encoded), StandardCharsets.UTF_8);
            return pair.substring(pair.indexOf(':') + 1);
        } catch (IllegalArgumentException invalid) {
            return "";
        }
    }

    private synchronized byte[] fingerprint(String key) {
        return sha256.digest(key.getBytes(StandardCharsets.UTF_8));
    }

    private record Credential(byte[] fingerprint, LocalDate validUntil, boolean readOnly) {
        private static Credential parse(String text) {
            Matcher matcher = CREDENTIAL.matcher(text.trim());
            if (!matcher.matches()) return null;
            try {
                return new Credential(HexFormat.of().parseHex(matcher.group(1)), LocalDate.parse(matcher.group(2)),
                        "leitura".equals(matcher.group(3)));
            } catch (DateTimeException invalidDate) {
                return null;
            }
        }
    }

    private enum Rejection {
        UNAUTHORIZED(401, "Chave ausente, inválida ou vencida.", "WWW-Authenticate",
                "Basic realm=\"API interna\", charset=\"UTF-8\""),
        READ_ONLY_KEY(403, "Esta chave é só de leitura.", "Allow", "GET, HEAD"),
        BODY_TOO_LARGE(413, "Corpo grande demais ou sem Content-Length.", "Connection", "close"),
        TOO_MANY_REQUESTS(429, "Muitos pedidos seguidos. Espere um minuto.", "Retry-After", "60");

        private final int status;
        private final String message;
        private final String header;
        private final String headerValue;

        Rejection(int status, String message, String header, String headerValue) {
            this.status = status;
            this.message = message;
            this.header = header;
            this.headerValue = headerValue;
        }

        private void write(HttpServletResponse response) throws IOException {
            response.setStatus(status);
            response.setHeader(header, headerValue);
            response.setContentType("application/json");
            response.setCharacterEncoding("UTF-8");
            response.getWriter().write("{\"error\":\"" + message + "\"}");
        }
    }
}
