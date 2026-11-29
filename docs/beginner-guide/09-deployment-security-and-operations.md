# 客户端发行

正式发行从干净的精确版本标签构建，标签必须与根 `VERSION` 和 Cargo 工作区版本一致。Android 和 iOS 构建都从 `VERSION` 读取应用版本。移动持久状态和 ABI 身份分别检查。

Android 生成最低 Android 11/API 30、同签名、仅 arm64-v8a 的正式 APK。iOS 生成最低 iOS 27.0 的未签名 IPA，由安装者按自己的 Apple 部署方式签名。使用当前稳定 SDK 构建。Android CI 验证 API 30、36 和 37。发布后核对同一源码的主 CI、Release 工作流和下载资产。

- [构建和发布验证](../development.md#发布验证)
- [Android 签名材料与证书核验](../android-signing.md)
- [安装、更新和卸载](../platform-setup.md)
- [队列与凭据维护](../operations.md)

服务端的反向代理、systemd、数据库和存储管理使用 [ana-server 文档](https://github.com/isarmg/ana-server/tree/main/docs)。
