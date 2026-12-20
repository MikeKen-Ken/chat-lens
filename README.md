# 屏语 · ChatLens

Android 悬浮窗手动滑屏读聊助手：在你自己手动上下翻看微信 / 企业微信 / 钉钉 / Telegram 等聊天记录时，智能识别停顿与新画面、自动去重抓帧，并调用多模态大模型总结对话脉络、给出 3 条不同风格的一键复制回复建议。

- **数据去向与无本机 OCR**：无本机 OCR；采集去重后的聊天截图直传你在设置中配置的多模态视觉大模型，不经过开发者自建中转服务器。
- **本地留档与隐私**：默认开启「自动留档每次分析」（最多 50 条），将发出截图、Prompt 与 AI 返回（含失败报错）经独立 Android Keystore **AES-256-GCM + AAD 静态加密**保存于应用私有目录 `filesDir/analysis_archive/`（加密失败直接回滚、绝不降级明文，无缝兼容读取旧版明文留档）；已禁用云备份与 D2D 换机迁移。可随时在「分析记录」单条删除、批量删除、清空全部或关闭自动留档。
- **无障碍与权限边界**：无障碍服务坚持 `canPerformGestures`（`canRetrieveWindowContent=false`），不读取任何界面文字、不落盘，仅在内存中比对前台包名实现切离目标应用或下拉通知栏时立即中止自动长截图；不注入第三方 App、不自动点击或发送消息。
- **发前隐私裁剪与内存保护**：发前确认页支持缩略图预览与单帧删除，并默认开启「隐私裁剪：自动遮蔽状态栏与底栏」（裁掉顶部通知/验证码栏与底部输入草稿区，减少敏感信息误发）；悬浮服务收起态 15 分钟自动清空内存画面，且采用 `START_NOT_STICKY`。
- **密钥与防截屏安全**：API Key 与留档数据分别使用两枚物理隔离的 Android Keystore AES-256-GCM 密钥加密（带 AAD 绑定，兼容旧密文，加密失败绝不降级明文）；分析记录页（含全屏大图预览）与设置页展开 API Key 时启用 `FLAG_SECURE` 防截屏。
- **自更新安全**：强制 HTTPS、GitHub 官方域名白名单与逐跳重定向校验，强制核验 SHA-256 哈希，并在拉起系统安装器前校验包名、版本号防降级与签名证书一致性。

## 手动滑屏采帧策略（防糊、防重、不漏屏）

采用 3 级自适应采样（实现见 `core/src/main/kotlin/com/chatlens/core/capture/ScrollFrameSampler.kt`）：

1. **250ms 轻量探针（4 次/秒）**：只对聊天主体区域（纵向 `12% ~ 85%`，避开顶部状态栏和底部输入框）提取 `24×40` 灰度网格，耗时 < 2ms，不编码 JPEG。
2. **动静防抖 + 连续慢滑兜底**：
   - 快速滑动（相邻探针差异 > `4%`）时跳过拖影帧；
   - 连续 2 次探针稳定（差异 ≤ `1.5%`，约停顿 `0.35~0.5 秒`）时触发评估；
   - 如果持续慢滑超过 `750ms` 未停顿且新内容足够，兜底抓 1 帧防止漏消息。
3. **全局去重与节流**：
   - 与本次会话**所有已入库帧**做垂直对齐相似度比对，新内容不足 `12%`（例如误碰或往回翻到已读屏）直接跳过；
   - 硬性冷却 `600ms`（最快约 1.6 帧/秒），单次默认上限 `12` 屏，并附带悬浮窗 `+1` 手动补抓按钮。

## 项目结构

- `:core`：纯 Kotlin JVM 模块（无 Android SDK 依赖），包含滚屏采样状态机、图像指纹去重、提示词编排、OpenAI 兼容多模态客户端与单元测试。
- `:app`：原生 Android（Kotlin + Jetpack Compose + Material 3）应用，包含设置页、悬浮球与采屏胶囊服务、`MediaProjection` 录屏会话及结果卡片。
- `.github/workflows/build-apk.yml`：自动跑测并输出可下载的 `ChatLens-debug-apk`；正式签名发布严格收敛至仅 `refs/tags/v*` + 受保护 Environment，并全量升级至 Node.js 24 原生 Action。

## 本地测试与构建

### 1. 仅运行 `:core` 单元测试（无需安装 Android SDK）

```powershell
gradle :core:test -PcoreOnly=true
```

### 2. 编译安装 Android APK

- **方式 A（云端打包）**：将本目录推送到 GitHub 私有仓库，在 Actions 中运行 `Build Android APK` 即可下载 `app-debug.apk`。
- **方式 B（本机打包）**：安装 Android Studio / Android SDK（API 35），设置 `ANDROID_HOME` 环境变量后运行：

```powershell
gradle :app:assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```
