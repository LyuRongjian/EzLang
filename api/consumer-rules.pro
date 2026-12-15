# 接口模块的类是跨进程 binder 代理，不能被混淆改名。
-keep class com.langtou.api.** { *; }
