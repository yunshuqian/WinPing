import org.jetbrains.kotlin.gradle.tasks.KotlinCompile

plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.compose)
    alias(libs.plugins.kotlin.compose)
}

dependencies {
    implementation(project(":core"))

    // UI 一律用 Compose Desktop Material 3 + Material Icons，不手写样式（见 ARCHITECTURE.md §9）
    implementation(compose.desktop.currentOs)
    implementation(compose.material3)
    // 刻意不用 materialIconsExtended：那是个 36 MB 的图标全集 jar，桌面端没有 R8 可裁，
    // 会整包顶着体积（进度 10-20 §七 / §九#7）。全窗口只用 material-icons-core
    // （随 material3 带入）里已有的那几个图标。
    implementation(libs.kotlinx.coroutines.swing)

    // 桌面端唯一引入的非 UI 第三方库：WebSocket 服务端。不自己手写 RFC6455。
    implementation(libs.java.websocket)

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

        // 压小堆 + 串行 GC + 少编译线程：JVM 默认按大机器给 8G 堆上限并拉起一票 G1 线程。
        // 只编 C1 不跑 C2，省启动期 JIT；IO/UI 小程序的峰值算力用不上。
        jvmArgs += listOf(
            "-XX:TieredStopAtLevel=1",
            "-Xms16m",
            "-Xmx128m",
            "-XX:+UseSerialGC",
            "-XX:MinHeapFreeRatio=10",
            "-XX:MaxHeapFreeRatio=30",
            "-XX:MaxMetaspaceSize=128m",
            "-XX:CICompilerCount=2",
        )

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
                // java.desktop：AWT/Swing，Compose Desktop 的宿主
                "java.desktop",
                // java.datatransfer：剪贴板，ClipboardSink 的落点
                "java.datatransfer",
                // java.logging：java.util.logging，Java-WebSocket 用它发日志
                "java.logging",
                // java.instrument：运行时建议
                "java.instrument",
                // jdk.unsupported：sun.misc.Unsafe，反射/序列化路径
                "jdk.unsupported",
            )
        }
    }
}
