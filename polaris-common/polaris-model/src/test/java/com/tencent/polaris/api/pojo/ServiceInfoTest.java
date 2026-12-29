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
import org.assertj.core.api.Assertions;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.mockito.junit.MockitoJUnitRunner;

/**
 * Test for {@link ServiceInfo}.
 *
 * @author Fishtail
 */
@RunWith(MockitoJUnitRunner.class)
public class ServiceInfoTest {

    /**
     * 测试 builder 能带上服务扩展元数据。
     * 测试目的：验证 ServiceInfo 可通过 builder 暴露 extended_metadata。
     * 测试场景：构造包含 AgentSkill 的 ExtendedMetadata 并构建 ServiceInfo。
     * 验证内容：getExtendedMetadata 返回同一条 skill 元数据。
     */
    @Test
    public void testBuilderKeepsExtendedMetadata() {
        // Arrange
        AgentSkill skill = AgentSkill.builder()
                .id("skill-weather")
                .name("weather")
                .description("Query weather")
                .tags(Collections.singletonList("weather"))
                .build();
        ExtendedMetadata extendedMetadata = ExtendedMetadata.builder()
                .type(ExtendedMetadata.ExtendedMetadataType.SKILL)
                .agentSkill(skill)
                .build();

        // Act
        ServiceInfo serviceInfo = ServiceInfo.builder()
                .namespace("default")
                .service("weather-agent")
                .extendedMetadata(Collections.singletonList(extendedMetadata))
                .build();

        // Assert
        Assertions.assertThat(serviceInfo.getExtendedMetadata()).hasSize(1);
        Assertions.assertThat(serviceInfo.getExtendedMetadata().get(0).getAgentSkill().getId())
                .isEqualTo("skill-weather");
    }

    /**
     * 测试未设置扩展元数据时返回空列表。
     * 测试目的：避免调用方处理 null。
     * 测试场景：只设置服务名构建 ServiceInfo。
     * 验证内容：getExtendedMetadata 为空列表且非 null。
     */
    @Test
    public void testGetExtendedMetadataReturnsEmptyWhenUnset() {
        // Arrange
        ServiceInfo serviceInfo = ServiceInfo.builder()
                .namespace("default")
                .service("weather-agent")
                .build();

        // Act
        List<ExtendedMetadata> extendedMetadata = serviceInfo.getExtendedMetadata();

        // Assert
        Assertions.assertThat(extendedMetadata).isNotNull();
        Assertions.assertThat(extendedMetadata).isEmpty();
    }

    /**
     * 测试 ServiceInfo 的 serviceType 属性及 toString 输出。
     * 测试目的：验证 builder 和 setter 能正确保存 serviceType 并在 toString 中展示。
     * 测试场景：通过 builder 设置 AI_AGENT 类型并验证 getter 和 toString。
     * 验证内容：getServiceType 返回 AI_AGENT，toString 包含 serviceType=AI_AGENT，ServiceType.fromValue 覆盖已知和未知枚举值。
     */
    @Test
    public void testServiceTypeInBuilderAndToString() {
        // Arrange & Act
        ServiceInfo serviceInfo = ServiceInfo.builder()
                .namespace("default")
                .service("boba-menu")
                .serviceType(ServiceType.AI_AGENT)
                .build();

        // Assert
        Assertions.assertThat(serviceInfo.getServiceType()).isEqualTo(ServiceType.AI_AGENT);
        Assertions.assertThat(serviceInfo.toString()).contains("serviceType=AI_AGENT");
        Assertions.assertThat(ServiceType.fromValue(ServiceType.AI_AGENT.getValue())).isEqualTo(ServiceType.AI_AGENT);
        Assertions.assertThat(ServiceType.fromValue(ServiceType.MCP_SERVER.getValue())).isEqualTo(ServiceType.MCP_SERVER);
        Assertions.assertThat(ServiceType.fromValue(ServiceType.MICROSERVICE.getValue()))
                .isEqualTo(ServiceType.MICROSERVICE);
        Assertions.assertThat(ServiceType.fromValue(-1)).isNull();
    }
}
