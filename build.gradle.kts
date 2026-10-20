plugins {
    // 版本一律取自 gradle/libs.versions.toml，这里只声明「用哪些插件」。
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.android.library) apply false
    alias(libs.plugins.kotlin.android) apply false
    alias(libs.plugins.kotlin.multiplatform) apply false
    alias(libs.plugins.kotlin.jvm) apply false
    alias(libs.plugins.kotlin.serialization) apply false
    alias(libs.plugins.kotlin.compose) apply false
    alias(libs.plugins.compose) apply false
    alias(libs.plugins.ktlint) apply false
}

// 代码风格固化：三个模块统一跑 ktlint，规则见 .editorconfig
subprojects {
    apply(plugin = "org.jlleitschuh.gradle.ktlint")
}
