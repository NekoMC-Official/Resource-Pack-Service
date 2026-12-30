# Resource Pack Service

> 按通道合并本地资源包，在 Paper、Folia 和 Fabric 服务端统一发布、推送和撤回。

[![CI](https://github.com/NekoMC-Official/Resource-Pack-Service/actions/workflows/ci.yml/badge.svg)](https://github.com/NekoMC-Official/Resource-Pack-Service/actions/workflows/ci.yml)
[![Auto Release](https://github.com/NekoMC-Official/Resource-Pack-Service/actions/workflows/auto-release.yml/badge.svg)](https://github.com/NekoMC-Official/Resource-Pack-Service/actions/workflows/auto-release.yml)
[![CodeQL](https://github.com/NekoMC-Official/Resource-Pack-Service/actions/workflows/codeql.yml/badge.svg)](https://github.com/NekoMC-Official/Resource-Pack-Service/actions/workflows/codeql.yml)
[![License: MIT](https://img.shields.io/badge/license-MIT-blue.svg)](LICENSE)

[![Minecraft](https://img.shields.io/badge/Minecraft-26.3-62b47a)](https://www.minecraft.net/)
[![Paper / Folia](https://img.shields.io/badge/Paper%20%7C%20Folia-26.3-4caf50)](https://papermc.io/software/folia)
[![Fabric](https://img.shields.io/badge/Fabric-26.3-dbd0b4)](https://fabricmc.net/)
[![Java](https://img.shields.io/badge/Java-25-orange)](https://adoptium.net/)
[![Rust](https://img.shields.io/badge/Rust-2024-b7410e)](https://www.rust-lang.org/)

Resource Pack Service：别的插件只管交出自己的 zip；合并、版本、缓存、下载、推送、回执，交给这一个插件统一处理。

## 目录

- [为什么需要它](#为什么需要它)
- [特性](#特性)
- [性能（实测）](#性能实测)
- [安装](#安装)
- [快速开始](#快速开始)
- [配置](#配置)
- [命令与权限](#命令与权限)
- [给插件作者：登记资源包来源](#给插件作者登记资源包来源)
- [合并规则](#合并规则)
- [关于「增量更新」](#关于增量更新)
- [内置下发](#内置下发)
- [社区资源包与受控发行](#社区资源包与受控发行)
- [从源码构建](#从源码构建)
- [目录结构](#目录结构)
- [文档](#文档)
- [贡献](#贡献)
- [许可](#许可)

## 为什么需要它

现代客户端可同时加载多个服务端包。每个包需要稳定的 UUID，切服时也要明确哪些包由本服务负责撤回。

| 做法 | 结果 |
| --- | --- |
| 每个插件自己 `setResourcePack` | 覆盖式推送可能清掉其它包 |
| 手动合并成一个 zip | 每次任一来源更新都要重打、重传，漏文件、忘版本是常态 |
| 本插件 | 来源自动发现、分层合并、内容寻址、内置下载与推送|

## 特性

**合并内核：按次世代思路重写**

- 不把每个来源解压成几千个文件再压回去：直接读 zip 中央目录，没改动的条目按原始 deflate 字节搬过去，真冲突的 JSON 才重写。
- 大包不虚：单条 stored 条目上限 1 GiB，高清材质与 4K 图集不用为了合并再压一遍。
- 40 万条目、270 MB 级输入 1 秒内出包；来源索引上限 50 万条。
- 相同输入逐字节相同，sha1 稳定。
- 来源被整体替换会被发现（扫描后校验文件身份），写出先落临时文件再原子替换，失败保留上一版。

**跑起来之后**

- 来源变了自动重建，轮询在后台。
- 自带下载出口：ETag / 304、并发窗口、出口限速；挤爆了直接 503，不会把线程堆死，也不会把带宽打满。
- 自带推送：进服延迟推、内容变化按策略推；批量走队列和自适应窗口，退服立刻释放槽位，可选包下载失败时默认重试一次。
- 回执全记：加载成功、拒绝、下载失败；必装包被拒绝或加载失败就断开。
- 常驻合并会话：反复构建时复用同一个合并器进程，省掉每次启动的开销。

**生态**

- 其它插件实现 `PackSource` 注册即可，不接触任何宿主类型。
- `/rps check` 顺手帮你揪出第二个偷偷 `setResourcePack` 的插件。
- 社区包按「已安装插件」受控发行，PR 自动校验、预览、出索引。

## 性能（实测）

| 档 | 条目 | ResourcePackManager 2.4.14 | 本插件 | 倍数 | 峰值内存（RPM → 本插件） |
| --- | ---: | ---: | ---: | ---: | ---: |
| W1（3 源 / 270 MB） | 469 | 3,018 ms | **147 ms** | **20.6×** | 139 MB → 12.6 MB |
| W2（40 源 / 86 MB） | 12,161 | 15,147 ms | **108 ms** | **141×** | 386 MB → 26.8 MB |
| many20k | 19,601 | 25,292 ms | **67 ms** | **380×** | 384 MB → 15.5 MB |
| s7（高重叠） | 5,063 | 18,790 ms | **127 ms** | **149×** | 375 MB → 25.6 MB |

**提醒**

性能优势只在「多来源 + 大体积」时成立。只有一个来源、包本身几 MB，和同语言的插件拉不开表里的差距——这种场景用谁都一样快，不必为了性能换插件。

真正值得换的是这几种情况：十几个插件各带一份材质，包动辄几百 MB，每次更新都得人工合并，合一次全服卡好几分钟。

## 安装

| 服务端 | 产物 | 放到 | 配置 |
| --- | --- | --- | --- |
| Paper / Folia 26.3 | `resource-pack-service-<版本>.jar` | `plugins/` | `plugins/ResourcePackService/config.yml` |
| Fabric 26.3（仅服务端） | `resource-pack-service-fabric-<版本>.jar` | `mods/` | `config/resource-pack-service/config.yml` |

两个版本共用同一套配置键（`provider` / `merge` / `delivery` / `sources` / `watch` / `push` / `community`），
文档里的配置示例两边通用。

> Release 附件按构建平台命名，当前自动发行只产出 `linux-x86_64`（内置 Linux 合并器）。
> Windows / macOS 服务端请按[从源码构建](#从源码构建)在目标平台打包。

### Paper / Folia

1. 把 `resource-pack-service-<版本>.jar` 放进服务端 `plugins/`（文件名不影响加载，带版本号便于核对）。
2. 启动一次，生成 `plugins/ResourcePackService/config.yml`。插件名是无空格的 `ResourcePackService`
   （Paper 26.x 拒绝带空格的描述符）；首次启动会把旧目录 `plugins/Resource Pack Service` 的内容自动迁移过来。
3. 按需改下载出口与来源，然后 **COLD 重启**（Bukkit 插件不支持热装）。
4. 确认 `server.properties` 里这两项为空：

   ~~~properties
   resource-pack=
   resource-pack-id=
   ~~~

   原版会在配置阶段抢先推旧包；`resource-pack-id` 还会派生第二个 UUID，导致客户端装两份。

Paper 版没有任何 `depend` / `softdepend`，可以单独存在。只要同目录没有第二个会
`setResourcePack` 的插件，它就是唯一出口。

### Fabric（仅服务端）

1. `mods/` 里放 `resource-pack-service-fabric-<版本>.jar`，外加 Fabric API
   （26.3 用 `fabric-api-0.167.0+26.3` 或更新版本）。
2. 需要 Fabric Loader 0.20.1+。Kotlin 运行时、内核与 `rps-pack` 合并器都嵌在 mod 里，
   服务端不用另装前置；玩家侧什么都不用装（`environment: "server"`）。
3. 首次启动生成 `config/resource-pack-service/config.yml`，默认模板与 Paper 版共用，键名与语义完全一致。
4. `server.properties` 的 `resource-pack=`、`resource-pack-id=` 同样留空。
5. 社区包按**已加载的 mod id** 判断是否适用（对应 Paper 侧的插件判断）；Bukkit 的插件认领事件在
   Fabric 上没有等价物，`community-bind` 相关能力不提供，远程索引与手工 `sources` 正常可用。

### 下载地址怎么定

默认开启内置 HTTP：

~~~yaml
delivery:
  http:
    enabled: true
    bind: 0.0.0.0
    port: 25580
    path: /pack/merged.zip
    public-url: ""
~~~

- 单机或同网段：保持 `public-url` 为空，服务会按监听地址拼出 `http://<ip>:25580/packs/default/<sha1>.zip`。
- 公网 / NAT / 反向代理：填**完整可访问地址**，例如
  `public-url: "https://mc.example.com/pack/merged.zip"`。地址须为 HTTP(S) 绝对地址，反向代理需转发 `/packs/`。服务会把末尾的兼容路径换成摘要路径，保留代理前缀和查询串。
- 只用 CDN 或对象存储：把 `http.enabled` 设为 `false`，只填 `public-url`；推送仍然可用，
  需自行将 `output.dir` 下的 `packs/<channelId>/<sha1>.zip` 同步到对应地址，并管理旧文件和缓存失效。启用内置出口时，监听失败会导致发布失败，即使设置了公网地址。

## 快速开始

~~~yaml
sources:
  - id: "base"
    enabled: true
    path: "packs/base.zip"
    priority: -100
    namespaces: ["example"]

community:
  enabled: true
  dir: "plugins/ResourcePackService/community"
  priority: 0
  remote:
    enabled: true
    index-url: "https://nekomc-official.github.io/Resource-Pack-Service/community-index.json"
~~~

`path` 相对服务端根目录。`priority` 越大越靠上层；同一路径冲突时上层覆盖下层。
同优先级按登记顺序入层，后登记的在上；`policy: first` 时反过来保留先登记的。
`namespaces` 只用于 `/rps list` 展示与冲突提示，不改变合并结果。

改完执行：

~~~text
/rps reload
/rps status
/rps list
/rps diff
~~~

## 配置

### 通道和跨服撤包

没有 `channels` 时只启用 `default`。顶层 `sources` 与社区来源进入默认通道，显式 `channels.default.sources` 会替换顶层来源列表。其它通道只读取自己的 `sources` 和 API 登记。

~~~yaml
channels:
  extra:
    enabled: true
    required: true
    announce-required: false
    push-mode: force
    prompt: "下载附加资源"
    description: "附加资源"
    pack-icon: "packs/extra.png"
    sources:
      - {id: layer, path: packs/extra.zip, priority: 10}
reconcile:
  managed-channels: [default, extra, seasonal]
~~~

- ID 匹配 `[a-z0-9_-]+`。`default` 常驻。通道继承 `provider` 和 `push.mode`，可单独改写上例各项及 `reject-message`。通道显式设置 `required` 时，未写的 `announce-required` 跟随该值。
- 客户端资源包列表显示的描述和图标可分别用 `channels.<name>.description` 和 `channels.<name>.pack-icon` 设置。省略或填 `null` 时继承全局值。描述填 `""` 会写入空描述，图标填 `""` 会关闭本通道覆写，恢复来源图标。两项均须为字符串，类型错误时拒绝重载并保留旧配置。
- 进服时每个已发布的非空通道都推送。受管通道还没有可用包时先撤回旧 UUID，首建成功后再补推给仍在线的玩家。示例中本服未启用 `seasonal`，会按它的 UUID 撤包。返回启用了该通道的服务器会重新收到它。只把本服务负责的 ID 放入托管清单，清单本身不会创建通道。
- UUID 默认由 UTF-8 字符串 `rps:channel:<id>` 经 `UUID.nameUUIDFromBytes` 生成。可设 `channels.extra.uuid`。其它服务器只需在 `reconcile.managed-channels` 改用映射，例如 `{default: "", extra: "b8c72f14-8cab-45c5-b55a-c40d2e014410"}`。空串沿用本地配置或确定性 UUID。全网同名通道应使用相同 UUID，不同 ID 不得共用 UUID。
- `/rps reload` 校验配置后增删通道。遇到非法配置（如 ID、UUID、策略或地址无效）时拒绝重载并保留原配置。下线会撤掉原 UUID，清空来源会关闭该通道下载并撤包。普通命令面向 `default`，玩家可用 `/rps push @extra` 重新加载附加包。
- 通道之间独立发布，`priority` 只控制同一通道内的合并顺序。需要确定覆盖次序的来源应放在一起。

### provider

| 键 | 默认 | 说明 |
| --- | --- | --- |
| `provider.required` | `false` | 设为 `true` 后，若玩家拒绝资源包、下载或加载失败，或地址无效，服务端会按 `reject-message` 断开连接。客户端提示由 `announce-required` 和玩家的资源包设置决定 |
| `provider.announce-required` | 跟随 `required` | 是否把「必需」标记随包发给客户端。`true`：即使档位为「已禁用」也会弹必装框（Proceed / Disconnect），拒绝时客户端先用它自己的文案断开；`false`：一律可选（Yes/No），拒绝后由 `required` 决定是否断开 |
| `provider.prompt` | 空 | 下载界面显示的一句提示 |
| `provider.reject-message` | 内置文案 | `required` / `announce-required` 生效且客户端拒绝时的断开原因，MiniMessage；留空使用内置自解释文案 |

### merge

| 键 | 默认 | 说明 |
| --- | --- | --- |
| `merge.protect-paths` | `[]` | 按 ZIP 路径区分大小写匹配整文件竞争，拒绝反斜杠，`*` 可跨目录。示例 `["assets/*/items/*.json", "assets/*/models/*.json"]` |
| `merge.protected-conflict` | `warn` | `warn` 报出路径和来源后继续原有策略，`error` 在覆盖前拒绝。相同内容仍去重 |
| `merge.target-format` | 未设置 | 如 `97`，校验每个来源与产物的 `pack.mcmeta` 都覆盖指定主版本。按主、次版本求交集，缺失或不兼容时拒绝发布 |
| `merge.policy` | `override` | 路径冲突策略：`override` / `strict` / `first` |
| `merge.rust.binary` | `bin/rps-pack` | 合并器路径；留空或不存在时用 jar 内置的那份 |
| `merge.rust.timeout-ms` | `60000` | 单次合并超时，最小 5000 |
| `merge.json-merge` | `true` | 是否合并 lang / sounds.json（按 key 深合并）与 font / atlases（数组拼接），均限 `assets/<ns>/` 下的同名 JSON |
| `merge.protect.mode` | `off` | 结构混淆：`off` / `light`。light 会让 7-Zip、Windows 解压打不开，python 能列出条目但读内容报错；客户端与 `jar` 仍可读，不是加密 |
| `merge.protect.salt` | `rps-pack` | 混淆盐；同盐同输入得到完全相同的字节 |
| `merge.pack-format` | `auto` | `auto` 取所有子包都能接受的交集；也可写具体格式号 |
| `merge.max-bytes` | `104857600` | 合成包大小上限，超过则本次构建失败并保留上一版 |
| `merge.description` | `NekoMC 统一资源包` | 写进 `pack.mcmeta` 的 description |
| `merge.pack-icon` | `""` | 本地 PNG 路径，如 `"server-icon.png"`。留空沿用来源包的图标 |
| `output.dir` | `merged` | 相对服务端根目录，存放摘要文件、兼容文件 `merged.zip` 与条目清单 |
| `startup.serve-before-ready` | `false` | 首次发布前内置 HTTP 返回 503。开启后允许通过兼容路径读取上次的文件 |

图标路径与 `sources[].path` 一样从服务端根目录解析。图标必须是该目录内可读的普通文件，绝对路径也受此限制。禁止 `..` 路径段、符号链接和 Windows 重解析点，即使目标仍在根目录内。文件须为非空 PNG，最多 1 MiB（1,048,576 字节），宽高相等且每边为 1 至 512 像素。文件缺失、越界、不可读或格式不符时只告警，继续按来源图标规则合包。替换图标后执行 `/rps reload` 或重建，即使文件大小和修改时间不变也会重新检查内容。

### community

| 键 | 默认 | 说明 |
| --- | --- | --- |
| `community.enabled` | `true` | 是否加载社区资源包目录 |
| `community.dir` | `plugins/ResourcePackService/community` | 社区包目录，内含 `manifest.json` 与各包 zip |
| `community.priority` | `0` | 社区包的层序偏移，叠加在各包自己的 `priority` 上 |
| `community.minecraft` | 空 | 服务端 Minecraft 版本；空表示不额外限制，由各包的 `minecraft` 范围决定 |
| `community.pack-format` | 跟随 `merge.pack-format` | 服务端资源包格式。留空时若 `merge.pack-format` 是具体数字就沿用，否则为 `0`；`0` 表示不按格式过滤 |
| `community.remote.enabled` | `false` | 是否定时拉取 Pages 索引并按需下载社区包 |
| `community.remote.index-url` | Pages 索引地址 | `community-index.json` 的完整 URL |
| `community.remote.interval-minutes` | `60` | 索引检查间隔，最小 5 分钟 |
| `community.remote.timeout-ms` | `30000` | 单次 HTTP 请求超时，1000–300000 |
| `community.remote.max-pack-bytes` | `67108864` | 单个社区包的大小上限 |
| `community.remote.require-https` | `true` | 拒绝非 HTTPS 的索引与包地址 |
| `community.remote.pin-sha1` | 空 | 固定索引内容的 SHA-1 / SHA-256，防止索引被替换 |

### 下发与推送

| 键 | 默认 | 说明 |
| --- | --- | --- |
| `delivery.join-delay-ticks` | `1` | 进服后延迟多少 tick 推送 |
| `delivery.status-feedback` | `true` | 是否把加载/拒绝结果回显给玩家 |
| `delivery.fanout.max-concurrent` | `64` | 同时在途的推送上限（窗口上限），1–1024 |
| `delivery.fanout.jitter-ms` | `1500` | 进服推送的随机抖动上限，0–10000 |
| `delivery.fanout.retry` | `1` | 单次推送失败后的重试次数，0–3（间隔 5 秒） |
| `delivery.fanout.ramp` | `true` | 按失败率自动升降窗口：每 5 秒检查、样本 ≥8 才生效（>2% 减半、<1% +25%）；关闭时直接用上限 |
| `delivery.http.enabled` | `true` | 是否启动内置 HTTP 出口 |
| `delivery.http.bind` | `0.0.0.0` | 监听地址 |
| `delivery.http.port` | `25580` | 监听端口；`0` 表示随机端口（启动日志会打印实际值） |
| `delivery.http.path` | `/pack/merged.zip` | 基础下载路径；开启水印后不再对外 |
| `delivery.http.variant-path` | `/pack/v/` | 按玩家变体的路径前缀，后接变体 SHA-1 |
| `delivery.http.public-url` | 空 | 完整公网地址；填了优先使用 |
| `delivery.http.max-concurrent` | `64` | 同时在途的下载上限，1–256；占满时新请求直接 503 + `Retry-After: 1` |
| `delivery.http.egress-kbps` | `0` | 出口全局限速（KB/s），0–10000000；0 表示不限，开启后在途超时放宽到 1 小时 |
| `delivery.watermark.mode` | `off` | `off` 或 `comment`；开启后每个玩家拿到带 EOCD 注释的独立变体 |
| `delivery.watermark.secret` | 空 | HMAC 密钥；留空自动生成 `watermark.secret` |
| `delivery.watermark.ledger-max-bytes` | `8388608` | 台账大小上限，超过后轮转为 `.1`，最小 1024 |
| `watch.enabled` | `true` | 是否轮询来源文件 |
| `watch.interval-seconds` | `60` | 轮询间隔，最小 5 |
| `push.mode` | `notify` | 内容变化后：`none` 只落盘 / `notify` 提示玩家 / `force` 强制重推 |
| `push.notify-message` | 见默认配置 | MiniMessage，默认带 `/rps push` 可点击提示 |

`push.mode` 只在要求公告且内容变化时生效。相同内容重复构建会跳过重推，避免玩家白白重下整包。

`delivery.fanout.*` 作用于进服推送、内容变化后的批量推送，以及 `/rps push` 的全体路径（含控制台无参形式）：
普通推送会跳过已加载同一 SHA-1 的玩家，退服立即释放窗口，在途超过 120 秒记为失败；
`push.mode: force` 与手动全体推送保留目标 SHA-1，不跳过已加载玩家。`/rps push <玩家>` 单人推送仍直接发包。

开启 `delivery.watermark.mode: comment` 后，所有推送路径都先解析出该玩家的变体地址再下发，基础路径返回 404；关闭时走各通道摘要地址，字节与开销都不变。

### `provider.required` 的作用范围

`provider.required` 是**全局开关**：对所有来源、所有玩家、所有推送路径（进服、内容变化通知、
`/rps push`、API `push`）一起生效，与是哪个插件登记了来源无关，也不存在「只对某个包必装」的配置。

| `push.mode` | 构建后发现内容变化 | 与 `required` 的关系 |
| --- | --- | --- |
| `none` | 只落盘，不通知也不重推 | 玩家下次进服仍会推送，客户端提示由 `announce-required` 决定 |
| `notify` | 给在线玩家发 `push.notify-message`，玩家自己点提示重载 | 同上 |
| `force` | 内容变化后排队重推所有在线玩家 | 只表示「立即重推」；不会把包标成必需，服务端按 `provider.required` 处理拒绝与失败 |

`required: false` 时，玩家拒绝后只是记录 `DECLINED`，**下次进服仍会再推一次**（服务端不保存
「永不再推」的标记）；`required: true` 时拒绝或失败会在玩家线程上按 `provider.reject-message` 断开，
下次进服同样会再推。

## 命令与权限

| 命令 | 作用 | 权限 |
| --- | --- | --- |
| `/rps` | 显示可用命令 | `rps.use` |
| `/rps status` | 当前版本、sha1、下载地址、构建状态、下发方式、推送队列 | `rps.status` |
| `/rps list` | 已登记来源、优先级、命名空间 | `rps.list` |
| `/rps build` | 立即触发一次合成 | `rps.build` |
| `/rps reload` | 重载配置并重新合成 | `rps.reload` |
| `/rps push` | 玩家给自己重载；控制台推全部在线玩家 | `rps.use`（玩家自助） |
| `/rps push <玩家>` | 给指定玩家推送 | `rps.push` 或 `rps.admin` |
| `/rps check` | 检查下载地址、`server.properties`、其它插件的疑似推送配置 | `rps.check` |
| `/rps diff` | 对比本次与上次的条目差异 | `rps.diff` |
| `/rps conflicts` | 看材质、模型、方块状态等冲突；`all` 查看语言、声音、字体、图集 | `rps.use` |
| `/rps rejected [条数]` | 最近的玩家资源包状态（谁、何时、状态、sha1 前 8 位） | `rps.status` |
| `/rps who <sha1>` | 按资源包 SHA-1 反查是发给哪个玩家的 | `rps.admin` |
| `/rps community` | 查看社区目录、已纳入数量与远程索引状态 | `rps.community` |
| `/rps community update` | 立即拉取一次远程索引并按需下载 | `rps.community` |

`rps.use` 默认对所有玩家开放，因为默认提示语里的「点这里重新下载」需要玩家能执行
`/rps push`。其余节点默认 `op`，可用权限插件逐项分配；`rps.admin` 是
`build` / `reload` / `push` / `check` 的集合。

## 给插件作者：登记资源包来源

依赖本插件的 API（编译期 `compileOnly`）。服务已提供下面这个接口，你只需要实现它：

~~~java
package moe.nekomc.resourcepack.api;

public interface PackSource {
    String id();                            // 通道内唯一，建议 "插件名/用途"
    java.nio.file.Path file();              // 每次构建时读取的 zip
    int priority();                         // 越大越靠上层
    default boolean enabled() { return true; }
    default String sha1() { return null; }  // null 表示由服务计算
    default java.util.List<String> namespaces() { return java.util.List.of(); }
    default String version() { return ""; } // 仅用于展示，不参与合并顺序
}
~~~

注册与注销：

~~~java
import java.nio.file.Path;
import java.util.List;
import moe.nekomc.resourcepack.api.PackSource;
import moe.nekomc.resourcepack.api.ResourcePackService;

ResourcePackService service = getServer().getServicesManager()
        .load(ResourcePackService.class);

PackSource source = new PackSource() {
    public String id() { return "myplugin/cosmetics"; }
    public Path file() { return getDataFolder().toPath().resolve("pack.zip"); }
    public int priority() { return 100; }
    public List<String> namespaces() { return List.of("myplugin"); }
};

service.register(source);
// onDisable: service.unregister("myplugin/cosmetics");
~~~

- `register` 会立即触发一次异步重建；来源文件还没生成时构建会失败并保留上一版，
  等文件就绪后再调一次 `service.rebuild(false)` 即可。
- `unregister(id)` 后同样会重建。插件 `onDisable` 里记得注销。
- 动态来源覆盖同 ID 的配置来源，注销后恢复配置来源。非空白 `sha1()` 必须与实际文件匹配，大小写不限。
- `batch(upserts, removals)` 一次更新多个来源并触发一次静默重建。两个集合都为空时返回 `false`，不重建。重复 ID、同时增删同一 ID 或缺少路径会整批拒绝。未登记的 ID 不会删除配置来源。
- `batchAndRebuildAsync(upserts, removals, forcePush)` 返回覆盖本批更新的发布结果。两个集合都为空时，`false` 直接返回当前快照，`true` 仍请求重建并按策略公告变化。登记成功后若合并失败，保留登记以供修正后重建。
- `register`、`unregister`、`invalidate` 和 `rebuild(false)` 静默重建。`rebuild(true)` 或 `forcePush=true` 按 `push.mode` 处理内容变化。同轮请求只要有一个要求公告就会启用公告。
- 最后一个有效来源移除后，服务切入空态并向在线玩家撤回该通道的包，即使关闭公告也会撤回。
- 只合并本地 zip；远程 URL 请先下载到本地再注册。
- 未启用 `merge.target-format` 时，zip 可以不带 `pack.mcmeta`：没有就视为不限制 `pack_format`，条目照常合入。
  带了则参与格式交集计算。命名空间放 `assets/<你的命名空间>/`，避免与他人撞车。
- 通过 `service.channel("extra")` 获取 `moe.nekomc.resourcepack.api.PackChannel`。`channelIds()` 返回不可变快照，非法、未配置或禁用的 ID 抛出 `IllegalArgumentException`。旧调用仍操作 `default`。

不写代码的接入方式、目录打包、远程 URL、冲突处理，见 [docs/integration.md](docs/integration.md)。

### 运行时状态、构建结果与事件

这组接口只增不改，旧实现类不需要改动即可编译。异步方法叫 `rebuildAsync`，因为 Java
不能只按返回类型重载已有的 `rebuild(boolean)`。

~~~java
ResourcePackService service = getServer().getServicesManager()
        .load(ResourcePackService.class);

// 发起重建并等待结果；同一时刻只跑一次，重复请求会合并到下一轮。
BuildResult built = service.rebuildAsync(true).join();
if (built.ok() && built.empty()) {
    getLogger().info("当前无可下发的资源包");
} else if (built.ok()) {
    getLogger().info("包已更新: " + built.sha1() + " v" + built.version()
            + " (" + built.entryCount() + " 项, " + built.bytes() + " 字节)");
} else {
    getLogger().warning("构建失败: " + built.error());
}

// 非空快照的地址指向当前基础包，开启水印时客户端使用单独的变体地址。
BuildResult current = service.snapshot();
String lastError = service.lastError();     // 成功时为 null

// 每个玩家的状态；未知或已离线玩家返回 UNKNOWN，不会返回 null。
PackStatus status = service.status(player.getUniqueId());
String loadedSha1 = service.hashOf(player.getUniqueId());
~~~

监听状态变化：

~~~java
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import moe.nekomc.resourcepack.api.PackStatusEvent;

public final class PackListener implements Listener {
    @EventHandler
    public void onPackStatus(PackStatusEvent event) {
        // 事件在该玩家的 Folia 实体调度器上触发；这里只做轻量记录。
        getLogger().info(event.playerId() + " -> " + event.status());
    }
}
~~~

以 `BuildResult.ok()` 判断发布是否成功。异步构建在内置 HTTP 切换后完成，合并失败时保留上一次发布的快照并填写 `error`。撤回时即使状态写盘失败也会封闭内置下载，调用方应在排除故障后重试。
`revision()` 每次发布递增，缓存命中时保持不变。`version()` 只在内容变化时递增。
`BuildResult` 保留原有七参和十参构造器。反射调用请按参数类型签名查找构造器，避免依赖枚举顺序。当前 record 有十二个组件，使用解构模式时需相应更新。

`BuildResult` 和 Paper 的 `PackStatusEvent` 都提供 `channel()` 与 `packUuid()`，`includedSources()` 是来源 ID 到实际 SHA-1 的只读映射。
`empty()` 表示已发布空态，地址和摘要为空串、条目数和字节数为零，来源映射为空。
客户端回执只包含通道 UUID 和状态。同一连接上每个通道分别等待自己的回执，期间的重推和撤包只保留最新请求。
旧包返回终态后，服务忽略旧结果，撤回旧包并执行最新请求。等待超过 240 tick（正常约 12 秒）时，
必装模式会提示玩家重连并断开连接，可选模式会继续执行最新请求。
`PackStatusEvent` 不参与取消，描述的是客户端已经返回的回执。

下游插件需要编译期依赖时，直接用插件 jar 即可：`moe.nekomc.resourcepack.api` 下的接口、
record 与事件（`ResourcePackService`、`PackChannel`、`BuildResult`、`PackStatus`、`PackStatusEvent`、`PackSource`）
都已经打进插件本体，不再单独发行 API jar。

~~~kotlin
dependencies {
    compileOnly(files("libs/resource-pack-service-<版本>.jar"))
}
~~~

Release 只提供这一个 jar：编译期当依赖，运行期放进服务端 `plugins/`，两者是同一个文件。

## 合并规则

1. 来源按 `priority` 升序排列，低优先级先入层，高优先级后入层。
2. 同一路径：
   - sha1 相同 → 去重，只留一份；
   - 不同 → `override` 取最高层；`first` 取最低层；`strict` 直接失败并报冲突。
3. 可合并 JSON：`assets/<ns>/lang/*.json`、`assets/<ns>/sounds.json` 按键深度合并；
   `assets/<ns>/font/*.json`、`assets/<ns>/atlases/*.json` 的数组按「高层在前」拼接并去重。
4. `pack.mcmeta` 不复制任何一份，统一重建：`pack_format` 取所有子包都能接受的交集，
   `description` 优先用通道描述，否则用 `merge.description`。
5. 有效的自定义图标直接覆盖根目录 `pack.png`，不受冲突策略和保护路径影响。没有覆写时取含图标的最高层，来源都没有图标时不添加。
6. 输出条目按路径升序、时间戳固定为 1980-01-01，保证相同输入逐字节相同。

## 关于「增量更新」

Minecraft 原版协议没有资源包增量下载：客户端只会对整包发一次 GET，没有 Range、
没有 delta、没有断点续传。`setResourcePack` 的 sha1 参数只用于「本地已有同 hash 的包
就跳过下载」。因此能做的只有三件事：

1. **内容寻址**：sha1 不变就不重推，玩家不会重复下载。
2. **把高频变更挪出包外**：配方、进度、函数放 datapack；需要频繁换外观的用
   `custom_model_data` 预留材质槽，而不是每次重打整包。
3. **压体积**：合并时去重、压缩纹理、删掉未引用的文件。

`/rps conflicts` 默认只列材质、模型、方块状态等会直接影响外观的冲突，`/rps conflicts all`
再看语言、声音、字体与图集；完整明细落在 `plugins/ResourcePackService/conflicts.json`。
`/rps diff` 给出条目级变化，用来判断这次改动是否值得让全服重下；`merge.max-bytes`
防止误把大文件塞进来。真正的增量只能靠客户端 mod，服务端插件做不到。

## 内置下发

- `PackHttpServer` 提供当前摘要路径、兼容路径或按玩家变体路径，支持 `ETag` 与 `304 Not Modified`；
  摘要地址可缓存一年。切版后旧摘要地址、空态下该通道的下载地址均在源站返回 404，已下载或已缓存的副本无法远程收回。非 GET/HEAD 返回 405。开启水印后基础路径也返回 404，只发变体。下载占槽受 `delivery.http.max-concurrent` 约束，
  线程池窗口与有界队列分离，超载直接拒绝连接而不是无限排队。
- `PackPusher` 监听 `PlayerJoinEvent`，按 `delivery.join-delay-ticks` 在该玩家的
  Folia 实体调度器上使用与 Fabric 一致的稳定通道 UUID 推送资源包。
- 监听 `PlayerResourcePackStatusEvent`：成功、拒绝、下载失败、无效地址分别记录；
  `provider.required: true` 时拒绝或失败会在玩家调度器上断开，避免在主线程碰实体。
- 内容变化后按 `push.mode` 处理在线玩家：
  - `none`：只更新文件与状态；
  - `notify`：发一条可点击的提示，玩家自己执行 `/rps push`；
  - `force`：排队对所有在线玩家重推。

本插件不监听其它插件的推送，也不与它们协商。若同目录还有插件直接
`Player#setResourcePack`，后发者会覆盖前一个包——这是客户端行为，服务端无法仲裁。
`/rps check` 会扫描 Paper 的 `plugins/*/config.yml` 与 Fabric 的 `config/*.toml`
里疑似 `resource-pack` / `pack-url` / `send-on-join` 的配置并给出警告。

### 按玩家水印（可选）

```yaml
delivery:
  watermark:
    mode: comment      # off 或 comment
    secret: ""         # 留空自动生成，换密钥后旧变体无法重算
    ledger-max-bytes: 8388608
  http:
    variant-path: /pack/v/
```

开启后每个玩家拿到的 zip 只在 EOCD 注释上不同：32 字节里带 UUID 哈希与 HMAC。
变体不落盘，下载时流式拼出来；SHA-1 靠前缀摘要 clone 计算，每个玩家 O(1)。
台账写在 `plugins/ResourcePackService/watermarks.tsv`，用 `/rps who <sha1>` 反查。
它证明「服务端发过这份字节」，不是防破解，也不阻止拿到地址的人下载。

## 社区资源包与受控发行

`packs/` 是社区资源包目录。每个子目录一个包，并且必须声明它和哪个插件、以什么关系绑定：

~~~text
packs/
└── seasonal/
    ├── pack.yml          # 元数据，不会打进客户端 zip
    ├── pack.mcmeta
    ├── pack.png          # 可选图标
    └── assets/<namespace>/...
~~~

绑定字段是扁平 YAML，不接受嵌套：

| 字段 | 作用 |
| --- | --- |
| `plugin` | 绑定的插件 id；standalone 写 `universal` |
| `relation` | `official` / `addon` / `patch` / `integration` / `standalone` |
| `release` | `auto` / `manual` / `none` |
| `also` | `integration` 同时服务的其它插件 |
| `variant` / `default` | 同一插件的互斥变体组与默认项 |
| `version` | 内容版本；包内文件有实质变化时递增，便于审计与排查 |
| `minecraft` | 兼容的 Minecraft 版本范围，支持空格 AND、逗号 OR；留空表示不限 |
| `requires` | 依赖插件的版本范围，运行期按已安装插件版本判断 |
| `priority` | 合并层序，越大越靠上 |

- 提 PR：`pack-pr` 用基础分支的脚本校验目录、绑定字段、路径穿越、大小与条目数，生成预览目录，
  把绑定表、sha1、冲突与未纳入原因写进置顶评论；PR 代码不会被执行。
- 合并进 `main`：不会因为「多了一个包」就自动发行。`auto-release` 先做发行计划：新增的
  `release: auto` 包必须由维护者手动触发一次并在 `force_packs` 里点名批准；只新增包、没有代码变更时
  发行计划返回 `false`，后续构建与发布步骤全部跳过。代码有变更时只发行插件 jar，不生成
  `community-packs.zip`、不部署 Pages；包也有变更或 `force_packs` 点名时才走资源包发行。
  已有包被删除或改为 `release: none` 时，发行计划会把索引标为需要更新，并发布一个可能为空的索引。
- 离线使用：从 Release 下载 `community-packs.zip`，解压到插件数据目录下的 `community/`：

  ~~~text
  plugins/ResourcePackService/community/
  ├── manifest.json
  ├── additional.zip
  ├── base.zip
  └── ...
  ~~~

  每个包的文件名必须是 `<id>.zip`，`manifest.json` 里的 `packs` 记录每个包的 `plugin`、
  `relation`、`version`、`minecraft`、`format_min` / `format_max` 等字段。
- 托管索引：Auto Release 会把本次已批准的资源包同步发布到 GitHub Pages，索引地址为
  `https://nekomc-official.github.io/Resource-Pack-Service/community-index.json`。
  索引里的 `file` 是相对路径，指向内容寻址的 `objects/<sha1>.zip`。
- 远程消费：把 `community.remote.enabled` 设为 `true`（默认关闭）。服务端会定时拉取索引，
  先按本机已安装插件与 Minecraft 版本筛选，有效的 `community.pack-format` 非 0 时再按包格式过滤；
  随后按 sha1 增量下载到社区目录，只有全部下载与校验都通过才整体切换到新清单，
  任一环节失败都保留旧清单与旧包。`/rps community update` 可立即检查一次。

社区包不需要写进 `sources`。服务启动、`/rps reload` 以及插件启停时都会重新计算绑定：
只纳入声明插件已安装并启用的包，`addon` / `patch` 还要求同插件的 `official` 也在候选里，
`integration` 要求主插件与 `also` 里每个插件都满足条件。被跳过的包与原因会写进日志，
`/rps status` 与 `/rps list` 可核对。

详见 [packs/README.md](packs/README.md) 与 [docs/ci.md](docs/ci.md)。

## 从源码构建

需要 JDK 26、Rust（`cargo` 在 PATH，或位于 `~/.cargo/bin`）：

~~~bash
./gradlew build
~~~

产物：

- `paper/build/libs/resource-pack-service-<版本>.jar`：Paper / Folia 插件。
- `fabric/build/libs/resource-pack-service-fabric-<版本>.jar`：Fabric 服务端 mod，
  内含 `:core`、Kotlin 运行时、SnakeYAML 与同一份 `rps-pack`。

两个文件名都带 Gradle `version`（CI 用 `-Pversion=` 注入，本地缺省 `0.1.0`）。
每个产物都是**单个 jar**：`moe.nekomc.resourcepack.api` 接口已打在本体内，不再有独立的 api jar，
也不再保留 plain jar。

`rps-pack` 按构建机平台选一份塞进 jar（Windows / Linux / macOS × x86_64 / aarch64）。
**在 Windows 上打的包内置的是 Windows 合并器，不能直接部署到 Linux 服务端**；
跨平台发布请在目标平台本地构建，或手动触发 `release.yml` 的 linux / windows 矩阵
（Auto Release 创建的 tag 不会自动触发它）。

没有 `cargo` 时 Java 部分仍能编译，但 jar 内没有合并器，运行时会报「合并器不可用」
并保留上一版；发布用的 jar 必须在有 Rust 的机器上打。

## 目录结构

~~~text
core/src/main/java/moe/nekomc/resourcepack/
  api/          对外标准 API（纯 JDK 类型）
  core/ delivery/ merge/ pack/   引擎配置、状态存储、合并器调用、来源注册表、冲突扫描
  platform/     ConfigSource / Scheduler / PlayerRef / PackDelivery 端口
core/src/main/kotlin/moe/nekomc/resourcepack/
  command/ config/ core/ merge/ pack/ watch/   编排层，不依赖任何服务端平台
paper/src/main/{java,kotlin}/moe/nekomc/resourcepack/
  ResourcePackServicePlugin.java   Paper 入口、服务注册、生命周期
  platform/     Bukkit / Folia 适配（配置、调度、玩家、命令桥）
fabric/src/main/java/moe/nekomc/resourcepack/fabric/
  RpsFabricMod.java       Fabric 入口（DedicatedServerModInitializer）
  FabricPlatform.java     PackHost + CommandHost 实现
  FabricPackDelivery.java 发包、回执状态、必装断开
  mixin/                  回执钩子（ServerCommonPacketListenerImpl）
rust/rps-pack/            Rust 合并器与集成测试
tools/packs.py            社区资源包校验、打包、bundle 与索引生成
packs/                    社区资源包
~~~

## 文档

- [docs/design.md](docs/design.md)：架构、契约、合并语义、里程碑与风险
- [docs/integration.md](docs/integration.md)：四种接入方式与冲突处理
- [docs/ci.md](docs/ci.md)：CI、发布、部署与社区资源包流水线
- [packs/README.md](packs/README.md)：社区资源包规范
- [CONTRIBUTING.md](CONTRIBUTING.md)：DCO、分支、测试与评审

## 贡献

采用 DCO 1.1，提交时加 `-s`：`git commit -s`。不需要签 CLA。细节见
[CONTRIBUTING.md](CONTRIBUTING.md)。

`main` 已开启分支保护：PR 合并前必须由仓库管理者（见
[.github/CODEOWNERS](.github/CODEOWNERS)）审核通过，并通过 CI 与 CodeQL；禁止强制推送与删除分支。

## 许可

[MIT](LICENSE)，Copyright (c) 2026 Sakana07X。

第三方材质、模型、音效的版权仍归各自作者；把资源包放进本仓库或对外分发前，
请确认你拥有相应许可。
