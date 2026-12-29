# 构建与许可

工厂控制器的原创代码采用 [MIT 许可证](LICENSE)，Copyright (c) 2026 Oldmanspider。Gradle Wrapper、第三方依赖和第三方资源保留各自许可。分发本项目代码或其实质部分时请保留版权和许可声明。

使用 JDK 21、Minecraft 1.21.1 和 Create 6.0.10。编译完整源码工程时，需要自行提供 Deployer 1.4.0 和 Extra Gauges 2.5.0 的 API，不能把依赖模组打包进控制器。

```bat
gradlew.bat checkLayouts checkNativePackaging sourceZip -PdeployerJar="D:/deps/deployer-1.4.0.jar" -PextraGaugeJar="D:/deps/extra-gauges-2.5.0.jar"
```

请将示例路径替换成本机路径。可额外传入 `-PimproveJar` 和 `-PfluidGaugeJar` 进行混装测试。提交前请排除游戏目录、个人存档、构建缓存、凭据及第三方模组文件。
