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
        if (validRegs.isEmpty()) return emptyMap()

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

        return repoToGavs
    }

    /**
     * 从指定已解析组件节点出发，广度优先遍历其全部传递子依赖并按归属优先级分派到对应逻辑仓库。
     *
     * @param rootComponent 已解析的父组件节点
     * @param parentMavenName 父组件显式指定的目标逻辑仓库名
     * @param explicitRepoByGroupModule 全项目显式标注了 mavenName 的 group:module 映射（优先级最高）
     * @param defaultTransitiveRepo 可选公共传递依赖仓库名（为空时默认跟随 parentMavenName）
     * @param collector 输出回调 (mavenName, gav)
     */
    private fun collectTransitiveGavs(
        rootComponent: ResolvedComponentResult,
        parentMavenName: String,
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
     * 在 Sync/构建结束时，顺手检测当前项目的 gradle-xx-bin.zip 是否已缓存在私有 Gradle 发行包仓库中；
     * 若未预热且仓库可达，发一次轻量 HEAD 检查并记录标记避免重复请求。
     *
     * @param rootDir 工程根目录
     * @param gradleDistUrl 私有 Gradle 发行包仓库根地址
     */
    fun warmupGradleDistributionIfNeeded(rootDir: File, gradleDistUrl: String?) {
        if (gradleDistUrl.isNullOrBlank()) return
        val wrapperPropsFile = File(rootDir, "gradle/wrapper/gradle-wrapper.properties")
        if (!wrapperPropsFile.isFile) return

        val props = Properties().apply { wrapperPropsFile.inputStream().use { load(it) } }
        val distUrl = props.getProperty("distributionUrl")?.trim().orEmpty()
        if (distUrl.isBlank()) return
        val zipName = runCatching {
            val path = URI.create(distUrl).path
            path.substringAfterLast('/')
        }.getOrDefault("")
        if (!zipName.endsWith(".zip", ignoreCase = true)) return

        val targetUrl = "$gradleDistUrl$zipName"
        val markerFile = File(rootDir, ".gradle/maven-gradle-warmed.txt")
        val warmedSet = if (markerFile.isFile) {
            runCatching { markerFile.readLines(StandardCharsets.UTF_8).map { it.trim() }.toMutableSet() }
                .getOrDefault(mutableSetOf())
        } else {
            mutableSetOf()
        }
        if (targetUrl in warmedSet) return
        if (!isEndpointReachable(targetUrl)) return

        runCatching {
            val client = HttpClient.newBuilder()
                .proxy(HttpClient.Builder.NO_PROXY)
                .connectTimeout(Duration.ofSeconds(5))
                .followRedirects(HttpClient.Redirect.NORMAL)
                .build()
            val headReq = HttpRequest.newBuilder()
                .uri(URI.create(targetUrl))
                .timeout(Duration.ofSeconds(15))
                .method("HEAD", HttpRequest.BodyPublishers.noBody())
                .build()
            val headResp = client.send(headReq, HttpResponse.BodyHandlers.discarding())
            if (headResp.statusCode() == 200) {
                warmedSet.add(targetUrl)
                markerFile.parentFile?.mkdirs()
                markerFile.writeText(
                    warmedSet.sorted().joinToString(System.lineSeparator()) + System.lineSeparator(),
                    StandardCharsets.UTF_8,
                )
                println("[MavenSync] 私有 Gradle 发行包已就绪：$targetUrl")
            }
        }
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
                    localFile.writeBytes(resp.body())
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
            .proxy(HttpClient.Builder.NO_PROXY)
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
                            .timeout(Duration.ofSeconds(60))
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
