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

package com.tencent.polaris.ai.client;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;

import java.util.ArrayList;
import java.util.List;

/**
 * 测试用日志捕获器，用于断言 Skill 日志包含排障上下文且不泄露正文内容。
 */
public final class LogCapture implements AutoCloseable {

    private final Logger logger;

    private final ListAppender<ILoggingEvent> appender;

    private final Level originalLevel;

    private LogCapture(Logger logger, ListAppender<ILoggingEvent> appender, Level originalLevel) {
        this.logger = logger;
        this.appender = appender;
        this.originalLevel = originalLevel;
    }

    /**
     * 给目标类挂载日志捕获器并临时设置日志级别。
     *
     * @param target 目标类
     * @param level 捕获期间生效的日志级别
     * @return 日志捕获器
     */
    public static LogCapture attach(Class<?> target, Level level) {
        com.tencent.polaris.logging.LoggerFactory.getLogger(target);
        Logger logger = (Logger) org.slf4j.LoggerFactory.getLogger(target);
        Level originalLevel = logger.getLevel();
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.setLevel(level);
        logger.addAppender(appender);
        return new LogCapture(logger, appender, originalLevel);
    }

    /**
     * 获取已完成占位符替换的日志消息。
     *
     * @return 日志消息列表
     */
    public List<String> messages() {
        List<String> messages = new ArrayList<>(appender.list.size());
        for (ILoggingEvent event : appender.list) {
            messages.add(event.getFormattedMessage());
        }
        return messages;
    }

    /**
     * 获取合并后的日志文本。
     *
     * @return 日志文本
     */
    public String text() {
        return String.join("\n", messages());
    }

    @Override
    public void close() {
        logger.detachAppender(appender);
        appender.stop();
        logger.setLevel(originalLevel);
    }
}
