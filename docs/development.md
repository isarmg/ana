# 构建、测试与发行

## 源码和工具链

Rust 工作区固定使用 1.100.0。`client-core` 管理 SQLite、备份队列和图库，`crypto` 负责分块与校验，`mobile-ffi` 提供 C 和 JNI 接口。`crates/protocol` 的线上结构与 [ana-server](https://github.com/isarmg/ana-server)同步。原生应用管理平台权限、媒体、界面、调度和凭据。

按 [Android](platforms/android.md#从源码构建)或 [iOS](platforms/ios.md#从源码构建)安装工具并构建。Rust 宿主检查在 Linux 或 macOS 的 Bash 中执行，需要 Python 3 和 C 编译器。Windows 进行 Android 目标交叉构建。

~~~sh
./scripts/checks/check-mobile-contract.sh
./scripts/checks/check-workflow-supply-chain.sh
cargo fmt --all -- --check
cargo check --workspace --locked
cargo clippy --workspace --all-targets --all-features --locked -- -D warnings
cargo test --workspace --locked
bash scripts/tests/test-mobile-ffi-c.sh
~~~

JNI 边界使用安装了 JDK 的宿主执行 `bash scripts/tests/test-mobile-ffi-jni.sh`。 [核心支撑来源](../crates/client-core/src/platform/ORIGIN.md) · [FFI 来源](../crates/mobile-ffi/src/support/ORIGIN.md) · [发行工具来源](../tools/release-support/ORIGIN.md)

## 验收

改动图库时覆盖筛选、连续滚动、权限变化、取消和过期请求。改动上传时覆盖重复入队、共享批次取消、断点续传、分块丢失和回执。验收播放、照片保存和后台任务时使用对应系统与设备。

CI 并行运行 Android API 30、36、37 的设备测试及 iOS 状态、图库和导航测试。iOS 同时验证真机构建。CI 耗时按运行创建到完成计算，目标为 20 分钟以内。签名安装、实机后台和系统媒体权限需在目标设备核验。

## 发布验证

软件版本取自 `VERSION`，持久化状态和 ABI 另行校验。更新发行说明并让同一提交的 `Build and test` 在分支上通过，再创建带注释的版本标签。在干净 checkout 中运行 `./scripts/release/verify-release-version.sh v1.0.0`，将示例换为实际标签。正式工作流校验该提交的最新分支 CI，成功后构建并发布。

公开附件包括[签名 ARM64 APK](android-signing.md)、未签名 IPA、依赖清单和 `SHA256SUMS`。清单绑定源码提交、运行时依赖和最终载荷。核对实际下载文件的摘要，按平台指南安装。
