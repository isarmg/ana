# 项目和模块

ana 将获准访问的手机媒体备份到自己的 ana-server 服务端。原生层负责照片权限、界面、安全存储和后台调度，Rust 核心负责持久队列、内容校验和业务状态。

## 阅读顺序

1. `Cargo.toml` 与各 crate 清单：理解依赖方向。
2. `crates/client-core/src/lib.rs` 查看核心入口，再从 `queue.rs` 与 `gallery.rs` 跟踪队列和图库。
3. `crates/crypto/src/lib.rs`：理解分块和哈希。
4. `crates/mobile-ffi/src/c_api.rs` 和 `android.rs` 分别实现 C ABI 与 JNI 桥。
5. Android 的 `backup/BackupWorker.kt` 和 iOS 的 `Backup/BackupCoordinator.swift` 展示宿主如何调用原生核心。

## 源码布局

| 范围 | 目录 |
| --- | --- |
| Android | `clients/android/app/src/main/java/org/sarmg/ana/` 下的 `app`、`account`、`backup`、`gallery`、`media`、`network`、`platform`、`transfers` 和 `ui` |
| iOS | `clients/ios/Ana/` 下的 `App`、`Backup`、`Gallery`、`Transfers`、`Native` 和 `Support` |
| Rust | `client-core` 管理协议校验、SQLite 队列、暂存分块和图库缓存，`mobile-ffi` 连接 Kotlin 与 Swift |
| 工具 | `scripts/` 按平台、检查、发版和测试任务归类 |

手机的队列、prepared 分块与安全凭据是本地状态；已上传媒体和服务端元数据由 ana-server 管理。TLS 保护网络传输，服务端保存原始媒体字节，服务器管理员能够读取它们。

下一步：[构建开发版本](02-environment-and-first-run.md)。状态身份详见[协议参考](../reference/protocol-and-state.md)。
