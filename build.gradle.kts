import java.nio.charset.StandardCharsets
import java.util.Properties

plugins {
    `java-gradle-plugin`
    `maven-publish`
    id("org.jetbrains.kotlin.jvm") version "2.2.0"
    id("com.gradle.plugin-publish") version "1.3.1"
}

group = providers.gradleProperty("plugin.group").get()
version = providers.gradleProperty("plugin.version").get()

java {
    sourceCompatibility = JavaVersion.VERSION_11
    targetCompatibility = JavaVersion.VERSION_11
}

tasks.withType<org.jetbrains.kotlin.gradle.tasks.KotlinCompile>().configureEach {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_11)
        // 对齐 Gradle 8.x 内置 Kotlin 2.0 二进制兼容级别，避免低版本 Gradle 宿主消费插件时元数据不兼容
        apiVersion.set(org.jetbrains.kotlin.gradle.dsl.KotlinVersion.KOTLIN_2_0)
        languageVersion.set(org.jetbrains.kotlin.gradle.dsl.KotlinVersion.KOTLIN_2_0)
    }
}

dependencies {
    testImplementation("junit:junit:4.13.2")
}

// 从本机 local.properties 读取私有发布地址、私服账号密码以及 Gradle Plugin Portal 发布密钥（不提交 Git）
val localProps = Properties().apply {
    val file = rootProject.file("local.properties")
    if (file.isFile) {
        file.bufferedReader(StandardCharsets.UTF_8).use { load(it) }
    }
}

// 自动将 local.properties 中的 Gradle Plugin Portal Key/Secret 注入系统属性，供 publishPlugins 任务使用
localProps.getProperty("gradle.publish.key")?.trim()?.takeIf { it.isNotEmpty() }?.let {
    System.setProperty("gradle.publish.key", it)
}
localProps.getProperty("gradle.publish.secret")?.trim()?.takeIf { it.isNotEmpty() }?.let {
    System.setProperty("gradle.publish.secret", it)
}

gradlePlugin {
    website.set("https://github.com/DocHuangys/gradle-maven-sync-plugin")
    vcsUrl.set("https://github.com/DocHuangys/gradle-maven-sync-plugin.git")

    plugins {
        register("mavenSettings") {
            id = "io.github.dochuangys.maven-settings"
            implementationClass = "io.github.dochuangys.mavensync.MavenSettingsPlugin"
            displayName = "Private Maven Settings Plugin"
            description = "Auto-detects private Maven repository availability with fast TCP probing and falls back to public repositories seamlessly."
            tags.set(listOf("maven", "settings", "mirror", "offline", "repository"))
        }
        register("mavenSync") {
            id = "io.github.dochuangys.maven-sync"
            implementationClass = "io.github.dochuangys.mavensync.MavenSyncPlugin"
            displayName = "Private Maven Dependency Sync Plugin"
            description = "Syncs selected dependencies (via libs.versions.toml bundles or dependency DSL), build plugins, and Gradle distributions to private Maven2 repositories."
            tags.set(listOf("maven", "sync", "publish", "dependencies", "version-catalog"))
        }
    }
}

publishing {
    repositories {
        val isSnapshot = version.toString().endsWith("-SNAPSHOT", ignoreCase = true)
        val repoUrl = if (isSnapshot) {
            localProps.getProperty("publish.snapshotUrl")?.trim().orEmpty()
        } else {
            localProps.getProperty("publish.releaseUrl")?.trim().orEmpty()
        }
        if (repoUrl.isNotEmpty()) {
            maven {
                name = "PrivateMaven"
                url = uri(repoUrl)
                isAllowInsecureProtocol = repoUrl.startsWith("http://")
                credentials {
                    username = localProps.getProperty("publish.username")?.trim().orEmpty()
                    password = localProps.getProperty("publish.password")?.trim().orEmpty()
                }
            }
        }
    }
}
