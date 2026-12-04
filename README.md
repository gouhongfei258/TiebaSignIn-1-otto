<div align="center"> 
<h1 align="center">多站签到助手（贴吧 / 看雪 / 恩山 / WorkBuddy）</h1>
<a href="https://github.com/gouhongfei258/TiebaSignIn-1-otto/issues"><img alt="issues" src="https://img.shields.io/github/issues/gouhongfei258/TiebaSignIn-1-otto?color=green"></a>
<a href="https://github.com/gouhongfei258/TiebaSignIn-1-otto/stargazers"><img alt="stars" src="https://img.shields.io/github/stars/gouhongfei258/TiebaSignIn-1-otto?color=yellow"></a>
<a href="https://github.com/gouhongfei258/TiebaSignIn-1-otto/network/members"><img alt="forks" src="https://img.shields.io/github/forks/gouhongfei258/TiebaSignIn-1-otto?color=orange"></a>
<a href="https://github.com/gouhongfei258/TiebaSignIn-1-otto/blob/master/LICENSE"><img alt="license" src="https://img.shields.io/github/license/gouhongfei258/TiebaSignIn-1-otto?color=ff69b4"></a>
<a href="https://github.com/gouhongfei258/TiebaSignIn-1-otto"><img alt="code size" src="https://img.shields.io/github/languages/code-size/gouhongfei258/TiebaSignIn-1-otto?color=blueviolet"></a>
</div>

# 简介

在原有贴吧签到的基础上，扩展成多站点签到工具：一次运行，并发完成**百度贴吧、看雪论坛、恩山论坛**的签到，并把汇总结果推送到微信。

此外还移植了 **WorkBuddy**（国内版 + 国际版）的签到与成长任务：国内版自动完成签到、成长任务、小程序链式任务、互动玩法并回读奖励；国际版跑每日活跃链并只读核对等级任务。WorkBuddy 的结果只写日志，不额外推送。

所有站点都只需要填写浏览器里已有的登录凭证（`BDUSS` / `Cookie` / 刷新令牌），不需要账号密码，也不需要打码平台。

# 支持站点

| 站点 | 需要的凭证 | 签到方式 |
|-|-|-|
| 百度贴吧 | `BDUSS` | 手机端接口，最多 200 个贴吧 |
| 看雪论坛 `bbs.kanxue.com` | `KANXUE_COOKIE`（可选 `KANXUE_CSRF`） | `user-signin.htm` 接口 |
| 恩山论坛 `www.right.com.cn` | `ENSHAN_COOKIE` | Discuz + erling_qd 签到插件（含 WAF 处理） |
| WorkBuddy 国内版 `www.workbuddy.cn` | `WORKBUDDY_REFRESH_TOKEN` | 签到 + 成长任务 + 小程序链式任务 + 互动玩法（含领奖回读） |
| WorkBuddy 国际版 `www.workbuddy.ai` | `WORKBUDDY_INTL_TOKENS` | 每日活跃链（探测 / 领取 / 上报 / 保活 / 网页会话），等级任务只读 |

只配置其中一部分也可以，未配置的站点会自动跳过。

> **精易论坛（`bbs.ijingyi.com`）已移除。** 该站点对 GitHub Actions 的出口 IP 一律返回
> `301` 并跳回自身，页面、`POST` 页面、签到接口全部被拦，换 Cookie / 换 UA / 换入口均无效，
> 代码层面无法绕过。相关实现保留在 `task/JingyiTask.java`，日后站点放开限制可重新启用。

# 使用方法

## 1. fork 本项目

### 必须检查的仓库设置

1. Settings -> Actions -> General -> Workflow permissions：保持默认的 **Read** 就够——workflow 只读代码、不回写任何文件。

2. 确保仓库没有被 Archived（Settings -> General -> Danger Zone: Archive repository）。

## 2. 准备各站点凭证

### 百度贴吧 BDUSS

在网页中登录上贴吧，然后按下 `F12` 打开调试模式，在 `cookie` 中找到 `BDUSS`，并复制其 `Value` 值。

![](./assets/获取BDUSS.gif)

### 看雪论坛 Cookie

浏览器登录 `https://bbs.kanxue.com/`，同样复制整条 `Cookie`（关键是 `bbs_sid`、`bbs_token` 等）。

`csrf_token` 一般是自动获取的：签到接口会自己读页面。如果推送提示 `csrf_token 校验失败`，再手动补一个：

1. 登录后打开签到页面，`F12` -> Elements，搜索 `csrf_token`；
2. 把它的值填到 Secrets 的 `KANXUE_CSRF`。

### 恩山论坛 Cookie

浏览器登录 `https://www.right.com.cn/forum/`，复制整条 `Cookie`（关键是 Discuz 的 `xxxx_auth`、`xxxx_saltkey`、`xxxx_sid`）。

### WorkBuddy 凭据（国内版 / 国际版是两套）

WorkBuddy 有两个**互不通用**的站点，凭据也分两个变量。认名字里的 `INTL`（international）就是国际版；
国内版那个变量名沿用上游脚本命名，没有 `CN` 前缀，容易误会：

| 环境变量 | 站点 | 格式（每行一个账号） |
|-|-|-|
| `WORKBUDDY_REFRESH_TOKEN` | **国内版** `www.workbuddy.cn` | `手机号:AT:RT` |
| `WORKBUDDY_INTL_TOKENS` | **国际版** `www.workbuddy.ai` | `备注\|token\|uid\|refresh_token` |

`workbuddy.ai` 的令牌在 `workbuddy.cn` 刷不了，反之亦然；粘错了只会得到 `401` 或 `token format error`。

两个令牌都靠上游项目 [WorkBuddy-Daily](https://github.com/L0NE-6/WorkBuddy-Daily) 的两个登录脚本获取：
它们直接调官方插件登录接口，由服务端下发明文 AT / RT，不受客户端本地加密的影响。

```bash
git clone https://github.com/L0NE-6/WorkBuddy-Daily.git
cd WorkBuddy-Daily
pip install requests
```

#### 国内版：`workbuddy_login.py`（手机号 + 短信验证码）

```bash
python workbuddy_login.py            # 交互式：输入手机号 -> 收验证码 -> 输入验证码
python workbuddy_login.py --verify   # 登录后再用 RT 试刷一次，确认真的能用
```

脚本调 `POST /v2/plugin/login/send-sms` 和 `POST /v2/plugin/login/token`（`login_method: phone`），
输出前会校验 AT 的 `typ=Bearer`、RT 的 `typ=Offline`、签发域是否 `*.codebuddy.cn/auth/realms/copilot`，
不合格就拒绝生成环境变量行，避免把坏凭据带进主流程。最后打印一行：

```
13800138000:eyJhbGciOi...:eyJhbGciOi...
```

（三段：手机号、AT、RT，英文冒号分隔；多个账号就写多行。）

> **先核对账号**：手机号登录只会登进「该号码绑定的那个账号」。号码没绑在你平时用的账号上，
> 拿到的会是另一个账号——令牌有效但数据是空的。把 AT 解出来的 `sub` 和桌面端 auth 文件里的
> `account.uid` 比一下，对不上就是拿错了。

解析比较宽松，下面几种都能识别：

+ `手机号:AT:RT` —— 推荐
+ `AT:RT` —— 漏写手机号，会从 AT 里反解
+ `手机号:RT` —— 只有 RT，首次运行立刻续期换出 AT
+ 单个 token —— 按 JWT 的 `typ` 自动判断是 AT（Bearer）还是 RT（Offline）

> 必须有 RT 才能长期运行：AT 一般几小时到几天就过期，脚本靠 RT 每 10 天（或 AT 快过期时）
> 自动续期，并把轮换后的新 RT 写进 `wb_state/wb_refresh_tokens.json`。只给 AT 也能跑，但过期就得重新贴。
> 续期会让服务端**轮换** RT——旧的当场作废，新的才是有效的。
>
> ⚠️ **这个文件是明文令牌，只能留在本机。** `.gitignore` 已忽略 `wb_state/`，workflow 也不会把它提交回仓库
> ——公开仓库里出现这个文件就等于把账号令牌公开发布。
>
> 因为 Actions 每次运行都是干净容器，轮换出来的新 RT 没地方保存，所以 workflow 里设了
> `WORKBUDDY_SKIP_REFRESH=1`：CI 只使用、不续期，Secret 里那份就不会被自己刷废。
> RT 有效期约 **30 天**，到期前重跑一次 `workbuddy_login.py` 换一份新的填回 `WORKBUDDY_REFRESH_TOKEN` 即可。
> 本机运行时不需要这个开关，自动续期照常生效。

#### 国际版：`workbuddy_intl_login.py`（设备授权，适合 GitHub / Google / X 登录）

国际版账号大多是纯 OAuth（GitHub、Google、X），没有手机号可收短信，所以走设备授权流程：

```bash
python workbuddy_intl_login.py              # 打印链接并尝试自动打开浏览器
python workbuddy_intl_login.py --no-open    # 只打印链接，不自动开浏览器
python workbuddy_intl_login.py --timeout 600
python workbuddy_intl_login.py --refresh '备注|AT|uid|RT'   # 以后手动续期
```

三步走：`POST /v2/plugin/auth/state?platform=workbuddy-ai` 拿 `state` 和 `authUrl` →
浏览器里用 GitHub 登录并授权 → 每秒轮询 `GET /v2/plugin/auth/token?state=...`
（返回码 `11217` 表示「还在等你授权」）。拿到令牌后再调 `/v2/plugin/login/account` 取 uid 和昵称，
`refresh_token` 大约一年有效。最后打印一行：

```
main|eyJhbGciOi...|uid-xxxx|eyJhbGciOi...
```

竖线分隔，多账号换行或 `&` 分隔。后三段都可省：只有 `token`、`备注|token`、`备注|token|uid` 都能跑，
`uid` 不填会从 token 的 `sub` 自动取。单账号也可以用兜底变量 `WORKBUDDY_TOKEN`。

> 只给 AT 时按短期令牌使用，带上 `refresh_token` 才会自动续期。

#### 备选：从桌面端 auth 文件里取（只对旧客户端有效）

认证文件在 `C:/Users/你的用户名/AppData/Local/CodeBuddyExtension/Data/Public/auth/`：

+ 国内版客户端写 `workbuddy-desktop.info`（`auth.domain` = `www.workbuddy.cn`）
+ 国际版客户端写 `workbuddy-desktop-ai.info`（`auth.domain` = `www.workbuddy.ai`）——
  `-ai` 指的就是 `www.workbuddy.ai` 这个站点，**不是「新版」的意思**

文件里 `auth.accessToken` / `auth.refreshToken` 是两串令牌，`account.uid` 是账号 uid。
**但 5.6.2 起默认开启 AtRestEncryption**，这两处不再是明文，而是
`{"$wbEncrypted":1,"envelope":"eyJzdWl0ZSI6..."}` 信封：外层那串 `eyJ...` 是 base64 的
`{"suite":1,"keyId":...,"nonce":...,"authTag":...,"ciphertext":...}`，解 AES-GCM 的密钥只驻留在
客户端进程内存 / 系统凭据库里，**拷出来直接用会得到 401**。判断方法：文件里出现 `$wbEncrypted` 就是加密的。

所以除非你装的是 5.6.1 或更早版本（那时是明文 JSON），否则请用上面两个登录脚本。
实在要抓明文，也可以挂 mitmproxy / Fiddler：客户端发消息时请求头里的 `Authorization: Bearer eyJ...`
就是 AT，令牌刷新请求的响应体里有 `refresh_token`。

## 3. 将凭证添加到仓库的 Secrets 中

Settings -> Secrets and variables -> Actions -> New repository secret：

Name | 必填 | 说明
-|-|-
`BDUSS` | 否 | 贴吧 BDUSS
`KANXUE_COOKIE` | 否 | 看雪论坛 Cookie
`KANXUE_CSRF` | 否 | 看雪 csrf_token，一般留空
`ENSHAN_COOKIE` | 否 | 恩山论坛 Cookie
`WORKBUDDY_REFRESH_TOKEN` | 否 | WorkBuddy 国内版凭据，每行一个 `手机号:AT:RT`
`WORKBUDDY_INTL_TOKENS` | 否 | WorkBuddy 国际版凭据，每行一个 `备注\|token\|uid\|refresh_token`
`SCKEY` | 否 | PushPlus 的 token，用于微信推送（WorkBuddy 的结果不推送，只写日志）
`SIGN_PROXY` | 否 | 网络不通时走的代理，形如 `host:port`

至少配置一个站点，否则程序只会打印一行提示后退出。

## 4. 开启 actions

默认 `actions` 是处于禁止的状态，需要手动开启。

![](./assets/开启actions.gif)

## 5. 第一次运行 actions

+ 自己提交一次 `push`。

将 `run.txt` 中的 `flag` 由 `0` 改为 `1`

```patch
- flag: 0
+ flag: 1
```

![](./assets/运行结果.gif)

## 成功了

每天早上 `6:30` 将会自动进行签到。

# 本地运行

```shell
# 方式一：环境变量
export BDUSS=xxxx
export KANXUE_COOKIE="xxxx=1; yyyy=2"
export ENSHAN_COOKIE="xxxx=1; yyyy=2"
export SCKEY=xxxx
# WorkBuddy（可选）：国内版一行一个「手机号:AT:RT」，多账号换行分隔
export WORKBUDDY_REFRESH_TOKEN="13800138000:eyJhbGciOi...:eyJhbGciOi..."
# WorkBuddy 国际版（可选）：备注|token|uid|refresh_token
export WORKBUDDY_INTL_TOKENS="main|eyJhbGciOi...|uid-xxx|eyJhbGciOi..."
mvn -B compile exec:java -Dexec.mainClass="top.srcrs.Run"
```

也支持命令行直接传参（两种写法可以混用，`key=value` 会覆盖环境变量）：

```shell
# 兼容旧版的写法：第一个参数 BDUSS，第二个参数 SCKEY
mvn -B compile exec:java -Dexec.mainClass="top.srcrs.Run" -Dexec.args="xxxx sckey"

# 键值写法
mvn -B compile exec:java -Dexec.mainClass="top.srcrs.Run" \
  -Dexec.args="bduss=xxxx jingyi=xxxx kanxue=xxxx csrf=xxxx enshan=xxxx sckey=xxxx"
```

可用的键：`bduss`、`kanxue`、`csrf`、`enshan`、`sckey`。

# 输出示例

```
---------- 百度贴吧 开始签到 ----------
-----第 1 轮签到开始-----
还剩 12 贴吧需要签到
...
[成功] 百度贴吧：共 12 个贴吧，成功 12，失败 0（耗时 68 秒）
---------- 看雪论坛 开始签到 ----------
[已签到] 看雪论坛：今天已经签过了（耗时 1 秒）
---------- 恩山论坛 开始签到 ----------
[成功] 恩山论坛：签到成功，获得 3 积分（耗时 2 秒）

========== 签到结果 ==========
[成功] 百度贴吧：共 12 个贴吧，成功 12，失败 0
[已签到] 看雪论坛：今天已经签过了
[成功] 恩山论坛：签到成功，获得 3 积分
------------------------------
共 3 个站点，正常 3，失败 0
```

# 注意事项

+ **PushPlus 现在要求实名认证**。未实名的账号调用发送接口会返回 `905`，日志里会打印
  「账号未实名认证，需先在 pushplus 个人中心完成认证才能发消息」，去认证一下即可。
  免费额度约每天 5 条，一天一条签到汇总够用。其它常见返回码：`903` token 不对、
  `900` 请求过于频繁被临时限制、`403` 开放接口 IP 未授权。

+ **Cookie 会过期**，一般几周到几个月。推送里出现「Cookie 已失效」时，重新复制一次即可。

+ **网络类失败会有明确原因**。以前只显示 `HTTP -1`，分不清是超时还是站点拒绝，现在会写成
  「连接超时（30 秒内未能建立连接…）」「域名解析失败」「TLS 握手失败」「连接被拒绝或重置」等，
  并且连接层失败会自动重试 5 次（间隔 2、4、8、16 秒，总计约 30 秒），
  每次重试都会重新解析 DNS，避免一直连同一个失效 IP。连续失败时会打印该域名解析到的所有 IP。

+ **网络类失败会有明确原因**。以前只显示 `HTTP -1`，分不清是超时还是站点拒绝，现在会写成
  「连接超时（30 秒内未能建立连接…）」「域名解析失败」「TLS 握手失败」「连接被拒绝或重置」等，
  并且连接层失败会自动重试 5 次（间隔 2、4、8、16 秒，总计约 30 秒），
  每次重试都会重新解析 DNS，避免一直连同一个失效 IP。连续失败时会打印该域名解析到的所有 IP。

+ **Actions 的出口 IP 可能被站点拒绝**。GitHub runner 用的是 Azure 机房 IP，个别论坛会按来源 IP
  直接拦截。如果某个站点持续失败，先看失败文案：
  - 「连接超时 / 连接被重置」→ 网络层问题，配置 `SIGN_PROXY` 走中转即可；
  - 「返回 403 / 412」→ WAF 规则拦截（不是封 IP），换 UA 或等一段时间可能恢复；
  - 「返回 301 且 Location 指回自身」→ 站点按来源 IP 拒绝，换 Cookie、换 UA、换入口、加重试
    都无效，只能更换出口网络（这就是精易论坛被移除的原因）。

+ **恩山论坛前面有 WAF**。站点可能返回两种拦截页：
  - JS 挑战（写入 `https_ydclearance`）：程序会自己解析并重试，不需要处理；
  - 阿里云滑块验证：无法在无头环境通过，推送里会提示「被站点 WAF 拦截」，换个网络环境或稍后重试。

+ **重定向由程序自己跟随**。部分站点的 WAF 会用「302 回原地址 + 下发 Cookie」的方式做挑战，
  交给 HttpClient 自动跟随会被判定为循环并抛 `CircularRedirectException`。现在每一跳都会把
  响应里的 `Set-Cookie` 合并进下一次请求，带上 Cookie 重试后通常能直接通过；确实走不出去时
  也不会抛异常，而是明确报「站点返回 302 重定向且未能跳转成功，多半是 WAF 挑战未通过」。

+ 贴吧签到失败时程序会自动重试 5 轮（每轮间隔 5 分钟），所以贴吧任务最坏情况下要跑 20 多分钟，这是原有逻辑。

+ **三个站点是并发执行的**，整体耗时约等于最慢的那个（通常就是贴吧）。并发日志每行前面带 `[站点名]` 前缀，方便区分来源；贴吧在轮次之间等待时只有它自己静默，其它站点早就跑完了。

+ 站点返回的文案会被原样带进推送，如果某个站点改版，看日志里对应的 `formhash` / `csrf_token` 那几行最容易定位问题。

# 目录结构

```
src/main/java/top/srcrs
├── Run.java                    程序入口：组装任务 -> 依次执行 -> 汇总推送
├── core/SignTask.java          签到任务接口
├── domain
│   ├── Config.java             环境变量 / 命令行参数
│   ├── Cookie.java             贴吧 BDUSS 容器
│   └── SignResult.java         单站点签到结果
├── task
│   ├── TiebaTask.java          百度贴吧
│   ├── JingyiTask.java         精易论坛（已停用，见上文说明）
│   ├── KanxueTask.java         看雪论坛
│   ├── EnshanTask.java         恩山论坛
│   └── WorkBuddyTask.java      WorkBuddy（国内版 + 国际版）
├── workbuddy                   WorkBuddy 实现
│   ├── WbHttp.java             HTTP 封装（不校验证书 / 不走环境代理 / SSE）
│   ├── WbJwt.java              本地解 JWT（uid / 昵称 / 类型 / 有效期）
│   ├── WbAccount.java          账号对象（备注 / AT / RT / 脱敏展示）
│   ├── WbTokenStore.java       令牌池：自举 / 自动续期 / 落盘
│   ├── WbEvents.java           埋点事件与指纹（桌面 / web / 小程序三套口径）
│   ├── WbTasks.java            任务快照 / 批量接受 / 领奖回读 / 终态计分
│   ├── WbCheckin.java          签到、签到活动读数、每日活跃、积分与用量
│   ├── WbChat.java             网页会话与 SSE 真实对话
│   ├── WbMini.java             小程序链式任务 Tasks_1~7
│   ├── WbPlay.java             互动玩法（抽奖 / 盲盒 / 旅行 / 兑换 / 补签 / 礼包 / 徽章）
│   ├── WbIntl.java             国际版每日活跃链与只读等级任务
│   ├── WbTime.java             北京时间（Actions 的 runner 是 UTC）
│   └── WbLog.java              日志接口
└── util
    ├── EnshanWaf.java          恩山 WAF 的 JS 挑战解析
    ├── Html.java               formhash / 提示信息提取
    ├── Http.java               通用 HTTP 封装
    ├── Cookies.java            Cookie 解析与合并
    ├── PushPlus.java           微信推送
    ├── Request.java            贴吧专用请求（旧）
    └── Encryption.java         MD5
```

# WorkBuddy 说明

## 国内版做了什么

一次运行按下面的顺序推进，重复运行只补缺口、不重复领取：

1. **Token 续期**：距上次刷新超过 10 天、或 AT 将在 7 天内过期时自动续期，并立刻写回 `wb_state/wb_refresh_tokens.json`；
2. **查询**：剩余积分（含到期提醒）、用量、等级 / 签到连签 / 活跃连签 / 能量；
3. **任务快照**：一次读桌面 / 小程序 / 等级三套任务列表，合并成 `已完成 / 待领奖 / 可执行 / 未解锁 / 未下发`；
4. **接受任务**：批量 accept → 逐项解析结果 → 前置依赖补救（如先领养首只 Buddy）→ 未落账逐个重试；
5. **签到**：先查活动状态，确认在活动期且今日未签才领取，成功与否都回读连签与累计积分；
6. **每日活跃**：上报 `chat_request_send` 点亮热力墙，只有热力图真的计分才写本地完成标记；
7. **云端任务**：GLM-5.2 / 和 AI 聊天 5 次 / 夜猫子 / 和平精英主题 / 体验资料库 / 发现应用 / 桌面端对话（指纹上报）/ 尝鲜热门技能（指纹上报）；
8. **小程序链式任务**：`Sequential_Tasks_1~7`，未解锁时打印解锁日期；
9. **互动玩法**：抽奖、盲盒、Buddy 信息、派猫猫旅行、连登兑换、补签卡、礼包补偿、徽章；
10. **领奖回读**：按进度补领，只认「回执带奖励」或「回读 claimed」，不拿配置值冒充到账。

## 国际版做了什么

探测活动 → 领取每日奖励 → 活跃上报（并回读连登天数）→ 保活对话 → 网页会话 → 等级任务只读核对 → 积分前后差值。
国际版官方 provider 标记 `growth:false`，没有可验证的等级任务结算协议，因此**不发送**任何成长事件；
只有服务端已经 `completed/claimed` 时才处理领奖。

## 可调的环境变量

变量 | 默认 | 说明
-|-|-
`WORKBUDDY_REFRESH_TOKEN` | 空 | **国内版**凭据，每行一个 `手机号:AT:RT`（详见上文）
`WORKBUDDY_INTL_TOKENS` | 空 | **国际版**凭据，每行一个 `备注\|token\|uid\|refresh_token`
`WORKBUDDY_TOKEN` | 空 | 国际版单账号兜底变量（`WORKBUDDY_INTL_TOKENS` 为空时生效）
`WORKBUDDY_TASKS` | 空（全跑） | 白名单，逗号分隔：`checkin` `travel` `lottery` `redeem` `gift` `makeup` `badges` `blindbox` `buddy_info` `desktop`，也可直接写任务代号
`WORKBUDDY_SKIP_TASKS` | 空 | 黑名单，命中即跳过
`WORKBUDDY_SKIP_REFRESH` | 空 | 设为 `1` 时跳过令牌续期（workflow 里默认开启：CI 无持久化位置，续期会把 Secret 里的 RT 刷废）
`WORKBUDDY_MP_GAP` | 45 | 小程序对话判据的间隔秒数（上游有反作弊，连发会被整体回滚）
`WORKBUDDY_MAKEUP_MAX_PER_RUN` | 1 | 每轮最多补签几张
`WORKBUDDY_STATE_DIR` | `wb_state` | 令牌池 / 去重状态目录
`WORKBUDDY_BENEFIT_STATE` | `wb_state/workbuddy_benefit_state.json` | 礼包 / 补偿的本地防重文件
`WORKBUDDY_INTL_MODELS` | 官方四个免费模型 | 国际版保活与网页会话的模型链

> 想只留签到和旅行：`WORKBUDDY_TASKS=checkin,travel`。
> 注意此时没有任何「使用类」任务，成长中心的今日活跃（热力墙）不会点亮——签到只给积分。

## 与上游脚本的差异

| 差异 | 说明 |
|-|-|
| 结果只写日志 | 按要求不接飞书 / PushPlus 等推送，运行报告直接打在日志里 |
| 桌面端真实换血未移植 | 桌面端任务统一走「指纹上报」，与原脚本在非 Windows 环境的行为一致 |
| 专家市场类任务未启用 | `skill_share`、`Expert_team_use_3`、`expert_5`、`template_5`、`expert_use_*`、工作台搭建师需要桌面会话与专家市场链路，本移植版跳过并给出说明 |
| 限时活动未移植 | 星巴克 / 记者节等活动任务按上游惯例归档，不占主流程 |
| 签到补签队列简化 | 撞到 `HTTP 500 + code 10001` 只记「稍后重试」，不做跨进程排队补签 |

# 更新日志

## 2026-12-04

+ **安全修复**：workflow 里「回写 WorkBuddy 令牌池」的步骤把 `wb_state/wb_refresh_tokens.json`
  （明文 access_token / refresh_token）提交进了公开仓库，且被 `git add -f` 绕过 `.gitignore`。
  现删除该步骤、把 `permissions` 收回 `contents: read`，并强制重写历史丢弃该提交

+ 令牌池不再跨 Actions 运行保留，RT 到期前用登录脚本换一份新的填回 Secret 即可

+ 新增 `WORKBUDDY_SKIP_REFRESH` 开关，workflow 里默认打开：CI 只使用 RT 不续期，
  避免续期轮换后新 RT 无处保存、反而把 Secret 里那份提前刷废（RT 有效期约 30 天）

## 2026-12-03

+ 新增 WorkBuddy 签到任务：国内版签到、成长任务、小程序链式任务、互动玩法与奖励回读

+ 新增 WorkBuddy 国际版每日活跃链（探测 / 领取 / 活跃上报 / 保活 / 网页会话）与只读等级任务核对

+ 令牌池自动续期并写回 `wb_state/wb_refresh_tokens.json`，workflow 增加回写步骤，避免轮换后的 RT 丢失

+ WorkBuddy 结果只写日志，不接外部推送

+ 凭据章节改为以上游两个登录脚本为首选（国内版 `workbuddy_login.py` 短信登录、国际版
  `workbuddy_intl_login.py` 设备授权），5.6.2+ 客户端的 AtRestEncryption 加密文件提取降级为备选方案

+ 修复顶部徽章：原来指向 `srcrs/TiebaSignIn`（上游已改名，返回 `repo not found` / `invalid`），
  改为指向本仓库，issues / stars / forks / license / code-size 五个徽章恢复显示

## 2026-11-12

+ 移除精易论坛：站点对 GitHub Actions 出口 IP 一律返回 301 跳回自身，页面与签到接口
  全部被拦，无法绕过。相关实现保留在 `JingyiTask.java`，日后可重新启用

+ 移除 workflow 中的网络探测步骤，精简日志输出

+ 手动跟随重定向并在每跳合并 `Set-Cookie`，修复 WAF 挑战导致的 `CircularRedirectException`

+ 网络类失败给出可读原因（超时 / DNS / TLS / 连接重置），连接层自动重试 5 次并清空 DNS 缓存

## 2026-11-10

+ 新增精易论坛、看雪论坛、恩山论坛签到

+ 各站点改为并发执行，贴吧那 20 多分钟的等待期间论坛站点已经跑完，总耗时不再累加

+ 重构为「任务」结构：每个站点一个 `SignTask` 实现，`Run` 只负责调度与汇总

+ 配置改为从环境变量读取，`Run` 的旧版位置参数仍然兼容

+ 修复 `slf4j-api 1.7` 与 `logback 1.3` 版本不匹配导致日志完全不输出的问题

+ 修复贴吧请求没有设置超时、socket 卡住会无限等待的问题

+ 新增 `logback.xml`，默认 INFO 级别，日志带站点名前缀

## 2020-11-01

+ 代码重构

+ 修改签到策略

大大提高一次运行，贴吧签到的成功率，基本很少的贴吧会签到失败。

+ 去除多用户的支持

+ 增加支持 server酱推送，可以推送至微信

## 2020-10-19

~~增加支持多账户签到，每个账号的`BDUSS`使用`&&`分割，具体格式如下。~~
