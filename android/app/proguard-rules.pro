# ===== 精简版 keep 规则 =====
# XMS 穿戴 SDK 已在 aar 内自带 proguard.txt（com.xiaomi.xms.wearable 相关全部保留），此处不重复。

# kotlinx.serialization：保留生成的 serializer 与 Companion，否则 @Serializable 的类序列化时会抛 SerializationException
-keepclassmembers @kotlinx.serialization.Serializable class ** {
    *** Companion;
    *** serializer(...);
}
-keepclasseswithmembers class ** {
    kotlinx.serialization.KSerializer serializer(...);
}

# 无障碍服务靠系统按 manifest 绑定，R8 自动保留；这里只保住类名，方便 diag 日志和堆栈对照
-keepnames class com.techbao.controlphone.**

# 手环消息是反射式 JSON，字段名不能改
-keepclassmembers class com.techbao.controlphone.ProtocolKt$* { *; }

-dontwarn kotlinx.serialization.**
-dontwarn org.jetbrains.annotations.**
-dontwarn com.xiaomi.**
