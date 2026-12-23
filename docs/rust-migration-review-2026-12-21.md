# PockRef Rust 迁移评估报告

审查日期为 2026 年 12 月 21 日，采用本机北京时间。报告覆盖迁移带来的改进、当前工程提示、性能证据和后续处理顺序。

## 1. 总体结论

当前项目已经采用 Rust 核心与 Kotlin/Compose 界面协作的架构。Rust 已进入正常编辑、几何计算、PUR 编解码和缓存调度路径，Android 层继续承担界面绘制、Bitmap 解码、系统交互和兼容处理。

本次重新运行的 Rust 测试和 Android 单元测试通过。最明确的当前工程问题是 Android lint 的 13 个 error 和 14 个 warning。性能方面已有大场景模拟器通过记录，当前 2.8.0 的完整真机验收与同条件迁移前后对照仍需补齐。

| 项目 | 审查结果 |
|---|---|
| 当前源码 | `main`，提交 `4fd9778` |
| 应用版本 | `2.8.0`，versionCode `69` |
| 已有未提交修改 | `app/build.gradle.kts` 中 8 行 release JNI 压缩打包配置 |
| Rust 格式检查 | 通过 |
| Rust Clippy | 通过，检查输出无 warning/error |
| Rust workspace 测试 | 133 项通过，1 项手动计时测试忽略 |
| Android 单元测试 | 78 项通过，0 失败，0 跳过 |
| Android 仪器测试 APK 构建 | 成功 |
| Android lintDebug | 13 个 error，14 个 warning，任务失败 |
| 当前版本真机功能与性能验收 | 本次完成范围为源码审查、本机检查和既有产物核验，验收结论待补充 |

版本和接入配置见 [app/build.gradle.kts](</Volumes/KNJ/项目/项目/PockRef /pockref/app/build.gradle.kts>)。

## 2. 迁移已经带来的改进

| 改进 | 当前实现 | 实际价值与证据边界 |
|---|---|---|
| 统一场景核心 | `pockref-core` 集中场景操作、revision、patch、手势和历史处理 | 让编辑规则集中在可独立测试的核心中，减少平台实现长期分叉的维护成本 |
| 编辑一致性保障 | 测试覆盖批量操作原子性、错误回滚、撤销重做、锁定和组策略 | 本次 Rust 测试验证了这些已有用例，更多真实文件和真机交互可继续扩充覆盖 |
| 图片源外置 | 图片数据使用文件或文件区间引用，`CoreSourceStore` 管理源文件 | 场景传递可以携带资源引用，降低重复携带图片字节的需要，收益取决于源准备和回收路径 |
| 高频交互调度 | `PockRefCoreCoordinator` 合并帧更新，后台提交手势批次 | 减少重复投影与跨语言调用，当前用户感知延迟仍需真机测量 |
| 缓存生命周期管理 | generation、请求合并、取消、迟到结果处理和 LRU/字节预算 | 通过集中规则管理快速缩放和平移中的过期工作与内存预算 |
| 可复用核心 | Rust workspace 划分纯核心与 Android UniFFI 桥接 | 为其他平台复用场景规则创造条件，当前接入范围是 Android |

迁移同时伴随 Android 层的大图解码调度、磁盘缩略图和资源清理改进。评估收益时应记录具体改动和工作负载，各项优化的贡献需要通过对照实验确定。

实现入口见 [Rust 场景引擎](</Volumes/KNJ/项目/项目/PockRef /pockref/native/pockref-core/src/engine.rs>)、[核心协调器](</Volumes/KNJ/项目/项目/PockRef /pockref/app/src/main/java/com/pockref/app/ui/PockRefCoreCoordinator.kt>)、[图片源存储](</Volumes/KNJ/项目/项目/PockRef /pockref/app/src/main/java/com/pockref/app/core/CoreSourceStore.kt>)。

### 当前打开文件的路径需要关注

`loadScene()` 先执行 Kotlin codec 解析，再调用 Rust `readScene()`，兼容场景由 Kotlin 结果承接。该流程具备兼容恢复能力，同时包含两次解析的潜在成本。打开文件速度的评估应覆盖这条完整入口、资源提取和首次图片显示。

入口见 [PureRefViewModelScene.kt](</Volumes/KNJ/项目/项目/PockRef /pockref/app/src/main/java/com/pockref/app/ui/PureRefViewModelScene.kt:571>)。

## 3. 当前 lint 提示清单

以下数量来自本次实际执行的 `./gradlew lintDebug --console=plain`。13 个 error 全部归属同一条 `RestrictedApi` 规则。

| 规则 | 数量 | 位置与含义 | 建议优先级 |
|---|---|---|---|
| `RestrictedApi` | 13 error | `MainActivity.kt` 第 44—64 行，覆盖与调用 `dispatchKeyEvent` 被 AndroidX 的库组限制检查命中 | P1，调查 AndroidX 声明、继承关系和键盘分发入口，验证快捷键与文本输入后处理 |
| `UseOfNonLambdaOffsetOverload` | 1 warning | `SelectionToolbar.kt:188`，动画状态传入 `Modifier.offset(x = offset)` | P2，使用 lambda offset 并检查动画与位置，减少不必要的重组 |
| `EmptySuperCall` | 1 warning | `PureRefViewModel.kt:570`，`super.onCleared()` 为空实现 | P3，清理冗余调用，保留现有资源释放顺序 |
| `OldTargetApi` | 1 warning | `targetSdk = 34`，`compileSdk = 37` | P2，结合权限、悬浮窗和后台行为安排目标 SDK 适配 |
| `GradleDependency` | 5 warning | core-ktx、activity-compose 及三项 lifecycle 依赖有升级提示 | P3，按兼容性统一评估，具体版本提示来自本机 lint 解析结果 |
| `ExportedService` | 1 warning | `AndroidManifest.xml:109`，`KeyWeaveBridgeService` 导出且未声明组件权限 | P2，核实跨应用访问策略，现有消息处理已校验发送 UID 和证书 |
| `UseKtx` | 3 warning | `SceneImageDecoder.kt:327/337/345`，建议使用 Bitmap KTX 操作符 | P3，属于表达方式清理 |
| `RtlHardcoded` | 2 warning | `FloatingWindowService.kt:457/579`，使用 `Gravity.LEFT` | P3，结合悬浮窗物理坐标语义确认，验收应覆盖 RTL 环境的拖动与四角缩放 |

`RestrictedApi` 对应的键盘处理来自 2026 年 12 月 14 日提交，早于 Rust 迁移。三处 `UseKtx` 对应调用来自 11 月已有实现。`EmptySuperCall` 位于 Rust 接入提交新增的清理方法中。其余提示也需要分别结合修改历史和实际语义处理。

完整输出见 [lint HTML 报告](</Volumes/KNJ/项目/项目/PockRef /pockref/app/build/reports/lint-results-debug.html>) 和 [lint 文本报告](</Volumes/KNJ/项目/项目/PockRef /pockref/app/build/intermediates/lint_intermediate_text_report/debug/lintReportDebug/lint-results-debug.txt>)。

## 4. Rust 接入的维护关注项

### 4.1 PUR 兼容处理仍依赖平台 codec

Rust codec 支持自定义 PRFA、部分 legacy PUR 和常规 PureRef V2。嵌套或混合内容组、投影或剪切变换、外部图片、非矩形 mask，以及部分原生标注会进入 `unsupported` 路径，再由平台处理。应继续保留包含这些内容的真实文件回归样本，覆盖打开、连续保存和重新打开。

范围说明见 [codec/mod.rs](</Volumes/KNJ/项目/项目/PockRef /pockref/native/pockref-core/src/codec/mod.rs:1>)。

### 4.2 JSON 边界传递有分配与解析成本

场景、编辑命令、patch 和部分几何输入通过 JSON 传递。已有稀疏 patch、资源引用和手势批次优化。下一步应通过 profiling 记录序列化、解析、跨语言调用和完整场景同步的耗时，再确定优化对象。

见 [CoreRuntime.kt](</Volumes/KNJ/项目/项目/PockRef /pockref/app/src/main/java/com/pockref/app/core/CoreRuntime.kt>) 和 [UniFFI 桥接](</Volumes/KNJ/项目/项目/PockRef /pockref/native/pockref-android/src/lib.rs>)。

### 4.3 对齐协议依赖 enum 排序

Kotlin 把 `AlignMode.ordinal` 传给 Rust，Rust 将 0—7 映射成固定模式。当前测试覆盖这些模式。未来增删或调整枚举顺序时，两端需要同步维护。显式稳定编号可以让协议变更更容易审查。

见 [CoreGeometry.kt](</Volumes/KNJ/项目/项目/PockRef /pockref/app/src/main/java/com/pockref/app/core/CoreGeometry.kt:22>) 和 [geometry_bridge.rs](</Volumes/KNJ/项目/项目/PockRef /pockref/native/pockref-android/src/geometry_bridge.rs:77>)。

### 4.4 恢复路径需要单独观测

`CoreRuntime` 遇到 native 异常会记录诊断、重置 session 并采用 Kotlin 恢复路径。功能验收应同时核对 native 错误、digest discrepancy 和恢复次数。Rust 内部的 `unwrap()` 依赖前置结构校验，新增输入路径需要维持这些校验约束。

见 [CoreRuntime.kt](</Volumes/KNJ/项目/项目/PockRef /pockref/app/src/main/java/com/pockref/app/core/CoreRuntime.kt:451>) 和 [Rust 输入模型](</Volumes/KNJ/项目/项目/PockRef /pockref/native/pockref-core/src/model.rs>)。

## 5. 性能与真机证据

### 5.1 早期三模式阶段的结果

2026 年 12 月 20 日 16 点 08 分的模拟器报告使用 200 张图片。Rust 的交互到帧提交 p95 为 43.87 ms，Kotlin 为 39.84 ms，Rust 高约 10.1%。Rust 峰值 PSS 为 273.22 MiB，Kotlin 为 261.01 MiB，Rust 高约 4.7%。当时设定的延迟降低 15%、内存降低 20% 两项门槛均未达到。

这份报告采用同进程依次运行各模式的方式，首屏、完整渲染和大图 tile 解码仍有未测项。数据对应早期三模式阶段，当前 2.8.0 的对应入口已经发生变化，后续对照应重新建立基线。

原始数据见 [emulator-rendering-current.json](/Volumes/KNJ/CodexTools/pockref-rust/emulator-rendering-current.json)。

同日 14 点 09 分的 SM-X810 真机记录为 86 项测试、1 项失败，失败发生在 `FlipHorizontal matching draw and hardware commit`。报告在 KOTLIN 阶段停止，应继续定位设备环境、测试帧同步与应用绘制之间的原因，再对当前版本复测。

真机记录见 [device-final-tests.log](/Volumes/KNJ/CodexTools/pockref-rust/device-final-tests.log) 和 [device-rendering-final.json](/Volumes/KNJ/CodexTools/pockref-rust/device-rendering-final.json)。

### 5.2 后续大场景优化阶段的结果

另有 12 月 20 日 19 点 52 分保存的两份模拟器报告，均使用 Rust 模式、175 张图片、约 152.3 MiB 的 PUR 文件，每个交互阶段采样 60 次，两份状态均为 `passed`。

| 指标 | 第一次 | 第二次 |
|---|---|---|
| 场景加载阶段计时 | 2.755 s | 2.747 s |
| 平移到帧提交 p95 | 29.22 ms | 20.26 ms |
| 缩放到帧提交 p95 | 35.70 ms | 35.28 ms |
| 整次过程采样峰值 PSS | 230.90 MiB | 236.06 MiB |
| 单独 StrictMode 阶段收到的主线程磁盘读取回调 | 0 | 0 |

这两次结果验证了该场景下的运行与交互路径。统计范围包含测试资源，进程隔离标记为 `false`，`firstBitmapReady` 标记为 `unmeasured`。其生成时间也早于当天 23 点 47 分移除模式切换的提交，因此当前 2.8.0 的验收需要匹配新入口重新运行。

原始数据见 [final1.json](/Volumes/KNJ/CodexArtifacts/PockRef/large-scene-fix-20261220/final1.json) 和 [final2.json](/Volumes/KNJ/CodexArtifacts/PockRef/large-scene-fix-20261220/final2.json)。

### 5.3 模拟器功能验证的时间顺序

12 月 20 日 14 点 59 分曾出现 tile cache 并发测试失败。随后该单项连续五次通过，15 点 22 分保存的全量记录为 114 项通过。当前代码在此后又发生过核心模式和存储生命周期调整，现有 114 项记录适合作为迁移阶段回归证据。

完整记录见 [emulator-all-instrumentation-fixed.log](/Volumes/KNJ/CodexTools/pockref-rust/emulator-all-instrumentation-fixed.log)。

## 6. 构建与打包提示

### Gradle 弃用提示

本次使用 `--warning-mode all` 复现了两类提示。

- `val ... by tasks.registering(...)` 委托注册语法将在 Gradle 10 移除，当前位置是 `app/build.gradle.kts:26` 的 Rust 构建任务。
- `Configuration.setVisible(boolean)` 将在 Gradle 11 移除，具体调用方需要结合完整调用栈确认。

构建当前成功，升级 Gradle 时应处理这些兼容点。详情见 [Gradle problems 报告](</Volumes/KNJ/项目/项目/PockRef /pockref/build/reports/problems/problems-report.html>)。

### APK 中的 native 库

本地 release APK 包含 `arm64-v8a`、`armeabi-v7a`、`x86_64`、`x86` 四种 ABI 的 `libpockref_android.so`。其中 arm64 和 x86_64 的 Rust、JNA、AndroidX native 库 ELF LOAD 段对齐均为 16384 字节。当前打包配置对这些库使用压缩存储。

本地压缩后的 release APK 为 10,719,796 字节。仓库更新清单记录的 APK 大小为 17,947,076 字节，两者应分别管理版本产物与下载体积数据。当前连接的 SM-X810 页面大小为 4096 字节，16 KiB 环境的安装与运行验收仍需单独执行。

配置见 [native/build-android.sh](</Volumes/KNJ/项目/项目/PockRef /pockref/native/build-android.sh>) 和 [本地 release APK](</Volumes/KNJ/项目/项目/PockRef /pockref/app/build/outputs/apk/release/app-release.apk>)。

### 文档与产物更新

`AGENTS.md` 中的分支和架构快照仍停留在 2026 年 6 月，当前实际分支为 `main`。此前记忆中的三模式方案也已被后续提交替换。交接文档适合补充当前架构、构建依赖、测试入口及性能产物对应提交。

现有迁移性能 JSON 缺少与当前 HEAD 的完整关联，后续保存时可以同时记录 commit、dirty 状态、APK hash、设备、页大小和测试参数。

## 7. 建议处理顺序

1. **P1，补齐当前 2.8.0 真机回归**。覆盖原有帧提交失败场景、拖动缩放、撤销重做、自动保存、连续保存后重开，以及复杂 PUR 平台恢复路径。
2. **P1，处理 lint 的 13 个 RestrictedApi error**。它们集中在键盘分发入口，可作为一个问题调查和验证。
3. **P1，建立当前版本的可比性能数据**。固定设备和大场景，记录打开到首图、平移缩放 p95、峰值 PSS、GC 和 native 恢复次数，再量化迁移收益。
4. **P2，降低实际热点的额外成本**。优先测量双解析、完整 JSON 同步和高频跨语言调用，按 profiling 结果选择改动。
5. **P2，处理维护与平台适配项**。包括稳定 enum 协议、Compose offset、目标 SDK 适配和导出 service 策略核验。
6. **P3，清理低风险提示并更新文档**。包括空 super 调用、KTX 表达方式、依赖升级提示及旧架构说明。

## 8. 本次验证记录与范围

| 命令或检查 | 本次结果 |
|---|---|
| `cargo fmt --all -- --check` | 退出码 0 |
| `cargo clippy --workspace --all-targets --all-features --message-format=short` | 退出码 0，无 warning/error |
| `cargo test --workspace --locked` | 133 通过，1 忽略，0 失败 |
| `./gradlew :app:testDebugUnitTest --rerun --console=plain` | 实际重新执行，15 个测试类共 78 项，0 失败、0 error、0 跳过 |
| `./gradlew :app:assembleDebugAndroidTest --console=plain` | 构建成功，主代码与 native 构建复用了缓存 |
| `./gradlew lintDebug --console=plain` | 失败，13 error、14 warning |
| APK ZIP/ELF 静态核验 | 四 ABI Rust 库存在，arm64/x86_64 库 LOAD 对齐为 16384 |
| 设备只读核验 | SM-X810 连接正常，PAGE_SIZE 为 4096 |

本次代码工作保持在审查和验证范围，交付新增本报告。既有未提交 Gradle 修改作为检查输入保留，设备运行和性能结论使用文中明确注明时间的历史记录。
