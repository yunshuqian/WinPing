import org.jetbrains.kotlin.gradle.tasks.KotlinCompile

plugins {
    kotlin("jvm")
    id("org.jetbrains.compose")
    id("org.jetbrains.kotlin.plugin.compose")
}

dependencies {
    implementation(project(":core"))

    // UI 一律用 Compose Desktop Material 3 + Material Icons，不手写样式（见 ARCHITECTURE.md §9）
    implementation(compose.desktop.currentOs)
    implementation(compose.material3)
    implementation(compose.materialIconsExtended)
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-swing:1.8.1")

    // 桌面端唯一引入的非 UI 第三方库：WebSocket 服务端。不自己手写 RFC6455。
    implementation("org.java-websocket:Java-WebSocket:1.5.7")

    testImplementation(kotlin("test"))
}

tasks.withType<KotlinCompile>().configureEach {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

// 必须与 Kotlin 的 jvmTarget 对齐，否则 Gradle 会以
// "Inconsistent JVM-target compatibility" 拒绝编译。
tasks.withType<JavaCompile>().configureEach {
    sourceCompatibility = "17"
    targetCompatibility = "17"
}

compose.desktop {
    application {
        mainClass = "io.winping.desktop.MainKt"

        // 只编 C1（不跑 C2），省掉启动期的 JIT 编译开销；
        // 这是个 IO/UI 型小程序，峰值算力用不上，冷启动更值钱。
        jvmArgs += listOf("-XX:TieredStopAtLevel=1")

        nativeDistributions {
            packageName = "WinPing"
            packageVersion = "0.1.0"
            description = "手机验证码自动同步到电脑剪贴板（局域网直连，无云端）"
            vendor = "WinPing"
            copyright = "© WinPing"

            // 只产免安装 app image（createDistributable），不出 msi/deb/dmg。

            // 用 jlink 裁到真正用到的模块，而不是整包 JDK。
            // 注意 java.se 是聚合模块，一旦被拉进来会把整套 JDK 带进来，所以不列它。
            modules(
                "java.desktop", // AWT/Swing：Compose Desktop 的宿主
                "java.datatransfer", // 剪贴板：ClipboardSink 的落点
                "java.logging", // java.util.logging：Java-WebSocket 用它发日志
                "java.instrument", // 运行时建议
                "jdk.unsupported", // sun.misc.Unsafe：反射/序列化路径
            )
        }
    }
}
