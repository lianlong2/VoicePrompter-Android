# VoicePrompter v1.3 — 超轻量离线语音跟读悬浮提词器（Android）

v1.3 更新：
- 修复缩小字号按钮：将底部 `−` 和 `+` 改为高对比粗体圆钮，确保在任意窗口宽度下都清晰可见、触控灵敏。
- 彻底解除悬浮窗顶部拖动限制：加入 `FLAG_LAYOUT_NO_LIMITS` 与 `LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES`，可一直拖到屏幕最顶端（贴近前置摄像头）。
