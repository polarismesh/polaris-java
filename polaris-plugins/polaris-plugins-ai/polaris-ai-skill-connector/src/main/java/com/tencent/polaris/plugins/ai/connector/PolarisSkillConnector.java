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

package com.tencent.polaris.plugins.ai.connector;

import com.tencent.polaris.api.config.global.ClusterType;
import com.tencent.polaris.api.config.plugin.DefaultPlugins;
import com.tencent.polaris.api.exception.ErrorCode;
import com.tencent.polaris.api.exception.PolarisException;
import com.tencent.polaris.api.exception.RetriableException;
import com.tencent.polaris.api.exception.ServerCodes;
import com.tencent.polaris.api.exception.ServerErrorResponseException;
import com.tencent.polaris.api.plugin.PluginType;
import com.tencent.polaris.api.plugin.common.InitContext;
import com.tencent.polaris.api.plugin.common.PluginTypes;
import com.tencent.polaris.api.plugin.compose.Extensions;
import com.tencent.polaris.api.plugin.skill.SkillConnector;
import com.tencent.polaris.api.plugin.skill.SkillDownloadRequest;
import com.tencent.polaris.api.plugin.skill.SkillDownloadResponse;
import com.tencent.polaris.api.plugin.skill.SkillGetRequest;
import com.tencent.polaris.api.plugin.skill.SkillGetResponse;
import com.tencent.polaris.api.plugin.skill.SkillListRequest;
import com.tencent.polaris.api.plugin.skill.SkillListResponse;
import com.tencent.polaris.factory.config.skill.SkillConnectorConfigImpl;
import com.tencent.polaris.logging.LoggerFactory;
import com.tencent.polaris.plugins.connector.grpc.Connection;
import com.tencent.polaris.plugins.connector.grpc.ConnectionManager;
import com.tencent.polaris.plugins.connector.grpc.GrpcUtil;
import com.tencent.polaris.specification.api.v1.skill.manage.PolarisSkillGrpc;
import com.tencent.polaris.specification.api.v1.skill.manage.PolarisSkillGRPCService;
import org.slf4j.Logger;

import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/**
 * gRPC SkillConnector against PolarisSkill.
 */
public class PolarisSkillConnector implements SkillConnector {

    private static final Logger LOG = LoggerFactory.getLogger(PolarisSkillConnector.class);

    private static final String OP_GET_SKILL = "GetSkill";

    private static final String OP_LIST_SKILLS = "GetSkillList";

    private static final String OP_DOWNLOAD_SKILL = "DownloadSkill";

    /**
     * Skill traffic uses ai.skill.serverConnector.addresses, not the discover cluster.
     */
    private static final ClusterType SKILL_CLUSTER = ClusterType.BUILTIN_CLUSTER;

    private ConnectionManager connectionManager;

    private SkillConnectorConfigImpl connectorConfig;

    @Override
    public String getName() {
        return DefaultPlugins.POLARIS_SKILL_CONNECTOR_TYPE;
    }

    @Override
    public PluginType getType() {
        return PluginTypes.SKILL_CONNECTOR.getBaseType();
    }

    @Override
    public void init(InitContext ctx) throws PolarisException {
        CompletableFuture<String> readyFuture = new CompletableFuture<>();
        Map<ClusterType, CompletableFuture<String>> futures = new HashMap<>();
        futures.put(SKILL_CLUSTER, readyFuture);
        this.connectorConfig = ctx.getConfig().getAi().getSkill().getServerConnector();
        this.connectionManager = new ConnectionManager(ctx, connectorConfig, futures);
    }

    @Override
    public void postContextInit(Extensions ctx) throws PolarisException {
        connectionManager.setExtensions(ctx);
    }

    @Override
    public void destroy() {
        if (connectionManager != null) {
            connectionManager.destroy();
        }
    }

    @Override
    public SkillGetResponse getSkill(SkillGetRequest request) {
        Connection connection = null;
        long startTime = System.currentTimeMillis();
        SkillGetResponse result;
        try {
            connection = connectionManager.getConnection(OP_GET_SKILL, SKILL_CLUSTER);
            if (LOG.isDebugEnabled()) {
                LOG.debug("start to get skill, namespace={}, name={}, version={}, connection={}",
                        request.getNamespace(), request.getName(), request.getVersion(),
                        getConnectionInfo(connection));
            }
            PolarisSkillGrpc.PolarisSkillBlockingStub stub = newStub(connection);
            stub = withDeadline(stub, connectorConfig.getMessageTimeout());
            PolarisSkillGRPCService.GetSkillResponse proto = stub.getSkill(SkillProtoConverter.toGetRequest(request));
            result = handleGetResponse(proto);
            if (LOG.isDebugEnabled()) {
                LOG.debug("finish get skill, namespace={}, name={}, requestVersion={}, responseVersion={}, code={}, "
                                + "cost={}ms, contentLength={}", request.getNamespace(), request.getName(),
                        request.getVersion(), getResponseVersion(result), result.getCode(),
                        System.currentTimeMillis() - startTime, getContentLength(result.getContent()));
            }
        } catch (Throwable throwable) {
            LOG.warn("fail to get skill, namespace={}, name={}, version={}, connection={}, serverCode={}, "
                            + "errorCode={}, cost={}ms, error={}", request.getNamespace(),
                    request.getName(), request.getVersion(), getConnectionInfo(connection),
                    getServerCode(throwable), getErrorCode(throwable),
                    System.currentTimeMillis() - startTime, throwable.getMessage(), throwable);
            reportFail(connection, throwable);
            throw wrapNetworkError("failed to get skill", request.getNamespace(), request.getName(), throwable);
        } finally {
            release(connection, OP_GET_SKILL);
        }
        return result;
    }

    @Override
    public SkillListResponse listSkills(SkillListRequest request) {
        Connection connection = null;
        long startTime = System.currentTimeMillis();
        SkillListResponse result;
        try {
            connection = connectionManager.getConnection(OP_LIST_SKILLS, SKILL_CLUSTER);
            if (LOG.isDebugEnabled()) {
                LOG.debug("start to list skills, namespace={}, name={}, tag={}, owner={}, scope={}, keyword={}, "
                                + "orderBy={}, orderType={}, offset={}, limit={}, connection={}",
                        request.getNamespace(), request.getName(), request.getTag(), request.getOwner(),
                        request.getScope(), request.getKeyword(), request.getOrderBy(), request.getOrderType(),
                        request.getOffset(), request.getLimit(), getConnectionInfo(connection));
            }
            PolarisSkillGrpc.PolarisSkillBlockingStub stub = newStub(connection);
            stub = withDeadline(stub, connectorConfig.getMessageTimeout());
            PolarisSkillGRPCService.ListSkillsResponse proto =
                    stub.getSkillList(SkillProtoConverter.toListRequest(request));
            result = handleListResponse(proto);
            if (LOG.isDebugEnabled()) {
                LOG.debug("finish list skills, namespace={}, name={}, code={}, total={}, returned={}, cost={}ms",
                        request.getNamespace(), request.getName(), result.getCode(), result.getTotal(),
                        result.getResources() == null ? 0 : result.getResources().size(),
                        System.currentTimeMillis() - startTime);
            }
        } catch (Throwable throwable) {
            LOG.warn("fail to list skills, namespace={}, name={}, tag={}, owner={}, scope={}, keyword={}, "
                            + "connection={}, serverCode={}, errorCode={}, cost={}ms, error={}",
                    request.getNamespace(), request.getName(), request.getTag(), request.getOwner(),
                    request.getScope(), request.getKeyword(), getConnectionInfo(connection),
                    getServerCode(throwable), getErrorCode(throwable), System.currentTimeMillis() - startTime,
                    throwable.getMessage(), throwable);
            reportFail(connection, throwable);
            throw wrapNetworkError("failed to list skills", request.getNamespace(), request.getName(), throwable);
        } finally {
            release(connection, OP_LIST_SKILLS);
        }
        return result;
    }

    @Override
    public SkillDownloadResponse downloadSkill(SkillDownloadRequest request) {
        Connection connection = null;
        long startTime = System.currentTimeMillis();
        long timeout = getDownloadTimeout(request);
        SkillDownloadResponse result;
        try {
            connection = connectionManager.getConnection(OP_DOWNLOAD_SKILL, SKILL_CLUSTER);
            if (LOG.isDebugEnabled()) {
                LOG.debug("start to download skill, namespace={}, name={}, version={}, tag={}, format={}, "
                                + "timeout={}ms, connection={}", request.getNamespace(), request.getName(),
                        request.getVersion(), request.getTag(), request.getFormat(), timeout,
                        getConnectionInfo(connection));
            }
            PolarisSkillGrpc.PolarisSkillBlockingStub stub = newStub(connection);
            stub = withDeadline(stub, timeout);
            Iterator<PolarisSkillGRPCService.DownloadSkillResponse> iterator =
                    stub.downloadSkill(SkillProtoConverter.toDownloadRequest(request));
            result = handleDownloadResponse(SkillProtoConverter.assembleDownload(iterator));
            if (LOG.isDebugEnabled()) {
                LOG.debug("finish download skill, namespace={}, name={}, requestVersion={}, responseVersion={}, "
                                + "format={}, code={}, filename={}, totalSize={}, zipBytes={}, contentLength={}, "
                                + "cost={}ms", request.getNamespace(), request.getName(), request.getVersion(),
                        result.getVersion(), request.getFormat(), result.getCode(), result.getFilename(),
                        result.getTotalSize(), result.getZipContent() == null ? 0 : result.getZipContent().length,
                        getContentLength(result.getContent()), System.currentTimeMillis() - startTime);
            }
        } catch (Throwable throwable) {
            LOG.warn("fail to download skill, namespace={}, name={}, version={}, format={}, timeout={}ms, "
                            + "connection={}, serverCode={}, errorCode={}, cost={}ms, error={}",
                    request.getNamespace(), request.getName(), request.getVersion(), request.getFormat(), timeout,
                    getConnectionInfo(connection), getServerCode(throwable), getErrorCode(throwable),
                    System.currentTimeMillis() - startTime, throwable.getMessage(), throwable);
            reportFail(connection, throwable);
            throw wrapNetworkError("failed to download skill", request.getNamespace(), request.getName(), throwable);
        } finally {
            release(connection, OP_DOWNLOAD_SKILL);
        }
        return result;
    }

    /**
     * Build a blocking stub on the given connection.
     *
     * @param connection skill gRPC connection
     * @return blocking stub
     */
    PolarisSkillGrpc.PolarisSkillBlockingStub newStub(Connection connection) {
        PolarisSkillGrpc.PolarisSkillBlockingStub stub = PolarisSkillGrpc.newBlockingStub(connection.getChannel());
        stub = GrpcUtil.attachRequestHeader(stub, GrpcUtil.nextInstanceRegisterReqId());
        stub = GrpcUtil.attachAccessToken(connectorConfig.getToken(), stub);
        return stub;
    }

    private PolarisSkillGrpc.PolarisSkillBlockingStub withDeadline(
            PolarisSkillGrpc.PolarisSkillBlockingStub stub, long timeout) {
        return stub.withDeadlineAfter(timeout, TimeUnit.MILLISECONDS);
    }

    private long getDownloadTimeout(SkillDownloadRequest request) {
        long timeout = connectorConfig.getMessageTimeout();
        if ("zip".equalsIgnoreCase(request.getFormat())) {
            timeout = connectorConfig.getDownloadTimeout();
        }
        return timeout;
    }

    private SkillGetResponse handleGetResponse(PolarisSkillGRPCService.GetSkillResponse proto) {
        int code = proto.getCode();
        SkillGetResponse result;
        if (isExpectedCode(code)) {
            result = SkillProtoConverter.toGetResponse(proto);
        } else {
            throw ServerErrorResponseException.build(code, proto.getInfo());
        }
        return result;
    }

    private SkillListResponse handleListResponse(PolarisSkillGRPCService.ListSkillsResponse proto) {
        int code = proto.getCode();
        SkillListResponse result;
        if (isExpectedCode(code)) {
            result = SkillProtoConverter.toListResponse(proto);
        } else {
            throw ServerErrorResponseException.build(code, proto.getInfo());
        }
        return result;
    }

    private SkillDownloadResponse handleDownloadResponse(SkillDownloadResponse response) {
        SkillDownloadResponse result;
        if (isExpectedCode(response.getCode())) {
            result = response;
        } else {
            throw ServerErrorResponseException.build(response.getCode(), response.getInfo());
        }
        return result;
    }

    private boolean isExpectedCode(int code) {
        return code == ServerCodes.EXECUTE_SUCCESS || code == ServerCodes.NOT_FOUND_RESOURCE || code == 0;
    }

    private void reportFail(Connection connection, Throwable throwable) {
        if (connection != null && !(throwable instanceof PolarisException)) {
            connection.reportFail(ErrorCode.NETWORK_ERROR);
        }
        if (throwable instanceof PolarisException) {
            throw (PolarisException) throwable;
        }
        GrpcUtil.checkGrpcException(throwable);
    }

    private RetriableException wrapNetworkError(String message, String namespace, String name, Throwable throwable) {
        return new RetriableException(ErrorCode.NETWORK_ERROR,
                String.format("%s. namespace = %s, name = %s", message, namespace, name), throwable);
    }

    private void release(Connection connection, String opKey) {
        if (connection != null) {
            connection.release(opKey);
        }
    }

    private String getResponseVersion(SkillGetResponse response) {
        return response.getResourceVersion() == null ? null : response.getResourceVersion().getVersion();
    }

    private int getContentLength(String content) {
        return content == null ? 0 : content.length();
    }

    private String getConnectionInfo(Connection connection) {
        String connectionInfo = null;
        if (connection != null && connection.getConnID() != null) {
            connectionInfo = connection.getConnID().getHost() + ":" + connection.getConnID().getPort();
        }
        return connectionInfo;
    }

    private int getServerCode(Throwable throwable) {
        int serverCode = 0;
        if (throwable instanceof ServerErrorResponseException) {
            serverCode = ((ServerErrorResponseException) throwable).getServerCode();
        }
        return serverCode;
    }

    private String getErrorCode(Throwable throwable) {
        String errorCode = null;
        if (throwable instanceof PolarisException) {
            errorCode = ((PolarisException) throwable).getCode().name();
        } else {
            errorCode = ErrorCode.NETWORK_ERROR.name();
        }
        return errorCode;
    }
}
