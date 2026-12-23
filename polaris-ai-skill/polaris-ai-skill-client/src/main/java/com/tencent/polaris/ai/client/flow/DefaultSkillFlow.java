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

package com.tencent.polaris.ai.client.flow;

import com.tencent.polaris.ai.api.flow.SkillFlow;
import com.tencent.polaris.ai.client.internal.SkillPersistentHandler;
import com.tencent.polaris.annonation.JustForTest;
import com.tencent.polaris.api.config.skill.SkillConnectorConfig;
import com.tencent.polaris.api.config.global.FlowConfig;
import com.tencent.polaris.api.control.Destroyable;
import com.tencent.polaris.api.exception.ErrorCode;
import com.tencent.polaris.api.exception.PolarisException;
import com.tencent.polaris.api.exception.ServerCodes;
import com.tencent.polaris.api.plugin.common.PluginTypes;
import com.tencent.polaris.api.plugin.skill.SkillConnector;
import com.tencent.polaris.api.plugin.skill.SkillDownloadRequest;
import com.tencent.polaris.api.plugin.skill.SkillDownloadResponse;
import com.tencent.polaris.api.plugin.skill.SkillGetRequest;
import com.tencent.polaris.api.plugin.skill.SkillGetResponse;
import com.tencent.polaris.api.plugin.skill.SkillListRequest;
import com.tencent.polaris.api.plugin.skill.SkillListResponse;
import com.tencent.polaris.api.utils.StringUtils;
import com.tencent.polaris.client.api.SDKContext;
import com.tencent.polaris.logging.LoggerFactory;
import org.slf4j.Logger;

import java.io.IOException;

/**
 * Default skill flow with persist fallback.
 *
 * <p>Get and download call the remote connector first. Successful payloads are written to
 * disk asynchronously. On {@link ErrorCode#NETWORK_ERROR}, if fallback-to-local-cache is
 * enabled, the last persisted payload is returned. List is remote-only and does not persist.
 *
 * <p>When the request version is empty, the resolved remote version is stored as the active
 * pointer so later fallbacks can locate the last seen version.
 */
public class DefaultSkillFlow implements SkillFlow {

    private static final Logger LOG = LoggerFactory.getLogger(DefaultSkillFlow.class);

    private static final String FORMAT_MARKDOWN = "markdown";

    private SkillConnector skillConnector;

    private SkillPersistentHandler persistentHandler;

    private boolean fallbackToLocalCache;

    public DefaultSkillFlow() {
    }

    @JustForTest
    public DefaultSkillFlow(SkillConnector skillConnector, SkillPersistentHandler persistentHandler,
            boolean fallbackToLocalCache) {
        this.skillConnector = skillConnector;
        this.persistentHandler = persistentHandler;
        this.fallbackToLocalCache = fallbackToLocalCache;
    }

    @Override
    public String getName() {
        return FlowConfig.DEFAULT_FLOW_NAME;
    }

    @Override
    public void setSDKContext(SDKContext sdkContext) {
        SkillConnectorConfig connectorConfig = sdkContext.getConfig().getAi().getSkill().getServerConnector();
        this.skillConnector = (SkillConnector) sdkContext.getExtensions().getPlugins()
                .getPlugin(PluginTypes.SKILL_CONNECTOR.getBaseType(), connectorConfig.getConnectorType());
        this.fallbackToLocalCache = Boolean.TRUE.equals(connectorConfig.getFallbackToLocalCache());
        this.persistentHandler = createPersistentHandler(connectorConfig);
        LOG.info("skill flow initialized, connectorType={}, fallbackToLocalCache={}, persistEnable={}, "
                        + "persistDir={}, persistHandlerReady={}", connectorConfig.getConnectorType(),
                this.fallbackToLocalCache, connectorConfig.getPersistEnable(), connectorConfig.getPersistDir(),
                this.persistentHandler != null);
        registerDestroyHook(sdkContext);
    }

    /**
     * Fetch a skill remotely, persist on success, or serve local cache on network error.
     */
    @Override
    public SkillGetResponse getSkill(SkillGetRequest request) throws PolarisException {
        SkillGetResponse result;
        try {
            result = skillConnector.getSkill(request);
            if (LOG.isDebugEnabled()) {
                LOG.debug("get skill from remote finished, namespace={}, name={}, requestVersion={}, "
                                + "resolvedVersion={}, code={}, contentLength={}", request.getNamespace(),
                        request.getName(), request.getVersion(), resolveGetVersion(request, result),
                        result.getCode(), result.getContent() == null ? 0 : result.getContent().length());
            }
            persistGetSuccess(request, result);
        } catch (PolarisException exception) {
            LOG.warn("get skill remote failed, namespace={}, name={}, requestVersion={}, code={}, fallbackEnabled={}, "
                            + "persistReady={}, error={}", request.getNamespace(), request.getName(),
                    request.getVersion(), exception.getCode(), fallbackToLocalCache, persistentHandler != null,
                    exception.getMessage());
            result = fallbackGetSkill(request, exception);
            if (result == null) {
                LOG.warn("get skill fallback not found, namespace={}, name={}, requestVersion={}, code={}",
                        request.getNamespace(), request.getName(), request.getVersion(), exception.getCode());
                throw exception;
            }
            LOG.info("get skill fallback success, namespace={}, name={}, requestVersion={}, cacheVersion={}, code={}, "
                            + "contentLength={}", request.getNamespace(), request.getName(), request.getVersion(),
                    getResponseVersion(result), result.getCode(),
                    result.getContent() == null ? 0 : result.getContent().length());
        }
        return result;
    }

    @Override
    public SkillListResponse listSkills(SkillListRequest request) throws PolarisException {
        long startTime = System.currentTimeMillis();
        try {
            SkillListResponse result = skillConnector.listSkills(request);
            if (LOG.isDebugEnabled()) {
                LOG.debug("list skills finished, namespace={}, name={}, tag={}, owner={}, scope={}, keyword={}, "
                                + "code={}, total={}, returned={}, cost={}ms", request.getNamespace(),
                        request.getName(), request.getTag(), request.getOwner(), request.getScope(),
                        request.getKeyword(), result.getCode(), result.getTotal(),
                        result.getResources() == null ? 0 : result.getResources().size(),
                        System.currentTimeMillis() - startTime);
            }
            return result;
        } catch (PolarisException exception) {
            LOG.warn("list skills failed, namespace={}, name={}, tag={}, owner={}, scope={}, keyword={}, cost={}ms",
                    request.getNamespace(), request.getName(), request.getTag(), request.getOwner(),
                    request.getScope(), request.getKeyword(), System.currentTimeMillis() - startTime,
                    exception.getMessage());
            throw exception;
        }
    }

    /**
     * Download a skill package remotely, persist on success, or serve local cache on network error.
     */
    @Override
    public SkillDownloadResponse downloadSkill(SkillDownloadRequest request) throws PolarisException {
        SkillDownloadResponse result;
        try {
            result = skillConnector.downloadSkill(request);
            if (LOG.isDebugEnabled()) {
                LOG.debug("download skill from remote finished, namespace={}, name={}, requestVersion={}, "
                                + "resolvedVersion={}, format={}, code={}, filename={}, totalSize={}, "
                                + "contentLength={}, zipBytes={}", request.getNamespace(), request.getName(),
                        request.getVersion(), resolveDownloadVersion(request, result),
                        normalizeFormat(request.getFormat()), result.getCode(), result.getFilename(),
                        result.getTotalSize(), result.getContent() == null ? 0 : result.getContent().length(),
                        result.getZipContent() == null ? 0 : result.getZipContent().length);
            }
            persistDownloadSuccess(request, result);
        } catch (PolarisException exception) {
            LOG.warn("download skill remote failed, namespace={}, name={}, requestVersion={}, format={}, code={}, "
                            + "fallbackEnabled={}, persistReady={}, error={}", request.getNamespace(),
                    request.getName(), request.getVersion(), normalizeFormat(request.getFormat()),
                    exception.getCode(), fallbackToLocalCache, persistentHandler != null,
                    exception.getMessage());
            result = fallbackDownload(request, exception);
            if (result == null) {
                LOG.warn("download skill fallback not found, namespace={}, name={}, requestVersion={}, format={}, "
                                + "code={}", request.getNamespace(), request.getName(), request.getVersion(),
                        normalizeFormat(request.getFormat()), exception.getCode());
                throw exception;
            }
            LOG.info("download skill fallback success, namespace={}, name={}, requestVersion={}, cacheVersion={}, "
                            + "format={}, code={}, filename={}, contentLength={}, zipBytes={}",
                    request.getNamespace(), request.getName(), request.getVersion(), result.getVersion(),
                    normalizeFormat(request.getFormat()), result.getCode(), result.getFilename(),
                    result.getContent() == null ? 0 : result.getContent().length(),
                    result.getZipContent() == null ? 0 : result.getZipContent().length);
        }
        return result;
    }

    /**
     * Persist a successful GetSkill payload and refresh the active version when unset.
     */
    private void persistGetSuccess(SkillGetRequest request, SkillGetResponse response) {
        if (isExecuteSuccess(response.getCode()) && persistentHandler != null) {
            String version = resolveGetVersion(request, response);
            if (StringUtils.isNotBlank(version)) {
                persistentHandler.asyncSaveGetSkill(request.getNamespace(), request.getName(), version, response);
                saveActiveIfNeeded(request.getNamespace(), request.getName(), request.getVersion(), version);
            } else {
                if (LOG.isDebugEnabled()) {
                    LOG.debug("skip persisting get skill because version is blank, namespace={}, name={}, code={}",
                            request.getNamespace(), request.getName(), response.getCode());
                }
            }
        } else if (persistentHandler == null) {
            if (LOG.isDebugEnabled()) {
                LOG.debug("skip persisting get skill because persist handler is unavailable, namespace={}, name={}, "
                                + "code={}", request.getNamespace(), request.getName(), response.getCode());
            }
        } else {
            if (LOG.isDebugEnabled()) {
                LOG.debug("skip persisting get skill because response is unsuccessful, namespace={}, name={}, "
                                + "code={}", request.getNamespace(), request.getName(), response.getCode());
            }
        }
    }

    /**
     * Persist a successful download payload and refresh the active version when unset.
     */
    private void persistDownloadSuccess(SkillDownloadRequest request, SkillDownloadResponse response) {
        if (isExecuteSuccess(response.getCode()) && persistentHandler != null) {
            String version = resolveDownloadVersion(request, response);
            if (StringUtils.isNotBlank(version)) {
                String format = normalizeFormat(request.getFormat());
                persistentHandler.asyncSaveDownload(request.getNamespace(), request.getName(), version, format,
                        response);
                saveActiveIfNeeded(request.getNamespace(), request.getName(), request.getVersion(), version);
            } else {
                if (LOG.isDebugEnabled()) {
                    LOG.debug("skip persisting download skill because version is blank, namespace={}, name={}, "
                                    + "format={}, code={}", request.getNamespace(), request.getName(),
                            normalizeFormat(request.getFormat()), response.getCode());
                }
            }
        } else if (persistentHandler == null) {
            if (LOG.isDebugEnabled()) {
                LOG.debug("skip persisting download skill because persist handler is unavailable, namespace={}, "
                                + "name={}, format={}, code={}", request.getNamespace(), request.getName(),
                        normalizeFormat(request.getFormat()), response.getCode());
            }
        } else {
            if (LOG.isDebugEnabled()) {
                LOG.debug("skip persisting download skill because response is unsuccessful, namespace={}, name={}, "
                                + "format={}, code={}", request.getNamespace(), request.getName(),
                        normalizeFormat(request.getFormat()), response.getCode());
            }
        }
    }

    /**
     * Load GetSkill from disk when fallback is allowed; otherwise return null.
     */
    private SkillGetResponse fallbackGetSkill(SkillGetRequest request, PolarisException exception) {
        SkillGetResponse result = null;
        if (allowFallback(exception)) {
            String version = resolveFallbackVersion(request.getNamespace(), request.getName(), request.getVersion());
            if (StringUtils.isNotBlank(version)) {
                LOG.info("try to load get skill from local cache, namespace={}, name={}, requestVersion={}, "
                                + "fallbackVersion={}", request.getNamespace(), request.getName(),
                        request.getVersion(), version);
                result = persistentHandler.loadGetSkill(request.getNamespace(), request.getName(), version);
                if (result == null) {
                    LOG.warn("local get skill cache miss, namespace={}, name={}, requestVersion={}, "
                                    + "fallbackVersion={}", request.getNamespace(), request.getName(),
                            request.getVersion(), version);
                }
            } else {
                LOG.warn("skip get skill local fallback because fallback version is blank, namespace={}, name={}, "
                        + "requestVersion={}", request.getNamespace(), request.getName(), request.getVersion());
            }
        } else {
            if (LOG.isDebugEnabled()) {
                LOG.debug("skip get skill local fallback, namespace={}, name={}, requestVersion={}, "
                                + "fallbackEnabled={}, persistReady={}, errorCode={}", request.getNamespace(),
                        request.getName(), request.getVersion(), fallbackToLocalCache,
                        persistentHandler != null, exception.getCode());
            }
        }
        return result;
    }

    /**
     * Load download from disk when fallback is allowed; otherwise return null.
     */
    private SkillDownloadResponse fallbackDownload(SkillDownloadRequest request, PolarisException exception) {
        SkillDownloadResponse result = null;
        if (allowFallback(exception)) {
            String version = resolveFallbackVersion(request.getNamespace(), request.getName(), request.getVersion());
            if (StringUtils.isNotBlank(version)) {
                LOG.info("try to load download skill from local cache, namespace={}, name={}, requestVersion={}, "
                                + "fallbackVersion={}, format={}", request.getNamespace(), request.getName(),
                        request.getVersion(), version, normalizeFormat(request.getFormat()));
                result = persistentHandler.loadDownload(request.getNamespace(), request.getName(), version,
                        normalizeFormat(request.getFormat()));
                if (result == null) {
                    LOG.warn("local download skill cache miss, namespace={}, name={}, requestVersion={}, "
                                    + "fallbackVersion={}, format={}", request.getNamespace(), request.getName(),
                            request.getVersion(), version, normalizeFormat(request.getFormat()));
                }
            } else {
                LOG.warn("skip download skill local fallback because fallback version is blank, namespace={}, name={}, "
                                + "requestVersion={}, format={}", request.getNamespace(), request.getName(),
                        request.getVersion(), normalizeFormat(request.getFormat()));
            }
        } else {
            if (LOG.isDebugEnabled()) {
                LOG.debug("skip download skill local fallback, namespace={}, name={}, requestVersion={}, format={}, "
                                + "fallbackEnabled={}, persistReady={}, errorCode={}", request.getNamespace(),
                        request.getName(), request.getVersion(), normalizeFormat(request.getFormat()),
                        fallbackToLocalCache, persistentHandler != null, exception.getCode());
            }
        }
        return result;
    }

    /**
     * Fallback is limited to network errors, and only when local cache is enabled.
     */
    private boolean allowFallback(PolarisException exception) {
        return fallbackToLocalCache && persistentHandler != null && ErrorCode.NETWORK_ERROR.equals(exception.getCode());
    }

    /**
     * Record the resolved version as active when the caller omitted a version.
     */
    private void saveActiveIfNeeded(String namespace, String name, String requestVersion, String resolvedVersion) {
        if (StringUtils.isBlank(requestVersion) && StringUtils.isNotBlank(resolvedVersion)) {
            if (LOG.isDebugEnabled()) {
                LOG.debug("save active skill version, namespace={}, name={}, version={}", namespace, name,
                        resolvedVersion);
            }
            persistentHandler.asyncSaveActiveVersion(namespace, name, resolvedVersion);
        }
    }

    /**
     * Use the request version, or the last active pointer when the request version is empty.
     */
    private String resolveFallbackVersion(String namespace, String name, String requestVersion) {
        String version = requestVersion;
        if (StringUtils.isBlank(version)) {
            version = persistentHandler.loadActiveVersion(namespace, name);
        }
        return version;
    }

    /**
     * Prefer the request version; otherwise take the version from the response resource.
     */
    private String resolveGetVersion(SkillGetRequest request, SkillGetResponse response) {
        String version = request.getVersion();
        if (StringUtils.isBlank(version) && response.getResourceVersion() != null) {
            version = response.getResourceVersion().getVersion();
        }
        return version;
    }

    /**
     * Prefer the request version; otherwise take the version from the download response.
     */
    private String resolveDownloadVersion(SkillDownloadRequest request, SkillDownloadResponse response) {
        String version = request.getVersion();
        if (StringUtils.isBlank(version)) {
            version = response.getVersion();
        }
        return version;
    }

    /**
     * Default download format is markdown when the request does not specify one.
     */
    private String normalizeFormat(String format) {
        String result = FORMAT_MARKDOWN;
        if (StringUtils.isNotBlank(format)) {
            result = format;
        }
        return result;
    }

    private boolean isExecuteSuccess(int code) {
        return code == ServerCodes.EXECUTE_SUCCESS || code == 0;
    }

    private String getResponseVersion(SkillGetResponse response) {
        return response.getResourceVersion() == null ? null : response.getResourceVersion().getVersion();
    }

    /**
     * Build the persist helper; init failure is non-fatal and disables persist/fallback.
     */
    private SkillPersistentHandler createPersistentHandler(SkillConnectorConfig connectorConfig) {
        SkillPersistentHandler handler = null;
        try {
            boolean persistEnable = Boolean.TRUE.equals(connectorConfig.getPersistEnable());
            handler = new SkillPersistentHandler(connectorConfig.getPersistDir(), persistEnable,
                    connectorConfig.getPersistMaxWriteRetry(), connectorConfig.getPersistMaxReadRetry(),
                    connectorConfig.getPersistRetryInterval());
        } catch (IOException e) {
            LOG.warn("skill persist handler init fail, persistDir={}, persistEnable={}",
                    connectorConfig.getPersistDir(), connectorConfig.getPersistEnable(), e);
        }
        return handler;
    }

    /**
     * Stop the persist executor when the SDK context is destroyed.
     */
    private void registerDestroyHook(SDKContext sdkContext) {
        sdkContext.registerDestroyHook(new Destroyable() {
            @Override
            protected void doDestroy() {
                if (persistentHandler != null) {
                    persistentHandler.doDestroy();
                }
            }
        });
    }
}
