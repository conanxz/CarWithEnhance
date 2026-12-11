# CarWith 增强（CarWithEnhance）

小米 CarWith（包名 `com.miui.carlink`）的 LSPosed 增强模块。

- 包名：`io.github.conanxz.carwithenhance`
- 作用域：`com.miui.carlink`（仅 CarWith）
- 当前版本：1.2.11（versionCode 2026121112）
- **天气自动跟随功能需要给 CarWith（车机互联）授权 root，详见下文**

## 功能

### 1. 上车续播修正

车上连接车机后，CarWith 的“上车续播”不续播上次听的歌，而是直接播热门歌单。

根因是冷启动时 QQ 音乐会话尚未恢复，CarWith 判定“没有可续播内容”，于是改播歌单；并且一次上车会补发多条相同播放命令。

模块的处理方式：

1. 在 CarWith 发出自动播放请求时开启接管窗口
2. 拦截窗口内发给 QQ 音乐的 `playSongId*` 命令（含补发命令）
3. 等待 QQ 音乐媒体会话恢复（上限 8 秒，实测约 5～7 秒）
4. 恢复后调用标准 `MediaController` 续播
5. 播放成功后短时守护，避免补发命令把歌顶掉
6. 等待超时则放行原始命令，最差情况保持原行为

Hook 落在 QQ 音乐官方对外 AIDL 契约 `IQQMusicApi` 上，类名/方法名不随 QQ 音乐小版本混淆变化；CarWith 侧另配结构特征兜底。

**兼容性验证**：QQ 音乐 21.0.5.8 → 21.0.6.8 升级后，上车续播功能正常。

### 2. 天气自动跟随（跨城自动更新，需给 CarWith 授权 root）

#### 问题是怎么发现的

CarWith 的天气卡片数据来自小米天气的 `ContentProvider`，首次连接后约 2 分钟刷新一次，成功拿到数据后退化为 **1 小时**才刷一次。模块把这一档定时缩短为 **3 分钟**。

但真机路测发现：即使 CarWith 每 3 分钟都在读 Provider，从余杭开车到安吉后车机天气一直停在余杭，只有手动打开手机上的天气 App，车机才会在 1~3 分钟内跟着变。逐步排查后定位到完整链条：

1. CarWith 只读 Provider，**从不要求小米天气重新定位**；
2. 小米天气在后台有自己的**定位缓存闸门**（约 30 分钟内认为缓存有效，拒绝重新定位，日志特征 `location_code_004: Cache valid`）；
3. 所以跨城后 Provider 里的城市数据长期不变，CarWith 读到的永远是旧城市。

也就是说：车机同步链路本身是好的，坏的是"不打开天气 App 就不会重新定位"这一环。

#### 修复方案

小米天气暴露了一个定位结果 Provider：`content://weather.location/`，它受 signature 级自定义权限保护，普通应用无法访问；但对它发起一次查询，天气进程就会执行一次**真实重新定位**并更新定位缓存，随后天气数据会按新位置刷新并写回天气 Provider。

本模块在每次 CarWith 拉取天气时（每 3 分钟一个窗口）执行：

1. 查询一次天气数据 Provider（拉起天气进程并触发数据刷新）；
2. **以 root 查询 `content://weather.location/`，触发真实重新定位**（无界面、无感）；
3. 再查询一次天气数据 Provider，让天气以新定位拉取新城市数据；
4. 轮询 Provider 快照，城市或发布时间变化即让 CarWith 立即重读。

实测：位置变化后，车机天气在一个 3 分钟窗口内（约 1 分钟）自动跟随，全程不需要碰手机。

#### 为什么需要给 CarWith 授权 root

模块代码通过 LSPosed 注入在 CarWith（车机互联，`com.miui.carlink`）进程内运行，上述 root 查询也是以 CarWith 的身份发起的。所以：

- **必须在 SukiSU / Magisk 中给"车机互联（CarWith）"授予 root**，而不是给本模块的包名授权（给模块包名授权无效，su 会以 `Permission denied` 被拒）；
- 模块自身 APK 不申请、不持有任何 root 权限入口，root 调用仅发生在一个只读的 `content query` 上；
- 除这一次 su 查询外，模块不执行任何特权操作：不写系统目录、不修改其他应用数据、不弹界面、不改变 CarWith 连接行为（真机验证多轮刷新期间 CarWith 进程零重启）；
- 不授权 root 时，天气定时刷新（3 分钟档）仍可用，只是跨城后不会自动重新定位，需要手动打开天气 App 触发。

## 使用

1. 安装 APK
2. 在 LSPosed 管理器中启用"CarWith 增强"，作用域勾选 CarWith（车机互联）
3. 在 SukiSU / Magisk 的超级用户列表中给"车机互联（CarWith）"授予 root（天气自动跟随依赖这一步）
4. 强制停止 CarWith（或重启手机）让模块注入
5. 连接车机，确认上车后续播上次歌曲；跨区域行驶后观察车机天气是否在几分钟内自动更新

## 日志

```text
/sdcard/Android/data/com.miui.carlink/files/carwith_enhance.log
```

启动日志会标明注入进程、Hook 安装状态和天气刷新档位。

## 构建

需要 JDK 17、Android SDK 35、Gradle 8.9。

```bash
./gradlew assembleRelease
```

签名配置读取本地 `local.properties`，不会提交到仓库。升级必须沿用同一签名，否则需要卸载后重装。

## 版本与发布

| 项 | 规则 |
|---|---|
| versionName | 三段式 `x.y.z`：x 大版本 / y 功能增强 / z 修 bug |
| versionCode | 日期码 `yyyymmddNN`（NN = 当天第几次发布） |
| release tag | `versionCode-versionName` |
| LSPosed 发布位置 | `Xposed-Modules-Repo/io.github.conanxz.carwithenhance` |
| 历史版本 | 只增不删，旧 release / tag 一律保留 |
