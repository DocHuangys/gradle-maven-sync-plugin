package io.github.dochuangys.mavensync

import java.io.File
import java.nio.charset.StandardCharsets

/**
 * 解析工程 gradle/\*.versions.toml（默认涵盖 libs.versions.toml）中的私有 Maven 分仓推送规则。
 *
 * 支持两种 100% 合法、无需改动各子模块 build.gradle.kts 的配置方式：
 * 1. 【推荐】原生 `[bundles]` 段：以 `sync-` 开头的 bundle，后缀即为目标 mavenName（支持单行与多行数组），例如：
 *    ```toml
 *    [bundles]
 *    sync-maven-github = ["xpopup", "easywindow", "toaster"]
 *    sync-maven-third = ["lottie", "coil3"]
 *    ```
 * 2. 【可选】行尾/整块注释标注：`# @maven=maven-github` 或 `# @maven-group=maven-google`（结束用 `# @maven-group=none`）。
 */
object VersionCatalogMavenParser {

    private const val BUNDLE_PREFIX = "sync-"

    /**
     * 解析的单个 `[libraries]` 坐标条目。
     *
     * @property alias TOML 中的库别名（如 xpopup）
     * @property group Maven groupId
     * @property module Maven artifactId
     * @property version 解析后的版本号（支持 version.ref 与字面量）
     */
    private data class CatalogLibrary(
        val alias: String,
        val group: String,
        val module: String,
        val version: String?,
    )

    /**
     * 扫描工程 `gradle/` 目录下所有 `.versions.toml` 文件，提取其中配置的私有 Maven 推送依赖规则。
     *
     * @param rootDir 工程根目录
     * @return 解析出的 [RegisteredMavenDependency] 列表（默认 includeTransitive = true）
     */
    fun parseFromProject(rootDir: File): List<RegisteredMavenDependency> {
        val gradleDir = File(rootDir, "gradle")
        if (!gradleDir.isDirectory) return emptyList()
        val tomlFiles = gradleDir.listFiles { f ->
            f.isFile && f.name.endsWith(".versions.toml", ignoreCase = true)
        }?.sortedBy { it.name } ?: return emptyList()

        val results = mutableListOf<RegisteredMavenDependency>()
        for (file in tomlFiles) {
            results.addAll(parseTomlFile(file))
        }
        return results
    }

    /**
     * 解析单个 `.versions.toml` 文件中的 `[versions]`、`[libraries]` 与 `[bundles]`，输出分仓推送规则。
     *
     * @param tomlFile 目标 `.versions.toml` 文件
     * @return 解析出的 [RegisteredMavenDependency] 列表
     */
    fun parseTomlFile(tomlFile: File): List<RegisteredMavenDependency> {
        val rawLines = runCatching { tomlFile.readLines(StandardCharsets.UTF_8) }.getOrNull() ?: return emptyList()

        val versions = linkedMapOf<String, String>()
        val libraries = linkedMapOf<String, CatalogLibrary>()
        val commentRules = linkedMapOf<String, String>()
        val bundleRules = linkedMapOf<String, List<String>>()

        var section = ""
        var activeGroupMaven: String? = null
        var pendingBundleMavenName: String? = null
        val pendingBundleBuffer = StringBuilder()

        for (rawLine in rawLines) {
            val trimmed = rawLine.trim()
            if (trimmed.isEmpty()) continue

            // 处理多行 [bundles] 数组续行
            if (pendingBundleMavenName != null) {
                val codePart = stripTomlComment(trimmed)
                pendingBundleBuffer.append(" ").append(codePart)
                if (codePart.contains("]")) {
                    val aliases = extractQuotedStrings(pendingBundleBuffer.toString())
                    bundleRules[pendingBundleMavenName!!] =
                        bundleRules[pendingBundleMavenName!!].orEmpty() + aliases
                    pendingBundleMavenName = null
                    pendingBundleBuffer.clear()
                }
                continue
            }

            // 识别整行注释中的 @maven-group=<name|none> 指令
            if (trimmed.startsWith("#")) {
                if (section == "libraries") {
                    val gm = Regex("@maven-group\\s*=\\s*([A-Za-z0-9_.-]+)").find(trimmed)?.groupValues?.get(1)
                    if (gm != null) {
                        activeGroupMaven = if (gm.equals("none", ignoreCase = true)) null else gm
                    }
                }
                continue
            }

            // 识别段标题 [versions] / [libraries] / [bundles] / [plugins]
            val codeLine = stripTomlComment(trimmed).trim()
            if (codeLine.startsWith("[") && codeLine.endsWith("]")) {
                section = codeLine.substring(1, codeLine.length - 1).trim()
                activeGroupMaven = null
                continue
            }

            when (section) {
                "versions" -> {
                    val m = Regex("^([A-Za-z0-9_.-]+)\\s*=\\s*\"([^\"]+)\"").find(codeLine)
                    if (m != null) {
                        versions[m.groupValues[1]] = m.groupValues[2]
                    }
                }

                "libraries" -> {
                    val eqIdx = codeLine.indexOf('=')
                    if (eqIdx <= 0) continue
                    val alias = codeLine.substring(0, eqIdx).trim()
                    val valueExpr = codeLine.substring(eqIdx + 1).trim()
                    val lib = parseLibraryEntry(alias, valueExpr, versions) ?: continue
                    libraries[alias] = lib

                    // 提取行尾 # @maven=<name> 注释（优先于 @maven-group）
                    val inlineComment = extractTomlComment(trimmed)
                    val inlineMaven = Regex("@maven\\s*=\\s*([A-Za-z0-9_.-]+)").find(inlineComment)?.groupValues?.get(1)
                    val effectiveMaven = inlineMaven ?: activeGroupMaven
                    if (!effectiveMaven.isNullOrBlank()) {
                        commentRules[alias] = effectiveMaven
                    }
                }

                "bundles" -> {
                    val eqIdx = codeLine.indexOf('=')
                    if (eqIdx <= 0) continue
                    val bundleKey = codeLine.substring(0, eqIdx).trim()
                    if (!bundleKey.startsWith(BUNDLE_PREFIX)) continue
                    val mavenName = bundleKey.removePrefix(BUNDLE_PREFIX).trim()
                    if (mavenName.isEmpty()) continue

                    val rhs = codeLine.substring(eqIdx + 1).trim()
                    if (rhs.contains("[") && rhs.contains("]")) {
                        val aliases = extractQuotedStrings(rhs)
                        bundleRules[mavenName] = bundleRules[mavenName].orEmpty() + aliases
                    } else if (rhs.contains("[")) {
                        pendingBundleMavenName = mavenName
                        pendingBundleBuffer.clear()
                        pendingBundleBuffer.append(rhs)
                    }
                }
            }
        }

        // 按优先级组装结果：[bundles] 优先于行尾注释
        val aliasToMaven = linkedMapOf<String, String>()
        commentRules.forEach { (alias, maven) -> aliasToMaven[alias] = maven }
        for ((mavenName, aliases) in bundleRules) {
            for (alias in aliases) {
                aliasToMaven[alias] = mavenName
            }
        }

        val result = mutableListOf<RegisteredMavenDependency>()
        for ((alias, mavenName) in aliasToMaven) {
            val lib = libraries[alias] ?: continue
            val src = if (bundleRules.any { it.key == mavenName && alias in it.value }) {
                "${tomlFile.name} [bundles] $BUNDLE_PREFIX$mavenName"
            } else {
                "${tomlFile.name} [libraries] $alias"
            }
            result.add(
                RegisteredMavenDependency(
                    group = lib.group,
                    module = lib.module,
                    version = lib.version,
                    mavenName = mavenName,
                    includeTransitive = true,
                    source = src,
                ),
            )
        }
        return result
    }

    /**
     * 解析 `[libraries]` 中的单行定义（支持 `group + name`、`module` 与字符串简写三种格式）。
     *
     * @param alias 库别名
     * @param expr 等号右侧表达式
     * @param versions 已解析的 `[versions]` 映射表
     * @return 解析成功的 [CatalogLibrary]，无法解析时返回 null
     */
    private fun parseLibraryEntry(
        alias: String,
        expr: String,
        versions: Map<String, String>,
    ): CatalogLibrary? {
        if (expr.startsWith("\"") && expr.endsWith("\"")) {
            val parts = expr.removeSurrounding("\"").split(":")
            if (parts.size >= 2) {
                return CatalogLibrary(
                    alias = alias,
                    group = parts[0].trim(),
                    module = parts[1].trim(),
                    version = parts.getOrNull(2)?.trim()?.takeIf { it.isNotEmpty() },
                )
            }
            return null
        }

        val moduleVal = Regex("module\\s*=\\s*\"([^\"]+)\"").find(expr)?.groupValues?.get(1)
        val group: String
        val module: String
        if (moduleVal != null) {
            val parts = moduleVal.split(":")
            if (parts.size < 2) return null
            group = parts[0].trim()
            module = parts[1].trim()
        } else {
            group = Regex("group\\s*=\\s*\"([^\"]+)\"").find(expr)?.groupValues?.get(1)?.trim() ?: return null
            module = Regex("name\\s*=\\s*\"([^\"]+)\"").find(expr)?.groupValues?.get(1)?.trim() ?: return null
        }

        val refKey = Regex("version\\.ref\\s*=\\s*\"([^\"]+)\"").find(expr)?.groupValues?.get(1)?.trim()
        val directVer = Regex("(?<!\\.)version\\s*=\\s*\"([^\"]+)\"").find(expr)?.groupValues?.get(1)?.trim()
        val version = directVer ?: refKey?.let { versions[it] }

        return CatalogLibrary(alias = alias, group = group, module = module, version = version)
    }

    /**
     * 去除 TOML 行中不在引号内的 `#` 注释部分。
     *
     * @param line 原始单行文本
     * @return 仅保留代码部分的字符串
     */
    private fun stripTomlComment(line: String): String {
        var inQuotes = false
        for (i in line.indices) {
            val c = line[i]
            if (c == '"' && (i == 0 || line[i - 1] != '\\')) {
                inQuotes = !inQuotes
            } else if (c == '#' && !inQuotes) {
                return line.substring(0, i)
            }
        }
        return line
    }

    /**
     * 提取 TOML 行中不在引号内的 `#` 行尾注释文本。
     *
     * @param line 原始单行文本
     * @return 注释文本（不含前导 `#`）；无注释时返回空串
     */
    private fun extractTomlComment(line: String): String {
        var inQuotes = false
        for (i in line.indices) {
            val c = line[i]
            if (c == '"' && (i == 0 || line[i - 1] != '\\')) {
                inQuotes = !inQuotes
            } else if (c == '#' && !inQuotes) {
                return line.substring(i + 1)
            }
        }
        return ""
    }

    /**
     * 提取 TOML 字符串数组（如 `["xpopup", "easywindow"]`）中的所有引号内条目。
     *
     * @param arrayText 数组文本片段
     * @return 提取出的非空别名列表
     */
    private fun extractQuotedStrings(arrayText: String): List<String> {
        return Regex("\"([^\"]+)\"").findAll(arrayText)
            .map { it.groupValues[1].trim() }
            .filter { it.isNotEmpty() }
            .toList()
    }
}
