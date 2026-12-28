# 仪表裁剪入口与单流镜像卡死修复 Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 让车机设置里真能调到仪表裁剪，把没人调用的整页 `settings()` 删掉，并让单流镜像在丢帧、异常和仪表慢交换时不再把主屏一起卡死。

**Architecture:** 活的设置页是 `settingsScreen()` → `SettingsScreenView` 的「显示与性能」页签，裁剪卡只挂在这里和仍可达的 `page=display` 深链上，两处共用 `clusterCropCard()`。缩放默认值与旧值迁移放在 `FlyClusterCropSettings` / `AirPlayPersistence`。帧调度从 `FlyTextureMirror` 里抽出纯逻辑 `FlyMirrorFrameGate`，GL 线程只按这个门闩决定是否再 post、是否画仪表、是否把连续失败交给已有的 `onBroken()`。

**Tech Stack:** Kotlin、Android View（设置页无 XML 布局）、SharedPreferences、EGL/GLES、JUnit4、Robolectric、`./gradlew :common:testDebugUnitTest`。

**Spec:** 无单独设计文档。决策以本文 Global Constraints 为准，依据是 `DiPlay-Legacy-Android-Geely` 提交 `a15c14fa` 上的代码核对。

## Global Constraints

- 工作目录是 `DiPlay-Legacy-Android-Geely`。基线提交 `a15c14fa`。
- `FlyClusterCropSettings.DEFAULT_ZOOM_PERCENT` 改为 **140**。水平/垂直中心仍是 35 / 50。140 时 `span ≈ 0.714`，`u1 < 0.72`，现有 `FlyClusterCropTest.mapFocusPreservesAspectRatioAndTrimsRightCards` 继续成立。不改成 130。
- 旧默认值迁移只发生一次：已写入的缩放是 **150**，且水平 35、垂直 50，且还没有迁移标记时，改写成 140 并打上标记。用户改过中心或改过缩放的值保持不动。之后用户再把缩放调回 150 不会被再次改写。键从未写过时，读取直接落到新默认 140，不写标记。
- 仪表窗口最小绘制间隔 **66ms**（约 15fps）。主屏仍是每一帧 `updateTexImage()` + 绘制 + `eglSwapBuffers`。`pendingClusterCrop != null` 时这一帧必须画仪表。
- 删掉整页 `settings()` 以及 `render()` 里已经走不到的 `"settings" -> settings(content)`。保留 `page=display` 的 `displaySettings()` 和 `page=system` 的 `systemSettings()`，`SettingsPagesUiTest` 仍从 Intent 打开这两条路由。
- 连续失败阈值沿用 3 次，然后调用现有 `onBroken()`。单帧异常只打日志，不让 `Looper.loop()` 退出。
- 单测命令在 `DiPlay-Legacy-Android-Geely` 下执行。不要为了本计划去改主屏帧率、解码器或 CarPlay 协议。

---

### Task 1: 删掉没人调用的整页 `settings()`

**Files:**
- Modify: `common/src/main/java/com/shilapi/xcertplay/DiPlayActivity.kt`（约 562–568 的 `when`，以及 959–1012 的 `settings()`）
- Test: `common/src/test/java/com/shilapi/xcertplay/SettingsPagesUiTest.kt`（不改断言，拿来证明活的设置页还在）

**Interfaces:**
- Consumes: `render()` 在 `page == "settings"` 时已经 `return settingsScreen()`，后面的 `when` 走不到 `"settings"`。
- Produces: 仓库里不再有 `fun settings(`。`displaySettings()`、`displayCards()`、`systemSettings()` 保持原签名。

- [ ] **Step 1: 确认没有调用点**

Run:

```bash
rg -n "fun settings\\(|settings\\(content\\)" common/src/main
```

Expected: 只有 `DiPlayActivity.kt` 里的定义，以及 `when (page)` 的 `"settings" -> settings(content)`。没有测试直接调用这个函数。

- [ ] **Step 2: 删掉死分支和函数**

在 `render()` 的 `when` 里删掉这一行：

```kotlin
"settings" -> settings(content)
```

删掉从 KDoc「Every setting there is...」到 `settings()` 函数结束的整段（当前约 959–1012 行）。不要删 `bucket()`、`displayCards()`、`systemCards()`。

- [ ] **Step 3: 跑现有设置页测试**

Run:

```bash
./gradlew :common:testDebugUnitTest --tests com.shilapi.xcertplay.SettingsPagesUiTest
```

Expected: PASS。`open("settings")` 仍走 `settingsScreen()`，`open("display")` 仍走 `displaySettings()`。

- [ ] **Step 4: Commit**

```bash
git add common/src/main/java/com/shilapi/xcertplay/DiPlayActivity.kt
git commit -m "$(cat <<'EOF'
refactor: remove the unused full-page settings()

The gear opens settingsScreen(). The old stacked page was unreachable
after that early return, so the duplicate builder is gone.
EOF
)"
```

---

### Task 2: 把裁剪卡挂进活的「显示与性能」页签，并让预设按钮刷新数字

**Files:**
- Modify: `common/src/main/java/com/shilapi/xcertplay/DiPlayActivity.kt`（`buildDisplaySection` 约 785–789 行，`clusterCropCard` 约 1370–1414 行）
- Modify: `common/src/main/res/values/strings.xml`
- Modify: `common/src/main/res/values-zh-rCN/strings.xml`
- Test: `common/src/test/java/com/shilapi/xcertplay/SettingsPagesUiTest.kt`

**Interfaces:**
- Consumes: `clusterCropCard(columns)`、`clusterMediaMetadataCard(columns)`、`AirPlayPersistence.saveClusterCropSettings`、`FlyLiveCrop.apply`、`FlyClusterCropSettings.ZOOM_STEP_PERCENT`、`DiPlayActivity.EXTRA_SETTINGS_TAB`（值 `"settings_tab"`）。
- Produces: 设置页视图树里出现标题 `Cluster Map Crop & Zoom`。按钮文案 `Zoom out`、`Zoom in`、`Default Map`、`Adjust Live in CarPlay`。点缩放或「默认地图」后会 `render()`，状态行跟着变。

- [ ] **Step 1: 写会失败的界面测试**

在 `SettingsPagesUiTest` 末尾增加：

```kotlin
@Test fun theDisplayTabShowsClusterCropControls() {
    val intent = Intent(RuntimeEnvironment.getApplication(), DiPlayActivity::class.java)
        .putExtra("page", "settings")
        .putExtra(DiPlayActivity.EXTRA_SETTINGS_TAB, "display")
    val activity = Robolectric.buildActivity(DiPlayActivity::class.java, intent).setup().get()
    val shown = texts(activity)
    assertTrue("crop card is on the display tab", "Cluster Map Crop & Zoom" in shown)
    assertTrue(shown.any { it == "Zoom out" })
    assertTrue(shown.any { it == "Zoom in" })
    assertTrue("Default Map" in shown)
    val zoomOut = views<Button>(activity).first { it.text?.toString() == "Zoom out" }
    zoomOut.performClick()
    val after = texts(activity)
    assertTrue(
        "the status line follows the stored zoom",
        after.any { it.startsWith("Mirror 1.45×") || it.startsWith("Mirror 1.35×") },
    )
}
```

`1.45×` 是当前默认 150 减一步 5。Task 3 把默认改成 140 之后，同一次点击会变成 `Mirror 1.35×`。断言写成两个前缀，两个任务都绿。若默认已经是 140，只有 `1.35×` 会出现，测试仍然通过。

- [ ] **Step 2: 跑测试，确认失败**

Run:

```bash
./gradlew :common:testDebugUnitTest --tests com.shilapi.xcertplay.SettingsPagesUiTest.theDisplayTabShowsClusterCropControls
```

Expected: FAIL，文案里没有 `Cluster Map Crop & Zoom`。活页签的 `buildDisplaySection` 只调用了 `displayPerformanceCard()`。

- [ ] **Step 3: 挂上卡片，并给卡片加上缩放按钮**

`values/strings.xml` 在 `cluster_crop_zoom` 旁增加：

```xml
<string name="cluster_crop_zoom_out">Zoom out</string>
<string name="cluster_crop_zoom_in">Zoom in</string>
```

`values-zh-rCN/strings.xml` 同样位置增加：

```xml
<string name="cluster_crop_zoom_out">缩小</string>
<string name="cluster_crop_zoom_in">放大</string>
```

`buildDisplaySection` 改成：

```kotlin
buildDisplaySection = { col ->
    val columns = CardColumns(col)
    bucket(columns, R.string.display_and_audio, R.string.display_and_audio_hint, R.string.apply_reconnects_carplay_for_size_resolution_music_buffer)
    displayPerformanceCard(columns)
    clusterCropCard(columns)
    clusterMediaMetadataCard(columns)
},
```

不要把 `audioRoutingCard` 再挂进这个页签。音频已经在 `buildAudioSection`。

在 `clusterCropCard` 里，现有那一行按钮之前插入缩放行，并让「默认地图」写完后重绘：

```kotlin
private fun applyClusterCrop(settings: com.shilapi.xcertplay.instrument.fly.FlyClusterCropSettings) {
    val safe = settings.sanitized()
    AirPlayPersistence.saveClusterCropSettings(this, safe)
    com.shilapi.xcertplay.instrument.fly.FlyLiveCrop.apply(safe.toCrop())
    render()
}

private fun nudgeClusterZoom(deltaPercent: Int) {
    val current = AirPlayPersistence.loadClusterCropSettings(this)
    applyClusterCrop(current.copy(zoomPercent = current.zoomPercent + deltaPercent))
}
```

缩放行加在状态文字下面、现有按钮行上面：

```kotlin
val zoomRow = LinearLayout(this).apply {
    orientation = LinearLayout.HORIZONTAL
    gravity = android.view.Gravity.CENTER_VERTICAL
}
zoomRow.addView(button(getString(R.string.cluster_crop_zoom_out), false) {
    nudgeClusterZoom(-com.shilapi.xcertplay.instrument.fly.FlyClusterCropSettings.ZOOM_STEP_PERCENT)
})
zoomRow.addView(android.view.View(this), LinearLayout.LayoutParams(dp(12), 1))
zoomRow.addView(button(getString(R.string.cluster_crop_zoom_in), false) {
    nudgeClusterZoom(com.shilapi.xcertplay.instrument.fly.FlyClusterCropSettings.ZOOM_STEP_PERCENT)
})
card.addView(zoomRow)
card.addView(space(12))
```

「默认地图」按钮的点击改成：

```kotlin
row.addView(button(getString(R.string.cluster_crop_preset_map), false) {
    applyClusterCrop(com.shilapi.xcertplay.instrument.fly.FlyClusterCropSettings.MAP_FOCUS)
    toast(getString(R.string.cluster_crop_preset_map))
})
```

`sanitized()` 会把缩放夹在 100 和 250 之间，按钮不用自己夹。`render()` 开头会记下当前滚动位置，重绘后 `restoreScroll` 会拉回去。

`page=display` 仍调用 `displayCards()` → `clusterCropCard()`，深链页会同时出现这两个按钮。同一页上按钮文案都不重复，`noPageOffersTheSameActionTwice` 可以保持。

- [ ] **Step 4: 再跑测试**

Run:

```bash
./gradlew :common:testDebugUnitTest --tests com.shilapi.xcertplay.SettingsPagesUiTest
```

Expected: PASS。

- [ ] **Step 5: Commit**

```bash
git add common/src/main/java/com/shilapi/xcertplay/DiPlayActivity.kt \
  common/src/main/res/values/strings.xml \
  common/src/main/res/values-zh-rCN/strings.xml \
  common/src/test/java/com/shilapi/xcertplay/SettingsPagesUiTest.kt
git commit -m "$(cat <<'EOF'
fix: show cluster crop controls on the live display tab

The crop card existed only on the unused stacked settings page. The
display tab now hosts it, including zoom steps that redraw the readout.
EOF
)"
```

---

### Task 3: 默认缩放改为 140，并迁移一次未改过的旧默认值

**Files:**
- Modify: `common/src/main/java/com/shilapi/xcertplay/instrument/fly/FlyClusterCrop.kt`（`DEFAULT_ZOOM_PERCENT`）
- Modify: `common/src/main/java/com/shilapi/xcertplay/AirPlayPersistence.kt`（`loadClusterCropSettings`，约 708–725 行）
- Test: `common/src/test/java/com/shilapi/xcertplay/instrument/fly/FlyClusterCropTest.kt`
- Create: `common/src/test/java/com/shilapi/xcertplay/ClusterCropPersistenceTest.kt`

**Interfaces:**
- Consumes: SharedPreferences 文件名 `xcertplay_airplay`。现有键 `cluster_crop_zoom_percent`、`cluster_crop_center_u_percent`、`cluster_crop_center_v_percent`。
- Produces: `FlyClusterCropSettings.DEFAULT_ZOOM_PERCENT == 140`。`FlyClusterCropSettings.LEGACY_DEFAULT_ZOOM_PERCENT == 150`，只给迁移用。新键 `cluster_crop_zoom_v140_migrated`。`AirPlayPersistence.loadClusterCropSettings` 在返回前完成迁移。

- [ ] **Step 1: 写裁剪几何测试**

在 `FlyClusterCropTest` 增加：

```kotlin
@Test
fun mapFocusDefaultZoomIs140() {
    assertEquals(140, FlyClusterCropSettings.DEFAULT_ZOOM_PERCENT)
    assertEquals(140, FlyClusterCropSettings.MAP_FOCUS.zoomPercent)
    val crop = FlyClusterCrop.MAP_FOCUS
    assertEquals(crop.u1 - crop.u0, 1f / 1.40f, 1e-4f)
}
```

已有的 `mapFocusPreservesAspectRatioAndTrimsRightCards` 不要放宽 `u1 < 0.72f`。

- [ ] **Step 2: 写迁移测试**

新建 `ClusterCropPersistenceTest.kt`：

```kotlin
package com.shilapi.xcertplay

import android.content.Context
import com.shilapi.xcertplay.instrument.fly.FlyClusterCropSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class ClusterCropPersistenceTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private val prefs get() = context.getSharedPreferences("xcertplay_airplay", Context.MODE_PRIVATE)

    @Test fun aFreshInstallReadsTheNewDefaultWithoutWritingAMigrationFlag() {
        prefs.edit().clear().commit()
        val loaded = AirPlayPersistence.loadClusterCropSettings(context)
        assertEquals(140, loaded.zoomPercent)
        assertEquals(35, loaded.centerUPercent)
        assertEquals(50, loaded.centerVPercent)
        assertFalse(prefs.contains("cluster_crop_zoom_percent"))
        assertFalse(prefs.contains("cluster_crop_zoom_v140_migrated"))
    }

    @Test fun anUntouchedLegacyDefaultIsRewrittenOnce() {
        prefs.edit().clear().commit()
        prefs.edit()
            .putInt("cluster_crop_zoom_percent", 150)
            .putInt("cluster_crop_center_u_percent", 35)
            .putInt("cluster_crop_center_v_percent", 50)
            .commit()
        val loaded = AirPlayPersistence.loadClusterCropSettings(context)
        assertEquals(140, loaded.zoomPercent)
        assertEquals(140, prefs.getInt("cluster_crop_zoom_percent", -1))
        assertTrue(prefs.getBoolean("cluster_crop_zoom_v140_migrated", false))
        prefs.edit().putInt("cluster_crop_zoom_percent", 150).commit()
        val again = AirPlayPersistence.loadClusterCropSettings(context)
        assertEquals(150, again.zoomPercent)
    }

    @Test fun aCustomCropIsLeftAlone() {
        prefs.edit().clear().commit()
        prefs.edit()
            .putInt("cluster_crop_zoom_percent", 160)
            .putInt("cluster_crop_center_u_percent", 40)
            .putInt("cluster_crop_center_v_percent", 50)
            .commit()
        val loaded = AirPlayPersistence.loadClusterCropSettings(context)
        assertEquals(160, loaded.zoomPercent)
        assertEquals(40, loaded.centerUPercent)
        assertTrue(prefs.getBoolean("cluster_crop_zoom_v140_migrated", false))
    }
}
```

第三条覆盖「缩放不是 150」的自定义值。中心被改过、缩放仍是 150 的情况在实现里同样不改写，下面的实现用三个字段一起判断。

- [ ] **Step 3: 跑测试，确认失败**

Run:

```bash
./gradlew :common:testDebugUnitTest --tests com.shilapi.xcertplay.instrument.fly.FlyClusterCropTest --tests com.shilapi.xcertplay.ClusterCropPersistenceTest
```

Expected: `mapFocusDefaultZoomIs140` 失败（当前是 150）。迁移测试失败（读出来仍是 150，且没有迁移标记）。

- [ ] **Step 4: 改默认值并做一次性迁移**

`FlyClusterCrop.kt` 的 companion 里：

```kotlin
const val DEFAULT_ZOOM_PERCENT = 140
const val LEGACY_DEFAULT_ZOOM_PERCENT = 150
```

`MAP_FOCUS` 继续用 `DEFAULT_ZOOM_PERCENT`，不要再写死 150。

`AirPlayPersistence` 增加私有常量：

```kotlin
private const val KEY_CLUSTER_CROP_ZOOM_MIGRATED = "cluster_crop_zoom_v140_migrated"
```

把 `loadClusterCropSettings` 换成：

```kotlin
fun loadClusterCropSettings(context: Context): FlyClusterCropSettings {
    val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    if (prefs.contains(KEY_CLUSTER_CROP_ZOOM_PERCENT) &&
        !prefs.getBoolean(KEY_CLUSTER_CROP_ZOOM_MIGRATED, false)
    ) {
        val zoom = prefs.getInt(KEY_CLUSTER_CROP_ZOOM_PERCENT, FlyClusterCropSettings.DEFAULT_ZOOM_PERCENT)
        val centerU = prefs.getInt(KEY_CLUSTER_CROP_CENTER_U_PERCENT, FlyClusterCropSettings.DEFAULT_CENTER_U_PERCENT)
        val centerV = prefs.getInt(KEY_CLUSTER_CROP_CENTER_V_PERCENT, FlyClusterCropSettings.DEFAULT_CENTER_V_PERCENT)
        val editor = prefs.edit().putBoolean(KEY_CLUSTER_CROP_ZOOM_MIGRATED, true)
        if (zoom == FlyClusterCropSettings.LEGACY_DEFAULT_ZOOM_PERCENT &&
            centerU == FlyClusterCropSettings.DEFAULT_CENTER_U_PERCENT &&
            centerV == FlyClusterCropSettings.DEFAULT_CENTER_V_PERCENT
        ) {
            editor.putInt(KEY_CLUSTER_CROP_ZOOM_PERCENT, FlyClusterCropSettings.DEFAULT_ZOOM_PERCENT)
        }
        editor.apply()
    }
    return FlyClusterCropSettings(
        zoomPercent = prefs.getInt(
            KEY_CLUSTER_CROP_ZOOM_PERCENT,
            FlyClusterCropSettings.DEFAULT_ZOOM_PERCENT,
        ),
        centerUPercent = prefs.getInt(
            KEY_CLUSTER_CROP_CENTER_U_PERCENT,
            FlyClusterCropSettings.DEFAULT_CENTER_U_PERCENT,
        ),
        centerVPercent = prefs.getInt(
            KEY_CLUSTER_CROP_CENTER_V_PERCENT,
            FlyClusterCropSettings.DEFAULT_CENTER_V_PERCENT,
        ),
    ).sanitized()
}
```

`apply()` 在 Robolectric 里对随后同进程的 `getInt` 可见。若这条测试读到旧值，把 `apply()` 改成 `commit()`，只在这个迁移写入上用 `commit()`，避免异步落盘让同一次读取错过。

- [ ] **Step 5: 再跑测试**

Run:

```bash
./gradlew :common:testDebugUnitTest --tests com.shilapi.xcertplay.instrument.fly.FlyClusterCropTest --tests com.shilapi.xcertplay.ClusterCropPersistenceTest --tests com.shilapi.xcertplay.SettingsPagesUiTest.theDisplayTabShowsClusterCropControls
```

Expected: PASS。显示页测试里点击「Zoom out」后状态行是 `Mirror 1.35×`（140 减 5）。

- [ ] **Step 6: Commit**

```bash
git add common/src/main/java/com/shilapi/xcertplay/instrument/fly/FlyClusterCrop.kt \
  common/src/main/java/com/shilapi/xcertplay/AirPlayPersistence.kt \
  common/src/test/java/com/shilapi/xcertplay/instrument/fly/FlyClusterCropTest.kt \
  common/src/test/java/com/shilapi/xcertplay/ClusterCropPersistenceTest.kt
git commit -m "$(cat <<'EOF'
fix: shrink the default cluster map crop to 140%

Untouched installs that stored the old 150/35/50 default migrate once.
A crop the driver already changed is left as stored.
EOF
)"
```

---

### Task 4: 用帧门闩修丢回调、异常退出和仪表同帧率

**Files:**
- Create: `common/src/main/java/com/shilapi/xcertplay/instrument/fly/FlyMirrorFrameGate.kt`
- Modify: `common/src/main/java/com/shilapi/xcertplay/instrument/fly/FlyTextureMirror.kt`
- Create: `common/src/test/java/com/shilapi/xcertplay/instrument/fly/FlyMirrorFrameGateTest.kt`

**Interfaces:**
- Consumes: 无。纯逻辑，不引用 EGL。
- Produces: `FlyMirrorFrameGate`，方法签名如下。`FlyTextureMirror` 持有一个实例，GL 线程按这个顺序调用。

```kotlin
internal class FlyMirrorFrameGate(
    private val clusterIntervalMs: Long = CLUSTER_INTERVAL_MS,
    private val faultLimit: Int = FAULT_LIMIT,
) {
    fun onFrameArrived(): Boolean
    fun beginDraw()
    fun noteConsumedOne()
    fun shouldDrawAgain(): Boolean
    fun shouldDrawCluster(nowMs: Long, cropPending: Boolean): Boolean
    fun noteClusterDrawn(nowMs: Long)
    fun noteFault(): Boolean
    fun noteSuccess()

    companion object {
        const val CLUSTER_INTERVAL_MS = 66L
        const val WATCHDOG_MS = 100L
        const val MAX_WAITING = 8
        const val FAULT_LIMIT = 3
    }
}
```

语义：

- `onFrameArrived()`：等待数加 1，上限 `MAX_WAITING`。这一帧还没有排进队列时返回 true，调用方 `handler.post { drawFrame() }`。已经排过则返回 false，等待数仍然增加。
- `beginDraw()`：清掉「已排进队列」标记。必须在 `drawFrame()` 一开始调用，包括提前 return 的路径。
- `noteConsumedOne()`：成功执行完一次 `updateTexImage()` 后把等待数减 1。
- `shouldDrawAgain()`：等待数仍大于 0 且当前没排进队列时返回 true，并把「已排进队列」设上。绘制正常结束、异常结束、以及 watchdog 都用它决定要不要再 post。
- `shouldDrawCluster(nowMs, cropPending)`：`cropPending` 为 true，或还没画过仪表，或距上次仪表绘制已满 `clusterIntervalMs` 时返回 true。
- `noteClusterDrawn(nowMs)`：记下这次仪表绘制的时间。
- `noteFault()`：失败计数加 1。第一次达到 `faultLimit` 时返回 true，之后返回 false。调用方只在返回 true 时调用 `onBroken()`。
- `noteSuccess()`：把失败计数清零。不清除「已经通知过 onBroken」的状态。

- [ ] **Step 1: 写门闩测试**

新建 `FlyMirrorFrameGateTest.kt`：

```kotlin
package com.shilapi.xcertplay.instrument.fly

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FlyMirrorFrameGateTest {
    @Test fun aFrameThatArrivesWhileADrawIsPostedIsDrawnNext() {
        val gate = FlyMirrorFrameGate()
        assertTrue(gate.onFrameArrived())
        assertFalse(gate.onFrameArrived())
        gate.beginDraw()
        gate.noteConsumedOne()
        assertTrue(gate.shouldDrawAgain())
        assertFalse(gate.shouldDrawAgain())
    }

    @Test fun clusterDrawsAreAtLeast66msApartUnlessTheCropIsPending() {
        val gate = FlyMirrorFrameGate()
        assertTrue(gate.shouldDrawCluster(nowMs = 1_000L, cropPending = false))
        gate.noteClusterDrawn(1_000L)
        assertFalse(gate.shouldDrawCluster(nowMs = 1_065L, cropPending = false))
        assertTrue(gate.shouldDrawCluster(nowMs = 1_066L, cropPending = false))
        assertTrue(gate.shouldDrawCluster(nowMs = 1_010L, cropPending = true))
    }

    @Test fun theThirdFaultAsksForRecoveryOnce() {
        val gate = FlyMirrorFrameGate()
        assertFalse(gate.noteFault())
        assertFalse(gate.noteFault())
        assertTrue(gate.noteFault())
        assertFalse(gate.noteFault())
        gate.noteSuccess()
        assertFalse(gate.noteFault())
        assertFalse(gate.noteFault())
        assertFalse("recovery is not requested again after it already fired", gate.noteFault())
    }
}
```

第三条里 `noteSuccess()` 清的是计数，不是「已经通知过」的闩。第三次之后再累计三次数，仍然不能第二次返回 true。这和现在的 `brokenReported` 一样：一面镜子只自动回退一次。

- [ ] **Step 2: 跑测试，确认失败**

Run:

```bash
./gradlew :common:testDebugUnitTest --tests com.shilapi.xcertplay.instrument.fly.FlyMirrorFrameGateTest
```

Expected: FAIL，类不存在。

- [ ] **Step 3: 实现门闩**

新建 `FlyMirrorFrameGate.kt`：

```kotlin
package com.shilapi.xcertplay.instrument.fly

/**
 * Decides when the single GL thread draws again and when the cluster window is skipped.
 *
 * Callbacks and draws share one handler, so this object does not lock. A frame that arrives
 * while a draw is already queued increments [waiting] and is consumed by the follow-up draw.
 */
internal class FlyMirrorFrameGate(
    private val clusterIntervalMs: Long = CLUSTER_INTERVAL_MS,
    private val faultLimit: Int = FAULT_LIMIT,
) {
    private var posted = false
    private var waiting = 0
    private var faults = 0
    private var broken = false
    private var lastClusterDrawMs = 0L

    fun onFrameArrived(): Boolean {
        if (waiting < MAX_WAITING) waiting++
        if (posted) return false
        posted = true
        return true
    }

    fun beginDraw() {
        posted = false
    }

    fun noteConsumedOne() {
        if (waiting > 0) waiting--
    }

    fun shouldDrawAgain(): Boolean {
        if (waiting <= 0 || posted) return false
        posted = true
        return true
    }

    fun shouldDrawCluster(nowMs: Long, cropPending: Boolean): Boolean {
        if (cropPending) return true
        if (lastClusterDrawMs == 0L) return true
        return nowMs - lastClusterDrawMs >= clusterIntervalMs
    }

    fun noteClusterDrawn(nowMs: Long) {
        lastClusterDrawMs = nowMs
    }

    fun noteFault(): Boolean {
        faults++
        if (faults < faultLimit || broken) return false
        broken = true
        return true
    }

    fun noteSuccess() {
        faults = 0
    }

    companion object {
        const val CLUSTER_INTERVAL_MS = 66L
        const val WATCHDOG_MS = 100L
        const val MAX_WAITING = 8
        const val FAULT_LIMIT = 3
    }
}
```

- [ ] **Step 4: 把门闩接进 `FlyTextureMirror`**

删掉字段 `framePending` 和 `frameFailures`、`brokenReported`。增加：

```kotlin
private val frameGate = FlyMirrorFrameGate()
private val watchdog = Runnable {
    if (closing) return@Runnable
    if (frameGate.shouldDrawAgain()) {
        handler?.post { drawFrame() }
    }
    handler?.postDelayed(watchdog, FlyMirrorFrameGate.WATCHDOG_MS)
}
```

`openOnGl` 在 `texture.setOnFrameAvailableListener` 之后加：

```kotlin
handler?.postDelayed(watchdog, FlyMirrorFrameGate.WATCHDOG_MS)
```

`onFrameAvailable` 换成：

```kotlin
private fun onFrameAvailable() {
    if (closing) return
    if (frameGate.onFrameArrived()) {
        handler?.post { drawFrame() }
    }
}
```

`drawFrame()` 收成调度壳，原来的函数体改名为 `drawFrameBody()`，并包住异常：

```kotlin
private fun drawFrame() {
    frameGate.beginDraw()
    if (closing) return
    try {
        drawFrameBody()
    } catch (error: Throwable) {
        log("fly.display frame failed ${error.javaClass.simpleName}: ${error.message}")
        if (frameGate.noteFault()) {
            onBroken?.invoke()
        }
    } finally {
        if (!closing && frameGate.shouldDrawAgain()) {
            handler?.post { drawFrame() }
        }
    }
}
```

`drawFrameBody()` 在成功 `texture.updateTexImage()` 之后立刻 `frameGate.noteConsumedOne()`。用下面的结果代替原来的 `countFrameFailure()` / `frameFailures = 0`：

- 主屏和仪表都没能 `eglMakeCurrent`：`noteFault()`，返回前不要调用 `updateTexImage()`。这和现在的早退一致。
- 主屏 `eglMakeCurrent` 成功时照旧绘制并 `eglSwapBuffers`。返回值记入 `centerShown`。现在这段的返回值被丢掉了，必须接住。
- 只有主屏上下文失败、仪表上下文成功时，仍要 `updateTexImage()`，和现在的注释一致。
- 读出 `val cropPending = pendingClusterCrop != null`，再决定要不要画仪表。裁剪坐标的写入留在仪表分支里面，这样跳过仪表时 `pendingClusterCrop` 还在，下一帧 `cropPending` 仍为 true。
- `val drawCluster = frameGate.shouldDrawCluster(android.os.SystemClock.uptimeMillis(), cropPending)`。为 false 时不调用仪表的 `eglMakeCurrent`、`draw`、`eglSwapBuffers`。
- 画了仪表且 `eglSwapBuffers` 返回 true 时调用 `frameGate.noteClusterDrawn(android.os.SystemClock.uptimeMillis())`。
- 主屏有交换时，主屏交换失败算失败。仪表有绘制时，仪表 `eglMakeCurrent` 或 `eglSwapBuffers` 失败算失败。这一帧只要有一处失败，就调用一次 `noteFault()`，为 true 时 `onBroken?.invoke()`。两处都成功，或者这一帧没画仪表且主屏成功，调用 `noteSuccess()`。
- 删掉 `countFrameFailure()`。`MAX_FRAME_FAILURES` 常量一并删掉，阈值在门闩里。

慢帧日志保持原样，仍量整段 `drawFrameBody()`。仪表少画一次，慢交换的机会就少一次，不另加超时逻辑。

`releaseGl()` 里加上 `handler?.removeCallbacks(watchdog)`。`close()` 已经会 `quit` Looper，去掉回调是为了关闭后的延迟消息不再进 `drawFrame()`。

- [ ] **Step 5: 跑门闩测试和裁剪测试**

Run:

```bash
./gradlew :common:testDebugUnitTest --tests com.shilapi.xcertplay.instrument.fly.FlyMirrorFrameGateTest --tests com.shilapi.xcertplay.instrument.fly.FlyClusterCropTest
```

Expected: PASS。JVM 单测覆盖不了真机 EGL。接线上的顺序以 Step 4 的调用点为准，不要写一个假装有 GLES 的测试。

- [ ] **Step 6: Commit**

```bash
git add common/src/main/java/com/shilapi/xcertplay/instrument/fly/FlyMirrorFrameGate.kt \
  common/src/main/java/com/shilapi/xcertplay/instrument/fly/FlyTextureMirror.kt \
  common/src/test/java/com/shilapi/xcertplay/instrument/fly/FlyMirrorFrameGateTest.kt
git commit -m "$(cat <<'EOF'
fix: keep the cluster mirror alive when frames bunch up

A frame that arrives while a draw is queued is consumed on the next
draw, a single GL error no longer exits the looper, and the cluster
window paints at 15fps unless the crop is changing.
EOF
)"
```

---

## 车机上手确认

单测绿了之后，装到车机上看这四件事：

1. DiPlay 主界面进设置，左侧点「显示与性能」。页里能看到「仪表画面裁剪与放大微调」，以及「缩小」「放大」「在 CarPlay 中实时微调」「默认地图」。状态行在点「缩小」后从 `1.40×` 变成 `1.35×`。
2. 旧数据若是 150 / 水平 35 / 垂直 50，打开设置或开始投屏后应变为 `1.40×`。曾经手动改过的缩放或中心应保持原值。
3. 投屏时来回切线路。主屏和仪表不应再一起冻住。若镜像连续失败，应走原来的 `onBroken()` 回退，而不是必须先关闭投屏。
4. 平时仪表明显比主屏疏。点「缩小」或浮层方向键时，仪表上的裁剪应在下一帧跟上，不要等满 66ms 才动。

## Self-review

- 活页签挂卡、删 `settings()`、默认 140、一次迁移、丢帧再绘制、异常不杀 Looper、主屏交换失败也计数、仪表 66ms 且裁剪中绕过节流：上面四个任务各有一处落实。
- `page=display` 和 `page=system` 故意保留。测试和 Intent 还在用。
- 没有把默认值改成 130，因此不用放宽 `u1 < 0.72f`。
- 门闩测试不覆盖 EGL。计划里写明了这一点。
