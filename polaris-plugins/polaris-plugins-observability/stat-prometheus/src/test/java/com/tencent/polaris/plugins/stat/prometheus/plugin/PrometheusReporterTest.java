/*
 * Tencent is pleased to support the open source community by making polaris-java available.
 *
 * Copyright (C) 2021 Tencent. All rights reserved.
 *
 * Licensed under the BSD 3-Clause License (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * https://opensource.org/licenses/BSD-3-Clause
 *
 * Unless required by applicable law or agreed to in writing, software distributed
 * under the License is distributed on an "AS IS" BASIS, WITHOUT WARRANTIES OR
 * CONDITIONS OF ANY KIND, either express or implied. See the License for the
 * specific language governing permissions and limitations under the License.
 */

package com.tencent.polaris.plugins.stat.prometheus.plugin;

import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpContext;
import com.sun.net.httpserver.HttpExchange;
import com.tencent.polaris.api.plugin.compose.Extensions;
import com.tencent.polaris.api.plugin.impl.PluginManager;
import com.tencent.polaris.api.plugin.loadbalance.LoadBalancer;
import com.tencent.polaris.api.plugin.stat.CircuitBreakGauge;
import com.tencent.polaris.api.plugin.stat.DefaultCircuitBreakResult;
import com.tencent.polaris.api.plugin.stat.StatInfo;
import com.tencent.polaris.api.pojo.CircuitBreakerStatus;
import com.tencent.polaris.api.pojo.InstanceGauge;
import com.tencent.polaris.api.pojo.InstanceType;
import com.tencent.polaris.api.pojo.RetStatus;
import com.tencent.polaris.api.pojo.ServiceInfo;
import com.tencent.polaris.api.pojo.ServiceKey;
import com.tencent.polaris.api.rpc.ServiceCallResult;
import com.tencent.polaris.client.remote.ServiceAddressRepository;
import com.tencent.polaris.logging.LoggerFactory;
import com.tencent.polaris.plugins.loadbalancer.roundrobin.WeightedRoundRobinBalance;
import com.tencent.polaris.plugins.stat.common.model.MetricValueAggregationStrategy;
import com.tencent.polaris.plugins.stat.common.model.MetricValueAggregationStrategyCollections;
import com.tencent.polaris.plugins.stat.common.model.SystemMetricModel;
import com.tencent.polaris.plugins.stat.common.model.SystemMetricModel.SystemMetricLabelOrder;
import com.tencent.polaris.plugins.stat.prometheus.exporter.PushGateway;
import com.tencent.polaris.plugins.stat.prometheus.handler.CommonHandler;
import com.tencent.polaris.plugins.stat.prometheus.handler.PrometheusHandlerConfig;
import io.prometheus.client.Collector;
import io.prometheus.client.Collector.MetricFamilySamples;
import io.prometheus.client.CollectorRegistry;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import okio.GzipSource;
import okio.Okio;
import org.assertj.core.api.Assertions;
import org.junit.Assert;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.Mockito;
import org.mockito.junit.MockitoJUnitRunner;
import org.slf4j.Logger;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.lang.reflect.Field;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

@RunWith(MockitoJUnitRunner.Silent.class)
public class PrometheusReporterTest {

    private static final Logger LOG = LoggerFactory.getLogger(PrometheusReporterTest.class);

    private static final String PUSH_PATH = "/metrics/job/polaris-client";

    private static final String INSTANCE_GROUP = "/instance/metrics-client";

    // Avoid pushing to local push gateway.
    private static final String PUSH_DEFAULT_ADDRESS = "127.0.0.1:19091";

    private final Random random = new Random();
    private PrometheusReporter handler;
    private long pushInterval;
    @Mock
    private Extensions extensions;
    @Mock
    private PluginManager pluginManager;
    @Before
    public void setUp() {

        pushInterval = 2 * 1000;
        PrometheusHandlerConfig config = new PrometheusHandlerConfig();
        config.setType("push");
        config.setPushInterval(pushInterval);
        config.setAddress(Collections.singletonList(PUSH_DEFAULT_ADDRESS));
        MockPushGateway pgw = new MockPushGateway(PUSH_DEFAULT_ADDRESS);
        handler = new PrometheusReporter();
        handler.setEnable(true);
        handler.setSdkIP("127.0.0.1");
        handler.setConfig(config);
        handler.setServiceAddressRepository(new ServiceAddressRepository(Collections.singletonList(PUSH_DEFAULT_ADDRESS),
                null, extensions, new ServiceKey("Polaris", "polaris.pushgateway")));
        handler.getPushGatewayMap().put(PUSH_DEFAULT_ADDRESS, pgw);
        handler.setExecutorService(Executors.newScheduledThreadPool(4));
        handler.initHandle();
        LoadBalancer weightedRandomBalance = new WeightedRoundRobinBalance();
        Mockito.when(extensions.getPlugins()).thenReturn(pluginManager);
        Mockito.when(extensions.getPlugins().getPlugin(Mockito.any(), Mockito.any())).thenReturn(weightedRandomBalance);
    }

    /** 验证同一 MCP 入口的两个工具在拉取时分别计数，其他调用类型保留原方法和类型标签。 */
    @Test
    public void testPullSeparatesToolsOnTheSameEndpoint() throws IOException {
        handler.destroy();
        PrometheusReporter reporter = new PrometheusReporter();
        PrometheusHandlerConfig config = new PrometheusHandlerConfig();
        config.setType("pull");
        reporter.setConfig(config);
        reporter.setEnable(true);
        ScheduledExecutorService scheduler = Mockito.mock(ScheduledExecutorService.class);
        reporter.setExecutorService(scheduler);
        reporter.initHandle();
        ArgumentCaptor<Runnable> aggregation = ArgumentCaptor.forClass(Runnable.class);
        Mockito.verify(scheduler).scheduleWithFixedDelay(aggregation.capture(),
                Mockito.anyLong(), Mockito.anyLong(), Mockito.eq(TimeUnit.MILLISECONDS));
        collectCall(reporter, InstanceType.MCP, "/mcp", "lookup");
        collectCall(reporter, InstanceType.MCP, "/mcp", "summarize");
        collectCall(reporter, InstanceType.MCP, "/mcp", "lookup");
        collectCall(reporter, InstanceType.A2A, "call", null);
        collectCall(reporter, InstanceType.MICROSERVICE, "/api", null);

        aggregation.getValue().run();
        String metrics = scrapeMetrics(reporter);

        assertToolCount(metrics, "lookup", 2);
        assertToolCount(metrics, "summarize", 1);
        Assertions.assertThat(metrics).containsPattern("(?m)^upstream_rq_total\\{.*callee_method=\"/mcp\".*"
                + "callee_instance_type=\"mcp\".*callee_tool=\"lookup\".*} 2\\.0$")
                .containsPattern("(?m)^upstream_rq_total\\{.*callee_method=\"call\".*"
                        + "callee_instance_type=\"a2a\".*callee_tool=\"__NULL__\".*} 1\\.0$")
                .containsPattern("(?m)^upstream_rq_total\\{.*callee_method=\"/api\".*"
                        + "callee_instance_type=\"microservice\".*callee_tool=\"__NULL__\".*} 1\\.0$");
    }

    /** 验证微服务、MCP 和 A2A 混合上报时各自的请求方法、URL 分组与指标标签。 */
    @Test
    public void testPushSeparatesMixedCallTypes() throws Exception {
        try (MockWebServer gateway = new MockWebServer()) {
            PrometheusReporter reporter = newPushReporter(gateway, false);
            enqueueResponses(gateway, 202, 202, 202);
            collectCall(reporter, InstanceType.MICROSERVICE, "/api", null);
            collectCall(reporter, InstanceType.MCP, "/mcp", "lookup");
            collectCall(reporter, InstanceType.MCP, "/mcp", "summarize");
            collectCall(reporter, InstanceType.MCP, "/mcp", "lookup");
            collectCall(reporter, InstanceType.A2A, "call", null);

            reporter.doPush();

            String legacy = takePush(gateway, "POST", "", false);
            Assertions.assertThat(legacy).contains("callee_method=\"/api\"", "callee_instance_type=\"microservice\"")
                    .doesNotContain("callee_method=\"/mcp\"", "callee_method=\"call\"", "callee_tool=");
            String mcp = takePush(gateway, "PUT", "/callee_instance_type/mcp", false);
            Assertions.assertThat(mcp).contains("callee_method=\"/mcp\"", "callee_namespace=\"callNamespace\"",
                    "callee_service=\"callService\"", "callee_instance=\"callHost:8080\"")
                    .doesNotContain("callee_instance_type=", "callee_method=\"call\"");
            assertToolCount(mcp, "lookup", 2);
            assertToolCount(mcp, "summarize", 1);
            String agent = takePush(gateway, "PUT", "/callee_instance_type/agent", false);
            Assertions.assertThat(agent).contains("callee_method=\"call\"")
                    .doesNotContain("callee_instance_type=", "callee_tool=", "callee_method=\"/mcp\"");
        }
    }

    /** 验证 gzip 推送失败后仅重试该分组的快照，新调用留在下一批。 */
    @Test
    public void testGzipRetriesOnlyFailedGroupSnapshot() throws Exception {
        try (MockWebServer gateway = new MockWebServer()) {
            PrometheusReporter reporter = newPushReporter(gateway, true);
            enqueueResponses(gateway, 202, 503, 202, 202, 202, 202, 202, 202, 202);
            collectCall(reporter, InstanceType.MCP, "/mcp", "lookup");
            collectCall(reporter, InstanceType.A2A, "call", null);

            reporter.doPush();
            takePush(gateway, "POST", "", true);
            String firstMcp = takePush(gateway, "PUT", "/callee_instance_type/mcp", true);
            assertToolCount(firstMcp, "lookup", 1);
            Assertions.assertThat(takePush(gateway, "PUT", "/callee_instance_type/agent", true))
                    .containsPattern("(?m)^upstream_rq_total\\{.*} 1\\.0$");

            collectCall(reporter, InstanceType.MCP, "/mcp", "lookup");
            collectCall(reporter, InstanceType.MCP, "/mcp", "lookup");
            reporter.doPush();
            takePush(gateway, "POST", "", true);
            Assertions.assertThat(takePush(gateway, "PUT", "/callee_instance_type/mcp", true)).isEqualTo(firstMcp);
            Assertions.assertThat(takePush(gateway, "PUT", "/callee_instance_type/agent", true))
                    .containsPattern("(?m)^upstream_rq_total\\{.*} 0\\.0$");

            reporter.doPush();
            takePush(gateway, "POST", "", true);
            assertToolCount(takePush(gateway, "PUT", "/callee_instance_type/mcp", true), "lookup", 2);
            takePush(gateway, "PUT", "/callee_instance_type/agent", true);
        }
    }

    private static String scrapeMetrics(PrometheusReporter reporter) throws IOException {
        HttpExchange exchange = Mockito.mock(HttpExchange.class);
        HttpContext context = Mockito.mock(HttpContext.class);
        ByteArrayOutputStream response = new ByteArrayOutputStream();
        Mockito.when(exchange.getHttpContext()).thenReturn(context);
        Mockito.when(context.getPath()).thenReturn("/metrics");
        Mockito.when(exchange.getRequestURI()).thenReturn(URI.create("/metrics"));
        Mockito.when(exchange.getRequestHeaders()).thenReturn(new Headers());
        Mockito.when(exchange.getResponseHeaders()).thenReturn(new Headers());
        Mockito.when(exchange.getResponseBody()).thenReturn(response);
        reporter.getHandlers().get("/metrics").handle(exchange);
        Mockito.verify(exchange).sendResponseHeaders(Mockito.eq(200), Mockito.anyLong());
        return new String(response.toByteArray(), StandardCharsets.UTF_8);
    }

    private PrometheusReporter newPushReporter(MockWebServer gateway, boolean gzip) throws Exception {
        handler.destroy();
        gateway.start();
        PrometheusReporter reporter = new PrometheusReporter();
        PrometheusHandlerConfig config = new PrometheusHandlerConfig();
        config.setType("push");
        config.setOpenGzip(gzip);
        reporter.setConfig(config);
        reporter.setEnable(true);
        ServiceAddressRepository repository = Mockito.mock(ServiceAddressRepository.class);
        Mockito.when(repository.getServiceAddress()).thenReturn("127.0.0.1:" + gateway.getPort());
        reporter.setServiceAddressRepository(repository);
        Field instanceIdField = PrometheusReporter.class.getDeclaredField("instanceID");
        instanceIdField.setAccessible(true);
        instanceIdField.set(reporter, "metrics-client");
        return reporter;
    }

    private void collectCall(PrometheusReporter reporter, InstanceType type, String method, String tool) {
        ServiceCallResult call = mockFixedLabelServiceCallResult(200, 8);
        call.setInstanceType(type);
        call.setMethod(method);
        call.setTool(tool);
        StatInfo statInfo = new StatInfo();
        statInfo.setRouterGauge(call);
        reporter.reportStat(statInfo);
    }

    private static void enqueueResponses(MockWebServer gateway, int... statuses) {
        for (int status : statuses) {
            gateway.enqueue(new MockResponse().setResponseCode(status));
        }
    }

    private static String takePush(MockWebServer gateway, String method, String group, boolean gzip)
            throws IOException, InterruptedException {
        RecordedRequest request = gateway.takeRequest(1, TimeUnit.SECONDS);
        Assertions.assertThat(request).isNotNull();
        Assertions.assertThat(request.getMethod()).isEqualTo(method);
        Assertions.assertThat(request.getPath()).isEqualTo(PUSH_PATH + group + INSTANCE_GROUP);
        Assertions.assertThat(request.getHeader("Content-Encoding")).isEqualTo(gzip ? "gzip" : null);
        String body;
        if (gzip) {
            try (okio.BufferedSource source = Okio.buffer(new GzipSource(request.getBody()))) {
                body = source.readUtf8();
            }
        } else {
            body = request.getBody().readUtf8();
        }
        return body;
    }

    private static void assertToolCount(String body, String tool, int count) {
        Assertions.assertThat(body).containsPattern("(?m)^upstream_rq_total\\{.*callee_tool=\"" + tool
                + "\".*} " + count + "\\.0$");
    }

    @Test
    public void testPushNullStatInfo() throws InterruptedException {
        StatInfo statInfo = new StatInfo();
        handler.reportStat(statInfo);
        handler.reportStat(null);

        Thread.sleep(pushInterval + 1000);
        handler.destroy();
    }

    @Test
    public void testPushInstanceGaugeConcurrency() throws InterruptedException {
        batchDone(() -> {
            StatInfo statInfo = new StatInfo();
            statInfo.setRouterGauge(mockServiceCallResult());
            handler.reportStat(statInfo);
        }, 10);

        Thread.sleep(pushInterval + 1000);
        handler.destroy();
    }

    @Test
    public void testExpiredDataClean() throws InterruptedException {
        int count = 5;
        StatInfo statInfo = new StatInfo();
        ServiceCallResult callResult = mockServiceCallResult();
        statInfo.setRouterGauge(callResult);
        batchDone(() -> handler.reportStat(statInfo), count);
        // mock push
        LOG.info("first mock push finish...");
        Thread.sleep(pushInterval + 50);
        Double result = getServiceCallTotalResult(callResult);
        Assert.assertEquals(new Double(count), result);

        // mock next push
        LOG.info("second mock push finish...");
        Thread.sleep(pushInterval + 50);
        result = getServiceCallTotalResult(callResult);
        Assert.assertEquals(new Double(0), result);

        LOG.info("mock sleep {} times end...", CommonHandler.REVISION_MAX_SCOPE);
        Thread.sleep(pushInterval * CommonHandler.REVISION_MAX_SCOPE + 1000);
        result = getServiceCallTotalResult(callResult);
        Assert.assertNull(result);

        // stop handle
        handler.destroy();
    }

    @Test
    public void testServiceCallTotalStrategy() throws InterruptedException {
        StatInfo statInfo = new StatInfo();
        ServiceCallResult callResult = mockServiceCallResult();
        statInfo.setRouterGauge(callResult);
        int count = 10;
        batchDone(() -> handler.reportStat(statInfo), count);

        // mock pushing
        Thread.sleep(pushInterval + 1000);
        handler.destroy();

        Double result = getServiceCallTotalResult(callResult);
        Assert.assertEquals(new Double(count), result);
    }

    @Test
    public void testServiceCallSuccessStrategy() throws InterruptedException {
        int count = 10;
        int expected = 3;
        CountDownLatch latch = new CountDownLatch(2);
        new Thread(() -> {
            try {
                batchDone(() -> {
                    StatInfo statInfo = new StatInfo();
                    ServiceCallResult callResult = mockFixedLabelServiceCallResult(200, 1000);
                    callResult.setRetStatus(RetStatus.RetSuccess);
                    statInfo.setRouterGauge(callResult);
                    handler.reportStat(statInfo);
                }, expected);
            } catch (InterruptedException e) {
                e.printStackTrace();
            }

            latch.countDown();
        }).start();
        new Thread(() -> {
            try {
                batchDone(() -> {
                    StatInfo statInfo = new StatInfo();
                    ServiceCallResult callResult = mockFixedLabelServiceCallResult(200, 1000);
                    callResult.setRetStatus(RetStatus.RetFail);
                    statInfo.setRouterGauge(callResult);
                    handler.reportStat(statInfo);
                }, count - expected);
            } catch (InterruptedException e) {
                e.printStackTrace();
            }

            latch.countDown();
        }).start();
        latch.await();

        // mock pushing
        Thread.sleep(pushInterval + 1000);
        handler.destroy();

        ServiceCallResult example = mockFixedLabelServiceCallResult(200, 1000);
        Double result = getServiceCallSuccessResult(example);
        Assert.assertEquals(new Double(expected), result);
    }

    @Test
    public void testServiceCallSumAndMaxAndMinStrategy() throws InterruptedException {
        List<Integer> delayList = Collections.synchronizedList(new ArrayList<>());
        int count = 20;
        batchDone(() -> {
            int delay = random.nextInt(1000) + 100;
            delayList.add(delay);

            StatInfo statInfo = new StatInfo();
            ServiceCallResult callResult = mockFixedLabelServiceCallResult(200, delay);
            statInfo.setRouterGauge(callResult);
            handler.reportStat(statInfo);
        }, count);

        // mock pushing
        Thread.sleep(pushInterval + 1000);
        handler.destroy();

        int maxExpected = 0;
        int minExpected = 10000;
        int sumExpected = 0;
        for (Integer i : delayList) {
            if (i > maxExpected) {
                maxExpected = i;
            }
            if (i < minExpected) {
                minExpected = i;
            }
            sumExpected += i;
        }

        ServiceCallResult example = mockFixedLabelServiceCallResult(200, 1000);
        Double maxResult = getServiceCallMaxResult(example);
        Double minResult = getServiceCallMinResult(example);
        Double sumResult = getServiceCallSumResult(example);
        Assert.assertEquals(new Double(maxExpected), maxResult);
        Assert.assertEquals(new Double(minExpected), minResult);
        Assert.assertEquals(new Double(sumExpected), sumResult);
    }

    @Test
    public void testCircuitBreakerOpen() throws InterruptedException {
        changeCircuitBreakerStatus(mockFixedCircuitResult(CircuitBreakerStatus.Status.OPEN));

        // mock pushing
        Thread.sleep(pushInterval + 1000);
        handler.destroy();

        DefaultCircuitBreakResult example = mockFixedCircuitResult(CircuitBreakerStatus.Status.OPEN);
        Assert.assertEquals(new Double(1), getOpenResult(example));
        Assert.assertEquals(new Double(0), getHalfOpenResult(example));
    }

    @Test
    public void testCircuitBreakerOpenToHalf() throws InterruptedException {
        changeCircuitBreakerStatus(mockFixedCircuitResult(CircuitBreakerStatus.Status.OPEN));
        changeCircuitBreakerStatus(mockFixedCircuitResult(CircuitBreakerStatus.Status.HALF_OPEN));

        // mock pushing
        Thread.sleep(pushInterval + 1000);
        handler.destroy();

        DefaultCircuitBreakResult example = mockFixedCircuitResult(CircuitBreakerStatus.Status.OPEN);
        Assert.assertEquals(new Double(0), getOpenResult(example));
        Assert.assertEquals(new Double(1), getHalfOpenResult(example));
    }

    @Test
    public void testCircuitBreakerOpenToClose() throws InterruptedException {
        changeCircuitBreakerStatus(mockFixedCircuitResult(CircuitBreakerStatus.Status.OPEN));
        changeCircuitBreakerStatus(mockFixedCircuitResult(CircuitBreakerStatus.Status.HALF_OPEN));
        changeCircuitBreakerStatus(mockFixedCircuitResult(CircuitBreakerStatus.Status.CLOSE));

        // mock pushing
        Thread.sleep(pushInterval + 1000);
        handler.destroy();

        DefaultCircuitBreakResult example = mockFixedCircuitResult(CircuitBreakerStatus.Status.OPEN);
        Assert.assertEquals(new Double(0), getOpenResult(example));
        Assert.assertEquals(new Double(0), getHalfOpenResult(example));
    }

    @Test
    public void testCircuitBreakerRepeatOpenToHalfOpen() throws InterruptedException {
        changeCircuitBreakerStatus(mockFixedCircuitResult(CircuitBreakerStatus.Status.OPEN));
        changeCircuitBreakerStatus(mockFixedCircuitResult(CircuitBreakerStatus.Status.HALF_OPEN));
        changeCircuitBreakerStatus(mockFixedCircuitResult(CircuitBreakerStatus.Status.OPEN));
        changeCircuitBreakerStatus(mockFixedCircuitResult(CircuitBreakerStatus.Status.HALF_OPEN));
        changeCircuitBreakerStatus(mockFixedCircuitResult(CircuitBreakerStatus.Status.OPEN));

        Thread.sleep(pushInterval + 1000);
        handler.destroy();
        DefaultCircuitBreakResult example = mockFixedCircuitResult(CircuitBreakerStatus.Status.OPEN);
        Assert.assertEquals(new Double(1), getOpenResult(example));
        Assert.assertEquals(new Double(0), getHalfOpenResult(example));
    }

    @Test
    public void testCircuitBreakerCloseToOpen() throws InterruptedException {
        changeCircuitBreakerStatus(mockFixedCircuitResult(CircuitBreakerStatus.Status.OPEN));
        changeCircuitBreakerStatus(mockFixedCircuitResult(CircuitBreakerStatus.Status.HALF_OPEN));
        changeCircuitBreakerStatus(mockFixedCircuitResult(CircuitBreakerStatus.Status.CLOSE));
        changeCircuitBreakerStatus(mockFixedCircuitResult(CircuitBreakerStatus.Status.OPEN));

        // mock pushing
        Thread.sleep(pushInterval + 1000);
        handler.destroy();
        DefaultCircuitBreakResult example = mockFixedCircuitResult(CircuitBreakerStatus.Status.OPEN);
        Assert.assertEquals(new Double(1), getOpenResult(example));
        Assert.assertEquals(new Double(0), getHalfOpenResult(example));
    }

    private void batchDone(Runnable runnable, int count) throws InterruptedException {
        CountDownLatch latch = new CountDownLatch(count);
        for (int i = 0; i < count; i++) {
            new Thread(() -> {
                runnable.run();
                latch.countDown();
            }).start();
        }

        latch.await();
    }

    private Double getServiceCallTotalResult(ServiceCallResult example) {
        return getServiceCallResult(example,
                new MetricValueAggregationStrategyCollections.UpstreamRequestTotalStrategy());
    }

    private Double getServiceCallSuccessResult(ServiceCallResult example) {
        return getServiceCallResult(example,
                new MetricValueAggregationStrategyCollections.UpstreamRequestSuccessStrategy());
    }

    private Double getServiceCallSumResult(ServiceCallResult example) {
        return getServiceCallResult(example,
                new MetricValueAggregationStrategyCollections.UpstreamRequestTimeoutStrategy());
    }

    private Double getServiceCallMaxResult(ServiceCallResult example) {
        return getServiceCallResult(example,
                new MetricValueAggregationStrategyCollections.UpstreamRequestMaxTimeoutStrategy());
    }

    private Double getServiceCallMinResult(ServiceCallResult example) {
        return getServiceCallResult(example,
                new MetricValueAggregationStrategyCollections.UpstreamRequestMinTimeoutStrategy());
    }

    private Double getServiceCallResult(ServiceCallResult example,
                                        MetricValueAggregationStrategy<InstanceGauge> strategy) {
        CollectorRegistry registry = handler.getPromRegistry();
        String[] labelKeys = SystemMetricLabelOrder.INSTANCE_GAUGE_LABEL_ORDER;
        String[] labelValues = CommonHandler.getOrderedMetricLabelValues(
                getServiceCallLabels(strategy, example), labelKeys);
        return registry.getSampleValue(strategy.getStrategyName(), labelKeys, labelValues);
    }

    private void changeCircuitBreakerStatus(DefaultCircuitBreakResult toStatus) {
        StatInfo statInfo = new StatInfo();
        statInfo.setCircuitBreakGauge(toStatus);
        handler.reportStat(statInfo);
    }

    private Double getOpenResult(DefaultCircuitBreakResult example) {
        return getCircuitBreakerResult(example,
                new MetricValueAggregationStrategyCollections.CircuitBreakerOpenStrategy());
    }

    private Double getHalfOpenResult(DefaultCircuitBreakResult example) {
        return getCircuitBreakerResult(example,
                new MetricValueAggregationStrategyCollections.CircuitBreakerHalfOpenStrategy());
    }

    private Double getCircuitBreakerResult(DefaultCircuitBreakResult example,
                                           MetricValueAggregationStrategy<CircuitBreakGauge> strategy) {
        CollectorRegistry registry = handler.getPromRegistry();
        String[] labelKeys = SystemMetricLabelOrder.CIRCUIT_BREAKER_LABEL_ORDER;
        String[] labelValues = CommonHandler.getOrderedMetricLabelValues(
                getCircuitBreakerLabels(strategy, example), labelKeys);
        return registry.getSampleValue(strategy.getStrategyName(), labelKeys, labelValues);
    }

    private Map<String, String> getServiceCallLabels(MetricValueAggregationStrategy<InstanceGauge> strategy,
                                                     InstanceGauge gauge) {
        Map<String, String> labels = CommonHandler.convertInsGaugeToLabels(gauge, handler.getSdkIP(), null);
        labels.put(SystemMetricModel.SystemMetricName.METRIC_NAME_LABEL, strategy.getStrategyName());
        return labels;
    }

    private Map<String, String> getCircuitBreakerLabels(MetricValueAggregationStrategy<CircuitBreakGauge> strategy,
                                                        CircuitBreakGauge gauge) {
        Map<String, String> labels = CommonHandler.convertCircuitBreakToLabels(gauge, handler.getSdkIP(), null);
        labels.put(SystemMetricModel.SystemMetricName.METRIC_NAME_LABEL, strategy.getStrategyName());
        return labels;
    }

    private DefaultCircuitBreakResult mockFixedCircuitResult(CircuitBreakerStatus.Status status) {
        DefaultCircuitBreakResult circuitBreakResult = new DefaultCircuitBreakResult();
        circuitBreakResult.setService("callService");
        circuitBreakResult.setNamespace("callNamespace");
        circuitBreakResult.setMethod("GET");
        circuitBreakResult.setSubset("callSubset");
        circuitBreakResult.setHost("callHost");
        circuitBreakResult.setPort(8080);
        circuitBreakResult.setInstanceId("callInstanceId");
        circuitBreakResult.setCallerService(mockCallerService());
        CircuitBreakerStatus circuitBreakerStatus = new CircuitBreakerStatus(
                "mockCB", status, System.currentTimeMillis());
        circuitBreakResult.setCircuitBreakStatus(circuitBreakerStatus);
        return circuitBreakResult;
    }

    private ServiceCallResult mockServiceCallResult() {
        return mockFixedLabelServiceCallResult(random.nextInt(300) + 200, random.nextInt(10000));
    }

    private ServiceCallResult mockFixedLabelServiceCallResult(int retCode, int Delay) {
        ServiceCallResult serviceCallResult = new ServiceCallResult();
        serviceCallResult.setService("callService");
        serviceCallResult.setNamespace("callNamespace");
        serviceCallResult.setHost("callHost");
        serviceCallResult.setPort(8080);
        serviceCallResult.setRetStatus(RetStatus.RetSuccess);
        serviceCallResult.setRetCode(retCode);
        serviceCallResult.setDelay(Delay);
        serviceCallResult.setMethod("GET");
        serviceCallResult.setCallerService(mockCallerService());
        return serviceCallResult;
    }

    private ServiceInfo mockCallerService() {
        ServiceInfo caller = new ServiceInfo();
        caller.setService("consumer");
        caller.setNamespace("Production");
        return caller;
    }

    private static class MockPushGateway extends PushGateway {

        public MockPushGateway(String address) {
            super(address);
        }

        public void pushAddByGzip(CollectorRegistry registry, String job, Map<String, String> groupingKey) {
            LOG.info("mock push-gateway push with groupKey...");
            Enumeration<MetricFamilySamples> enumeration = registry.metricFamilySamples();
            if (null == enumeration) {
                return;
            }

            if (enumeration.hasMoreElements()) {
                while (enumeration.hasMoreElements()) {
                    Collector.MetricFamilySamples samples = enumeration.nextElement();
                    if (samples.samples.isEmpty()) {
                        LOG.info("mock pgw-{} metric name {} no sample.", super.gatewayBaseURL, samples.name);
                        continue;
                    }
                    for (Collector.MetricFamilySamples.Sample sample : samples.samples) {
                        LOG.info("mock pgw-{} exposed sample: {}", super.gatewayBaseURL, sample);
                    }
                }
            }
        }

        public void pushAdd(CollectorRegistry registry, String job, Map<String, String> groupingKey) {
            LOG.info("mock push-gateway push with groupKey...");
            Enumeration<MetricFamilySamples> enumeration = registry.metricFamilySamples();
            if (null == enumeration) {
                return;
            }

            if (enumeration.hasMoreElements()) {
                while (enumeration.hasMoreElements()) {
                    Collector.MetricFamilySamples samples = enumeration.nextElement();
                    if (samples.samples.isEmpty()) {
                        LOG.info("mock pgw-{} metric name {} no sample.", super.gatewayBaseURL, samples.name);
                        continue;
                    }
                    for (Collector.MetricFamilySamples.Sample sample : samples.samples) {
                        LOG.info("mock pgw-{} exposed sample: {}", super.gatewayBaseURL, sample);
                    }
                }
            }
        }
    }
}
