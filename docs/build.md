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

Linux 测试环境需要 `flock` 和带标准库 `sqlite3` 的 Python 3，迁移测试用它执行 Room 的实际 SQL。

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
| 连接状态与执行签名 | 协议/版本、开机 ID、心跳、`uid=1000` 及 `system_server` PID 一致时显示已连接，失败或过期显示异常；核对诊断 `management_channel` 签名匹配、`ready=true` 及配置代次，签名不匹配保持观察模式。 |
| 模块侧控制读取失败 | 配置缺失/不可读/无效/代次回退时撤回执行就绪、放行请求并停止强停；恢复有效配置并按需解除紧急锁定后重新就绪并回执代次。 |
| 界面与例外 | 批量添加后撤销仅还原本次改动且保留后续单改；卸载重装后旧例外与撤销失效。 |
| 卡片与强停 | 多文档卡逐张递减，划掉最后一张已激活卡且其他保护结束后进程退出、包状态为 `stopped`；重开/暂停/切换代次使旧票据失效；分屏与气泡退出后 `task_remove` 正常处理应用任务。 |
| 无卡闲置后台清理 | 无卡非例外应用后台自启转为缓存闲置（`curAdj` `900..999`）且状态栏无未读通知满复核窗口后自动强停；存在前台服务、快捷开关绑定、账号同步、未读通知或中途外部唤醒时撤销待停；关闭设置开关后不再自动清理。 |
| 跨应用与桌面入口 | A→B→C 跳转返回、第三方安装器拉起及延迟后台启动遵循原生规则；服务销毁或解绑后释放保护。 |
| 桌面小组件无卡冷启动 | 目标无卡、原进程已退出且 `app_widget` 保护有效时新增或更新小组件，核对 `Widget onUpdate` 的新 `pid`、`processStartElapsedMs`、`processAgeMs` 及同进程 `refreshed`；移除最后小组件完成回调后撤销保护并复核待处理停止。 |
| 后台入口与进程创建 | 未强停目标正常，已强停且无保护目标按已核验来源限制后台服务/广播/进程创建，可见页面遵循原生规则；`sharedA`/`sharedB` 组内任一受保护成员保留整组启动。 |
| 通知入队 | 授权本包及 A 代理 B 通知，用异步查询 `activeIds` 与 `activeInCaller=true`（代理视图不可见时对照系统通知记录）核验放行入列、拦截缺席并留拦截记录。 |
| 额外保活 | 进程身份、分值写入和缓存回收钩子均可用时，预算内有卡缓存进程获得调整后 `oom_score_adj` 并受 `cached_retention` 保护；暂停、观察、撤卡、内存不足或采样失败后恢复原生分值。 |
| 重启、恢复与长跑 | 重启后待主用户解锁完成首轮任务基线，历史卡待激活，划除仅移任务；紧急停用重启后仅发心跳不挂执行钩子；新鲜心跳下解除锁定后保持暂停与观察模式；长跑 24–48 小时资源稳定。 |

验收后恢复测试前设置与 VPN，移除测试卡片与小组件，卸载本次安装的 A/B/C 和共享 UID 夹具，清理设备临时脚本与诊断副本，确认模块仍就绪。公开报告仅含脱敏摘要。
