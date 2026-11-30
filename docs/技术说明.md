# 自动任务（AutoTask）— 安卓宿主 + 可插拔模块

一个「定时器 + 汇总通知」的极简宿主：每天在你设定的时间静默跑一遍所有已启用模块，全部完成后只发一条通知。
内置模块：**WorkBuddy 每日签到**（等于把 BuddySwitch 的自动签到搬到手机上）和 **豆包「天天领额度」签到**（Cookie 登录，签到接口幂等）；模块可插拔，加新模块只改一行。

- 包名：`com.fz.autotask`
- APK：`D:\Tools\autotask\AutoTask.apk`（约 89 KB，自签名）
- 目标：Android 7.0+（minSdk 24 / targetSdk 34），无第三方库、无网络框架依赖

## 零、界面

**首页**（对应手绘稿，极简）

```
自动任务                    时间 04:00      ← 点「时间」改时间（弹框，保存即重排闹钟）
每天 04:00 自动跑一遍，结束后只发一条通知
一键签到
┌────────────────────────────┐
│ WorkBuddy 签到              │            ← 一个模块一张卡片
│ 多账号自动签到，token 过期自动刷新│
│ 进入 ›                      │            ← 点卡片进设置
└────────────────────────────┘
```

**模块页（点卡片进入）—— 整页只有账号管理，跟着 BuddySwitch 的头部做**

```
‹ 返回
搜索账号名、UID、备注                              全选   🗑
[ + 添加账号 ]

┌──────────────────────────────────────────┐
│ ☑  ▢海  海关法                    [今日已签到] │
│         UID: 8ef48ca7…a718a2a06c            │
│    积分 300   今日 100   刚刚更新              │
│    [WB] [IDE] [CLI] [VSC] [JB] [⋯]          │
└──────────────────────────────────────────┘
```

- 搜索：按 名字 / UID / 备注 实时过滤；
- 卡片上的「积分」= **可用余额**，取自 `POST /billing/meter/get-user-resource-summary`（body `{"productCode":"p_tcaca"}`）的 `data.TotalCredits`，与官方 App「我的积分」一致；**不要**用签到活动里的 `total_credits`（那是本期累计获得，会偏大）。
- 积分排序 ▾：点开只有一个选项「积分排序（高 → 低）」，按卡片上的积分倒序排（未取到积分的排最后）；
- 🗑：删除勾选的账号（先弹「删除选中的 N 个账号？」确认）；
- 「+ 添加账号」：直接走浏览器登录（OAuth），不再有导入/手填入口；登录完成后**回到 App 会自动补拉账号**（最多重试 4 轮 × 最近 3 个 state）。
- 勾选框 / 卡片 / ⋯ 都是真功能：勾选参与删除，点卡片或 ⋯ 出 改名 / 单独签这个账号 / 删除 这个账号。
- **返回**：左上「‹ 返回」和系统返回键都回首页（不会直接退出 App）。

**隐藏手势**：首页长按某个模块卡片 = 立刻跑一遍（不给普通用户看到按钮，只用于自测）。
## 一、它怎么做到「不常驻、只发一条通知」

| 需求 | 实现 |
| --- | --- |
| 每天凌晨 4:00 准点 | `AlarmManager.setExactAndAllowWhileIdle(RTC_WAKEUP)`，到点广播 `com.fz.autotask.RUN` |
| 全程静默 | 触发后只起一个 **shortService 前台服务**（无界面），带 5 分钟 `PARTIAL_WAKE_LOCK`，跑完立刻 `stopForeground/stopSelf` |
| 只发一条通知 | 运行中那条是 `IMPORTANCE_MIN`（不响不弹，仅占位），结束后发 **一条汇总通知**（`done` 通道，InboxStyle，列出每个模块结果） |
| 其余时间不运行 | 没有常驻进程、没有 JobScheduler 轮询、没有无障碍服务 |
| 重启后仍生效 | `BootReceiver` 收 `BOOT_COMPLETED` / `MY_PACKAGE_REPLACED` / `QUICKBOOT_POWERON`，重新注册下一次闹钟 |

## 二、装机后要做的三件事

1. **授权「闹钟和提醒」**：设置 → 应用 → 自动任务 → 特殊权限 → 闹钟和提醒 → 允许。
   （Android 12+ 必需；不给的话系统会把 04:00 的闹钟挪到 04:00–05:00 之间某个时刻。）
2. **允许通知**：首次打开会弹权限框，点允许。
3. **加账号**：见下一节。

国产 ROM（ColorOS / HyperOS 等）建议再补两项，否则深度睡眠时可能被拦：允许自启动、电池优化设为「不限制」。

## 三、账号怎么进去

### 方式 A：浏览器登录（和桌面端 BuddySwitch「添加账号」同一套流程，推荐）

点「浏览器登录添加账号」→ App 向 `POST /v2/plugin/auth/state?platform=workbuddy` 申请一个 `state`，
用系统浏览器打开返回的 `authUrl`（`https://www.codebuddy.cn/login?platform=workbuddy&state=...`）→
你在页面上用微信 / 手机号 / QQ / 邮箱登录并同意 → App 每 2.5 秒轮询 `GET /v2/plugin/auth/token?state=...`，
拿到 `accessToken / refreshToken` 后再打 `GET /v2/plugin/login/account?state=...` 取 `uid / 昵称 / 企业`，
最后按 uid 写进账号列表（同一个号重复登录只是刷新凭据，不会重复添加）。

要点：授权结果**只靠后端轮询**拿到，不需要浏览器回调、不需要自定义 scheme，
所以手机上只要把授权页丢给系统浏览器就行；整个登录窗口是 5 分钟，超时就再点一次。

### 方式 B：从电脑端 BuddySwitch 批量搬（免登录，一次搬完）

1. 电脑上跑 `D:\Tools\autotask\sync_accounts.ps1`：读 `~/.buddy-switch/accounts.json` → 生成 `import.json` → `adb push` 到所有在线设备。
2. App 里点「从 import.json 导入」（打开 App 时也会自动比对文件指纹，变了就静默同步）。
   字段兼容 `refresh_token`/`refreshToken`、`access_token`/`accessToken`、`enterpriseId`/`enterprise_id`，按 uid 去重。

   ```json
   [
     { "uid": "8ef48ca7-...", "refresh_token": "0c1f...", "label": "海关法" },
     { "uid": "33b9ab28-...", "refresh_token": "9a3c...", "label": "小号" }
   ]
   ```

### 账号显示的名字

- 从桌面端同步：`sync_accounts.ps1` 取 `nickname`（回退 `label` → `email` → `enterpriseName`），所以搬过来就带名字。
- 浏览器登录：取 `/v2/plugin/login/account` 返回的 `nickname`。
- 想自己改：**点账号行 → 弹出「备注名称」→ 输入 → 保存**（只改本地显示，不动凭据）。
### 方式 C：手动填

界面里填 `uid` + `refresh token` +（可选）备注 → 「添加账号」。

> access token 可以留空，模块会用 refresh token 自动换新的，并把换到的 token 写回本地配置。

## 四、模块契约（以后加新模块只要动一行）

`src/com/fz/autotask/core/Module.java`：

```java
public interface Module {
    String id();
    String name();
    String description();
    String run(Config cfg) throws Exception;   // 返回一句话结果，进汇总通知
}
```

接入新模块：

1. 新建 `src/com/fz/autotask/modules/你的模块/YourModule.java implements Module`；
2. 在 `core/ModuleRegistry.java` 的静态块里加一行：
   ```java
   MODULES.add(new YourModule());
   ```
3. 重新打包（`build.ps1`）——界面上会自动出现这个模块的勾选项，无需改 UI。

跑的顺序 = 注册顺序；每个模块独立 try/catch，一个失败不影响其它模块。

## 五、WorkBuddy 签到模块（modules/workbuddy）

- 端点：`POST {billing_base}/v2/billing/meter/checkin-activity-status` 查状态；`/daily-checkin` 执行签到
- 区域：国内 `https://www.codebuddy.cn`（chat 侧 `https://copilot.tencent.com`）；国际 `https://www.workbuddy.ai`
- 鉴权：`Authorization: Bearer <access_token>` + `X-User-Id: <uid>`（+ 可选 `X-Enterprise-Id`/`X-Tenant-Id`）
- 401/403 或「未授权/过期」→ 用 `refresh_token` 打 `/v2/plugin/auth/token/refresh` 换新 token 再重试一次
- token 快到期（提前 120 s）会先刷新再查状态

## 六、自己重新打包

```bat
powershell -NoProfile -ExecutionPolicy Bypass -File D:\Tools\autotask\build.ps1
```

工具链：`D:\Tools\autotask\sdk\build-tools\34.0.0`（aapt2 / d8 / zipalign / apksigner）+
`D:\Tools\autotask\sdk\platforms\android-34\android.jar` + JDK 17（`D:\Java\jdk\jdk17`）。
不用 Gradle / AndroidX。

签名密钥：`D:\Tools\autotask\signkey.p12`（PKCS12，alias `androiddebugkey`，口令 `android`）。

## 七、签到失败过的那次是什么原因（已定位，结论已修正）

**不是 TLS/指纹分流，是 token。** 2026-11-18 22:17 那次手机侧查状态拿到的是
`active=false, season 2, start_time 2026-06-01`（过期活动），`daily-checkin` 因此回 `code=10001`。
同一时刻在电脑上用同一账号、同一套请求头却正常，于是当时误判成「服务端按客户端 TLS 栈分流」。

真正的区别是**凭据的来源**：App 里那份 token 是自己调 `/v2/plugin/auth/token/refresh` 换出来的（`X-Auth-Refresh-Source: workbuddy`），
换回来的 token 在服务端落到旧活动上；换成「桌面端 BuddySwitch 同步的凭据」或「手机浏览器 OAuth 登录拿到的凭据」后恢复正常。

实测证据（2026-11-18 22:58 / 22:59，真机 OnePlus PKR110）：

- 状态端点：`{"code":0,...,"active":true,"today_checked_in":true,"daily_credit":100,"streak_days":3,"total_credits":300,"start_time":"2026-09-30 00:00:00"}` —— 和电脑一致
- 写通道：`POST /daily-checkin` → `今日已签到`（两个账号都是 code 0，不再是 10001）

**因此的硬约束**：账号凭据优先用「浏览器登录添加账号」或「同步桌面端 accounts.json」这两条路；
一旦 App 自己 refresh 过、状态变成 `active=false / start_time 2026-06-01`，就说明落到旧活动上了，重新登录一次即可。
（App 里「强制签到一次（测试写通道）」按钮可以直接验证写通道是否正常。）

## 八、登录诊断

「浏览器登录添加账号」的每一步都会写到 `/sdcard/Android/data/com.fz.autotask/files/login_dbg.txt`（adb 免 root 可读）：

```
22:55:31 start state=3bb2fd08-... url=https://www.codebuddy.cn/login?platform=workbuddy&state=3bb2fd08-...
22:55:34 poll t=1 raw={"code":11217,"msg":"login ing...","requestId":"..."}     ← 还没授权
22:59:47 force checkin 8ef4 raw=今日已签到
```

判据：`11217 / login ing...` = 浏览器那一步没完成；出现 `saved uid=...` = 凭据已入库。
`state` 是一次性的，网页没走完就作废，重开按钮会换新的。

## 九、如果哪天又签不上

1. 看「上次结果」里的 `raw`：`active=false` + `start_time 2026-06-01` → token 落到旧活动，重新登录。
2. `已签到` / `今日已签到` → 正常，当天已经签过了。
3. `401/403/未授权` → refresh token 也过期了（refresh 有效期 30 天），必须重新登录。
4. 闹钟没响 → 检查「闹钟和提醒」权限（`dumpsys alarm | grep com.fz.autotask`，`windowLength` 是 3600000 说明被系统放宽到 1 小时）。

## 首页与卡片（2026-11-19 调整后）
- 首页「模块」区只有 **一张卡：WorkBuddy 模块**（签到 + 旅行在同一个模块里跑，不再拆成两张卡）。
- 模块页每张账号卡片底下有两枚任务角标并排显示：
  `✓ 签到`（今日签过变绿）、`✈ 旅行中 / 待领奖 / 未派出`（旅行中或待领奖时变绿）。
  这就是「旅行放在签到旁边、带小飞机图标」的落点。
## 模块 2：WorkBuddy 旅行（派猫猫）
和签到一起在每天 04:00（或长按首页卡片立刻跑）执行一遍，按服务端状态决定动作：

| 服务端 state | 动作 | 通知里显示 |
| --- | --- | --- |
| `arrived` | `POST /activity/growth/buddy/travel/claim`（带 record_id） | 领到 +N |
| `traveling` | 什么也不做，只报预计到达时间 | 1 只在旅行中（预计 11-19 03:00 到达） |
| `idle` + 未达每日上限 | `GET /config` 取地点（挑时长最长的）→ `POST /depart` | 新派出 1 只 |
| `idle` + `daily_limit_reached=true` | 今天已派过，跳过 | 已派过 |

接口（与桌面端 BuddySwitch 的 `travel.rs` 同源）：
```
GET  https://www.codebuddy.cn/activity/growth/buddy/travel/config
GET  https://www.codebuddy.cn/activity/growth/buddy/travel/status
POST https://www.codebuddy.cn/activity/growth/buddy/travel/depart   {"location_id":1}
POST https://www.codebuddy.cn/activity/growth/buddy/travel/claim    {"record_id":65132427}
```
额外头：`x-client-platform: web`、`Origin: https://www.codebuddy.cn`、
`Referer: https://www.codebuddy.cn/profile/growth-center`（其余与签到同一套鉴权头）。

> 已知取舍：只在每天那一次运行时领奖，所以「旅行结束 → 领奖」最多晚到下一次 04:00（等于隔天早上先领再派）。
> 不额外排「到点领奖」闹钟，是因为这台 ColorOS 会把独立闹钟整体推迟（实测 `adjustment=+2d23h`）。
## 首页入口（2026-11-19 新增）
- 首页标题下有一行两个按钮：**+ 添加模块**（预留，暂未绑定功能）、**✓ 一键签到**（= 立即跑一遍所有模块：签到 + 旅行领奖/派发，跑完发一条汇总通知）。
- 模块页的「✓ 一键签到」只对**该模块下的所有账号**做签到，并弹结果明细。
- 账号卡片上的「🛫 旅行中 / 待领奖 / 未派出」角标可点，弹窗显示实时状态、地点、出发/到达时间、奖励、今日是否已派，并带「刷新」。
- 点击账号卡片不再弹菜单（改名/单独签/删除已移除；删除走「全选 + 🗑」）。
## 界面（2026-11-19 定版）

**应用图标**：绿色圆底 + 白色闹钟（表盘 + 两只顶铃 + 两只脚 + 指针），五档 PNG 由 `D:\Tools\autotask\make_icon2.ps1` 生成到 `app\res\mipmap-*`，manifest 的 `android:icon` / `android:roundIcon` 都指向 `@mipmap/ic_launcher`。

**首页**
- 标题「自动任务 · 时间 04:00」、副标题一行
- 两个按钮：`+ 添加模块`（把删掉的模块加回来，目前只有 WorkBuddy）、`✓ 一键签到`（= 立刻跑一遍所有模块）
- 工具栏：`搜索模块名 | 名称排序▾ | 全选/取消全选 | 🗑`
  - 删除只是「不在首页显示」，写 `Config.hiddenModules()`（SharedPreferences `modules_hidden`），数据不动，可用「+ 添加模块」加回
- 「我的模块」列表：模块卡片（标题 / 副标题 / 角标 `✓ 签到 2/2`、`🛫 旅行 2 只` / 进入）；点卡片进模块页，长按卡片 = 立刻跑一遍（隐藏手势）

**模块页（WorkBuddy 模块）**
- `‹ 返回`、`搜索账号名/UID/备注 | 积分排序▾ | 全选/取消全选 | 🗑`
- 两个按钮：`✓ 一键签到`（对模块内所有账号签到，弹明细）、`+ 添加账号`
  - 添加账号先弹提醒：必须在登录页选「手机号 + 验证码」，其他方式常拿不到账号信息
- 按钮下一行：`账号信息：2 个账号 · 今日已签 2/2 · 旅行中 2 · 上次同步 MM-dd HH:mm`
- 账号卡片：勾选框 / 首字头像 / 备注名 / UID / 状态药丸 / `积分 余额  今日 N  刚刚更新` / 角标 `✓ 签到`、`🛫 旅行中`
  - 点 `🛫` 角标 → 旅行详情弹窗（状态 / 地点 / 出发 / 到达 / 奖励 / 今日已派，带刷新）
  - 点卡片本体无动作；删除走「全选 + 🗑」
## 旅行回访（2026-11-19 新增）

服务端语义（实测）：
- `daily_limit_reached=true` 只是「今天已经派过」，不是「一天只能一次」；旅行中再 `depart` 会被 `403 already traveling` 拦，未到点 `claim` 会被 `403 not arrived yet` 拦。
- 因此一天可以跑多轮：到点 → 领奖 → 立刻再派出 → 再等到点。

App 的做法：
1. `TravelModule` 每次跑完把「最早的下一次到点时间」写进 `Config.travelNextAt()`（epoch 秒）；
2. `Runner` 跑完（含 04:00 的日常运行）用 `AlarmScheduler.scheduleTravel()` 排一次 `com.fz.autotask.TRAVEL` 精确闹钟，时间 = 到点 + 2 分钟；
3. 该闹钟由 `TaskReceiver` 收，`RunnerService` 只跑旅行模块（`Runner.runTravelOnly`），**不弹汇总通知**，避免一天多次刷屏；
4. 领奖后再派出成功 → 写入新的到点时间 → 继续排下一次，形成整天自动循环；当天次数用完（`depart` 返回 403）就不再排。
5. `BootReceiver` 重启后除了日常闹钟，也会把未到期的旅行回访闹钟补排回来。

已知限制：ColorOS 会把这类精确闹钟的窗口放宽到 1 小时（`window=+1h0m0s0ms`），实际触发可能比到点晚最多 1 小时。
## 自动任务开关（2026-11-19 新增）

- 首页标题行右上角有一个齿轮 ⚙，点开是「自动任务」对话框：开启 / 关闭 / 取消。
- 标题右侧常显状态：**● 已开启**（绿 `0xFF16AA5A`）/ **● 已关闭**（灰 `0xFFB0B4BB`）。
- **默认关闭**（`Config.autoOn()` 默认 false）：新装用户不会被自动跑，只在自己点「一键签到」时才执行。
- 关闭时：
  - 撤销日常闹钟 `com.fz.autotask.RUN`，并撤销旅行回访闹钟 `com.fz.autotask.TRAVEL`
  - `Runner` 跑完不再排下一次；`BootReceiver` 开机也不补排
  - 首页副标题变成「已关闭自动运行：点右上角齿轮开启，也可以自己点「一键签到」」
  - 改时间只保存、不排闹钟（会提示「自动任务未开启，不会自动跑」）
- 开启时：立刻按当前时间排一次日常闹钟，toast 显示「已开启，下次 HH:mm」；旅行回访仍由旅行模块写回的到点时间驱动。
- 实测：开启 → `dumpsys alarm` 出现 `action com.fz.autotask.RUN`；关闭 → 该条目消失，状态点变灰。
## 活跃模块 + 火焰图标 + 多时段（2026-11-21 新增）

### 1. WorkBuddy 活跃（现在是签到模块的子任务）

2026-11-22 实测修正：签到**会**点亮活跃地图。

| | 打点接口 | 影响什么 |
|---|---|---|
| 签到 | `POST /v2/billing/meter/daily-checkin` | `checkin_dates`、积分、活跃地图格子 |
| 活跃 | `POST /v2/report`（一条 `chat_request_send` 事件） | 活跃分（仅展示，不可消费） |

实测对比两个账号：`checkin_dates` 与 heatmap 里 `score > 0` 的日期**完全重合**
（含断签日两边都不亮）。所以「签到只加积分、不点亮活跃地图」的说法是错的，
早期 11-20 截图不亮是当时服务端数据未同步，现已正常。

`ActivityModule` 逐账号连发 `reportCount`（默认 5）条上报，间隔 1.5 秒，然后回读
`/activity/growth/heatmap` 和 `/activity/growth/streak` 自证闭环。
界面上已不再显示「今日活跃 X 分」——那个分数不可消费，没有展示价值。

- `userId` 必填，缺了服务端回 200 但**静默丢弃**（连登不点亮）；
- 同一轮共用一个 `conversationId`，`requestId` 各自独立；
- 它是 `WorkBuddyModule` 里的子任务，和旅行一样不单独出现在首页、不单独发通知，
  汇总成一行：`WorkBuddy 模块：2/2 账号，均已签；旅行：…；活跃：2/2 账号，上报 10 条，连登 6 天，本月活跃 7 天`

### 2. 账号卡片上的火焰 🔥

- 位置：账号卡片里「✈ 未派出 / 旅行中」那个药丸的**右边**。
- 画法：直接用系统 emoji `🔥`（`FlameView`），未点亮的部分做**去色**处理（真·灰色），
  点亮的部分裁出下半截用原色重画一次 —— 就是「从底部往上灌」的效果。
- 进度：**本月活跃天数 ÷ 当月天数**（30 天月 = 30 天满）。月初是灰的，日子一天天攒，
  火焰一天天往上红。
- **长按（或点一下）火焰** → 弹明细：本月活跃 N/30 天、连续活跃天数、补签卡。
  点「刷新」重新拉一次。

### 3. 每天多个时段

`Config.times()` 存的是列表（`time` 键里逗号分隔），点首页右上「时间 …」可以写成
`01:40,09:00,21:00`，到点各跑一遍。

- `AlarmScheduler.nextTrigger()` 从列表里挑最近的一次；
- `schedule()` 带 2 分钟「补跑宽限」（用户刚改时间时用），`scheduleNext()` 不带（跑完排下一次用，防止连环跑）；
- 老版本升级上来会自动补成 `原时间,09:00,21:00`（对齐桌面端 BuddySwitch 的签到/旅行时段），只迁一次。

### 4. 闹钟看门狗（JobScheduler）

ColorOS/MIUI 在强停、深度清理时会把 AlarmManager 里的闹钟直接抹掉，而闹钟没有「我没了」的回调。
`WatchdogJob` 是一个 **30 分钟一次**的 persisted JobScheduler 周期任务：

- 最近一个时段没跑过 → 直接补跑（这是唯一能兜住「闹钟被冻结吞掉」的办法）；
- 没漏跑 → 只检查 `AutoCheck.alarmScheduled()` 和 `nextRunAt`，不对就重排。

首页那条红色横幅点一下也会先重排再跳设置页。

### 5. 2026-11-22 00:00 丢单：根因与修法

**现象**：那天 0:00 没有通知，用户自己打开 App 点「一键签到」才跑。

**取证**（`dumpsys alarm` + `run.log` + `dumpsys dropbox`）：

```
u0a199:com.fz.autotask +384ms running, 3 wakeups:
    *walarm*:com.fz.autotask.RUN
```

- 3 次唤醒（11-21 09:00 / 11-21 21:00 / 11-22 00:00）总共只消耗 **384 ms**，冷启动一个 200 MB 的进程都不止这么久；
- `run.log` 里 **11-21 09:00 有记录**，21:00 和 00:00 整段空白；
- 09:00 之所以成功，是因为 05:57 刚手动跑过，进程还热着；间隔 15 / 18 小时后进程已被 ColorOS 冻结。

**结论**：闹钟确实到点唤醒了系统，但 App 进程被「应用速冻 / nirvana」冻结，起来就被冻回去，
模块一行没跑，且**系统不会给任何回调**。旧看门狗只管「闹钟还在不在」，闹钟明明还在，所以什么都不做 —— 死局。

**修法**（四条通道 + 时段去重）：

| 通道 | 实现 | 作用 |
|------|------|------|
| 主闹钟 | `PendingIntent.getForegroundService()` 直接当闹钟动作 | 系统代拉起前台服务，不经「广播 → startForegroundService」两跳，绕开后眼前台服务启动限制 |
| 备用闹钟 | `when + 10min` 的 `setExactAndAllowWhileIdle` 广播 | 主通道被吞时补一次 |
| 看门狗 | 30 分钟周期，`SlotGuard.missed()` 就调 `Runner.runAll(ctx, true)` | 后台兜底 |
| 打开 App | `MainActivity.onResume` → `autoCatchUp()` | 用户一进首页就补，不用手点 |

`SlotGuard` 用「时段槽」（如 `2026-11-22 00:00`）做幂等：`begin()` 抢锁 + 查 `doneSlot`，
四条通道谁先到算谁的，同一个时段只真跑一次；`end(ok)` 只在成功时登记，失败留给下一次补。
手动跑成功也会登记，避免紧接着又被补跑一遍。

**实测**：`cmd jobscheduler run -f com.fz.autotask 4901` 触发看门狗 → `run.log` 立刻新增一条补跑记录；
再触发一次 → 不新增（去重生效）；重开 App → 不误补跑。

### 6. 2026-11-24 代码审查修复

对全部 25 个源文件做了一轮审查，修掉几类真实问题：

**token 刷新链路（最关键）**

- 401/403 经常是**空 body**，旧代码先 `new JSONObject(r.body)` 再判 401，空 body 直接抛
  `JSONException`，被当成普通失败 —— `Unauthorized` 永远抛不出来，**「token 过期自动刷新」实际是失效的**。
  `Http.Resp` 新增 `unauthorized()` / `json()`，在所有解析之前先判鉴权失败。
- `status()` 主端点 401 时旧代码会去打回退端点，回退的 200 把 401 吞掉 → 现在 401 判断提到回退之前。
- `refresh()` 旧代码只认 `code == 0`，其他端点都认 `0` 和 `200`，服务端回 200 时会永远刷新失败 → 统一；
  同时兼容 `access_token` / `refresh_token` / `expires_in` 命名，缺 expiresIn 时按 2 小时估算，
  避免 `expiresAt` 一直是旧值导致每次运行都多打一次刷新接口。
- 旅行接口 4 处、签到状态、checkin、balance 全部统一走 `r.json()` + 提前判 401。

**失败判定（关系补跑是否生效）**

- 三个模块把单账号异常吞进返回值（如 `0/2 账号，失败：…`）后正常 return，`Runner` 只把抛异常算失败，
  于是全账号失败也会 `failCount == 0` → 登记 `doneSlot` → 看门狗认为已完成不再补跑。
  新增 `Runner.isModuleFailed()` 识别 `0/N 账号` 与"失败"字样，计入失败、不登记时段。

**调度边界**

- `timesValid()` 注释说"至少一个合法"，实现却是"全部合法才通过"，一个坏时间（`25:00` 之类）
  就会撤销全部闹钟 → 按注释实现，非法项由 `nextTrigger` 跳过。
- `SlotGuard.currentSlot()` 的 30 秒宽限会把 08:59:40 的 09:00 槽误判为"已到点"，
  打开 App 就提前跑一轮并把 09:00 的闹钟去重掉 → 改成 5 秒，与 `nextTrigger` 一致。

**并发与隐私**

- 首页三个缓存 `HashMap` 在主线程与多个后台线程间无同步读写 → 改 `ConcurrentHashMap`。
- `saveWbAccounts()` 原来是整数组覆盖写：手动签到与自动任务并发时，后写者会把先写者刚刷新的
  新 token 覆盖掉 → 改为按 uid 合并写，传入的（刚刷新的）优先，库里没有的账号保留。
- 汇总通知 `VISIBILITY_PUBLIC` 会在锁屏暴露账号名 / UID 和积分 → 改 `VISIBILITY_PRIVATE`。
- 清掉若干死代码变量。

**实测**：装机后触发一次自动任务，`run.log` 出现 `2/2 账号，新签 2 个 +200`，
证明鉴权 / 签到 / 刷新链路在正常路径下未被改坏。

### 7. 其它小修

- `RunnerService.onTimeout()`：Android 14 的 `shortService` 有 3 分钟上限，超时不再崩进程，改成收尾停服务。
- 汇总通知加 `setOnlyAlertOnce(true)`：同一条通知重复 post 只更新不重复响铃。
- `WorkBuddyAccount.display()`：名字超过 10 个字符才截断（之前 5 个字就被砍成「海关法学…关法学」）。
- 调试入口（排障用）：
  ```
  adb shell am start -n com.fz.autotask/.MainActivity --ez runall true
  adb shell am start -n com.fz.autotask/.MainActivity --es runmod workbuddy-activity
  adb shell am start -n com.fz.autotask/.MainActivity --es runmod doubao
  adb shell am start -n com.fz.autotask/.MainActivity --es settime 0410
  ```

## 豆包模块（2026-11-30 重新加入）

首页「豆包」卡片 = 独立模块（`modules/doubao/`），支持多账号 Cookie 登录。

### 签到原理

签到接口 **幂等**：已签到返回 `idempotent=true`，未签到则签到成功。
不需要单独查询状态——直接调 checkin，响应里带 `checked_in` / `continuous_days` / `reward_amount`。

### 接口契约

```
POST https://www.doubao.com/alice/ug/campaign/landing/checkin?<参数>
Body: {"scene":"pc_incentive_task_mvp_v3"}
```

**必需参数**（缺任何一个都返回 710010702）：
- `runtime_version=3.47.4` — 客户端运行时版本
- `pc_version=2.38.16` — PC 客户端版本

完整参数集：
```
version_code=20800&language=zh&device_platform=web
&doubao_device_platform=desktop&aid=582478&samantha_web=1
&web_platform=desktop&use-olympus-account=1
&runtime_version=3.47.4&pc_version=2.38.16
```

不需要 a_bogus / msToken / device_id / web_id / tea_uuid——curl 纯 HTTP 即可签到。

### 登录方式

内嵌 WebView（`DoubaoLoginActivity`）加载 doubao.com，用户扫码或手机号登录后，
从 `CookieManager` 读 Cookie，验证 sessionid 有效后保存。

### 调试

```
adb shell am start -n com.fz.autotask/.MainActivity --es runmod doubao
```

### 界面（与 WorkBuddy 模块页同款）

豆包页顶部有**搜索栏**（按账号名过滤）、**全选**、**🗑 批量删除**、
**✓ 一键签到**、**+ 添加账号**。

账号卡片显示：
- 头像（账号名首字）+ 昵称（**点名字可改名**）
- 徽章：已签到 / 未签到 / Cookie 失效
- 统计行：连登 N 天、签到额度、签到日期
- 登录时间（Cookie 保存时间）
- 单个「签到」按钮

签到后状态写内存缓存，卡片和徽章立即刷新；每天定时任务自动签到，通知里汇总结果。

### 逆向过程（2026-11-30）

通过 CDP（Chrome DevTools Protocol）连接豆包 PC 客户端（Chromium 内核），
开启 `--remote-debugging-port=9222`，抓到真实签到请求。
逐项测试参数必要性，发现之前失败的根本原因是缺少 `runtime_version` 和 `pc_version`。
