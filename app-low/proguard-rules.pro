# 妳好AI R8 全模式混淆规则：类/方法/字段名混淆、优化、去调试信息。
# 宁可保守：Manifest 组件保留类名（已去业务化命名 A / P），其余全混淆。

# Manifest 组件（Activity / ContentProvider 类名必须与 Manifest 一致）
-keep class com.nihao.ai.A { *; }
-keep class com.nihao.ai.P { *; }
-keep class com.nihao.ai.ControlService { *; }

# 去调试信息与源文件名
-renamesourcefileattribute ""
-keepattributes Exceptions,InnerClasses,EnclosingMethod,Signature,*Annotation*

# 优化与访问修饰放宽（配合混淆）
-allowaccessmodification
-repackageclasses ''
-overloadaggressively
-mergeinterfacesaggressively

# org.json / AGSL RuntimeShader 均为 Android 框架 API，无反射需求，不需额外 keep。
# AGSL shader 是字符串常量，R8 不会改动字符串内容。

-dontwarn **

# Turnstile JS 桥：@JavascriptInterface 方法名必须保留，否则网页回调不到应用
-keepclassmembers class * {
    @android.webkit.JavascriptInterface <methods>;
}
