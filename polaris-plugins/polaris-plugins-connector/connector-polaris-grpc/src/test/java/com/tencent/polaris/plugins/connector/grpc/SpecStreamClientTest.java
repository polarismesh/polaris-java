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
import com.google.protobuf.UInt32Value;
import com.tencent.polaris.api.config.global.ClusterType;
import com.tencent.polaris.api.exception.ErrorCode;
import com.tencent.polaris.api.exception.ServerCodes;
import com.tencent.polaris.api.plugin.server.EventHandler;
import com.tencent.polaris.api.plugin.server.ServerEvent;
import com.tencent.polaris.api.plugin.server.ServiceEventHandler;
import com.tencent.polaris.api.pojo.ServiceEventKey;
import com.tencent.polaris.api.pojo.ServiceEventKey.EventType;
import com.tencent.polaris.api.pojo.ServiceKey;
import com.tencent.polaris.factory.config.global.ServerConnectorConfigImpl;
import com.tencent.polaris.plugins.connector.common.constant.ServiceUpdateTaskConstant.Status;
import com.tencent.polaris.plugins.connector.common.constant.ServiceUpdateTaskConstant.Type;
import com.tencent.polaris.plugins.connector.common.utils.DiscoverUtils;
import com.tencent.polaris.specification.api.v1.model.CodeProto.Code;
import com.tencent.polaris.specification.api.v1.service.manage.RequestProto.DiscoverRequest;
import com.tencent.polaris.specification.api.v1.service.manage.ResponseProto.DiscoverResponse;
import io.grpc.CallOptions;
import io.grpc.ClientCall;
import io.grpc.ManagedChannel;
import org.assertj.core.api.Assertions;
import org.junit.After;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.Mockito;
import org.mockito.junit.MockitoJUnitRunner;

/**
 * Test for {@link SpecStreamClient}.
 */
@RunWith(MockitoJUnitRunner.class)
public class SpecStreamClientTest {

    private static final ServiceKey DISCOVER_KEY = new ServiceKey("Polaris", "polaris.discover");

    @Mock
    private GrpcConnector connector;

    @Mock
    private ConnectionManager manager;

    @Mock
    private ClientCall<DiscoverRequest, DiscoverResponse> call;

    private Connection connection;
    private SpecStreamClient client;

    @After
    public void tearDown() {
        if (client != null) {
            client.closeStream(false);
        }
    }

    /** 正常响应应取出在途任务，恢复 READY 并进入定期刷新。 */
    @Test
    public void testNormalPendingTask() {
        GrpcServiceUpdateTask task = newTask(ClusterType.BUILTIN_CLUSTER, EventType.INSTANCE);
        client = new SpecStreamClient(1000);
        client.putPendingTask(task);

        assertNormalResponse(task, response(task, ServerCodes.EXECUTE_SUCCESS));
        Assertions.assertThat(client.removePendingTask(task.getServiceEventKey())).isNull();
    }

    /** 清理器触发重试后，迟到的响应不能再次通知或晋升原任务。 */
    @Test
    public void testAbNormalPendingTask() {
        GrpcServiceUpdateTask task = newTask(ClusterType.BUILTIN_CLUSTER, EventType.INSTANCE);
        client = new SpecStreamClient(1000);
        client.putPendingTask(task);

        Mockito.verify(connector, Mockito.timeout(12000)).retryServiceUpdateTask(task);
        Assertions.assertThat(task.getTaskStatus()).isEqualTo(Status.RUNNING);
        client.onNext(response(task, ServerCodes.EXECUTE_SUCCESS));

        Mockito.verify(task.getEventHandler(), Mockito.never()).onEventUpdate(Mockito.any());
        Assertions.assertThat(task.getTaskType()).isEqualTo(Type.FIRST);
    }

    /** 同流两个任务中只有实例查询失败，路由响应和实例重试仍可在原流上成功。 */
    @Test
    public void testBuiltinErrorRetriesOnlyMatchingTaskAndReusesStream() {
        GrpcServiceUpdateTask instances = openStream(ClusterType.BUILTIN_CLUSTER);
        GrpcServiceUpdateTask routing = addRoutingTask();

        Mockito.when(instances.getEventHandler().getRevision()).thenReturn("");
        client.sendRequest(instances);
        client.onNext(response(instances, ServerCodes.NOT_FOUND_RESOURCE));

        assertRetry(instances, ErrorCode.INVALID_REQUEST);
        Mockito.verify(connector, Mockito.never()).retryServiceUpdateTask(routing);
        Mockito.verify(connection, Mockito.never()).release(GrpcUtil.OP_KEY_DISCOVER);
        Mockito.verify(call, Mockito.never()).halfClose();
        assertNormalResponse(routing, response(routing, ServerCodes.EXECUTE_SUCCESS));

        Assertions.assertThat(instances.setStatus(Status.READY, Status.RUNNING)).isTrue();
        Assertions.assertThat(client.checkAvailable(instances)).isTrue();
        client.sendRequest(instances);
        Mockito.verify(call, Mockito.times(2)).sendMessage(Mockito.any());
        client.onNext(response(instances, ServerCodes.EXECUTE_SUCCESS));
        Mockito.verify(connector).addLongRunningTask(instances);
    }

    /** 服务端返回带服务标识的 API 限流响应时，只重试该任务。 */
    @Test
    public void testBuiltinApiRateLimitRetriesFirstTask() {
        assertBuiltinRetry(Code.APIRateLimit_VALUE, ErrorCode.REQUEST_LIMIT);
    }

    /** 保留携带服务标识的 403001 回归场景，按 SDK 通用映射上报并重试。 */
    @Test
    public void testBuiltinForbiddenRetriesFirstTask() {
        assertBuiltinRetry(Code.AuthTokenForbidden_VALUE, ErrorCode.REQUEST_LIMIT);
    }

    /** 写接口的 NO_NEED_UPDATE 不能将首次发现晋升为长周期任务。 */
    @Test
    public void testBuiltinNoNeedUpdateRetriesFirstTask() {
        assertBuiltinRetry(ServerCodes.NO_NEED_UPDATE, ErrorCode.SERVER_USER_ERROR);
    }

    /** 未知的 200xxx 响应不能被通用成功映射放行。 */
    @Test
    public void testBuiltinUnexpectedSuccessCodeRetriesFirstTask() {
        assertBuiltinRetry(200003, ErrorCode.SERVER_USER_ERROR);
    }

    /** 服务端只返回限流码和文案时，主动发送 EOF，重试所有任务，忽略后续终止回调。 */
    @Test
    public void testUnkeyedRateLimitClosesStreamAndRetriesAllOnce() {
        GrpcServiceUpdateTask instances = openStream(ClusterType.BUILTIN_CLUSTER);
        GrpcServiceUpdateTask routing = addRoutingTask();
        DiscoverResponse limited = DiscoverResponse.newBuilder()
                .setCode(UInt32Value.of(Code.IPRateLimit_VALUE))
                .setInfo(StringValue.of("server limit the ip access")).build();

        client.onNext(limited);
        client.onNext(response(instances, ServerCodes.EXECUTE_SUCCESS));
        client.onCompleted();
        client.closeStream(true);

        Mockito.verify(call).halfClose();
        Mockito.verify(connection).release(GrpcUtil.OP_KEY_DISCOVER);
        Mockito.verify(connection).reportFail(ErrorCode.INVALID_SERVER_RESPONSE);
        Mockito.verifyNoInteractions(manager);
        assertRetry(instances, ErrorCode.INVALID_SERVER_RESPONSE);
        assertRetry(routing, ErrorCode.INVALID_SERVER_RESPONSE);
        Assertions.assertThat(client.checkAvailable(instances)).isFalse();
    }

    /** 服务端的错误响应无法匹配任何在途任务时，应释放流并重试剩余任务。 */
    @Test
    public void testUnmatchedErrorDoesNotStrandPendingTask() {
        GrpcServiceUpdateTask instances = openStream(ClusterType.BUILTIN_CLUSTER);
        GrpcServiceUpdateTask unknown = newTask(ClusterType.BUILTIN_CLUSTER, EventType.ROUTING);

        client.onNext(response(unknown, Code.APIRateLimit_VALUE));

        Mockito.verify(call).halfClose();
        assertRetry(instances, ErrorCode.REQUEST_LIMIT);
    }

    /** 半关闭抛出异常也要释放连接并重试，随后到达的 onError 不应触发换节点。 */
    @Test
    public void testHalfCloseFailureStillReleasesAndRetries() {
        GrpcServiceUpdateTask task = openStream(ClusterType.BUILTIN_CLUSTER);
        Mockito.doThrow(new IllegalStateException("already closed")).when(call).halfClose();

        client.onNext(DiscoverResponse.getDefaultInstance());
        client.onError(new IllegalStateException("cancelled"));

        Mockito.verify(call).halfClose();
        Mockito.verify(connection).release(GrpcUtil.OP_KEY_DISCOVER);
        Mockito.verifyNoInteractions(manager);
        assertRetry(task, ErrorCode.INVALID_SERVER_RESPONSE);
    }

    /** 远端断流时即便某个回调失败，也要重试所有任务且只上报一次网络故障。 */
    @Test
    public void testRemoteErrorRetriesAllAndReportsNetworkFailure() {
        GrpcServiceUpdateTask instances = openStream(ClusterType.BUILTIN_CLUSTER);
        GrpcServiceUpdateTask routing = addRoutingTask();
        Mockito.doThrow(new IllegalStateException("callback failed"))
                .when(instances.getEventHandler()).onEventUpdate(Mockito.any());

        client.onError(new IllegalStateException("disconnected"));

        Mockito.verify(call, Mockito.never()).halfClose();
        Mockito.verify(manager).reportFailConnection(connection.getConnID());
        assertRetry(instances, ErrorCode.NETWORK_ERROR);
        assertRetry(routing, ErrorCode.NETWORK_ERROR);
    }

    /** 服务端主动结束流时，保留网络故障通知和重试。 */
    @Test
    public void testRemoteCompletionRetriesPendingTask() {
        GrpcServiceUpdateTask task = openStream(ClusterType.BUILTIN_CLUSTER);

        client.onCompleted();

        Mockito.verify(manager).reportFailConnection(connection.getConnID());
        Mockito.verify(call, Mockito.never()).halfClose();
        assertRetry(task, ErrorCode.NETWORK_ERROR);
    }

    /** 本地主动换流时，尚未返回的任务不能被遗留，也不应误报网络故障。 */
    @Test
    public void testLocalCloseReschedulesPendingTaskWithoutSwitchingSeed() {
        GrpcServiceUpdateTask task = openStream(ClusterType.BUILTIN_CLUSTER);

        Mockito.when(task.getEventHandler().getRevision()).thenReturn("");
        client.closeStream(true);
        client.sendRequest(task);
        client.onCompleted();

        Mockito.verify(call, Mockito.never()).sendMessage(Mockito.any());
        Mockito.verify(connector).retryServiceUpdateTask(task);
        Mockito.verifyNoInteractions(manager);
        Mockito.verify(call).halfClose();
        Mockito.verify(connection).release(GrpcUtil.OP_KEY_DISCOVER);
    }

    /** 内置集群返回成功时应正常晋升任务。 */
    @Test
    public void testBuiltinSuccessContinuesNormally() {
        GrpcServiceUpdateTask task = openStream(ClusterType.BUILTIN_CLUSTER);
        assertNormalResponse(task, response(task, ServerCodes.EXECUTE_SUCCESS));
    }

    /** 已有版本的数据未变化时保留正常回调。 */
    @Test
    public void testBuiltinDataNoChangeContinuesNormally() {
        GrpcServiceUpdateTask task = openStream(ClusterType.BUILTIN_CLUSTER);
        assertNormalResponse(task, response(task, ServerCodes.DATA_NO_CHANGE));
    }

    /** 缺少 code 字段的历史响应继续走正常回调。 */
    @Test
    public void testBuiltinResponseWithoutCodeContinuesNormally() {
        GrpcServiceUpdateTask task = openStream(ClusterType.BUILTIN_CLUSTER);
        assertNormalResponse(task, response(task, ServerCodes.EXECUTE_SUCCESS).toBuilder().clearCode().build());
    }

    /** 缺少连接标识时不能误判为内置集群。 */
    @Test
    public void testMissingConnectionIdDoesNotTriggerBuiltinRetry() {
        GrpcServiceUpdateTask task = openStream(ClusterType.BUILTIN_CLUSTER);
        Mockito.doReturn(null).when(connection).getConnID();
        assertNormalResponse(task, response(task, Code.APIRateLimit_VALUE));
    }

    /** 普通发现集群收到 500 错误时，仍通知并重试对应任务。 */
    @Test
    public void testDiscoverClusterServerErrorRetries() {
        GrpcServiceUpdateTask task = openStream(ClusterType.SERVICE_DISCOVER_CLUSTER);

        client.onNext(response(task, Code.ExecuteException_VALUE));

        Mockito.verify(connector).retryServiceUpdateTask(task);
        Mockito.verify(connection).reportFail(ErrorCode.SERVER_ERROR);
        Assertions.assertThat(notifiedEvent(task).getError().getCode()).isEqualTo(ErrorCode.SERVER_ERROR);
    }

    /** 普通发现集群仍按原逻辑处理业务错误。 */
    @Test
    public void testDiscoverClusterUserErrorDoesNotTriggerExceptionCallback() {
        GrpcServiceUpdateTask task = openStream(ClusterType.SERVICE_DISCOVER_CLUSTER);
        assertNormalResponse(task, response(task, Code.APIRateLimit_VALUE));
    }

    private GrpcServiceUpdateTask openStream(ClusterType cluster) {
        ManagedChannel channel = Mockito.mock(ManagedChannel.class);
        Mockito.when(channel.<DiscoverRequest, DiscoverResponse>newCall(Mockito.any(), Mockito.any(CallOptions.class)))
                .thenReturn(call);
        Connection.ConnID connID = new Connection.ConnID(DISCOVER_KEY, cluster, "127.0.0.1", 8091, "grpc");
        connection = Mockito.spy(new Connection(channel, connID, manager));
        connection.acquire(GrpcUtil.OP_KEY_DISCOVER);
        GrpcServiceUpdateTask task = newTask(cluster, EventType.INSTANCE);
        client = new SpecStreamClient(new ServerConnectorConfigImpl(), connection, 100000L, task);
        return task;
    }

    private GrpcServiceUpdateTask addRoutingTask() {
        GrpcServiceUpdateTask task = newTask(ClusterType.BUILTIN_CLUSTER, EventType.ROUTING);
        Assertions.assertThat(client.checkAvailable(task)).isTrue();
        return task;
    }

    private GrpcServiceUpdateTask newTask(ClusterType cluster, EventType type) {
        ServiceEventKey key = new ServiceEventKey(DISCOVER_KEY, type);
        ServiceEventHandler handler = new ServiceEventHandler(key, Mockito.mock(EventHandler.class));
        handler.setTargetCluster(cluster);
        GrpcServiceUpdateTask task = new GrpcServiceUpdateTask(handler, connector);
        task.setStatus(Status.READY, Status.RUNNING);
        return task;
    }

    private DiscoverResponse response(GrpcServiceUpdateTask task, int code) {
        return DiscoverUtils.buildEmptyResponse(task.getServiceEventKey()).toBuilder()
                .setCode(UInt32Value.of(code)).build();
    }

    private void assertBuiltinRetry(int code, ErrorCode expectedError) {
        GrpcServiceUpdateTask task = openStream(ClusterType.BUILTIN_CLUSTER);
        client.onNext(response(task, code));

        assertRetry(task, expectedError);
        Mockito.verify(connection).reportFail(expectedError);
        Mockito.verify(call, Mockito.never()).halfClose();
        Mockito.verify(connection, Mockito.never()).release(GrpcUtil.OP_KEY_DISCOVER);
    }

    private void assertRetry(GrpcServiceUpdateTask task, ErrorCode expectedError) {
        Mockito.verify(connector).retryServiceUpdateTask(task);
        Mockito.verify(connector, Mockito.never()).addLongRunningTask(task);
        Assertions.assertThat(task.getTaskType()).isEqualTo(Type.FIRST);
        Assertions.assertThat(task.getTargetClusterType()).isEqualTo(ClusterType.BUILTIN_CLUSTER);
        ServerEvent event = notifiedEvent(task);
        Assertions.assertThat(event.getValue()).isNull();
        Assertions.assertThat(event.getError().getCode()).isEqualTo(expectedError);
    }

    private void assertNormalResponse(GrpcServiceUpdateTask task, DiscoverResponse response) {
        client.onNext(response);

        Mockito.verifyNoInteractions(manager);
        Mockito.verify(connector).addLongRunningTask(task);
        Mockito.verify(connector, Mockito.never()).retryServiceUpdateTask(task);
        Assertions.assertThat(task.getTaskStatus()).isEqualTo(Status.READY);
        Assertions.assertThat(task.getTaskType()).isEqualTo(Type.LONG_RUNNING);
        Assertions.assertThat(task.getTargetClusterType()).isEqualTo(ClusterType.SERVICE_DISCOVER_CLUSTER);
        ServerEvent event = notifiedEvent(task);
        Assertions.assertThat(event.getError()).isNull();
        Assertions.assertThat(event.getValue()).isSameAs(response);
    }

    private ServerEvent notifiedEvent(GrpcServiceUpdateTask task) {
        ArgumentCaptor<ServerEvent> captor = ArgumentCaptor.forClass(ServerEvent.class);
        Mockito.verify(task.getEventHandler()).onEventUpdate(captor.capture());
        return captor.getValue();
    }
}
