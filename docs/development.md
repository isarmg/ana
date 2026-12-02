# 构建与测试

在仓库根目录执行下列命令。Rust 固定 `1.100.0`；按目标选择 [Android](platforms/android.md#从源码构建)或 [iOS](platforms/ios.md#从源码构建)工具链。Rust 工作区包含协议类型（`ana-protocol`）、媒体分块与校验（`ana-crypto`）、移动业务核心（`ana-core`）和原生接口（`ana-mobile`）。

## Rust 和公共检查

在 Linux 或 macOS 的 Bash 中运行，需要 Python 3 和 C 编译器。Rust 核心不支持 Windows 宿主目标；Windows 构建 Android 时按平台指南交叉编译。

```sh
./scripts/checks/check-mobile-contract.sh
./scripts/checks/check-workflow-supply-chain.sh
cargo fmt --all -- --check
cargo check --workspace --locked
cargo clippy --workspace --all-targets --all-features --locked -- -D warnings
cargo test --workspace --locked
bash scripts/tests/test-mobile-ffi-c.sh
```

合同检查覆盖 Rust/Kotlin/Swift、生成的 C 头、状态身份与 DTO。C 测试实际加载宿主动态库；原生设备测试按后续章节执行。

## Android

Android 的工具链、构建、设备安装和原生测试见 [Android 指南](platforms/android.md#从源码构建)。

`LocalGallerySelectionTest` 在 JVM 上执行页面实际使用的 Kotlin 选择状态；可用 `gradle -p clients/android testDebugUnitTest --tests org.sarmg.ana.LocalGallerySelectionTest` 单独运行。测试控制挂起的详情读取，检查批量完成后的实际选中集合，以及取消、重新进入、单选意图、筛选变化和协程取消后的迟到结果。


## iOS

iOS 的工具链、构建、设备安装和原生测试见 [iOS 指南](platforms/ios.md#从源码构建)。

`LocalGallerySelectionTests` 属于现有 `AnaTests`，在 iOS 模拟器执行页面实际使用的 Swift 选择状态，覆盖与 Android 相同的批量完成及迟到结果边界。它验证最终状态，不将 Swift 源码条件翻译成 Python；PhotoKit、MediaStore 和手势行为仍由各平台设备/UI 测试验证。


## 发布验证

完整移动端 CI 以 GitHub Actions 从创建运行到完成的时间计算，目标为 20 分钟以内。Android 在并行任务中跑完 API 30、36 和 37 的完整设备测试。iOS 并行运行状态隔离、图库和导航界面测试，汇总任务要求每组通过。

先让待发布提交在分支上完成 `Build and test`，再创建对应标签。在干净且已取得对应标签的发行 checkout 执行 `./scripts/release/verify-release-version.sh v1.0.0`。发布工作流以标签触发时的固定 SHA 检出源码，将解引用后的 commit SHA 交给 `check-release-ci.py`，要求该提交最新的分支 CI 运行及 Rust、Android、iOS 模拟器、iOS 实机编译与 iOS 汇总任务全部成功；PR、其他提交、跳过、取消和后续失败均不能借用旧的成功记录。检查只读取现有 CI 结果，不重复调度整套移动测试。CI 未完成或失败时先处理对应运行，再重跑发布验证。

正式工作流生成签名 Android APK、未签名 iOS IPA 和 `SHA256SUMS`。核对同一提交的主 CI、发布工作流及下载资产，再记录设备验收结果。

发布任务从当前干净提交导出仓库内的 `tools/release-support/`。`build-tools-source.json` 记录导入时的代码来源。物料工具按实际 Cargo 目标与 feature、静态 SQLite 原始输入、Android `releaseRuntimeClasspath` 解析图及最终 DEX 和原生库生成 SBOM。iOS 记录最终应用可执行文件。

最终交付目录附带 SBOM、`share/package.json` 和 `share/package.sha256`，发行校验使用 SHA-256。Android 固定平台签名身份保持原有流程；iOS 未签名包仍须按平台部署要求完成签名后安装。

图库、视频、取消和权限变化的详细设备场景见[实现与验收](manual-backup-implementation.md#设备验收)。模拟器结果与真机后台调度、触控和解码兼容性分别记录。
