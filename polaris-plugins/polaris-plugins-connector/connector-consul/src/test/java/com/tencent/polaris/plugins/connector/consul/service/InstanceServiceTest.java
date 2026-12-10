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

package com.tencent.polaris.plugins.connector.consul.service;

import com.ecwid.consul.v1.ConsulClient;
import com.ecwid.consul.v1.ConsulRawClient;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tencent.polaris.api.config.plugin.DefaultPlugins;
import com.tencent.polaris.api.exception.ErrorCode;
import com.tencent.polaris.api.plugin.server.ServerEvent;
import com.tencent.polaris.api.pojo.ServiceEventKey;
import com.tencent.polaris.api.pojo.ServiceKey;
import com.tencent.polaris.plugins.connector.common.ServiceUpdateTask;
import com.tencent.polaris.plugins.connector.common.constant.ServiceUpdateTaskConstant.Type;
import com.tencent.polaris.plugins.connector.consul.ConsulContext;
import com.tencent.polaris.plugins.connector.consul.service.router.RoutingService;
import com.tencent.polaris.specification.api.v1.service.manage.ResponseProto.DiscoverResponse;
import okhttp3.mockwebserver.Dispatcher;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import org.assertj.core.api.Assertions;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;

import java.net.InetAddress;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * Tests concurrent Consul instance queries.
 */
public class InstanceServiceTest {

    private static final int BLOCKING_POLLS = 8;
    private static final int EXPECTED_INSTANCE_POOL_MAXIMUM = 256;
    private static final String TARGET = "target";
    private static final String WATCH_PREFIX = "watch-";
    private static final String HEALTH_PATH = "/v1/health/service/";

    private final CountDownLatch pollsArrived = new CountDownLatch(BLOCKING_POLLS);
    private final CountDownLatch releasePolls = new CountDownLatch(1);
    private MockWebServer server;
    private InstanceService instanceService;

    @Before
    public void setUp() throws Exception {
        server = new MockWebServer();
        server.setDispatcher(new Dispatcher() {
            @Override
            public MockResponse dispatch(RecordedRequest request) throws InterruptedException {
                String path = request.getRequestUrl().encodedPath();
                String index = request.getRequestUrl().queryParameter("index");
                if (path.startsWith(HEALTH_PATH + WATCH_PREFIX) && index != null) {
                    pollsArrived.countDown();
                    releasePolls.await(15, TimeUnit.SECONDS);
                }
                return response(path, index);
            }
        });
        server.start(InetAddress.getByName("127.0.0.1"), 0);
        ConsulRawClient rawClient = new ConsulRawClient("127.0.0.1", server.getPort());
        instanceService = new InstanceService(new ConsulClient(rawClient), rawClient, new ConsulContext(),
                "test-consul-instance", new ObjectMapper());
    }

    @After
    public void tearDown() throws Exception {
        releasePolls.countDown();
        try {
            if (instanceService != null) {
                instanceService.destroy();
            }
        } finally {
            server.shutdown();
        }
    }

    /**
     * 未配置刷新线程数时，实例发现池使用独立的默认上限 256。
     */
    @Test
    public void instanceExecutorUsesItsOwnDefaultMaximum() {
        ThreadPoolExecutor executor = (ThreadPoolExecutor) instanceService.refreshExecutor;
        Assertions.assertThat(executor.getMaximumPoolSize()).isEqualTo(EXPECTED_INSTANCE_POOL_MAXIMUM);
    }

    /**
     * 通用上限设为 1 时只约束路由池；实例发现仍使用独立线程池，上限保持 256。
     */
    @Test
    public void configuredRefreshPoolSizeDoesNotLimitInstanceExecutor() {
        ConsulContext context = new ConsulContext();
        context.setRefreshThreadPoolSize(1);
        InstanceService configured = new InstanceService(null, null, context, "test-configured-instance", null);
        RoutingService routing = new RoutingService(null, null, context, "test-configured-routing", null);
        try {
            ThreadPoolExecutor instanceExecutor = (ThreadPoolExecutor) configured.refreshExecutor;
            ThreadPoolExecutor routingExecutor = (ThreadPoolExecutor) routing.refreshExecutor;
            Assertions.assertThat(instanceExecutor).isNotSameAs(routingExecutor);
            Assertions.assertThat(instanceExecutor.getMaximumPoolSize()).isEqualTo(EXPECTED_INSTANCE_POOL_MAXIMUM);
            Assertions.assertThat(routingExecutor.getMaximumPoolSize()).isEqualTo(1);
        } finally {
            routing.destroy();
            configured.destroy();
        }
    }

    @Test
    public void firstQueryCompletesWhileEightPollsAreInFlight() throws Exception {
        startBlockingPolls();
        ServiceUpdateTask target = task(TARGET);

        instanceService.asyncSendRequest(target);

        assertInstances(target, 8080, "1");
        Assertions.assertThat(releasePolls.getCount()).isEqualTo(1L);
    }

    @Test
    public void indexedQueryCompletesWhileEightPollsAreInFlight() throws Exception {
        instanceService.sendRequest(task(TARGET));
        startBlockingPolls();
        ServiceUpdateTask target = task(TARGET);

        instanceService.asyncSendRequest(target);

        assertInstances(target, 8081, "2");
        Assertions.assertThat(releasePolls.getCount()).isEqualTo(1L);
    }

    @Test
    public void rejectedFirstQueryIsHandedToExistingPeriodicScheduler() throws Exception {
        saturatePool();
        ServiceUpdateTask target = task(TARGET);
        Mockito.when(target.getTaskType()).thenReturn(Type.FIRST);

        instanceService.asyncSendRequest(target);

        assertRejected(target);
        Mockito.verify(target).addUpdateTaskSet();
        Mockito.verify(target, Mockito.never()).retry();
    }

    @Test
    public void rejectedRefreshDoesNotScheduleAnAdditionalTask() throws Exception {
        saturatePool();
        ServiceUpdateTask target = task(TARGET);
        Mockito.when(target.getTaskType()).thenReturn(Type.LONG_RUNNING);

        instanceService.asyncSendRequest(target);

        assertRejected(target);
        Mockito.verify(target, Mockito.never()).addUpdateTaskSet();
        Mockito.verify(target, Mockito.never()).retry();
    }

    @Test
    public void closedServiceDoesNotSubmitOrReschedule() {
        instanceService.destroy();
        ServiceUpdateTask target = task(TARGET);

        instanceService.asyncSendRequest(target);

        Mockito.verifyNoInteractions(target);
        Assertions.assertThat(instanceService.refreshExecutor.isTerminated()).isTrue();
        Assertions.assertThat(server.getRequestCount()).isZero();
    }

    @Test
    public void httpFailureStillUsesExistingRetry() {
        instanceService.consulContext.setConsulErrorSleep(0);
        ServiceUpdateTask target = task("unavailable");

        instanceService.sendRequest(target);

        ArgumentCaptor<ServerEvent> event = ArgumentCaptor.forClass(ServerEvent.class);
        Mockito.verify(target).notifyServerEvent(event.capture());
        Assertions.assertThat(event.getValue().getConnectorType()).isEqualTo(DefaultPlugins.SERVER_CONNECTOR_CONSUL);
        Assertions.assertThat(event.getValue().getError()).isNotNull();
        Mockito.verify(target).retry();
        Mockito.verify(target, Mockito.never()).addUpdateTaskSet();
    }

    private void saturatePool() throws InterruptedException {
        ThreadPoolExecutor executor = (ThreadPoolExecutor) instanceService.refreshExecutor;
        executor.setMaximumPoolSize(BLOCKING_POLLS);
        startBlockingPolls();
        Assertions.assertThat(executor.getActiveCount()).isEqualTo(BLOCKING_POLLS);
    }

    private void startBlockingPolls() throws InterruptedException {
        for (int index = 0; index < BLOCKING_POLLS; index++) {
            ServiceUpdateTask watcher = task(WATCH_PREFIX + index);
            instanceService.sendRequest(watcher);
            instanceService.asyncSendRequest(watcher);
        }
        Assertions.assertThat(pollsArrived.await(5, TimeUnit.SECONDS)).isTrue();
    }

    private static ServiceUpdateTask task(String service) {
        ServiceUpdateTask task = Mockito.mock(ServiceUpdateTask.class);
        ServiceEventKey key = new ServiceEventKey(new ServiceKey("test", service), ServiceEventKey.EventType.INSTANCE);
        Mockito.when(task.getServiceEventKey()).thenReturn(key);
        return task;
    }

    private static MockResponse response(String path, String index) {
        MockResponse response = new MockResponse().addHeader("X-Consul-Index", index == null ? "1" : "2");
        if ((HEALTH_PATH + "unavailable").equals(path)) {
            response.setResponseCode(503).setBody("unavailable");
        } else if ((HEALTH_PATH + TARGET).equals(path)) {
            int port = index == null ? 8080 : 8081;
            response.setBody("[{\"Node\":{\"Address\":\"127.0.0.1\"},\"Service\":{\"ID\":\"target-1\","
                    + "\"Address\":\"127.0.0.1\",\"Port\":" + port + "}}]");
        } else {
            response.setBody("[]");
        }
        return response;
    }

    private static void assertInstances(ServiceUpdateTask task, int port, String revision) {
        ArgumentCaptor<ServerEvent> event = ArgumentCaptor.forClass(ServerEvent.class);
        Mockito.verify(task, Mockito.timeout(2000)).notifyServerEvent(event.capture());
        Assertions.assertThat(event.getValue().getError()).isNull();
        DiscoverResponse response = (DiscoverResponse) event.getValue().getValue();
        Assertions.assertThat(response.getService().getRevision().getValue()).isEqualTo(revision);
        Assertions.assertThat(response.getInstancesList()).hasSize(1);
        Assertions.assertThat(response.getInstances(0).getPort().getValue()).isEqualTo(port);
    }

    private void assertRejected(ServiceUpdateTask task) {
        ArgumentCaptor<ServerEvent> event = ArgumentCaptor.forClass(ServerEvent.class);
        Mockito.verify(task).notifyServerEvent(event.capture());
        Assertions.assertThat(event.getValue().getError().getCode()).isEqualTo(ErrorCode.INTERNAL_ERROR);
        Assertions.assertThat(event.getValue().getValue()).isNull();
        Assertions.assertThat(server.getRequestCount()).isEqualTo(2 * BLOCKING_POLLS);
        Assertions.assertThat(instanceService.refreshExecutor).isInstanceOfSatisfying(ThreadPoolExecutor.class,
                executor -> Assertions.assertThat(executor.getQueue()).isEmpty());
    }
}
