# FeedReader 离线阅读器

```sh
npm ci
npm run build
npm test
```

将 `dist/` 下的内容完整部署到宿主同源的 `/reader/`，以 `/reader/reader.html` 为 iframe 入口。`npm ci` 安装构建依赖；安装完成后，构建与阅读均不访问 CDN。真实文稿测试只读相邻 MyFeed 仓库的 `resources/`（也支持 `resources/archived/`）。

- 宿主等到 `{ type: "ready" }` 后发送 `setArticle`。`initialScrollRatio` 范围为 `0–1`；`theme` 支持 `light`、`dark`、`system`；`fontSize` 是 CSS 像素，限制在 `12–36`。
- 后续通过 `setStyle` 调整外观、通过 `scrollToHeading` 跳转到 `headings` 回报的 `id`。`setOccluded` 接受布尔型 `occluded`，用于避免外壳弹窗下方阅读区仍可点击或聚焦。宿主负责处理 `openExternalUrl`，阅读器不会直接打开外站。
- 如果宿主也为阅读器响应设置 CSP，应允许同源脚本、样式和字体、KaTeX/Mermaid 内联排版样式，以及 `blob:` SVG 图像。页面自身禁止外网请求及嵌入 iframe 或对象；正文只保留内嵌的栅格数据图片。
- `THIRD-PARTY-NOTICES.txt` 由打包器按实际进入产物的 npm 包和版本汇总，不包含只用于构建或测试的工具。
