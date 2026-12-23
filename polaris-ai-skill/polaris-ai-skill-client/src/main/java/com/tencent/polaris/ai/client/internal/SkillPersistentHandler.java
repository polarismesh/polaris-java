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

package com.tencent.polaris.ai.client.internal;

import com.fasterxml.jackson.dataformat.yaml.YAMLMapper;
import com.tencent.polaris.api.plugin.skill.SkillDownloadResponse;
import com.tencent.polaris.api.plugin.skill.SkillGetResponse;
import com.tencent.polaris.api.utils.StringUtils;
import com.tencent.polaris.api.utils.ThreadPoolUtils;
import com.tencent.polaris.client.util.NamedThreadFactory;
import com.tencent.polaris.client.util.Utils;
import com.tencent.polaris.factory.util.FileUtils;
import com.tencent.polaris.logging.LoggerFactory;
import org.slf4j.Logger;

import java.io.File;
import java.io.IOException;
import java.io.UnsupportedEncodingException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Persist skill payloads to local files, keyed by namespace/name/version.
 *
 * <p>Layout under persistDir:
 * <ul>
 * <li>{@code get/} YAML of GetSkill responses</li>
 * <li>{@code download/} YAML metadata plus a sibling {@code .zip} for zip payloads</li>
 * <li>{@code active/} last resolved version when the caller omitted one</li>
 * </ul>
 *
 * <p>Writes from the flow path are async on a single-thread executor. {@code persistEnable=false}
 * makes every save/load a no-op. YAML writes use a tmp file then atomic move, with write retries.
 */
public class SkillPersistentHandler {

    private static final Logger LOG = LoggerFactory.getLogger(SkillPersistentHandler.class);

    private static final String DIR_GET = "get";

    private static final String DIR_DOWNLOAD = "download";

    private static final String DIR_ACTIVE = "active";

    private static final String EXT_YAML = ".yaml";

    private static final String EXT_ZIP = ".zip";

    private static final YAMLMapper YAML_MAPPER = new YAMLMapper();

    private final ExecutorService persistExecutor = Executors
            .newSingleThreadExecutor(new NamedThreadFactory("skill-persistent-handler"));

    private final String persistDirPath;

    private final boolean persistEnable;

    private final int maxWriteRetry;

    private final int maxReadRetry;

    private final long retryInterval;

    /**
     * Create a handler for persistDir. Directory is created or validated immediately.
     *
     * @param persistDir persist root directory
     * @param persistEnable whether save and load are enabled
     * @param maxWriteRetry extra write attempts after the first try
     * @param maxReadRetry extra read attempts after the first try
     * @param retryInterval sleep between read retries
     * @throws IOException when persistDir cannot be used
     */
    public SkillPersistentHandler(String persistDir, boolean persistEnable, int maxWriteRetry,
            int maxReadRetry, long retryInterval) throws IOException {
        this.persistEnable = persistEnable;
        this.maxWriteRetry = maxWriteRetry;
        this.maxReadRetry = maxReadRetry;
        this.retryInterval = retryInterval;
        this.persistDirPath = Utils.translatePath(persistDir);
        FileUtils.dirPathCheck(this.persistDirPath);
        LOG.info("skill persist handler initialized, persistDir={}, persistEnable={}, maxWriteRetry={}, "
                        + "maxReadRetry={}, retryInterval={}ms", persistDirPath, persistEnable, maxWriteRetry,
                maxReadRetry, retryInterval);
    }

    /**
     * Persist GetSkill response under an explicit version. No-op when persist is disabled.
     *
     * @param namespace namespace
     * @param name skill name
     * @param version skill version
     * @param response response
     */
    public void asyncSaveGetSkill(String namespace, String name, String version, SkillGetResponse response) {
        if (persistEnable) {
            if (LOG.isDebugEnabled()) {
                LOG.debug("submit async get skill persist task, namespace={}, name={}, version={}, contentLength={}",
                        namespace, name, version, response.getContent() == null ? 0 : response.getContent().length());
            }
            persistExecutor.execute(new SaveGetTask(namespace, name, version, response));
        } else {
            if (LOG.isDebugEnabled()) {
                LOG.debug("skip async get skill persist because persist is disabled, namespace={}, name={}, "
                        + "version={}", namespace, name, version);
            }
        }
    }

    /**
     * Persist download response. Zip bytes go to a sibling .zip file, not the YAML.
     *
     * @param namespace namespace
     * @param name skill name
     * @param version skill version
     * @param format markdown or zip
     * @param response response
     */
    public void asyncSaveDownload(String namespace, String name, String version, String format,
            SkillDownloadResponse response) {
        if (persistEnable) {
            if (LOG.isDebugEnabled()) {
                LOG.debug("submit async download skill persist task, namespace={}, name={}, version={}, format={}, "
                                + "contentLength={}, zipBytes={}", namespace, name, version, format,
                        response.getContent() == null ? 0 : response.getContent().length(),
                        response.getZipContent() == null ? 0 : response.getZipContent().length);
            }
            persistExecutor.execute(new SaveDownloadTask(namespace, name, version, format, response));
        } else {
            if (LOG.isDebugEnabled()) {
                LOG.debug("skip async download skill persist because persist is disabled, namespace={}, name={}, "
                        + "version={}, format={}", namespace, name, version, format);
            }
        }
    }

    /**
     * Persist the last resolved version so empty-version fallback can find it.
     *
     * @param namespace namespace
     * @param name skill name
     * @param version resolved version
     */
    public void asyncSaveActiveVersion(String namespace, String name, String version) {
        if (persistEnable) {
            if (LOG.isDebugEnabled()) {
                LOG.debug("submit async active skill version persist task, namespace={}, name={}, version={}",
                        namespace, name, version);
            }
            persistExecutor.execute(new SaveActiveTask(namespace, name, version));
        } else {
            if (LOG.isDebugEnabled()) {
                LOG.debug("skip async active skill version persist because persist is disabled, namespace={}, "
                        + "name={}, version={}", namespace, name, version);
            }
        }
    }

    /**
     * Load persisted GetSkill response, or null when missing or persist is disabled.
     *
     * @param namespace namespace
     * @param name skill name
     * @param version skill version
     * @return cached response or null
     */
    public SkillGetResponse loadGetSkill(String namespace, String name, String version) {
        SkillGetResponse result = null;
        if (persistEnable) {
            result = readYaml(buildGetPath(namespace, name, version), SkillGetResponse.class);
            if (LOG.isDebugEnabled()) {
                LOG.debug("load get skill from local cache finished, namespace={}, name={}, version={}, hit={}",
                        namespace, name, version, result != null);
            }
        } else {
            if (LOG.isDebugEnabled()) {
                LOG.debug("skip loading get skill because persist is disabled, namespace={}, name={}, version={}",
                        namespace, name, version);
            }
        }
        return result;
    }

    /**
     * Load persisted download metadata and reattach zip bytes when format is zip.
     *
     * @param namespace namespace
     * @param name skill name
     * @param version skill version
     * @param format markdown or zip
     * @return cached response or null
     */
    public SkillDownloadResponse loadDownload(String namespace, String name, String version, String format) {
        SkillDownloadResponse result = null;
        if (persistEnable) {
            result = readYaml(buildDownloadYamlPath(namespace, name, version, format), SkillDownloadResponse.class);
            fillZipContent(result, namespace, name, version, format);
            if (LOG.isDebugEnabled()) {
                LOG.debug("load download skill from local cache finished, namespace={}, name={}, version={}, "
                                + "format={}, hit={}, zipBytes={}", namespace, name, version, format,
                        result != null, result == null || result.getZipContent() == null ? 0
                                : result.getZipContent().length);
            }
        } else {
            if (LOG.isDebugEnabled()) {
                LOG.debug("skip loading download skill because persist is disabled, namespace={}, name={}, "
                        + "version={}, format={}", namespace, name, version, format);
            }
        }
        return result;
    }

    /**
     * Load last active version pointer.
     *
     * @param namespace namespace
     * @param name skill name
     * @return version or null
     */
    public String loadActiveVersion(String namespace, String name) {
        String result = null;
        if (persistEnable) {
            result = readText(buildActivePath(namespace, name));
            if (LOG.isDebugEnabled()) {
                LOG.debug("load active skill version from local cache finished, namespace={}, name={}, version={}",
                        namespace, name, result);
            }
        } else {
            if (LOG.isDebugEnabled()) {
                LOG.debug("skip loading active skill version because persist is disabled, namespace={}, name={}",
                        namespace, name);
            }
        }
        return result;
    }

    /**
     * Stop persist executor.
     */
    public void doDestroy() {
        if (LOG.isDebugEnabled()) {
            LOG.debug("destroy skill persist handler, persistDir={}", persistDirPath);
        }
        ThreadPoolUtils.waitAndStopThreadPools(new ExecutorService[]{persistExecutor});
    }

    /**
     * Persist GetSkill response synchronously. Used by tests and fallback warmup.
     *
     * @param namespace namespace
     * @param name skill name
     * @param version skill version
     * @param response response
     */
    public void saveGetSkill(String namespace, String name, String version, SkillGetResponse response) {
        if (persistEnable) {
            if (LOG.isDebugEnabled()) {
                LOG.debug("start to persist get skill, namespace={}, name={}, version={}, contentLength={}",
                        namespace, name, version, response.getContent() == null ? 0 : response.getContent().length());
            }
            writeYaml(buildGetPath(namespace, name, version), response);
        }
    }

    /**
     * Persist download response synchronously.
     *
     * @param namespace namespace
     * @param name skill name
     * @param version skill version
     * @param format markdown or zip
     * @param response response
     */
    public void saveDownload(String namespace, String name, String version, String format,
            SkillDownloadResponse response) {
        if (persistEnable) {
            if (LOG.isDebugEnabled()) {
                LOG.debug("start to persist download skill, namespace={}, name={}, version={}, format={}, "
                                + "contentLength={}, zipBytes={}", namespace, name, version, format,
                        response.getContent() == null ? 0 : response.getContent().length(),
                        response.getZipContent() == null ? 0 : response.getZipContent().length);
            }
            SkillDownloadResponse meta = copyDownloadMeta(response);
            writeYaml(buildDownloadYamlPath(namespace, name, version, format), meta);
            writeZipIfPresent(namespace, name, version, format, response);
        }
    }

    /**
     * Persist active version pointer synchronously.
     *
     * @param namespace namespace
     * @param name skill name
     * @param version resolved version
     */
    public void saveActiveVersion(String namespace, String name, String version) {
        if (persistEnable) {
            if (LOG.isDebugEnabled()) {
                LOG.debug("start to persist active skill version, namespace={}, name={}, version={}",
                        namespace, name, version);
            }
            writeText(buildActivePath(namespace, name), version);
        }
    }

    /**
     * Attach zip bytes from the sibling file when the download format is zip.
     */
    private void fillZipContent(SkillDownloadResponse result, String namespace, String name, String version,
            String format) {
        if (result != null && "zip".equals(format)) {
            result.setZipContent(readBytes(buildZipPath(namespace, name, version)));
        }
    }

    /**
     * Write zip bytes beside the YAML metadata when format is zip.
     */
    private void writeZipIfPresent(String namespace, String name, String version, String format,
            SkillDownloadResponse response) {
        if ("zip".equals(format) && response.getZipContent() != null) {
            writeBytes(buildZipPath(namespace, name, version), response.getZipContent());
        }
    }

    /**
     * Copy download fields without zip bytes so YAML stays text-only.
     */
    private SkillDownloadResponse copyDownloadMeta(SkillDownloadResponse response) {
        SkillDownloadResponse meta = new SkillDownloadResponse();
        meta.setCode(response.getCode());
        meta.setInfo(response.getInfo());
        meta.setVersion(response.getVersion());
        meta.setContentType(response.getContentType());
        meta.setContent(response.getContent());
        meta.setTotalSize(response.getTotalSize());
        meta.setFilename(response.getFilename());
        return meta;
    }

    private Path buildGetPath(String namespace, String name, String version) {
        return new File(persistDirPath + File.separator + DIR_GET,
                encodeKey(namespace, name, version) + EXT_YAML).toPath();
    }

    private Path buildDownloadYamlPath(String namespace, String name, String version, String format) {
        return new File(persistDirPath + File.separator + DIR_DOWNLOAD,
                encodeKey(namespace, name, version) + "." + format + EXT_YAML).toPath();
    }

    private Path buildZipPath(String namespace, String name, String version) {
        return new File(persistDirPath + File.separator + DIR_DOWNLOAD,
                encodeKey(namespace, name, version) + EXT_ZIP).toPath();
    }

    private Path buildActivePath(String namespace, String name) {
        return new File(persistDirPath + File.separator + DIR_ACTIVE,
                encodePair(namespace, name)).toPath();
    }

    /**
     * Encode namespace, name, and version into a filesystem-safe filename.
     */
    private String encodeKey(String namespace, String name, String version) {
        return encodePair(namespace, name) + "#" + encodeToken(version);
    }

    private String encodePair(String namespace, String name) {
        return encodeToken(namespace) + "#" + encodeToken(name);
    }

    private String encodeToken(String value) {
        String encoded = value;
        try {
            encoded = URLEncoder.encode(value, "UTF-8");
        } catch (UnsupportedEncodingException e) {
            LOG.warn("fail to encode persist key {}", value, e);
        }
        return encoded;
    }

    /**
     * Write YAML via a tmp file then atomic move, retrying on failure.
     */
    private void writeYaml(Path path, Object value) {
        int retryTimes = 0;
        boolean success = false;
        while (retryTimes <= maxWriteRetry && !success) {
            retryTimes++;
            success = doWriteYaml(path, value);
        }
        if (!success) {
            LOG.error("fail to persist skill file {} after retry {}", path, retryTimes);
        } else {
            if (LOG.isDebugEnabled()) {
                LOG.debug("persist skill file success, path={}, attempts={}", path, retryTimes);
            }
        }
    }

    private boolean doWriteYaml(Path path, Object value) {
        boolean success = false;
        if (LOG.isDebugEnabled()) {
            LOG.debug("start to write skill yaml, path={}", path);
        }
        try {
            ensureParent(path);
            Path tmpPath = path.resolveSibling(path.getFileName().toString() + ".tmp");
            YAML_MAPPER.writeValue(tmpPath.toFile(), value);
            Files.move(tmpPath, path, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            success = true;
            if (LOG.isDebugEnabled()) {
                LOG.debug("write skill yaml success, path={}", path);
            }
        } catch (IOException e) {
            LOG.error("fail to write skill yaml {}", path, e);
        }
        return success;
    }

    private void writeBytes(Path path, byte[] data) {
        try {
            ensureParent(path);
            Files.write(path, data);
            if (LOG.isDebugEnabled()) {
                LOG.debug("persist skill zip success, path={}, bytes={}", path, data.length);
            }
        } catch (IOException e) {
            LOG.error("fail to write skill zip {}", path, e);
        }
    }

    private void writeText(Path path, String text) {
        try {
            ensureParent(path);
            Files.write(path, text.getBytes(StandardCharsets.UTF_8));
            if (LOG.isDebugEnabled()) {
                LOG.debug("persist skill active pointer success, path={}, version={}", path, text);
            }
        } catch (IOException e) {
            LOG.error("fail to write skill active pointer {}", path, e);
        }
    }

    /**
     * Read YAML with retries so a concurrent atomic replace can settle.
     */
    private <T> T readYaml(Path path, Class<T> type) {
        T result = null;
        int retryTimes = 0;
        while (retryTimes <= maxReadRetry && result == null) {
            retryTimes++;
            result = doReadYaml(path, type);
            if (result == null && retryTimes <= maxReadRetry) {
                Utils.sleepUninterrupted(retryInterval);
            }
        }
        return result;
    }

    private <T> T doReadYaml(Path path, Class<T> type) {
        T result = null;
        if (Files.exists(path)) {
            try {
                result = YAML_MAPPER.readValue(path.toFile(), type);
            } catch (IOException e) {
                LOG.warn("fail to read skill yaml {}, will retry if attempts remain", path, e);
            }
        } else {
            if (LOG.isDebugEnabled()) {
                LOG.debug("skill cache file does not exist, path={}", path);
            }
        }
        return result;
    }

    private byte[] readBytes(Path path) {
        byte[] result = null;
        if (Files.exists(path)) {
            try {
                result = Files.readAllBytes(path);
            } catch (IOException e) {
                LOG.warn("fail to read skill zip {}", path, e);
            }
        } else {
            if (LOG.isDebugEnabled()) {
                LOG.debug("skill zip cache file does not exist, path={}", path);
            }
        }
        return result;
    }

    private String readText(Path path) {
        String result = null;
        if (Files.exists(path)) {
            try {
                result = new String(Files.readAllBytes(path), StandardCharsets.UTF_8);
                if (StringUtils.isBlank(result)) {
                    result = null;
                }
            } catch (IOException e) {
                LOG.warn("fail to read skill active pointer {}", path, e);
            }
        } else {
            if (LOG.isDebugEnabled()) {
                LOG.debug("skill active pointer file does not exist, path={}", path);
            }
        }
        return result;
    }

    private void ensureParent(Path path) throws IOException {
        Path parent = path.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
    }

    private class SaveGetTask implements Runnable {

        private final String namespace;

        private final String name;

        private final String version;

        private final SkillGetResponse response;

        SaveGetTask(String namespace, String name, String version, SkillGetResponse response) {
            this.namespace = namespace;
            this.name = name;
            this.version = version;
            this.response = response;
        }

        @Override
        public void run() {
            saveGetSkill(namespace, name, version, response);
        }
    }

    private class SaveDownloadTask implements Runnable {

        private final String namespace;

        private final String name;

        private final String version;

        private final String format;

        private final SkillDownloadResponse response;

        SaveDownloadTask(String namespace, String name, String version, String format,
                SkillDownloadResponse response) {
            this.namespace = namespace;
            this.name = name;
            this.version = version;
            this.format = format;
            this.response = response;
        }

        @Override
        public void run() {
            saveDownload(namespace, name, version, format, response);
        }
    }

    private class SaveActiveTask implements Runnable {

        private final String namespace;

        private final String name;

        private final String version;

        SaveActiveTask(String namespace, String name, String version) {
            this.namespace = namespace;
            this.name = name;
            this.version = version;
        }

        @Override
        public void run() {
            saveActiveVersion(namespace, name, version);
        }
    }
}
