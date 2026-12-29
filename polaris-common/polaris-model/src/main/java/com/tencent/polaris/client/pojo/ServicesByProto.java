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

package com.tencent.polaris.client.pojo;

import com.tencent.polaris.api.pojo.RegistryCacheValue;
import com.tencent.polaris.api.pojo.ServiceEventKey.EventType;
import com.tencent.polaris.api.pojo.ServiceInfo;
import com.tencent.polaris.api.pojo.ServiceKey;
import com.tencent.polaris.api.pojo.ServiceType;
import com.tencent.polaris.api.pojo.Services;
import com.tencent.polaris.api.utils.CollectionUtils;
import com.tencent.polaris.specification.api.v1.service.manage.ResponseProto;
import com.tencent.polaris.specification.api.v1.service.manage.ServiceProto;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;

public class ServicesByProto implements Services, RegistryCacheValue {

    public static final ServicesByProto EMPTY_SERVICES = new ServicesByProto();

    private final List<ServiceInfo> services;

    private final List<ServiceProto.Service> originServicesList;

    private final boolean initialized;

    private final boolean loadedFromFile;

    private final int hashCode;

    private final String revision;

    private ServiceKey svcKey;

    public ServicesByProto() {
        this.services = Collections.emptyList();
        this.originServicesList = Collections.emptyList();
        this.initialized = false;
        this.loadedFromFile = false;
        this.hashCode = 0;
        this.revision = "";
    }

    public ServicesByProto(List<ServiceInfo> services) {
        this.services = services;
        this.originServicesList = new ArrayList<>();
        this.initialized = true;
        this.loadedFromFile = false;
        this.hashCode = 0;
        this.revision = "";
    }

    public ServicesByProto(ResponseProto.DiscoverResponse response, boolean loadFromFile) {
        List<ServiceProto.Service> tmpServices = response.getServicesList();

        this.services = new ArrayList<>();
        this.originServicesList = new ArrayList<>();
        this.svcKey = new ServiceKey("", "");

        if (CollectionUtils.isNotEmpty(tmpServices)) {
            ServiceProto.Service svc = tmpServices.get(0);
            this.svcKey = new ServiceKey(svc.getNamespace().getValue(), svc.getName().getValue());
            tmpServices.forEach(service -> {
                services.add(ServiceInfo.builder()
                        .namespace(service.getNamespace().getValue())
                        .service(service.getName().getValue())
                        .metadata(service.getMetadataMap())
                        .extendedMetadata(ServiceMetadataConverter.toExtendedMetadata(
                                service.getExtendedMetadataList()))
                        .revision(service.getRevision().getValue())
                        .serviceType(ServiceType.fromValue(service.getServiceTypeValue()))
                        .build());
                originServicesList.add(service);
            });
        }

        this.hashCode = Objects.hash(tmpServices);
        this.initialized = true;
        this.loadedFromFile = loadFromFile;
        this.revision = getListRevision(response);
    }

    public static String getListRevision(ResponseProto.DiscoverResponse response) {
        int serviceType = response.getService().getServiceTypeValue();
        return serviceType == 0 ? "" : response.getService().getRevision().getValue();
    }

    @Override
    public boolean isLoadedFromFile() {
        return this.loadedFromFile;
    }

    @Override
    public EventType getEventType() {
        return EventType.SERVICE;
    }

    @Override
    public boolean isInitialized() {
        return this.initialized;
    }

    @Override
    public String getRevision() {
        return revision;
    }

    public ServiceKey getSvcKey() {
        return svcKey;
    }

    @Override
    public ServiceKey getServiceKey() {
        return svcKey;
    }

    public List<ServiceInfo> getServices() {
        return services;
    }

    public List<ServiceProto.Service> getOriginServicesList() {
        return originServicesList;
    }

    public int getHashCode() {
        return hashCode;
    }

    @Override
    public String toString() {
        return "ServicesByProto{" +
                "services=" + services +
                ", originServicesList=" + originServicesList +
                ", initialized=" + initialized +
                ", loadedFromFile=" + loadedFromFile +
                ", hashCode=" + hashCode +
                ", svcKey=" + svcKey +
                '}';
    }
}
