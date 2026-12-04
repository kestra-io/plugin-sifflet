package io.kestra.plugin.sifflet;

import java.net.Proxy;
import java.net.URI;
import java.time.Duration;

import io.kestra.core.exceptions.IllegalVariableEvaluationException;
import io.kestra.core.http.HttpRequest;
import io.kestra.core.http.client.HttpClient;
import io.kestra.core.http.client.configurations.HttpConfiguration;
import io.kestra.core.http.client.configurations.ProxyConfiguration;
import io.kestra.core.http.client.configurations.TimeoutConfiguration;
import io.kestra.core.models.annotations.Example;
import io.kestra.core.models.annotations.Plugin;
import io.kestra.core.models.annotations.PluginProperty;
import io.kestra.core.models.property.Property;
import io.kestra.core.models.tasks.RunnableTask;
import io.kestra.core.models.tasks.Task;
import io.kestra.core.runners.RunContext;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotNull;
import lombok.*;
import lombok.experimental.SuperBuilder;

@SuperBuilder
@ToString
@EqualsAndHashCode
@Getter
@NoArgsConstructor
@Schema(
    title = "Trigger a Sifflet data quality rule",
    description = "Call Sifflet's `/api/v1/rules/{ruleId}/_run` endpoint to launch a rule run. Inputs are rendered with the Run Context; defaults include `https://api.siffletdata.com` and a 30s timeout."
)
@Plugin(
    examples = {
        @Example(
            title = "Run a Sifflet rule", full = true, code = """
                id: sifflet_flow
                namespace: company.team
                tasks:
                  - id: run_rule
                    type: io.kestra.plugin.sifflet.RunRule
                    apiKey: "{{ secret('SIFFLET_API_KEY') }}"
                    ruleId: "rule-123"
                    baseUrl: "https://api.siffletdata.com"
                """
        ),
        @Example(
            title = "Run with default base URL and custom timeout", full = true, code = """
                id: sifflet_flow
                namespace: company.team
                tasks:
                  - id: run_rule_timeout
                    type: io.kestra.plugin.sifflet.RunRule
                    apiKey: "{{ secret('SIFFLET_API_KEY') }}"
                    ruleId: "rule-456"
                    requestTimeout: 60
                """
        ),
        @Example(
            title = "Run a Sifflet rule through an authenticated HTTP proxy", full = true, code = """
                id: sifflet_flow
                namespace: company.team
                tasks:
                  - id: run_rule_proxy
                    type: io.kestra.plugin.sifflet.RunRule
                    apiKey: "{{ secret('SIFFLET_API_KEY') }}"
                    ruleId: "rule-123"
                    proxy:
                      type: HTTP
                      address: proxy.example.com
                      port: 3128
                      username: "{{ secret('PROXY_USERNAME') }}"
                      password: "{{ secret('PROXY_PASSWORD') }}"
                """
        )
    }
)
public class RunRule extends Task implements RunnableTask<RunRule.Output> {

    @ToString.Exclude
    @Schema(title = "Sifflet API key", description = "Bearer token for the Sifflet API; renderable and should be stored as a secret", required = true)
    @NotNull
    @PluginProperty(secret = true, group = "main")
    private String apiKey;

    @Schema(title = "Rule ID", description = "Identifier of the Sifflet rule to execute; required for a valid call and rendered before the request")
    @PluginProperty(group = "advanced")
    private String ruleId;

    @Schema(title = "Sifflet API base URL", description = "Base URL for the Sifflet API; defaults to `https://api.siffletdata.com` when omitted")
    @PluginProperty(group = "main")
    private String baseUrl;

    @Schema(title = "Request timeout", description = "Timeout in seconds for both connection and request; defaults to 30", defaultValue = "30")
    @PluginProperty(group = "execution")
    private Integer requestTimeout;

    @Schema(
        title = "HTTP proxy",
        description = """
            Proxy used to reach the Sifflet API. Set `type: HTTP`: with the default `DIRECT`, setting `address` fails the task. \
            Set `address` and `port`, and `username` and `password` for Basic authentication; store credentials with `secret()`. \
            An explicit proxy overrides the system proxy, which is only available on Kestra 2.0.12 and later."""
    )
    @PluginProperty(group = "connection")
    private ProxyConfiguration proxy;

    @Override
    public Output run(RunContext runContext) throws Exception {
        var logger = runContext.logger();

        String renderedApiKey = runContext.render(apiKey);
        String renderedRuleId = runContext.render(ruleId);
        String renderedBaseUrl = runContext.render(baseUrl != null ? baseUrl : "https://api.siffletdata.com");
        int timeout = requestTimeout != null ? requestTimeout : 30;

        validateProxy(runContext);

        logger.info("Running Sifflet rule with ID: {}", renderedRuleId);

        var apiUrl = renderedBaseUrl + "/api/v1/rules/" + renderedRuleId + "/_run";

        var configuration = HttpConfiguration.builder()
            .proxy(proxy)
            .timeout(
                TimeoutConfiguration.builder()
                    .connectTimeout(Property.ofValue(Duration.ofSeconds(timeout)))
                    .readIdleTimeout(Property.ofValue(Duration.ofSeconds(timeout)))
                    .build()
            )
            .allowFailed(Property.ofValue(true))
            .followRedirects(Property.ofValue(false))
            .build();

        var request = HttpRequest.builder()
            .method("POST")
            .uri(URI.create(apiUrl))
            .addHeader("Authorization", "Bearer " + renderedApiKey)
            .addHeader("Content-Type", "application/json")
            .build();

        logger.debug("Sending request to: {}", apiUrl);
        int statusCode;
        String responseBody;
        try (var client = new HttpClient(runContext, configuration)) {
            var response = client.request(request, String.class);
            statusCode = response.getStatus().getCode();
            responseBody = response.getBody();
        }

        logger.debug("Received response with status code: {}", statusCode);

        if (statusCode >= 200 && statusCode < 300) {
            logger.info("Rule execution completed successfully");
            return Output.builder()
                .ruleId(renderedRuleId)
                .status("SUCCESS")
                .statusCode(statusCode)
                .response(responseBody)
                .build();
        } else {
            logger.error("Rule execution failed with status code: {}", statusCode);
            return Output.builder()
                .ruleId(renderedRuleId)
                .status("FAILED")
                .statusCode(statusCode)
                .response(responseBody)
                .build();
        }
    }

    private void validateProxy(RunContext runContext) throws IllegalVariableEvaluationException {
        if (proxy == null) {
            return;
        }
        var rAddress = runContext.render(proxy.getAddress()).as(String.class).orElse(null);
        if (rAddress == null || rAddress.isEmpty()) {
            return;
        }
        var rType = runContext.render(proxy.getType()).as(Proxy.Type.class).orElse(Proxy.Type.DIRECT);
        if (rType != Proxy.Type.HTTP) {
            throw new IllegalArgumentException("proxy.type must be HTTP when proxy.address is set (got " + rType + ")");
        }
    }

    @Builder
    @Getter
    public static class Output implements io.kestra.core.models.tasks.Output {
        @Schema(description = "The ID of the executed rule")
        private final String ruleId;

        @Schema(description = "Status of the rule execution (SUCCESS or FAILED)")
        private final String status;

        @Schema(description = "HTTP status code from the API response")
        private final Integer statusCode;

        @Schema(description = "Raw response from the Sifflet API")
        private final String response;
    }
}
