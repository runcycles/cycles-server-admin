package io.runcycles.admin.api.config;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.MediaType;
import org.springframework.http.converter.HttpMessageConverters;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.servlet.config.annotation.CorsRegistration;
import org.springframework.web.servlet.config.annotation.CorsRegistry;
import org.springframework.web.servlet.config.annotation.InterceptorRegistration;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class WebConfigTest {

    @Mock private AuthInterceptor authInterceptor;
    @Mock private InterceptorRegistry registry;
    @Mock private InterceptorRegistration registration;

    @Test
    void addInterceptors_registersAuthInterceptorForV1Paths() {
        when(registry.addInterceptor(authInterceptor)).thenReturn(registration);
        when(registration.addPathPatterns(anyString())).thenReturn(registration);

        WebConfig config = new WebConfig(authInterceptor);
        config.addInterceptors(registry);

        verify(registry).addInterceptor(authInterceptor);
        ArgumentCaptor<String> pathCaptor = ArgumentCaptor.forClass(String.class);
        verify(registration).addPathPatterns(pathCaptor.capture());
        assertThat(pathCaptor.getValue()).isEqualTo("/v1/**");
    }

    @Test
    void configureMessageConverters_removesOnlyTheYamlConverter() {
        // Without the configuration Spring registers YAML, because springdoc brings the library.
        List<List<MediaType>> expected = supportedTypes(HttpMessageConverters.forServer().registerDefaults());
        assertThat(expected.removeIf(types -> types.contains(MediaType.APPLICATION_YAML))).isTrue();

        HttpMessageConverters.ServerBuilder builder = HttpMessageConverters.forServer().registerDefaults();
        new WebConfig(authInterceptor).configureMessageConverters(builder);

        assertThat(supportedTypes(builder)).isEqualTo(expected);
    }

    private static List<List<MediaType>> supportedTypes(HttpMessageConverters.ServerBuilder builder) {
        List<List<MediaType>> types = new ArrayList<>();
        builder.build().forEach(converter -> types.add(converter.getSupportedMediaTypes()));
        return types;
    }

    @Test
    void addCorsMappings_allowlistsApiKeyAndRequestIdHeaders() {
        WebConfig config = new WebConfig(authInterceptor);
        ReflectionTestUtils.setField(config, "dashboardOrigin", "https://dash.example.com");

        CorsRegistry corsRegistry = mock(CorsRegistry.class);
        CorsRegistration corsReg = mock(CorsRegistration.class, RETURNS_SELF);
        when(corsRegistry.addMapping("/v1/**")).thenReturn(corsReg);

        config.addCorsMappings(corsRegistry);

        // Verify the single origin was parsed and passed through.
        verify(corsReg).allowedOrigins("https://dash.example.com");

        // Capture the headers passed to allowedHeaders — both auth headers and
        // X-Request-Id must be allowlisted, otherwise browser preflight blocks them.
        ArgumentCaptor<String[]> headers = ArgumentCaptor.forClass(String[].class);
        verify(corsReg).allowedHeaders(headers.capture());
        assertThat(headers.getValue())
            .containsExactlyInAnyOrder("X-Admin-API-Key", "X-Cycles-API-Key", "X-Request-Id",
                "X-Cycles-Trace-Id", "traceparent", "tracestate", "Content-Type");

        // X-Request-Id must be exposed so browser clients can read server-assigned ids.
        ArgumentCaptor<String[]> exposed = ArgumentCaptor.forClass(String[].class);
        verify(corsReg).exposedHeaders(exposed.capture());
        assertThat(exposed.getValue()).containsExactlyInAnyOrder(
            "X-Request-Id", "X-Cycles-Trace-Id",
            "X-Cycles-Cascade-Status", "Retry-After");

        // PUT must be present — PUT /v1/admin/config/webhook-security is the
        // spec-defined method for updating webhook security config. The
        // previous list omitted PUT and the dashboard's CORS preflight
        // failed silently in Spring's CorsFilter (dashboard issue #30).
        verify(corsReg).allowedMethods("GET", "POST", "PUT", "PATCH", "DELETE", "OPTIONS");
        verify(corsReg).maxAge(3600L);
    }

    @Test
    void addCorsMappings_includesPutForWebhookSecurityConfigEndpoint() {
        // Regression guard for dashboard issue #30: a future refactor that
        // re-omits PUT would silently break the webhook-security PUT
        // endpoint with a 403 and no app-level logs. Spec authoritative
        // method for /v1/admin/config/webhook-security is PUT.
        WebConfig config = new WebConfig(authInterceptor);
        ReflectionTestUtils.setField(config, "dashboardOrigin", "https://dash.example.com");

        CorsRegistry corsRegistry = mock(CorsRegistry.class);
        CorsRegistration corsReg = mock(CorsRegistration.class, RETURNS_SELF);
        when(corsRegistry.addMapping("/v1/**")).thenReturn(corsReg);

        config.addCorsMappings(corsRegistry);

        ArgumentCaptor<String[]> methods = ArgumentCaptor.forClass(String[].class);
        verify(corsReg).allowedMethods(methods.capture());
        assertThat(methods.getValue()).contains("PUT");
    }

    @Test
    void addCorsMappings_parsesCommaSeparatedOriginList() {
        WebConfig config = new WebConfig(authInterceptor);
        ReflectionTestUtils.setField(config, "dashboardOrigin",
            "https://dash.example.com, https://staging.example.com ,https://dev.example.com");

        CorsRegistry corsRegistry = mock(CorsRegistry.class);
        CorsRegistration corsReg = mock(CorsRegistration.class, RETURNS_SELF);
        when(corsRegistry.addMapping(any())).thenReturn(corsReg);

        config.addCorsMappings(corsRegistry);

        // All three origins, whitespace trimmed.
        verify(corsReg).allowedOrigins("https://dash.example.com", "https://staging.example.com", "https://dev.example.com");
    }

    @Test
    void addCorsMappings_ignoresEmptyEntriesInOriginList() {
        WebConfig config = new WebConfig(authInterceptor);
        ReflectionTestUtils.setField(config, "dashboardOrigin", "https://dash.example.com,,  ,https://other.example.com");

        CorsRegistry corsRegistry = mock(CorsRegistry.class);
        CorsRegistration corsReg = mock(CorsRegistration.class, RETURNS_SELF);
        when(corsRegistry.addMapping(any())).thenReturn(corsReg);

        config.addCorsMappings(corsRegistry);

        verify(corsReg).allowedOrigins("https://dash.example.com", "https://other.example.com");
    }
}
