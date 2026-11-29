# 写在前面

我是项目作者。本项目原始文件config.txt、ffmpeg.exe、N_m3u8DL-CLI-SimpleG.exe、N_m3u8DL-CLI_v3.0.1.exe来源于互联网。我借助Ai工具将本文件合并打包成为单文件独立运行，并将功能加以改进和完善。
从程序转写到项目上传均使用workbuddy的Hy4工具。项目编写采用自然语言向智能体描述需求，由AI进行优化处理最后形成此版本。程序框架在此不动，各种内核可以自行上网更新，同步在PY源码中进行改动。
项目上传同步使用workbuddy进行操作。使用技能GitHub和连接器连到本账户进行自动化上传，同时本说明文档也由AI自动撰写。这段写在前面除外。
文件ReadMe.log为项目迭代历史，如有需要可自行阅读。技术人员或技术爱好者可自取项目文件进行自定义优化。
主程序国内镜像：链接：https://share.weiyun.com/eIPkvAFC 密码：n7k2bp，或者通过[该链接](https://ug.link/dh4300plus-b4f5/filemgr/share-download/?id=7ffd1e9049ab4748a692678d1dc9aec4)，密码qgBB 可直接下载立即可用的m3u8_downloader.exe主程序。

如有侵权尽可通过邮箱1276744099@qq.com联系我进行处理。


# M3U8Downloader

m3u8 / HLS 批量下载工具，同一套输入语义做了两个端：

| 端 | 平台 | 当前版本 | 形态 | 目录 |
| --- | --- | --- | --- | --- |
| **桌面端** | Windows | V10 | Python 复刻 + 单文件 exe，`N_m3u8DL-RE` 主内核、`FFmpeg` 混流 | [`桌面端/`](桌面端/) |
| **移动端** | Android 6.0+ | V3 | 原生 Java App，无 Gradle / 无第三方库，命令行工具链出包 | [`移动端/`](移动端/) |

两端的输入流程一致：**给地址 → 给文件名（可省）→ 运行**。TXT 清单格式、日志格式、
批次概念、失败原因统计也保持一致，方便同一份清单在电脑和手机上直接互用。

---

## 仓库结构

```
M3U8Downloader/
├── README.md                     ← 本文件（仓库总览）
├── 桌面端/                        ← Windows 端全部程序、组件与文档
│   ├── README.md                 桌面端详细说明（安装、还原、能力清单）
│   ├── ReadMe.log                桌面端 V1–V10 完整迭代日志
│   ├── m3u8_downloader.py        主程序源码
│   ├── build_exe.py              PyInstaller onefile 打包脚本
│   ├── restore_parts.py          合并分片还原主程序 exe
│   ├── restore_tools.py          解压 ffmpeg 组件包
│   ├── config.txt / NO_UPDATE    原版配置 / 关闭旧内核自更新
│   ├── N_m3u8DL-RE.exe           主下载内核 0.6.0-beta（MIT）
│   ├── N_m3u8DL-CLI_v3.0.1/0.2   旧内核，失败回退用
│   ├── N_m3u8DL-CLI-SimpleG.exe  原版 GUI 壳（历史遗留）
│   ├── ffmpeg.exe                混流组件
│   ├── parts/                    主程序 exe 与 ffmpeg 组件包的 30 MiB 分片
│   ├── SHA256SUMS.txt            桌面端文件校验清单
│   └── m3u8链接下载问题分析报告.md  12 条真实链接的三层诊断报告
└── 移动端/                        ← Android 端全部程序、源码与文档
    ├── README.md                 移动端详细说明（安装、命令、构建）
    ├── M3U8Downloader_Android_V3.apk
    ├── history.log               移动端 V1–V3 完整迭代日志
    ├── src/                      全量 Java 源码 + 构建脚本 + 验证脚本
    └── 验证记录/                  实测清单、运行日志、下载报告
```

---

## 桌面端（Windows）

Windows 下批量下载 m3u8/HLS 并输出 MP4 的命令行工具，当前 **V10**。
原工作流为 `N_m3u8DL-CLI-SimpleG.exe → N_m3u8DL-CLI_v3.0.1.exe → ffmpeg.exe`，
本项目用 Python 标准库做非 GUI 复刻，现以 `N_m3u8DL-RE 0.6.0` 为主下载内核、
`FFmpeg 9.0.2` 负责混流，旧 CLI 3.0.2 保留为失败回退。

```bash
git clone https://github.com/ErricJa/M3U8Downloader.git
cd M3U8Downloader/桌面端
python restore_parts.py        # 一次性还原主程序 exe（约 1 秒，自动校验 SHA-256）
```

还原后双击 **`M3U8Downloader.exe`**：单文件、自包含，内嵌 RE / CLI 3.0.2 / ffmpeg /
config / NO_UPDATE，无需 Python、bat、原安装目录，也**不需要**解压 FFmpeg 组件。

- 源码运行：`python m3u8_downloader.py`（需同目录放 `N_m3u8DL-RE.exe`、`ffmpeg.exe`）
- 重新打包：`python build_exe.py` → `dist/M3U8Downloader.exe`
- 视频地址支持：网络 m3u8 / 本地 `.m3u8` / 本地 `.txt` 批量清单

**为什么主程序以分片形式入库**：上传环境仅放行 `api.github.com`，`github.com` 的 git、LFS、
`uploads.github.com` 均不可达，无法 `git push` 或使用 Git LFS；而 GitHub REST API 单次请求
最多承载约 40 MB，54 MB 的主程序 exe 与 53 MB 的组件包会被拒绝。因此切成 30 MiB 分片入库，
`restore_parts.py` 按序合并并校验 SHA-256，还原结果与原件逐字节一致。

完整能力清单、目录说明、校验方式见 **[`桌面端/README.md`](桌面端/README.md)**；
版本演进与每版解决的问题见 **`桌面端/ReadMe.log`**。

---

## 移动端（Android）

把同一套批量下载能力做成安卓原生 App：命令式终端界面，批量建任务、排队下载、分片直写、
TS → MP4 无损重封装，成品直接落到系统「下载」目录。无 Gradle、无 Android Studio、
无第三方依赖，只用 `aapt2 / javac / d8 / zipalign / apksigner` 出包。

安装 `移动端/M3U8Downloader_Android_V3.apk`（允许「未知来源」并授予通知权限）后：

```
① 粘贴 m3u8 地址 → 回车      （只登记地址）
② 输入文件名     → 回车      （可省略）
③ 点 run 或输入 run          （立刻开始，不需要空行）
```

- **只有地址没文件名就 run**：不会闪退，提示是否用默认文件名（按 `y`）或直接输入文件名；
- **一批还在下、又输入下一批并 run**：自动排队，本批结束自动接续；
- **命令全部忽略大小写**；
- **退出即清理**：`exit`、返回键、最近任务划掉、强制结束四条路径都会清掉本次分片缓存与任务列表缓存。

| 项 | 值 |
| --- | --- |
| 版本 | V3（versionCode 3 / versionName V3） |
| 兼容 | Android 6.0+（minSdk 23 / targetSdk 34），小米澎湃 HyperOS / MIUI 实测 |
| 签名 | v1 + v2 + v3，V1→V3 共用同一密钥，可直接覆盖升级 |

命令表、TXT 清单格式、源码结构、构建方法见 **[`移动端/README.md`](移动端/README.md)**；
版本演进见 **`移动端/history.log`**。

---

## TXT 清单格式（两端通用）

奇数行 = 视频地址，偶数行 = 文件名，成对出现；末尾空一行隔断；下一行 = 保存目录（可空缺）。

```
https://example.com/a.m3u8      第 1 行：视频地址
第一集                          第 2 行：文件名
"D:/list/b.m3u8"                第 3 行：视频地址（本地文件，可带引号）
第二集                          第 4 行：文件名
                                （空一行隔断）
"E:/我的视频"                    下一行：保存目录（移动端会读取但忽略，固定存系统下载目录）
```

兼容 UTF-8(BOM) / UTF-16(BOM) / GBK；本地路径与保存目录均可带引号；文件名带 `.mp4`
等后缀会自动去除。

---

## 版本记录

| 端 | 日志文件 | 覆盖版本 |
| --- | --- | --- |
| 桌面端 | `桌面端/ReadMe.log` | V1 – V10 |
| 移动端 | `移动端/history.log` | V1 – V3（V2 为原 V2 与原 V3 合并记录，V3 为输入流程与排队版本） |

版本管理约定：源码头与产物文件名都带版本号；每迭代一版 `versionCode` +1；
`History/` 下按版本归档旧产物与源码快照，只移动有更新的文件，未改动的保留在主目录。

---

## 第三方组件

`N_m3u8DL-RE`（MIT）、`N_m3u8DL-CLI`、`FFmpeg` 均为各自作者的作品，遵循各自许可证；
本仓库仅做集成与分发，未修改其二进制文件。移动端为独立实现，不依赖上述任何组件。
