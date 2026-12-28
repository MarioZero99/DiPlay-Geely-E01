# 星瑞 E01：让 Extra 揭开仪表地图页

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 三指左滑之后，华阳仪表离开原来的表盘，中央显示和中控同一路 CarPlay。

**Architecture:** 像素仍走 2026-11-23 的纹理镜像，挂到 `displayId 1`。1900 和 1887 仍由 DiPlay 按现有时刻写入 `RpcService`。揭开地图层的 1885 不再由 DiPlay 写。左滑后 DiPlay 点名把 `com.neusoft.alfus.three_finger`（`direction=left`）发给 `ThreeFingerReceiver`，由系统进程 Extra 写 1885。Extra 日志证明这一笔已经写出，才把画面挂上。日志对不上时不挂画面，也不改由 DiPlay 补写 1885。

**Tech Stack:** Kotlin，Android 5.1 / API 22，现有 `IRpcService` 事务 5，JUnit4。不引入新库。

**Spec:** 本文件即为规格。它替换 `2026-11-24-cluster-page-confirm.md` 里「`FLY_LEFT` 由 DiPlay 写 1885」和「`threefinger miss` 是预期」。那份文件里的 1900、1887、1000 ms 间隔、纹理镜像、禁止 1028、禁止 `DimInteraction` 仍然有效。

## Global Constraints

- 用户说「执行」之前不改代码。
- 不改 `/system`，不改 `Navi.apk`、`XCNaviService`、`Extraservice`。
- 不调用 `DimInteraction.create()`，不调用 `setPresentationToDimSwitch`，不发 `ecarx.intent.action.DIM_PRESENTATION_CTRL`。
- 不恢复 `1028`、`10.255.255.101`、RTP、第二遍编码、流 111、第二路 `OMX.MTK.VIDEO.DECODER.AVC`。
- 不改 `FlyTextureMirror` 的绘制。`fly.display frame` 仍只表示第一张缓冲进了 `displayId 1`。
- 生产路径不得调用 `ClusterFlyMcu.send1885`。该函数和 `ClusterFlyMcuTest` 留着，只用来记住 Extra 写出的那 25 个字节。
- 日志禁止 `name=`。不打负载全文以外的地址、设备名、NAL。
- 每个任务先写会失败的测试，再写实现。
- 任意两笔 DiPlay 自己写的 MCU（1900、1887）至少相隔 `ClusterFlySequencer.MCU_GAP_MILLIS`（1000）。三指广播不是 DiPlay 的 MCU，不刷新 `lastMcuAt`。它排在 1887 之后 1000 ms，Extra 随即写的 1885 因此也落在这 1000 ms 之外。

## 为什么这样就能换页

固件里揭开地图层的只有 Extra 的 `ThreeFingerReceiver`。它收到 action `com.neusoft.alfus.three_finger`、extra `direction=left` 之后，在「正在导航」为真、`device_provisioned != 0`、没有雷达、没有紧急电话、没有倒车时，调用 `RpcManager.sendMessage(1885, [74, 1, …])`。`direction=right` 写出 `[74, 2]`。

这个接收器在清单上没有权限，代码里不看调用者。整份 `system.img` 里这条 action 只出现在 `system_server` 的 `com.android.server.wm.MultiGestureMonitor`，没有登记成只许系统发送。DiPlay 用显式组件广播就能送到。

11 月 11 日这台车的 Extra 日志里出现过 `ThreeFingerReceiver setInfo = [74, 1, …]`。11 月 23 日玻璃不动的那次，是 DiPlay 自己把 1885 写进 Binder，Extra 没有这行。

`sendBroadcast` 没有回执。这一跳算成功，只认 Extra 这次新打出来的两行：`ThreeFingerReceiver left` 和 `setInfo = [74, 1,`。玻璃仍只有驾驶员能确认。

## 时刻

打开，`now` 为左滑被门禁放过的时刻。和现在的 sequencer 相同，不改 `ClusterFlySequencer.open`：

| 时刻 | 命令 | 线上 |
| --- | --- | --- |
| now | `NAV_ON` | 显式广播，`AutoNaviReceiver`，`KEY_TYPE=10019`，`EXTRA_STATE=8` |
| now | `NAV_MODE_ON` | DiPlay 写 MCU 1900 `[1, 1]` |
| now + 1000 | `NAV_FRONT` | DiPlay 写 MCU 1887 `[67, 1]` |
| now + 2000 | `FLY_LEFT` | 显式广播，`ThreeFingerReceiver`，`direction=left`。Extra 写 1885 `[74, 1]` |

`FLY_LEFT` 广播交出去之后，会话进入 `WAITING_FOR_VIDEO`，但是先不调用 `onLayerOpened`。等下面的页证：

| 页证 | 日志 | 接着做什么 |
| --- | --- | --- |
| 这次新出现 `left` 且 `setInfo = [74, 1,` | `fly.extra page open` | `onLayerOpened()`，挂 `displayId 1`，三秒等 Surface |
| 这次新出现 `isNavigation = false` | `fly.extra page denied` | 不挂屏。中止，不发 `FLY_RIGHT` |
| 这次新出现 `isNavigation = true`，但没有新的 `left` | `fly.extra page dropped` | 门禁把这次手势丢了。不挂屏。中止，不发 `FLY_RIGHT` |
| logcat 成功且行数没有增加 | `fly.extra page miss` | 接收器没跑。不挂屏。中止，不发 `FLY_RIGHT`。禁止改由 DiPlay 写 1885 |
| logcat 失败、抽不到、或 3 秒没有回调 | `fly.extra page unconfirmed` | 广播已经发出。仍挂屏，避免慢日志把已经揭开的页空着。链路写 `1885=unconfirmed` |

关闭，`now` 为右滑或断开被门禁放过的时刻。sequencer 不改：

| 时刻 | 命令 | 线上 |
| --- | --- | --- |
| now | `FLY_RIGHT` | 显式广播，`direction=right`。Extra 在导航标志仍为真时写 1885 `[74, 2]` |
| now + 1000 | `NAV_MODE_OFF` | MCU 1900 `[1, 0]` |
| now + 1000 | `NAV_OFF` | 广播 `EXTRA_STATE=9` |
| now + 2000 | `NAV_BACK` | MCU 1887 `[67, 0]` |

右滑不看页证才继续。导航标志必须在 `FLY_RIGHT` 之后才清，否则 Extra 会把关掉手势丢掉，地图页关不上。右滑的页证只写日志：`fly.extra page close` 或 `fly.extra page close miss`。

中止（1900 没送出、广播没交出去、或页证是 denied / dropped / miss）：不发 `FLY_RIGHT`。收回已经发出的模式和前台，沿用 `ClusterFlySession.onAbort` 现有的三步。

## 广播

两则都用显式组件，包名 `com.neusoft.extraservice`。

打开页：

```kotlin
Intent(ClusterFlySequencer.ACTION_THREE_FINGER)
    .setClassName(
        ClusterFlySequencer.PACKAGE_EXTRASERVICE,
        ClusterFlySequencer.RECEIVER_THREE_FINGER,
    )
    .putExtra(ClusterFlySequencer.EXTRA_DIRECTION, ClusterFlySequencer.DIRECTION_LEFT)
```

关掉页把 `DIRECTION_LEFT` 换成 `DIRECTION_RIGHT`。不附加权限，不附加别的 extra。

日志：

```
fly.broadcast page left sent
fly.broadcast page right sent
```

`sendBroadcast` 抛异常时返回 false，控制器走现有的失败中止，日志改为 `fly.abort page send false`。

## 页证

比较同一次滑动前后的两份 `logcat -d -t 200 -s Extra:D '*:S'`。只认增加的行，避免上一次滑动留在缓冲里的 `setInfo` 被当成这一次。

| 子串 | 含义 |
| --- | --- |
| `ThreeFingerReceiver isNavigation = ` | 接收器这次跑了。行尾是 `true` 或 `false` |
| `ThreeFingerReceiver left` | 通过了门禁并准备揭开 |
| `setInfo = [74, 1,` | Extra 写出了揭开 |
| `ThreeFingerReceiver right` | 通过了门禁并准备盖上 |
| `setInfo = [74, 2,` | Extra 写出了盖上 |

`Java` 的 `Arrays.toString` 打出来是 `[74, 1, 0, 0, …]`，所以前缀用 `[74, 1,`，不要要求整段 25 字节。

抽 logcat 仍走 `FlyTrace`，延迟仍是 `CAPTURE_DELAY_MILLIS`（200）。命令字节数仍须低于 220。五个旧键（`导航状态`、`mmi`、`navi-front`、`navi-back`、`threefinger`）每次照旧各写 hit 或 miss。`threefinger miss` 不再是预期成功。

链路里的 `1885` 改成页证，不再是 DiPlay 的 Binder：

```
fly.chain commands result=ok 1900=true 1887=true 1885=true
fly.chain commands result=fail at=1885 1900=true 1887=true 1885=false
fly.chain commands result=unconfirmed 1900=true 1887=true 1885=unconfirmed
```

`result=ok` 只在 1900、1887、页证三者都是 true。`unconfirmed` 仍会挂屏。`false` 不挂屏。

## 上车验收

软件不能把玻璃写成已打开。装上 versionCode 52 的包。高德自己的仪表投屏先关掉。中控已经在显示 CarPlay。左滑之后大约等 5 秒再看玻璃。

通过，四条都要有：

1. 玻璃离开原来的表盘，中央是和中控同一路 CarPlay。
2. 日志有 `fly.broadcast page left sent`。
3. 日志有 `fly.extra page open`，或者仅在抽不到 logcat 时有 `fly.extra page unconfirmed` 且玻璃确实换了。
4. 日志有 `fly.display frame`。

停。出现下面任一条就不要再改报文，也不要回到 DiPlay 自己写 1885、`DimInteraction`、1028：

- `fly.extra page open` 已经有了，玻璃仍是原表盘。Extra 写出了 1885，仪表那头没有翻。
- `fly.extra page miss`。广播没进接收器。
- `fly.extra page denied` 或 `page dropped`。接收器跑了，但导航标志或车况把它丢掉了。

---

### Task 1: 页证

**Files:**

- Modify: `common/src/main/java/com/shilapi/xcertplay/instrument/fly/FlyTrace.kt`
- Test: `common/src/test/java/com/shilapi/xcertplay/instrument/fly/FlyTraceTest.kt`

**Interfaces:**

- Consumes: 现有 `FlyTrace.COMMAND`、`CAPTURE_DELAY_MILLIS`、`dumpOverrideForTest`
- Produces: `enum class PageProof { OPENED, CLOSED, DENIED, DROPPED, MISSING, UNCONFIRMED }`
- Produces: `data class PageWitness(val proof: PageProof)`
- Produces: `FlyTrace.witness(before: String, after: String): PageWitness`
- Produces: `FlyTrace.capture(which: String, before: String? = "", onWitness: (PageWitness) -> Unit = {})`。`before == null` 表示抽 logcat 失败，直接回报 `UNCONFIRMED`，不要拿空串去和 after 比。抽完现有的五行 hit/miss 之后调用 `onWitness`。测试替身同步调用。真机在 `fly-trace` 线程上延迟 200 ms 后调用。
- Produces: `FlyTrace.snapshot(): String?`。调用线程上抽一次现有命令。rc 为 0 时返回正文，否则返回 null。Task 3 才从 Activity 调用；这一任务把函数写好。

- [ ] **Step 1: Write the failing test**

在 `FlyTraceTest` 末尾加上。`before` 里已有一次旧的揭开，新的 `after` 必须靠新增的行来判断。

```kotlin
@Test fun anOldSetInfoDoesNotCountAsThisSwipe() {
    val before = """
        D Extra: ThreeFingerReceiver isNavigation = true
        D Extra: ThreeFingerReceiver left
        D Extra: ThreeFingerReceiver setInfo = [74, 1, 0, 0]
    """.trimIndent()
    assertEquals(PageProof.MISSING, FlyTrace.witness(before, before).proof)
}

@Test fun aNewLeftAndSetInfoOpens() {
    val before = "D Extra: ThreeFingerReceiver setInfo = [74, 1, 0, 0]"
    val after = before + """

        D Extra: ThreeFingerReceiver isNavigation = true
        D Extra: ThreeFingerReceiver left
        D Extra: ThreeFingerReceiver setInfo = [74, 1, 0, 0, 0]
    """.trimIndent()
    assertEquals(PageProof.OPENED, FlyTrace.witness(before, after).proof)
}

@Test fun navigationFalseIsDenied() {
    val after = "D Extra: ThreeFingerReceiver isNavigation = false"
    assertEquals(PageProof.DENIED, FlyTrace.witness("", after).proof)
}

@Test fun navigationTrueWithoutLeftIsDropped() {
    val after = """
        D Extra: ThreeFingerReceiver isNavigation = true
        D Extra: Settings.Global.getIn 恢复出厂设置值 = 1,isRadar = false, isEcall = false, isReversing = true
    """.trimIndent()
    assertEquals(PageProof.DROPPED, FlyTrace.witness("", after).proof)
}

@Test fun aNewRightAndSetInfoCloses() {
    val after = """
        D Extra: ThreeFingerReceiver isNavigation = true
        D Extra: ThreeFingerReceiver right
        D Extra: ThreeFingerReceiver setInfo = [74, 2, 0, 0]
    """.trimIndent()
    assertEquals(PageProof.CLOSED, FlyTrace.witness("", after).proof)
}
```

- [ ] **Step 2: Run test to verify it fails**

Run: `./gradlew :common:testDebugUnitTest --tests com.shilapi.xcertplay.instrument.fly.FlyTraceTest`

Expected: 编译失败，`FlyTrace.witness` 不存在。

- [ ] **Step 3: Write minimal implementation**

在 `FlyTrace.kt` 增加：

```kotlin
enum class PageProof { OPENED, CLOSED, DENIED, DROPPED, MISSING, UNCONFIRMED }

data class PageWitness(val proof: PageProof)

private const val NAVIGATION = "ThreeFingerReceiver isNavigation = "
private const val LEFT = "ThreeFingerReceiver left"
private const val RIGHT = "ThreeFingerReceiver right"
private const val OPEN_INFO = "setInfo = [74, 1,"
private const val CLOSE_INFO = "setInfo = [74, 2,"

fun witness(before: String, after: String): PageWitness {
    val navigationGrew = count(after, NAVIGATION) > count(before, NAVIGATION)
    val leftGrew = count(after, LEFT) > count(before, LEFT) &&
        count(after, OPEN_INFO) > count(before, OPEN_INFO)
    val rightGrew = count(after, RIGHT) > count(before, RIGHT) &&
        count(after, CLOSE_INFO) > count(before, CLOSE_INFO)
    val proof = when {
        leftGrew -> PageProof.OPENED
        rightGrew -> PageProof.CLOSED
        navigationGrew && lastNavigation(after) == false -> PageProof.DENIED
        navigationGrew -> PageProof.DROPPED
        else -> PageProof.MISSING
    }
    return PageWitness(proof)
}

private fun count(body: String, token: String): Int =
    if (token.isEmpty()) 0 else body.split(token).size - 1

private fun lastNavigation(body: String): Boolean? {
    val at = body.lastIndexOf(NAVIGATION)
    if (at < 0) return null
    return body.startsWith("true", at + NAVIGATION.length)
}
```

把 `capture` 改成：

```kotlin
fun snapshot(): String? {
    val override = dumpOverrideForTest
    if (override != null) return override().second
    if (!RootShellBridge.isAvailable()) return null
    val dump = dumpFromDevice()
    return if (dump.first == 0) dump.second else null
}

fun capture(which: String, before: String? = "", onWitness: (PageWitness) -> Unit = {}) {
    val override = dumpOverrideForTest
    if (override != null) {
        val dump = override()
        record(which, dump)
        onWitness(if (before == null) PageWitness(PageProof.UNCONFIRMED) else witnessOf(dump, before))
        return
    }
    Thread({
        try {
            Thread.sleep(CAPTURE_DELAY_MILLIS)
        } catch (_: InterruptedException) {
            onWitness(PageWitness(PageProof.UNCONFIRMED))
            return@Thread
        }
        val dump = dumpFromDevice()
        record(which, dump)
        onWitness(if (before == null) PageWitness(PageProof.UNCONFIRMED) else witnessOf(dump, before))
    }, "fly-trace").apply { isDaemon = true }.start()
}

private fun witnessOf(dump: Pair<Int?, String>, before: String): PageWitness {
    val rc = dump.first
    if (rc == null || rc != 0) return PageWitness(PageProof.UNCONFIRMED)
    return witness(before, dump.second)
}
```

现有两处 `FlyTrace.capture("open")` 和 `FlyTrace.capture("left")` 仍能编译：新参数都有默认值。Task 3 会换掉 `"left"` 那一次的调用方式。

- [ ] **Step 4: Run test to verify it passes**

Run: `./gradlew :common:testDebugUnitTest --tests com.shilapi.xcertplay.instrument.fly.FlyTraceTest`

Expected: PASS

- [ ] **Step 5: Commit**

```bash
git add common/src/main/java/com/shilapi/xcertplay/instrument/fly/FlyTrace.kt \
  common/src/test/java/com/shilapi/xcertplay/instrument/fly/FlyTraceTest.kt
git commit -m "feat(fly): judge the page from Extra's new lines"
```

---

### Task 2: 页证之后才挂画面

**Files:**

- Modify: `common/src/main/java/com/shilapi/xcertplay/instrument/fly/ClusterFlyController.kt`
- Modify: `common/src/main/java/com/shilapi/xcertplay/instrument/fly/ClusterFlyLog.kt`
- Modify: `common/src/main/java/com/shilapi/xcertplay/instrument/fly/FlyChainLog.kt`
- Test: `common/src/test/java/com/shilapi/xcertplay/instrument/fly/ClusterFlyControllerTest.kt`
- Test: `common/src/test/java/com/shilapi/xcertplay/instrument/fly/FlyChainLogTest.kt`

**Interfaces:**

- Consumes: `PageWitness`、`PageProof`
- Produces: `ClusterFlyController` 新参数 `confirmPage: (FlyCommand, (PageWitness) -> Unit) -> Unit`
- 默认实现同步回报 `FLY_LEFT → OPENED`、`FLY_RIGHT → CLOSED`，这样现有测试不用每个都补回调。Activity 在 Task 3 必须换成真机回调，不能用这个默认。
- `isMcu` 把 `FLY_LEFT` 和 `FLY_RIGHT` 算作非 MCU，不写 `fly.mcu gap`，不更新 `lastMcuAt`。

- [ ] **Step 1: Write the failing test**

在 `ClusterFlyControllerTest` 增加。默认回调仍让现有 `a completed open prints the command chain` 看到 `1885=true`。

```kotlin
@Test fun aDeniedPageDoesNotOpenTheLayerOrCoverIt() {
    val controller = ClusterFlyController(
        commands = { sent.add(it); true },
        showWarning = { warnings.add(it) },
        log = { lines.add(it) },
        clock = { now },
        postDelayed = { delay, action -> scheduled.add(delay to action) },
        onLayerOpened = { error("page was not opened") },
        confirmPage = { _, report -> report(PageWitness(PageProof.DENIED)) },
    )
    openToLeft(controller)
    assertEquals(FlyPhase.IDLE, controller.phase)
    assertFalse(sent.contains(FlyCommand.FLY_RIGHT))
    assertTrue(lines.contains("fly.extra page denied"))
    assertTrue(lines.contains("fly.abort page denied"))
    assertTrue(
        lines.contains("fly.chain commands result=fail at=1885 1900=true 1887=true 1885=false"),
    )
}

@Test fun anUnconfirmedPageStillOpensTheLayer() {
    val opened = mutableListOf<String>()
    val controller = ClusterFlyController(
        commands = { sent.add(it); true },
        showWarning = { warnings.add(it) },
        log = { lines.add(it) },
        clock = { now },
        postDelayed = { delay, action -> scheduled.add(delay to action) },
        onLayerOpened = { opened.add("opened") },
        confirmPage = { _, report -> report(PageWitness(PageProof.UNCONFIRMED)) },
    )
    openToLeft(controller)
    assertEquals(listOf("opened"), opened)
    assertEquals(FlyPhase.WAITING_FOR_VIDEO, controller.phase)
    assertTrue(lines.contains("fly.extra page unconfirmed"))
    assertTrue(
        lines.contains(
            "fly.chain commands result=unconfirmed 1900=true 1887=true 1885=unconfirmed",
        ),
    )
}
```

把 `failed 1885 aborts without waiting or fly right` 里的 `fly.abort 1885 left false` 改成 `fly.abort page send false`。

- [ ] **Step 2: Run test to verify it fails**

Run: `./gradlew :common:testDebugUnitTest --tests com.shilapi.xcertplay.instrument.fly.ClusterFlyControllerTest`

Expected: 编译失败，没有 `confirmPage` 参数；或新测试 FAIL，`onLayerOpened` 在页证之前就被调用。

- [ ] **Step 3: Write minimal implementation**

`FlyChainLog` 增加 `const val UNCONFIRMED = "unconfirmed"`。`commands()` 不改格式。

`ClusterFlyLog` 增加：

```kotlin
fun page(proof: PageProof): String = when (proof) {
    PageProof.OPENED -> "fly.extra page open"
    PageProof.CLOSED -> "fly.extra page close"
    PageProof.DENIED -> "fly.extra page denied"
    PageProof.DROPPED -> "fly.extra page dropped"
    PageProof.MISSING -> "fly.extra page miss"
    PageProof.UNCONFIRMED -> "fly.extra page unconfirmed"
}

fun pageCloseMiss(): String = "fly.extra page close miss"
```

`ClusterFlyController` 增加参数，放在 `onPictureFailed` 之后：

```kotlin
private val confirmPage: (FlyCommand, (PageWitness) -> Unit) -> Unit = { command, report ->
    val proof = if (command == FlyCommand.FLY_LEFT) PageProof.OPENED else PageProof.CLOSED
    report(PageWitness(proof))
},
```

`isMcu` 改为：

```kotlin
private fun isMcu(command: FlyCommand): Boolean = when (command) {
    FlyCommand.NAV_ON, FlyCommand.NAV_OFF, FlyCommand.FLY_LEFT, FlyCommand.FLY_RIGHT -> false
    else -> true
}
```

`sendStep` 里 `FLY_LEFT` 成功时不要立刻 `onLayerOpened()`。交出去之后：

```kotlin
if (step.command == FlyCommand.FLY_LEFT) {
    if (!ok) {
        abortSession("page send false")
        return
    }
    handle(session.onWaitTimeout(clock()))
    val generationAtSend = generation
    confirmPage(step.command) { witness ->
        synchronized(lock) {
            if (generation != generationAtSend) return@synchronized
            applyOpenWitness(witness)
        }
    }
    return
}
if (step.command == FlyCommand.FLY_RIGHT && ok) {
    confirmPage(step.command) { witness ->
        synchronized(lock) {
            log(
                if (witness.proof == PageProof.CLOSED) {
                    ClusterFlyLog.page(PageProof.CLOSED)
                } else {
                    ClusterFlyLog.pageCloseMiss()
                },
            )
        }
    }
}
```

`applyOpenWitness` 单独成函数，避免 `sendStep` 超过 80 行：

```kotlin
private fun applyOpenWitness(witness: PageWitness) {
    log(ClusterFlyLog.page(witness.proof))
    when (witness.proof) {
        PageProof.OPENED -> {
            chain1885 = FlyChainLog.TRUE
            emitChain(FlyChainLog.OK, null)
            if (session.currentPhase == FlyPhase.WAITING_FOR_VIDEO) {
                onLayerOpened()
                scheduleVideoTimeout()
            }
        }
        PageProof.UNCONFIRMED -> {
            chain1885 = FlyChainLog.UNCONFIRMED
            emitChain(FlyChainLog.UNCONFIRMED, "1885")
            if (session.currentPhase == FlyPhase.WAITING_FOR_VIDEO) {
                onLayerOpened()
                scheduleVideoTimeout()
            }
        }
        else -> {
            chain1885 = FlyChainLog.FALSE
            emitChain(FlyChainLog.FAIL, "1885")
            abortSession("page ${witness.proof.name.lowercase()}")
        }
    }
}
```

把现有 `emitChain()` 改成接受 `result` 和 `at`，不要再自己从三个字段推断 `unconfirmed`。1900 失败那条仍调用 `emitChain(FlyChainLog.FAIL, "1900")`。`recordChain` 不再在 `FLY_LEFT` 时写入 `chain1885` 或打印链路；那一行只由 `applyOpenWitness` 打印。

`confirmPage` 的默认实现是同步的，并且从 `sendStep` 已持有的锁里调用。`applyOpenWitness` 由回调再取同一把锁。Java 的锁可重入，测试不会死锁。Activity 的回调必须切回主线程再 `report`，见 Task 3。

- [ ] **Step 4: Run test to verify it passes**

Run: `./gradlew :common:testDebugUnitTest --tests com.shilapi.xcertplay.instrument.fly.ClusterFlyControllerTest --tests com.shilapi.xcertplay.instrument.fly.FlyChainLogTest`

Expected: PASS。`the first mcu has no gap and the next one is one second` 仍 PASS：间隙只打在 1900 和 1887 上。

- [ ] **Step 5: Commit**

```bash
git add common/src/main/java/com/shilapi/xcertplay/instrument/fly/ClusterFlyController.kt \
  common/src/main/java/com/shilapi/xcertplay/instrument/fly/ClusterFlyLog.kt \
  common/src/main/java/com/shilapi/xcertplay/instrument/fly/FlyChainLog.kt \
  common/src/test/java/com/shilapi/xcertplay/instrument/fly/ClusterFlyControllerTest.kt \
  common/src/test/java/com/shilapi/xcertplay/instrument/fly/FlyChainLogTest.kt
git commit -m "feat(fly): attach the picture only after Extra opens the page"
```

---

### Task 3: 把三指点名发给 Extra

**Files:**

- Modify: `common/src/main/java/com/shilapi/xcertplay/CarPlayHostActivity.kt`（`flyController` 约 2573 行，`sendFlyCommand` 约 2776 行）
- Modify: `common/src/main/java/com/shilapi/xcertplay/instrument/fly/ClusterFlyLog.kt`（Task 2 已加 `page`；这里加广播行）
- Test: `common/src/test/java/com/shilapi/xcertplay/instrument/fly/ClusterFlyLogTest.kt`

**Interfaces:**

- Consumes: `ClusterFlySequencer.ACTION_THREE_FINGER`、`PACKAGE_EXTRASERVICE`、`RECEIVER_THREE_FINGER`、`EXTRA_DIRECTION`、`DIRECTION_LEFT`、`DIRECTION_RIGHT`
- Consumes: `FlyTrace.capture(which, before, onWitness)`、`ClusterFlyController.confirmPage`
- Produces: `ClusterFlyLog.pageBroadcast(open: Boolean): String`

Activity 没有可单测的广播替身。这一跳的合同是日志字符串，外加 `sendFlyCommand` 里不再出现 `ClusterFlyMcu.send1885`。

- [ ] **Step 1: Write the failing test**

在 `ClusterFlyLogTest` 增加：

```kotlin
@Test fun pageBroadcastNamesTheDirection() {
    assertEquals("fly.broadcast page left sent", ClusterFlyLog.pageBroadcast(open = true))
    assertEquals("fly.broadcast page right sent", ClusterFlyLog.pageBroadcast(open = false))
}
```

- [ ] **Step 2: Run test to verify it fails**

Run: `./gradlew :common:testDebugUnitTest --tests com.shilapi.xcertplay.instrument.fly.ClusterFlyLogTest`

Expected: 编译失败，`pageBroadcast` 不存在。

- [ ] **Step 3: Write minimal implementation**

`ClusterFlyLog`：

```kotlin
fun pageBroadcast(open: Boolean): String =
    "fly.broadcast page ${if (open) "left" else "right"} sent"
```

`flyController()` 增加 `confirmPage`。先抽一份 before，再把结果交给控制器。回调切回主线程，避免在 `fly-trace` 线程上动界面：

```kotlin
confirmPage = { command, report ->
    val open = command == FlyCommand.FLY_LEFT
    val before = FlyTrace.snapshot()
    FlyTrace.capture(if (open) "left" else "right", before) { witness ->
        runOnUiThread { report(witness) }
    }
},
```

`snapshot()` 已在 Task 1。这里只调用。`before == null` 时 Task 1 的 `capture` 回报 `UNCONFIRMED`。

`sendFlyCommand` 的 `FLY_LEFT` / `FLY_RIGHT` 分支整个换成广播，删除对 `ClusterFlyMcu.send1885` 的调用：

```kotlin
FlyCommand.FLY_LEFT, FlyCommand.FLY_RIGHT -> {
    val open = command == FlyCommand.FLY_LEFT
    try {
        sendBroadcast(
            Intent(ClusterFlySequencer.ACTION_THREE_FINGER)
                .setClassName(
                    ClusterFlySequencer.PACKAGE_EXTRASERVICE,
                    ClusterFlySequencer.RECEIVER_THREE_FINGER,
                )
                .putExtra(
                    ClusterFlySequencer.EXTRA_DIRECTION,
                    if (open) ClusterFlySequencer.DIRECTION_LEFT else ClusterFlySequencer.DIRECTION_RIGHT,
                ),
        )
    } catch (thrown: RuntimeException) {
        DiagLog.w(ClusterFlyLog.TAG, "fly.broadcast page failed ${thrown.javaClass.simpleName}")
        return false
    }
    DiagLog.i(ClusterFlyLog.TAG, ClusterFlyLog.pageBroadcast(open))
    true
}
```

`NAV_ON` 之后现有的 `FlyTrace.capture("open")` 保留，它只记录 1900 那几行，不决定挂屏。

用仓库搜索确认 `common/src/main` 里不再有 `send1885(`。测试源码里的 `ClusterFlyMcuTest` 保留。

- [ ] **Step 4: Run test to verify it passes**

Run: `./gradlew :common:testDebugUnitTest --tests com.shilapi.xcertplay.instrument.fly.ClusterFlyLogTest --tests com.shilapi.xcertplay.instrument.fly.FlyTraceTest --tests com.shilapi.xcertplay.instrument.fly.ClusterFlyControllerTest`

Expected: PASS

- [ ] **Step 5: Commit**

```bash
git add common/src/main/java/com/shilapi/xcertplay/CarPlayHostActivity.kt \
  common/src/main/java/com/shilapi/xcertplay/instrument/fly/ClusterFlyLog.kt \
  common/src/main/java/com/shilapi/xcertplay/instrument/fly/FlyTrace.kt \
  common/src/test/java/com/shilapi/xcertplay/instrument/fly/ClusterFlyLogTest.kt
git commit -m "feat(fly): ask Extra to open the cluster page"
```

---

### Task 4: 让车上认得出这一包

**Files:**

- Modify: `mobile/build.gradle.kts`（`versionCode`、`versionName`）

**Interfaces:**

- Consumes: 现在是 `versionCode = 51`、`versionName = "0.5.1-geely"`
- Produces: `versionCode = 52`、`versionName = "0.5.2-geely"`

同一 versionCode 车机可能拒装。这一跳没有单测。

- [ ] **Step 1: 改版本**

`mobile/build.gradle.kts` 两行改为 52 和 `0.5.2-geely`。

- [ ] **Step 2: 打出车上的包并核对**

Run: `scripts/package-geely.sh`

这是现有的吉利发布脚本，它调用 `:mobile:assembleStandaloneRelease`。没有签名材料时它会失败，那就停在失败输出上，不要改成 `assembleDebug` 充数。

Expected: 产物 versionCode 是 52，versionName 是 `0.5.2-geely`。不要把 apk 放进 git。

- [ ] **Step 3: Commit**

```bash
git add mobile/build.gradle.kts
git commit -m "chore(fly): mark the Extra page build as 0.5.2"
```

---

## 不要做的事

- 页证是 `MISSING`、`DENIED`、`DROPPED` 时，不要补写 `ClusterFlyMcu.send1885`。
- 不要发 `DIM_PRESENTATION_CTRL`。那个接收器在导航标志为假时会把 1885 收成 `[74, 0]`。
- 不要为了等页证去改 sequencer 的 0 / 1000 / 2000。
- 不要在 `snapshot()` 里执行 `logcat -c`。那会清掉别的诊断。

## 执行之后的自检

```bash
./gradlew :common:testDebugUnitTest \
  --tests com.shilapi.xcertplay.instrument.fly.FlyTraceTest \
  --tests com.shilapi.xcertplay.instrument.fly.ClusterFlyControllerTest \
  --tests com.shilapi.xcertplay.instrument.fly.ClusterFlyLogTest \
  --tests com.shilapi.xcertplay.instrument.fly.FlyChainLogTest \
  --tests com.shilapi.xcertplay.instrument.fly.ClusterFlySequencerTest \
  --tests com.shilapi.xcertplay.instrument.fly.ClusterFlySessionTest \
  --tests com.shilapi.xcertplay.instrument.fly.ClusterFlyMcuTest
```

`rg "send1885\\(" common/src/main` 只能剩 `ClusterFlyMcu.kt` 里的定义。`CarPlayHostActivity` 里必须有 `RECEIVER_THREE_FINGER`。
