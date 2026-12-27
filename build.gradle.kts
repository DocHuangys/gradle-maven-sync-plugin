import java.util.Properties

plugins {
    `java-gradle-plugin`
    `maven-publish`
    id("org.jetbrains.kotlin.jvm") version "2.2.0"
}

group = providers.gradleProperty("plugin.group").get()
version = providers.gradleProperty("plugin.version").get()

java {
    sourceCompatibility = JavaVersion.VERSION_11
    targetCompatibility = JavaVersion.VERSION_11
    withSourcesJar()
}

tasks.withType<org.jetbrains.kotlin.gradle.tasks.KotlinCompile>().configureEach {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_11)
    }
}

gradlePlugin {
    plugins {
        register("mavenSettings") {
            id = "io.github.dochuangys.maven-settings"
            implementationClass = "io.github.dochuangys.mavensync.MavenSettingsPlugin"
            displayName = "Private Maven Settings Plugin"
            description = "在 settings 阶段自动探测私有 Maven 仓库可达性并置顶为首选源，不可达时无缝回退公网仓库"
        }
        register("mavenSync") {
            id = "io.github.dochuangys.maven-sync"
            implementationClass = "io.github.dochuangys.mavensync.MavenSyncPlugin"
            displayName = "Private Maven Dependency Sync Plugin"
            description = "支持通过 libs.versions.toml [bundles] (sync-*) 或依赖 DSL 参数 mavenName 将依赖及传递依赖分仓同步至私有 Maven 仓库"
        }
    }
}

// 从本机 local.properties 读取发布目标地址与凭证（不提交 Git）
val localProps = Properties().apply {
    val file = rootProject.file("local.properties")
    if (file.isFile) {
        file.inputStream().use { load(it) }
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
