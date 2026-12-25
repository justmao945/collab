# collab

`collab` 是一个面向 omp 的 Android 客户端：扫描 omp 原生浏览器深链二维码，把链接保存在本机加密列表中，并在单个 WebView 中打开对应的 collab 会话。

## 功能

- 扫描二维码添加链接：只接受 HTTPS、有效 host、非空 fragment、无 userinfo 的 omp 原生浏览器深链。
- URL 原样保存（逐字节等于扫码结果，不解码、不规范化，保留 `%2F`、第二个 `#`、Unicode、重复 query 等）。
- 完全相同的 URL 精确去重；重复扫码选中已有条目并更新最近打开时间。
- 列表按最近打开排序，未打开的条目按创建/最近见时间排序。
- 自定义重命名优先于页面标题；页面标题仅在当前 WebView 中解析 `<非空标题> · omp collab` 格式，不覆盖自定义名。
- 删除条目；删除当前正在查看的条目会回到列表。
- 本地加密存储：Android Keystore 不可导出 AES 密钥、AES/GCM/NoPadding、随机 IV、版本化信封与 AAD、整份 JSON 文件加密、临时文件 + 原子 rename；加载或写入失败不会降级为明文，而是返回可读错误。
- 导航状态只通过 `SavedStateHandle` 保存 `screen` 与 `currentEntryId`（UUID），从不保存 URL；扫码页在进程恢复后回到列表，Web 页在条目不存在时回到列表。

## 构建

需要 JDK 与 Android SDK，项目默认使用以下本地工具链路径：

```bash
export JAVA_HOME=$HOME/.local/share/craft-toolchain/jdk
export ANDROID_HOME=$HOME/.local/share/craft-toolchain/android-sdk
./gradlew assembleDebug
```

运行 JVM 单元测试：

```bash
export JAVA_HOME=$HOME/.local/share/craft-toolchain/jdk
export ANDROID_HOME=$HOME/.local/share/craft-toolchain/android-sdk
./gradlew testDebugUnitTest
```

## 权限

- `android.permission.CAMERA`：扫描 collab 深链二维码。
- `android.permission.INTERNET`：在 WebView 中打开 HTTPS collab 会话。

应用不申请存储、位置或后台运行权限；`usesCleartextTraffic=false`，只加载 HTTPS；备份与设备迁移关闭（`allowBackup=false`、`fullBackupContent=false`，`dataExtractionRules` 排除全部存储域）。

## 安全边界

- **omp 零修改、无新 API**：collab 只消费 omp 已有的原生浏览器深链，不修改 omp 服务端/客户端，不依赖任何新增 API。
- **单 WebView 切换会重连**：应用只维护一个 WebView；切换条目会重新加载并重新连接该会话，不保留多个后台 WebView。
- **不后台保活**：不启动前台服务或后台连接；不保证应用退到后台后仍保持实时连接，回到前台时由保留的原页面重新连接。
- **删除不撤销**：删除条目立即永久移除本地记录，没有回收站或撤销操作。
- **`/new`、`/resume`、`/fork` 后需重扫**：这些命令会产生新房间/新链接；旧链接不会自动跳转到新房间，需要重新扫描新二维码。
- **本地数据保护**：条目列表整体加密后保存在应用私有 `filesDir`，密钥位于 Android Keystore 且不可导出；密文不含原始 URL；文件被篡改或密钥不匹配时解密失败，不会回退为明文读取。
