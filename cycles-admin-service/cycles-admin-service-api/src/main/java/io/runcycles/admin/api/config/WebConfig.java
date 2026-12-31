package io.runcycles.admin.api.config;

import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.MediaType;
import org.springframework.http.converter.HttpMessageConverters;
import org.springframework.web.accept.HeaderContentNegotiationStrategy;
import org.springframework.web.context.request.NativeWebRequest;
import org.springframework.web.servlet.config.annotation.ContentNegotiationConfigurer;
import org.springframework.web.servlet.config.annotation.CorsRegistry;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;
import org.springframework.web.util.ServletRequestPathUtils;
import org.springframework.web.util.pattern.PathPattern;
import org.springframework.web.util.pattern.PathPatternParser;

import java.util.Arrays;
import java.util.List;

@Configuration
public class WebConfig implements WebMvcConfigurer {
    private static final Logger LOG = LoggerFactory.getLogger(WebConfig.class);
    private static final PathPattern API_PATHS = PathPatternParser.defaultInstance.parse("/v1/**");

    private final AuthInterceptor authInterceptor;

    /**
     * Comma-separated list of origins allowed to call the admin API from a browser.
     * Default is the local Vite dev server for the dashboard. In production, set
     * via {@code DASHBOARD_CORS_ORIGIN} (e.g. {@code https://dash.example.com}) or
     * a comma list (e.g. {@code https://dash.example.com,https://staging.example.com}).
     */
    @Value("${dashboard.cors.origin:http://localhost:5173}")
    private String dashboardOrigin;

    public WebConfig(AuthInterceptor authInterceptor) {
        this.authInterceptor = authInterceptor;
    }

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(authInterceptor)
            .addPathPatterns("/v1/**");
    }

    /**
     * Stops the API from reading and writing YAML; the governance spec declares only JSON.
     * springdoc puts a YAML library on the classpath, so Spring also registers a YAML
     * converter. That converter does not use this server's Jackson settings: it accepts
     * unknown fields, which a JSON body gets a 400 for, and writes timestamps as numbers.
     */
    @Override
    public void configureMessageConverters(HttpMessageConverters.ServerBuilder builder) {
        builder.configureMessageConvertersList(converters -> converters.removeIf(
            converter -> converter.getSupportedMediaTypes().contains(MediaType.APPLICATION_YAML)));
    }

    /**
     * API operations always write JSON, the only type that the spec declares, whatever the
     * {@code Accept} header says (RFC 9110, section 12.4.1, permits this). Spring would check
     * the header only after the controller has run, so a client could create an API key and never
     * receive its secret. Other paths, such as the actuator, still use the header.
     */
    @Override
    public void configureContentNegotiation(ContentNegotiationConfigurer configurer) {
        HeaderContentNegotiationStrategy acceptHeader = new HeaderContentNegotiationStrategy();
        configurer.strategies(List.of(request -> isApiRequest(request)
            ? List.of(MediaType.APPLICATION_JSON) : acceptHeader.resolveMediaTypes(request)));
    }

    private static boolean isApiRequest(NativeWebRequest request) {
        // The parsed path is what Spring routes by, so /v%31/ counts as /v1/ here too.
        HttpServletRequest servletRequest = request.getNativeRequest(HttpServletRequest.class);
        return ServletRequestPathUtils.hasParsedRequestPath(servletRequest) && API_PATHS.matches(
            ServletRequestPathUtils.getParsedRequestPath(servletRequest).pathWithinApplication());
    }

    @Override
    public void addCorsMappings(CorsRegistry registry) {
        String[] origins = Arrays.stream(dashboardOrigin.split(","))
            .map(String::trim)
            .filter(s -> !s.isEmpty())
            .toArray(String[]::new);
        LOG.info("Admin CORS configured: path=/v1/** origin_count={} origins={} allowed_methods=GET,POST,PUT,PATCH,DELETE,OPTIONS",
            origins.length, String.join(",", origins));
        registry.addMapping("/v1/**")
            .allowedOrigins(origins)
            // PUT must be in this list because PUT /v1/admin/config/webhook-security
            // is the spec-defined method for updating the webhook security config.
            // Without PUT here, the browser CORS preflight rejects the request
            // before it reaches the AuthInterceptor — the user sees a 403 with
            // zero admin-server logs (the rejection happens in Spring's CorsFilter,
            // not the application). See dashboard issue #30.
            .allowedMethods("GET", "POST", "PUT", "PATCH", "DELETE", "OPTIONS")
            // Both auth headers must be allowlisted or browser preflight rejects them.
            // X-Request-Id lets clients propagate a correlation id through the filter chain.
            .allowedHeaders("X-Admin-API-Key", "X-Cycles-API-Key", "X-Request-Id",
                "X-Cycles-Trace-Id", "traceparent", "tracestate", "Content-Type")
            // Correlation and cascade-progress headers must be readable by browser operators.
            .exposedHeaders("X-Request-Id", "X-Cycles-Trace-Id",
                "X-Cycles-Cascade-Status", "Retry-After")
            .maxAge(3600);
    }
}
