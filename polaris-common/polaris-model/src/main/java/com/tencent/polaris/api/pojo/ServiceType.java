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

import com.tencent.polaris.specification.api.v1.service.manage.ServiceProto;

/**
 * Type of a registered service, independent of the types used for instance statistics.
 */
public enum ServiceType {
    MICROSERVICE(ServiceProto.ServiceType.SERVICE_TYPE_MICROSERVICE),
    MCP_SERVER(ServiceProto.ServiceType.SERVICE_TYPE_MCP_SERVER),
    AI_AGENT(ServiceProto.ServiceType.SERVICE_TYPE_AI_AGENT);

    private final ServiceProto.ServiceType protoType;

    ServiceType(ServiceProto.ServiceType protoType) {
        this.protoType = protoType;
    }

    public int getValue() {
        return protoType.getNumber();
    }

    public static ServiceType fromValue(int value) {
        ServiceType result = null;
        for (ServiceType type : values()) {
            if (type.getValue() == value) {
                result = type;
                break;
            }
        }
        return result;
    }
}
