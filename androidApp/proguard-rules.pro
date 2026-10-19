# R8 规则（release 构建）
#
# 只保留"反射/静态查找拿到的名字"这一类东西，其余交给 R8 自己裁。
# 组件类（MainActivity / SyncService）由 AGP 依 AndroidManifest 自动保留，不在这里重复。

# kotlinx.serialization：序列化器由 @Serializable 编译期生成，再靠
# Companion.serializer() / $$serializer 静态查回来；被混淆或裁掉就反序列化失败。
-keepattributes *Annotation*, InnerClasses
-dontnote kotlinx.serialization.**

-keepclassmembers class io.winping.** {
    *** Companion;
}

-keepclasseswithmembers class io.winping.** {
    kotlinx.serialization.KSerializer serializer(...);
}

-keep class io.winping.**$$serializer { *; }
