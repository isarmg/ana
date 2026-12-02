# iOS：安装、构建与排障

ana 支持 iOS 27.0 及以上的设备。使用 Mac 从源码构建。

安装后按[第一次备份](../getting-started.md)登录和验证。两端共享的备份设置、任务操作和数据维护分别见[配置](../configuration.md)、[日常使用](../usage.md)及[维护应用数据](../operations.md)。

## 安装、更新与卸载

### 安装发行包

在 [GitHub Releases](https://github.com/isarmg/ana/releases) 下载 `ana-ios-1.0.10-unsigned.ipa` 与同版 `SHA256SUMS`。IPA 未签名。先计算 SHA-256，与同版 `SHA256SUMS` 对应行核对：

```sh
shasum -a 256 ./ana-ios-1.0.10-unsigned.ipa
```

使用自己的有效 Apple 签名身份和适用于目标设备的 provisioning 完成签名，再通过 Xcode、Apple Configurator 或已有受管理部署流程安装。仓库提供未签名包，具体证书与设备准入由所选 Apple 部署方式决定。

### 从源码安装到设备

在有稳定版 Xcode 27.0、iOS 27.0 SDK、XcodeGen `2.46.0` 和 Rust `1.100.0` 的 Mac 上，按[本页构建步骤](#从源码构建)生成工程。选择 `Ana` target 的 Signing & Capabilities，设置自己的 Team，连接并信任设备，按提示启用 Developer Mode 后运行。

登录时会将设备会话保存到 Keychain。设备及模拟器测试均保留适用的签名和 entitlement；禁用签名可能导致 `-34018`，此时先修复签名，再处理登录。

### 更新与删除

使用同应用标识、兼容签名和 entitlement 的新版覆盖安装，检查原队列、登录状态和新上传。删除前先处理待传任务并退出。

“设置 → 通用 → iPhone 储存空间 → ana → 删除 App”删除应用与私有传输数据；“卸载 App/Offload”保留文稿与数据。系统照片及服务端备份保留。Keychain 项可能继续存在，删除应用不等于撤销远端 Token；退役时另行处理设备授权。

## 从源码构建

准备 Rust `1.100.0`，先在仓库根目录运行[公共检查](../development.md#rust-和公共检查)，再执行以下命令。

在 Mac 上准备稳定版 Xcode 27.0（build `27A266a`）、iOS 27.0 SDK、iOS 27.0 模拟器运行时和 XcodeGen `2.46.0`。下列步骤生成 arm64 实机和模拟器原生库。CI 使用 `xcode-27` 镜像并明确选择 `/Applications/Xcode_27.app/Contents/Developer`，避免使用同时安装的 beta Xcode：

```sh
bash scripts/ios/verify-ios-toolchain.sh
rustup target add aarch64-apple-ios aarch64-apple-ios-sim
./scripts/build-ios-rust.sh
(cd clients/ios && xcodegen generate)
xcrun simctl list devices available
```

脚本生成 `AnaRust.xcframework`，并从仓库根目录的 `VERSION` 生成 Xcode 版本设置。从列表选择 iOS 27.0 arm64 模拟器的 UUID，将占位值替换后运行 `AnaTests`：

```sh
simulator_udid="REPLACE_WITH_AVAILABLE_IOS27_SIMULATOR_UUID"
xcodebuild -project clients/ios/Ana.xcodeproj -scheme Ana -sdk iphonesimulator \
  -destination "id=$simulator_udid" -only-testing:AnaTests -parallel-testing-enabled NO test
```

模拟器使用工程配置的本地临时签名，无需 Apple Developer 证书。保留签名以验证登录与 Keychain；禁用签名可能造成凭据保存失败。

图库与首次启动的 `AnaUITests` 还需要合成素材和单独的照片权限准备，完整步骤见 [iOS 模拟器构建任务](../../.github/workflows/build.yml)。

专项检查：

```sh
bash scripts/tests/test-ios-system-directory.sh
python3 scripts/tests/test-package-ios-ipa.py
```

真机安装时用 `open clients/ios/Ana.xcodeproj` 打开工程，在 Xcode 选择自己的 Team 和设备，见[实机安装步骤](#从源码安装到设备)。工程配置来自 `clients/ios/project.yml`。

## 平台排障

- IPA 无法安装：核对 iOS 版本、签名、目标设备 provisioning 和 entitlement。
- Keychain `-34018`：修复签名与 entitlement 后重新登录，确认设备会话可以保存。
- 后台备份：iOS 决定后台调度时机。前台重新打开后确认队列继续；不要将模拟器结果当作真机后台验收。

### 日志

通过 Xcode 的 Devices and Simulators 查看设备崩溃信息，或在 macOS Console 中选择设备并筛选应用。前台重新打开应用，可检查系统暂停后队列是否继续。

登录、上传、重试和数据保留问题统一见[排查问题](../troubleshooting.md)。发布前按[发布验证](../development.md#发布验证)核对版本和实际设备结果。

[选择其他平台](../README.md#选择平台)
