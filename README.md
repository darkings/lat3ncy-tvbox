# Ponyo TV

Ponyo TV 是面向 Android TV 的 TVBox 美化版本。本仓库同时承载 Android 客户端源码、自动化源管理系统、订阅发布产物与独立辅助工具。

## 仓库结构

```text
├── android/           App 完整 Gradle 源码（构建产物不入库）
├── docs/              设计文档、实施计划与 UI 审计交付包
├── releases/          APK 发行版（*.apk 被 .gitignore 忽略）
├── source-manager/    自动化源管理系统（Python + Node）
├── subscription/      订阅配置与发布产物
└── tools/             独立辅助与校验脚本
```

## 默认订阅

```text
https://api.ponyo.fun/ponyo.json
```

备用 jsDelivr CDN 地址：

```text
https://cdn.jsdelivr.net/gh/darkings/lat3ncy-tvbox@main/subscription/ponyo.json
```

## APK

最新安装包位于本地 `releases/`（不入库）。当前 Java 通用包同时支持：

- `arm64-v8a`
- `armeabi-v7a`

## 订阅维护与校验

- `subscription/ponyo.json`：远程发布配置（须与 `android/app/src/main/assets/ponyo.json` 保持一致）
- `subscription/aggregated-live.m3u`：标准 M3U 聚合直播源（每条线路均含独立 `#EXTINF`）
- `tools/validate_config.py`：配置文件 Schema、相对路径、重复项与内置兜底一致性校验
- `tools/validate_subscription.py`：无代理依赖连通性检查
- `tools/prepare_subscription.py`：过滤失效源并规范化 GitHub 资源地址

网络连通不等于影片一定可以播放。部分来源仍可能受地区、登录、令牌、上游规则和临时维护影响。
