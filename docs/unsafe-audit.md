# 原生安全边界

- [C ABI 入口](../crates/mobile-ffi/src/c_api.rs)接收带长度的 C 指针和结果位置。可读范围、对齐及独占写入由调用者保证。调用者使用配套释放函数，panic 由共享边界处理。
- [SQLite 沙箱 VFS](../crates/client-core/src/database/sandbox_vfs.rs)适配原生 SQLite 的路径回调和无跟随打开，继续使用 SQLite 本身的事务、锁和 WAL。注册对象与进程同生命周期。
- 私有暂存和工作线程支撑的来源见[导入记录](../crates/client-core/src/platform/ORIGIN.md)。改动所有权、句柄或路径保护时，验证异常输入、数据完整性和实际 C/JNI 调用。 [测试命令](development.md)
