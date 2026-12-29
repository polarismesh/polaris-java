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

package com.tencent.polaris.api.pojo;

import java.util.Collections;
import java.util.List;
import java.util.Map;

/**
 * 服务信息
 *
 * @author andrewshan
 * @date 2019/9/23
 */
public class ServiceInfo implements ServiceMetadata, Comparable<ServiceInfo> {

    private final ServiceKey serviceKey = new ServiceKey();

    private Map<String, String> metadata;

    private List<ExtendedMetadata> extendedMetadata;

    private String revision;

    private ServiceType serviceType;

    public ServiceType getServiceType() {
        return serviceType;
    }

    public void setServiceType(ServiceType serviceType) {
        this.serviceType = serviceType;
    }

    @Override
    public String getNamespace() {
        return serviceKey.getNamespace();
    }

    public void setNamespace(String namespace) {
        serviceKey.setNamespace(namespace);
    }

    @Override
    public String getService() {
        return serviceKey.getService();
    }

    public void setService(String service) {
        serviceKey.setService(service);
    }

    public String getRevision() {
        return revision;
    }

    public void setRevision(String revision) {
        this.revision = revision;
    }

    @Override
    public Map<String, String> getMetadata() {
        return metadata;
    }

    public void setMetadata(Map<String, String> metadata) {
        this.metadata = metadata;
    }

    @Override
    public List<ExtendedMetadata> getExtendedMetadata() {
        List<ExtendedMetadata> result = this.extendedMetadata;
        if (result == null) {
            result = Collections.emptyList();
        }
        return result;
    }

    public void setExtendedMetadata(List<ExtendedMetadata> extendedMetadata) {
        this.extendedMetadata = extendedMetadata;
    }

    public ServiceKey getServiceKey() {
        return serviceKey;
    }

    @Override
    @SuppressWarnings("checkstyle:all")
    public String toString() {
        return "ServiceInfo{" +
                "namespace='" + serviceKey.getNamespace() + '\'' +
                ", service='" + serviceKey.getService() + '\'' +
                ", metadata=" + metadata +
                ", serviceType=" + serviceType +
                '}';
    }

    public static ServiceInfoBuilder builder() {
        return new ServiceInfoBuilder();
    }

    @Override
    public int compareTo(ServiceInfo o) {
        String key1 = serviceKey.getNamespace() + "##" + serviceKey.getService();
        String key2 = o.getNamespace() + "##" + o.getService();
        return key1.compareTo(key2);
    }

    public static final class ServiceInfoBuilder {

        private String namespace;
        private String service;
        private Map<String, String> metadata;
        private List<ExtendedMetadata> extendedMetadata;
        private String revision;
        private ServiceType serviceType;

        private ServiceInfoBuilder() {
        }

        public ServiceInfoBuilder namespace(String namespace) {
            this.namespace = namespace;
            return this;
        }

        public ServiceInfoBuilder service(String service) {
            this.service = service;
            return this;
        }

        public ServiceInfoBuilder metadata(Map<String, String> metadata) {
            this.metadata = metadata;
            return this;
        }

        public ServiceInfoBuilder extendedMetadata(List<ExtendedMetadata> extendedMetadata) {
            this.extendedMetadata = extendedMetadata;
            return this;
        }

        public ServiceInfoBuilder revision(String revision) {
            this.revision = revision;
            return this;
        }

        public ServiceInfoBuilder serviceType(ServiceType serviceType) {
            this.serviceType = serviceType;
            return this;
        }

        public ServiceInfo build() {
            ServiceInfo serviceInfo = new ServiceInfo();
            serviceInfo.setNamespace(namespace);
            serviceInfo.setService(service);
            serviceInfo.setMetadata(this.metadata);
            serviceInfo.setExtendedMetadata(this.extendedMetadata);
            serviceInfo.setRevision(this.revision);
            serviceInfo.setServiceType(this.serviceType);
            return serviceInfo;
        }
    }
}
