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
import com.tencent.polaris.api.exception.ServerCodes;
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

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.stream.Stream;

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

    /**
     * 验证按类型查询的参数校验以及服务端异常/类型不匹配时透传真实错误码。
     * 测试目的：确认空 namespace 拦截，以及服务端错误或混入非目标类型服务时不再被吞为超时。
     * 测试场景：分别模拟空 namespace、服务端返回混入其他类型的服务列表、服务端返回非成功状态码。
     * 验证内容：依次抛出 API_INVALID_ARGUMENT、INVALID_SERVER_RESPONSE、SERVER_USER_ERROR。
     */
    @Test
    public void testTypedListInvalidArgumentsAndServerErrors() {
        Configuration configuration = TestUtils.configWithEnvAddress();
        LocalCacheConfigImpl cache = (LocalCacheConfigImpl) configuration.getConsumer().getLocalCache();
        cache.setPersistEnable(false);
        addTyped("assistant", ServiceType.AI_AGENT);
        addTyped("search", ServiceType.MCP_SERVER);
        try (ConsumerAPI consumer = DiscoveryAPIFactory.createConsumerAPIByConfig(configuration)) {
            GetServicesRequest blankNamespace = GetServicesRequest.builder()
                    .namespace(" ")
                    .serviceType(ServiceType.AI_AGENT)
                    .build();
            Assertions.assertThatThrownBy(() -> consumer.getServices(blankNamespace))
                    .isInstanceOfSatisfying(PolarisException.class,
                            error -> Assertions.assertThat(error.getCode()).isEqualTo(ErrorCode.API_INVALID_ARGUMENT));

            namingServer.getNamingService().setFilterServiceListByType(false);
            GetServicesRequest mismatched = GetServicesRequest.builder()
                    .namespace(NAMESPACE_TEST)
                    .serviceType(ServiceType.AI_AGENT)
                    .timeoutMs(2000L)
                    .build();
            Assertions.assertThatThrownBy(() -> consumer.getServices(mismatched))
                    .isInstanceOfSatisfying(PolarisException.class,
                            error -> Assertions.assertThat(error.getCode())
                                    .isEqualTo(ErrorCode.INVALID_SERVER_RESPONSE));

            namingServer.getNamingService().setFilterServiceListByType(true);
            namingServer.getNamingService().setServiceListCode(ServerCodes.NOT_FOUND_RESOURCE);
            GetServicesRequest serverError = GetServicesRequest.builder()
                    .namespace(NAMESPACE_TEST)
                    .serviceType(ServiceType.MCP_SERVER)
                    .timeoutMs(2000L)
                    .build();
            Assertions.assertThatThrownBy(() -> consumer.getServices(serverError))
                    .isInstanceOfSatisfying(PolarisException.class,
                            error -> Assertions.assertThat(error.getCode()).isEqualTo(ErrorCode.SERVER_USER_ERROR));
        } finally {
            namingServer.getNamingService().setFilterServiceListByType(true);
            namingServer.getNamingService().setServiceListCode(ServerCodes.EXECUTE_SUCCESS);
        }
    }

    /**
     * 验证开启磁盘持久化后，重启遇到不支持类型回显的旧服务端时不会返回过期本地文件缓存。
     * 测试目的：确认 SyncFlow 拒绝 isLoadedFromFile 的按类型服务列表并抛 API_TIMEOUT。
     * 测试场景：首次拉取 AI_AGENT 列表并落盘，随后关闭服务端类型回显并新建 ConsumerAPI。
     * 验证内容：新实例查询 AI_AGENT 抛出 API_TIMEOUT 而非返回旧落盘数据。
     */
    @Test
    public void testTypedListIgnoresStalePersistedCacheWhenServerLacksTypeEcho() throws Exception {
        Path persistDir = Files.createTempDirectory("polaris-typed-services-cache");
        try {
            addTyped("assistant", ServiceType.AI_AGENT);
            Configuration firstConfig = TestUtils.configWithEnvAddress();
            LocalCacheConfigImpl firstCache = (LocalCacheConfigImpl) firstConfig.getConsumer().getLocalCache();
            firstCache.setPersistEnable(true);
            firstCache.setPersistDir(persistDir.toString());
            try (ConsumerAPI firstConsumer = DiscoveryAPIFactory.createConsumerAPIByConfig(firstConfig)) {
                ServicesResponse response = firstConsumer.getServices(listRequest(ServiceType.AI_AGENT));
                Assertions.assertThat(response.getServices()).extracting(ServiceInfo::getService)
                        .containsExactly("assistant");
                await(() -> hasPersistedFile(persistDir));
            }

            namingServer.getNamingService().setEchoServiceListType(false);
            Configuration secondConfig = TestUtils.configWithEnvAddress();
            LocalCacheConfigImpl secondCache = (LocalCacheConfigImpl) secondConfig.getConsumer().getLocalCache();
            secondCache.setPersistEnable(true);
            secondCache.setPersistDir(persistDir.toString());
            try (ConsumerAPI secondConsumer = DiscoveryAPIFactory.createConsumerAPIByConfig(secondConfig)) {
                GetServicesRequest typed = GetServicesRequest.builder()
                        .namespace(NAMESPACE_TEST)
                        .serviceType(ServiceType.AI_AGENT)
                        .timeoutMs(1000L)
                        .build();
                Assertions.assertThatThrownBy(() -> secondConsumer.getServices(typed))
                        .isInstanceOfSatisfying(PolarisException.class,
                                error -> Assertions.assertThat(error.getCode()).isEqualTo(ErrorCode.API_TIMEOUT));
            }
        } finally {
            namingServer.getNamingService().setEchoServiceListType(true);
            deleteDirectory(persistDir);
        }
    }

    private static boolean hasPersistedFile(Path dir) {
        try (Stream<Path> files = Files.list(dir)) {
            return files.anyMatch(path -> path.getFileName().toString().contains("ai_agent"));
        } catch (IOException e) {
            return false;
        }
    }

    private static void deleteDirectory(Path dir) throws IOException {
        if (Files.exists(dir)) {
            try (Stream<Path> walk = Files.walk(dir)) {
                walk.sorted(Comparator.reverseOrder()).map(Path::toFile).forEach(File::delete);
            }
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
