# 星瑞 E01：仪表翻页全链路确认

**Status:** 已实现（1900 / 1887 / DiPlay 自己写 1885）。翻页改由 Extra 发送，见 `2026-11-24-cluster-extra-page.md`。不要再按本文件把 `FLY_LEFT` 写成 DiPlay 的 1885。

**Goal:** 三指左滑后，华阳仪表离开原来的表盘，中央显示和中控同一路 CarPlay。每一跳都留下成败日志。Binder 回执、HDMI 换缓冲、`supportDim` 都不算仪表已经打开。

**Architecture:** 像素继续走 2026-11-23 的纹理镜像，不改 EGL。缺的是翻页。原厂 `AutoNaviReceiver` 在 `EXTRA_STATE=8` 时发功能号 1900，DiPlay 现在只发广播、不发这一笔。打开改为三笔 MCU，彼此至少隔 1000 ms：1900、1887、1885。然后才把画面挂到 `displayId 1`。每一跳立即写自己的结果。两行汇总只复述已经发生的结果，不等异步 logcat，也不把玻璃写成已确认。

**Tech Stack:** Kotlin，Android 5.1 / API 22，现有 `IRpcService` 事务 5，JUnit4。不引入新库。

**Spec:** 本文件即为规格。它替换 `ClusterFlySequencer` 现在的打开/关闭时刻，以及 `docs/superpowers/plans/2026-11-23-cluster-texture-mirror.md` 里「三行日志即上车成功」那一节。纹理镜像、禁止 1028、禁止流 111、禁止第二路硬解，仍以那份计划和 `2026-11-20-cluster-presentation.md` 为准。车上证据是 `dist/supabase-logs/DiPlay-20261123-175643-859.txt`：`1887`/`1885` 均为 true，`fly.display frame` 已出现，玻璃没变，`fly.extra` 为空。

## Global Constraints

- 不改 `/system`，不改 `Navi.apk`、`XCNaviService`、`Extraservice`。
- 不调用 `DimInteraction.create()`，不调用 `setPresentationToDimSwitch`，不发 `ecarx.intent.action.DIM_PRESENTATION_CTRL`。`supportDim:true` 只表示导航服务进程通过了 `verifyWhiteApp`。`isInNavi:true` 是转向卡片。`MainDimInteraction` 没有 `setPresentationToDimSwitch`。这条路打不开视频层。
- 不恢复 `1028`、`10.255.255.101`、RTP、第二遍编码、流 111、第二路 `OMX.MTK.VIDEO.DECODER.AVC`。
- 不改 `FlyTextureMirror` 的绘制。`fly.display frame` 仍只在第一次成功的仪表 `eglSwapBuffers` 打一行。`paint slow` 仍是超过 32 ms 且 5 秒最多一行。
- 日志禁止 `name=`。不打负载全文以外的地址、设备名、NAL。
- 每个任务先写会失败的测试，再写实现。
- 任意两笔 MCU（1900、1887、1885）的发出时刻至少相隔 `ClusterFlySequencer.MCU_GAP_MILLIS`（1000）。广播不是 MCU，可以和某一笔 MCU 同一毫秒发出，但不能把另一笔 MCU 提前到 1000 ms 以内。

## 已经确定的报文

这些不是上车才能知道的事。实现时按这里写，不要再留探针。

出处是固件 `Extraservice` 的 `AutoNaviRpc.setMMI_NavigationMod_indicator`、`ExtraService` 的 Navi front、`ThreeFingerReceiver`。三笔都走 `RpcManager.sendMessage`，也就是现在的 `ClusterFlyMcu.send`：服务 `RpcService`，接口 `com.neusoft.alfus.os.IRpcService`，事务号 5，控制字节 0，功能号一个 int，负载 25 字节，其余为 0。应答先 `readException()`，再 `readInt() != 0`。这个 true 只表示 Binder 收下了。

| 功能号 | 何时 | 负载 |
| --- | --- | --- |
| 1900 | 导航模式开 | `[0]=1, [1]=1` |
| 1900 | 导航模式关 | `[0]=1, [1]=0` |
| 1887 | 导航在前台 | `[0]=67, [1]=1` |
| 1887 | 导航在后台 | `[0]=67, [1]=0` |
| 1885 | 揭开地图层 | `[0]=74, [1]=1` |
| 1885 | 盖上地图层 | `[0]=74, [1]=2` |

不发 1883。那是 `setMMI_Nav_status`，不在 `EXTRA_STATE` 8/9 这条路上。

`EXTRA_STATE=8/9` 的显式广播继续发，类名 `com.neusoft.extraservice.receiver.AutoNaviReceiver`，action `AUTONAVI_STANDARD_BROADCAST_SEND`，`KEY_TYPE=10019`。它让 Extra 把导航标志设上，并且 Extra 自己也会发一笔相同的 1900。所以 DiPlay 的 1900 和这则广播放在同一毫秒：两笔 1900 内容相同，不把 1887 挤进 1000 ms 以内。广播没有「对方已执行」的返回值。对方有没有跑，只看后面的 `fly.extra`。

`DIM_PRESENTATION_CTRL` 在 `isNaviStart == false` 时会把 1885 收成 `[74, 0]`。继续禁止。

## 时刻

打开，`now` 为左滑被门禁放过的时刻：

| 时刻 | 命令 | 线上 |
| --- | --- | --- |
| now | `NAV_ON` | 广播 `EXTRA_STATE=8` |
| now | `NAV_MODE_ON` | MCU 1900 `[1, 1]` |
| now + 1000 | `NAV_FRONT` | MCU 1887 `[67, 1]` |
| now + 2000 | `FLY_LEFT` | MCU 1885 `[74, 1]`，然后才 `attachClusterPresentation()` |

关闭，`now` 为右滑或断开被门禁放过的时刻：

| 时刻 | 命令 | 线上 |
| --- | --- | --- |
| now | `FLY_RIGHT` | MCU 1885 `[74, 2]` |
| now + 1000 | `NAV_MODE_OFF` | MCU 1900 `[1, 0]` |
| now + 1000 | `NAV_OFF` | 广播 `EXTRA_STATE=9` |
| now + 2000 | `NAV_BACK` | MCU 1887 `[67, 0]` |

中止（1900 没送出，或 1885 没送出，或等画面失败且还没进 `PUSHING`）：不发 `FLY_RIGHT`。层没有被确认揭开，没有东西要盖。收回已经发出的模式和前台：

| 时刻 | 命令 | 线上 |
| --- | --- | --- |
| now | `NAV_MODE_OFF` | 1900 `[1, 0]`，`retraction=true` |
| now | `NAV_OFF` | 广播 9，`retraction=true` |
| now + 1000 | `NAV_BACK` | 1887 `[67, 0]`，`retraction=true` |

`retraction` 不刷新 `lastCommandAt`。下一次左滑从失败那一笔算 1 秒，不从收回再加 1 秒。

`scheduleClose` 不准再手写三步。它把 `conditions.millisSinceLastClusterCommand` 改成 `ClusterFlyGate.MIN_COMMAND_INTERVAL_MILLIS` 之后调用 `ClusterFlySequencer.close`。关闭列表只存在于 sequencer。

`flyStepAt` 继续取这一组里 `FLY_LEFT` 的 `sendAtMillis`。不要再用 `400+1000`。

## 每一跳的成败

Binder true 不是玻璃。`fly.display frame` 不是玻璃。下面每一行都表示这一跳本身，不表示下一跳。

| 跳 | 成功日志 | 失败日志 | 失败之后 |
| --- | --- | --- | --- |
| 门禁 | 不单写；命令开始即表示放过 | 现有 `fly.blocked <原因>` | 不发任何 MCU |
| 广播 8/9 | `fly.broadcast nav on sent` 或 `fly.broadcast nav off sent` | 无。`sendBroadcast` 没有对方回执 | 继续。对方是否执行看 `fly.extra` |
| 1900 开 | `fly.mcu 1900 on true` | `fly.mcu 1900 on false`，然后 `fly.abort 1900 on false` | 丢掉已排程的 1887 和 1885，走中止，不挂 `Presentation` |
| 1887 | `fly.mcu 1887 front true` 或 `back true` | `fly.mcu 1887 front false` 或 `back false` | 不中止。页 opcode 是 1885。这一跳记失败，后续仍按时刻发 |
| 1885 开 | `fly.mcu 1885 left true` | `fly.mcu 1885 left false`，然后 `fly.abort 1885 left false` | 现有行为：不挂屏，走中止，不发 `FLY_RIGHT` |
| 1885 关 | `fly.mcu 1885 right true` | `fly.mcu 1885 right false` | 不再补发。关闭序列继续把 1900 和 1887 收回 |
| Extra | `fly.extra 导航状态 hit`、`fly.extra mmi hit`、`fly.extra navi-front hit`、`fly.extra navi-back hit`、`fly.extra threefinger hit` | 同一键的 `miss`。logcat 非 0：现有 `fly.extra logcat rc=` | 不改变 MCU，也不因此拆屏。miss 是旁证失败 |
| 选屏 | 现有 `fly.display use id=<id> <name> <w>x<h>` | 现有 `fly.display none`，再 `fly.chain picture result=fail at=display` | 1885 已经送出但没有屏可画：走 `onMirrorFailed()`，按关闭序列盖层 |
| show | `fly.display show ok` | 现有 `fly.display show failed <异常类名>`，再 `fly.chain picture result=fail at=show` | 同上，盖层 |
| Surface | `fly.display surface ready` | `fly.display surface lost` | 现有 `onMirrorFailed()` |
| 中控 Surface 还在 | 不单写 | 现有失败路径 | `onMirrorFailed()` |
| 解码器放开中控 | `fly.display detach true` | `fly.display detach false` | `FlyOutputHandoff` 现有失败：交还中控并 `onMirrorFailed()` |
| 镜像建立 | 现有 `fly.display mirror` | 现有 `fly.display mirror failed <reason>` | 同上 |
| 解码器挂上纹理 | `fly.display attach true` | `fly.display attach false` | 同上 |
| 第一张仪表缓冲 | 现有 `fly.display frame`，相位 `PUSHING` | 5 秒内没有 frame：现有镜像失败，发 `FLY_RIGHT` | 层已经揭开，必须盖上 |
| 玻璃 | 没有日志。驾驶员看仪表 | 驾驶员看仪表，玻璃仍是原表盘 | 见文末验收。软件不得把这一跳写成 true |

MCU 发出时，在更新 `lastCommandAt` 之前加一行 `fly.mcu gap <毫秒>`。第一笔 MCU 没有上一笔时写 `fly.mcu gap none`。这行用来核对 1000 ms，不参与门禁。

`fly.extra` 的键固定为这五个，每次抽 logcat 五个都写，禁止只写命中的：

- `导航状态` → `fly.extra 导航状态 hit|miss`
- `setMMI_NavigationMod_indicator` → `fly.extra mmi hit|miss`
- `Navi front` → `fly.extra navi-front hit|miss`
- `Navi back` → `fly.extra navi-back hit|miss`
- `ThreeFingerReceiver` → `fly.extra threefinger hit|miss`

抽两次，都是 `logcat -d -t 200 -s Extra:D '*:S'`，延迟仍是 `FlyTrace.CAPTURE_DELAY_MILLIS`（200）。一次在 `NAV_ON` 发出之后，一次在 `FLY_LEFT` 发出之后。命令字节数仍须低于 ExtraUtils 的 220。不把三次手势广播再发一遍；三指接收器这台车以前没有打出过行，`threefinger miss` 是预期，不是失败条件。

汇总只有两行，字段永远齐全，未到达的写 `skip`：

```
fly.chain commands result=ok 1900=true 1887=true 1885=true
fly.chain commands result=fail at=1900 1900=false 1887=skip 1885=skip
fly.chain picture result=frame display=1 show=true surface=true detach=true attach=true mirror=true frame=true
fly.chain picture result=fail at=detach display=1 show=true surface=true detach=false attach=skip mirror=skip frame=skip
```

`result=frame` 的意思是 Android 把第一张缓冲换进了 `displayId 1`。它不是「仪表已经打开」。

## 车上怎么算成功

上车前关掉高德自己的仪表投屏。两家的 1920×720 层会叠在同一块 `displayId 1` 上。

左滑之后大约 2 秒才发 1885，换窗口还要向手机要关键帧，昨天那次大约再过 2 秒才有第一帧。左滑后 4 秒之内玻璃没变，不算这次失败。

同一次左滑的日志里要有：

- `fly.mcu 1900 on true`
- `fly.mcu gap` 两行，数值都 ≥ 1000（1887 相对 1900，1885 相对 1887）
- `fly.mcu 1887 front true`
- `fly.mcu 1885 left true`
- `fly.chain commands result=ok 1900=true 1887=true 1885=true`
- `fly.display use id=1`
- `fly.display show ok`
- `fly.display detach true`
- `fly.display attach true`
- `fly.display mirror`
- `fly.display frame`
- `fly.chain picture result=frame ... frame=true`
- 没有 `fly.display mirror failed`
- 没有飞屏自己在出画之前发出的 `1885 right`

并且驾驶员看到仪表中央是中控上的那路 CarPlay，车速和挡位仍是仪表自己画的。

只有日志、玻璃没变：翻页三笔已被 Binder 收下，像素也进了 HDMI 虚拟屏，华阳没有切到这一层。停。不要再改贴图，不要改去调 `DimInteraction`，不要恢复 1028。把这次日志留作下一份计划的证据。

右滑或断开：一条 `1885 right`，1000 ms 后 `1900 off`，再 1000 ms 后 `1887 back`。这是用户收层，不是失败。

---

### Task 1: 1900 的负载和日志文案

**Files:**

- Modify: `common/src/main/java/com/shilapi/xcertplay/instrument/fly/ClusterFlyMcu.kt`
- Modify: `common/src/main/java/com/shilapi/xcertplay/instrument/fly/ClusterFlyLog.kt`
- Modify: `common/src/test/java/com/shilapi/xcertplay/instrument/fly/ClusterFlyMcuTest.kt`
- Modify: `common/src/test/java/com/shilapi/xcertplay/instrument/fly/ClusterFlyLogTest.kt`（若该文件断言了 1887/1885 文案；没有 1900 用例就加在 `ClusterFlyMcuTest` 已有的日志测试旁，不新建空文件）

**Interfaces:**

- Consumes: 现有 `send(opcode, payload, binder)`
- Produces:
  - `ClusterFlyMcu.OPCODE_1900 = 1900`
  - `ClusterFlyMcu.payload1900(on: Boolean): ByteArray`
  - `ClusterFlyMcu.send1900(on: Boolean, binder: IBinder? = lookup()): Boolean`
  - `ClusterFlyLog.mcu1900(on: Boolean, ok: Boolean): String`，正文 `fly.mcu 1900 on true` / `fly.mcu 1900 off false`
  - `ClusterFlyLog.broadcast(on: Boolean): String`，正文 `fly.broadcast nav on sent` / `fly.broadcast nav off sent`
  - `ClusterFlyLog.mcuGap(millis: Long?): String`，`null` 为 `fly.mcu gap none`，否则 `fly.mcu gap <毫秒>`

`payload1900(true)` 是 25 字节，`[0]=1`，`[1]=1`，其余 0。`false` 时 `[1]=0`。`send1900` 用控制字节 0、事务 5、功能号 1900。`binder == null` 返回 false。

- [ ] 写失败测试：长度、两个字节、其余为 0、事务 5、功能号 1900、控制字节 0、null binder、四条日志字符串。
- [ ] 实现到测试通过。
- [ ] 不改 1887 和 1885 的字节。

### Task 2: 打开、关闭、中止的时刻

**Files:**

- Modify: `common/src/main/java/com/shilapi/xcertplay/instrument/fly/ClusterFlySequencer.kt`
- Modify: `common/src/main/java/com/shilapi/xcertplay/instrument/fly/ClusterFlySession.kt`
- Modify: `common/src/test/java/com/shilapi/xcertplay/instrument/fly/ClusterFlySequencerTest.kt`
- Modify: `common/src/test/java/com/shilapi/xcertplay/instrument/fly/ClusterFlySessionTest.kt`
- Modify: `common/src/test/java/com/shilapi/xcertplay/instrument/fly/ClusterFlyControllerTest.kt` 里每一处按顺序列出 `FlyCommand` 的断言

**Interfaces:**

- Consumes: `FlyCommand`，`MCU_GAP_MILLIS`
- Produces: `FlyCommand.NAV_MODE_ON`、`FlyCommand.NAV_MODE_OFF`。`open` / `close` 的列表改为上一节的时刻。`onAbort` 的列表改为中止表。`scheduleClose` 改为调用 `ClusterFlySequencer.close`。

`now = 1000` 的打开断言：

```
NAV_ON       1000
NAV_MODE_ON  1000
NAV_FRONT    2000
FLY_LEFT     3000
```

`now = 5000` 且距上次 MCU 已超过 1000 的关闭断言：

```
FLY_RIGHT      5000
NAV_MODE_OFF   6000
NAV_OFF        6000
NAV_BACK       7000
```

相邻 MCU 的 `sendAtMillis` 差至少 1000。`NAV_ON` 与 `NAV_MODE_ON` 相同，`NAV_MODE_OFF` 与 `NAV_OFF` 相同。

`ClusterFlySessionTest` 里 `aDisplayWhileWaitingStartsThePicture` 的 `due` 改为这次 `onLeft` 返回的步骤中 `FLY_LEFT` 的 `sendAtMillis`，不要再写 `STEP_DELAY + MCU_GAP`。

`abort from waiting` 的命令变为 `NAV_MODE_OFF`、`NAV_OFF`、`NAV_BACK`。`NAV_BACK` 比前两笔晚 1000。仍然没有 `FLY_RIGHT`。`abort during pushing` 仍然不拆层。

控制器测试里，打开序列的期望在 `NAV_ON` 和 `NAV_FRONT` 之间插入 `NAV_MODE_ON`。关闭序列在 `FLY_RIGHT` 和 `NAV_BACK` 之间插入 `NAV_MODE_OFF`，`NAV_OFF` 与 `NAV_MODE_OFF` 同时，不再是右滑后 400 ms。

- [ ] 先改测试，确认红。
- [ ] 改 sequencer、session、`scheduleClose`，确认绿。
- [ ] `ecall` 仍返回空列表。门禁不放宽。

### Task 3: 送出、中止和间隔日志

**Files:**

- Modify: `common/src/main/java/com/shilapi/xcertplay/instrument/fly/ClusterFlyController.kt`
- Modify: `common/src/main/java/com/shilapi/xcertplay/CarPlayHostActivity.kt` 的 `sendFlyCommand`
- Modify: `common/src/test/java/com/shilapi/xcertplay/instrument/fly/ClusterFlyControllerTest.kt`

**Interfaces:**

- Consumes: `FlyCommandSink.send` 的 Boolean，`ClusterFlyMcu.send1900`
- Produces: 1900 失败时 `abortSession("1900 on false")`，并且已经排上的 1887/1885 不再发出。1887 失败只打日志。

`sendStep` 在 `commands.send` 之前，若命令是 `NAV_MODE_ON`、`NAV_MODE_OFF`、`NAV_FRONT`、`NAV_BACK`、`FLY_LEFT`、`FLY_RIGHT`，打 `fly.mcu gap`。用更新前的 `lastCommandAt`。`NO_TIME` 打 `none`。广播不打 gap。

`sendFlyCommand`：

- `NAV_MODE_ON` / `NAV_MODE_OFF` 调用 `send1900`，打 `fly.mcu 1900 ...`，返回 Binder 结果。
- `NAV_ON` / `NAV_OFF` 在现有 `sendBroadcast` 之后打 `fly.broadcast ...`，返回 true。`NAV_ON` 之后调用 `FlyTrace.capture("open")`。
- `FLY_LEFT` 成功之后仍调用 `FlyTrace.capture("left")`。失败不抽。
- `NAV_FRONT` / `NAV_BACK` / `FLY_RIGHT` 保持现在的 Binder 日志。

`NAV_MODE_ON` 返回 false 时：`generation` 必须在中止路径里增加，使本次 `handle` 已经 `postDelayed` 的 1887 和 1885 看到代次不符而丢弃。现有 `abortSession` → `handle` 会在 steps 非空时 `generation++`。测试要锁住这一点：1900 失败后，把时钟拨过 2000 ms，送出的命令里没有 `NAV_FRONT` 和 `FLY_LEFT`，有中止的 `NAV_MODE_OFF`、`NAV_OFF`、`NAV_BACK`，并且有 `fly.abort 1900 on false`。

1887 返回 false 时，2000 ms 处 `FLY_LEFT` 仍然送出。日志里 1887 是 false，1885 仍按 sink 的返回值记录。

- [ ] 测试：1900 失败不揭层；1887 失败仍发 1885；gap 第一笔是 `none`，第二笔 MCU 的 gap 是 1000。
- [ ] 实现。
- [ ] `sendFlyCommand` 保持在 80 行以内。1900 和广播日志放进 `ClusterFlyMcu` / `ClusterFlyLog` 已有函数，不在 Activity 里拼字符串。

### Task 4: Extra 五键命中

**Files:**

- Modify: `common/src/main/java/com/shilapi/xcertplay/instrument/fly/FlyTrace.kt`
- Modify: `common/src/test/java/com/shilapi/xcertplay/instrument/fly/FlyTraceTest.kt`（没有则创建）

**Interfaces:**

- Consumes: 现有 `COMMAND`、`CAPTURE_DELAY_MILLIS`、`dumpOverrideForTest`
- Produces: `FlyTrace.capture(which: String)`。`which` 只写入日志，取值 `open` 或 `left`。五键每键一行。

`select` 仍只保留含这五个子串的行，最多 16 行，逐行 `fly.extra <which> <原行>`。另外无论有没有原文，都写五条 hit/miss。判定用子串，不用整行相等。

测试用 `dumpOverrideForTest`，不读 logcat：

- 正文含 `导航状态` 和 `setMMI_NavigationMod_indicator:[1, 1`，不含另外三个：对应两行 hit，三行 miss。
- 空正文：五行 miss。
- 退出码非 0：先有 `fly.extra logcat rc=`，再有五行 miss。

- [ ] 测试先红再绿。
- [ ] 不增加 shell 命令的长度。不把 `*:S` 改成抓全部 tag。

### Task 5: 画面各跳的成败和两行汇总

**Files:**

- Create: `common/src/main/java/com/shilapi/xcertplay/instrument/fly/FlyChainLog.kt`
- Create: `common/src/test/java/com/shilapi/xcertplay/instrument/fly/FlyChainLogTest.kt`
- Modify: `common/src/main/java/com/shilapi/xcertplay/instrument/fly/ClusterFlyController.kt`
- Modify: `common/src/main/java/com/shilapi/xcertplay/CarPlayHostActivity.kt` 的 `attachClusterPresentation` 和 `FlyOutputHandoff.begin` 的两个回调
- Modify: `common/src/main/java/com/shilapi/xcertplay/instrument/fly/FlyOutputHandoff.kt`，只给 detach/attach 的 Boolean 一个日志出口，不改阶段顺序

**Interfaces:**

- Consumes: 各跳已经产生的 Boolean / display id
- Produces:
  - `FlyChainLog.commands(result: String, at: String?, mcu1900: String, mcu1887: String, mcu1885: String): String`
  - `FlyChainLog.picture(result: String, at: String?, display: String, show: String, surface: String, detach: String, attach: String, mirror: String, frame: String): String`
  - 取值只有 `true`、`false`、`skip`、`ok`、`fail`、`frame`，以及 display 的 `none` 或十进制 id。`at` 为空则省略 `at=` 这一段（仅 `result=ok` 和 `result=frame` 省略）。

控制器在 1885 的 Binder 结果已知时打 `fly.chain commands`。1900 失败时 `at=1900`，1887 和 1885 为 `skip`。1885 失败时 `at=1885`，1887 用实际 true/false。两笔都 true 且 1887 也 true：`result=ok` 且不写 `at=`。1887 false 但 1885 true：`result=fail at=1887`，1885 仍写 true。这表示命令链有一跳失败，画面链是否继续由 Task 3 决定（继续）。

画面链由 Activity 在这些点写入同一个 `FlyChainLog` 状态，并在失败点或 `onMirrorReady` 打 `fly.chain picture`：

- `chooseClusterDisplay` 返回 null：`at=display`，display=`none`，其余 skip，然后 `onMirrorFailed()`。
- `presentation.show()` 没抛：`fly.display show ok`。抛了：现有失败行，`at=show`，然后盖层。
- Surface 回调非 null：`fly.display surface ready`。null：`fly.display surface lost`，`at=surface`。
- `replaceOutput(null)` 的回调：`fly.display detach true|false`。false 时 `at=detach`。
- `replaceOutput(texture)` 的回调：`fly.display attach true|false`。false 时 `at=attach`。
- `FlyMirrorLog.mirror()` 已经表示 mirror=true。`mirror failed` 表示 mirror=false，`at=mirror`。
- `onMirrorReady`：frame=true，打 `result=frame`。

失败行的未到达字段写 `skip`，已发生的写 true/false。一行汇总在该跳失败时打出，不重复打。`result=frame` 只打一次。

`FlyOutputHandoff` 的四步顺序、失败时交还中控、代数作废过期回调，保持不动。日志加在现有回调上，不加第五步。

- [ ] `FlyChainLogTest` 锁住上面四条示例字符串，逐字相等。
- [ ] 控制器测试：1900 失败打出 `fly.chain commands result=fail at=1900 1900=false 1887=skip 1885=skip`。1885 成功打出 `result=ok` 且三字段 true。
- [ ] 不把 `fly.chain picture result=frame` 写成仪表已打开。注释里写明它只表示 HDMI 虚拟屏换过一次缓冲。

### Task 6: 只跑这一组测试

在 `xr/DiPlay-Legacy-Android-Geely`：

```
./gradlew :common:testDebugUnitTest --tests com.shilapi.xcertplay.instrument.fly.ClusterFlyMcuTest --tests com.shilapi.xcertplay.instrument.fly.ClusterFlySequencerTest --tests com.shilapi.xcertplay.instrument.fly.ClusterFlySessionTest --tests com.shilapi.xcertplay.instrument.fly.ClusterFlyControllerTest --tests com.shilapi.xcertplay.instrument.fly.FlyTraceTest --tests com.shilapi.xcertplay.instrument.fly.FlyChainLogTest --tests com.shilapi.xcertplay.instrument.fly.ClusterFlyGateTest --tests com.shilapi.xcertplay.instrument.fly.FlyMirrorLogTest
```

门禁和镜像日志测试一起跑，是为了确认这次没改它们的契约。不要跑全仓库。

装上车之前用现有出包方式打一版。版本号沿用现在的 geely 递增，不在本计划里新开发布说明。

## 故意不做

- 不仿冒高德签名，不改 `libsigner_verify.so`。
- 不把 `supportDim` 或 `isInNavi` 写进成功条件。
- 不在 Android 里宣称玻璃已换。那一跳没有回执。
- 不因为 `fly.extra` 全 miss 就拆屏。昨天全 miss 时 Binder 仍是 true；miss 只说明 Extra 的 logcat 里没有这些行。
- 不把 1900 失败后再试一次。失败收掉，等下一次左滑。
- 不改纹理镜像的线程、优先级、慢帧阈值。

## 自检

- 打开的三笔 MCU 时刻差是 1000 和 1000，不是现在的 400 然后 1000。
- 关闭不再在右滑后 400 ms 发广播，避免 Extra 在 400 ms 时另发一笔 1900，和 1885 叠在 1000 ms 以内。
- 中止不发 1885 right。
- `PUSHING` 之后的失败仍发 1885 right，因为层已经按 1885 left 揭开。
- 画面链的日志点都落在已有回调上，没有新的解码器生命周期。
