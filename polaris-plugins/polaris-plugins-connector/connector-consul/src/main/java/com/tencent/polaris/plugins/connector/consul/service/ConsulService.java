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
import com.tencent.polaris.api.control.Destroyable;
import com.tencent.polaris.api.exception.ErrorCode;
import com.tencent.polaris.api.exception.PolarisException;
import com.tencent.polaris.api.plugin.server.ServerEvent;
import com.tencent.polaris.api.utils.ThreadPoolUtils;
import com.tencent.polaris.client.util.NamedThreadFactory;
import com.tencent.polaris.logging.LoggerFactory;
import com.tencent.polaris.plugins.connector.common.ServiceUpdateTask;
import com.tencent.polaris.plugins.connector.common.constant.ServiceUpdateTaskConstant.Type;
import com.tencent.polaris.plugins.connector.consul.ConsulContext;
import org.slf4j.Logger;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * @author Haotian Zhang
 */
public abstract class ConsulService extends Destroyable {

    private static final Logger LOG = LoggerFactory.getLogger(ConsulService.class);

    private static final long WORKER_KEEP_ALIVE_SECONDS = 60L;

    protected final ConsulClient consulClient;

    protected final ConsulRawClient consulRawClient;

    protected final ConsulContext consulContext;

    protected final ObjectMapper mapper;

    protected final ExecutorService refreshExecutor;

    protected boolean enable = true;

    protected boolean isReset = false;

    public ConsulService(ConsulClient consulClient, ConsulRawClient consulRawClient, ConsulContext consulContext,
                         String threadName, ObjectMapper mapper) {
        this(consulClient, consulRawClient, consulContext, threadName, mapper,
                ConsulContext.DEFAULT_REFRESH_THREAD_POOL_SIZE);
    }

    ConsulService(ConsulClient consulClient, ConsulRawClient consulRawClient, ConsulContext consulContext,
                  String threadName, ObjectMapper mapper, int defaultMaxThreads) {
        this.consulClient = consulClient;
        this.consulRawClient = consulRawClient;
        this.consulContext = consulContext;
        this.mapper = mapper;
        int maxThreads = consulContext == null ? defaultMaxThreads
                : consulContext.getRefreshThreadPoolSize(defaultMaxThreads);
        this.refreshExecutor = new ThreadPoolExecutor(0, maxThreads, WORKER_KEEP_ALIVE_SECONDS, TimeUnit.SECONDS,
                new SynchronousQueue<>(), new NamedThreadFactory(threadName));
        LOG.debug("Consul service {} refresh thread pool maximum is {}.", threadName, maxThreads);
    }

    public void asyncSendRequest(ServiceUpdateTask serviceUpdateTask) {
        if (isDestroyed()) {
            return;
        }
        try {
            refreshExecutor.execute(() -> {
                try {
                    sendRequest(serviceUpdateTask);
                } catch (Throwable throwable) {
                    LOG.error("Send request with throwable.", throwable);
                }
            });
        } catch (RejectedExecutionException exception) {
            handleRejectedRequest(serviceUpdateTask);
        }
    }

    private void handleRejectedRequest(ServiceUpdateTask serviceUpdateTask) {
        if (isDestroyed() || refreshExecutor.isShutdown() || serviceUpdateTask.getTaskType() == Type.TERMINATED) {
            return;
        }
        int maxThreads = ((ThreadPoolExecutor) refreshExecutor).getMaximumPoolSize();
        String message = String.format("Consul refresh executor is full (max workers: %d), could not submit %s",
                maxThreads, serviceUpdateTask.getServiceEventKey());
        LOG.warn(message);
        PolarisException error = new PolarisException(ErrorCode.INTERNAL_ERROR, message);
        ServerEvent event = new ServerEvent(serviceUpdateTask.getServiceEventKey(), null, error,
                DefaultPlugins.SERVER_CONNECTOR_CONSUL);
        if (!serviceUpdateTask.notifyServerEvent(event) && serviceUpdateTask.getTaskType() == Type.FIRST
                && !isDestroyed()) {
            serviceUpdateTask.addUpdateTaskSet();
        }
    }

    protected abstract void sendRequest(ServiceUpdateTask serviceUpdateTask);

    @Override
    protected void doDestroy() {
        ThreadPoolUtils.waitAndStopThreadPools(new ExecutorService[]{refreshExecutor});
    }

    public boolean isEnable() {
        return enable;
    }

    public void setEnable(boolean enable) {
        if (!this.enable && enable) {
            this.isReset = true;
        }
        this.enable = enable;
    }
}
