# Nihao AI (妳好AI) — Liquid-Glass AI Chat App (UI Open Source)

[中文](README.md)

Nihao AI is a native Android AI chat app: real liquid-glass UI (AGSL shader refraction), streaming replies, 5-level deep thinking, smart search, AI music playback, AI browser, AI phone control, HTML file cards, accounts and API key management.

> This repo open-sources the **client UI code only**. The backend (accounts, model routing, prompts, keys) is not included — bring your own server and replace `your-server.example.com` and `YOUR_SIGNING_KEY` in `Store.java`.

## Two editions

- `app-main/`: Android 13+, full liquid glass (AGSL RuntimeShader).
- `app-low/`: Android 10–12, same features, glass degraded to translucent gradients.
- Same package `com.nihao.ai`, synced versions, separate update channels.

## Build

No Gradle — plain `aapt2 + javac + d8/R8 + zipalign + apksigner`:

```bash
export TOOLCHAIN=/path/to/toolchain   # contains jdk/ and android-sdk/
export KEYSTORE_PASS=your-keystore-password
cd app-main && ./build.sh
```

Generate your own signing keystore; no keys are included.

## Promo video

The promo video is too large for the repo; see Releases attachments if published.

## License

MIT. Phone-control architecture inspired by mobile-agent (Apache-2.0); code is an original implementation.
