package dev.pointsman.gateway.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.pointsman.gateway.identity.ApiKeyAuthFilter;
import dev.pointsman.gateway.identity.IdentityBundle;
import dev.pointsman.gateway.identity.IdentityResolver;
import dev.pointsman.gateway.tenancy.AuthProperties;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import dev.pointsman.gateway.api.ErrorEnvelope;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.web.AuthenticationEntryPoint;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;
import org.springframework.security.web.csrf.CookieCsrfTokenRepository;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.security.web.csrf.CsrfTokenRequestAttributeHandler;
import org.springframework.security.web.csrf.CsrfTokenRequestHandler;
import org.springframework.security.web.csrf.XorCsrfTokenRequestAttributeHandler;
import org.springframework.util.StringUtils;
import org.springframework.web.filter.OncePerRequestFilter;

import java.util.Set;
import java.util.function.Supplier;

@Configuration
@EnableWebSecurity
@EnableMethodSecurity
public class SecurityConfig {

    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(SecurityConfig.class);

    /**
     * True when keyless traffic would run with NO caps at all: {@code require-virtual-key=false} and the
     * {@code default-key} config carries no budget, no rate limits, and no model allow-list. That
     * combination is unlimited unauthenticated access to the providers and must never happen silently.
     */
    static boolean anonymousModeIsUnlimited(boolean requireVirtualKey, AuthProperties.DefaultKey config) {
        if (requireVirtualKey) {
            return false;
        }
        return config == null
                || (config.budgetUsd() == null && config.rateLimitRpm() == null
                        && config.rateLimitTpm() == null
                        && (config.allowedModels() == null || config.allowedModels().isEmpty()));
    }

    /**
     * Chain 1 (control plane, humans): {@code /admin/**} only. Two credentials are accepted —
     * a session cookie minted by {@code POST /admin/auth/login} (the UI), or HTTP Basic (scripts,
     * CI, curl — the pre-P1a surface, unchanged). A data-plane virtual key is NEITHER: a
     * {@code Bearer pointsman_…} header matches no authentication mechanism on this chain and gets
     * 401 — the two auth worlds never cross.
     *
     * <h2>The CSRF asymmetry (asserted by {@code AdminSessionAuthTest})</h2>
     * CSRF protection exists exactly because browsers auto-attach cookies cross-site. So the token
     * check applies precisely to requests that RIDE ON A SESSION ({@link #ridesOnSession}): a
     * mutating request carrying a session id must present the {@code X-XSRF-TOKEN} header matching
     * the {@code XSRF-TOKEN} cookie ({@link CookieCsrfTokenRepository}, readable by the SPA).
     * HTTP Basic requests skip the token check; the data plane ({@code /v1/**}, key-auth, chain 2)
     * keeps CSRF off entirely.
     *
     * <p><b>What that exemption rests on, corrected September 2026 (review finding G11).</b> Until
     * this change the reason given here was "HTTP Basic requests carry no browser-attached
     * credential - nothing to forge". That was false, and Spring Security's own reference manual
     * says so: applications using basic authentication are vulnerable to CSRF. The default entry
     * point sent {@code WWW-Authenticate: Basic} on a 401, so an administrator who opened an
     * {@code /admin} URL directly got the browser's native dialog, and from then on that browser
     * attached the credential automatically within the path scope (RFC 7617 section 2.2) - where
     * SameSite does not apply and {@link #ridesOnSession} does not fire, because a Basic request
     * has no session id.
     *
     * <p>The exemption now rests on facts this configuration ENFORCES rather than a claim about
     * browsers, and there are two of them:
     * <ol>
     *   <li>neither chain challenges - {@link #noChallengeEntryPoint} returns the standard JSON
     *       401 without {@code WWW-Authenticate}, so no browser newly caches a Basic credential;
     *       and</li>
     *   <li>{@link ControlPlaneOriginFilter} refuses a cross-origin mutating control-plane request
     *       whatever it authenticated with, which is the layer that still holds for a credential
     *       cached before this change, a {@code user:pass@host} URL, or credentials set by
     *       script.</li>
     * </ol>
     * Breaking either one re-opens G11. The token check remains the primary defence for session
     * traffic; the origin check is what covers the Basic path.
     */
    @Bean
    @Order(1)
    public SecurityFilterChain adminChain(HttpSecurity http, ObjectMapper objectMapper,
            org.springframework.beans.factory.ObjectProvider<dev.pointsman.gateway.tenancy.AdminSessionState> sessionStates,
            @Value("${pointsman.auth.secure-cookies:false}") boolean secureCookies) throws Exception {
        var csrfCookies = CookieCsrfTokenRepository.withHttpOnlyFalse();
        csrfCookies.setCookieCustomizer(cookie -> {
            cookie.sameSite("Strict");
            if (secureCookies) cookie.secure(true);
        });
        http
            .securityMatcher("/admin/**")
            .addFilterAfter(new AdminSessionFreshnessFilter(sessionStates, objectMapper),
                    org.springframework.security.web.header.HeaderWriterFilter.class)
            .csrf(csrf -> csrf
                .csrfTokenRepository(csrfCookies)
                .csrfTokenRequestHandler(new SpaCsrfTokenRequestHandler())
                .requireCsrfProtectionMatcher(SecurityConfig::ridesOnSession))
            // IF_REQUIRED: only the login endpoint creates a session; Basic requests stay sessionless.
            // The cookie itself is HttpOnly + SameSite=Strict (server.servlet.session.cookie.*).
            .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.IF_REQUIRED))
            .httpBasic(basic -> basic.authenticationEntryPoint(noChallengeEntryPoint(objectMapper)))
            // G11: every mutating /admin/** request passes the cross-origin gate, whatever it
            // authenticated with. Before the CSRF filter so a forged request is refused for the
            // honest reason rather than for a missing token it was never going to carry.
            .addFilterBefore(new ControlPlaneOriginFilter(objectMapper, request -> true),
                    org.springframework.security.web.csrf.CsrfFilter.class)
            // 403s (CSRF + authorization) are WRITTEN DIRECTLY as the standard JSON envelope —
            // never via sendError: the servlet ERROR dispatch would re-enter the filter chain at
            // /error, which belongs to chain 2 (session-blind), and the anonymous 401 there would
            // overwrite the 403 (found by AdminSessionAuthTest's CSRF assertion).
            .exceptionHandling(ex -> ex.accessDeniedHandler((request, response, denied) -> {
                response.setStatus(org.springframework.http.HttpStatus.FORBIDDEN.value());
                response.setContentType(org.springframework.http.MediaType.APPLICATION_JSON_VALUE);
                objectMapper.writeValue(response.getWriter(), dev.pointsman.gateway.api.ErrorEnvelope.of(
                        "Access denied.", "forbidden_error", null, null));
            }))
            .authorizeHttpRequests(auth -> auth
                // login authenticates INSIDE the endpoint (AuthenticationManager) — reachable anonymously
                .requestMatchers("/admin/auth/login").permitAll()
                // everything else: any control-plane account role; the per-endpoint authorization
                // seam (ControlPlaneAuthz/WorkspaceScope/UserScope, CORE-4) enforces the actual
                // role + tenant/workspace scope rules.
                .anyRequest().hasAnyRole("ADMIN", "TENANT_ADMIN", "VIEWER"));
        return http.build();
    }

    /**
     * The CSRF trigger: a mutating method whose request arrived WITH a client-sent session id —
     * i.e. credentials a browser attaches automatically. (Replaces the default matcher, so the
     * safe-method exclusion is re-stated here.)
     */
    private static final Set<String> CSRF_SAFE_METHODS = Set.of("GET", "HEAD", "TRACE", "OPTIONS");

    /**
     * A 401 that does NOT challenge (G11). {@code Customizer.withDefaults()} installs
     * {@code BasicAuthenticationEntryPoint}, whose {@code WWW-Authenticate: Basic} is what makes a
     * browser prompt and then remember. Automation is unaffected: curl, k6 and every HTTP client
     * send {@code Authorization} pre-emptively and are never asked. The body is written DIRECTLY
     * rather than through {@code sendError} for the same reason the access-denied handler is: the
     * ERROR dispatch re-enters the chain at {@code /error}, where the anonymous 401 would
     * overwrite this one.
     *
     * <p>The visible cost, stated so it does not read as a bug: an operator can no longer
     * authenticate to {@code /admin} by typing the URL into a browser and filling in the native
     * dialog. The dashboard's login form is the browser path; Basic is the automation path.
     */
    private static AuthenticationEntryPoint noChallengeEntryPoint(ObjectMapper objectMapper) {
        return (request, response, authException) -> {
            response.setStatus(HttpStatus.UNAUTHORIZED.value());
            response.setContentType(MediaType.APPLICATION_JSON_VALUE);
            objectMapper.writeValue(response.getWriter(), ErrorEnvelope.of(
                    "Authentication required.", "authentication_error", null, "unauthorized"));
        };
    }

    /**
     * Chain 2's control-plane surfaces, as an EXCLUSION list (the review pass's correction).
     * Naming the guarded paths meant that exposing another actuator endpoint - adding
     * {@code loggers} or {@code caches} to {@code management.endpoints.web.exposure.include} -
     * would silently create an authenticated mutation with no origin check. Everything on this
     * chain is guarded except the data plane, where a bearer key is not ambient and a
     * cross-origin browser call is an ordinary way to use a gateway, and the four scrape paths
     * that are {@code permitAll} by design and safe-method anyway.
     */
    private static final Set<String> UNGUARDED_PREFIXES = Set.of("/v1/", "/actuator/health", "/actuator/info",
            "/actuator/prometheus");

    static boolean isControlPlanePath(HttpServletRequest request) {
        String path = request.getServletPath();
        return UNGUARDED_PREFIXES.stream().noneMatch(path::startsWith);
    }

    static boolean ridesOnSession(HttpServletRequest request) {
        // LOGIN IS NEVER CSRF-GATED. getRequestedSessionId() is whatever cookie the client SENT —
        // a stale JSESSIONID (gateway restart, expired session) satisfies it even though no valid
        // session exists, which used to 403 the login itself and lock the user out until they
        // manually cleared cookies. Login establishes identity (credentials verified inside the
        // endpoint, session-fixation handled by changeSessionId, SameSite=Strict blocks cross-site
        // cookie rides) — there is nothing for a CSRF token to protect. The exclusion is exactly
        // this one path: logout, /me, and every other /admin/** mutation still ride-the-session
        // and stay token-checked. getServletPath (not getRequestURI) so a ";jsessionid=…" path
        // parameter can't dodge the comparison.
        if ("/admin/auth/login".equals(request.getServletPath())) {
            return false;
        }
        return !CSRF_SAFE_METHODS.contains(request.getMethod())
                && request.getRequestedSessionId() != null;
    }

    /**
     * The Spring-Security-documented SPA handler: XOR-encoded tokens for request-attribute
     * rendering, plain equality for the {@code X-XSRF-TOKEN} header the SPA echoes from the
     * readable cookie.
     */
    static final class SpaCsrfTokenRequestHandler implements CsrfTokenRequestHandler {
        private final CsrfTokenRequestHandler plain = new CsrfTokenRequestAttributeHandler();
        private final CsrfTokenRequestHandler xor = new XorCsrfTokenRequestAttributeHandler();

        @Override
        public void handle(HttpServletRequest request, jakarta.servlet.http.HttpServletResponse response,
                           Supplier<CsrfToken> csrfToken) {
            xor.handle(request, response, csrfToken);
            // Force the deferred token to materialise so CookieCsrfTokenRepository writes the
            // XSRF-TOKEN cookie — the SPA needs it in hand before its first mutating call.
            csrfToken.get();
        }

        @Override
        public String resolveCsrfTokenValue(HttpServletRequest request, CsrfToken csrfToken) {
            String headerValue = request.getHeader(csrfToken.getHeaderName());
            // Header present (the SPA path) → raw-value comparison; otherwise fall back to the
            // XOR-decoding parameter path.
            return StringUtils.hasText(headerValue)
                    ? plain.resolveCsrfTokenValue(request, csrfToken)
                    : xor.resolveCsrfTokenValue(request, csrfToken);
        }
    }

    /**
     * Chain 2 (data plane + everything else): byte-identical {@code /v1/**} behavior to pre-P1a —
     * STATELESS, CSRF off, {@link ApiKeyAuthFilter} as the only authentication. {@code /admin/**}
     * never reaches this chain (chain 1's securityMatcher claims it first).
     */
    @Bean
    public SecurityFilterChain filterChain(HttpSecurity http,
                                           IdentityResolver identityResolver,
                                           dev.pointsman.gateway.identity.KeyFormat keyFormat,
                                           dev.pointsman.gateway.identity.LastUsedRecorder lastUsedRecorder,
                                           ObjectMapper objectMapper,
                                           AuthProperties authProperties,
                                           // ObjectProvider: @WebMvcTest slices import THIS config without
                                           // component-scanning observability/ — absent means auth-span off.
                                           org.springframework.beans.factory.ObjectProvider<
                                                   dev.pointsman.gateway.observability.GatewayTracing> tracing,
                                           // G09: the clock key expiry is judged against on every
                                           // authentication; ObjectProvider for the same reason as tracing
                                           org.springframework.beans.factory.ObjectProvider<java.time.Clock> clock,
                                           @Value("${pointsman.auth.require-virtual-key:true}") boolean requireVirtualKey,
                                           @Value("${pointsman.auth.metrics-token:}") String metricsToken,
                                           // Boot's own error page location (server.error.path), read from Boot's
                                           // binding rather than declared as a gateway setting; absent in a slice
                                           // without the server auto-configuration, hence the fallback.
                                           org.springframework.beans.factory.ObjectProvider<
                                                   org.springframework.boot.autoconfigure.web.ServerProperties> serverProperties)
            throws Exception {
        if (!metricsToken.isEmpty() && metricsToken.length() < 32) {
            throw new IllegalStateException("POINTSMAN_METRICS_TOKEN must contain at least 32 characters");
        }
        String errorPath = java.util.Optional.ofNullable(serverProperties.getIfAvailable())
                .map(properties -> properties.getError().getPath()).orElse("/error");

        // Data-plane auth (/v1/**): ApiKeyAuthFilter, unconditionally. Constructed here, not as a
        // @Component, so it lives only inside the Spring Security chain (the SecurityContext it sets
        // survives to the controller) and is not also auto-registered as a top-level servlet filter.
        // A missing key is 401 when require-virtual-key=true, or the shared anonymous identity when
        // false (dev / the H2 fast suite); a present-but-invalid key is ALWAYS 401.
        if (anonymousModeIsUnlimited(requireVirtualKey, authProperties.defaultKey())) {
            log.warn("require-virtual-key=false with NO default-key limits configured: every keyless "
                    + "/v1/** request runs UNLIMITED against the providers (no budget, no rate limit, "
                    + "all models). Intended only for local trials — set pointsman.auth.default-key.* caps "
                    + "or require-virtual-key=true before exposing this gateway.");
        }
        OncePerRequestFilter dataPlaneAuthFilter = new ApiKeyAuthFilter(
                identityResolver, objectMapper, requireVirtualKey,
                anonIdentity(authProperties.defaultKey()),
                tracing.getIfAvailable(dev.pointsman.gateway.observability.GatewayTracing::disabled),
                keyFormat, lastUsedRecorder, clock.getIfAvailable(java.time.Clock::systemUTC));

        http
            .csrf(AbstractHttpConfigurer::disable)
            .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
            // HTTP Basic for the ADMIN-gated surfaces on this chain. The DaoAuthenticationProvider
            // is auto-wired from the AdminUserDetailsService + PasswordEncoder beans (bcrypt).
            .httpBasic(basic -> basic.authenticationEntryPoint(noChallengeEntryPoint(objectMapper)))
            // G11, one chain over. This chain has CSRF disabled entirely and Basic enabled, and it
            // guards POST /actuator/refresh - which takes NO body and no content type, so it is a
            // cleaner cross-site target than anything on /admin/**, where JSON @RequestBody and the
            // resulting preflight have been refusing forged form posts by accident. The gate covers
            // the ADMIN-gated paths only: /v1/** is the data plane, where a bearer key is not
            // ambient and a cross-origin browser call is an ordinary way to use the gateway.
            .addFilterBefore(new ControlPlaneOriginFilter(objectMapper, SecurityConfig::isControlPlanePath),
                    UsernamePasswordAuthenticationFilter.class)
            .addFilterBefore(dataPlaneAuthFilter, UsernamePasswordAuthenticationFilter.class)
            .authorizeHttpRequests(auth -> auth
                // THE CONTAINER'S ERROR DISPATCH (KI-8). When a client aborts a request or leaves a stream, Tomcat
                // dispatches the request to the error page (server.error.path) without the identity the API-key
                // filter established for the original dispatch - as an ERROR dispatch when nothing was sent yet, as
                // an INCLUDE carrying the error attributes when the response was already committed; anyRequest()
                // below denied both, and Tomcat logged the denial at ERROR twice per aborted request (54,143 and
                // 78,132 pairs per replica in the six-hour soak, no accounting effect). A client can forge neither
                // shape, so exactly those two are permitted, and only to the error path (errorPageDispatch).
                .requestMatchers(errorPageDispatch(errorPath)).permitAll()
                // Public health is minimal; metrics use a dedicated read-only scrape token.
                // health + its probe sub-paths (/liveness, /readiness): an orchestrator or LB probes
                // unauthenticated, and a 401 probe reads as a dead instance - the overstatement
                // this surface exists to remove.
                .requestMatchers("/actuator/health", "/actuator/health/**").permitAll()
                // A scrape credential grants only GET metrics, never control-plane or inference access.
                .requestMatchers(org.springframework.http.HttpMethod.GET, "/actuator/prometheus")
                    .access((authentication, context) -> {
                        boolean admin = authentication.get().getAuthorities().stream()
                                .anyMatch(a -> "ROLE_ADMIN".equals(a.getAuthority()));
                        String header = context.getRequest().getHeader("Authorization");
                        boolean scrape = !metricsToken.isEmpty() && header != null && header.startsWith("Bearer ")
                                && java.security.MessageDigest.isEqual(metricsToken.getBytes(java.nio.charset.StandardCharsets.UTF_8),
                                    header.substring(7).getBytes(java.nio.charset.StandardCharsets.UTF_8));
                        return new org.springframework.security.authorization.AuthorizationDecision(admin || scrape);
                    })
                .requestMatchers("/actuator/**").hasRole("ADMIN")
                // env/refresh are not exposed by default; explicitly enabled endpoints remain ADMIN-only.
                // Internal diagnostics + cache admin (invalidation) — ADMIN-only, same trust domain.
                .requestMatchers("/internal/**").hasRole("ADMIN")
                // (/admin/** lives on chain 1 — its securityMatcher claims those requests first.)
                // Chat completions: the ApiKeyAuthFilter above resolves the key (and enforces
                // presence when pointsman.auth.require-virtual-key=true); authorization itself stays open.
                .requestMatchers("/v1/**").permitAll()
                // Everything else requires authentication.
                .anyRequest().authenticated()
            );

        return http.build();
    }

    /**
     * The container's own dispatch to the error page, in the two shapes Tomcat produces, and nothing else. A response
     * NOT yet committed is re-dispatched with {@code DispatcherType.ERROR} and the error path as its URI. A response
     * ALREADY committed - a stream whose client left mid-body, the KI-8 case - is served by an INCLUDE: the dispatcher
     * type is INCLUDE, the URI stays the original request's, the target rides {@code jakarta.servlet.include.request_uri}
     * and the container's {@code jakarta.servlet.error.*} attributes are set. Both are container-initiated; a client can
     * set neither a dispatcher type nor those attributes. Not matched: a client's request to the error path
     * (REQUEST), an include or error dispatch aimed anywhere else, and an include that carries no error attributes.
     * Pinned by ErrorDispatchSecurityTest (the chain) and ErrorDispatchInTomcatTest (what Tomcat actually hands it).
     */
    public static org.springframework.security.web.util.matcher.RequestMatcher errorPageDispatch(String errorPath) {
        return request -> {
            jakarta.servlet.DispatcherType type = request.getDispatcherType();
            if (type == jakarta.servlet.DispatcherType.ERROR) {
                return errorPath.equals(request.getRequestURI());
            }
            if (type == jakarta.servlet.DispatcherType.INCLUDE
                    && request.getAttribute(jakarta.servlet.RequestDispatcher.ERROR_STATUS_CODE) != null) {
                return errorPath.equals(request.getAttribute(jakarta.servlet.RequestDispatcher.INCLUDE_REQUEST_URI));
            }
            return false;
        };
    }

    /**
     * Builds the shared anonymous standalone identity for keyless {@code /v1/**} traffic when
     * {@code require-virtual-key=false} (the new-filter equivalent of {@code VirtualKeyPrincipal.anon}):
     * no parents (global scope only), active, with limits from the {@code default-key} config.
     */
    private static IdentityBundle anonIdentity(AuthProperties.DefaultKey config) {
        // SLIMMED since the columns retired: the default key's rpm/tpm/budget enforce as
        // SYNTHESIZED RULES (DefaultKeyCeiling); the bundle carries only concurrency, and the
        // anonymous consumer has none.
        IdentityBundle.Limits keyLimits = IdentityBundle.Limits.NONE;
        // REQ-S3-12: the anonymous scope chain is all-INHERIT — "no key" never means "no filter":
        // A* = the serviceable catalog, E(r) = its capability-filtered subset. The one exception
        // is a config-authored default-key allow-list, which is the anon "key" level's own
        // EXPLICIT policy (the same shape any key would have).
        java.util.List<String> configured = config == null ? null : config.allowedModels();
        dev.pointsman.gateway.identity.AllowPolicy keyAllow =
                (configured == null || configured.isEmpty())
                        ? dev.pointsman.gateway.identity.AllowPolicy.inherit()
                        : new dev.pointsman.gateway.identity.AllowPolicy.Explicit(java.util.Set.copyOf(configured));
        return new IdentityBundle(null, true, null, null, null, keyLimits,
                IdentityBundle.Limits.NONE, IdentityBundle.Limits.NONE, IdentityBundle.Limits.NONE,
                dev.pointsman.gateway.identity.AllowPolicy.inherit(),
                dev.pointsman.gateway.identity.AllowPolicy.inherit(),
                dev.pointsman.gateway.identity.AllowPolicy.inherit(),
                keyAllow, null, null, null, null);
    }

    /**
     * Password hashing for control-plane {@link dev.pointsman.gateway.tenancy.AdminAccount} accounts.
     *
     * <p>Bcrypt is used (not the fast SHA-256 applied to virtual keys) precisely because admin
     * passwords are human-chosen and therefore low-entropy: bcrypt's deliberate, salted slowness
     * makes an offline crack of a stolen hash expensive. Virtual keys, being 128-bit random, gain
     * nothing from that slowness and use SHA-256 on the request hot path instead.
     */
    @Bean
    public PasswordEncoder passwordEncoder() {
        return new BCryptPasswordEncoder();
    }
}
