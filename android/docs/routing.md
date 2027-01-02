# Rain Android 分流规则

本说明对应 Rain 0.1.0 构建 57。规则随安装包提供，手机从本地读取。Rain 启动时不会抓取网站榜单、AI 目录或 MCP 注册表。

## 如何选线路

- 直连模式不使用节点。局域网和保留的本机目标优先留在本地。全局模式把其他公网连接送到当前节点。
- 规则模式先查完整主机名、国内 CDN 特例和最长域名后缀。明确的国内目标使用真实解析，明确的海外目标走当前节点。
- 对尚无明确分类、没有真实目的 IP 的主机，先应用旧版签名扩展和个人例外，然后查精确网站表。精确网站只匹配完整主机，不含上级、下级和相邻名称。
- 如果新版内置分类与已保存的个人例外冲突，例外暂停生效，原始记录保留。与内置节点方向相同的旧签名规则可以继续加载。精确网站表不会抢在有效的旧例外之前生效。
- 仍未命中的目标按真实地址、双栈解析结果和网络状态处理。普通网络下，额外分类解析有 850 毫秒上限。首次分类没有可靠国内结果时默认走节点。私人 DNS 会限制额外分类。详见[使用与隐私](usage.md)。
- 有些应用沿用开启 VPN 前缓存的公网 IP。非直连模式下，内核会对公网 TCP 443 读取最多 8 KiB 的 TLS 初始握手，限时 750 毫秒。若上层截止时间更早，按更早的时间结束。最多同时检查 32 条连接，只对人工审核的服务名恢复目标。握手数据原样转交，由应用校验证书。无法看到服务名、超时、超限、使用 IP 直连或走 UDP 443 时，没有相同的恢复保证。

## 表内数据

| 类型 | 数量 | 维护入口 |
| --- | ---: | --- |
| 国内后缀、完整主机、正则 | 108,025 / 32 / 3 | [国内补充](../core/domestic.txt)、上游分类和精确例外 |
| 海外后缀、完整主机 | 25,298 / 751 | [服务清单](../tools/services.txt)和固定上游 |
| 精确网站 | 2,897,465 | [网站筛选及压缩](../tools/websites.py) |
| 可恢复的服务名后缀、完整主机 | 565 / 295 | 已包含在海外规则内，不能重复加总 |
| 国内 IPv4 与 IPv6 合并网段 | 9,678 | [生成器](../tools/build-routes.py) |

海外方向合计 2,923,514 条域名规则。一个后缀可以覆盖多个主机。860 条 TLS 恢复规则是其中的子集。规则条数、独立网站数量和能成功完成的用户操作是不同指标。

### 国际版和国内版

| 服务 | 走节点的入口 | 保留直连或原有分类的入口 |
| --- | --- | --- |
| 千问云 | 官网、控制台、文档、国际通用及新加坡、东京、法兰克福、美国、香港推理接口 | 北京接口 `cn-beijing.maas.qwencloudapi.com` 直连，未列出的地区不推断 |
| CodeBuddy 与 ModelScope | `codebuddy.ai`、`modelscope.ai` 及各自的 `www` | `.cn` 站点和没有明确指定的同名子域仍直连 |
| 可灵 | `app.klingai.com`、`lab.klingai.com`、`api-singapore.klingai.com` | 北京接口、国内页面和其他未指定的 `klingai.com` 子域仍直连 |
| Z.ai | `z.ai`、聊天、文档和 API | `www.z.ai` 和其他未指定子域保留原策略 |
| Descript | 指定的上传、录音、素材、发布和媒体分发端点 | 不扩大其他 S3 存储桶或 CloudFront 分发地址的 TLS 恢复范围 |

[场景样例](../core/testdata/journeys.txt)覆盖 Google 搜索与登录、Play、AI 对话、IDE、模型下载、语音、视频、验证码、结账及回跳等 86 组流程。同一主机可能参与多个流程。样例中的测试子域用于验证后缀边界，不一定存在可访问的网页。

## 数据来源和筛选

1. [域名社区](https://github.com/v2fly/domain-list-community)、[国内域名](https://github.com/felixonmars/dnsmasq-china-list)和[国内网段](https://github.com/gaoyifan/china-operator-ip)提供基础分类。固定提交、摘要及许可见[生成器](../tools/build-routes.py)与[安装包声明](../app/src/main/assets/Routing-LICENSE.txt)。
2. [CrUX](https://developer.chrome.com/docs/crux/methodology) 使用[按月汇总的公开来源](https://github.com/zakird/crux-top-lists)。基础数据取 2026 年 9 至 11 月的全球和 218 个地区。接受连续三个月在某地区前十万、在至少两个地区连续三个月出现，或连续三个月在全球出现且末月在参与地区出现的 HTTPS 主机。两个地区各至少出现两个月、合计覆盖三个月的候选经标签和同域数量筛选后增加 74,158 个。另有 35,409 个业务地址在一地连续三个月出现，且同一 `.com`、`.net`、`.org` 下的主页有独立证据。只收实际出现的限定标签，不继续推导其他地址。三部分去重共 1,452,205 个精确网站。
3. 基础部分使用 2025 年 12 月至 2026 年 11 月的国内快照，按末两段域名作排除，可能保守排除部分共享后缀。自动候选还排除已有分类、常见共享托管、内网、开发环境、家用路由、热点登录、动态 DNS 和其他明确不适合的名称。
4. 从 [models.dev](https://github.com/anomalyco/models.dev) 提取 342 个提供商对应的 561 个固定 HTTPS 接口或文档地址，保留国内分类及四个待确认主机。工具目录仅接受合格 HTTPS 主页，过滤推广跳转、端口、账户信息、非主页路径和查询参数。[Harpd](https://harpd.com/data/) 只取已验证产品或索引中地址与所列域名一致的项目。前五个工具来源合并得到 13,053 个候选，净增 6,205 个精确网站。
5. 从 [MCP 官方注册表](https://modelcontextprotocol.io/registry/about) 提取 active、最新版本的 SSE 或 Streamable HTTP 元数据。只取与发布者域名相符的 HTTPS 主机名，排除临时隧道、批量子域、开发地址等。保留 41,538 个候选，净增 25,439 个。手机不会连接这些服务做检测，也不会执行注册表里的命令。数据依[注册表条款第 10 项](https://modelcontextprotocol.io/registry/terms-of-service)使用。
6. 对另行补充的 30 个地区，要求同一 HTTPS 主机在同一地区连续出现六个月，时间为 2026 年 6 至 11 月。只收 `.com`、`.net`、`.org` 的实际根域或 `www` 主页，并排除疑似本地网络、登录门户及国内服务名称。补充部分的国内排除期扩至 2025 年 1 月至 2026 年 11 月，共 23 个月、175,314 个域名族，净增 1,409,502 个网站。
7. [AIToolBuzz](https://github.com/devadigax/aitoolbuzz-dataset) 与 [AGIPicks](https://agipicks.com/data/) 分别得到 11,744 和 1,160 个候选主页，合并去重为 12,638 个。经相同的 23 个月排除和去重后净增 4,058 个。补充目录只提供自身主机，不作为新增子域的依据。
8. [人工清单](../tools/services.txt) 中 `web` 指令用于单独审核的公开学习、研究、无障碍、AI 评测及创作站点。允许网站有国内访问样本，仍需通过国内固定分类、共享托管和本地网络排除检查。56 个地址只作为精确网站，不获得 TLS 恢复能力。明确的业务接口另用 `tls-full`，禁止以整个云平台替代单独的服务地址。

### 重点服务参考

[Google 登录](https://developers.google.com/identity/gsi/web/guides/get-google-api-clientid) · [OpenAI 网络要求](https://help.openai.com/en/articles/9247338-network-recommendations-for-chatgpt-errors-on-web-and-apps) · [Claude 登录、插件与文件](https://code.claude.com/docs/en/network-config) · [Cursor 与 Grok](https://cursor.com/docs/enterprise/network-configuration) · [GitHub Copilot](https://docs.github.com/en/copilot/reference/copilot-allowlist-reference) · [Kiro](https://kiro.dev/docs/privacy-and-security/firewalls/) · [Amazon Q](https://docs.aws.amazon.com/toolkit-for-visual-studio/latest/user-guide/endpoints.html) · [Stripe.js](https://docs.stripe.com/js/including) · [Polar](https://polar.sh/docs/features/checkout/session) · [Dodo Payments](https://docs.dodopayments.com/developer-resources/react-router-adaptor)

[JetBrains AI](https://youtrack.jetbrains.com/articles/SUPPORT-A-297) · [Microsoft 365 Copilot](https://learn.microsoft.com/en-us/microsoft-365/enterprise/microsoft-365-copilot-requirements?view=o365-worldwide) · [Adobe Firefly](https://helpx.adobe.com/enterprise/kb/network-endpoints.html) · [Docker Desktop](https://docs.docker.com/desktop/setup/allow-list/) · [fal 媒体](https://fal.ai/docs/model-apis/faq)

[千问云区域接口](https://docs.qwencloud.com/docs/platform-reference/get-started/endpoints) · [Amp 网络和登录](https://ampcode.com/security) · [Greptile API](https://www.greptile.com/docs/api-reference/introduction) · [Codegen API](https://docs.codegen.com/api-reference/overview) · [Clarifai](https://docs.clarifai.com/learn/tutorials/agentic/) · [Edge Impulse](https://docs.edgeimpulse.com/tools/clis/edge-impulse-cli/data-forwarder) · [Descript 网络要求](https://help.descript.com/app-troubleshooting/how-to-resolve-network-connection-issues) · [Scenario API](https://docs.scenario.com/) · [CodeBuddy 国际版](https://www.codebuddy.ai/docs/ide/Introduction) · [ModelScope 国际站](https://www.modelscope.ai/docs/models/download) · [可灵国际服务](https://app.klingai.com/global/terms-of-service)

## 如何复现

在 `android/` 下使用 Python 3.11 或更高版本。本轮使用 CPython 3.13.13、zlib 1.3.1。压缩库版本可能影响二进制输出。普通 Gradle 构建直接读取已生成文件。

```sh
python -m unittest discover -s tools -p "test_*.py" -v
python tools/build-routes.py ../../rain-inputs --fetch --check
python tools/build-routes.py ../../rain-inputs --check
cd core
go test -tags with_gvisor,with_quic,with_utls ./...
```

带 `--fetch` 的命令按固定提交和摘要下载缺失输入，完整缓存为 1,037,358,120 字节，包含 11 份项目归档和[770 份月度快照](../tools/crux.sha256)。AGIPicks 和 MCP 的两个主机快照随源码提供，均会校验摘要。只维护或构建应用无需再次下载。缓存齐全后可离线运行 `--check`，去掉该参数才会重写表。Go 测试使用 Linux 和[构建说明](../README.md)中的工具链，部分环境测试需要专用样本。

另行刷新动态目录时，`python tools/snapshot_mcp.py ../../mcp-candidate.txt` 只生成 MCP 候选。将 AGIPicks 的公开 JSON 保存至工作目录外，再用 `python tools/snapshot_agipicks.py ../../tools.json ../../agi-candidate.txt` 提取候选。审核变动、许可和来源后再更新快照、摘要及验证样本。应用不会执行这些命令。

## 存储与核验

精确表按字节排序。每块最多 256 个主机，压缩超过 4 KiB 或解压超过 8 KiB 时二分，直到每块满足读取上限。本版有 5 组需要拆分，总计 11,324 块，最大压缩块 3,300 字节，最大解压块 8,062 字节。完整内容存放在签名 APK 的 `assets/sites.rainweb` 中，大小为 17,210,632 字节。内核用 339,539 字节的 `routes/web.idx` 定位，每条索引含末个完整主机名、偏移和校验值。四组读取器各缓存四块。缺少资源、长度不符或块损坏时，精确表不命中，继续原有判断。

完整解压内容的 SHA-256 是 `c648ac4ddb49584c789a184f6cd4bfb9df87bc4510f5cd2814cf4fa0dd98fc3b`。测试逐条核对顺序、冲突、边界、摘要和查找结果，另测损坏块、并发读、国内外入口、历史例外、双栈、TCP、UDP 及模式切换。

| 同批样本 | 主机数 | 构建 49 固定命中 | 构建 57 固定命中 | 样本用途 |
| --- | ---: | ---: | ---: | --- |
| 六个地区合并去重 | 844,481 | 26,376（3.123%） | 704,801（83.460%） | 地区留出 |
| AI 服务商公开页面 | 186 | 51（27.419%） | 160（86.022%） | 规则冻结后取样 |
| 两份 AI 目录 | 691 | 164（23.734%） | 599（86.686%） | 用于查漏 |
| Microsoft Purview | 1,196 | 70（5.853%） | 865（72.324%） | 用于查漏 |
| AIToolBuzz | 11,744 | 69（0.588%） | 11,438（97.394%） | 已参与生成 |
| 重点流程 | 1,010 | 664（65.743%） | 1,010（100%） | 人工回归，含测试子域 |

六个地区为比利时、瑞士、智利、瑞典、挪威和以色列，取 2026 年 11 月 HTTPS 主机。AI 服务商样本取 [OpenRouter 的公开元数据](https://openrouter.ai/docs/api/api-reference/providers/list-all-providers)，将 137 个提供商列出的隐私、条款及状态页 HTTPS 主机去重。不同来源可能包含相同主机。固定命中包括国内直连、海外后缀或完整主机、精确网站，不含按实际地址判断。构建 49 的重点流程中还包括 39 个直连决定，走节点的实际为 625 个。构建 57 的重点流程全部走节点。以上数字不能用来估算网站打开率、账号登录或支付成功率。
