import org.jetbrains.kotlin.gradle.tasks.KotlinCompile

plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.serialization)
}

kotlin {
    // Android 与 JVM 两个目标都从 commonMain 取同一份领域代码。
    androidTarget()
    jvm()

    sourceSets {
        commonMain.dependencies {
            implementation(libs.kotlinx.coroutines.core)
            // implementation 而非 api：Envelope / Frame / Beacon 的 encode/decode 都在
            // core 内部完成，消费方只调这几个入口，不需要拿到序列化器。
            implementation(libs.kotlinx.serialization.json)
        }
        commonTest.dependencies {
            implementation(kotlin("test"))
            implementation(libs.kotlinx.coroutines.test)
        }

        // androidMain 与 jvmMain 都是 JVM，共享一份实现 —— 同一段 I/O 胶水不写两遍。
        // 注意必须用 getByName 拿 KotlinSourceSet 本体：commonMain 这个委托属性给的是
        // NamedDomainObjectProvider，类型对不上 dependsOn。
        val shared = getByName("commonMain")
        val jvmCommonMain = create("jvmCommonMain").apply { dependsOn(shared) }
        getByName("androidMain").dependsOn(jvmCommonMain)
        getByName("jvmMain").dependsOn(jvmCommonMain)
    }
}

// 统一 JVM 目标版本；用 task 配置而不是 target DSL，跨 Kotlin/AGP 版本更稳。
tasks.withType<KotlinCompile>().configureEach {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

tasks.withType<JavaCompile>().configureEach {
    sourceCompatibility = "17"
    targetCompatibility = "17"
}

android {
    namespace = "io.winping.core"
    compileSdk = 36
    // 本机只装了 build-tools 35.0.0，显式指定，避免 AGP 去下载 34.0.0
    buildToolsVersion = libs.versions.buildTools.get()

    defaultConfig {
        minSdk = 26
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}
