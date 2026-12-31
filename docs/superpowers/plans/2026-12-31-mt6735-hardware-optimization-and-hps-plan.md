# DiPlay (Geely E01 / MT6735) 底层性能优化详细实施计划

本计划面向吉利星瑞 E01 车机（`MT6735` 四核 Cortex-A53、`Mali-T720 MP2`、Android 5.1 / API 22、无风扇被动散热），聚焦 **高收益、可验证、可逆、零副作用** 的 4 个模块。

> [!IMPORTANT]
> 本计划明确**排除**以下两项：
> - **不做** 仪表屏 `SurfaceHolder.setFixedSize` 降采样（避免 Display 1 HWC 不支持硬缩放而回退 GLES 造成反向优化）
> - **不做** `VideoDecoder` 5ms 轮询改造（已确认不考虑）

---

## 模块一（核心重点）：MT6735 `hps_main` 严谨核心与温控管理

### 1.1 实机根因回顾
* 实机 `kernel_log` 显示 CPU 温度仅 `43~48°C` 时，`hps_main` 仍每秒在 `1↔2↔4` 核之间反复热插拔，每次插拔触发内核线程迁移与看门狗重绑，造成 `10~80ms` 系统级卡顿尖刺。
* `ProjectConfig.mk` 证实该行为源自 MTK 手机/平板公版 BSP（`rel_customer_tablet`）省电策略，而非车机专用核心预留（`/proc/cmdline` 无 `isolcpus`）。
* 实机 `kernel_log` 证实 HPS 5 参数为 `(num_limit_thermal=4, num_limit_low_battery=4, num_limit_ultra_power_saving=4, num_limit_power_serv=4, num_base_perf_serv=1)`，且 `[init.svc.thermal]: [running]`。MTK 内核中 **`num_limit_thermal` 永远优先于 `num_base_perf_serv`**。

### 1.2 核心调控双通道架构（经固件反编译/反汇编证实）
通过反编译车机 `system.img` 与 `Extraservice.apk` 确认了 **3 个关键底层事实**：
* `rvc_svc_service`（360/倒车影像守护进程）**不直接读写 `/proc/hps/*` 或 `libperfservice.so`**；真正的竞态方是 `system_server` 中的 `PerfService`（`/etc/perfservscntbl.txt` 中 `SCN_APP_TOUCH`/`SCN_SW_FRAME_UPDATE` 为 3 核 `819MHz`，`SCN_APP_LAUNCH` 为 4 核 `1.3GHz`，每次触屏/切应用/启动都会写 `/proc/hps/num_base_perf_serv`）。
* `Extraservice.apk` 的 `RadarDefenseView` 设置了 `FLAG_NOT_FOCUSABLE`（`setFlags(8, 8)`），弹出时**不会**触发 `onWindowFocusChanged(false)`，**必须同时监听 `com.neusoft.radarDefanceView` 广播（`state=1 / 0`）**。
* `/lib64/libperfservice.so` 内部使用全局 `pthread_mutex_lock` 保护最多 128 个用户场景句柄，在 `perfUserScnEnable` / `perfUserScnDisable` 内自动仲裁 `max(所有活跃场景)` 再写 `/proc/hps/num_base_perf_serv`——**零踩踏、线程安全**。

为此采用 **两级通道设计**：
1. **首选通道（Tier 1）：反射调用原厂 MTK `PerfServiceWrapper`（`com.mediatek.perfservice.PerfServiceWrapper`，零 Root、<1ms Binder 原生仲裁）**
   * DiPlay 仅通过 `userReg(scn_core, 0)` 注册自己的档位句柄（4核/3核/2核，频率填 `0` 不锁高频），通过 `userEnable(handle)` / `userDisable(handle)` 声明和撤回需求：
     * **360 / 雷达介入时**：DiPlay 调用 `userDisable(handle)` 撤回自己的需求。如果系统/其他场景此时正在请求 `4` 核，`PerfService` 自动维持 `max(其他=4) = 4`，**绝不会把对方覆盖成 1**；等退出后自动降回 `1`。
     * **触控 Boost 结束时**：`PerfService` 看到 DiPlay 的句柄仍活跃，自动维持 4 核不被冲掉。
     * **切后台/息屏兼容**：`libperfservice.so` 存在 `perfUserScnDisableAll`，切回前台恢复时主动重新调用 `userEnable(targetHandle)`，不假设旧状态仍保留。
     * **进程崩溃时**：`system_server` 按 PID 自动清理残留句柄，零泄漏。
2. **兜底通道（Tier 2）：仅当 `PerfServiceWrapper` 不可用或注册返回无效句柄时，回退 `/proc/hps/num_base_perf_serv`（带防踩踏保护）**
   * **360 / 雷达 / 失焦防踩踏**：不立即回写 `1`，等待 `2000ms` 避开系统提频期后再读取当前值——若已被系统改回 `1` 或被其他子系统改为 `!= lastWrittenByUs`，**绝不覆盖**；仅当当前值仍等于我们上次写入值时才恢复 `oem_baseline`。

### 1.3 绝对不可突破的 6 条安全红线
1. **绝不关闭 HPS 守护进程**（绝不写 `/proc/hps/enabled = 0`）。
2. **绝不触碰 `num_limit_thermal`**（完整保留内核与原厂温控守护进程的最高一票否决权）。
3. **绝不锁 CPU 高频**（`PerfService` 的 `scn_freq = 0`，也不改 `scaling_min_freq` / `scaling_governor`），让在线闲核在原厂 `interactive` 调频器下自动降频至最低频并进入 WFI 低功耗状态，控制被动散热中控台发热。
4. **传感器不可读即 Fail-Safe 退让**：若温度节点无法读取或读数不在合理范围（`0°C ~ 120°C`），**立即撤回需求并停用锁核**，绝不盲锁。
5. **写入后必须校验（Tier 1 校验 `handle > 0`，Tier 2 回读校验）**：若调用失败或回读不一致，自动熔断停用本模块并记录诊断日志。
6. **异常崩溃后的基线防污染（Crash-Safe Baseline）**：
   * Tier 1 由 `system_server` 自动回收；Tier 2 持久化 `oem_baseline` 与 `lock_active` 标志，冷启动发现残留即自动恢复。

### 1.3 严格车机分级迟滞温控状态机（Hysteresis）
每 **15 秒** 巡检一次温度（优先直接读文件 `/proc/mtktz/mtktscpu`，回退 `/sys/class/thermal/thermal_zone0/temp`，无须频繁占用 `ExtraUtilsService` Binder；仅当目标核数**发生变化**时才通过 `RootShellBridge` 写入）：

```mermaid
stateDiagram-v2
    [*] --> C4 : "启动读取 temp < 60°C"
    [*] --> C3 : "启动读取 60°C <= temp < 66°C"
    [*] --> C2 : "启动读取 66°C <= temp < 73°C"
    [*] --> OEM : "启动读取 temp >= 73°C 或读失败"

    C4 : "正常档 (4 核)"
    C3 : "微温档 (3 核)"
    C2 : "偏温档 (2 核)"
    OEM : "完全退让 (原厂基线 1 核)"

    C4 --> C3 : "temp >= 62°C"
    C3 --> C4 : "temp <= 55°C"
    C3 --> C2 : "temp >= 68°C"
    C2 --> C3 : "temp <= 60°C"
    C2 --> OEM : "temp >= 73°C"
    OEM --> C2 : "temp <= 65°C"

    C4 --> OEM : "传感器异常 / 连续失败"
    C3 --> OEM : "传感器异常 / 连续失败"
    C2 --> OEM : "传感器异常 / 连续失败"
```

* **设计要点**：
  * 每档之间有 **5~8°C 迟滞带**，杜绝临界温度反复横跳。
  * **CarPlay 全程不受影响**：即使高温退让到 `OEM (1 核)`，仅交还系统默认调度，绝不中断、退出或降级 CarPlay。
  * **格式自适应**：探测 `cat /proc/hps/num_base_perf_serv` 输出是单集群整数（如 `"1"`）还是双集群格式（如 `"1 0"`），写入时严格保持原格式（单集群写 `"4"`，双集群写 `"4 0"`），命令总长度 < 45 字节（远低于 `RootShellBridge` 220 字节上限）。

### 1.4 生命周期绑定（何时开启、何时必恢复，原厂 360/系统弹窗优先让权）
* **新建类**：`shared/src/main/java/com/shilapi/xcertplay/system/MtkHpsCoreController.kt`（纯逻辑状态机 `MtkHpsThermalPolicy` 与底层 I/O 解耦，便于 100% 单元测试）。
* **接管条件（必须全部满足，缺一不可）**：
  `shouldHold = carPlaySessionActive && activityResumed && hasWindowFocus && !radarOr360Active`
  * 从失去焦点/退回后重新满足条件时，加一个 `500ms` 稳定防抖再接管，避免弹窗闪过时频繁写 `/proc`。
* **立即无条件交还给原厂的时机（任一触发即刻恢复 `oem_baseline`）**：
  1. **原厂 360 全景 / 倒车影像 / 雷达弹窗介入**：收到 `ACTION_RADAR_STATUS`（雷达/360 活跃）或 `RvcManager` 系统级顶层窗口盖住导致 `onWindowFocusChanged(false)`；
  2. **原厂语音助手 / 系统设置 / 任意非本应用窗口抢占焦点**：`onWindowFocusChanged(false)` 或 `onPause()`；
  3. **切后台 / 熄屏 / 退出 CarPlay 页面**：`onStop()` / `onDestroy()`；
  4. **CarPlay 会话断开**；
  5. **进程退出钩子**（`Runtime.getRuntime().addShutdownHook`）及**下次冷启动残留恢复**（检测到上次 `lock_active == true` 自动复原）。

### 1.5 命令耗时、并发隔离与失败兜底机制
考虑到 `RootShellBridge` 走 `ExtraUtilsService` Binder 同步执行、有全局锁且单次调用可能耗时数十到数百毫秒（超时上限 1500ms），必须做以下工程隔离：
1. **绝对零阻塞主线程 / 媒体线程**：
   * 全部 `/proc` 读写与 `RootShellBridge` 调用严格收敛在**独立单线程后台执行器（`mtk-hps-ctrl`）**上。
   * `onResume` / `onPause` / `onStop` / `onWindowFocusChanged` / 雷达广播回调只更新 `@Volatile` 状态位并唤醒后台线程，**主线程耗时 < 0.05ms，绝不卡 UI 或拖慢 360 弹出**。
2. **状态合并（Latest-State-Wins，绝不堆积命令队列）**：
   * 如果上一条命令还在执行期间焦点连续抖动（如 `true → false → true`），不排队发送 3 条 shell 命令，后台线程执行完当前操作后只比对**最新目标态**，最多执行 1 次真实写入。
3. **直读优先 + 短超时（最小化 Binder 占用）**：
   * 读温度（`/proc/mtktz/mtktscpu`）与读核数（`/proc/hps/num_base_perf_serv`）优先用 Java `File.readText()` 直读（耗时 `< 0.2ms`，**零 Binder 占用**），仅当权限不足时才回退 `RootShellBridge`。
   * 仅当目标核数**实际变化**时才调 `RootShellBridge` 写入，且超时收紧为 **`600ms`**（不长时间霸占 `ExtraUtilsService` 全局锁）。
   * 仅在 CarPlay 会话已建立后才激活，天然与启动阶段的 5GHz 热点切换命令错峰，不抢占 `RootShellBridge.inFlight`。
4. **失败熔断 + 归还重试兜底**：
   * **锁核/探测失败熔断**：探测失败或连续 2 次写入/回读失败（或连续超时），直接**本进程生命周期内熔断停用**并记一次诊断日志，不再反复空耗 Binder。
   * **交还（恢复原厂 `1`）重试兜底**：360 介入或断开会话执行恢复时，若恰逢 `RootShellBridge` 忙/超时，后台线程自动间隔 `300ms` 最多**重试 2 次**，确保原厂基线可靠归还；若极端情况下进程被强杀未完成归还，由持久化的 `lock_active=true` 标志在下次冷启动时自动补归还。

---

## 模块二（严防并发 Bug）：P0 #3 音视频缓冲区复用池机制设计

> [!CAUTION]
> 缓冲区复用池最容易引入的两类致命 Bug：
> 1. **Use-After-Free / 写覆盖**：消费者还在读/排队，生产者已经把同一个 `ByteArray` 复用写入下一帧，导致花屏、解码器崩溃或音频爆音。
> 2. **Double-Release（二次归还）**：同一个 `ByteArray` 被归还池中两次，随后被分配给两个不同帧，立刻互相踩踏。

### 2.1 核心防线：单所有权 + 原子归还守卫（Single-Owner `PooledBuffer`）
不采用复杂的手动引用计数，而是强制 **“同一时刻全系统只有一个所有者”** + `AtomicBoolean` 一次性归还守卫：

```kotlin
class PooledBuffer internal constructor(
    val data: ByteArray,
    val length: Int,
    private val pool: ByteBufferPool?, // null 表示超大帧/非池化，release() 为 no-op
) {
    private val released = AtomicBoolean(false)

    fun release() {
        if (released.compareAndSet(false, true)) {
            pool?.recycle(data)
        }
    }
}
```

* **数学级保证绝不 Double-Release**：`released.compareAndSet(false, true)` 保证哪怕业务代码误调两次 `release()`，`data` 也只会被放回池中一次。
* **绝不提前写覆盖**：任何线程只有在彻底完成对 `data[0 until length]` 的读取（例如已经 `put` 进 `MediaCodec` native `ByteBuffer`，或帧被丢弃）后，才调用 `release()`。
* **池容量硬上限 + 桶分级**：
  * **视频池**（`ScreenStream` → `VideoDecoder`）：4 个大小桶 `32KB / 128KB / 256KB / 1MB`，每桶最多保留 `6` 个数组（池总内存硬上限极低，约 2~3MB）；大于 `1MB` 的超大帧不入池（`pool = null`，走常规 GC）。
  * **音频池**（`AudioStream` → `AudioRenderer`）：单桶 `4KB`（固定覆盖最大 RTP 数据报），最多保留 `32` 个数组（硬上限 `128KB`）。

### 2.2 视频链路全路径所有权追踪（共 7 个出口，100% 闭环）
```mermaid
flowchart LR
    S["ScreenStream (airplay-screen)"] -->|"1. borrow() 解密并原地转 AnnexB"| M["AndroidMediaSink.onVideoFrame"]
    M -->|"若 mainVideoObserver != null: copyOf(len) 给 observer"| O["mainVideoObserver (独立副本)"]
    M -->|"2. 所有权唯一移交"| Q["VideoDecodeQueue"]
    Q -->|"出口 A: 队列溢出 discardFrames()"| R1["frame.release()"]
    Q -->|"出口 B: 单帧超 maxBytes 拒收"| R2["frame.release()"]
    Q -->|"出口 C: 积压 >250ms discardFrames()"| R3["frame.release()"]
    Q -->|"出口 D: poll() 交给 VideoDecoder"| D["VideoDecoder.run()"]
    D -->|"try { feed() } finally { frame.release() }"| R4["出口 E/F: 正常送入 MediaCodec / 丢弃 / recover / 异常均释放"]
    D -->|"出口 G: close() / finally 退出"| R5["queue.discardFrames() 释放所有残留帧"]
```

* **向后兼容**：`MediaSink.onVideoFrame(type, naluBytes)` 原签名保留（供现有单测及外部调用兼容），新增带 `PooledBuffer` 的默认方法（或在内部走 `onVideoFrame(type, pooled)`，默认实现解包调用旧方法并在返回后 `release()`），不破坏任何现有单测！
* **零额外拷贝**：`MediaCodecSupport.writeAnnexB(data, offset, length, targetByteBuffer)` 增加带 `offset/length` 重载，直接从池化大数组的有效区间 `[0, length)` 写入 `MediaCodec` 输入缓冲区，无需 `copyOf`。

### 2.3 音频链路消除 4 重分配（每包 4 次分配 → 0 次分配）
目前 [AudioStream.kt](file:///Users/g/Documents/project/xr/DiPlay-Legacy-Android-Geely/shared/src/main/java/com/shilapi/xcertplay/airplay/AudioStream.kt) 与 [AndroidMediaSink.kt](file:///Users/g/Documents/project/xr/DiPlay-Legacy-Android-Geely/shared/src/main/java/com/shilapi/xcertplay/media/AndroidMediaSink.kt) 每个音频包（~47 次/秒）发生 **4 次堆分配**：
1. `AudioStream.runData()`：`ByteArray(12 + plainLength)` → **改为从音频池借用 `4KB` 数组**，直接将明文解密到 `buf.data` 的偏移 `12` 处（顺便省掉中间 `plaintext` 数组的拷贝！），再把 12 字节 RTP 头拷进 `buf.data[0..11]`。
   * 若抓包诊断 `AudioPacketCapture` 开启（平时为 `null`），在移交前做 `copyOf(length)` 给抓包器，正常播放零开销。
2. `AudioRenderer.handle()`：`rtp.copyOfRange(12, rtp.size)` → **彻底消除**，直接传 `(data, offset = 12, length = totalLength - 12)`。
3. `MediaCodecSupport.adtsFrame()`：`ByteArray(7)` + `header + accessUnit`（2 次分配）→ **彻底消除**，新增 `MediaCodecSupport.writeAdtsFrame(data, offset, length, sampleRate, channels, targetByteBuffer)`，直接把 7 字节 ADTS 头和 AAC 裸流写入 `MediaCodec` 的 `input: ByteBuffer`！
4. **音频出口闭环**：
   * `AudioRenderer.submit()`：若 `!started` 或 `queue.offer()` 失败（队列满丢包），**立即 `packet.release()`**。
   * `AudioRenderer.run()`：`try { handle(packet) } finally { packet.release() }`。
   * `AudioRenderer.release()`（线程退出 `finally`）：排空 `queue` 并逐个 `release()`。

---

## 模块三：P0 #1 + 安全版 GPU / EGL 优化（[FlyTextureMirror.kt](file:///Users/g/Documents/project/xr/DiPlay-Legacy-Android-Geely/common/src/main/java/com/shilapi/xcertplay/instrument/fly/FlyTextureMirror.kt)）

1. **EGL 配置去冗余缓冲（带安全回退）**：
   * 优先请求 `EGL_RED_SIZE=8, EGL_GREEN_SIZE=8, EGL_BLUE_SIZE=8, EGL_ALPHA_SIZE=0, EGL_DEPTH_SIZE=0, EGL_STENCIL_SIZE=0, EGL_RENDERABLE_TYPE=EGL_OPENGL_ES2_BIT`。
   * 若 `eglChooseConfig` 返回 0 个匹配，自动回退到现有无 `ALPHA/DEPTH/STENCIL` 约束的配置，确保零黑屏风险。
2. **一次性静态 GL 状态初始化（消除每帧重复绑定）**：
   * 在 `openOnGl()` 编译完 Shader 后一次性设置：
     * `glDisable(GL_DITHER)`、`glDisable(GL_BLEND)`、`glDisable(GL_DEPTH_TEST)`、`glDisable(GL_CULL_FACE)`
     * `glUseProgram(program)`
     * `glActiveTexture(GL_TEXTURE0)` + `glBindTexture(GL_TEXTURE_EXTERNAL_OES, textureId)` + `glUniform1i(samplerUniform, 0)`
     * `glEnableVertexAttribArray(positionAttr)` + `glVertexAttribPointer(positionAttr, ...)` + `glEnableVertexAttribArray(texCoordAttr)`
   * 每帧 `draw()` 仅做：`glViewport`（仅尺寸变化时）、更新 `texCoords` 指针、`glUniformMatrix4fv(uTexMatrix)`、`glDrawArrays`。去掉全屏不透明 Quad 前多余的 `glClearColor` + `glClear`（以及每帧 `glDisableVertexAttribArray`）。
3. **跳过冗余 `eglMakeCurrent`**：
   * 跟踪 `currentSurface: EGLSurface?`：上一帧如果未绘制仪表（15fps 门控跳过），则当前上下文已绑定在 `centerWindow`，本帧直接跳过 `eglMakeCurrent(centerWindow)`。
4. **严格 1:1 主屏使用 `GL_NEAREST`**：
   * 仅当 `centerWidth == FRAME_WIDTH && centerHeight == FRAME_HEIGHT` 时，中控绘制前将纹理过滤设为 `GL_NEAREST`（纹理采样带宽降为 1/4，像素完全一致）；仪表裁剪缩放或非 1:1 尺寸时切换为 `GL_LINEAR`。

---

## 模块四：P0 #2 线程优先级 + WMM QoS + `largeHeap`

1. **媒体热路径线程实时优先级**：
   * `airplay-audio-rx`（[AudioStream.kt](file:///Users/g/Documents/project/xr/DiPlay-Legacy-Android-Geely/shared/src/main/java/com/shilapi/xcertplay/airplay/AudioStream.kt)）与 `carplay-audio`（[AndroidMediaSink.kt](file:///Users/g/Documents/project/xr/DiPlay-Legacy-Android-Geely/shared/src/main/java/com/shilapi/xcertplay/media/AndroidMediaSink.kt)）：`Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)`（`-19`）
   * `airplay-screen`（[ScreenStream.kt](file:///Users/g/Documents/project/xr/DiPlay-Legacy-Android-Geely/shared/src/main/java/com/shilapi/xcertplay/airplay/ScreenStream.kt)）与 `carplay-video`（[AndroidMediaSink.kt](file:///Users/g/Documents/project/xr/DiPlay-Legacy-Android-Geely/shared/src/main/java/com/shilapi/xcertplay/media/AndroidMediaSink.kt)）：`Process.setThreadPriority(Process.THREAD_PRIORITY_DISPLAY)`（`-4`）
   * 均包裹 `runCatching` 兼容 JVM 单测环境。
2. **WMM QoS（仅视频 TCP ACK / 触控上行，零原厂影响）**：
   * `ScreenStream.configureSocket()` 增加 `runCatching { sock.trafficClass = 0x80 }`（DSCP CS4 → WMM `AC_VI`）。
3. **ART 堆上限扩容**：
   * 在 [automotive/src/main/AndroidManifest.xml](file:///Users/g/Documents/project/xr/DiPlay-Legacy-Android-Geely/automotive/src/main/AndroidManifest.xml) 的 `<application>` 增加 `android:largeHeap="true"`（128MB → 256MB 阈值，拉长 Android 5.1 ART STW GC 间隔）。

---

## 验证计划

### 1. 自动化单元测试（必须全部通过）
* **HPS 温控与安全单测 (`MtkHpsCoreControllerTest`)**：
  * 验证分级迟滞状态机：`4→3 (62°C)`、`3→4 (55°C)`、`3→2 (68°C)`、`2→3 (60°C)`、`2→1 (73°C)`、`1→2 (65°C)`，验证临界温度上下 1°C 绝不抖动。
  * 验证传感器读取失败 / 异常值（负值、`>120°C`）立即 Fail-Safe 退回原厂基线。
  * 验证单集群 `"1"` 与双集群 `"1 0"` 格式解析、写入回读不一致自动熔断、以及上次崩溃残留 `lock_active=true` 启动自动恢复原厂基线。
* **缓冲区复用池并发与泄漏单测 (`MediaBufferPoolTest` + `MediaCodecSupportTest`)**：
  * 验证 `PooledBuffer.release()` 重复调用绝不二次入池。
  * 验证 `VideoDecodeQueue` 溢出丢帧、`discardFrames()`、超大帧拒收、以及 `AudioRenderer` 队列满丢包场景下 **0 泄漏、0 写覆盖**。
  * 验证 `MediaCodecSupport.writeAdtsFrame()` 与原 `adtsFrame()` 逐字节 100% 一致；`writeAnnexB(data, offset, length, target)` 与原 `writeAnnexB(data, target)` 逐字节 100% 一致。
* **全量回归**：
  * `./gradlew :shared:testDebugUnitTest :common:testDebugUnitTest :automotive:assembleDebug`

### 2. 实车验证关注指标
* `DiPlay` 诊断日志确认：
  * `MtkHps`: 成功探测基线 `1`、读取 `mtktscpu` 温度、升档 `4` 回读校验通过、退后台/断开后恢复 `1`。
  * `Receive: video` 的 `decryptMaxUs`（原 `49~79ms`）与 `Receive: audio` 的 `processMaxUs`（原 `41~54ms`）毛刺显著收敛。
  * `fly.display timing` 的 `drawC / drawK / total` 耗时下降且画面清晰无撕裂/无花屏。
  * 连续播放 15 分钟以上，无任何解码器异常、无爆音/杂音、无内存持续增长。

---

## 附录：实机固件原厂 PerfService 场景配置（`/etc/perfservscntbl.txt`）

```text
CMD_SET_CPU_CORE,           SCN_APP_TOUCH,       3
CMD_SET_CPU_FREQ,           SCN_APP_TOUCH,       819000
CMD_SET_CPU_CORE,           SCN_SW_FRAME_UPDATE, 3
CMD_SET_CPU_FREQ,           SCN_SW_FRAME_UPDATE, 819000
CMD_SET_CPU_UP_THRESHOLD,   SCN_SW_FRAME_UPDATE, 80
CMD_SET_CPU_DOWN_THRESHOLD, SCN_SW_FRAME_UPDATE, 65
CMD_SET_CPU_CORE,           SCN_APP_SWITCH,      3
CMD_SET_CPU_CORE,           SCN_APP_LAUNCH,      4
CMD_SET_CPU_FREQ,           SCN_APP_LAUNCH,      1300000
```

* `/etc/perfservapplist.txt` 仅含 MTK 公版示例 `com.imangi.templerun2 3`，证明车厂未对车载场景做专门调度调优。
* `mtklog` 实机命中统计：`SCN_APP_TOUCH`（68 次）、`SCN_SW_FRAME_UPDATE`（45 次）、`SCN_APP_SWITCH`（17 次）；`SCN_SW_CODEC`、`SCN_SW_CODEC_BOOST`、`SCN_APP_ROTATE`、`SCN_SW_SNOOP_BOOST` 均未配置规则。
