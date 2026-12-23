# 订阅文件说明

- `ponyo.json`：当前发布配置，与 `android/app/src/main/assets/ponyo.json` 保持完全一致（由 CI 通过 `tools/validate_config.py --check-assets` 强制校验）。
- `aggregated-live.m3u`：标准 M3U 格式聚合直播源，每条备用流均重复 `#EXTINF`，已剔除敏感令牌参数。
- `sctv.m3u`：历史四川电信单播直播列表（未接入默认 `ponyo.json`）。
- `libs/`：本地相对路径规则依赖。
- `source-health*.json` / `source-name-map.json` / `source/`：历史评估与原始合并快照。

## 发布前校验

```powershell
python tools/validate_config.py subscription/ponyo.json --check-assets android/app/src/main/assets/ponyo.json
```
