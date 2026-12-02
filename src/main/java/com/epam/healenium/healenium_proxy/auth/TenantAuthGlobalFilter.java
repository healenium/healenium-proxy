package com.epam.healenium.healenium_proxy.auth;

import lombok.extern.slf4j.Slf4j;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.cloud.gateway.filter.GlobalFilter;
import org.springframework.core.Ordered;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

/**
 * Pro-mode gateway for CI/CD traffic (spec 004, Requirement 5). Only the SDK endpoints in
 * {@link SdkEndpoints} are forwarded, and only with a valid {@code X-Api-Key}, which is validated by
 * hlm-iam. Every other backend, AI, IAM or proxy-management path answers 404. The dashboard no longer
 * reaches this proxy, so there is no bearer-token path here.
 *
 * <p>Community mode (auth disabled) passes every request through unchanged.
 * WebDriver paths are not backend data paths and pass through in both modes.
 */
@Slf4j
@Component
public class TenantAuthGlobalFilter implements GlobalFilter, Ordered {

    public static final String TENANT_HEADER = "Healenium-Tenant-Id";
    public static final String KEY_ID_HEADER = "Healenium-Key-Id";
    public static final String API_KEY_HEADER = "X-Api-Key";

    private final IamAuthClient iamAuthClient;
    private final HealeniumAuthProperties properties;

    public TenantAuthGlobalFilter(IamAuthClient iamAuthClient, HealeniumAuthProperties properties) {
        this.iamAuthClient = iamAuthClient;
        this.properties = properties;
    }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, GatewayFilterChain chain) {
        if (!properties.getAuth().isEnabled()) {
            return chain.filter(exchange);
        }

        String path = normalizePath(exchange.getRequest().getURI().getPath());

        if (isAmbiguousPath(path)) {
            log.warn("Refused a Healenium path with path parameters or dot segments: {}", path);
            return reject(exchange, HttpStatus.NOT_FOUND);
        }
        if (isNotServedHere(path)) {
            log.debug("Not served on the CI/CD port: {}", path);
            return reject(exchange, HttpStatus.NOT_FOUND);
        }
        if (!isBackendDataPath(path)) {
            return chain.filter(exchange);
        }
        if (!SdkEndpoints.isAllowed(exchange.getRequest().getMethod(), path)) {
            log.debug("Not an SDK endpoint: {} {}", exchange.getRequest().getMethod(), path);
            return reject(exchange, HttpStatus.NOT_FOUND);
        }

        String apiKey = exchange.getRequest().getHeaders().getFirst(API_KEY_HEADER);
        if (!StringUtils.hasText(apiKey)) {
            log.warn("Missing X-Api-Key for {}", path);
            return reject(exchange, HttpStatus.UNAUTHORIZED);
        }
        return iamAuthClient.validateApiKeyDetails(apiKey.trim())
                .flatMap(auth -> forwardWithTenant(exchange, chain, auth).then(Mono.just(true)))
                .switchIfEmpty(Mono.defer(() -> {
                    log.warn("Invalid X-Api-Key for {}", path);
                    return reject(exchange, HttpStatus.UNAUTHORIZED).then(Mono.just(false));
                }))
                .then();
    }

    private Mono<Void> forwardWithTenant(ServerWebExchange exchange, GatewayFilterChain chain,
                                         IamAuthClient.CachedAuthResult auth) {
        ServerHttpRequest mutatedRequest = exchange.getRequest().mutate()
                .headers(headers -> {
                    headers.remove(HttpHeaders.AUTHORIZATION);
                    headers.remove(API_KEY_HEADER);
                    headers.remove(HttpHeaders.COOKIE);
                    headers.remove("X-Tenant-Id");
                    headers.remove(KEY_ID_HEADER);
                    headers.set(TENANT_HEADER, auth.tenantId().toString());
                    if (auth.keyId() != null) {
                        headers.set(KEY_ID_HEADER, auth.keyId().toString());
                    }
                })
                .build();
        return chain.filter(exchange.mutate().request(mutatedRequest).build());
    }

    private static Mono<Void> reject(ServerWebExchange exchange, HttpStatus status) {
        exchange.getResponse().setStatusCode(status);
        return exchange.getResponse().setComplete();
    }

    /**
     * A path that the gateway route and this filter would read differently. The route ignores path
     * parameters ({@code /healenium;x=1/a} matches {@code /healenium/**}), so a request like that would
     * reach the backend while the checks above see a path that is not a backend path and let it pass with
     * no key and with the caller's own {@code Healenium-Tenant-Id}. Dot segments could climb out of the
     * one path with a variable segment in {@link SdkEndpoints}. Both are refused when, read without the
     * parameters, the path is a Healenium path. Other paths (WebDriver) are not touched.
     */
    static boolean isAmbiguousPath(String path) {
        String withoutParameters = withoutPathParameters(path);
        if (!isBackendDataPath(withoutParameters) && !isNotServedHere(withoutParameters)) {
            return false;
        }
        if (!withoutParameters.equals(path)) {
            return true;
        }
        for (String segment : path.split("/", -1)) {
            if (segment.equals(".") || segment.equals("..")) {
                return true;
            }
        }
        return false;
    }

    private static String withoutPathParameters(String path) {
        String[] segments = path.split("/", -1);
        for (int i = 0; i < segments.length; i++) {
            int semicolon = segments[i].indexOf(';');
            if (semicolon >= 0) {
                segments[i] = segments[i].substring(0, semicolon);
            }
        }
        return String.join("/", segments);
    }

    /** IAM paths moved to hlm-iam, and proxy management paths that have no controller here. */
    static boolean isNotServedHere(String path) {
        return path.equals("/healenium-iam") || path.startsWith("/healenium-iam/")
                || path.equals("/healenium-proxy") || path.startsWith("/healenium-proxy/")
                || path.equals("/actuator") || path.startsWith("/actuator/");
    }

    static boolean isBackendDataPath(String path) {
        return path.startsWith("/healenium/")
                || path.equals("/healenium")
                || path.startsWith("/healenium-ai/")
                || path.equals("/healenium-ai")
                || path.startsWith("/screenshots/")
                || path.equals("/screenshots");
    }

    private static String normalizePath(String path) {
        if (path == null) {
            return "";
        }
        return (path.length() > 1 && path.endsWith("/")) ? path.substring(0, path.length() - 1) : path;
    }

    @Override
    public int getOrder() {
        return -10;
    }
}
