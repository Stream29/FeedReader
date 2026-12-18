# FeedReader

FeedReader 是为 [MyFeed](https://github.com/Stream29/MyFeed) 打造的本地 Markdown 桌面阅读器。它列出、搜索和筛选 `resources/` 中的技术文章，离线渲染代码、Mermaid 图表与 KaTeX 公式，并在未读与已归档之间移动原文件。桌面和浏览器使用同一套界面。

## 架构

```mermaid
flowchart LR
    App["feed app → Linux 默认 Chrome 应用窗口 / macOS、Windows 默认系统 WebView"]
    Web["feed web → 系统默认浏览器"]
    Shell["Compose Wasm 外壳"]
    Reader["同源 iframe：离线 DOM Markdown 阅读器"]
    subgraph Native["单文件 Kotlin/Native 宿主"]
        Host["Loopback Ktor CIO · 127.0.0.1:临时端口"]
        Assets["Kauri openEmbeddedResource"]
        Repo["Native Repository"]
    end
    App --> Shell
    Web --> Shell
    Shell <-->|"同源 postMessage"| Reader
    Shell <-->|"Typed kRPC / WebSocket"| Host
    Host --> Assets
    Assets -->|"内嵌 Wasm、JS、CSS、字体和许可证"| Shell
    Assets -->|"内嵌 reader 静态资源"| Reader
    Host --> Repo
    Repo --> Files["resources/*.md ↔ resources/archived/*.md"]
    Repo --> State["XDG_DATA_HOME/FeedReader/state.json"]
```

- `framework` 提供 Kauri 的资源读取与原生窗口；`app/shared` 定义 kRPC 接口及 DTO；`app/desktop` 实现 CLI、HTTP/kRPC 和文件索引。
- `app/frontend` 用 Compose Wasm 实现 IDEA New UI 风格的阅读工作台，通过 `HtmlElementView` 挂载同源 `reader-web`。正文是 DOM，可选中文本、在页内查找、复制代码和跳转目录；Mermaid 以 SVG 图像显示，不把图表的脚本和样式插入文章 DOM。
- 目前实测发布目标是 Linux x86-64。单文件不包含浏览器，运行时不需要 JVM 或 Node.js。Linux 的 `feed app` 默认使用已安装的 Chrome 或 Chromium；只有 `--engine=system` 才动态加载 GTK 3 和 WebKitGTK 4.1。macOS 和 Windows 默认使用系统 WebView。
- Linux Chrome 宿主参考 [Kodex `LinuxChromeApp`](https://github.com/Stream29/Kodex/blob/800dd5b1e15df8acb7127453fc5c42cae81efa5c/app/web/host/src/linuxMain/kotlin/io/github/stream29/kodex/cli/app/LinuxChromeApp.kt)（2026-11-30 核对）：采用独立进程组、临时 profile 与 Wayland 会话提示。FeedReader 的守卫还会回收脱离进程组的 Chrome 后代。

## 构建与安装

在 `FeedReader/` 下运行。构建需要 JDK、Node.js/npm（版本范围见 [`reader-web/package.json`](reader-web/package.json)），以及系统或 Kotlin/Native 工具链中的 Clang。

```sh
(cd reader-web && npm ci && npm run build)
./gradlew :app:desktop:linkReleaseExecutableLinuxX64
```

产物为 `app/desktop/build/bin/linuxX64/releaseExecutable/feed.kexe`。在 Linux 上运行以下命令即可注册到当前用户的应用列表，无需 `sudo`：

```sh
bash scripts/install-desktop-linux.sh
```

安装后，在应用列表中搜索 **MyFeed Reader**（简体中文：**MyFeed 阅读器**）。脚本会把 `~/.local/bin/feed` 链接到 Release 产物，将桌面入口安装到 `~/.local/share/applications/`。五种尺寸（48、64、128、256、512 px）的透明 PNG 从 `packaging/linux/hicolor/` 安装到 `~/.local/share/icons/hicolor/<尺寸>x<尺寸>/apps/io.github.stream29.FeedReader.png`，旧的 `scalable/apps/io.github.stream29.FeedReader.svg` 会被移除。脚本可重复运行；如移动仓库，请在新位置重新构建和安装。

在 GNOME Wayland 下，Chrome 用最初打开的 loopback URL 生成窗口标识，不包含随机端口。MyFeed 使用专属入口 `/myfeed-reader-launch` 交换一次性票据并跳转到首页，桌面入口用 `StartupWMClass=chrome-127.0.0.1__myfeed-reader-launch-Default` 匹配窗口，不会认领其他应用的 `/launch` 窗口。从旧版升级时，重建 Release 后请重新运行安装脚本，同步更新桌面入口。

`feed app --engine=system` 的 WebKitGTK 窗口仍通过 `app_id=io.github.stream29.FeedReader` 直接匹配同名 `.desktop` 文件。两种匹配方式指向同一个桌面入口和 Dock 图标；网页和 Chrome 应用窗口也可使用内嵌的同款 64×64 和 192×192 PNG favicon。

## 日常使用

| 命令 | 行为 |
| --- | --- |
| `feed app` | Linux 默认打开独立的 Chrome 应用窗口；macOS / Windows 默认打开系统 WebView。关闭窗口后停止本地服务。 |
| `feed app --engine=system` | 使用系统 WebView（Linux 为 WebKitGTK，macOS 为 WKWebView，Windows 为 WebView2）。 |
| `feed app --engine=chrome` | 显式选择独立的 Chrome 应用窗口（仅 Linux）。关窗或按 `Ctrl+C` 后回收 Chrome 子进程、删除临时 profile 并停服。 |
| `feed web` | 打开系统默认浏览器；宿主在前台运行，按 `Ctrl+C` 停服。 |
| `feed web --no-open` | 不打开浏览器，只在终端打印一次性启动 URL，由本机浏览器打开。 |
| `feed --licenses` / `feed --help` | 打印内嵌第三方许可证或命令帮助，不启动服务。 |

文章目录的优先级为 `--feed-dir <目录>` → `MYFEED_DIR`（直接指向文章目录）→ 当前 MyFeed 工作区的 `resources/` → `~/ACodeSpace/push/MyFeed/resources/`。目录根下的 `.md` 为未读，`archived/` 下的 `.md` 为已归档。没有 YAML frontmatter 的文章也可阅读；标题优先取第一个一级标题，日期可从文件名前缀提取。

Linux 按 `google-chrome` → `google-chrome-stable` → `chromium` → `chromium-browser` 的顺序查找浏览器。可用 `FEEDREADER_CHROME` 指定可执行文件名或路径（不附加命令行参数）。找不到浏览器会报错，不会自动切换 WebView。Chrome 使用权限为 `0700` 的专属临时 profile，不读取日常浏览器 profile。

### 阅读工作台

- 顶栏显示当前文章，提供翻篇、归档、原视频、字号、主题、「专注」和「全屏」按钮。全屏时工具栏布局不变；点击「退出全屏」返回。正文从顶栏下方延伸到底部状态栏，没有额外工具栏；亮色为 `#FFFFFF`，暗色为 `#1E1F22`。
- 左侧「文章」提供搜索、未读/已归档切换和排序；「筛选」按分类、标签和作者过滤。右侧「目录」可跳到 H1–H4 章节；「信息」显示文章元数据，点击标签可筛选。
- 再点一次激活的工具条入口，或点面板标题栏的 `—`，即可收起该侧。拖动内侧分割线调整宽度，宽度会保存。专注模式只保留顶栏、状态栏与两侧窄工具条，再点一次「专注」恢复之前的面板。
- 状态栏显示连接情况、当前列表篇数、筛选、阅读进度和字号。

## 安全边界

- HTTP 与 kRPC 只监听 `127.0.0.1` 上的临时端口。HTTP 校验 `Host`；WebSocket 握手还校验 `Origin`。一次性启动票据换取 `HttpOnly; SameSite=Strict` Cookie；不要分享启动 URL。
- 外壳的 CSP 只授权同源脚本、Wasm 编译和本地 kRPC；阅读器 iframe 只加载同源脚本，不允许网络连接，不依赖 CDN。Markdown 转换结果通过白名单清洗；外链只可由用户主动通过受控 RPC 打开 `http` / `https` 地址。
- 文件访问限定在文章目录及其 `archived/`，拒绝路径穿越与符号链接逃逸。归档原子重命名，不覆盖同名文件、不改正文；阅读进度和偏好写在 `$XDG_DATA_HOME/FeedReader/state.json`，未设置时使用 `~/.local/share`。

## 验收

```sh
(cd reader-web && npm run build && npm test)
./gradlew :framework:linuxX64Test :app:shared:linuxX64Test :app:frontend:linuxX64Test :app:desktop:linuxX64Test :app:desktop:linkReleaseExecutableLinuxX64
readelf -d app/desktop/build/bin/linuxX64/releaseExecutable/feed.kexe | grep NEEDED
node scripts/smoke-web-headless.mjs
bash scripts/smoke-app-sway.sh
```

- [Web](scripts/smoke-web-headless.mjs) 和 [App](scripts/smoke-app-sway.sh) 冒烟脚本均可接收一个自定义二进制路径。默认从 Release 目录读取二进制；每次将它和四篇真实文章（Mermaid、KaTeX、无 frontmatter、已归档）复制到 `/tmp`，使用独立的 `XDG_DATA_HOME`，退出后删除副本。
- Web 需要 Node.js 22.4+ 和 `google-chrome`，使用 `feed web --no-open` 和 Chrome `--headless=new`。App 还需要 `sway`、`swaymsg`、`grim`、`jq`、`ffmpeg`、`setsid`、`timeout`、`ps`、`awk`、`stat`、GTK 3 和 WebKitGTK 4.1。脚本在同一个私有无头 Sway 会话中依次测试默认 Chrome（SwiftShader）和 `--engine=system`（Mesa llvmpipe），为每个引擎使用独立的阅读状态目录；不连接用户桌面或复用用户的浏览器配置。
- Gradle 的语料测试可用 `FEEDREADER_TEST_CORPUS` 指向预先复制的 `resources/`（含 `archived/`），不设时只读扫描本机 MyFeed 语料。

### 实测矩阵（2026-11-30，Linux x86-64）

| 门禁 | 结果 |
| --- | --- |
| `reader-web` | `npm run build` 成功，`npm test` **12/12 通过**。 |
| Release 单文件链接 | 通过。`feed.kexe`：45,099,336 字节（43.01 MiB）；SHA-256：`226445cbfc83ec98e2f39e69f4783c1b63988995e4d559be22496ac3d4fce23b`。 |
| ELF 运行时依赖 | `readelf -d` 的 `NEEDED` 项不含 GLib、GTK 3 或 WebKitGTK 4.1。 |
| CLI 与内嵌许可 | `--help` 显示 Linux 默认使用 Chrome、其他平台默认使用系统 WebView；`--licenses` 输出五组内嵌许可声明。 |
| Gradle `linuxX64Test` | **92/92 通过**：`framework` 13、`app:shared` 15、`app:frontend` 22、`app:desktop` 42。覆盖引擎选择、Chrome 参数、临时 profile 权限、整组进程回收和 URL 参数隔离；只读扫描 388 篇隔离测试语料（350 未读、38 已归档，由 Git 快照和合成文章组成）。 |
| Headless Chrome 158.0.8127.88 | 通过。两种 favicon 在有效会话中均返回 `200`、`Content-Type: image/png`，且解码尺寸与声明一致。点击「专注」使 iframe 宽度 **798 → 1368 → 798 px**；点击完成侧栏独立收起/恢复、搜索、翻篇及同 inode 归档/取消归档。主页面和 iframe 均不拦截原有全局按键；排序和 Mermaid 放大弹窗仍能用 `Escape` 关闭。未捕获异常和 CSP 违规均为 0，`SIGINT` 后退出 0 并释放端口。 |
| Headless Sway 1.11 / 默认 Chrome 158.0.8127.88 | 通过（窗口标识修复前）。首篇正文渲染并通过 kRPC 保存进度，`grim` 捕获 1440×900 非黑截图。`SIGINT` 后关窗并退出 0，子进程树和 `0700` 临时 profile 均已清理。 |
| 同一 Headless Sway 会话 / `--engine=system`、WebKitGTK 2.52.6 | 通过。Wayland `xdg_shell` 窗口报告 `app_id=io.github.stream29.FeedReader`、标题为 `MyFeed Reader`；首篇渲染并保存进度，`grim` 捕获 1440×900 非黑截图。`SIGINT` 后关窗并退出 0，隔离会话及临时文件已清理。 |
| Linux 用户级桌面安装 | 重装通过，桌面入口和五种 PNG 图标均为 `0644`，旧 SVG 已删除。已安装入口的 `desktop-file-validate` 退出 0，应用数据库已刷新。用户主题目录没有 `index.theme`，跳过 GTK 图标缓存刷新；在带 `index.theme` 的临时 HOME 中验证了缓存生成。 |
