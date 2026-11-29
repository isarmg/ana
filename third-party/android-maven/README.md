# Ana 的 Android 应用依赖

这里保存 `releaseCompileClasspath` 和 `releaseRuntimeClasspath` 实际选中的 AAR、JAR 和 Maven 元数据。`google/` 对应 Google Maven，`central/` 对应 Maven Central。目录和文件名沿用发布地址，`.module` 和 `.pom` 保留上游原始字节。

`LICENSES.json` 按发布文件记录上游地址、SHA-256 和对应的许可证或随包声明，原文保存在 `licenses/`。原始 AAR 和 JAR 内的声明也随文件保留。`VENDOR.sha256` 覆盖全部打包文件及许可证索引。

Gradle 优先从这两个本地仓库解析应用发布依赖。构建主机仍需提供 Gradle、JDK、Android SDK 和 NDK，并提前解析构建插件、编译器及测试工具，才能在断网时使用它们。发布清单继续对照上游仓库核对实际选中的依赖字节和许可证。

在仓库根目录运行以下命令，可检查发布运行时确实使用仓库内的文件。

```sh
runtime_export="$(mktemp -d)/ana-runtime.json"
gradle --offline -p clients/android -I "$PWD/scripts/export-android-runtime.gradle" \
  "-PanaRuntimeExport=$runtime_export" :app:exportAnaRuntimeInventory
python3 scripts/check-android-runtime-inventory.py --local-only --export "$runtime_export"
```

更新依赖时，应根据两项发布配置重新选择文件，保留 Maven 发布文件名和原始元数据。同步更新 `LICENSES.json`、许可证文本和 `VENDOR.sha256` 后，先验证本地解析，再去掉 `--local-only` 核对上游来源。
