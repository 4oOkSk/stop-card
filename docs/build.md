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

```sh
./gradlew :app:testDebugUnitTest :app:verifyDebugApk :app:verifyReleaseApk :testbed:assembleDebug
```

两个 APK 校验任务构建对应变体，检查 Xposed 入口和恢复辅助资产、DEX 中的模块入口类与 Room 生成类 `StopDatabase_Impl`，并确认 APK 排除了仅编译期使用的 Xposed API 类。签名 `release` 还通过 `apksigner` 校验 APK，并比对实签证书 SHA-256 与 DEX 中的 `MODULE_SIGNER_SHA256`。

发布前对最终发布的 APK 执行 `apksigner verify --verbose --print-certs "$release_apk"`，其中 `release_apk` 指向该 APK。核对提交、APK SHA-256 和签名摘要，清除私有路径与设备信息，附带 `SHA256SUMS.txt` 与 `build-info.txt`。更换签名时，在发布说明提醒卸载旧包会清除设置。

## 设备验收

按改动涉及的系统入口选择项目，复用同制品/同环境的有效结果，未测项记“待验证”，环境缺失能力记“能力缺失”。

### 验收前置红线

1. 安装恢复辅助后，先在测试机运行独立停用脚本，确认标记写入且模块锁定暂停。按界面解除锁定并确认观察模式，再做故障测试。脚本入口见 [暂停与故障恢复](../README.md#暂停与故障恢复)。
2. 先暂停模块记录 Android 原生行为，再启用卡片规则并保留观察模式，最后切到执行模式。
3. 在测试机安装 A/B/C（`io.github.user4ooksk.stopcard.test.{a,b,c}`）做跨包对照。另外安装同一签名构建的 `sharedA`/`sharedB`（包名后缀 `.shareda`/`.sharedb`），用夹具的 `uid` 日志确认共享 UID，并与 A/B/C 对照。用 `adb logcat -v monotonic -s StopCardFixture AndroidRuntime ActivityManager` 查看夹具回执。

### 核心验证矩阵

| 场景 | 通过判据 |
|---|---|
| App 连接状态与执行签名 | App 在协议和版本匹配、开机 ID 与心跳有效、状态 UID 为 `1000` 且 PID 与当前 `system_server` 一致时显示已连接。状态读取失败或过期时，App 显示连接异常。单独确认模块诊断中的 `management_channel` 报告发行签名匹配，并核对 `ready=true` 与已应用配置代次。签名不匹配时，模块侧保持观察模式。 |
| 模块侧控制读取失败 | 模拟模块侧配置缺失、不可读、内容无效或代次回退，确认模块撤回执行就绪、放行请求并停止强停提交。恢复有效配置并按需解除紧急锁定后，确认模块重新就绪并回执代次。 |
| 界面与例外 | 批量添加后的撤销仅还原本次改动，并保留后续单改。卸载重装后旧例外与撤销失效。 |
| 卡片与强停 | 多文档卡逐张递减，划掉最后一张已激活卡且其他保护结束后，确认目标进程退出且包状态为 `stopped`。划卡后重开、暂停或切换配置代次使旧票据失效。分屏和气泡退出后，`task_remove` 钩子仍正常处理应用任务。 |
| 跨应用与桌面入口 | A→B→C 跳转与返回、第三方安装器安装后打开应用、延迟后台启动均遵循原生规则。服务销毁或解绑结束后释放对应保护。 |
| 桌面小组件无卡冷启动 | 保留已绑定小组件，确认目标无卡、原进程已退出且 `app_widget` 保护有效。在桌面再添加一个同包小组件，或由宿主触发更新。核对 `Widget onUpdate` 的 `pid` 与 `processStartElapsedMs` 属于新进程，`processAgeMs` 显示回调时进程刚启动，并确认同一进程记录 `refreshed`。移除最后一个小组件并完成删除回调后，确认保护撤销并复核待处理的停止。 |
| 后台入口与进程创建 | 未被强停的目标正常使用后台入口。已被强停且无保护的目标按已核验来源限制后台服务、广播和进程创建，可见页面继续遵循 Android 规则。用 `sharedA`/`sharedB` 验证组内有受保护成员时保留进程启动与运行。 |
| 通知入队 | 授予通知权限并在 B 中授权 A 代理，分别对照本包与代理发出的通知。异步查询后的 `activeIds` 用来定位所有者包名、ID 与 tag，`activeInCaller=true` 表示可见条目还匹配本次发送写入的 `postElapsedNanos`。发送方视图看不到代理通知时，用系统通知记录核对同一条目。放行时确认本次发送进入活动列表，拦截时确认本次发送缺席且有拦截记录。 |
| 额外保活 | 开启额外保活并确认两处钩子可用。核对预算内有卡缓存进程得到调整后的 `oom_score_adj`，并在触发系统缓存清理时受 `cached_retention` 保护。暂停、进入观察模式、撤销卡片、内存不足或采样失败后，核对恢复原生分值。 |
| 重启、恢复与长跑 | 重启后历史卡片待激活。模块就绪后划除待激活卡片仅移除任务。紧急停用后重启，确认模块发布心跳并跳过执行钩子的挂载。解除锁定前确认新鲜心跳，解除后保持暂停和观察模式。长跑 24–48 小时内资源占用保持稳定。 |

验收后恢复测试前设置与 VPN，移除测试卡片与小组件，卸载本次安装的 A/B/C 和共享 UID 夹具，清理设备临时脚本与诊断副本，确认模块仍就绪。公开报告仅含脱敏摘要。
