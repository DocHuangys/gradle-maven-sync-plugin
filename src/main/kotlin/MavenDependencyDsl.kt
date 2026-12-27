import io.github.dochuangys.mavensync.MavenSyncRegistry
import io.github.dochuangys.mavensync.RegisteredMavenDependency
import org.gradle.api.Action
import org.gradle.api.artifacts.Dependency
import org.gradle.api.artifacts.ExternalModuleDependency
import org.gradle.api.artifacts.MinimalExternalModuleDependency
import org.gradle.api.artifacts.dsl.DependencyHandler
import org.gradle.api.provider.Provider

/**
 * 内部通用入口：向指定 Gradle 配置添加外部依赖，并将 mavenName 推送路由登记至 [MavenSyncRegistry]。
 *
 * 说明：本文件刻意置于根包（无 package 声明），以便所有子模块的 build.gradle.kts
 * 无需额外 import 即可直接书写 `implementation(libs.xxx, mavenName = "maven-github")`。
 *
 * @param configurationName Gradle 配置名（如 implementation、api、debugImplementation 等）
 * @param dependencyNotation Version Catalog 依赖 Provider
 * @param mavenName 目标私有 Maven 逻辑仓库名（需在 gradle/maven-upload.properties 中配置 repo.<mavenName>）
 * @param includeTransitive 是否连同传递依赖一并推送（默认 true，且传递依赖默认跟随当前 mavenName）
 * @param dependencyConfiguration 可选的依赖配置闭包（如 exclude 排除子依赖）
 * @return 添加后的依赖对象
 */
fun DependencyHandler.mavenSyncDependency(
    configurationName: String,
    dependencyNotation: Provider<MinimalExternalModuleDependency>,
    mavenName: String,
    includeTransitive: Boolean = true,
    dependencyConfiguration: (ExternalModuleDependency.() -> Unit)? = null,
): Dependency? {
    val resolved = dependencyNotation.get()
    val group = resolved.module.group
    val module = resolved.module.name
    val version = resolved.versionConstraint.requiredVersion
        .ifBlank { resolved.versionConstraint.strictVersion }
        .ifBlank { resolved.versionConstraint.preferredVersion }
        .ifBlank { null }

    if (mavenName.isNotBlank()) {
        MavenSyncRegistry.register(
            RegisteredMavenDependency(
                group = group,
                module = module,
                version = version,
                mavenName = mavenName.trim(),
                includeTransitive = includeTransitive,
                source = "build.gradle.kts ($configurationName)",
            ),
        )
    }

    return if (dependencyConfiguration != null) {
        addProvider(configurationName, dependencyNotation, Action<ExternalModuleDependency> { dep ->
            dependencyConfiguration.invoke(dep)
        })
        null
    } else {
        add(configurationName, dependencyNotation)
    }
}

/**
 * 内部通用入口（字符串坐标重载）：向指定 Gradle 配置添加外部依赖并登记 mavenName 推送路由。
 *
 * @param configurationName Gradle 配置名（如 implementation、api、debugImplementation 等）
 * @param dependencyNotation 字符串坐标（格式："group:artifact:version" 或 "group:artifact"）
 * @param mavenName 目标私有 Maven 逻辑仓库名（需在 gradle/maven-upload.properties 中配置 repo.<mavenName>）
 * @param includeTransitive 是否连同传递依赖一并推送（默认 true）
 * @param dependencyConfiguration 可选的依赖配置闭包（如 exclude 排除子依赖）
 * @return 添加后的依赖对象
 */
fun DependencyHandler.mavenSyncDependency(
    configurationName: String,
    dependencyNotation: String,
    mavenName: String,
    includeTransitive: Boolean = true,
    dependencyConfiguration: (ExternalModuleDependency.() -> Unit)? = null,
): Dependency? {
    val parts = dependencyNotation.split(":")
    if (parts.size >= 2 && mavenName.isNotBlank()) {
        MavenSyncRegistry.register(
            RegisteredMavenDependency(
                group = parts[0].trim(),
                module = parts[1].trim(),
                version = parts.getOrNull(2)?.trim()?.takeIf { it.isNotEmpty() },
                mavenName = mavenName.trim(),
                includeTransitive = includeTransitive,
                source = "build.gradle.kts ($configurationName)",
            ),
        )
    }

    val created = create(dependencyNotation)
    if (dependencyConfiguration != null && created is ExternalModuleDependency) {
        dependencyConfiguration.invoke(created)
    }
    return add(configurationName, created)
}

/**
 * 添加 implementation 依赖（Version Catalog）并显式指定推送目标私有 Maven 仓库名。
 *
 * @param dependencyNotation Version Catalog 依赖 Provider（如 libs.easywindow）
 * @param mavenName 目标私有 Maven 逻辑仓库名（如 "maven-github"）
 * @param includeTransitive 是否连同传递依赖一并推送，默认 true
 * @param dependencyConfiguration 可选依赖配置闭包
 * @return 添加后的依赖对象
 */
fun DependencyHandler.implementation(
    dependencyNotation: Provider<MinimalExternalModuleDependency>,
    mavenName: String,
    includeTransitive: Boolean = true,
    dependencyConfiguration: (ExternalModuleDependency.() -> Unit)? = null,
): Dependency? = mavenSyncDependency("implementation", dependencyNotation, mavenName, includeTransitive, dependencyConfiguration)

/**
 * 添加 implementation 依赖（字符串坐标）并显式指定推送目标私有 Maven 仓库名。
 *
 * @param dependencyNotation 字符串坐标
 * @param mavenName 目标私有 Maven 逻辑仓库名
 * @param includeTransitive 是否连同传递依赖一并推送，默认 true
 * @param dependencyConfiguration 可选依赖配置闭包
 * @return 添加后的依赖对象
 */
fun DependencyHandler.implementation(
    dependencyNotation: String,
    mavenName: String,
    includeTransitive: Boolean = true,
    dependencyConfiguration: (ExternalModuleDependency.() -> Unit)? = null,
): Dependency? = mavenSyncDependency("implementation", dependencyNotation, mavenName, includeTransitive, dependencyConfiguration)

/**
 * 添加 api 依赖（Version Catalog）并显式指定推送目标私有 Maven 仓库名。
 *
 * @param dependencyNotation Version Catalog 依赖 Provider
 * @param mavenName 目标私有 Maven 逻辑仓库名
 * @param includeTransitive 是否连同传递依赖一并推送，默认 true
 * @param dependencyConfiguration 可选依赖配置闭包
 * @return 添加后的依赖对象
 */
fun DependencyHandler.api(
    dependencyNotation: Provider<MinimalExternalModuleDependency>,
    mavenName: String,
    includeTransitive: Boolean = true,
    dependencyConfiguration: (ExternalModuleDependency.() -> Unit)? = null,
): Dependency? = mavenSyncDependency("api", dependencyNotation, mavenName, includeTransitive, dependencyConfiguration)

/**
 * 添加 api 依赖（字符串坐标）并显式指定推送目标私有 Maven 仓库名。
 *
 * @param dependencyNotation 字符串坐标
 * @param mavenName 目标私有 Maven 逻辑仓库名
 * @param includeTransitive 是否连同传递依赖一并推送，默认 true
 * @param dependencyConfiguration 可选依赖配置闭包
 * @return 添加后的依赖对象
 */
fun DependencyHandler.api(
    dependencyNotation: String,
    mavenName: String,
    includeTransitive: Boolean = true,
    dependencyConfiguration: (ExternalModuleDependency.() -> Unit)? = null,
): Dependency? = mavenSyncDependency("api", dependencyNotation, mavenName, includeTransitive, dependencyConfiguration)

/**
 * 添加 compileOnly 依赖（Version Catalog）并显式指定推送目标私有 Maven 仓库名。
 *
 * @param dependencyNotation Version Catalog 依赖 Provider
 * @param mavenName 目标私有 Maven 逻辑仓库名
 * @param includeTransitive 是否连同传递依赖一并推送，默认 true
 * @param dependencyConfiguration 可选依赖配置闭包
 * @return 添加后的依赖对象
 */
fun DependencyHandler.compileOnly(
    dependencyNotation: Provider<MinimalExternalModuleDependency>,
    mavenName: String,
    includeTransitive: Boolean = true,
    dependencyConfiguration: (ExternalModuleDependency.() -> Unit)? = null,
): Dependency? = mavenSyncDependency("compileOnly", dependencyNotation, mavenName, includeTransitive, dependencyConfiguration)

/**
 * 添加 compileOnly 依赖（字符串坐标）并显式指定推送目标私有 Maven 仓库名。
 *
 * @param dependencyNotation 字符串坐标
 * @param mavenName 目标私有 Maven 逻辑仓库名
 * @param includeTransitive 是否连同传递依赖一并推送，默认 true
 * @param dependencyConfiguration 可选依赖配置闭包
 * @return 添加后的依赖对象
 */
fun DependencyHandler.compileOnly(
    dependencyNotation: String,
    mavenName: String,
    includeTransitive: Boolean = true,
    dependencyConfiguration: (ExternalModuleDependency.() -> Unit)? = null,
): Dependency? = mavenSyncDependency("compileOnly", dependencyNotation, mavenName, includeTransitive, dependencyConfiguration)

/**
 * 添加 runtimeOnly 依赖（Version Catalog）并显式指定推送目标私有 Maven 仓库名。
 *
 * @param dependencyNotation Version Catalog 依赖 Provider
 * @param mavenName 目标私有 Maven 逻辑仓库名
 * @param includeTransitive 是否连同传递依赖一并推送，默认 true
 * @param dependencyConfiguration 可选依赖配置闭包
 * @return 添加后的依赖对象
 */
fun DependencyHandler.runtimeOnly(
    dependencyNotation: Provider<MinimalExternalModuleDependency>,
    mavenName: String,
    includeTransitive: Boolean = true,
    dependencyConfiguration: (ExternalModuleDependency.() -> Unit)? = null,
): Dependency? = mavenSyncDependency("runtimeOnly", dependencyNotation, mavenName, includeTransitive, dependencyConfiguration)

/**
 * 添加 runtimeOnly 依赖（字符串坐标）并显式指定推送目标私有 Maven 仓库名。
 *
 * @param dependencyNotation 字符串坐标
 * @param mavenName 目标私有 Maven 逻辑仓库名
 * @param includeTransitive 是否连同传递依赖一并推送，默认 true
 * @param dependencyConfiguration 可选依赖配置闭包
 * @return 添加后的依赖对象
 */
fun DependencyHandler.runtimeOnly(
    dependencyNotation: String,
    mavenName: String,
    includeTransitive: Boolean = true,
    dependencyConfiguration: (ExternalModuleDependency.() -> Unit)? = null,
): Dependency? = mavenSyncDependency("runtimeOnly", dependencyNotation, mavenName, includeTransitive, dependencyConfiguration)

/**
 * 添加 debugImplementation 依赖（Version Catalog）并显式指定推送目标私有 Maven 仓库名。
 *
 * @param dependencyNotation Version Catalog 依赖 Provider
 * @param mavenName 目标私有 Maven 逻辑仓库名
 * @param includeTransitive 是否连同传递依赖一并推送，默认 true
 * @param dependencyConfiguration 可选依赖配置闭包
 * @return 添加后的依赖对象
 */
fun DependencyHandler.debugImplementation(
    dependencyNotation: Provider<MinimalExternalModuleDependency>,
    mavenName: String,
    includeTransitive: Boolean = true,
    dependencyConfiguration: (ExternalModuleDependency.() -> Unit)? = null,
): Dependency? = mavenSyncDependency("debugImplementation", dependencyNotation, mavenName, includeTransitive, dependencyConfiguration)

/**
 * 添加 debugImplementation 依赖（字符串坐标）并显式指定推送目标私有 Maven 仓库名。
 *
 * @param dependencyNotation 字符串坐标
 * @param mavenName 目标私有 Maven 逻辑仓库名
 * @param includeTransitive 是否连同传递依赖一并推送，默认 true
 * @param dependencyConfiguration 可选依赖配置闭包
 * @return 添加后的依赖对象
 */
fun DependencyHandler.debugImplementation(
    dependencyNotation: String,
    mavenName: String,
    includeTransitive: Boolean = true,
    dependencyConfiguration: (ExternalModuleDependency.() -> Unit)? = null,
): Dependency? = mavenSyncDependency("debugImplementation", dependencyNotation, mavenName, includeTransitive, dependencyConfiguration)

/**
 * 添加 releaseImplementation 依赖（Version Catalog）并显式指定推送目标私有 Maven 仓库名。
 *
 * @param dependencyNotation Version Catalog 依赖 Provider
 * @param mavenName 目标私有 Maven 逻辑仓库名
 * @param includeTransitive 是否连同传递依赖一并推送，默认 true
 * @param dependencyConfiguration 可选依赖配置闭包
 * @return 添加后的依赖对象
 */
fun DependencyHandler.releaseImplementation(
    dependencyNotation: Provider<MinimalExternalModuleDependency>,
    mavenName: String,
    includeTransitive: Boolean = true,
    dependencyConfiguration: (ExternalModuleDependency.() -> Unit)? = null,
): Dependency? = mavenSyncDependency("releaseImplementation", dependencyNotation, mavenName, includeTransitive, dependencyConfiguration)

/**
 * 添加 releaseImplementation 依赖（字符串坐标）并显式指定推送目标私有 Maven 仓库名。
 *
 * @param dependencyNotation 字符串坐标
 * @param mavenName 目标私有 Maven 逻辑仓库名
 * @param includeTransitive 是否连同传递依赖一并推送，默认 true
 * @param dependencyConfiguration 可选依赖配置闭包
 * @return 添加后的依赖对象
 */
fun DependencyHandler.releaseImplementation(
    dependencyNotation: String,
    mavenName: String,
    includeTransitive: Boolean = true,
    dependencyConfiguration: (ExternalModuleDependency.() -> Unit)? = null,
): Dependency? = mavenSyncDependency("releaseImplementation", dependencyNotation, mavenName, includeTransitive, dependencyConfiguration)

/**
 * 添加 testImplementation 依赖（Version Catalog）并显式指定推送目标私有 Maven 仓库名。
 *
 * @param dependencyNotation Version Catalog 依赖 Provider
 * @param mavenName 目标私有 Maven 逻辑仓库名
 * @param includeTransitive 是否连同传递依赖一并推送，默认 true
 * @param dependencyConfiguration 可选依赖配置闭包
 * @return 添加后的依赖对象
 */
fun DependencyHandler.testImplementation(
    dependencyNotation: Provider<MinimalExternalModuleDependency>,
    mavenName: String,
    includeTransitive: Boolean = true,
    dependencyConfiguration: (ExternalModuleDependency.() -> Unit)? = null,
): Dependency? = mavenSyncDependency("testImplementation", dependencyNotation, mavenName, includeTransitive, dependencyConfiguration)

/**
 * 添加 testImplementation 依赖（字符串坐标）并显式指定推送目标私有 Maven 仓库名。
 *
 * @param dependencyNotation 字符串坐标
 * @param mavenName 目标私有 Maven 逻辑仓库名
 * @param includeTransitive 是否连同传递依赖一并推送，默认 true
 * @param dependencyConfiguration 可选依赖配置闭包
 * @return 添加后的依赖对象
 */
fun DependencyHandler.testImplementation(
    dependencyNotation: String,
    mavenName: String,
    includeTransitive: Boolean = true,
    dependencyConfiguration: (ExternalModuleDependency.() -> Unit)? = null,
): Dependency? = mavenSyncDependency("testImplementation", dependencyNotation, mavenName, includeTransitive, dependencyConfiguration)

/**
 * 添加 androidTestImplementation 依赖（Version Catalog）并显式指定推送目标私有 Maven 仓库名。
 *
 * @param dependencyNotation Version Catalog 依赖 Provider
 * @param mavenName 目标私有 Maven 逻辑仓库名
 * @param includeTransitive 是否连同传递依赖一并推送，默认 true
 * @param dependencyConfiguration 可选依赖配置闭包
 * @return 添加后的依赖对象
 */
fun DependencyHandler.androidTestImplementation(
    dependencyNotation: Provider<MinimalExternalModuleDependency>,
    mavenName: String,
    includeTransitive: Boolean = true,
    dependencyConfiguration: (ExternalModuleDependency.() -> Unit)? = null,
): Dependency? = mavenSyncDependency("androidTestImplementation", dependencyNotation, mavenName, includeTransitive, dependencyConfiguration)

/**
 * 添加 androidTestImplementation 依赖（字符串坐标）并显式指定推送目标私有 Maven 仓库名。
 *
 * @param dependencyNotation 字符串坐标
 * @param mavenName 目标私有 Maven 逻辑仓库名
 * @param includeTransitive 是否连同传递依赖一并推送，默认 true
 * @param dependencyConfiguration 可选依赖配置闭包
 * @return 添加后的依赖对象
 */
fun DependencyHandler.androidTestImplementation(
    dependencyNotation: String,
    mavenName: String,
    includeTransitive: Boolean = true,
    dependencyConfiguration: (ExternalModuleDependency.() -> Unit)? = null,
): Dependency? = mavenSyncDependency("androidTestImplementation", dependencyNotation, mavenName, includeTransitive, dependencyConfiguration)

/**
 * 添加 kapt 依赖（Version Catalog）并显式指定推送目标私有 Maven 仓库名。
 *
 * @param dependencyNotation Version Catalog 依赖 Provider
 * @param mavenName 目标私有 Maven 逻辑仓库名
 * @param includeTransitive 是否连同传递依赖一并推送，默认 true
 * @param dependencyConfiguration 可选依赖配置闭包
 * @return 添加后的依赖对象
 */
fun DependencyHandler.kapt(
    dependencyNotation: Provider<MinimalExternalModuleDependency>,
    mavenName: String,
    includeTransitive: Boolean = true,
    dependencyConfiguration: (ExternalModuleDependency.() -> Unit)? = null,
): Dependency? = mavenSyncDependency("kapt", dependencyNotation, mavenName, includeTransitive, dependencyConfiguration)

/**
 * 添加 kapt 依赖（字符串坐标）并显式指定推送目标私有 Maven 仓库名。
 *
 * @param dependencyNotation 字符串坐标
 * @param mavenName 目标私有 Maven 逻辑仓库名
 * @param includeTransitive 是否连同传递依赖一并推送，默认 true
 * @param dependencyConfiguration 可选依赖配置闭包
 * @return 添加后的依赖对象
 */
fun DependencyHandler.kapt(
    dependencyNotation: String,
    mavenName: String,
    includeTransitive: Boolean = true,
    dependencyConfiguration: (ExternalModuleDependency.() -> Unit)? = null,
): Dependency? = mavenSyncDependency("kapt", dependencyNotation, mavenName, includeTransitive, dependencyConfiguration)
