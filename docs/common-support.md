# 客户端支撑模块

Ana 核心把受保护的文件访问和 SQLite 工作线程机制编译进 `crates/client-core`。原生 C ABI 和 JNI 支撑位于 `crates/mobile-ffi`。根 `Cargo.lock` 固定注册表依赖版本。 [客户端核心来源](../crates/client-core/src/platform/ORIGIN.md) · [原生接口来源](../crates/mobile-ffi/src/support/ORIGIN.md)

Android 通过 JNI 访问原生备份核心，iOS 通过 C ABI 调用。修改接口时同步检查 Kotlin、Swift 和 C 头文件。运行 `python3 scripts/check-mobile-header.py` 核对 C 声明，运行 `bash scripts/tests/test-mobile-ffi-c.sh` 和 `bash scripts/tests/test-mobile-ffi-jni.sh` 验证实际调用。
