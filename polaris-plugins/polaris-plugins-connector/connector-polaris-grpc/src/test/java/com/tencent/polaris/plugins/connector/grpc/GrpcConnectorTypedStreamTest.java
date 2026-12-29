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

package com.tencent.polaris.plugins.connector.grpc;

import com.tencent.polaris.api.config.global.ClusterType;
import com.tencent.polaris.api.exception.ErrorCode;
import com.tencent.polaris.api.exception.PolarisException;
import com.tencent.polaris.api.pojo.ServiceType;
import java.lang.reflect.Field;
import java.util.EnumMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import org.assertj.core.api.Assertions;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.mockito.junit.MockitoJUnitRunner;

/**
 * Test for {@link GrpcConnector} typed stream client lookup.
 *
 * @author Fishtail
 */
@RunWith(MockitoJUnitRunner.class)
public class GrpcConnectorTypedStreamTest {

    /**
     * 验证按服务类型获取 gRPC 流客户端时的隔离性与非法类型防护。
     * 测试目的：确认 AI_AGENT、MCP_SERVER、null 分别返回独立引用，MICROSERVICE 抛出明确参数异常而非 NPE。
     * 测试场景：构造 GrpcConnector 并注入初始化后的 streamClients 与 typedStreamClients。
     * 验证内容：不同类型引用互不相同，传入 MICROSERVICE 抛出 ErrorCode.API_INVALID_ARGUMENT。
     */
    @Test
    @SuppressWarnings("unchecked")
    public void testGetStreamClientIsolationAndUnsupportedTypeGuard() throws Exception {
        // Arrange
        GrpcConnector connector = new GrpcConnector();
        Field streamField = GrpcConnector.class.getDeclaredField("streamClients");
        streamField.setAccessible(true);
        Map<ClusterType, AtomicReference<SpecStreamClient>> untyped =
                (Map<ClusterType, AtomicReference<SpecStreamClient>>) streamField.get(connector);
        untyped.put(ClusterType.SERVICE_DISCOVER_CLUSTER, new AtomicReference<SpecStreamClient>());

        Field typedField = GrpcConnector.class.getDeclaredField("typedStreamClients");
        typedField.setAccessible(true);
        Map<ServiceType, Map<ClusterType, AtomicReference<SpecStreamClient>>> typed =
                (Map<ServiceType, Map<ClusterType, AtomicReference<SpecStreamClient>>>) typedField.get(connector);
        Map<ClusterType, AtomicReference<SpecStreamClient>> agentMap = new EnumMap<>(ClusterType.class);
        agentMap.put(ClusterType.SERVICE_DISCOVER_CLUSTER, new AtomicReference<SpecStreamClient>());
        Map<ClusterType, AtomicReference<SpecStreamClient>> mcpMap = new EnumMap<>(ClusterType.class);
        mcpMap.put(ClusterType.SERVICE_DISCOVER_CLUSTER, new AtomicReference<SpecStreamClient>());
        typed.put(ServiceType.AI_AGENT, agentMap);
        typed.put(ServiceType.MCP_SERVER, mcpMap);

        // Act
        AtomicReference<SpecStreamClient> untypedRef =
                connector.getStreamClient(ClusterType.SERVICE_DISCOVER_CLUSTER, null);
        AtomicReference<SpecStreamClient> agentRef =
                connector.getStreamClient(ClusterType.SERVICE_DISCOVER_CLUSTER, ServiceType.AI_AGENT);
        AtomicReference<SpecStreamClient> mcpRef =
                connector.getStreamClient(ClusterType.SERVICE_DISCOVER_CLUSTER, ServiceType.MCP_SERVER);

        // Assert
        Assertions.assertThat(untypedRef).isNotNull();
        Assertions.assertThat(agentRef).isNotNull().isNotSameAs(untypedRef);
        Assertions.assertThat(mcpRef).isNotNull().isNotSameAs(untypedRef).isNotSameAs(agentRef);
        Assertions.assertThatThrownBy(() -> connector.getStreamClient(
                ClusterType.SERVICE_DISCOVER_CLUSTER, ServiceType.MICROSERVICE))
                .isInstanceOfSatisfying(PolarisException.class,
                        error -> Assertions.assertThat(error.getCode()).isEqualTo(ErrorCode.API_INVALID_ARGUMENT));
    }
}
