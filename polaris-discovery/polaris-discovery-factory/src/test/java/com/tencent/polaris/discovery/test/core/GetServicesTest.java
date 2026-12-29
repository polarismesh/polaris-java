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

package com.tencent.polaris.discovery.test.core;

import com.google.protobuf.StringValue;
import com.tencent.polaris.api.config.Configuration;
import com.tencent.polaris.api.core.ConsumerAPI;
import com.tencent.polaris.api.exception.ErrorCode;
import com.tencent.polaris.api.exception.PolarisException;
import com.tencent.polaris.api.pojo.ServiceInfo;
import com.tencent.polaris.api.pojo.ServiceKey;
import com.tencent.polaris.api.pojo.ServiceType;
import com.tencent.polaris.api.rpc.GetServicesRequest;
import com.tencent.polaris.api.rpc.ServicesResponse;
import com.tencent.polaris.api.utils.CollectionUtils;
import com.tencent.polaris.factory.api.DiscoveryAPIFactory;
import com.tencent.polaris.factory.config.consumer.LocalCacheConfigImpl;
import com.tencent.polaris.specification.api.v1.service.manage.ServiceProto;
import com.tencent.polaris.test.common.Consts;
import com.tencent.polaris.test.common.TestUtils;
import com.tencent.polaris.test.mock.discovery.NamingServer;

import java.io.IOException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import org.assertj.core.api.Assertions;
import org.junit.After;
import org.junit.Assert;
import org.junit.Before;
import org.junit.Test;

public class GetServicesTest {
    private static final String NAMESPACE_TEST = Consts.NAMESPACE_TEST;
    private NamingServer namingServer;

    @Before
    public void before() {
        try {
            namingServer = NamingServer.startNamingServer(-1);
            System.setProperty(TestUtils.SERVER_ADDRESS_ENV, String.format("127.0.0.1:%d", namingServer.getPort()));
        } catch (IOException e) {
            Assert.fail(e.getMessage());
        }
    }

    @After
    public void after() {
        if (null != namingServer) {
            namingServer.terminate();
        }
    }

    @Test
    public void testRoundTrip() {
        Configuration configuration = TestUtils.configWithEnvAddress();
        try (ConsumerAPI consumerAPI = DiscoveryAPIFactory.createConsumerAPIByConfig(configuration)) {
            for (int i = 0; i < 5; i++) {
                namingServer.getNamingService().addService(new ServiceKey(NAMESPACE_TEST, "get_services_test_" + i));
            }

            ServicesResponse response = consumerAPI.getServices(GetServicesRequest.builder().namespace(NAMESPACE_TEST).build());

            Assert.assertFalse(CollectionUtils.isEmpty(response.getServices()));
            Assert.assertEquals(5, response.getServices().size());
        }
    }

    /** 验证普通、Agent、MCP 列表并发时使用独立的响应和缓存。 */
    @Test
    public void testTypedListIsolationAndRefresh() throws Exception {
        Configuration configuration = TestUtils.configWithEnvAddress();
        LocalCacheConfigImpl cache = (LocalCacheConfigImpl) configuration.getConsumer().getLocalCache();
        cache.setAiServiceListRefreshInterval(2000L);
        cache.setPersistEnable(false);
        addTyped("assistant", ServiceType.AI_AGENT);
        addTyped("search", ServiceType.MCP_SERVER);
        namingServer.getNamingService().addService(new ServiceKey(NAMESPACE_TEST, "ordinary"));
        GetServicesRequest agents = listRequest(ServiceType.AI_AGENT);
        try (ConsumerAPI consumer = DiscoveryAPIFactory.createConsumerAPIByConfig(configuration)) {
            CompletableFuture<ServicesResponse> all = CompletableFuture.supplyAsync(
                    () -> consumer.getServices(listRequest(null)));
            CompletableFuture<ServicesResponse> mcp = CompletableFuture.supplyAsync(
                    () -> consumer.getServices(listRequest(ServiceType.MCP_SERVER)));
            Assertions.assertThat(consumer.getServices(agents).getServices()).extracting(ServiceInfo::getService)
                    .containsExactly("assistant");
            Assertions.assertThat(mcp.get(5, TimeUnit.SECONDS).getServices()).extracting(ServiceInfo::getServiceType)
                    .containsExactly(ServiceType.MCP_SERVER);
            Assertions.assertThat(all.get(5, TimeUnit.SECONDS).getServices()).hasSize(3);
            await(() -> namingServer.getNamingService().getTypedListNoChangeCount() >= 2);
            Assertions.assertThat(consumer.getServices(agents).getServices()).hasSize(1);
            namingServer.getNamingService().removeService(new ServiceKey(NAMESPACE_TEST, "assistant"));
            await(() -> consumer.getServices(agents).getServices().isEmpty());
            Assertions.assertThat(consumer.getServices(listRequest(null)).getServices()).hasSize(3);
        }
    }

    /** 验证旧服务端响应不会覆盖同一进程中的全量查询，也不会被解释为成功空列表。 */
    @Test
    public void testMissingTypeEchoIsNotAnEmptyList() throws Exception {
        Configuration configuration = TestUtils.configWithEnvAddress();
        LocalCacheConfigImpl cache = (LocalCacheConfigImpl) configuration.getConsumer().getLocalCache();
        cache.setPersistEnable(false);
        namingServer.getNamingService().setEchoServiceListType(false);
        namingServer.getNamingService().addService(new ServiceKey(NAMESPACE_TEST, "ordinary"));
        try (ConsumerAPI consumer = DiscoveryAPIFactory.createConsumerAPIByConfig(configuration)) {
            GetServicesRequest typed = GetServicesRequest.builder().namespace(NAMESPACE_TEST)
                    .serviceType(ServiceType.AI_AGENT).timeoutMs(1000L).build();
            CompletableFuture<ServicesResponse> untyped = CompletableFuture.supplyAsync(
                    () -> consumer.getServices(listRequest(null)));
            Assertions.assertThatThrownBy(() -> consumer.getServices(typed)).isInstanceOfSatisfying(
                    PolarisException.class, error -> Assertions.assertThat(error.getCode()).isEqualTo(ErrorCode.API_TIMEOUT));
            Assertions.assertThat(untyped.get(5, TimeUnit.SECONDS).getServices()).extracting(ServiceInfo::getService)
                    .containsExactly("ordinary");
            Assertions.assertThatThrownBy(() -> consumer.getServices(listRequest(ServiceType.MICROSERVICE)))
                    .isInstanceOfSatisfying(PolarisException.class,
                            error -> Assertions.assertThat(error.getCode()).isEqualTo(ErrorCode.API_INVALID_ARGUMENT));
        }
    }

    private void addTyped(String name, ServiceType type) {
        namingServer.getNamingService().addService(ServiceProto.Service.newBuilder()
                .setNamespace(StringValue.of(NAMESPACE_TEST)).setName(StringValue.of(name))
                .setServiceTypeValue(type.getValue()).build());
    }

    private static GetServicesRequest listRequest(ServiceType type) {
        return GetServicesRequest.builder().namespace(NAMESPACE_TEST).serviceType(type).build();
    }

    private static void await(BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(12);
        while (!condition.getAsBoolean() && System.nanoTime() < deadline) {
            Thread.sleep(50);
        }
        Assertions.assertThat(condition.getAsBoolean()).as("typed service list refreshed").isTrue();
    }
}
