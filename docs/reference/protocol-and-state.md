# 移动协议与状态

| 身份 | 当前值 |
|---|---|
| 软件版本 | 仓库根目录的 VERSION |
| 移动状态版本与修订 | 1.0.0，revision 1 |
| SQLite 结构修订 | 1 |
| 移动 epoch | ana-mobile-v1 |
| C/JNI ABI 修订 | 4 |
| HTTP 路径与存储编码 | /v1，plain-v1 |

SQLite 以身份和 SHA-256 结构指纹验证数据库，失败时保留文件。修改线上 DTO 时同步客户端和服务端的 `crates/protocol`。

## 登录与传输

`POST /v1/auth/login` 接收用户名、密码、设备名称、平台及可选设备 ID，返回设备 Bearer Token。重新登录可复用设备身份。本地上传与图库状态按服务器来源和设备分开，复用前核对服务器、账号和设备。鉴权请求与视频读取限制在所选 HTTP 或 HTTPS 来源，拒绝携带凭据的重定向。

同来源资源、版本和大小的重复入队复用任务。上传 generation UUID 作为 `X-Upload-Operation` 发送，由 FFI 的 `upload_operation_header` 提供。重试只发送缺失分块。分块丢失时重新导出源文件，完整请求相同才复用操作 UUID。完成回执保存账号、资产和资源身份及内容哈希。

临时错误遵守 `retryable` 和 `Retry-After`，等待时间持久化。永久失败经手动修正与重试处理。`409 upload_superseded` 终止旧版本。多个批次或自动规则引用时，取消一个批次后仍可继续。多资源备份需要所有原始资源的回执，缩略图独立处理。

单原件最多 2 GiB，宿主默认分块 16 MiB。配套服务端分块上限配置为 16–64 MiB。移动分块支持 1 字节到 64 MiB，每文件最多 4,096 块。上传清单和元数据分别限 1 MiB、64 KiB。

## 图库同步

时间线以不透明游标分页，每页 100 项，查询键包含筛选条件。先通过 `/v1/sync/head` 捕获水位，再从 `/v1/library/snapshot` 分页读取快照，最后通过 `/v1/sync?include_assets=true` 消费增量。资产变化与 sequence 同一事务提交。旧分页响应按请求前的同步状态核对后再写入。

相册全量替换要求完整和权威的授权范围，部分扫描只追加可见成员。云端永久删除限于回收站并要求确认。移动端支持单资产标签，账号自动化提供全量替换、API Key 和审计接口。 [服务端接口](https://github.com/isarmg/ana-server/blob/main/docs/runtime-reference.md)

## FFI

Swift 使用 XCFramework 的 C module，Kotlin 使用 JNI 桥。两个宿主先验证 ABI 修订。C 入口接收显式指针、长度和输出位置，调用者通过 `xcsc_ffi_result_free_v1` 释放完整结果。错误及 panic 在原生边界处理，诊断避开私密输入。 [Rust、C 和原生测试](../development.md)
