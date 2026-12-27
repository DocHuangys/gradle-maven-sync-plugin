package io.github.dochuangys.mavensync

import org.gradle.api.Project
import org.gradle.api.artifacts.Configuration
import org.gradle.api.artifacts.component.ModuleComponentIdentifier
import org.gradle.api.artifacts.result.ResolvedComponentResult
import org.gradle.api.artifacts.result.ResolvedDependencyResult
import java.io.File
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets
import java.nio.file.Path
import java.time.Duration
import java.util.Base64
import java.util.Collections
import java.util.Properties
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * 负责解析显式登记依赖的传递依赖图、匹配本地 Gradle 缓存、补齐被 GC 清理的元数据，
 * 并将制品按 mavenName 分仓并发增量推送至标准 Maven2 HTTP 私有仓库。
 */
object MavenSyncUploader {

    /**
     * 补齐被 Gradle 缓存清理（GC）删除的 .pom / .module 元数据时按序查询的上游公网仓库列表。
     */
    private val upstreamMetadataRepos = listOf(
        "https://dl.google.com/dl/android/maven2/",
        "https://maven.aliyun.com/repository/public/",
        "https://repo1.maven.org/maven2/",
        "https://plugins.gradle.org/m2/",
        "https://jitpack.io/",
    )

    /**
     * 通过轻量 TCP 握手探测目标地址是否可达（800ms 超时），避免在外地或私服停服时阻塞 Sync/构建。
     *
     * @param urlString 目标 HTTP/HTTPS 地址
     * @param timeoutMs TCP 连接超时毫秒数，默认 800ms
     * @return 可达返回 true，不可达返回 false
     */
    fun isEndpointReachable(urlString: String, timeoutMs: Int = 800): Boolean {
        if (urlString.isBlank()) return false
        return runCatching {
            val uri = URI.create(urlString)
            val host = uri.host ?: return@runCatching false
            val port = if (uri.port > 0) uri.port else if (uri.scheme.equals("https", true)) 443 else 80
            Socket().use { socket ->
                socket.connect(InetSocketAddress(host, port), timeoutMs)
            }
            true
        }.getOrDefault(false)
    }

    /**
     * 基于所有显式登记了 mavenName 的依赖规则，遍历工程依赖图，按目标逻辑仓库名分组收集全部待推送 GAV 坐标。
     *
     * 归属优先级规则：
     * 1. 仅处理在 gradle/maven-upload.properties 中配置了 repo.<mavenName> 的有效规则；
     * 2. 依赖本身显式标注了 mavenName 时，优先归属其自身的 mavenName；
     * 3. 传递子依赖若未显式标注 mavenName：配置了 defaultTransitiveRepo 时进该仓库，否则默认跟随父依赖的 mavenName。
     *
     * @param projects 待扫描的工程集合（通常为 rootProject.allprojects）
     * @param registrations 显式登记的依赖规则列表
     * @param config 私有 Maven 上传配置
     * @param onlyAlreadyResolved 若为 true，仅读取已处于 RESOLVED 状态的配置（适用于 buildFinished 阶段）；
     *                            若为 false，主动解析可解析的业务配置（适用于 syncDepsToMaven 手动任务）
     * @return Map<mavenName, Set<GAV>>（GAV 格式：group:artifact:version）
     */
    fun resolveGavsByRepo(
        projects: Collection<Project>,
        registrations: List<RegisteredMavenDependency>,
        config: MavenUploadConfig,
        onlyAlreadyResolved: Boolean,
    ): Map<String, Set<String>> {
        val validRegs = registrations.filter { config.resolveUploadUrl(it.mavenName) != null }
        val pluginsRepo = config.pluginsRepo?.takeIf { config.resolveUploadUrl(it) != null }
        if (validRegs.isEmpty() && pluginsRepo == null) return emptyMap()

        val regByGroupModule = linkedMapOf<String, MutableList<RegisteredMavenDependency>>()
        val explicitRepoByGroupModule = linkedMapOf<String, String>()
        for (reg in validRegs) {
            val gm = reg.groupModuleKey()
            regByGroupModule.computeIfAbsent(gm) { mutableListOf() }.add(reg)
            explicitRepoByGroupModule.putIfAbsent(gm, reg.mavenName)
        }

        val defaultTransitiveRepo = config.defaultTransitiveRepo
            ?.takeIf { config.resolveUploadUrl(it) != null }

        val repoToGavs = linkedMapOf<String, LinkedHashSet<String>>()
        fun addGav(mavenName: String, gav: String) {
            repoToGavs.computeIfAbsent(mavenName) { linkedSetOf() }.add(gav)
        }

        if (validRegs.isNotEmpty()) {
            val matchedGroupModules = mutableSetOf<String>()

            for (project in projects) {
                for (cfg in project.configurations) {
                    if (!cfg.isCanBeResolved) continue
                    if (onlyAlreadyResolved && cfg.state != Configuration.State.RESOLVED) continue
                    val lowerName = cfg.name.lowercase()
                    if (lowerName.contains("dokka")) continue

                    val allComponents = runCatching {
                        cfg.incoming.resolutionResult.allComponents
                    }.getOrNull() ?: continue

                    for (comp in allComponents) {
                        val id = comp.id as? ModuleComponentIdentifier ?: continue
                        val gm = "${id.group}:${id.module}"
                        val matchedRegs = regByGroupModule[gm] ?: continue
                        matchedGroupModules.add(gm)

                        for (reg in matchedRegs) {
                            val rootGav = "${id.group}:${id.module}:${id.version}"
                            addGav(reg.mavenName, rootGav)
                            if (reg.includeTransitive) {
                                collectTransitiveGavs(
                                    rootComponent = comp,
                                    parentMavenName = reg.mavenName,
                                    config = config,
                                    explicitRepoByGroupModule = explicitRepoByGroupModule,
                                    defaultTransitiveRepo = defaultTransitiveRepo,
                                    collector = ::addGav,
                                )
                            }
                        }
                    }
                }
            }

            for (reg in validRegs) {
                if (reg.groupModuleKey() !in matchedGroupModules) {
                    reg.gavOrNull()?.let { addGav(reg.mavenName, it) }
                }
            }
        }

        if (pluginsRepo != null) {
            collectBuildPluginGavs(
                projects = projects,
                config = config,
                pluginsRepo = pluginsRepo,
                explicitRepoByGroupModule = explicitRepoByGroupModule,
                onlyAlreadyResolved = onlyAlreadyResolved,
                collector = ::addGav,
            )
        }

        return repoToGavs
    }

    /**
     * 收集全工程的 Gradle 构建插件（含 Settings 插件、各模块 buildscript classpath 及其 Marker POM / 传递依赖、
     * Kotlin/Android 编译器与注解处理器工具配置、以及插件隐式注入的伴生运行时库如 ViewBinding/DataBinding/Parcelize）
     * 并按配置决定统一归入 [pluginsRepo] 或启用 route.* 分流。
     *
     * @param projects 待扫描的工程集合
     * @param config 私有 Maven 上传配置
     * @param pluginsRepo 构建插件默认目标逻辑仓库名
     * @param explicitRepoByGroupModule 已在业务依赖中显式标注了 mavenName 的 group:module 映射（避免覆盖显式规则）
     * @param onlyAlreadyResolved 若为 true，仅读取已处于 RESOLVED 状态的配置
     * @param collector 输出回调 (mavenName, gav)
     */
    private fun collectBuildPluginGavs(
        projects: Collection<Project>,
        config: MavenUploadConfig,
        pluginsRepo: String,
        explicitRepoByGroupModule: Map<String, String>,
        onlyAlreadyResolved: Boolean,
        collector: (String, String) -> Unit,
    ) {
        fun addPluginGav(group: String, gav: String) {
            val targetRepo = if (config.pluginsApplyRoute) {
                config.resolveTransitiveRoute(group) ?: pluginsRepo
            } else {
                pluginsRepo
            }
            collector(targetRepo, gav)
        }

        fun collectTree(root: ResolvedComponentResult, visited: MutableSet<String>) {
            val queue = ArrayDeque<ResolvedComponentResult>()
            queue.addLast(root)
            while (queue.isNotEmpty()) {
                val cur = queue.removeFirst()
                val curId = cur.id as? ModuleComponentIdentifier
                if (curId != null) {
                    val gav = "${curId.group}:${curId.module}:${curId.version}"
                    if (!visited.add(gav)) continue
                    val gm = "${curId.group}:${curId.module}"
                    if (gm !in explicitRepoByGroupModule) {
                        addPluginGav(curId.group, gav)
                    }
                }
                for (dep in cur.dependencies) {
                    val resolved = dep as? ResolvedDependencyResult ?: continue
                    queue.addLast(resolved.selected)
                }
            }
        }

        // 1. Settings 级插件（如 settings.gradle.kts 中 plugins {} 声明的插件及其传递依赖）
        for (gav in MavenSyncRegistry.snapshotSettingsPluginGavs()) {
            val group = gav.substringBefore(':', "")
            if (group.isNotBlank()) {
                addPluginGav(group, gav)
            }
        }

        val visitedCompanions = hashSetOf<String>()

        // 2. 各工程 buildscript.configurations（含 plugins {} Marker POM、实现 JAR 与全部构建期传递依赖）、
        //    构建期编译器/注解处理器工具配置，以及插件隐式注入的伴生库（ViewBinding/DataBinding/Parcelize 等）
        for (project in projects) {
            for (cfg in project.buildscript.configurations) {
                if (!cfg.isCanBeResolved) continue
                if (onlyAlreadyResolved && cfg.state != Configuration.State.RESOLVED) continue
                val allComponents = runCatching { cfg.incoming.resolutionResult.allComponents }.getOrNull() ?: continue
                for (comp in allComponents) {
                    val id = comp.id as? ModuleComponentIdentifier ?: continue
                    addPluginGav(id.group, "${id.group}:${id.module}:${id.version}")
                    // AGP 通过 detachedConfiguration 按需拉取平台原生 aapt2，其版本与 buildscript 中的 aapt2-proto 严格一致
                    if (id.group == "com.android.tools.build" && id.module == "aapt2-proto") {
                        addPluginGav(id.group, "${id.group}:aapt2:${id.version}")
                    }
                }
            }

            for (cfg in project.configurations) {
                if (!cfg.isCanBeResolved) continue
                if (onlyAlreadyResolved && cfg.state != Configuration.State.RESOLVED) continue
                val lowerName = cfg.name.lowercase()
                if (lowerName.contains("dokka")) continue

                if (isBuildToolConfiguration(cfg.name)) {
                    val allComponents = runCatching { cfg.incoming.resolutionResult.allComponents }.getOrNull() ?: continue
                    for (comp in allComponents) {
                        val id = comp.id as? ModuleComponentIdentifier ?: continue
                        val gm = "${id.group}:${id.module}"
                        if (gm !in explicitRepoByGroupModule) {
                            addPluginGav(id.group, "${id.group}:${id.module}:${id.version}")
                        }
                    }
                } else if (lowerName.contains("compileclasspath") || lowerName.contains("runtimeclasspath")) {
                    val allComponents = runCatching { cfg.incoming.resolutionResult.allComponents }.getOrNull() ?: continue
                    for (comp in allComponents) {
                        val id = comp.id as? ModuleComponentIdentifier ?: continue
                        if (isPluginInjectedCompanionLibrary(id.group, id.module)) {
                            collectTree(comp, visitedCompanions)
                        }
                    }
                }
            }
        }
    }

    /**
     * 判断配置名是否属于 Gradle / Kotlin / Android 构建期编译器、注解处理器与插件工具配置
     * （如 Kotlin 编译器、KAPT/KSP 注解处理器、AAPT2、Lint 等）。
     *
     * @param configName Gradle Configuration 名称
     * @return 属于构建期工具配置返回 true
     */
    private fun isBuildToolConfiguration(configName: String): Boolean {
        val lower = configName.lowercase()
        return lower == "kotlincompilerclasspath" ||
            lower.startsWith("kotlincompilerpluginclasspath") ||
            lower == "kotlinbuildtoolsapiclasspath" ||
            lower == "kotlinkaptworkerdependencies" ||
            lower.startsWith("kotlinscriptdef") ||
            lower == "_internal_aapt2_binary" ||
            lower == "lintclasspath" ||
            lower == "kapt" ||
            lower.startsWith("kaptclasspath") ||
            lower.endsWith("_kaptclasspath") ||
            lower.endsWith("annotationprocessorclasspath") ||
            lower.startsWith("ksp")
    }

    /**
     * 判断依赖是否属于由 AGP / Kotlin 等构建插件自动隐式注入到业务类路径的伴生运行时库
     * （此类库通常不出现在用户的 libs.versions.toml 中，但纯私服构建必须具备）。
     *
     * @param group Maven groupId
     * @param module Maven artifactId
     * @return 属于插件隐式注入伴生库返回 true
     */
    private fun isPluginInjectedCompanionLibrary(group: String, module: String): Boolean {
        return group == "androidx.databinding" ||
            (group == "org.jetbrains.kotlin" &&
                (module == "kotlin-parcelize-runtime" || module == "kotlin-android-extensions-runtime"))
    }

    /**
     * 从指定已解析组件节点出发，广度优先遍历其全部传递子依赖并按 4 级归属优先级分派到对应逻辑仓库：
     * 1. 子依赖自身显式标注了 mavenName -> 走其自身仓库
     * 2. 子依赖 group 命中 route.<mavenName> 前缀路由规则 -> 走命中仓库
     * 3. 配置了 defaultTransitiveRepo -> 走统一传递归口仓库
     * 4. 以上均未命中 -> 默认跟随 parentMavenName
     *
     * @param rootComponent 已解析的父组件节点
     * @param parentMavenName 父组件显式指定的目标逻辑仓库名
     * @param config 私有 Maven 上传配置（含 route.* 路由规则）
     * @param explicitRepoByGroupModule 全项目显式标注了 mavenName 的 group:module 映射（优先级最高）
     * @param defaultTransitiveRepo 可选公共传递依赖仓库名（为空时默认跟随 parentMavenName）
     * @param collector 输出回调 (mavenName, gav)
     */
    private fun collectTransitiveGavs(
        rootComponent: ResolvedComponentResult,
        parentMavenName: String,
        config: MavenUploadConfig,
        explicitRepoByGroupModule: Map<String, String>,
        defaultTransitiveRepo: String?,
        collector: (String, String) -> Unit,
    ) {
        val visited = hashSetOf<String>()
        val queue = ArrayDeque<ResolvedComponentResult>()
        queue.addLast(rootComponent)

        while (queue.isNotEmpty()) {
            val current = queue.removeFirst()
            for (dep in current.dependencies) {
                val resolvedDep = dep as? ResolvedDependencyResult ?: continue
                val selected = resolvedDep.selected
                val childId = selected.id as? ModuleComponentIdentifier ?: continue
                val childGav = "${childId.group}:${childId.module}:${childId.version}"
                if (!visited.add(childGav)) continue

                val childGm = "${childId.group}:${childId.module}"
                val targetRepo = explicitRepoByGroupModule[childGm]
                    ?: config.resolveTransitiveRoute(childId.group)
                    ?: defaultTransitiveRepo
                    ?: parentMavenName
                collector(targetRepo, childGav)
                queue.addLast(selected)
            }
        }
    }

    /**
     * 按逻辑仓库分组执行完整的收集、元数据补齐、KMP URL 映射展开与并发增量上传。
     *
     * @param config 私有 Maven 上传配置
     * @param repoToGavs 按逻辑仓库名分组的种子 GAV 集合
     * @param gradleFilesCacheDir 本地 Gradle files-2.1 缓存根目录
     * @param syncedIndexFile 本地已同步索引文件（位于 .gradle/maven-sync-index.txt）
     * @param backfillDir 元数据上游补齐缓存目录（位于 .gradle/maven-meta-backfill）
     * @param forceReupload 是否忽略本地索引，强制向远端 HEAD 核对并补传
     * @param skipMetadataBackfill 是否跳过上游缺失 .pom/.module 补齐
     * @param dryRun 是否演练模式（仅统计不实际上传）
     * @return 各仓库的上传汇总列表
     */
    fun syncRepos(
        config: MavenUploadConfig,
        repoToGavs: Map<String, Set<String>>,
        gradleFilesCacheDir: File,
        syncedIndexFile: File,
        backfillDir: File,
        forceReupload: Boolean = false,
        skipMetadataBackfill: Boolean = false,
        dryRun: Boolean = false,
    ): List<RepoUploadSummary> {
        if (repoToGavs.isEmpty() || !gradleFilesCacheDir.isDirectory) return emptyList()

        val syncedSet = ConcurrentHashMap.newKeySet<String>()
        if (!forceReupload && syncedIndexFile.isFile) {
            runCatching {
                syncedIndexFile.readLines(StandardCharsets.UTF_8)
                    .map { it.trim() }
                    .filter { it.isNotEmpty() }
                    .forEach { syncedSet.add(it) }
            }
        }

        val summaries = mutableListOf<RepoUploadSummary>()
        var indexDirty = false

        for ((mavenName, seedGavs) in repoToGavs) {
            val uploadUrl = config.resolveUploadUrl(mavenName) ?: continue
            if (seedGavs.isEmpty()) continue

            if (!dryRun && !isEndpointReachable(uploadUrl)) {
                println("[MavenSync] 仓库 [$mavenName] ($uploadUrl) 当前不可达，已跳过推送")
                continue
            }

            val baseEntries = collectEntriesForGavs(
                mavenName = mavenName,
                uploadUrl = uploadUrl,
                cacheRoot = gradleFilesCacheDir,
                seedGavs = seedGavs,
            )
            val entriesWithMeta = if (!skipMetadataBackfill && !dryRun) {
                backfillMissingMetadata(
                    mavenName = mavenName,
                    uploadUrl = uploadUrl,
                    initialEntries = baseEntries,
                    seedGavs = seedGavs,
                    backfillDir = backfillDir,
                    syncedSet = syncedSet,
                    forceReupload = forceReupload,
                )
            } else {
                baseEntries
            }
            val finalEntries = expandModuleFileUrlAliases(
                entries = entriesWithMeta,
                cacheRoot = gradleFilesCacheDir,
                backfillDir = backfillDir,
            )

            val summary = uploadSingleRepo(
                mavenName = mavenName,
                uploadUrl = uploadUrl,
                config = config,
                entries = finalEntries,
                syncedSet = syncedSet,
                forceReupload = forceReupload,
                dryRun = dryRun,
            )
            if (summary.uploaded > 0 || summary.skippedRemote > 0) {
                indexDirty = true
            }
            summaries.add(summary)
        }

        if (indexDirty && !dryRun) {
            runCatching {
                syncedIndexFile.parentFile?.mkdirs()
                syncedIndexFile.writeText(
                    syncedSet.sorted().joinToString(System.lineSeparator()) + System.lineSeparator(),
                    StandardCharsets.UTF_8,
                )
            }
        }

        return summaries
    }

    /**
     * 自动同步当前项目所需的 Gradle 发行包（gradle-xx-bin.zip）至私有仓库，并在成功后打印可替换的 distributionUrl 提示。
     *
     * 完整处理逻辑：
     * 1. 若配置了 `gradleDist.uploadUrl`（位于 gradle/maven-upload.properties）且具备上传凭证：
     *    - 先发 HEAD 查重；若远端已存在（200 OK），记录索引并提示可切换 distributionUrl；
     *    - 若远端不存在（如纯内网 raw hosted 仓库返回 404），自动优先从本地缓存或上游镜像（腾讯云 -> 原始官网地址）
     *      下载该 gradle-xx-bin.zip 后通过 HTTP PUT 推送至私有仓库，推送成功后打印替换提示并清理本地临时 zip；
     * 2. 若未配置 `gradleDist.uploadUrl` 但配置了只读 `mavenSync.gradleDistUrl`（如 raw proxy）：
     *    - 仅执行轻量 HEAD 检查并记录预热标记。
     *
     * @param rootDir 工程根目录
     * @param gradleUserHome 本地 Gradle 用户主目录（用于查找现成缓存 zip）
     * @param config 私有 Maven 上传配置
     * @param forceCheck 是否忽略本地已同步标记强制核对（手动执行 syncDepsToMaven 或 -PforceReupload=true 时为 true）
     * @param dryRun 是否演练模式（仅打印计划不实际下载上传）
     */
    fun syncGradleDistributionIfNeeded(
        rootDir: File,
        gradleUserHome: File,
        config: MavenUploadConfig,
        forceCheck: Boolean = false,
        dryRun: Boolean = false,
    ) {
        val uploadBaseUrl = config.gradleDistUploadUrl ?: return
        val effectiveBaseUrl = uploadBaseUrl

        val wrapperPropsFile = File(rootDir, "gradle/wrapper/gradle-wrapper.properties")
        if (!wrapperPropsFile.isFile) return

        val props = Properties().apply { wrapperPropsFile.bufferedReader(StandardCharsets.UTF_8).use { load(it) } }
        val currentDistUrl = props.getProperty("distributionUrl")?.trim().orEmpty()
        if (currentDistUrl.isBlank()) return

        val zipName = runCatching {
            URI.create(currentDistUrl).path.substringAfterLast('/')
        }.getOrDefault("")
        if (!zipName.endsWith(".zip", ignoreCase = true)) return

        val targetUrl = "$effectiveBaseUrl$zipName"
        // 若 gradle-wrapper.properties 已经指向该私服地址，则无需再次推送或重复提示
        if (currentDistUrl.equals(targetUrl, ignoreCase = true)) return

        val markerFile = File(rootDir, ".gradle/maven-gradle-synced.txt")
        val syncedSet = if (markerFile.isFile) {
            runCatching { markerFile.readLines(StandardCharsets.UTF_8).map { it.trim() }.filter { it.isNotEmpty() }.toMutableSet() }
                .getOrDefault(mutableSetOf())
        } else {
            mutableSetOf()
        }
        if (!forceCheck && targetUrl in syncedSet) return
        if (!isEndpointReachable(targetUrl)) {
            if (forceCheck) {
                println("[MavenSync] 私有 Gradle 仓库不可达：$targetUrl，已跳过同步")
            }
            return
        }

        val escapedTargetUrl = escapeForPropertiesUrl(targetUrl)
        val hasUploadAuth = !uploadBaseUrl.isNullOrBlank() && config.username.isNotBlank() && config.password.isNotBlank()
        val authHeader = if (hasUploadAuth) {
            "Basic " + Base64.getEncoder().encodeToString(
                "${config.username}:${config.password}".toByteArray(StandardCharsets.UTF_8),
            )
        } else {
            null
        }

        val privateClient = HttpClient.newBuilder()
            .proxy(HttpClient.Builder.NO_PROXY)
            .connectTimeout(Duration.ofSeconds(5))
            .followRedirects(HttpClient.Redirect.NORMAL)
            .build()

        runCatching {
            // 1. 先向私有仓库发 HEAD 查重（兼顾 raw proxy 首次代理下载百兆 zip 的耗时，超时放宽至 120s）
            val headBuilder = HttpRequest.newBuilder()
                .uri(URI.create(targetUrl))
                .timeout(Duration.ofSeconds(120))
                .method("HEAD", HttpRequest.BodyPublishers.noBody())
            if (authHeader != null) {
                headBuilder.header("Authorization", authHeader)
            }
            val headResp = privateClient.send(headBuilder.build(), HttpResponse.BodyHandlers.discarding())
            if (headResp.statusCode() == 200) {
                saveGradleSyncedMarker(markerFile, syncedSet, targetUrl)
                println("[MavenSync] 私有仓库已存在 $zipName，现可以把 gradle/wrapper/gradle-wrapper.properties 中 distributionUrl 地址改为：$escapedTargetUrl")
                return
            }

            // 未配置 gradleDist.uploadUrl（仅只读预热）时不执行 PUT
            if (!hasUploadAuth) return
            if (headResp.statusCode() == 401 || headResp.statusCode() == 403) {
                println("[MavenSync] 警告：访问 $targetUrl 鉴权失败(${headResp.statusCode()})，请检查 local.properties 中的 mavenSync.username / mavenSync.password")
                return
            }
            if (dryRun) {
                println("[MavenSync] (dryRun) 将下载并推送 $zipName 至 $targetUrl")
                return
            }

            // 2. 获取本地现成 zip 或从上游高速镜像/官网下载至临时目录
            val tempCacheDir = File(rootDir, ".gradle/maven-gradle-cache")
            var downloadedTempFile: File? = null
            val sourceZip = findExistingLocalGradleZip(gradleUserHome, zipName) ?: run {
                val destFile = File(tempCacheDir, zipName)
                println("[MavenSync] 私有仓库尚未包含 $zipName，正在从上游获取以便推送至 $targetUrl ...")
                if (!downloadGradleZipFromUpstreams(zipName, currentDistUrl, destFile)) {
                    println("[MavenSync] 警告：未能从上游下载 $zipName，已跳过推送")
                    return
                }
                downloadedTempFile = destFile
                destFile
            }

            // 3. 流式 HTTP PUT 推送至私有 raw (hosted) 仓库
            try {
                val putReq = HttpRequest.newBuilder()
                    .uri(URI.create(targetUrl))
                    .header("Authorization", authHeader!!)
                    .header("Content-Type", "application/zip")
                    .timeout(Duration.ofSeconds(180))
                    .PUT(HttpRequest.BodyPublishers.ofFile(sourceZip.toPath()))
                    .build()
                val putResp = privateClient.send(putReq, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8))
                val code = putResp.statusCode()
                if (code in 200..299) {
                    saveGradleSyncedMarker(markerFile, syncedSet, targetUrl)
                    println("[MavenSync] Gradle 发行包推送成功：$zipName -> $targetUrl")
                    println("[MavenSync] 现可以把 gradle/wrapper/gradle-wrapper.properties 中 distributionUrl 地址改为：$escapedTargetUrl")
                } else if (code == 400 || code == 405) {
                    // 兼容 raw (proxy) 只读代理仓库：回退发送一次 GET 触发代理拉取缓存
                    val getReq = HttpRequest.newBuilder()
                        .uri(URI.create(targetUrl))
                        .timeout(Duration.ofSeconds(180))
                        .GET()
                        .build()
                    val getResp = privateClient.send(getReq, HttpResponse.BodyHandlers.discarding())
                    if (getResp.statusCode() in 200..299) {
                        saveGradleSyncedMarker(markerFile, syncedSet, targetUrl)
                        println("[MavenSync] 私有代理仓库已缓存 $zipName -> $targetUrl")
                        println("[MavenSync] 现可以把 gradle/wrapper/gradle-wrapper.properties 中 distributionUrl 地址改为：$escapedTargetUrl")
                    } else {
                        val snippet = putResp.body().replace("\r", " ").replace("\n", " ").take(160)
                        println("[MavenSync] 警告：推送 $zipName 失败($code)且 GET 预热返回 ${getResp.statusCode()}：$snippet")
                    }
                } else {
                    val snippet = putResp.body().replace("\r", " ").replace("\n", " ").take(160)
                    println("[MavenSync] 警告：推送 $zipName 失败($code)：$snippet（若目标仓库为 raw proxy 只读代理仓，请直接通过 GET 触发缓存或改用 raw hosted 仓库）")
                }
            } finally {
                // 清理本次临时下载的大文件，避免长期占用项目 .gradle 目录空间
                downloadedTempFile?.delete()
            }
        }.onFailure { err ->
            println("[MavenSync] Gradle 发行包同步跳过（${err.javaClass.simpleName}: ${err.message}）")
        }
    }

    /**
     * 将 URL 转换为 gradle-wrapper.properties 习惯的转义格式（如 http\://...）。
     *
     * @param url 原始 HTTP/HTTPS 地址
     * @return 转义后的属性字符串
     */
    private fun escapeForPropertiesUrl(url: String): String {
        return url.replaceFirst("://", "\\://")
    }

    /**
     * 持久化已同步的 Gradle 发行包 URL 标记。
     *
     * @param markerFile 标记文件路径
     * @param syncedSet 内存集合
     * @param targetUrl 已确认同步的目标 URL
     */
    private fun saveGradleSyncedMarker(markerFile: File, syncedSet: MutableSet<String>, targetUrl: String) {
        syncedSet.add(targetUrl)
        runCatching {
            markerFile.parentFile?.mkdirs()
            markerFile.writeText(
                syncedSet.sorted().joinToString(System.lineSeparator()) + System.lineSeparator(),
                StandardCharsets.UTF_8,
            )
        }
    }

    /**
     * 在本地 $GRADLE_USER_HOME/wrapper/dists 中查找是否保留有现成的未删除 zip 压缩包。
     *
     * @param gradleUserHome 本地 Gradle 用户主目录
     * @param zipName 压缩包文件名（如 gradle-8.13-bin.zip）
     * @return 若存在且大于 1MB 返回该文件，否则返回 null
     */
    private fun findExistingLocalGradleZip(gradleUserHome: File, zipName: String): File? {
        val baseName = zipName.removeSuffix(".zip")
        val distDir = File(gradleUserHome, "wrapper/dists/$baseName")
        if (!distDir.isDirectory) return null
        return distDir.listFiles { f -> f.isDirectory }
            ?.asSequence()
            ?.map { File(it, zipName) }
            ?.firstOrNull { it.isFile && it.length() > 1_048_576L }
    }

    /**
     * 按序从上游镜像（国内腾讯云镜像优先，原始官网地址兜底）流式下载 Gradle 发行包至本地临时文件。
     *
     * @param zipName 压缩包文件名（如 gradle-8.13-bin.zip）
     * @param originalDistUrl gradle-wrapper.properties 中的原始下载地址
     * @param destFile 本地目标保存路径
     * @return 下载成功且体积大于 1MB 返回 true，否则返回 false
     */
    private fun downloadGradleZipFromUpstreams(
        zipName: String,
        originalDistUrl: String,
        destFile: File,
    ): Boolean {
        if (destFile.isFile && destFile.length() > 1_048_576L) return true
        val candidates = linkedSetOf(
            "https://mirrors.cloud.tencent.com/gradle/$zipName",
            originalDistUrl,
        )
        val client = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .followRedirects(HttpClient.Redirect.NORMAL)
            .build()

        destFile.parentFile?.mkdirs()
        val partFile = File(destFile.parentFile, "$zipName.part")
        for (url in candidates) {
            val ok = runCatching {
                partFile.delete()
                val req = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .timeout(Duration.ofSeconds(180))
                    .GET()
                    .build()
                val resp = client.send(req, HttpResponse.BodyHandlers.ofFile(partFile.toPath()))
                if (resp.statusCode() == 200 && partFile.isFile && partFile.length() > 1_048_576L) {
                    destFile.delete()
                    partFile.renameTo(destFile)
                } else {
                    partFile.delete()
                    false
                }
            }.getOrDefault(false)
            if (ok) return true
        }
        partFile.delete()
        return false
    }

    private fun isUploadableArtifactFile(fileName: String): Boolean {
        if (fileName.startsWith(".")) return false
        val lower = fileName.lowercase()
        val ignored = listOf(".sha1", ".md5", ".sha256", ".sha512", ".asc", ".lock", ".tmp", ".part")
        return ignored.none { lower.endsWith(it) }
    }

    private fun resolveContentType(fileName: String): String {
        val lower = fileName.lowercase()
        return when {
            lower.endsWith(".pom") || lower.endsWith(".xml") -> "application/xml"
            lower.endsWith(".module") || lower.endsWith(".json") -> "application/json"
            lower.endsWith(".jar") || lower.endsWith(".aar") || lower.endsWith(".war") -> "application/java-archive"
            lower.endsWith(".zip") -> "application/zip"
            else -> "application/octet-stream"
        }
    }

    private fun encodeMavenPath(relativeMavenPath: String): String {
        return relativeMavenPath.split("/").joinToString("/") { segment ->
            URLEncoder.encode(segment, StandardCharsets.UTF_8).replace("+", "%20")
        }
    }

    private fun toMavenArtifactEntry(
        mavenName: String,
        uploadUrl: String,
        cacheRoot: Path,
        file: Path,
    ): MavenArtifactEntry? {
        val rel = cacheRoot.relativize(file)
        if (rel.nameCount != 5) return null
        val group = rel.getName(0).toString()
        val artifact = rel.getName(1).toString()
        val version = rel.getName(2).toString()
        val fileName = rel.getName(4).toString()
        if (!isUploadableArtifactFile(fileName)) return null
        val mavenPath = "${group.replace('.', '/')}/$artifact/$version/$fileName"
        return MavenArtifactEntry(mavenName, uploadUrl, group, artifact, version, file.toFile(), mavenPath)
    }

    private fun extractReferencedGavsFromPom(pomFile: File): Set<String> {
        val content = runCatching { pomFile.readText(StandardCharsets.UTF_8) }.getOrNull() ?: return emptySet()
        val result = linkedSetOf<String>()
        val clean = content.replace(Regex("<!--[\\s\\S]*?-->"), "")

        val parentBlock = Regex("<parent>([\\s\\S]*?)</parent>").find(clean)?.groupValues?.get(1)
        if (parentBlock != null) {
            val g = Regex("<groupId>\\s*([^<\\s]+)\\s*</groupId>").find(parentBlock)?.groupValues?.get(1)
            val a = Regex("<artifactId>\\s*([^<\\s]+)\\s*</artifactId>").find(parentBlock)?.groupValues?.get(1)
            val v = Regex("<version>\\s*([^<\\s]+)\\s*</version>").find(parentBlock)?.groupValues?.get(1)
            if (!g.isNullOrBlank() && !a.isNullOrBlank() && !v.isNullOrBlank() && !v.contains("\${")) {
                result.add("$g:$a:$v")
            }
        }

        for (match in Regex("<dependency>([\\s\\S]*?)</dependency>").findAll(clean)) {
            val block = match.groupValues[1]
            if (!block.contains("<scope>import</scope>")) continue
            val g = Regex("<groupId>\\s*([^<\\s]+)\\s*</groupId>").find(block)?.groupValues?.get(1)
            val a = Regex("<artifactId>\\s*([^<\\s]+)\\s*</artifactId>").find(block)?.groupValues?.get(1)
            val v = Regex("<version>\\s*([^<\\s]+)\\s*</version>").find(block)?.groupValues?.get(1)
            if (!g.isNullOrBlank() && !a.isNullOrBlank() && !v.isNullOrBlank() && !v.contains("\${")) {
                result.add("$g:$a:$v")
            }
        }
        return result
    }

    private fun extractReferencedGavsFromModule(moduleFile: File): Set<String> {
        val content = runCatching { moduleFile.readText(StandardCharsets.UTF_8) }.getOrNull() ?: return emptySet()
        val result = linkedSetOf<String>()
        val regex = Regex(
            "\"available-at\"\\s*:\\s*\\{[\\s\\S]*?\"group\"\\s*:\\s*\"([^\"]+)\"[\\s\\S]*?\"module\"\\s*:\\s*\"([^\"]+)\"[\\s\\S]*?\"version\"\\s*:\\s*\"([^\"]+)\"",
        )
        for (match in regex.findAll(content)) {
            val g = match.groupValues[1]
            val a = match.groupValues[2]
            val v = match.groupValues[3]
            if (g.isNotBlank() && a.isNotBlank() && v.isNotBlank()) {
                result.add("$g:$a:$v")
            }
        }
        return result
    }

    private fun extractFileUrlMappingFromModule(moduleFile: File): Map<String, String> {
        val content = runCatching { moduleFile.readText(StandardCharsets.UTF_8) }.getOrNull() ?: return emptyMap()
        val result = linkedMapOf<String, String>()
        val regex = Regex("\"name\"\\s*:\\s*\"([^\"]+)\"\\s*,\\s*\"url\"\\s*:\\s*\"([^\"]+)\"")
        for (match in regex.findAll(content)) {
            val localName = match.groupValues[1]
            val remoteUrl = match.groupValues[2]
            if (localName != remoteUrl && !remoteUrl.contains("/") && !remoteUrl.contains("..")) {
                result[localName] = remoteUrl
            }
        }
        return result
    }

    private fun collectEntriesForGavs(
        mavenName: String,
        uploadUrl: String,
        cacheRoot: File,
        seedGavs: Set<String>,
    ): List<MavenArtifactEntry> {
        val cacheRootPath = cacheRoot.toPath()
        val visitedGavs = linkedSetOf<String>()
        val queue = ArrayDeque<String>()
        seedGavs.forEach { queue.addLast(it) }
        val entryMap = linkedMapOf<String, MavenArtifactEntry>()

        while (queue.isNotEmpty()) {
            val gav = queue.removeFirst()
            if (!visitedGavs.add(gav)) continue
            val parts = gav.split(":")
            if (parts.size != 3) continue
            val versionDir = File(File(File(cacheRoot, parts[0]), parts[1]), parts[2])
            if (!versionDir.isDirectory) continue

            val hashDirs = versionDir.listFiles { f -> f.isDirectory } ?: continue
            for (hashDir in hashDirs) {
                val files = hashDir.listFiles { f -> f.isFile } ?: continue
                for (file in files) {
                    val entry = toMavenArtifactEntry(mavenName, uploadUrl, cacheRootPath, file.toPath()) ?: continue
                    entryMap.putIfAbsent(entry.relativeMavenPath, entry)
                    val lower = file.name.lowercase()
                    if (lower.endsWith(".pom")) {
                        extractReferencedGavsFromPom(file).forEach { if (it !in visitedGavs) queue.addLast(it) }
                    } else if (lower.endsWith(".module")) {
                        extractReferencedGavsFromModule(file).forEach { if (it !in visitedGavs) queue.addLast(it) }
                    }
                }
            }
        }

        return sortEntries(entryMap.values)
    }

    private fun downloadMetadataFromUpstreams(
        httpClient: HttpClient,
        relativeMavenPath: String,
        localFile: File,
    ): Boolean {
        if (localFile.isFile && localFile.length() > 0L) return true
        val encodedPath = encodeMavenPath(relativeMavenPath)
        for (repoUrl in upstreamMetadataRepos) {
            val ok = runCatching {
                val req = HttpRequest.newBuilder()
                    .uri(URI.create(repoUrl + encodedPath))
                    .timeout(Duration.ofSeconds(12))
                    .GET()
                    .build()
                val resp = httpClient.send(req, HttpResponse.BodyHandlers.ofByteArray())
                if (resp.statusCode() == 200 && resp.body().isNotEmpty()) {
                    localFile.parentFile?.mkdirs()
                    val tmpFile = File(localFile.parentFile, "${localFile.name}.${Thread.currentThread().id}.tmp")
                    tmpFile.writeBytes(resp.body())
                    if (!tmpFile.renameTo(localFile)) {
                        localFile.writeBytes(resp.body())
                        tmpFile.delete()
                    }
                    true
                } else {
                    false
                }
            }.getOrDefault(false)
            if (ok) return true
        }
        return false
    }

    private fun backfillMissingMetadata(
        mavenName: String,
        uploadUrl: String,
        initialEntries: List<MavenArtifactEntry>,
        seedGavs: Set<String>,
        backfillDir: File,
        syncedSet: Set<String>,
        forceReupload: Boolean,
    ): List<MavenArtifactEntry> {
        val entryMap = ConcurrentHashMap<String, MavenArtifactEntry>()
        val existingGavFiles = ConcurrentHashMap<String, MutableSet<String>>()

        for (entry in initialEntries) {
            entryMap[entry.relativeMavenPath] = entry
            val gav = "${entry.group}:${entry.artifact}:${entry.version}"
            existingGavFiles.computeIfAbsent(gav) { ConcurrentHashMap.newKeySet() }.add(entry.file.name.lowercase())
        }

        val upstreamClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(6))
            .followRedirects(HttpClient.Redirect.NORMAL)
            .build()

        val processedGavs = ConcurrentHashMap.newKeySet<String>()
        var pendingGavs = linkedSetOf<String>().apply {
            addAll(seedGavs)
            addAll(existingGavFiles.keys)
        }

        val pool = Executors.newFixedThreadPool(8)
        try {
            for (round in 1..4) {
                val needCheckGavs = pendingGavs.filter { gav ->
                    if (!processedGavs.add(gav)) return@filter false
                    val parts = gav.split(":")
                    if (parts.size != 3) return@filter false
                    val files = existingGavFiles[gav].orEmpty()
                    val pomName = "${parts[1]}-${parts[2]}.pom".lowercase()
                    val pomRel = "${parts[0].replace('.', '/')}/${parts[1]}/${parts[2]}/${parts[1]}-${parts[2]}.pom"
                    !files.contains(pomName) && (forceReupload || !syncedSet.contains("$mavenName|$pomRel"))
                }
                if (needCheckGavs.isEmpty()) break

                val nextRoundGavs = ConcurrentHashMap.newKeySet<String>()
                val tasks = needCheckGavs.map { gav ->
                    Callable {
                        val parts = gav.split(":")
                        val g = parts[0]
                        val a = parts[1]
                        val v = parts[2]
                        val groupPath = g.replace('.', '/')

                        val pomRelPath = "$groupPath/$a/$v/$a-$v.pom"
                        val pomLocal = File(backfillDir, pomRelPath)
                        if (downloadMetadataFromUpstreams(upstreamClient, pomRelPath, pomLocal)) {
                            entryMap.putIfAbsent(
                                pomRelPath,
                                MavenArtifactEntry(mavenName, uploadUrl, g, a, v, pomLocal, pomRelPath),
                            )
                            extractReferencedGavsFromPom(pomLocal).forEach { ref ->
                                if (!processedGavs.contains(ref)) nextRoundGavs.add(ref)
                            }
                        }

                        val modName = "$a-$v.module"
                        val modRelPath = "$groupPath/$a/$v/$modName"
                        val files = existingGavFiles[gav].orEmpty()
                        if (!files.contains(modName.lowercase()) &&
                            (forceReupload || !syncedSet.contains("$mavenName|$modRelPath"))
                        ) {
                            val modLocal = File(backfillDir, modRelPath)
                            if (downloadMetadataFromUpstreams(upstreamClient, modRelPath, modLocal)) {
                                entryMap.putIfAbsent(
                                    modRelPath,
                                    MavenArtifactEntry(mavenName, uploadUrl, g, a, v, modLocal, modRelPath),
                                )
                                extractReferencedGavsFromModule(modLocal).forEach { ref ->
                                    if (!processedGavs.contains(ref)) nextRoundGavs.add(ref)
                                }
                            }
                        }
                    }
                }
                pool.invokeAll(tasks).forEach { it.get() }
                pendingGavs = linkedSetOf<String>().apply { addAll(nextRoundGavs) }
                if (pendingGavs.isEmpty()) break
            }
        } finally {
            pool.shutdown()
        }

        return sortEntries(entryMap.values)
    }

    private fun expandModuleFileUrlAliases(
        entries: List<MavenArtifactEntry>,
        cacheRoot: File,
        backfillDir: File,
    ): List<MavenArtifactEntry> {
        if (entries.isEmpty()) return entries
        val entryMap = linkedMapOf<String, MavenArtifactEntry>()
        entries.forEach { entryMap.putIfAbsent(it.relativeMavenPath, it) }

        val byGav = entries.groupBy { "${it.group}:${it.artifact}:${it.version}" }
        for ((_, gavEntries) in byGav) {
            val first = gavEntries.first()
            val groupPath = first.group.replace('.', '/')
            val moduleFileName = "${first.artifact}-${first.version}.module"

            val moduleFile = gavEntries.firstOrNull { it.file.name.equals(moduleFileName, ignoreCase = true) }?.file
                ?: File(File(File(cacheRoot, first.group), first.artifact), first.version)
                    .listFiles { f -> f.isDirectory }
                    ?.asSequence()
                    ?.map { File(it, moduleFileName) }
                    ?.firstOrNull { it.isFile }
                ?: File(backfillDir, "$groupPath/${first.artifact}/${first.version}/$moduleFileName")
                    .takeIf { it.isFile }
                ?: continue

            val mapping = extractFileUrlMappingFromModule(moduleFile)
            if (mapping.isEmpty()) continue

            for (entry in gavEntries) {
                val remoteFileName = mapping[entry.file.name] ?: continue
                val mappedPath = "$groupPath/${entry.artifact}/${entry.version}/$remoteFileName"
                entryMap.putIfAbsent(
                    mappedPath,
                    entry.copy(relativeMavenPath = mappedPath),
                )
            }
        }

        return sortEntries(entryMap.values)
    }

    private fun sortEntries(entries: Collection<MavenArtifactEntry>): List<MavenArtifactEntry> {
        return entries.sortedWith(
            compareBy<MavenArtifactEntry> { entry ->
                val lower = entry.file.name.lowercase()
                if (lower.endsWith(".pom") || lower.endsWith(".module")) 1 else 0
            }.thenBy { it.relativeMavenPath },
        )
    }

    private fun uploadSingleRepo(
        mavenName: String,
        uploadUrl: String,
        config: MavenUploadConfig,
        entries: List<MavenArtifactEntry>,
        syncedSet: MutableSet<String>,
        forceReupload: Boolean,
        dryRun: Boolean,
        threadCount: Int = 8,
    ): RepoUploadSummary {
        if (entries.isEmpty()) {
            return RepoUploadSummary(mavenName, uploadUrl, 0, 0, 0, 0, 0, emptyList())
        }

        val pending = mutableListOf<MavenArtifactEntry>()
        var skippedLocal = 0
        for (entry in entries) {
            if (!forceReupload && syncedSet.contains(entry.indexKey())) {
                skippedLocal++
            } else {
                pending.add(entry)
            }
        }

        if (pending.isEmpty() || dryRun) {
            return RepoUploadSummary(
                mavenName = mavenName,
                uploadUrl = uploadUrl,
                total = entries.size,
                skippedLocal = skippedLocal,
                skippedRemote = 0,
                uploaded = if (dryRun) pending.size else 0,
                failed = 0,
                errorSamples = emptyList(),
            )
        }

        val authToken = Base64.getEncoder().encodeToString(
            "${config.username}:${config.password}".toByteArray(StandardCharsets.UTF_8),
        )
        val authHeader = "Basic $authToken"

        val httpClient = HttpClient.newBuilder()
            .proxy(HttpClient.Builder.NO_PROXY)
            .connectTimeout(Duration.ofSeconds(5))
            .followRedirects(HttpClient.Redirect.NORMAL)
            .build()

        val skippedRemote = AtomicInteger(0)
        val uploaded = AtomicInteger(0)
        val failed = AtomicInteger(0)
        val authFailed = AtomicBoolean(false)
        val errors = Collections.synchronizedList(mutableListOf<String>())

        val pool = Executors.newFixedThreadPool(threadCount.coerceIn(1, 16))
        try {
            val tasks = pending.map { entry ->
                Callable {
                    if (authFailed.get()) return@Callable
                    val targetUrl = uploadUrl + encodeMavenPath(entry.relativeMavenPath)
                    try {
                        val headReq = HttpRequest.newBuilder()
                            .uri(URI.create(targetUrl))
                            .header("Authorization", authHeader)
                            .timeout(Duration.ofSeconds(10))
                            .method("HEAD", HttpRequest.BodyPublishers.noBody())
                            .build()
                        val headResp = httpClient.send(headReq, HttpResponse.BodyHandlers.discarding())
                        if (headResp.statusCode() == 200) {
                            skippedRemote.incrementAndGet()
                            syncedSet.add(entry.indexKey())
                            return@Callable
                        }
                        if (headResp.statusCode() == 401 || headResp.statusCode() == 403) {
                            authFailed.set(true)
                            failed.incrementAndGet()
                            if (errors.size < 10) {
                                errors.add("鉴权失败(${headResp.statusCode()}): 请检查 local.properties 中的 mavenSync.username / mavenSync.password")
                            }
                            return@Callable
                        }

                        val putReq = HttpRequest.newBuilder()
                            .uri(URI.create(targetUrl))
                            .header("Authorization", authHeader)
                            .header("Content-Type", resolveContentType(entry.file.name))
                            .timeout(Duration.ofSeconds(180))
                            .PUT(HttpRequest.BodyPublishers.ofFile(entry.file.toPath()))
                            .build()
                        val putResp = httpClient.send(putReq, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8))
                        val code = putResp.statusCode()
                        if (code in 200..299) {
                            uploaded.incrementAndGet()
                            syncedSet.add(entry.indexKey())
                        } else {
                            if (code == 401 || code == 403) authFailed.set(true)
                            failed.incrementAndGet()
                            if (errors.size < 10) {
                                val snippet = putResp.body().replace("\r", " ").replace("\n", " ").take(160)
                                errors.add("PUT 失败($code): ${entry.relativeMavenPath} -> $snippet")
                            }
                        }
                    } catch (e: Exception) {
                        failed.incrementAndGet()
                        if (errors.size < 10) {
                            errors.add("异常: ${entry.relativeMavenPath} -> ${e.javaClass.simpleName}: ${e.message}")
                        }
                    }
                }
            }
            pool.invokeAll(tasks).forEach { it.get() }
        } finally {
            pool.shutdown()
        }

        return RepoUploadSummary(
            mavenName = mavenName,
            uploadUrl = uploadUrl,
            total = entries.size,
            skippedLocal = skippedLocal,
            skippedRemote = skippedRemote.get(),
            uploaded = uploaded.get(),
            failed = failed.get(),
            errorSamples = errors.toList(),
        )
    }
}
