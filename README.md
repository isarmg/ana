# ana

ana 将 Android 和 iOS 上获准访问的照片和视频备份到自建 [ana-server](https://github.com/isarmg/ana-server)。应用提供本地与云端图库、手动与自动备份、传输队列和原件下载。

Android 支持 Android 11（API 30）及以上的 ARM64 设备。iOS 支持 iOS 27.0 及以上，发行 IPA 需签名后安装。

1. 从 [GitHub Releases](https://github.com/isarmg/ana/releases) 下载对应安装包和同版的 SHA-256 清单。安装和覆盖更新见 [Android](docs/platforms/android.md) 与 [iOS](docs/platforms/ios.md)。
2. 请管理员创建备份账号。用服务器根地址、邮箱和密码登录，在系统提示中授权照片和视频访问。
3. 手动备份少量媒体，在“传输”和“云端”确认结果，再按需要启用自动备份。 [使用与排障](docs/usage.md)

开发环境、测试和发布流程见 [开发指南](docs/development.md)。项目采用 [Apache License 2.0](LICENSE)。
