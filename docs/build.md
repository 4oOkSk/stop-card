# 构建、发布与设备验收

[返回首页](../README.md) · [运行规则](design.md)

## 工具链与签名

- 使用仓库自带的 Gradle Wrapper，配合 JDK 21、Android SDK 37 和 Build Tools 37。依赖与版本见 [应用构建配置](../app/build.gradle.kts)和 [版本目录](../gradle/libs.versions.toml)。
- SDK 平台安装为 `android-37.0` 时，先检查兼容路径 `android-37` 是否已存在，再按下方命令创建软链。
- `debug` 固定使用空的 `MODULE_SIGNER_SHA256`，模块保持观察模式。`release` 将签名证书的 SHA-256 摘要写入 `MODULE_SIGNER_SHA256`，用于核验管理 APK。覆盖安装须使用同一签名。
- `release` 打包默认由 `:app:requireReleaseSigning` 要求项目根目录有可用的 `keystore.properties` 和私钥。按示例配置本地受限文件。无密钥的 CI 验证显式传入 `-Pstopcard.allowUnsignedRelease=true`，生成的无签名 APK 供制品结构校验。参见 [签名配置示例](../keystore.properties.example)和 [CI 工作流](../.github/workflows/android.yml)。

```sh
if [ -d "$ANDROID_HOME/platforms/android-37.0" ] &&
   [ ! -e "$ANDROID_HOME/platforms/android-37" ] && [ ! -L "$ANDROID_HOME/platforms/android-37" ]; then
    ln -s android-37.0 "$ANDROID_HOME/platforms/android-37"
fi
```

## 构建与检查

日常小改跑相关单测或局部页面；公共组件、协议跑关联集成与回归；正式发版完整构建，独立验包并做设备验收。Linux 需 `flock` 和带 `sqlite3` 的 Python 3 运行 Room 迁移 SQL。

```sh
./gradlew :app:testDebugUnitTest :app:lintDebug :app:verifyDebugApk :app:verifyReleaseApk :testbed:assembleDebug
```

两个 APK 校验任务由 [应用构建配置](../app/build.gradle.kts) 自动检查变体资产、DEX 结构与 Xposed API 排除；签名 `release` 额外校验 `apksigner` 及实签证书 SHA-256 与 `MODULE_SIGNER_SHA256` 一致。

发布前对最终发布的 APK 执行 `apksigner verify --verbose --print-certs "$release_apk"`，核对提交、APK SHA-256 和签名摘要，清除私有路径与设备信息，附带 `SHA256SUMS.txt` 与 `build-info.txt`。更换签名时，在发布说明提醒卸载旧包会清除设置。

## 设备验收

按改动涉及的系统入口选择项目，复用同制品/同环境的有效结果，未测项记“待验证”，环境缺失能力记“能力缺失”。

### 验收前置红线

1. 安装恢复辅助后，先在测试机运行独立停用脚本，确认标记写入且模块锁定暂停。按界面解除锁定并确认观察模式，再做故障测试。脚本入口见 [暂停与故障恢复](../README.md#暂停与故障恢复)。
2. 先暂停模块记录 Android 原生行为，再启用卡片规则并保留观察模式，最后切到执行模式。
3. 在测试机安装 A/B/C（`io.github.user4ooksk.stopcard.test.{a,b,c}`）及同签名 `sharedA`/`sharedB`（`.shareda`/`.sharedb`），通过夹具 `uid` 日志确认共享 UID 对照（`adb logcat -v monotonic -s StopCardFixture AndroidRuntime ActivityManager`）。

### 核心验证矩阵

| 场景 | 用户可见状态与必须采集的证据 |
|---|---|
| 连接与签名 | 协议、版本、开机 ID、心跳、UID 1000 和系统 PID 有效才连接。查 `management_channel` 签名、就绪与代次；签名错仅观察。 |
| 控制失效 | 配置缺失、无效或代次回退均放行并停强停；恢复配置、按需解锁后就绪并回执代次。 |
| 例外 | 撤销批量添加保留后续单改；重装使旧例外与撤销失效。 |
| 卡片 | 逐张划除文档卡，末张激活卡移除且保护结束才 `stopped`。重开、暂停或换代废票；对照分屏、气泡退出。 |
| 无卡闲置 | 缓存闲置且无未读满窗口后强停；前台服务、快捷绑定、同步、通知或唤醒撤销待停。关闭开关不清理。 |
| 跨应用 | A→B→C 返回、安装器和延迟启动遵循原生规则；销毁或解绑释放保护。 |
| 小组件 | 无卡冷启动，查 `app_widget`、新 PID、启动时间及同进程刷新；末个删除回调后复核待停。 |
| 后台启动 | 仅限制已强停且无保护的已知来源服务、广播和进程；可见页面正常，共享 UID 一人受保护全组放行。 |
| 通知 | 对照本包和 A 代理 B，异步查 `activeIds` 或系统记录；放行入列、拦截缺席且留记录。 |
| 保活 | 预算内查 `oom_score_adj` 和 `cached_retention`；暂停、观察、撤卡、低内存或采样失败恢复原值。 |
| 恢复与长跑 | 解锁后历史卡待激活，划除仅移任务。紧急停用重启仅发心跳，无执行钩子；解锁后仍暂停观察。24–48 小时资源稳定。 |

验收后恢复测试前设置与 VPN，移除测试卡片与小组件，卸载本次安装的 A/B/C 和共享 UID 夹具，清理设备临时脚本与诊断副本，确认模块仍就绪。公开报告仅含脱敏摘要。
