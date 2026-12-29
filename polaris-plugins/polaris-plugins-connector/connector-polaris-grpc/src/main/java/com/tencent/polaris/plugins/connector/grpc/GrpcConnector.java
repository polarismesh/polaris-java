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

import com.google.protobuf.StringValue;
import com.google.protobuf.TextFormat;
import com.google.protobuf.BoolValue;
import com.google.protobuf.UInt32Value;
import com.tencent.polaris.api.config.global.ClusterType;
import com.tencent.polaris.api.config.global.ServerConnectorConfig;
import com.tencent.polaris.api.config.plugin.DefaultPlugins;
import com.tencent.polaris.api.exception.ErrorCode;
import com.tencent.polaris.api.exception.PolarisException;
import com.tencent.polaris.api.exception.RetriableException;
import com.tencent.polaris.api.exception.ServerCodes;
import com.tencent.polaris.api.plugin.PluginType;
import com.tencent.polaris.api.plugin.common.InitContext;
import com.tencent.polaris.api.plugin.common.PluginTypes;
import com.tencent.polaris.api.plugin.compose.Extensions;
import com.tencent.polaris.api.plugin.server.*;
import com.tencent.polaris.api.pojo.ServiceEventKey;
import com.tencent.polaris.api.pojo.ServiceEventKey.EventType;
import com.tencent.polaris.api.pojo.ServiceKey;
import com.tencent.polaris.api.pojo.ServiceType;
import com.tencent.polaris.api.utils.StringUtils;
import com.tencent.polaris.api.utils.ThreadPoolUtils;
import com.tencent.polaris.client.pojo.ServiceRuleByProto;
import com.tencent.polaris.client.util.NamedThreadFactory;
import com.tencent.polaris.factory.config.global.ServerConnectorConfigImpl;
import com.tencent.polaris.logging.LoggerFactory;
import com.tencent.polaris.plugins.connector.common.DestroyableServerConnector;
import com.tencent.polaris.plugins.connector.common.ServiceUpdateTask;
import com.tencent.polaris.plugins.connector.common.constant.ServiceUpdateTaskConstant.Status;
import com.tencent.polaris.plugins.connector.common.constant.ServiceUpdateTaskConstant.Type;
import com.tencent.polaris.plugins.connector.common.utils.DiscoverUtils;
import com.tencent.polaris.plugins.connector.grpc.Connection.ConnID;
import com.tencent.polaris.specification.api.v1.model.ModelProto;
import com.tencent.polaris.specification.api.v1.service.manage.*;
import com.tencent.polaris.specification.api.v1.service.manage.ClientProto.Client;
import com.tencent.polaris.specification.api.v1.service.manage.ClientProto.StatInfo;
import com.tencent.polaris.specification.api.v1.service.manage.RequestProto.DiscoverRequest;
import com.tencent.polaris.specification.api.v1.service.manage.ResponseProto.DiscoverResponse;
import io.grpc.stub.StreamObserver;
import org.slf4j.Logger;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.ThreadPoolExecutor.CallerRunsPolicy;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static com.tencent.polaris.specification.api.v1.model.CodeProto.Code.InvalidDiscoverResource;

/**
 * An implement of {@link ServerConnector} to connect to Polaris server.
 * It provides methods to manage resources relate to a service:
 * 1. registerEventHandler/deRegisterEventHandler to subscribe instance/config for a service.
 * 2. registerInstance/deregisterInstance to register/deregister an instance.
 * 3. heartbeat to send heartbeat manually.
 *
 * @author andrewshan, Haotian Zhang
 */
public class GrpcConnector extends DestroyableServerConnector {

    private static final Logger LOG = LoggerFactory.getLogger(GrpcConnector.class);

    private final Map<ClusterType, AtomicReference<SpecStreamClient>> streamClients = new HashMap<>();
    private final Map<ServiceType, Map<ClusterType, AtomicReference<SpecStreamClient>>> typedStreamClients =
            new EnumMap<>(ServiceType.class);
    private long messageTimeoutMs;
    private ConnectionManager connectionManager;
    private long connectionIdleTimeoutMs;
    private boolean initialized = false;
    private boolean standalone = true;
    private String id;
    private boolean isRegisterEnable = true;
    private boolean isDiscoveryEnable = true;
    private String clientInstanceId;
    private boolean isReportServiceContractEnable = true;

    private ServerConnectorConfigImpl connectorConfig;

    /**
     * 配置生效实时查询的事件流处理器（注册即常驻，直到 SDK 销毁）
     */
    private volatile ClientEventHandler clientEventHandler;

    /**
     * 配置生效实时查询的当前事件流
     */
    private final AtomicReference<ClientEventStream> clientEventStreamRef = new AtomicReference<>();

    /** 配置生效查询连续建流/接收失败次数（用于日志分级与降频），收到有效 PUSH 后归零。 */
    private final AtomicInteger clientEventFailCount = new AtomicInteger(0);

    /** 服务端 client 缓存未命中（NOT_FOUND）记 warn 的连续失败次数上限。 */
    private static final int NOT_FOUND_WARN_COUNT = 3;

    /** 连续失败超过该次数后降低日志频率。 */
    private static final int LOG_SUPPRESS_AFTER = 5;

    /** 降频后每 N 次失败打印一条日志。 */
    private static final int LOG_SUPPRESS_EVERY = 10;

    /**
     * 发送消息的线程池
     */
    private ScheduledThreadPoolExecutor sendDiscoverExecutor;

    /**
     * 用于往埋点服务发送消息的线程池，高优先处理
     */
    private ScheduledThreadPoolExecutor buildInExecutor;

    /**
     * 定时更新的线程池
     */
    private ScheduledThreadPoolExecutor updateServiceExecutor;

    private CompletableFuture<String> readyFuture;

    private final Object lock = new Object();

    private final Map<EventType, Boolean> supportedResourcesType = new ConcurrentHashMap<>();

    private static TargetServer connectionToTargetNode(Connection connection) {
        ConnID connID = connection.getConnID();
        return new TargetServer(connID.getServiceKey(), connID.getHost(), connID.getPort(), connID.getProtocol());
    }

    @Override
    public void init(InitContext ctx) throws PolarisException {
        if (!initialized) {
            supportedResourcesType.put(EventType.INSTANCE, true);
            supportedResourcesType.put(EventType.ROUTING, true);
            supportedResourcesType.put(EventType.SERVICE, true);
            supportedResourcesType.put(EventType.RATE_LIMITING, true);
            if (getName().equals(ctx.getValueContext().getServerConnectorProtocol())) {
                standalone = true;
                initActually(ctx, ctx.getConfig().getGlobal().getServerConnector());
            } else {
                standalone = false;
                ServerConnectorConfig serverConnectorConfig = null;
                for (ServerConnectorConfig c : ctx.getConfig().getGlobal().getServerConnectors()) {
                    if (DefaultPlugins.SERVER_CONNECTOR_GRPC.equals(c.getProtocol())) {
                        serverConnectorConfig = c;
                    }
                }
                if (serverConnectorConfig != null) {
                    initActually(ctx, serverConnectorConfig);
                }
            }
        }
    }

    private void initActually(InitContext ctx, ServerConnectorConfig connectorConfig) {
        this.connectorConfig = (ServerConnectorConfigImpl) connectorConfig;
        readyFuture = new CompletableFuture<>();
        Map<ClusterType, CompletableFuture<String>> futures = new HashMap<>();
        futures.put(ClusterType.SERVICE_DISCOVER_CLUSTER, readyFuture);
        id = connectorConfig.getId();
        if (ctx.getConfig().getProvider().getRegisterConfigMap().containsKey(id)) {
            isRegisterEnable = ctx.getConfig().getProvider().getRegisterConfigMap().get(id).isEnable();
            isReportServiceContractEnable =
                    ctx.getConfig().getProvider().getRegisterConfigMap().get(id).isReportServiceContractEnable();
        }
        if (ctx.getConfig().getConsumer().getDiscoveryConfigMap().containsKey(id)) {
            isDiscoveryEnable = ctx.getConfig().getConsumer().getDiscoveryConfigMap().get(id).isEnable();
        }
        connectionManager = new ConnectionManager(ctx, connectorConfig, futures);
        connectionIdleTimeoutMs = connectorConfig.getConnectionIdleTimeout();
        messageTimeoutMs = connectorConfig.getMessageTimeout();
        sendDiscoverExecutor = new ScheduledThreadPoolExecutor(1,
                new NamedThreadFactory(getName() + "-send-discovery"), new CallerRunsPolicy());
        sendDiscoverExecutor.setMaximumPoolSize(1);
        buildInExecutor = new ScheduledThreadPoolExecutor(0,
                new NamedThreadFactory(getName() + "-builtin-discovery"), new CallerRunsPolicy());
        buildInExecutor.setMaximumPoolSize(1);
        streamClients.put(ClusterType.BUILTIN_CLUSTER, new AtomicReference<>());
        streamClients.put(ClusterType.SERVICE_DISCOVER_CLUSTER, new AtomicReference<>());
        for (ServiceType type : EnumSet.of(ServiceType.AI_AGENT, ServiceType.MCP_SERVER)) {
            Map<ClusterType, AtomicReference<SpecStreamClient>> clients = new EnumMap<>(ClusterType.class);
            clients.put(ClusterType.BUILTIN_CLUSTER, new AtomicReference<>());
            clients.put(ClusterType.SERVICE_DISCOVER_CLUSTER, new AtomicReference<>());
            typedStreamClients.put(type, clients);
        }
        updateServiceExecutor = new ScheduledThreadPoolExecutor(1,
                new NamedThreadFactory(getName() + "-update-service"));
        updateServiceExecutor.setMaximumPoolSize(1);
        clientInstanceId = ctx.getValueContext().getClientId();
        initialized = true;
    }

    private void waitDiscoverReady() {
        try {
            readyFuture.get(messageTimeoutMs, TimeUnit.MILLISECONDS);
        } catch (InterruptedException | ExecutionException e) {
            e.printStackTrace();
        } catch (TimeoutException e) {
            throw new RetriableException(ErrorCode.API_TIMEOUT, "discover service not ready");
        }
    }

    @Override
    public void registerServiceHandler(ServiceEventHandler handler) {
        checkDestroyed();
        ServiceEventKey serviceEventKey = handler.getServiceEventKey();
        if (!checkEventSupported(serviceEventKey.getEventType())) {
            LOG.info("[ServerConnector] not supported event type for {}", serviceEventKey);
            handler.getEventHandler()
                    .onEventUpdate(new ServerEvent(serviceEventKey, DiscoverUtils.buildEmptyResponse(serviceEventKey), null));
            return;
        }
        ServiceUpdateTask serviceUpdateTask = new GrpcServiceUpdateTask(handler, this);
        submitServiceHandler(serviceUpdateTask, 0);
    }

    public boolean checkEventSupported(EventType eventType) {
        Boolean aBoolean = supportedResourcesType.get(eventType);
        if (null != aBoolean) {
            return aBoolean;
        }
        synchronized (lock) {
            aBoolean = supportedResourcesType.get(eventType);
            if (null != aBoolean) {
                return aBoolean;
            }
            LOG.info("[ServerConnector] start to check compatible for event type {}", eventType);
            Connection connection = null;
            try {
                connection = connectionManager.getConnection(GrpcUtil.OP_KEY_CHECK_COMPATIBLE,
                        ClusterType.BUILTIN_CLUSTER);
                String reqId = GrpcUtil.nextGetInstanceReqId();
                PolarisGRPCGrpc.PolarisGRPCStub namingStub = PolarisGRPCGrpc.newStub(connection.getChannel());
                namingStub = GrpcUtil.attachRequestHeader(namingStub, reqId);
                namingStub = GrpcUtil.attachAccessToken(connectorConfig.getToken(), namingStub);
                CountDownLatch countDownLatch = new CountDownLatch(1);
                StreamObserver<DiscoverRequest> discoverClient = namingStub
                        .discover(new StreamObserver<DiscoverResponse>() {
                            @Override
                            public void onNext(DiscoverResponse value) {
                                int code = value.getCode().getValue();
                                boolean supported = true;
                                if (code == InvalidDiscoverResource.getNumber()) {
                                    supported = false;
                                }
                                supportedResourcesType.put(eventType, supported);
                                LOG.info("[ServerConnector] success to check compatible for event type {}, result {}",
                                        eventType, supported);
                                countDownLatch.countDown();
                            }

                            @Override
                            public void onError(Throwable t) {
                                countDownLatch.countDown();
                                LOG.warn("[ServerConnector] fail to acquire check event type {}, cause: {}",
                                        eventType, t.getMessage());
                            }

                            @Override
                            public void onCompleted() {
                                countDownLatch.countDown();
                            }
                        });
                RequestProto.DiscoverRequest.Builder req = RequestProto.DiscoverRequest.newBuilder();
                req.setType(DiscoverUtils.buildDiscoverRequestType(eventType));
                discoverClient.onNext(req.build());
                try {
                    countDownLatch.await();
                } catch (InterruptedException e) {
                    LOG.error("[ServerConnector] fail to wait check event type {}", eventType, e);
                }
                aBoolean = supportedResourcesType.get(eventType);
                if (null != aBoolean) {
                    return aBoolean;
                }
                LOG.error("[ServerConnector] timeout to wait check event type {}", eventType);
                throw new PolarisException(ErrorCode.API_TIMEOUT,
                        "[ServerConnector] timeout to check compatible for event type " + eventType);
            } finally {
                if (null != connection) {
                    connection.release(GrpcUtil.OP_KEY_CHECK_COMPATIBLE);
                }
            }
        }
    }

    @Override
    protected void submitServiceHandler(ServiceUpdateTask updateTask, long delayMs) {
        ClusterType targetCluster = updateTask.getTargetClusterType();
        if (updateTask.setStatus(Status.READY, Status.RUNNING)) {
            if (targetCluster == ClusterType.BUILTIN_CLUSTER) {
                LOG.info("[ServerConnector]task for service {} has been scheduled builtin", updateTask);
                buildInExecutor.schedule(updateTask, delayMs, TimeUnit.MILLISECONDS);
            } else {
                LOG.debug("[ServerConnector]task for service {} has been scheduled discover", updateTask);
                sendDiscoverExecutor.schedule(updateTask, delayMs, TimeUnit.MILLISECONDS);
            }
        }
    }

    @Override
    public void deRegisterServiceHandler(ServiceEventKey eventKey) throws PolarisException {
        checkDestroyed();
        ServiceUpdateTask serviceUpdateTask = updateTaskSet.get(eventKey);
        if (null != serviceUpdateTask) {
            boolean result = serviceUpdateTask.setType(Type.LONG_RUNNING, Type.TERMINATED);
            LOG.info("[ServerConnector]success to deRegister updateServiceTask {}, result is {}", eventKey, result);
        }
    }

    @Override
    public CommonProviderResponse registerInstance(CommonProviderRequest req, Map<String, String> customHeader)
            throws PolarisException {
        if (!isRegisterEnable()) {
            return null;
        }
        checkDestroyed();
        Connection connection = null;
        ServiceKey serviceKey = new ServiceKey(req.getNamespace(), req.getService());
        try {
            waitDiscoverReady();
            connection = connectionManager
                    .getConnection(GrpcUtil.OP_KEY_REGISTER_INSTANCE, ClusterType.SERVICE_DISCOVER_CLUSTER);
            req.setTargetServer(connectionToTargetNode(connection));
            PolarisGRPCGrpc.PolarisGRPCBlockingStub stub = PolarisGRPCGrpc.newBlockingStub(connection.getChannel());
            stub = GrpcUtil.attachRequestHeader(stub, GrpcUtil.nextInstanceRegisterReqId());
            stub = GrpcUtil.attachRequestHeader(stub, customHeader);
            stub = GrpcUtil.attachAccessToken(connectorConfig.getToken(), stub);
            ResponseProto.Response registerInstanceResponse = stub.withDeadlineAfter(req.getTimeoutMs(),
                    TimeUnit.MILLISECONDS).registerInstance(buildRegisterInstanceRequest(req));
            GrpcUtil.checkResponse(registerInstanceResponse);
            if (!registerInstanceResponse.hasInstance()) {
                throw new PolarisException(ErrorCode.SERVER_USER_ERROR,
                        "invalid register response: missing instance");
            }
            CommonProviderResponse resp = new CommonProviderResponse();
            resp.setInstanceID(registerInstanceResponse.getInstance().getId().getValue());
            resp.setExists(registerInstanceResponse.getCode().getValue() == ServerCodes.EXISTED_RESOURCE);
            return resp;
        } catch (Throwable t) {
            if (t instanceof PolarisException) {
                throw t;
            }
            if (null != connection) {
                connection.reportFail(ErrorCode.NETWORK_ERROR);
            }
            GrpcUtil.checkGrpcException(t);
            throw new RetriableException(ErrorCode.NETWORK_ERROR,
                    String.format("fail to register host %s:%d service %s", req.getHost(), req.getPort(), serviceKey),
                    t);
        } finally {
            if (null != connection) {
                connection.release(GrpcUtil.OP_KEY_REGISTER_INSTANCE);
            }
        }
    }

    private ServiceProto.Instance buildRegisterInstanceRequest(CommonProviderRequest req) {
        ServiceProto.Instance.Builder instanceBuilder = ServiceProto.Instance.newBuilder();
        instanceBuilder.setService(StringValue.newBuilder().setValue(req.getService()).build());
        instanceBuilder.setNamespace(StringValue.newBuilder().setValue(req.getNamespace()).build());
        if (StringUtils.isNotBlank(req.getToken())) {
            instanceBuilder.setServiceToken(StringValue.newBuilder().setValue(req.getToken()).build());
        }
        instanceBuilder.setHost(StringValue.newBuilder().setValue(req.getHost()).build());
        instanceBuilder.setPort(UInt32Value.newBuilder().setValue(req.getPort()).build());
        if (StringUtils.isNotBlank(req.getProtocol())) {
            instanceBuilder.setProtocol(StringValue.newBuilder().setValue(req.getProtocol()).build());
        }
        if (StringUtils.isNotBlank(req.getVersion())) {
            instanceBuilder.setVersion(StringValue.newBuilder().setValue(req.getVersion()).build());
        }
        if (null != req.getWeight()) {
            instanceBuilder.setWeight(UInt32Value.newBuilder().setValue(req.getWeight()).build());
        }
        if (null != req.getPriority()) {
            instanceBuilder.setPriority(UInt32Value.newBuilder().setValue(req.getPriority()).build());
        }
        if (null != req.getMetadata()) {
            for (Map.Entry<String, String> entry : req.getMetadata().entrySet()) {
                if (StringUtils.isBlank(entry.getValue())) {
                    entry.setValue("");
                }
            }
            instanceBuilder.putAllMetadata(req.getMetadata());
        }
        if (null != req.getTtl()) {
            ServiceProto.HealthCheck.Builder healthCheckBuilder = ServiceProto.HealthCheck.newBuilder();
            healthCheckBuilder.setType(ServiceProto.HealthCheck.HealthCheckType.HEARTBEAT);
            healthCheckBuilder.setHeartbeat(
                    ServiceProto.HeartbeatHealthCheck.newBuilder().setTtl(
                            UInt32Value.newBuilder().setValue(req.getTtl()).build()).build());
            instanceBuilder.setHealthCheck(healthCheckBuilder.build());
        }

        ModelProto.Location.Builder locationBuilder = ModelProto.Location.newBuilder();
        if (StringUtils.isNotBlank(req.getRegion())) {
            locationBuilder.setRegion(StringValue.newBuilder().setValue(req.getRegion()));
        }
        if (StringUtils.isNotBlank(req.getZone())) {
            locationBuilder.setZone(StringValue.newBuilder().setValue(req.getZone()));
        }
        if (StringUtils.isNotBlank(req.getCampus())) {
            locationBuilder.setCampus(StringValue.newBuilder().setValue(req.getCampus()));
        }
        ModelProto.Location location = locationBuilder.build();
        instanceBuilder.setLocation(location);
        if (StringUtils.isNotEmpty(req.getInstanceID())) {
            instanceBuilder.setId(StringValue.newBuilder().setValue(req.getInstanceID()));
        }

        return instanceBuilder.build();
    }

    private ServiceProto.Instance buildHeartbeatRequest(CommonProviderRequest req) {
        ServiceProto.Instance.Builder instanceBuilder = ServiceProto.Instance.newBuilder();
        if (StringUtils.isNotBlank(req.getInstanceID())) {
            instanceBuilder.setId(StringValue.newBuilder().setValue(req.getInstanceID()).build());
        }
        if (StringUtils.isNotBlank(req.getService())) {
            instanceBuilder.setService(StringValue.newBuilder().setValue(req.getService()).build());
        }
        if (StringUtils.isNotBlank(req.getHost())) {
            instanceBuilder.setHost(StringValue.newBuilder().setValue(req.getHost()).build());
        }
        if (StringUtils.isNotBlank(req.getNamespace())) {
            instanceBuilder.setNamespace(StringValue.newBuilder().setValue(req.getNamespace()).build());
        }
        if (req.getPort() > 0) {
            instanceBuilder.setPort(UInt32Value.of(req.getPort()));
        }
        if (StringUtils.isNotBlank(req.getToken())) {
            instanceBuilder.setServiceToken(StringValue.newBuilder().setValue(req.getToken()).build());
        }
        return instanceBuilder.build();
    }

    private ClientProto.Client buildReportRequest(ReportClientRequest req) {
        Client.Builder builder = Client.newBuilder().setHost(StringValue.newBuilder().setValue(req.getClientHost()))
                .setVersion(StringValue.newBuilder().setValue(req.getVersion()));
        builder.setType(ClientProto.Client.ClientType.SDK);
        Optional.ofNullable(req.getReporterMetaInfos()).ifPresent(reporterMetaInfos -> reporterMetaInfos.forEach(
                reporterMetaInfo -> builder.addStat(StatInfo.newBuilder()
                        .setTarget(StringValue.newBuilder().setValue(reporterMetaInfo.getTarget()).build())
                        .setPort(UInt32Value.newBuilder().setValue(reporterMetaInfo.getPort()).build())
                        .setPath(StringValue.newBuilder().setValue(reporterMetaInfo.getPath()).build())
                        .setProtocol(StringValue.newBuilder().setValue(reporterMetaInfo.getProtocol()).build())
                        .build())));
        builder.setId(StringValue.newBuilder().setValue(clientInstanceId).build());
        if (req.getConfigEnabled() != null) {
            builder.setConfigEnabled(BoolValue.newBuilder().setValue(req.getConfigEnabled()).build());
        }
        if (StringUtils.isNotBlank(req.getConfigMetadata())) {
            builder.setConfigMetadata(StringValue.newBuilder().setValue(req.getConfigMetadata()).build());
        }
        return builder.build();
    }

    private ServiceProto.Instance buildDeregisterInstanceRequest(CommonProviderRequest req) {
        ServiceProto.Instance.Builder instanceBuilder = ServiceProto.Instance.newBuilder();
        if (StringUtils.isNotBlank(req.getInstanceID())) {
            instanceBuilder.setId(StringValue.newBuilder().setValue(req.getInstanceID()).build());
        }
        if (StringUtils.isNotBlank(req.getNamespace())) {
            instanceBuilder.setNamespace(StringValue.newBuilder().setValue(req.getNamespace()).build());
        }
        if (StringUtils.isNotBlank(req.getService())) {
            instanceBuilder.setService(StringValue.newBuilder().setValue(req.getService()).build());
        }
        if (StringUtils.isNotBlank(req.getHost())) {
            instanceBuilder.setHost(StringValue.newBuilder().setValue(req.getHost()).build());
        }
        if (req.getPort() > 0) {
            instanceBuilder.setPort(UInt32Value.of(req.getPort()));
        }
        if (StringUtils.isNotBlank(req.getToken())) {
            instanceBuilder.setServiceToken(StringValue.newBuilder().setValue(req.getToken()).build());
        }
        return instanceBuilder.build();
    }

    @Override
    public void deregisterInstance(CommonProviderRequest req) throws PolarisException {
        if (!isRegisterEnable()) {
            return;
        }
        checkDestroyed();
        Connection connection = null;
        ServiceKey serviceKey = new ServiceKey(req.getNamespace(), req.getService());
        try {
            waitDiscoverReady();
            connection = connectionManager
                    .getConnection(GrpcUtil.OP_KEY_DEREGISTER_INSTANCE, ClusterType.SERVICE_DISCOVER_CLUSTER);
            req.setTargetServer(connectionToTargetNode(connection));
            PolarisGRPCGrpc.PolarisGRPCBlockingStub stub = PolarisGRPCGrpc.newBlockingStub(connection.getChannel());
            stub = GrpcUtil.attachRequestHeader(stub, GrpcUtil.nextInstanceDeRegisterReqId());
            stub = GrpcUtil.attachAccessToken(connectorConfig.getToken(), stub);
            ResponseProto.Response deregisterInstanceResponse = stub.withDeadlineAfter(req.getTimeoutMs(),
                    TimeUnit.MILLISECONDS).deregisterInstance(buildDeregisterInstanceRequest(req));
            GrpcUtil.checkResponse(deregisterInstanceResponse);
            LOG.debug("received deregister response {}", deregisterInstanceResponse);
        } catch (Throwable t) {
            if (t instanceof PolarisException) {
                //服务端异常不进行重试
                throw t;
            }
            if (null != connection) {
                connection.reportFail(ErrorCode.NETWORK_ERROR);
            }
            GrpcUtil.checkGrpcException(t);
            throw new RetriableException(ErrorCode.NETWORK_ERROR,
                    String.format("fail to deregister id %s, host %s:%d service %s",
                            req.getInstanceID(), req.getHost(), req.getPort(), serviceKey), t);
        } finally {
            if (null != connection) {
                connection.release(GrpcUtil.OP_KEY_DEREGISTER_INSTANCE);
            }
        }
    }

    @Override
    public void heartbeat(CommonProviderRequest req) throws PolarisException {
        if (!isRegisterEnable()) {
            return;
        }
        checkDestroyed();
        Connection connection = null;
        ServiceKey serviceKey = new ServiceKey(req.getNamespace(), req.getService());
        long startTimestamp = 0L;
        try {
            long t1 = System.currentTimeMillis();
            waitDiscoverReady();
            long t2 = System.currentTimeMillis();
            connection = connectionManager
                    .getConnection(GrpcUtil.OP_KEY_INSTANCE_HEARTBEAT, ClusterType.HEALTH_CHECK_CLUSTER);
            long t3 = System.currentTimeMillis();
            req.setTargetServer(connectionToTargetNode(connection));
            long t4 = System.currentTimeMillis();
            PolarisGRPCGrpc.PolarisGRPCBlockingStub stub = PolarisGRPCGrpc.newBlockingStub(connection.getChannel());
            long t5 = System.currentTimeMillis();
            stub = GrpcUtil.attachRequestHeader(stub, GrpcUtil.nextHeartbeatReqId());
            long t6 = System.currentTimeMillis();
            stub = GrpcUtil.attachAccessToken(connectorConfig.getToken(), stub);
            startTimestamp = System.currentTimeMillis();
            if (startTimestamp - t1 > 1000) {
                LOG.warn("waitDiscoverReady cost {} ms, getConnection cost {} ms, connectionToTargetNode cost {} ms, newBlockingStub cost {} ms, attachRequestHeader cost {} ms, attachAccessToken cost {} ms",
                        t2 - t1, t3 - t2, t4 - t3, t5 - t4, t6 - t5, startTimestamp - t6);
            } else if (LOG.isDebugEnabled()) {
                LOG.debug("waitDiscoverReady cost {} ms, getConnection cost {} ms, connectionToTargetNode cost {} ms, newBlockingStub cost {} ms, attachRequestHeader cost {} ms, attachAccessToken cost {} ms",
                        t2 - t1, t3 - t2, t4 - t3, t5 - t4, t6 - t5, startTimestamp - t6);
            }
            LOG.debug("start heartbeat at {} ms.", startTimestamp);
            ResponseProto.Response heartbeatResponse = stub.withDeadlineAfter(req.getTimeoutMs(),
                    TimeUnit.MILLISECONDS).heartbeat(buildHeartbeatRequest(req));
            GrpcUtil.checkResponse(heartbeatResponse);
            LOG.debug("received heartbeat response {}", heartbeatResponse);
        } catch (Throwable t) {
            LOG.warn("heartbeat fail, req: {}, msg: {}", req, t.getMessage());
            if (t instanceof PolarisException) {
                //服务端异常不进行重试
                throw t;
            }
            if (null != connection) {
                connection.reportFail(ErrorCode.NETWORK_ERROR);
            }
            GrpcUtil.checkGrpcException(t);
            throw new RetriableException(ErrorCode.NETWORK_ERROR,
                    String.format("fail to heartbeat id %s, host %s:%d service %s",
                            req.getInstanceID(), req.getHost(), req.getPort(), serviceKey), t);
        } finally {
            long endTimestamp = System.currentTimeMillis();
            long cost = endTimestamp - startTimestamp;
            if (cost > 1000) {
                LOG.warn("end heartbeat at {} ms. Diff {} ms", endTimestamp, cost);
            } else if (LOG.isDebugEnabled()) {
                LOG.debug("end heartbeat at {} ms. Diff {} ms", endTimestamp, cost);
            }
            if (null != connection) {
                connection.release(GrpcUtil.OP_KEY_INSTANCE_HEARTBEAT);
            }
        }
    }

    @Override
    public ReportClientResponse reportClient(ReportClientRequest req) throws PolarisException {
        checkDestroyed();
        waitDiscoverReady();
        Connection connection = null;
        ServiceKey serviceKey = new ServiceKey(req.getNamespace(), req.getService());
        try {
            connection = connectionManager
                    .getConnection(GrpcUtil.OP_KEY_REPORT_CLIENT, ClusterType.SERVICE_DISCOVER_CLUSTER);
            req.setTargetServer(connectionToTargetNode(connection));
            PolarisGRPCGrpc.PolarisGRPCBlockingStub stub = PolarisGRPCGrpc.newBlockingStub(connection.getChannel());
            stub = GrpcUtil.attachRequestHeader(stub, GrpcUtil.nextHeartbeatReqId());
            stub = GrpcUtil.attachAccessToken(connectorConfig.getToken(), stub);
            ClientProto.Client request = buildReportRequest(req);
            ResponseProto.Response response = stub.withDeadlineAfter(req.getTimeoutMs(),
                    TimeUnit.MILLISECONDS).reportClient(request);
            LOG.debug("reportClient req:{}, rsp:{}", req, TextFormat.shortDebugString(response));
            GrpcUtil.checkResponse(response);
            ReportClientResponse rsp = new ReportClientResponse();
            if (null == response.getClient().getLocation()) {
                throw new IllegalStateException(
                        String.format("unexpected null response from clientReport api, response:%s",
                                TextFormat.shortDebugString(response)));
            }
            rsp.setCampus(response.getClient().getLocation().getCampus().getValue());
            rsp.setZone(response.getClient().getLocation().getZone().getValue());
            rsp.setRegion(response.getClient().getLocation().getRegion().getValue());
            return rsp;
        } catch (Throwable t) {
            if (t instanceof PolarisException) {
                //服务端异常不进行重试
                throw t;
            }
            if (null != connection) {
                connection.reportFail(ErrorCode.NETWORK_ERROR);
            }
            GrpcUtil.checkGrpcException(t);
            throw new RetriableException(ErrorCode.NETWORK_ERROR,
                    String.format("fail to report client host %s, version %s service %s",
                            req.getClientHost(), req.getVersion(), serviceKey), t);
        } finally {
            if (null != connection) {
                connection.release(GrpcUtil.OP_KEY_REPORT_CLIENT);
            }
        }
    }

    @Override
    public synchronized AutoCloseable watchClientEvents(ClientEventHandler handler) throws PolarisException {
        checkDestroyed();
        if (clientEventHandler != null) {
            throw new PolarisException(ErrorCode.API_INVALID_ARGUMENT,
                    "watchClientEvents only supports one active handler");
        }
        this.clientEventHandler = handler;
        connectClientEventStream();
        return () -> {
            ClientEventStream stream = null;
            synchronized (GrpcConnector.this) {
                if (clientEventHandler == handler) {
                    clientEventHandler = null;
                    stream = clientEventStreamRef.getAndSet(null);
                }
            }
            if (stream != null) {
                stream.close();
            }
        };
    }

    /**
     * 重建配置生效查询事件流（由 ClientEventStream 断流时回调）。复用服务发现的任务调度：
     * 固定 500ms 延迟、sendDiscoverExecutor 线程池、destroy 检查，与 retryServiceUpdateTask 一致。
     *
     * @param broken 已断开的流
     */
    public void retryClientEventStream(ClientEventStream broken) {
        // 只重建当前活跃流，防止旧流的延迟重建覆盖新流
        if (clientEventStreamRef.get() != broken || broken.isUnimplemented() || isDestroyed()
                || clientEventHandler == null) {
            return;
        }
        clientEventStreamRef.compareAndSet(broken, null);
        sendDiscoverExecutor.schedule(this::connectClientEventStream, TASK_RETRY_INTERVAL_MS, TimeUnit.MILLISECONDS);
    }

    /**
     * 建立配置生效查询事件流。对齐 GrpcServiceUpdateTask#execute：先检查集群就绪与销毁状态，
     * 再取连接建流；构造与建流分离，先 CAS 登记活跃流引用再 start()，避免建流期异步 onError 丢失重建。
     */
    private void connectClientEventStream() {
        ClientEventHandler handler = clientEventHandler;
        if (handler == null || isDestroyed() || clientEventStreamRef.get() != null) {
            return;
        }
        if (!connectionManager.checkReady(ClusterType.SERVICE_DISCOVER_CLUSTER)) {
            LOG.debug("[ClientEvent] {} service is not ready, retry later", ClusterType.SERVICE_DISCOVER_CLUSTER);
            sendDiscoverExecutor.schedule(this::connectClientEventStream, TASK_RETRY_INTERVAL_MS,
                    TimeUnit.MILLISECONDS);
            return;
        }
        ClientEventStream stream = null;
        try {
            Connection connection = connectionManager.getConnection(GrpcUtil.OP_KEY_WATCH_CLIENT_EVENTS,
                    ClusterType.SERVICE_DISCOVER_CLUSTER);
            stream = new ClientEventStream(this, connection, handler);
            // 先登记再建流：start() 内注册观察者后异步 onError 即可被 retryClientEventStream 正常识别
            if (!clientEventStreamRef.compareAndSet(null, stream)) {
                stream.closeStream(false);
                return;
            }
            if (clientEventHandler == null || isDestroyed()) {
                // 登记与销毁/注销并发：由关闭路径负责清理,这里不再启动
                if (clientEventStreamRef.compareAndSet(stream, null)) {
                    stream.closeStream(false);
                }
                return;
            }
            stream.start();
        } catch (Throwable t) {
            // start() 失败时流已自关闭（closeStream 幂等释放连接）；getConnection 失败时未 acquire 无需释放
            if (stream != null) {
                clientEventStreamRef.compareAndSet(stream, null);
            }
            noteClientEventFailure(t);
            sendDiscoverExecutor.schedule(this::connectClientEventStream, TASK_RETRY_INTERVAL_MS,
                    TimeUnit.MILLISECONDS);
        }
    }

    /**
     * 记录一次建流/接收失败并分级记日志（对齐 Go shouldLogFailureAsWarn）：
     * 瞬时网络错误（UNAVAILABLE/DEADLINE_EXCEEDED，服务端滚动重启典型表现）始终记 warn；
     * 服务端 client 缓存未命中（NOT_FOUND）前 3 次记 warn（启动竞态可自愈），超出升 error；
     * 连续失败超阈值后降频，避免服务端长期不可用时刷屏。
     *
     * @param t 失败异常
     */
    public void noteClientEventFailure(Throwable t) {
        int count = clientEventFailCount.incrementAndGet();
        if (count > LOG_SUPPRESS_AFTER && count % LOG_SUPPRESS_EVERY != 0) {
            return;
        }
        boolean warnOnly = GrpcUtil.hasGrpcCode(t, io.grpc.Status.Code.UNAVAILABLE)
                || GrpcUtil.hasGrpcCode(t, io.grpc.Status.Code.DEADLINE_EXCEEDED)
                || (count <= NOT_FOUND_WARN_COUNT && GrpcUtil.hasGrpcCode(t, io.grpc.Status.Code.NOT_FOUND));
        if (warnOnly) {
            LOG.warn("[ClientEvent] watch stream failed (consecutive {}), clientId = {}: {}", count,
                    clientInstanceId, t == null ? "EOF" : t.getMessage());
        } else {
            LOG.error("[ClientEvent] watch stream failed (consecutive {}), clientId = {}", count, clientInstanceId,
                    t);
        }
    }

    /**
     * 收到有效服务端 PUSH 后重置连续失败计数。不能在 WATCH 刚发出时重置，
     * 否则服务端立即拒绝建流的循环会永远被当作第一次失败。
     */
    public void noteClientEventSuccess() {
        clientEventFailCount.set(0);
    }

    private ServiceContractProto.ServiceContract buildReportServiceContractRequest(ReportServiceContractRequest req) {
        ServiceContractProto.ServiceContract.Builder serviceContractBuilder =
                ServiceContractProto.ServiceContract.newBuilder();
        serviceContractBuilder.setName(StringUtils.defaultString(req.getName()));
        serviceContractBuilder.setService(StringUtils.defaultString(req.getService()));
        serviceContractBuilder.setNamespace(StringUtils.defaultString(req.getNamespace()));
        serviceContractBuilder.setProtocol(StringUtils.defaultString(req.getProtocol()));
        serviceContractBuilder.setVersion(StringUtils.defaultString(req.getVersion()));
        serviceContractBuilder.setContent(StringUtils.defaultString(req.getContent()));
        serviceContractBuilder.setRevision(StringUtils.defaultString(req.getRevision()));
        List<ServiceContractProto.InterfaceDescriptor> interfaceDescriptorList = new ArrayList<>();
        if (req.getInterfaceDescriptors() != null) {
            for (InterfaceDescriptor i : req.getInterfaceDescriptors()) {
                ServiceContractProto.InterfaceDescriptor.Builder interfaceDescriptorBuilder =
                        ServiceContractProto.InterfaceDescriptor.newBuilder();
                interfaceDescriptorBuilder.setName(StringUtils.defaultString(i.getName()));
                interfaceDescriptorBuilder.setMethod(StringUtils.defaultString(i.getMethod()));
                interfaceDescriptorBuilder.setPath(StringUtils.defaultString(i.getPath()));
                interfaceDescriptorBuilder.setContent(StringUtils.defaultString(i.getContent()));
                interfaceDescriptorList.add(interfaceDescriptorBuilder.build());
            }
        }
        serviceContractBuilder.addAllInterfaces(interfaceDescriptorList);
        if (req.getServiceFeatures() != null) {
            List<ServiceContractProto.ServiceFeature> serviceFeatureList = new ArrayList<>();
            for (ServiceFeature sf : req.getServiceFeatures()) {
                ServiceContractProto.ServiceFeature.Builder serviceFeatureBuilder =
                        ServiceContractProto.ServiceFeature.newBuilder();
                serviceFeatureBuilder.setType(sf.getType());
                serviceFeatureBuilder.setName(StringUtils.defaultString(sf.getName()));
                serviceFeatureBuilder.setDescription(StringUtils.defaultString(sf.getDescription()));
                serviceFeatureBuilder.setContent(StringUtils.defaultString(sf.getContent()));
                serviceFeatureBuilder.setStatus(sf.getStatus());
                serviceFeatureList.add(serviceFeatureBuilder.build());
            }
            serviceContractBuilder.addAllServiceFeatures(serviceFeatureList);
        }
        return serviceContractBuilder.build();
    }


    @Override
    public ReportServiceContractResponse reportServiceContract(ReportServiceContractRequest req) throws PolarisException {
        if (!isReportServiceContractEnable()) {
            return null;
        }
        checkDestroyed();
        Connection connection = null;
        ServiceKey serviceKey = new ServiceKey(req.getNamespace(), req.getService());
        try {
            waitDiscoverReady();
            connection = connectionManager
                    .getConnection(GrpcUtil.OP_KEY_REPORT_SERVICE_CONTRACT, ClusterType.SERVICE_DISCOVER_CLUSTER);
            req.setTargetServer(connectionToTargetNode(connection));
            PolarisServiceContractGRPCGrpc.PolarisServiceContractGRPCBlockingStub stub =
                    PolarisServiceContractGRPCGrpc.newBlockingStub(connection.getChannel());
            stub = GrpcUtil.attachRequestHeader(stub, GrpcUtil.nextReportServiceContractReqId());
            stub = GrpcUtil.attachAccessToken(connectorConfig.getToken(), stub);
            ResponseProto.Response reportServiceContractResponse = stub.withDeadlineAfter(req.getTimeoutMs(),
                    TimeUnit.MILLISECONDS).reportServiceContract(buildReportServiceContractRequest(req));
            GrpcUtil.checkResponse(reportServiceContractResponse);
            return new ReportServiceContractResponse();
        } catch (Throwable t) {
            if (t instanceof PolarisException) {
                throw t;
            }
            if (null != connection) {
                connection.reportFail(ErrorCode.NETWORK_ERROR);
            }
            GrpcUtil.checkGrpcException(t);
            throw new RetriableException(ErrorCode.NETWORK_ERROR, String.format("fail to report service contract, "
                    + "service %s", serviceKey), t);
        } finally {
            if (null != connection) {
                connection.release(GrpcUtil.OP_KEY_REPORT_SERVICE_CONTRACT);
            }
        }
    }

    @Override
    public ServiceRuleByProto getServiceContract(CommonServiceContractRequest req) throws PolarisException {
        if (!isReportServiceContractEnable()) {
            return null;
        }
        checkDestroyed();
        Connection connection = null;
        ServiceKey serviceKey = new ServiceKey(req.getNamespace(), req.getService());
        try {
            waitDiscoverReady();
            connection = connectionManager
                    .getConnection(GrpcUtil.OP_KEY_REPORT_SERVICE_CONTRACT, ClusterType.SERVICE_DISCOVER_CLUSTER);
            req.setTargetServer(connectionToTargetNode(connection));
            PolarisServiceContractGRPCGrpc.PolarisServiceContractGRPCBlockingStub stub =
                    PolarisServiceContractGRPCGrpc.newBlockingStub(connection.getChannel());
            stub = GrpcUtil.attachRequestHeader(stub, GrpcUtil.nextReportServiceContractReqId());
            stub = GrpcUtil.attachAccessToken(connectorConfig.getToken(), stub);
            ResponseProto.Response response = stub.withDeadlineAfter(req.getTimeoutMs(),
                    TimeUnit.MILLISECONDS).getServiceContract(req.toQuerySpec());
            GrpcUtil.checkResponse(response);
            ServiceContractProto.ServiceContract remoteVal = response.getServiceContract();
            return new ServiceRuleByProto(remoteVal, remoteVal.getRevision(), false, EventType.SERVICE_CONTRACT);
        } catch (Throwable t) {
            if (t instanceof PolarisException) {
                throw t;
            }
            if (null != connection) {
                connection.reportFail(ErrorCode.NETWORK_ERROR);
            }
            GrpcUtil.checkGrpcException(t);
            throw new RetriableException(ErrorCode.NETWORK_ERROR, String.format("fail to report service contract, "
                    + "service %s", serviceKey), t);
        } finally {
            if (null != connection) {
                connection.release(GrpcUtil.OP_KEY_REPORT_SERVICE_CONTRACT);
            }
        }
    }

    @Override
    public void updateServers(ServiceEventKey svcEventKey) {
        connectionManager.makeReady(svcEventKey);
    }

    @Override
    public boolean isInitialized() {
        return initialized;
    }

    @Override
    public String getName() {
        return DefaultPlugins.SERVER_CONNECTOR_GRPC;
    }

    @Override
    public String getId() {
        return id;
    }

    @Override
    public boolean isRegisterEnable() {
        return isRegisterEnable;
    }

    @Override
    public boolean isDiscoveryEnable() {
        return isDiscoveryEnable;
    }

    @Override
    public boolean isReportServiceContractEnable() {
        return isReportServiceContractEnable;
    }

    @Override
    public PluginType getType() {
        return PluginTypes.SERVER_CONNECTOR.getBaseType();
    }


    @Override
    public void postContextInit(Extensions extensions) throws PolarisException {
        if (initialized) {
            connectionManager.setExtensions(extensions);
            // 计划换节点（SwitchServerTask）时关闭当前事件流并触发重建到新节点——
            // 本流不进 streamClients 清理链路，不注册回调会永久钉死在旧节点的旧 channel 上
            connectionManager.setCallbackOnSwitched(connID -> {
                ClientEventStream stream = clientEventStreamRef.getAndSet(null);
                if (stream != null && !isDestroyed()) {
                    LOG.info("[ClientEvent] server switched to {}, close event stream and rebuild", connID);
                    stream.closeStream(false);
                    sendDiscoverExecutor.schedule(this::connectClientEventStream, TASK_RETRY_INTERVAL_MS,
                            TimeUnit.MILLISECONDS);
                }
            });
            this.updateServiceExecutor.scheduleWithFixedDelay(new ClearIdleStreamClientTask(),
                    this.connectionIdleTimeoutMs, this.connectionIdleTimeoutMs, TimeUnit.MILLISECONDS);
            if (standalone) {
                this.updateServiceExecutor.scheduleWithFixedDelay(new UpdateServiceTask(), TASK_RETRY_INTERVAL_MS,
                        TASK_RETRY_INTERVAL_MS, TimeUnit.MILLISECONDS);
            }
        }
    }

    @Override
    public void doDestroy() {
        if (initialized) {
            LOG.info("start to destroy connector {}", getName());
            clientEventHandler = null;
            ClientEventStream eventStream = clientEventStreamRef.getAndSet(null);
            if (eventStream != null) {
                try {
                    eventStream.close();
                } catch (Throwable t) {
                    LOG.warn("[ClientEvent] close client event stream failed on destroy", t);
                }
            }
            ThreadPoolUtils.waitAndStopThreadPools(
                    new ExecutorService[]{sendDiscoverExecutor, buildInExecutor, updateServiceExecutor});
            destroyStreamClient();
            if (null != connectionManager) {
                connectionManager.destroy();
            }
        }
    }

    public ConnectionManager getConnectionManager() {
        return connectionManager;
    }

    /**
     * 获取客户端实例 ID（与 ReportClient 上报一致），供 WatchClientEvents 首帧自证身份。
     *
     * @return 客户端实例 ID
     */
    public String getClientInstanceId() {
        return clientInstanceId;
    }


    public AtomicReference<SpecStreamClient> getStreamClient(ClusterType clusterType) {
        return streamClients.get(clusterType);
    }

    AtomicReference<SpecStreamClient> getStreamClient(ClusterType clusterType, ServiceType serviceType) {
        AtomicReference<SpecStreamClient> result;
        if (serviceType == null) {
            result = getStreamClient(clusterType);
        } else {
            Map<ClusterType, AtomicReference<SpecStreamClient>> byCluster = typedStreamClients.get(serviceType);
            if (byCluster == null) {
                throw new PolarisException(ErrorCode.API_INVALID_ARGUMENT,
                        "Unsupported service type for stream discovery: " + serviceType);
            }
            result = byCluster.get(clusterType);
        }
        return result;
    }

    private Collection<AtomicReference<SpecStreamClient>> allStreamClients() {
        List<AtomicReference<SpecStreamClient>> clients = new ArrayList<>(streamClients.values());
        typedStreamClients.values().forEach(byCluster -> clients.addAll(byCluster.values()));
        return clients;
    }

    public long getConnectionIdleTimeoutMs() {
        return connectionIdleTimeoutMs;
    }

    /**
     * 清理过期的streamClient
     */
    private class ClearIdleStreamClientTask implements Runnable {

        @Override
        public void run() {
            for (AtomicReference<SpecStreamClient> streamClientRef : allStreamClients()) {
                SpecStreamClient streamClient = streamClientRef.get();
                if (null == streamClient) {
                    continue;
                }
                streamClient.syncCloseExpireStream();
            }
        }
    }

    private void destroyStreamClient() {
        for (AtomicReference<SpecStreamClient> streamClientRef : allStreamClients()) {
            SpecStreamClient streamClient = streamClientRef.get();
            if (null == streamClient) {
                continue;
            }
            streamClient.closeStream(true);
        }
    }

    public ServerConnectorConfigImpl getConnectorConfig() {
        return connectorConfig;
    }
}
