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

import com.tencent.polaris.api.pojo.ServiceEventKey.EventType;
import org.junit.Assert;
import org.junit.Test;

public class ServiceEventKeyTest {

    @Test
    public void verifyCase1() {
        int receiveExceptionCnt = 0;
        int expectExceptionCnt = EventType.values().length - 1;
        for (EventType eventType : EventType.values()) {
            try {
                ServiceEventKey key = new ServiceEventKey(new ServiceKey("", ""), eventType);
                key.verify();
            } catch (IllegalArgumentException ignore) {
                receiveExceptionCnt++;
            }
        }
        Assert.assertEquals(expectExceptionCnt, receiveExceptionCnt);
    }

    @Test
    public void verifyCase2() {
        int receiveExceptionCnt = 0;
        int expectExceptionCnt = EventType.values().length - 1;
        for (EventType eventType : EventType.values()) {
            try {
                ServiceEventKey key = new ServiceEventKey(new ServiceKey("test_ns", ""), eventType);
                key.verify();
            } catch (IllegalArgumentException ignore) {
                receiveExceptionCnt++;
            }
        }
        Assert.assertEquals(expectExceptionCnt, receiveExceptionCnt);
    }

    @Test
    public void verifyCase3() {
        int receiveExceptionCnt = 0;
        int expectExceptionCnt = EventType.values().length - 1;
        for (EventType eventType : EventType.values()) {
            try {
                ServiceEventKey key = new ServiceEventKey(new ServiceKey("", "test_svc"), eventType);
                key.verify();
            } catch (IllegalArgumentException ignore) {
                receiveExceptionCnt++;
            }
        }
        Assert.assertEquals(expectExceptionCnt, receiveExceptionCnt);
    }

    @Test
    public void verifyCase4() {
        int receiveExceptionCnt = 0;
        int expectExceptionCnt = 0;
        for (EventType eventType : EventType.values()) {
            try {
                ServiceEventKey key = new ServiceEventKey(new ServiceKey("test_ns", "test_svc"), eventType);
                key.verify();
            } catch (IllegalArgumentException ignore) {
                receiveExceptionCnt++;
            }
        }
        Assert.assertEquals(expectExceptionCnt, receiveExceptionCnt);
    }

    /**
     * 测试带 ServiceType 的 ServiceEventKey 相等性、哈希值及字符串表示。
     * 测试目的：验证不同 ServiceType 构造出的 ServiceEventKey 互相隔离。
     * 测试场景：分别构造无类型、AI_AGENT、MCP_SERVER 三种 SERVICE 事件键。
     * 验证内容：同类型相等且 hashCode 一致，不同类型不等，toString 正确携带 serviceType。
     */
    @Test
    public void testServiceTypeEqualityAndBuilder() {
        ServiceKey serviceKey = new ServiceKey("default", "");
        ServiceEventKey untyped = ServiceEventKey.builder()
                .serviceKey(serviceKey)
                .eventType(EventType.SERVICE)
                .build();
        ServiceEventKey aiAgent = ServiceEventKey.builder()
                .serviceKey(serviceKey)
                .eventType(EventType.SERVICE)
                .serviceType(ServiceType.AI_AGENT)
                .build();
        ServiceEventKey aiAgentCopy = new ServiceEventKey(serviceKey, EventType.SERVICE, ServiceType.AI_AGENT);
        ServiceEventKey mcpServer = new ServiceEventKey(serviceKey, EventType.SERVICE, ServiceType.MCP_SERVER);

        Assert.assertEquals(aiAgent, aiAgentCopy);
        Assert.assertEquals(aiAgent.hashCode(), aiAgentCopy.hashCode());
        Assert.assertNotEquals(untyped, aiAgent);
        Assert.assertNotEquals(aiAgent, mcpServer);
        Assert.assertNull(untyped.getServiceType());
        Assert.assertEquals(ServiceType.AI_AGENT, aiAgent.getServiceType());
        Assert.assertFalse(untyped.toString().contains("serviceType="));
        Assert.assertTrue(aiAgent.toString().contains("serviceType=AI_AGENT"));
    }
}
