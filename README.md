# CarWith 增强（CarWithEnhance）

小米 CarWith（包名 `com.miui.carlink`）的 LSPosed 增强模块。

- 包名：`io.github.conanxz.carwithenhance`
- 作用域：`com.miui.carlink`
- 当前版本：1.1.3（versionCode 2026120807）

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

### 2. 天气定时刷新

CarWith 的天气卡片首次连接后约 2 分钟刷新一次，成功拿到数据后退化为 **1 小时**才刷一次。

模块把这一档定时从 1 小时缩短为 **10 分钟**，不改首刷和重试节奏。

数据源仍是小米天气的 `ContentProvider`（`content://weather/actualWeatherData`），模块不自己请求天气。实际城市是否更新，取决于小米天气是否及时刷新定位；跨区域行驶后可通过日志观察 `city_name` / `city_id` 是否变化。

## 使用

1. 安装 APK
2. 在 LSPosed 管理器中启用“CarWith 增强”，作用域勾选 CarWith
3. 强制停止 CarWith（或重启手机）让模块注入
4. 连接车机，确认上车后续播上次歌曲
5. 天气刷新周期为 10 分钟；跨区域行驶后可查看日志确认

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
