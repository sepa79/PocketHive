package io.pockethive.processor;

import io.pockethive.work.api.HttpRequest;
import io.pockethive.work.api.Iso8583Request;

import io.pockethive.work.api.MutableStatus;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.netty.handler.ssl.SslHandshakeTimeoutException;
import io.pockethive.controlplane.spring.WorkerControlPlaneProperties;
import io.pockethive.observability.ObservabilityContext;
import io.pockethive.observability.ObservabilityContextUtil;
import io.pockethive.processor.transport.TcpBehavior;
import io.pockethive.processor.transport.TcpException;
import io.pockethive.processor.transport.TcpRequest;
import io.pockethive.processor.transport.TcpResponse;
import io.pockethive.processor.transport.TcpTransport;
import io.pockethive.swarm.model.ResultRules;
import io.pockethive.work.api.HttpRequestEnvelope;
import io.pockethive.work.api.Iso8583RequestEnvelope;
import io.pockethive.work.api.TcpRequestEnvelope;
import io.pockethive.work.api.PocketHiveWorkerFunction;
import io.pockethive.work.api.StatusPublisher;
import io.pockethive.work.api.WorkItem;
import io.pockethive.work.api.WorkerContext;
import io.pockethive.work.api.WorkerInfo;
import io.pockethive.worker.sdk.auth.AuthApplyAs;
import io.pockethive.worker.sdk.auth.AuthRef;
import io.pockethive.work.config.binding.WorkInputConfig;
import io.pockethive.work.config.binding.WorkOutputConfig;
import io.pockethive.work.api.WorkerCapability;
import io.pockethive.work.config.WorkerInputType;
import io.pockethive.work.config.WorkerOutputType;
import io.pockethive.worker.sdk.runtime.WorkIoBindings;
import io.pockethive.worker.sdk.runtime.WorkerDefinition;
import io.pockethive.worker.sdk.runtime.WorkerInvocationContext;
import io.pockethive.worker.sdk.runtime.WorkerObservabilityInterceptor;
import io.pockethive.worker.sdk.runtime.WorkerState;
import io.pockethive.worker.sdk.testing.ControlPlaneTestFixtures;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.StreamSupport;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import io.pockethive.processor.http.ProcessorHttpClient;
import io.pockethive.worker.sdk.config.RedisSequenceProperties;
import org.apache.hc.core5.http.ClassicHttpRequest;
import org.apache.hc.core5.http.io.HttpClientResponseHandler;
import org.apache.hc.core5.http.io.entity.StringEntity;
import org.apache.hc.core5.http.message.BasicClassicHttpResponse;
import org.apache.hc.core5.http.message.BasicHeader;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ProcessorTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final WorkerControlPlaneProperties WORKER_PROPERTIES =
        ControlPlaneTestFixtures.workerProperties("swarm", "processor", "instance");
    private static final Map<String, String> WORKER_QUEUES =
        ControlPlaneTestFixtures.workerQueues("swarm");
    private static final String MODERATOR_QUEUE = WORKER_QUEUES.get("moderator");
    private static final String FINAL_QUEUE = WORKER_QUEUES.get("final");
    private static final String TRAFFIC_EXCHANGE = ControlPlaneTestFixtures.hiveExchange("swarm");

    @Test
    void workerInvokesHttpAndPropagatesResponse() throws Exception {
        ProcessorWorkerProperties properties = newProcessorWorkerProperties();
        properties.setConfig(processorConfig("http://sut"));
        ProcessorHttpClient httpClient = mock(ProcessorHttpClient.class);
        Clock clock = Clock.fixed(Instant.parse("2024-01-01T00:00:00Z"), ZoneOffset.UTC);
        ProcessorWorkerImpl worker = new ProcessorWorkerImpl(MAPPER, httpClient, clock, new io.pockethive.templating.PebbleTemplateRenderer(io.pockethive.templating.api.DisabledSequenceAccess.INSTANCE), new RedisSequenceProperties());
        ProcessorWorkerConfig config = processorRuntimeConfig("http://sut");
        when(httpClient.maxConnections(config)).thenReturn(17);
        TestWorkerContext context = new TestWorkerContext(config);

        AtomicReference<ClassicHttpRequest> requestRef = new AtomicReference<>();
        when(httpClient.execute(any(ClassicHttpRequest.class), any(HttpClientResponseHandler.class), any(ProcessorWorkerConfig.class))).thenAnswer(invocation -> {
            ClassicHttpRequest request = invocation.getArgument(0, ClassicHttpRequest.class);
            HttpClientResponseHandler<?> handler = invocation.getArgument(1, HttpClientResponseHandler.class);
            requestRef.set(request);
            BasicClassicHttpResponse response = new BasicClassicHttpResponse(201, "Created");
            response.setHeader(new BasicHeader("content-type", "application/json"));
            response.setEntity(new StringEntity("{\"result\":\"ok\"}", java.nio.charset.StandardCharsets.UTF_8));
            return handler.handleResponse(response);
        });

        WorkItem inbound = inboundItem(Map.of(
                "path", "/api",
                "method", "post",
                "headers", Map.of("X-Test", "true"),
                "body", Map.of("value", 42)
        ));

        WorkItem outbound = invokeThroughObservabilityInterceptor(worker, context, inbound);

        assertThat(outbound).isNotNull();
        JsonNode payload = MAPPER.readTree(outbound.asString());
        assertThat(payload.path("kind").asText()).isEqualTo("http.result");
        assertThat(payload.path("request").path("url").asText()).isEqualTo("http://sut/api");
        assertThat(payload.path("outcome").path("status").asInt()).isEqualTo(201);
        assertThat(payload.path("outcome").path("body").asText()).isEqualTo("{\"result\":\"ok\"}");
        assertThat(outbound.contentType()).isEqualTo("application/json");
        assertThat(outbound.stepHeaders())
                .containsEntry("x-ph-processor-duration-ms", "0")
                .containsEntry("x-ph-processor-success", "true")
                .containsEntry("x-ph-processor-status", "201");

        long stepCount = StreamSupport.stream(outbound.steps().spliterator(), false).count();
        assertThat(stepCount).isEqualTo(2L);

        ObservabilityContext trace = outbound.observabilityContext().orElseThrow();
        assertThat(trace.getHops()).hasSize(2);
        assertThat(trace.getHops().get(0).getService()).isEqualTo("ingress");
        assertThat(trace.getHops().get(1).getService()).isEqualTo("processor");
        assertThat(context.observabilityContext().getHops()).hasSize(2);

        ClassicHttpRequest request = requestRef.get();
        assertThat(request).isNotNull();
        assertThat(request.getUri()).isEqualTo(URI.create("http://sut/api"));
        assertThat(request.getMethod()).isEqualTo("POST");
        assertThat(request.getFirstHeader("X-Test").getValue()).isEqualTo("true");

        assertThat(context.statusData())
                .containsEntry("baseUrl", "http://sut")
                .containsEntry("enabled", true)
                .containsEntry("httpMaxConnections", 17)
                .containsEntry("transactions", 1L)
                .containsEntry("successRatio", 1.0)
                .containsEntry("avgLatencyMs", 0.0);
    }

    @Test
    void workerForwardsHttpTimeoutWithOriginalHistory() throws Exception {
        ProcessorHttpClient httpClient = mock(ProcessorHttpClient.class);
        when(httpClient.execute(any(), any(), any()))
            .thenThrow(new SocketTimeoutException("socket details"));
        ProcessorWorkerImpl worker = timeoutTestWorker(httpClient);
        WorkerInfo ingress = new WorkerInfo("ingress", "swarm", "ingress-instance", null, null);
        var request = HttpRequestEnvelope.of(new HttpRequest("GET", "/api", Map.of("X-Code", "00"), null),
            timeoutResultRules());
        WorkItem inbound = WorkItem.text(ingress, "original record")
            .headers(Map.of("record-source", "fixture"))
            .build()
            .addStep(ingress, MAPPER.writeValueAsString(request), Map.of());

        WorkItem result = worker.onMessage(inbound, new TestWorkerContext(processorRuntimeConfig("http://sut")));

        assertTimeoutResult(result, "http.result");
        assertThat(result.messageId()).isEqualTo(inbound.messageId());
        assertThat(result.headers()).isEqualTo(inbound.headers());
        assertThat(result.steps()).hasSize(3);
        assertThat(result.steps().iterator().next().payload()).isEqualTo("original record");
        assertThat(result.asString()).doesNotContain("socket details");
    }

    @ParameterizedTest
    @ValueSource(ints = {408, 504})
    void workerForwardsReceivedHttpTimeoutStatusAsResponse(int status) throws Exception {
        ProcessorHttpClient httpClient = mock(ProcessorHttpClient.class);
        when(httpClient.execute(any(), any(), any())).thenAnswer(invocation -> {
            HttpClientResponseHandler<?> handler = invocation.getArgument(1);
            return handler.handleResponse(new BasicClassicHttpResponse(status));
        });
        ProcessorWorkerImpl worker = timeoutTestWorker(httpClient);

        WorkItem result = worker.onMessage(inboundItem(Map.of()),
            new TestWorkerContext(processorRuntimeConfig("http://sut")));

        JsonNode outcome = result.asJsonNode().path("outcome");
        assertThat(outcome.path("type").asText()).isEqualTo("http_response");
        assertThat(outcome.path("status").asInt()).isEqualTo(status);
    }

    @ParameterizedTest
    @ValueSource(strings = {"TCP", "ISO8583"})
    void workerForwardsTransportTimeoutAfterLastRetry(String protocol) throws Exception {
        ProcessorWorkerImpl worker = timeoutTestWorker(mock(ProcessorHttpClient.class));
        TcpTransport transport = mock(TcpTransport.class);
        when(transport.execute(any(), any())).thenThrow(new TcpException("wrapped read timeout", new TimeoutException()));
        injectGlobalTransport(worker, protocol, transport);
        boolean iso8583 = "ISO8583".equals(protocol);
        var headers = Map.of("X-Code", "00");
        var rules = timeoutResultRules();
        Object request = iso8583
            ? Iso8583RequestEnvelope.of(
                new Iso8583Request("MC_2BYTE_LEN_BIN_BITMAP", "RAW_HEX", "0200A1B2C3D4", headers, null), rules)
            : TcpRequestEnvelope.of(
                new io.pockethive.work.api.TcpRequest("request_response", "ping", headers, null, 1024), rules);
        WorkerInfo ingress = new WorkerInfo("ingress", "swarm", "ingress-instance", null, null);
        WorkItem inbound = WorkItem.json(ingress, request).build();
        TcpTransportConfig transportConfig = TcpTransportConfig.defaults();
        TestWorkerContext context = new TestWorkerContext(processorRuntimeConfig("tcp://sut:9100", transportConfig));

        WorkItem result = worker.onMessage(inbound, context);

        assertTimeoutResult(result, iso8583 ? "iso8583.result" : "tcp.result");
        verify(transport, times(transportConfig.maxRetries() + 1)).execute(any(), any());
    }

    @Test
    void workerForwardsNettyTlsHandshakeTimeout() throws Exception {
        ProcessorWorkerImpl worker = timeoutTestWorker(mock(ProcessorHttpClient.class));
        TcpTransport transport = mock(TcpTransport.class);
        when(transport.execute(any(), any())).thenThrow(new TcpException("Netty operation failed",
            new java.util.concurrent.ExecutionException(new SslHandshakeTimeoutException("TLS handshake timed out"))));
        injectGlobalTcpTransport(worker, transport);
        TcpTransportConfig config = new TcpTransportConfig(
            "netty", 1000, 15000, 1024, false, 1, true, true, TcpTransportConfig.ConnectionReuse.NONE, 0);
        TestWorkerContext context = new TestWorkerContext(processorRuntimeConfig("tcps://sut:9100", config));

        assertTransportTimeout(worker.onMessage(inboundTcpItem("request_response", "ping"), context), "tcp.result");
        verify(transport).execute(any(), any());
    }

    @Test
    void workerForwardsTcpResponseWhenRetrySucceedsAfterTimeout() throws Exception {
        ProcessorWorkerImpl worker = timeoutTestWorker(mock(ProcessorHttpClient.class));
        TcpTransport transport = mock(TcpTransport.class);
        when(transport.execute(any(), any()))
            .thenThrow(new TcpException("wrapped read timeout", new SocketTimeoutException()))
            .thenReturn(new TcpResponse(200, new byte[0], 0L));
        injectGlobalTcpTransport(worker, transport);
        TestWorkerContext context = new TestWorkerContext(
            processorRuntimeConfig("tcp://sut:9100", TcpTransportConfig.defaults()));

        WorkItem result = worker.onMessage(inboundTcpItem("request_response", "ping"), context);

        assertThat(result.asJsonNode().path("outcome").path("type").asText()).isEqualTo("tcp_response");
        verify(transport, times(2)).execute(any(), any());
    }

    @Test
    void workerPropagatesLastTcpFailureWhenOnlyEarlierAttemptTimedOut() throws Exception {
        ProcessorWorkerImpl worker = timeoutTestWorker(mock(ProcessorHttpClient.class));
        TcpTransport transport = mock(TcpTransport.class);
        TcpException lastFailure = new TcpException("connection closed");
        when(transport.execute(any(), any()))
            .thenThrow(new TcpException("wrapped read timeout", new SocketTimeoutException()))
            .thenThrow(lastFailure);
        injectGlobalTcpTransport(worker, transport);
        TcpTransportConfig transportConfig = TcpTransportConfig.defaults();
        TestWorkerContext context = new TestWorkerContext(processorRuntimeConfig("tcp://sut:9100", transportConfig));

        assertThatThrownBy(() -> worker.onMessage(inboundTcpItem("request_response", "ping"), context))
            .isInstanceOf(IllegalStateException.class)
            .hasCause(lastFailure);
        verify(transport, times(transportConfig.maxRetries() + 1)).execute(any(), any());
    }

    private static ProcessorWorkerImpl timeoutTestWorker(ProcessorHttpClient httpClient) {
        return new ProcessorWorkerImpl(MAPPER, httpClient, Clock.systemUTC(),
            new io.pockethive.templating.PebbleTemplateRenderer(io.pockethive.templating.api.DisabledSequenceAccess.INSTANCE),
            new RedisSequenceProperties());
    }

    private static void assertTimeoutResult(WorkItem result, String kind) {
        assertTransportTimeout(result, kind);
        assertThat(result.stepHeaders())
            .containsEntry("x-ph-dim-request-code", "00")
            .doesNotContainKeys("x-ph-business-code", "x-ph-business-success", "x-ph-dim-response-code");
    }

    private static void assertTransportTimeout(WorkItem result, String kind) {
        JsonNode payload = result.asJsonNode();
        assertThat(payload.path("kind").asText()).isEqualTo(kind);
        JsonNode outcome = payload.path("outcome");
        assertThat(outcome.path("type").asText()).isEqualTo("transport_error");
        assertThat(outcome.path("error").asText()).isEqualTo("timeout");
        assertThat(outcome.path("status").asInt()).isEqualTo(-1);
        assertThat(result.stepHeaders())
            .containsEntry("x-ph-processor-success", "false")
            .containsEntry("x-ph-processor-status", "-1");
    }

    private static ResultRules timeoutResultRules() {
        return new ResultRules(new ResultRules.ValueExtractor(ResultRules.Source.REQUEST_HEADER, "(00)", "X-Code"),
            "^00$", List.of(
                new ResultRules.DimensionExtractor("request-code", ResultRules.Source.REQUEST_HEADER, "(00)", "X-Code"),
                new ResultRules.DimensionExtractor("response-code", ResultRules.Source.RESPONSE_BODY, "(00)", null)));
    }

    @Test
    void workerExtractsBusinessOutcomeHeadersFromResultRules() throws Exception {
        ProcessorWorkerProperties properties = newProcessorWorkerProperties();
        properties.setConfig(processorConfig("http://sut"));
        ProcessorHttpClient httpClient = mock(ProcessorHttpClient.class);
        Clock clock = Clock.fixed(Instant.parse("2024-03-01T00:00:00Z"), ZoneOffset.UTC);
        ProcessorWorkerImpl worker = new ProcessorWorkerImpl(MAPPER, httpClient, clock, new io.pockethive.templating.PebbleTemplateRenderer(io.pockethive.templating.api.DisabledSequenceAccess.INSTANCE), new RedisSequenceProperties());
        ProcessorWorkerConfig config = processorRuntimeConfig("http://sut");
        TestWorkerContext context = new TestWorkerContext(config);

        when(httpClient.execute(any(ClassicHttpRequest.class), any(HttpClientResponseHandler.class), any(ProcessorWorkerConfig.class))).thenAnswer(invocation -> {
            HttpClientResponseHandler<?> handler = invocation.getArgument(1, HttpClientResponseHandler.class);
            BasicClassicHttpResponse response = new BasicClassicHttpResponse(200, "OK");
            response.setEntity(new StringEntity("{\"resultCode\":\"00\"}", java.nio.charset.StandardCharsets.UTF_8));
            return handler.handleResponse(response);
        });

        ResultRules resultRules = new ResultRules(
            new ResultRules.ValueExtractor(
                ResultRules.Source.RESPONSE_BODY,
                "\"resultCode\":\"([^\"]+)\"",
                null
            ),
            "^(00)$",
            List.of(
                new ResultRules.DimensionExtractor(
                    "customer_code",
                    ResultRules.Source.REQUEST_BODY,
                    "\"customerCode\":\"([^\"]+)\"",
                    null
                ),
                new ResultRules.DimensionExtractor(
                    "segment",
                    ResultRules.Source.REQUEST_HEADER,
                    "(.+)",
                    "X-Customer-Segment"
                )
            )
        );

        WorkerInfo info = new WorkerInfo("ingress", "swarm", "ingress-instance", null, null);
        WorkItem inbound = WorkItem.json(info, HttpRequestEnvelope.of(
            new HttpRequest(
                "post",
                "/api",
                Map.of("X-Customer-Segment", "retail"),
                "{\"customerCode\":\"custA\",\"amount\":100}"
            ),
            resultRules
        )).build();

        WorkItem outbound = worker.onMessage(inbound, context);

        assertThat(outbound).isNotNull();
        assertThat(outbound.stepHeaders())
            .containsEntry("x-ph-business-code", "00")
            .containsEntry("x-ph-business-success", "true")
            .containsEntry("x-ph-dim-customer_code", "custA")
            .containsEntry("x-ph-dim-segment", "retail");
    }

    @Test
    void workerConcatenatesBaseUrlAndMessagePath() throws Exception {
        ProcessorWorkerProperties properties = newProcessorWorkerProperties();
        properties.setConfig(processorConfig("http://sut/api"));
        ProcessorHttpClient httpClient = mock(ProcessorHttpClient.class);
        Clock clock = Clock.fixed(Instant.parse("2024-02-02T00:00:00Z"), ZoneOffset.UTC);
        ProcessorWorkerImpl worker = new ProcessorWorkerImpl(MAPPER, httpClient, clock, new io.pockethive.templating.PebbleTemplateRenderer(io.pockethive.templating.api.DisabledSequenceAccess.INSTANCE), new RedisSequenceProperties());
        ProcessorWorkerConfig config = processorRuntimeConfig("http://sut/api");
        TestWorkerContext context = new TestWorkerContext(config);

        AtomicReference<ClassicHttpRequest> requestRef = new AtomicReference<>();
        when(httpClient.execute(any(ClassicHttpRequest.class), any(HttpClientResponseHandler.class), any(ProcessorWorkerConfig.class))).thenAnswer(invocation -> {
            ClassicHttpRequest request = invocation.getArgument(0, ClassicHttpRequest.class);
            HttpClientResponseHandler<?> handler = invocation.getArgument(1, HttpClientResponseHandler.class);
            requestRef.set(request);
            BasicClassicHttpResponse response = new BasicClassicHttpResponse(200, "OK");
            response.setEntity(new StringEntity("", java.nio.charset.StandardCharsets.UTF_8));
            return handler.handleResponse(response);
        });

        WorkItem inbound = inboundItem(Map.of("path", "/test"));

        worker.onMessage(inbound, context);

        ClassicHttpRequest request = requestRef.get();
        assertThat(request).isNotNull();
        assertThat(request.getUri()).isEqualTo(URI.create("http://sut/api/test"));
    }

    @Test
    void workerTracksRollingMetricsAcrossCalls() throws Exception {
        ProcessorWorkerProperties properties = newProcessorWorkerProperties();
        properties.setConfig(processorConfig("http://sut"));
        ProcessorHttpClient httpClient = mock(ProcessorHttpClient.class);
        SequenceClock clock = new SequenceClock(0, 50, 100, 250);
        ProcessorWorkerImpl worker = new ProcessorWorkerImpl(MAPPER, httpClient, clock, new io.pockethive.templating.PebbleTemplateRenderer(io.pockethive.templating.api.DisabledSequenceAccess.INSTANCE), new RedisSequenceProperties());
        ProcessorWorkerConfig config = processorRuntimeConfig("http://sut");
        TestWorkerContext context = new TestWorkerContext(config);

        AtomicInteger invocation = new AtomicInteger();
        when(httpClient.execute(any(ClassicHttpRequest.class), any(HttpClientResponseHandler.class), any(ProcessorWorkerConfig.class))).thenAnswer(invocationOnMock -> {
            HttpClientResponseHandler<?> handler = invocationOnMock.getArgument(1, HttpClientResponseHandler.class);
            if (invocation.getAndIncrement() == 0) {
                BasicClassicHttpResponse response = new BasicClassicHttpResponse(200, "OK");
                response.setEntity(new StringEntity("ok", java.nio.charset.StandardCharsets.UTF_8));
                return handler.handleResponse(response);
            }
            BasicClassicHttpResponse response = new BasicClassicHttpResponse(502, "Bad Gateway");
            response.setEntity(new StringEntity("bad", java.nio.charset.StandardCharsets.UTF_8));
            return handler.handleResponse(response);
        });

        WorkItem inbound = inboundItem(Map.of("path", "/metrics"));

        WorkItem first = worker.onMessage(inbound, context);
        assertThat(first).isNotNull();
        assertThat(first.stepHeaders())
                .containsEntry("x-ph-processor-duration-ms", "50")
                .containsEntry("x-ph-processor-success", "true")
                .containsEntry("x-ph-processor-status", "200");

        WorkItem second = worker.onMessage(inbound, context);
        assertThat(second).isNotNull();
        assertThat(second.stepHeaders())
                .containsEntry("x-ph-processor-duration-ms", "150")
                .containsEntry("x-ph-processor-success", "false")
                .containsEntry("x-ph-processor-status", "502");

        Map<String, Object> status = context.statusData();
        assertThat(status)
                .containsEntry("transactions", 2L);
        assertThat((Double) status.get("successRatio")).isEqualTo(0.5);
        assertThat((Double) status.get("avgLatencyMs")).isEqualTo(100.0);
    }


    @Test
    void workerFailsWhenRuntimeConfigMissing() throws Exception {
        ProcessorWorkerProperties properties = newProcessorWorkerProperties();
        ProcessorHttpClient httpClient = mock(ProcessorHttpClient.class);
        Clock clock = Clock.fixed(Instant.parse("2024-01-01T00:00:00Z"), ZoneOffset.UTC);
        ProcessorWorkerImpl worker = new ProcessorWorkerImpl(MAPPER, httpClient, clock, new io.pockethive.templating.PebbleTemplateRenderer(io.pockethive.templating.api.DisabledSequenceAccess.INSTANCE), new RedisSequenceProperties());
        TestWorkerContext context = new TestWorkerContext(null);

        WorkItem inbound = inboundItem(Map.of("path", "/defaults"));

        assertThatThrownBy(() -> worker.onMessage(inbound, context))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("Missing runtime config for " + ProcessorWorkerConfig.class.getName());
        verify(httpClient, never()).execute(any(ClassicHttpRequest.class), any(HttpClientResponseHandler.class), any(ProcessorWorkerConfig.class));
    }

    @Test
    void workerRejectsBlankBaseUrlDuringConfigBinding() {
        ProcessorWorkerProperties properties = newProcessorWorkerProperties();

        assertThatThrownBy(() -> properties.setConfig(processorConfig("")))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("Unable to bind worker config for role 'processor'")
            .hasRootCauseMessage("baseUrl must not be blank");
    }

    @Test
    void workerRejectsBlankRuntimeBaseUrlBeforeProcessing() {
        assertThatThrownBy(() -> processorRuntimeConfig(" "))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("baseUrl must not be blank");
    }

    @Test
    void workerEmitsTcpResultEnvelope() throws Exception {
        ProcessorWorkerProperties properties = newProcessorWorkerProperties();
        properties.setConfig(processorConfig("tcp://tcp.example:9100"));
        ProcessorHttpClient httpClient = mock(ProcessorHttpClient.class);
        Clock clock = Clock.systemUTC();
        ProcessorWorkerImpl worker = new ProcessorWorkerImpl(MAPPER, httpClient, clock, new io.pockethive.templating.PebbleTemplateRenderer(io.pockethive.templating.api.DisabledSequenceAccess.INSTANCE), new RedisSequenceProperties());
        injectGlobalTcpTransport(worker, new TcpTransport() {
            @Override
            public TcpResponse execute(TcpRequest request, TcpBehavior behavior) {
                return new TcpResponse(200, "pong".getBytes(java.nio.charset.StandardCharsets.UTF_8), 0L);
            }

            @Override
            public void close() {
            }
        });
        ProcessorWorkerConfig config = processorRuntimeConfig("tcp://tcp.example:9100");
        TestWorkerContext context = new TestWorkerContext(config);

        WorkItem inbound = inboundTcpItem("request_response", "ping");
        WorkItem result = worker.onMessage(inbound, context);

        assertThat(result).isNotNull();
        JsonNode payload = MAPPER.readTree(result.asString());
        assertThat(payload.path("kind").asText()).isEqualTo("tcp.result");
        assertThat(payload.path("request").path("transport").asText()).isEqualTo("tcp");
        assertThat(payload.path("request").path("scheme").asText()).isEqualTo("tcp");
        assertThat(payload.path("request").path("method").asText()).isEqualTo("REQUEST_RESPONSE");
        assertThat(payload.path("request").path("configuredTarget").asText()).isEqualTo("tcp://tcp.example:9100");
        assertThat(payload.path("request").path("endpoint").asText()).isEqualTo("tcp://tcp.example:9100");
        assertThat(payload.path("outcome").path("type").asText()).isEqualTo("tcp_response");
        assertThat(payload.path("outcome").path("status").asInt()).isEqualTo(200);
        assertThat(payload.path("outcome").path("body").asText()).isEqualTo("pong");
        assertThat(result.stepHeaders())
            .containsEntry("x-ph-processor-success", "true")
            .containsEntry("x-ph-processor-status", "200");
        verify(httpClient, never()).execute(any(ClassicHttpRequest.class), any(HttpClientResponseHandler.class), any(ProcessorWorkerConfig.class));
    }

    @Test
    void workerAppliesTcpAuthApplicationsAndMtlsTransportOptions(@TempDir Path scenarioRoot) throws Exception {
        Files.writeString(scenarioRoot.resolve("authProfiles.yaml"), """
            profiles:
              tcp-hmac:
                type: HMAC_SIGNATURE
                storage:
                  mode: NONE
                secretKey: signing-secret
              mtls:
                type: TLS_CLIENT_CERT
                storage:
                  mode: NONE
                keyStorePath: "{{ sut.endpoints['certs'].baseUrl }}/client.p12"
                keyStorePassword: changeit
                keyStoreType: PKCS12
            """);
        ProcessorWorkerProperties properties = newProcessorWorkerProperties();
        properties.setConfig(processorConfig("tcp://tcp.example:9100"));
        ProcessorHttpClient httpClient = mock(ProcessorHttpClient.class);
        ProcessorWorkerImpl worker = new ProcessorWorkerImpl(MAPPER, httpClient, Clock.systemUTC(), new io.pockethive.templating.PebbleTemplateRenderer(io.pockethive.templating.api.DisabledSequenceAccess.INSTANCE), new RedisSequenceProperties());
        AtomicReference<TcpRequest> capturedRequest = new AtomicReference<>();
        injectGlobalTransport(worker, "TCP", new TcpTransport() {
            @Override
            public TcpResponse execute(TcpRequest request, TcpBehavior behavior) {
                capturedRequest.set(request);
                return new TcpResponse(200, "pong".getBytes(java.nio.charset.StandardCharsets.UTF_8), 0L);
            }

            @Override
            public void close() {
            }
        });
        ProcessorWorkerConfig config = processorRuntimeConfig(
            "tcp://tcp.example:9100",
            Map.of("authProfile", Map.of("sut", Map.of(
                "id", "tcp-sut",
                "endpoints", Map.of("certs", Map.of("baseUrl", "/certs"))))));
        TestWorkerContext context = new TestWorkerContext(config);
        WorkerInfo info = new WorkerInfo("ingress", "swarm", "ingress-instance", null, null);
        WorkItem inbound = WorkItem.json(info, TcpRequestEnvelope.of(new io.pockethive.work.api.TcpRequest(
            "request_response",
            "ping",
            Map.of("X-Test", "true"),
            null,
            1024,
            List.of(
                new AuthRef("mtls", AuthApplyAs.MTLS_CLIENT_CERT, null, null, null),
                new AuthRef("tcp-hmac", AuthApplyAs.HMAC_PAYLOAD_FIELD, null, null, "mac")
            )
        ))).build();

        withScenarioRoot(scenarioRoot, () -> worker.onMessage(inbound, context));

        TcpRequest request = capturedRequest.get();
        assertThat(request).isNotNull();
        assertThat(new String(request.payload(), java.nio.charset.StandardCharsets.UTF_8))
            .matches("ping\\nmac=[0-9a-f]{64}");
        assertThat(request.options())
            .containsEntry("ssl", true)
            .containsEntry("keyStorePath", "/certs/client.p12")
            .containsEntry("keyStorePassword", "changeit")
            .containsEntry("keyStoreType", "PKCS12");
        assertThat(request.options()).doesNotContainKey("Authorization");
        verify(httpClient, never()).execute(any(ClassicHttpRequest.class), any(HttpClientResponseHandler.class), any(ProcessorWorkerConfig.class));
    }

    @Test
    void workerEmitsIso8583ResultEnvelope() throws Exception {
        byte[] requestPayload = hex("0200A1B2C3D4");
        byte[] responsePayload = hex("0210CAFEBABE");
        try (IsoTestServer server = new IsoTestServer(responsePayload)) {
            server.start();

            ProcessorWorkerProperties properties = newProcessorWorkerProperties();
            properties.setConfig(processorConfig("tcp://127.0.0.1:" + server.port()));
            ProcessorHttpClient httpClient = mock(ProcessorHttpClient.class);
            Clock clock = Clock.fixed(Instant.parse("2024-02-20T12:00:00Z"), ZoneOffset.UTC);
            ProcessorWorkerImpl worker = new ProcessorWorkerImpl(MAPPER, httpClient, clock, new io.pockethive.templating.PebbleTemplateRenderer(io.pockethive.templating.api.DisabledSequenceAccess.INSTANCE), new RedisSequenceProperties());
            ProcessorWorkerConfig config = processorRuntimeConfig("tcp://127.0.0.1:" + server.port());
            TestWorkerContext context = new TestWorkerContext(config);

            WorkItem inbound = inboundIsoItem("MC_2BYTE_LEN_BIN_BITMAP", "RAW_HEX", "0200A1B2C3D4");
            WorkItem result = worker.onMessage(inbound, context);

            assertThat(result).isNotNull();
            JsonNode payload = MAPPER.readTree(result.asString());
            assertThat(payload.path("kind").asText()).isEqualTo("iso8583.result");
            assertThat(payload.path("request").path("transport").asText()).isEqualTo("iso8583");
            assertThat(payload.path("request").path("scheme").asText()).isEqualTo("tcp");
            assertThat(payload.path("request").path("method").asText()).isEqualTo("SEND");
            assertThat(payload.path("request").path("wireProfileId").asText()).isEqualTo("MC_2BYTE_LEN_BIN_BITMAP");
            assertThat(payload.path("request").path("payloadAdapter").asText()).isEqualTo("RAW_HEX");
            assertThat(payload.path("request").path("payloadBytes").asInt()).isEqualTo(requestPayload.length);
            assertThat(payload.path("outcome").path("type").asText()).isEqualTo("iso8583_response");
            assertThat(payload.path("outcome").path("status").asInt()).isEqualTo(200);
            assertThat(payload.path("outcome").path("responseHex").asText()).isEqualTo("0210CAFEBABE");
            assertThat(result.stepHeaders())
                .containsEntry("x-ph-processor-success", "true")
                .containsEntry("x-ph-processor-status", "200");
            assertThat(server.awaitHandled()).isTrue();
            assertThat(server.lastRequestPayload()).containsExactly(requestPayload);
            verify(httpClient, never()).execute(any(ClassicHttpRequest.class), any(HttpClientResponseHandler.class), any(ProcessorWorkerConfig.class));
        }
    }

    @Test
    void workerAppliesIso8583MacAuthBeforeFraming(@TempDir Path scenarioRoot) throws Exception {
        Files.writeString(scenarioRoot.resolve("authProfiles.yaml"), """
            profiles:
              iso-mac:
                type: ISO8583_MAC
                storage:
                  mode: NONE
                macKey: iso-secret
            """);
        ProcessorWorkerProperties properties = newProcessorWorkerProperties();
        properties.setConfig(processorConfig("tcp://iso.example:5000"));
        ProcessorHttpClient httpClient = mock(ProcessorHttpClient.class);
        ProcessorWorkerImpl worker = new ProcessorWorkerImpl(MAPPER, httpClient, Clock.systemUTC(), new io.pockethive.templating.PebbleTemplateRenderer(io.pockethive.templating.api.DisabledSequenceAccess.INSTANCE), new RedisSequenceProperties());
        AtomicReference<TcpRequest> capturedRequest = new AtomicReference<>();
        injectGlobalTransport(worker, "ISO8583", new TcpTransport() {
            @Override
            public TcpResponse execute(TcpRequest request, TcpBehavior behavior) {
                capturedRequest.set(request);
                return new TcpResponse(200, hex("0210CAFEBABE"), 0L);
            }

            @Override
            public void close() {
            }
        });
        ProcessorWorkerConfig config = processorRuntimeConfig("tcp://iso.example:5000");
        TestWorkerContext context = new TestWorkerContext(config);
        WorkerInfo info = new WorkerInfo("ingress", "swarm", "ingress-instance", null, null);
        WorkItem inbound = WorkItem.json(info, Iso8583RequestEnvelope.of(new Iso8583Request(
            "MC_2BYTE_LEN_BIN_BITMAP",
            "RAW_HEX",
            "0200A1B2C3D4",
            Map.of(),
            null,
            List.of(new AuthRef("iso-mac", AuthApplyAs.ISO8583_MAC_FIELD, null, null, null))
        ))).build();

        WorkItem result = withScenarioRoot(scenarioRoot, () -> worker.onMessage(inbound, context));

        TcpRequest request = capturedRequest.get();
        assertThat(request).isNotNull();
        byte[] framed = request.payload();
        int length = ((framed[0] & 0xFF) << 8) | (framed[1] & 0xFF);
        assertThat(length).isEqualTo(38);
        assertThat(framed).hasSize(40);
        assertThat(Arrays.copyOfRange(framed, 2, 8)).containsExactly(hex("0200A1B2C3D4"));
        JsonNode payload = MAPPER.readTree(result.asString());
        assertThat(payload.path("request").path("payloadBytes").asInt()).isEqualTo(38);
        verify(httpClient, never()).execute(any(ClassicHttpRequest.class), any(HttpClientResponseHandler.class), any(ProcessorWorkerConfig.class));
    }

    @Test
    void workerExtractsOutcomeHeadersFromIso8583ResultRules() throws Exception {
        byte[] requestPayload = hex("0200A1B2C3D4");
        byte[] responsePayload = hex("0210CAFEBABE");
        try (IsoTestServer server = new IsoTestServer(responsePayload)) {
            server.start();

            ProcessorWorkerProperties properties = newProcessorWorkerProperties();
            properties.setConfig(processorConfig("tcp://127.0.0.1:" + server.port()));
            ProcessorHttpClient httpClient = mock(ProcessorHttpClient.class);
            ProcessorWorkerImpl worker = new ProcessorWorkerImpl(MAPPER, httpClient, Clock.systemUTC(), new io.pockethive.templating.PebbleTemplateRenderer(io.pockethive.templating.api.DisabledSequenceAccess.INSTANCE), new RedisSequenceProperties());
            ProcessorWorkerConfig config = processorRuntimeConfig("tcp://127.0.0.1:" + server.port());
            TestWorkerContext context = new TestWorkerContext(config);

            ResultRules rules = new ResultRules(
                new ResultRules.ValueExtractor(ResultRules.Source.RESPONSE_BODY, "0210([A-F0-9]{2})", null),
                "^(CA)$",
                List.of(
                    new ResultRules.DimensionExtractor("segment", ResultRules.Source.REQUEST_HEADER, "(.+)", "X-Segment")
                )
            );

            WorkItem inbound = WorkItem.json(context.info(), Iso8583RequestEnvelope.of(
                new Iso8583Request(
                    "MC_2BYTE_LEN_BIN_BITMAP",
                    "RAW_HEX",
                    "0200A1B2C3D4",
                    Map.of("X-Segment", "retail"),
                    null
                ),
                rules
            )).build();

            WorkItem result = worker.onMessage(inbound, context);

            assertThat(result).isNotNull();
            assertThat(result.stepHeaders())
                .containsEntry("x-ph-business-code", "CA")
                .containsEntry("x-ph-business-success", "true")
                .containsEntry("x-ph-dim-segment", "retail");
            assertThat(server.awaitHandled()).isTrue();
            assertThat(server.lastRequestPayload()).containsExactly(requestPayload);
            verify(httpClient, never()).execute(any(ClassicHttpRequest.class), any(HttpClientResponseHandler.class), any(ProcessorWorkerConfig.class));
        }
    }

    @Test
    void workerExtractsOutcomeHeadersFromTcpResultRules() throws Exception {
        ProcessorWorkerProperties properties = newProcessorWorkerProperties();
        properties.setConfig(processorConfig("tcp://tcp.example:9100"));
        ProcessorHttpClient httpClient = mock(ProcessorHttpClient.class);
        ProcessorWorkerImpl worker = new ProcessorWorkerImpl(MAPPER, httpClient, Clock.systemUTC(), new io.pockethive.templating.PebbleTemplateRenderer(io.pockethive.templating.api.DisabledSequenceAccess.INSTANCE), new RedisSequenceProperties());
        injectGlobalTcpTransport(worker, new TcpTransport() {
            @Override
            public TcpResponse execute(TcpRequest request, TcpBehavior behavior) {
                return new TcpResponse(200, "pong".getBytes(java.nio.charset.StandardCharsets.UTF_8), 0L);
            }

            @Override
            public void close() {
            }
        });
        ProcessorWorkerConfig config = processorRuntimeConfig("tcp://tcp.example:9100");
        TestWorkerContext context = new TestWorkerContext(config);

        ResultRules rules = new ResultRules(
            new ResultRules.ValueExtractor(ResultRules.Source.RESPONSE_BODY, "^(pong)$", null),
            "^(pong)$",
            List.of(
                new ResultRules.DimensionExtractor("segment", ResultRules.Source.REQUEST_HEADER, "(.+)", "X-Segment")
            )
        );

        WorkerInfo info = new WorkerInfo("ingress", "swarm", "ingress-instance", null, null);
        WorkItem inbound = WorkItem.json(info, TcpRequestEnvelope.of(
            new io.pockethive.work.api.TcpRequest(
                "request_response",
                "ping",
                Map.of("X-Segment", "retail"),
                null,
                1024
            ),
            rules
        )).build();

        WorkItem result = worker.onMessage(inbound, context);

        assertThat(result).isNotNull();
        assertThat(result.stepHeaders())
            .containsEntry("x-ph-business-code", "pong")
            .containsEntry("x-ph-business-success", "true")
            .containsEntry("x-ph-dim-segment", "retail");
        verify(httpClient, never()).execute(any(ClassicHttpRequest.class), any(HttpClientResponseHandler.class), any(ProcessorWorkerConfig.class));
    }

    @Test
    void workerFailsLoudOnInvalidResultRulesRegex() throws Exception {
        ProcessorWorkerProperties properties = newProcessorWorkerProperties();
        properties.setConfig(processorConfig("tcp://tcp.example:9100"));
        ProcessorHttpClient httpClient = mock(ProcessorHttpClient.class);
        ProcessorWorkerImpl worker = new ProcessorWorkerImpl(MAPPER, httpClient, Clock.systemUTC(), new io.pockethive.templating.PebbleTemplateRenderer(io.pockethive.templating.api.DisabledSequenceAccess.INSTANCE), new RedisSequenceProperties());
        injectGlobalTcpTransport(worker, new TcpTransport() {
            @Override
            public TcpResponse execute(TcpRequest request, TcpBehavior behavior) {
                return new TcpResponse(200, "pong".getBytes(java.nio.charset.StandardCharsets.UTF_8), 0L);
            }

            @Override
            public void close() {
            }
        });

        ResultRules rules = new ResultRules(
            new ResultRules.ValueExtractor(ResultRules.Source.RESPONSE_BODY, "(", null),
            null,
            List.of()
        );

        WorkerInfo info = new WorkerInfo("ingress", "swarm", "ingress-instance", null, null);
        WorkItem inbound = WorkItem.json(info, TcpRequestEnvelope.of(
            new io.pockethive.work.api.TcpRequest("request_response", "ping", Map.of(), null, 1024),
            rules
        )).build();

        assertThatThrownBy(() -> worker.onMessage(inbound, new TestWorkerContext(
            processorRuntimeConfig("tcp://tcp.example:9100")
        )))
            .isInstanceOf(java.util.regex.PatternSyntaxException.class);
    }

    @Test
    void workerFailsLoudWhenHeaderSourceIsMissingHeaderName() throws Exception {
        ProcessorWorkerProperties properties = newProcessorWorkerProperties();
        properties.setConfig(processorConfig("tcp://tcp.example:9100"));
        ProcessorHttpClient httpClient = mock(ProcessorHttpClient.class);
        ProcessorWorkerImpl worker = new ProcessorWorkerImpl(MAPPER, httpClient, Clock.systemUTC(), new io.pockethive.templating.PebbleTemplateRenderer(io.pockethive.templating.api.DisabledSequenceAccess.INSTANCE), new RedisSequenceProperties());
        injectGlobalTcpTransport(worker, new TcpTransport() {
            @Override
            public TcpResponse execute(TcpRequest request, TcpBehavior behavior) {
                return new TcpResponse(200, "pong".getBytes(java.nio.charset.StandardCharsets.UTF_8), 0L);
            }

            @Override
            public void close() {
            }
        });

        ResultRules rules = new ResultRules(
            new ResultRules.ValueExtractor(ResultRules.Source.RESPONSE_BODY, "^(pong)$", null),
            null,
            List.of(
                new ResultRules.DimensionExtractor("segment", ResultRules.Source.REQUEST_HEADER, "(.+)", null)
            )
        );

        WorkerInfo info = new WorkerInfo("ingress", "swarm", "ingress-instance", null, null);
        WorkItem inbound = WorkItem.json(info, TcpRequestEnvelope.of(
            new io.pockethive.work.api.TcpRequest("request_response", "ping", Map.of("X-Segment", "retail"), null, 1024),
            rules
        )).build();

        assertThatThrownBy(() -> worker.onMessage(inbound, new TestWorkerContext(
            processorRuntimeConfig("tcp://tcp.example:9100")
        )))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("header must not be blank");
    }

    @Test
    void workerFailsLoudOnDuplicateDimensionsAfterNormalization() throws Exception {
        ProcessorWorkerProperties properties = newProcessorWorkerProperties();
        properties.setConfig(processorConfig("tcp://tcp.example:9100"));
        ProcessorHttpClient httpClient = mock(ProcessorHttpClient.class);
        ProcessorWorkerImpl worker = new ProcessorWorkerImpl(MAPPER, httpClient, Clock.systemUTC(), new io.pockethive.templating.PebbleTemplateRenderer(io.pockethive.templating.api.DisabledSequenceAccess.INSTANCE), new RedisSequenceProperties());
        injectGlobalTcpTransport(worker, new TcpTransport() {
            @Override
            public TcpResponse execute(TcpRequest request, TcpBehavior behavior) {
                return new TcpResponse(200, "pong".getBytes(java.nio.charset.StandardCharsets.UTF_8), 0L);
            }

            @Override
            public void close() {
            }
        });

        ResultRules rules = new ResultRules(
            new ResultRules.ValueExtractor(ResultRules.Source.RESPONSE_BODY, "^(pong)$", null),
            null,
            List.of(
                new ResultRules.DimensionExtractor("a b", ResultRules.Source.REQUEST_BODY, "^(ping)$", null),
                new ResultRules.DimensionExtractor("a-b", ResultRules.Source.REQUEST_BODY, "^(ping)$", null)
            )
        );

        WorkerInfo info = new WorkerInfo("ingress", "swarm", "ingress-instance", null, null);
        WorkItem inbound = WorkItem.json(info, TcpRequestEnvelope.of(
            new io.pockethive.work.api.TcpRequest("request_response", "ping", Map.of(), null, 1024),
            rules
        )).build();

        assertThatThrownBy(() -> worker.onMessage(inbound, new TestWorkerContext(
            processorRuntimeConfig("tcp://tcp.example:9100")
        )))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("Duplicate ResultRules dimension after normalization");
    }

    @Test
    void workerRejectsIso8583RawHexPayloadContainingWhitespace() throws Exception {
        ProcessorWorkerProperties properties = newProcessorWorkerProperties();
        properties.setConfig(processorConfig("tcp://127.0.0.1:6036"));
        ProcessorHttpClient httpClient = mock(ProcessorHttpClient.class);
        ProcessorWorkerImpl worker = new ProcessorWorkerImpl(MAPPER, httpClient, Clock.systemUTC(), new io.pockethive.templating.PebbleTemplateRenderer(io.pockethive.templating.api.DisabledSequenceAccess.INSTANCE), new RedisSequenceProperties());
        ProcessorWorkerConfig config = processorRuntimeConfig("tcp://127.0.0.1:6036");
        TestWorkerContext context = new TestWorkerContext(config);

        WorkItem inbound = inboundIsoItem("MC_2BYTE_LEN_BIN_BITMAP", "RAW_HEX", "02 00");

        assertThatThrownBy(() -> worker.onMessage(inbound, context))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("must not contain whitespace");
        verify(httpClient, never()).execute(any(ClassicHttpRequest.class), any(HttpClientResponseHandler.class), any(ProcessorWorkerConfig.class));
    }

    @Test
    void workerRejectsUnsupportedIso8583PayloadAdapter() throws Exception {
        ProcessorWorkerProperties properties = newProcessorWorkerProperties();
        properties.setConfig(processorConfig("tcp://127.0.0.1:6036"));
        ProcessorHttpClient httpClient = mock(ProcessorHttpClient.class);
        ProcessorWorkerImpl worker = new ProcessorWorkerImpl(MAPPER, httpClient, Clock.systemUTC(), new io.pockethive.templating.PebbleTemplateRenderer(io.pockethive.templating.api.DisabledSequenceAccess.INSTANCE), new RedisSequenceProperties());
        ProcessorWorkerConfig config = processorRuntimeConfig("tcp://127.0.0.1:6036");
        TestWorkerContext context = new TestWorkerContext(config);

        WorkItem inbound = inboundIsoItem("MC_2BYTE_LEN_BIN_BITMAP", "UNSUPPORTED_ADAPTER", "<fields/>");

        assertThatThrownBy(() -> worker.onMessage(inbound, context))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("Unsupported ISO8583 payloadAdapter: UNSUPPORTED_ADAPTER");
        verify(httpClient, never()).execute(any(ClassicHttpRequest.class), any(HttpClientResponseHandler.class), any(ProcessorWorkerConfig.class));
    }

    @Test
    void workerRetriesIso8583WhenTcpRetryConfigured() throws Exception {
        byte[] responsePayload = hex("0210A0B1C2D3");
        try (IsoTestServer server = new IsoTestServer(responsePayload, 1)) {
            server.start();

            ProcessorWorkerProperties properties = newProcessorWorkerProperties();
            properties.setConfig(processorConfig("tcp://127.0.0.1:" + server.port()));
            ProcessorHttpClient httpClient = mock(ProcessorHttpClient.class);
            ProcessorWorkerImpl worker = new ProcessorWorkerImpl(MAPPER, httpClient, Clock.systemUTC(), new io.pockethive.templating.PebbleTemplateRenderer(io.pockethive.templating.api.DisabledSequenceAccess.INSTANCE), new RedisSequenceProperties());

            TcpTransportConfig transport = new TcpTransportConfig(
                "socket",
                2000,
                3000,
                8192,
                true,
                4,
                true,
                false,
                TcpTransportConfig.ConnectionReuse.NONE,
                1
            );
            ProcessorWorkerConfig config = processorRuntimeConfig("tcp://127.0.0.1:" + server.port(), transport);

            WorkItem inbound = inboundIsoItem("MC_2BYTE_LEN_BIN_BITMAP", "RAW_HEX", "0200A1B2C3D4");
            WorkItem result = worker.onMessage(inbound, new TestWorkerContext(config));

            assertThat(result).isNotNull();
            JsonNode payload = MAPPER.readTree(result.asString());
            assertThat(payload.path("kind").asText()).isEqualTo("iso8583.result");
            assertThat(payload.path("outcome").path("status").asInt()).isEqualTo(200);
            assertThat(payload.path("outcome").path("responseHex").asText()).isEqualTo("0210A0B1C2D3");
            assertThat(server.awaitHandled()).isTrue();
            assertThat(server.connectionAttempts()).isEqualTo(2);
            verify(httpClient, never()).execute(any(ClassicHttpRequest.class), any(HttpClientResponseHandler.class), any(ProcessorWorkerConfig.class));
        }
    }

    @Test
    void workerRejectsUnknownIso8583WireProfile() throws Exception {
        ProcessorWorkerProperties properties = newProcessorWorkerProperties();
        properties.setConfig(processorConfig("tcp://127.0.0.1:6036"));
        ProcessorHttpClient httpClient = mock(ProcessorHttpClient.class);
        ProcessorWorkerImpl worker = new ProcessorWorkerImpl(MAPPER, httpClient, Clock.systemUTC(), new io.pockethive.templating.PebbleTemplateRenderer(io.pockethive.templating.api.DisabledSequenceAccess.INSTANCE), new RedisSequenceProperties());
        ProcessorWorkerConfig config = processorRuntimeConfig("tcp://127.0.0.1:6036");
        TestWorkerContext context = new TestWorkerContext(config);

        WorkItem inbound = inboundIsoItem("UNKNOWN_PROFILE", "RAW_HEX", "0102");

        assertThatThrownBy(() -> worker.onMessage(inbound, context))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("Unsupported ISO8583 wireProfileId: UNKNOWN_PROFILE");
        verify(httpClient, never()).execute(any(ClassicHttpRequest.class), any(HttpClientResponseHandler.class), any(ProcessorWorkerConfig.class));
    }

    @Test
    void workerRejectsBlankTcpBaseUrlDuringConfigBinding() {
        ProcessorWorkerProperties properties = newProcessorWorkerProperties();

        assertThatThrownBy(() -> properties.setConfig(processorConfig("")))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("Unable to bind worker config for role 'processor'")
            .hasRootCauseMessage("baseUrl must not be blank");
    }

    @Test
    void workerRejectsLegacyPayloadWithoutKind() throws Exception {
        ProcessorWorkerProperties properties = newProcessorWorkerProperties();
        properties.setConfig(processorConfig("http://sut"));
        ProcessorHttpClient httpClient = mock(ProcessorHttpClient.class);
        Clock clock = Clock.systemUTC();
        ProcessorWorkerImpl worker = new ProcessorWorkerImpl(MAPPER, httpClient, clock, new io.pockethive.templating.PebbleTemplateRenderer(io.pockethive.templating.api.DisabledSequenceAccess.INSTANCE), new RedisSequenceProperties());
        ProcessorWorkerConfig config = processorRuntimeConfig("http://sut");
        TestWorkerContext context = new TestWorkerContext(config);

        WorkItem legacyInbound = WorkItem.json(
            new WorkerInfo("ingress", "swarm", "ingress-instance", null, null),
            Map.of("path", "/legacy", "method", "GET")
        ).build();

        assertThatThrownBy(() -> worker.onMessage(legacyInbound, context))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("Missing request kind");
        verify(httpClient, never()).execute(any(ClassicHttpRequest.class), any(HttpClientResponseHandler.class), any(ProcessorWorkerConfig.class));
    }


    private WorkItem invokeThroughObservabilityInterceptor(ProcessorWorkerImpl worker,
                                                           TestWorkerContext context,
                                                           WorkItem inbound) throws Exception {
        WorkerDefinition definition = processorDefinition();
        WorkerObservabilityInterceptor interceptor = new WorkerObservabilityInterceptor();
        WorkerState state = instantiateWorkerState(definition);
        WorkerInvocationContext invocationContext = instantiateInvocationContext(definition, state, context, inbound);
        return interceptor.intercept(invocationContext, invocation ->
                worker.onMessage(invocation.message(), invocation.workerContext()));
    }

    private static Map<String, Object> processorConfig(String baseUrl) {
        return Map.of(
            "baseUrl", baseUrl,
            "mode", ProcessorWorkerConfig.Mode.THREAD_COUNT.name(),
            "threadCount", 1
        );
    }

    private static ProcessorWorkerConfig processorRuntimeConfig(String baseUrl) {
        return processorRuntimeConfig(baseUrl, null, null, Map.of());
    }

    private static ProcessorWorkerConfig processorRuntimeConfig(String baseUrl, Boolean sslVerify) {
        return processorRuntimeConfig(baseUrl, sslVerify, null, Map.of());
    }

    private static ProcessorWorkerConfig processorRuntimeConfig(String baseUrl, TcpTransportConfig tcpTransport) {
        return processorRuntimeConfig(baseUrl, null, tcpTransport, Map.of());
    }

    private static ProcessorWorkerConfig processorRuntimeConfig(String baseUrl, Map<String, Object> privateConfig) {
        return processorRuntimeConfig(baseUrl, null, null, privateConfig);
    }

    private static ProcessorWorkerConfig processorRuntimeConfig(
        String baseUrl,
        Boolean sslVerify,
        TcpTransportConfig tcpTransport,
        Map<String, Object> privateConfig
    ) {
        return new ProcessorWorkerConfig(
            baseUrl,
            ProcessorWorkerConfig.Mode.THREAD_COUNT,
            1,
            null,
            null,
            null,
            null,
            sslVerify,
            tcpTransport,
            privateConfig
        );
    }

    private static WorkItem inboundItem(Map<String, Object> payload) {
        WorkerInfo info = new WorkerInfo("ingress", "swarm", "ingress-instance", null, null);
        return WorkItem.json(info, HttpRequestEnvelope.of(new HttpRequest(
            payload.containsKey("method") ? String.valueOf(payload.get("method")) : "GET",
            payload.containsKey("path") ? String.valueOf(payload.get("path")) : "/",
            headersMap(payload.get("headers")),
            payload.get("body")
        ))).build();
    }

    private static WorkItem inboundTcpItem(String behavior, String body) {
        WorkerInfo info = new WorkerInfo("ingress", "swarm", "ingress-instance", null, null);
        return WorkItem.json(info, TcpRequestEnvelope.of(new io.pockethive.work.api.TcpRequest(
            behavior,
            body,
            Map.of(),
            null,
            1024
        ))).build();
    }

    private static WorkItem inboundIsoItem(String wireProfileId, String payloadAdapter, String payload) {
        return inboundIsoItem(wireProfileId, payloadAdapter, payload, Map.of());
    }

    private static WorkItem inboundIsoItem(String wireProfileId,
                                           String payloadAdapter,
                                           String payload,
                                           Map<String, String> headers) {
        WorkerInfo info = new WorkerInfo("ingress", "swarm", "ingress-instance", null, null);
        return WorkItem.json(info, Iso8583RequestEnvelope.of(new Iso8583Request(
            wireProfileId,
            payloadAdapter,
            payload,
            headers,
            null
        ))).build();
    }

    private static byte[] hex(String value) {
        return java.util.HexFormat.of().parseHex(value);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, String> headersMap(Object rawHeaders) {
        if (!(rawHeaders instanceof Map<?, ?> headers)) {
            return Map.of();
        }
        Map<String, String> normalized = new LinkedHashMap<>();
        headers.forEach((key, value) -> {
            if (key != null && value != null) {
                normalized.put(String.valueOf(key), String.valueOf(value));
            }
        });
        return normalized;
    }

    @SuppressWarnings("unchecked")
    private static void injectGlobalTcpTransport(ProcessorWorkerImpl worker, TcpTransport transport)
        throws ReflectiveOperationException {
        injectGlobalTransport(worker, "TCP", transport);
    }

    @SuppressWarnings("unchecked")
    private static void injectGlobalTransport(ProcessorWorkerImpl worker, String protocol, TcpTransport transport)
        throws ReflectiveOperationException {
        Field protocolHandlersField = ProcessorWorkerImpl.class.getDeclaredField("protocolHandlers");
        protocolHandlersField.setAccessible(true);
        Map<String, Object> protocolHandlers = (Map<String, Object>) protocolHandlersField.get(worker);
        Object tcpHandler = protocolHandlers.get(protocol);
        if (tcpHandler == null) {
            throw new IllegalStateException(protocol + " handler not registered");
        }

        Field runtimeField = tcpHandler.getClass().getDeclaredField("transportRuntime");
        runtimeField.setAccessible(true);
        var runtime = (io.pockethive.processor.transport.TcpTransportRuntime) runtimeField.get(tcpHandler);
        runtime.close();
        var constructor = io.pockethive.processor.transport.TcpTransportRuntime.class
            .getDeclaredConstructor(java.util.function.Function.class);
        constructor.setAccessible(true);
        java.util.function.Function<TcpTransportConfig, TcpTransport> factory = ignored -> transport;
        runtimeField.set(tcpHandler, constructor.newInstance(factory));
    }

    private static <T> T withScenarioRoot(Path scenarioRoot, ThrowingSupplier<T> action) throws Exception {
        String previous = System.getProperty("pockethive.scenario.root");
        System.setProperty("pockethive.scenario.root", scenarioRoot.toString());
        try {
            return action.get();
        } finally {
            if (previous == null) {
                System.clearProperty("pockethive.scenario.root");
            } else {
                System.setProperty("pockethive.scenario.root", previous);
            }
        }
    }

    @FunctionalInterface
    private interface ThrowingSupplier<T> {
        T get() throws Exception;
    }

    private static WorkerDefinition processorDefinition() {
        return new WorkerDefinition(
                "processorWorker",
                ProcessorWorkerImpl.class,
                WorkerInputType.RABBITMQ,
                "processor",
                WorkIoBindings.of(MODERATOR_QUEUE, FINAL_QUEUE, TRAFFIC_EXCHANGE),
                ProcessorWorkerConfig.class,
                WorkInputConfig.class,
                WorkOutputConfig.class,
                WorkerOutputType.RABBITMQ,
                "Processor worker",
                Set.of(WorkerCapability.MESSAGE_DRIVEN)
        );
    }

    private static WorkerState instantiateWorkerState(WorkerDefinition definition) {
        try {
            Constructor<WorkerState> constructor = WorkerState.class.getDeclaredConstructor(WorkerDefinition.class);
            constructor.setAccessible(true);
            return constructor.newInstance(definition);
        } catch (ReflectiveOperationException ex) {
            throw new IllegalStateException("Unable to construct WorkerState", ex);
        }
    }

    private static WorkerInvocationContext instantiateInvocationContext(WorkerDefinition definition,
                                                                         WorkerState state,
                                                                         WorkerContext workerContext,
                                                                         WorkItem message) {
        try {
            Constructor<WorkerInvocationContext> constructor = WorkerInvocationContext.class
                    .getDeclaredConstructor(WorkerDefinition.class, WorkerState.class, WorkerContext.class, WorkItem.class);
            constructor.setAccessible(true);
            return constructor.newInstance(definition, state, workerContext, message);
        } catch (ReflectiveOperationException ex) {
            throw new IllegalStateException("Unable to construct WorkerInvocationContext", ex);
        }
    }

    private static final class TestWorkerContext implements WorkerContext {
        private final ProcessorWorkerConfig config;
        private final WorkerInfo info = new WorkerInfo(
                "processor",
                WORKER_PROPERTIES.getSwarmId(),
                WORKER_PROPERTIES.getInstanceId(),
                MODERATOR_QUEUE,
                FINAL_QUEUE);
        private final SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
        private final ObservabilityContext observability;
        private final CapturingStatusPublisher statusPublisher = new CapturingStatusPublisher();

        private TestWorkerContext(ProcessorWorkerConfig config) {
            this(config, defaultObservability());
        }

        private TestWorkerContext(ProcessorWorkerConfig config, ObservabilityContext observability) {
            this.config = config;
            this.observability = observability;
        }

        private static ObservabilityContext defaultObservability() {
            return ObservabilityContextUtil.init("ingress", "ingress-instance", "swarm");
        }

        @Override
        public WorkerInfo info() {
            return info;
        }

        @Override
        public boolean enabled() {
            return true;
        }

        @Override
        public <C> C config(Class<C> type) {
            if (config != null && type.isAssignableFrom(ProcessorWorkerConfig.class)) {
                return type.cast(config);
            }
            return null;
        }

        @Override
        public StatusPublisher statusPublisher() {
            return statusPublisher;
        }

        @Override
        public org.slf4j.Logger logger() {
            return org.slf4j.LoggerFactory.getLogger(PocketHiveWorkerFunction.class);
        }

        @Override
        public MeterRegistry meterRegistry() {
            return meterRegistry;
        }

        @Override
        public io.micrometer.observation.ObservationRegistry observationRegistry() {
            return io.micrometer.observation.ObservationRegistry.create();
        }

        @Override
        public ObservabilityContext observabilityContext() {
            return observability;
        }

        Map<String, Object> statusData() {
            return Map.copyOf(statusPublisher.data);
        }
    }

    private static final class IsoTestServer implements AutoCloseable {
        private final ServerSocket serverSocket;
        private final byte[] responsePayload;
        private final CountDownLatch handled = new CountDownLatch(1);
        private final AtomicReference<byte[]> lastRequestPayload = new AtomicReference<>();
        private final AtomicInteger failuresBeforeSuccess;
        private final AtomicInteger connectionAttempts = new AtomicInteger(0);
        private volatile Thread acceptThread;

        private IsoTestServer(byte[] responsePayload) throws Exception {
            this(responsePayload, 0);
        }

        private IsoTestServer(byte[] responsePayload, int failuresBeforeSuccess) throws Exception {
            this.serverSocket = new ServerSocket(0);
            this.serverSocket.setReuseAddress(true);
            this.responsePayload = responsePayload;
            this.failuresBeforeSuccess = new AtomicInteger(Math.max(0, failuresBeforeSuccess));
        }

        int port() {
            return serverSocket.getLocalPort();
        }

        void start() {
            acceptThread = new Thread(this::acceptLoop, "iso-test-server");
            acceptThread.setDaemon(true);
            acceptThread.start();
        }

        boolean awaitHandled() throws InterruptedException {
            return handled.await(2, TimeUnit.SECONDS);
        }

        byte[] lastRequestPayload() {
            return lastRequestPayload.get();
        }

        int connectionAttempts() {
            return connectionAttempts.get();
        }

        private void acceptLoop() {
            while (!serverSocket.isClosed()) {
                try (Socket socket = serverSocket.accept();
                     InputStream in = socket.getInputStream();
                     OutputStream out = socket.getOutputStream()) {
                    connectionAttempts.incrementAndGet();
                    byte[] lengthBytes = readFully(in, 2);
                    int length = ((lengthBytes[0] & 0xFF) << 8) | (lengthBytes[1] & 0xFF);
                    byte[] payload = readFully(in, length);
                    lastRequestPayload.set(payload);

                    int remainingFailures = failuresBeforeSuccess.getAndUpdate(v -> v > 0 ? v - 1 : 0);
                    if (remainingFailures > 0) {
                        continue;
                    }

                    int responseLength = responsePayload.length;
                    out.write((responseLength >> 8) & 0xFF);
                    out.write(responseLength & 0xFF);
                    out.write(responsePayload);
                    out.flush();
                    handled.countDown();
                    return;
                } catch (Exception ignored) {
                    return;
                }
            }
        }

        private static byte[] readFully(InputStream in, int length) throws Exception {
            byte[] bytes = new byte[length];
            int offset = 0;
            while (offset < length) {
                int read = in.read(bytes, offset, length - offset);
                if (read < 0) {
                    throw new IllegalStateException("Unexpected end of stream");
                }
                offset += read;
            }
            return bytes;
        }

        @Override
        public void close() throws Exception {
            try {
                serverSocket.close();
            } finally {
                if (acceptThread != null) {
                    acceptThread.join(500);
                }
            }
        }
    }

    private static final class CapturingStatusPublisher implements StatusPublisher {
        private final Map<String, Object> data = new LinkedHashMap<>();
        private final MutableStatus mutableStatus = new MutableStatus() {
            @Override
            public MutableStatus data(String key, Object value) {
                data.put(key, value);
                return this;
            }
        };

        @Override
        public void update(java.util.function.Consumer<MutableStatus> consumer) {
            consumer.accept(mutableStatus);
        }
    }

    private static final class SequenceClock extends Clock {
        private final long[] sequence;
        private final ZoneOffset zone = ZoneOffset.UTC;
        private int index;

        private SequenceClock(long... sequence) {
            if (sequence.length == 0) {
                throw new IllegalArgumentException("sequence must not be empty");
            }
            this.sequence = sequence;
        }

        @Override
        public ZoneId getZone() {
            return zone;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public long millis() {
            if (index < sequence.length) {
                return sequence[index++];
            }
            return sequence[sequence.length - 1];
        }

        @Override
        public Instant instant() {
            int current = Math.max(0, Math.min(index - 1, sequence.length - 1));
            return Instant.ofEpochMilli(sequence[current]);
        }
    }

    private ProcessorWorkerProperties newProcessorWorkerProperties() {
        return new ProcessorWorkerProperties(MAPPER, WORKER_PROPERTIES);
    }
}
