# 妳好AI — 液态玻璃 AI 聊天应用（UI 开源）

[English](README.en.md)

妳好AI 是一款原生 Android AI 聊天应用：真液态玻璃 UI（AGSL 着色器折射）、流式回答、深度思考五档、智能搜索、AI 播放音乐、AI 浏览器、AI 操控手机、HTML 文件卡片、账号与 API Key 管理。

> 本仓库只开源**客户端 UI 代码**。后端（账号、模型路由、提示词、密钥）未开源，需自备服务器，并把 `Store.java` 里的 `your-server.example.com` 与 `YOUR_SIGNING_KEY` 换成你自己的。

## 双版本

- `app-main/`：Android 13+ 主版，完整液态玻璃（AGSL RuntimeShader）。
- `app-low/`：Android 10–12 低版，功能一致，玻璃降级为半透明渐变。
- 两版同包名 `com.nihao.ai`，版本号同步，更新通道分开。

## 功能

- 液态玻璃：SDF 形状、边缘折射、果冻按压、弹簧过冲、goo 融合弹窗
- 聊天：流式打字机、Markdown、思考卡、历史侧边栏、HTML 文件卡片预览
- 四档模型切换（标准/深度/极速/成人版 18+ 入口 UI）、思考五档、速度调节
- 智能搜索开关、AI 播放音乐（底部播放卡片）、AI 浏览器、AI 操控手机（无障碍+悬浮窗，聊天意图自动触发）
- 账号注册/登录（年龄验证）、API Key 生成/签到、全屏设置页、高级诊断、云更新

## 构建

无 Gradle，纯 `aapt2 + javac + d8/R8 + zipalign + apksigner`：

```bash
export TOOLCHAIN=/path/to/toolchain   # 内含 jdk/ 与 android-sdk/
export KEYSTORE_PASS=你的keystore密码
cd app-main && ./build.sh
```

签名 keystore 请自行生成（`nihao-ai.keystore`），仓库不包含任何密钥。

## 宣传视频

宣传片文件较大，未直接放入仓库（GitHub 单文件与推送限制）；见仓库 Releases 附件（如已发布），或联系作者获取。

## 许可证

MIT。操控手机架构借鉴开源项目 mobile-agent（Apache-2.0）的感知-决策-执行思路，代码为原创实现。
