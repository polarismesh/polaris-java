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

package com.tencent.polaris.plugins.connector.composite;

import com.tencent.polaris.api.config.plugin.DefaultPlugins;
import com.tencent.polaris.api.exception.ErrorCode;
import com.tencent.polaris.api.plugin.server.ClientEventHandler;
import com.tencent.polaris.api.plugin.server.EventHandler;
import com.tencent.polaris.api.plugin.server.ServerEvent;
import com.tencent.polaris.api.plugin.server.ServiceEventHandler;
import com.tencent.polaris.api.pojo.ServiceEventKey;
import com.tencent.polaris.api.pojo.ServiceKey;
import com.tencent.polaris.plugins.connector.common.DestroyableServerConnector;
import com.tencent.polaris.plugins.connector.common.ServiceUpdateTask;
import com.tencent.polaris.plugins.connector.common.constant.ServiceUpdateTaskConstant.Status;
import com.tencent.polaris.plugins.connector.common.constant.ServiceUpdateTaskConstant.Type;
import com.tencent.polaris.plugins.connector.consul.ConsulAPIConnector;
import com.tencent.polaris.plugins.connector.consul.ConsulContext;
import com.tencent.polaris.plugins.connector.consul.service.InstanceService;
import com.tencent.polaris.plugins.connector.nacos.NacosConnector;
import com.tencent.polaris.plugins.connector.nacos.NacosService;
import org.assertj.core.api.Assertions;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;
import org.mockito.junit.MockitoJUnitRunner;

import java.lang.reflect.Field;
import java.util.Arrays;
import java.util.Collections;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * Test for {@link CompositeConnector}.
 *
 * @author evelynwei
 */
@RunWith(MockitoJUnitRunner.class)
public class CompositeConnectorTest {

    /**
     * 测试目的：组合连接器将客户端事件流委托给内部 gRPC 连接器。
     * 测试场景：组合中包含一个 gRPC 连接器。
     * 验证内容：返回同一流句柄并透传 handler。
     */
    @Test
    public void testWatchClientEventsDelegatesToGrpcConnector() throws Exception {
        CompositeConnector connector = new CompositeConnector();
        DestroyableServerConnector grpcConnector = Mockito.mock(DestroyableServerConnector.class);
        ClientEventHandler handler = Mockito.mock(ClientEventHandler.class);
        AutoCloseable stream = Mockito.mock(AutoCloseable.class);
        Mockito.when(grpcConnector.getName()).thenReturn(DefaultPlugins.SERVER_CONNECTOR_GRPC);
        Mockito.when(grpcConnector.watchClientEvents(handler)).thenReturn(stream);
        setServerConnectors(connector, grpcConnector);

        AutoCloseable actual = connector.watchClientEvents(handler);

        Assertions.assertThat(actual).isSameAs(stream);
        Mockito.verify(grpcConnector).watchClientEvents(handler);
    }

    @Test
    public void rejectedConsulQueryCanBeRefreshedWithoutResettingInFlightNacosTask() throws Exception {
        CompositeConnector connector = new CompositeConnector();
        NacosService nacosService = configureNacos(connector);
        ConsulAPIConnector consul = Mockito.mock(ConsulAPIConnector.class);
        Mockito.when(consul.getName()).thenReturn(DefaultPlugins.SERVER_CONNECTOR_CONSUL);
        Mockito.when(consul.isDiscoveryEnable()).thenReturn(true);
        setField(CompositeConnector.class, connector, "serverConnectors",
                Arrays.asList(consul, connector.getServerConnectors().get(0)));

        InstanceService instanceService = new InstanceService(null, null, new ConsulContext(), "test-consul", null);
        ThreadPoolExecutor executor = (ThreadPoolExecutor) getField(InstanceService.class.getSuperclass(),
                instanceService, "refreshExecutor");
        Mockito.when(consul.getConsulService(ServiceEventKey.EventType.INSTANCE)).thenReturn(instanceService);
        CountDownLatch release = new CountDownLatch(1);
        try {
            executor.setMaximumPoolSize(1);
            executor.execute(() -> awaitRelease(release));
            assertConsulRejection(connector, nacosService);
        } finally {
            release.countDown();
            instanceService.destroy();
        }
    }

    private static NacosService configureNacos(CompositeConnector connector) throws Exception {
        NacosConnector nacos = Mockito.mock(NacosConnector.class);
        NacosService nacosService = Mockito.mock(NacosService.class);
        Mockito.when(nacos.getName()).thenReturn(DefaultPlugins.SERVER_CONNECTOR_NACOS);
        Mockito.when(nacos.isDiscoveryEnable()).thenReturn(true);
        Mockito.when(nacos.getOrCreateNacosService("test")).thenReturn(nacosService);
        setField(CompositeConnector.class, connector, "serverConnectors", Collections.singletonList(nacos));
        return nacosService;
    }

    private static void assertConsulRejection(CompositeConnector connector, NacosService nacosService)
            throws Exception {
        EventHandler eventHandler = Mockito.mock(EventHandler.class);
        ServiceKey serviceKey = new ServiceKey("test", "provider");
        ServiceEventKey key = new ServiceEventKey(serviceKey, ServiceEventKey.EventType.INSTANCE);
        CompositeServiceUpdateTask task = new CompositeServiceUpdateTask(new ServiceEventHandler(key, eventHandler),
                connector);
        Map<?, ?> subTasks = (Map<?, ?>) getField(CompositeServiceUpdateTask.class, task, "subServiceUpdateTaskMap");
        ServiceUpdateTask consulTask = (ServiceUpdateTask) subTasks.get(DefaultPlugins.SERVER_CONNECTOR_CONSUL);
        ServiceUpdateTask nacosTask = (ServiceUpdateTask) subTasks.get(DefaultPlugins.SERVER_CONNECTOR_NACOS);

        task.setStatus(Status.READY, Status.RUNNING);
        task.execute();
        task.setLastUpdateTime(0);
        consulTask.setLastUpdateTime(0);

        ArgumentCaptor<ServerEvent> event = ArgumentCaptor.forClass(ServerEvent.class);
        Mockito.verify(eventHandler).onEventUpdate(event.capture());
        Assertions.assertThat(event.getValue().getError().getCode()).isEqualTo(ErrorCode.INTERNAL_ERROR);
        Assertions.assertThat(task.getTaskType()).isEqualTo(Type.LONG_RUNNING);
        Assertions.assertThat(consulTask.getTaskStatus()).isEqualTo(Status.READY);
        Assertions.assertThat(nacosTask.getTaskStatus()).isEqualTo(Status.RUNNING);
        Assertions.assertThat(task.needUpdate()).isTrue();
        Mockito.verify(nacosService).asyncGetInstances(task);
    }

    private static void awaitRelease(CountDownLatch release) {
        try {
            release.await(5, TimeUnit.SECONDS);
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
        }
    }

    private void setServerConnectors(CompositeConnector connector, DestroyableServerConnector grpcConnector)
            throws Exception {
        setField(CompositeConnector.class, connector, "serverConnectors", Collections.singletonList(grpcConnector));
    }

    private static void setField(Class<?> owner, Object target, String name, Object value) throws Exception {
        Field field = owner.getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }

    private static Object getField(Class<?> owner, Object target, String name) throws Exception {
        Field field = owner.getDeclaredField(name);
        field.setAccessible(true);
        return field.get(target);
    }
}
