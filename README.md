# HyperStatusSpeed

LSPosed 模块，解决澎湃OS 状态栏原版双行实时网速字体太小、可读性差的问题。

将实时网速改为在左侧时钟旁单行显示，字体、字号和颜色同步时钟（自动适配深浅色状态栏）。无通知图标时用 `|` 与时间隔开；有通知图标时在图标右侧显示，避免图标随网速数值变化左右晃动。跟随系统设置「显示实时网速」开关。

效果：

<p align="center">
  <img width="1200" height="146" alt="photo_2026-12-30_07-48-58" src="https://github.com/user-attachments/assets/eaad55a5-bdc8-4d68-9c24-8659c2bc5908" />
  <br>
  <sub>原版 ↑</sub>
</p>

<p align="center">
  <img width="1196" height="164" alt="image" src="https://github.com/user-attachments/assets/1685ae98-9e4a-4574-ab55-6b1f1407a5c6" />
  <br>
  <sub>模块启用 ↑</sub>
</p>

## 兼容性

* **已实测通过**：
  * 小米 17 Max（澎湃OS 4）
  * Redmi K40 游戏增强版 / K40G（澎湃OS 1）
* **未实测**：澎湃OS 2 / 3 及其他机型或定制系统。

## 安装与使用

1. 前往 [Releases](https://github.com/lloyd18/HyperStatusSpeed/releases/latest) 下载最新的 `HyperStatusSpeed-v*.apk` 并安装。
2. 在 LSPosed 管理器中启用模块，作用域仅勾选 **系统界面**（`com.android.systemui`）。
3. 重启系统界面（或重启设备），模块无桌面图标和设置界面。
4. 在系统设置中开启 **显示实时网速**。

## 模块信息

* 包名：`io.github.lloyd18.hyperstatusspeed`
* 作用域：`com.android.systemui`

## 说明

本项目全部由 AI 编写，源码已公开，欢迎审查，主要自用，顺便分享。酷安：静若丨安澜
