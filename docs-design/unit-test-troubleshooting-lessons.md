# 单元测试排查经验

> 状态：已确认，经验来自 2026-12-11 的 `unit_test` 失败修复（10 个失败 + 65 条编译警告清零）
> 日期：2026-12-11
> 作者：需求方 + AI 助手排查产出

本文只记录排查手法与可复用结论，不重复使用手册内容。

***

## 1. 适用范围

- GitHub Actions `unit_test` 任务报 `3378 tests completed, N failed`，但日志只有 `AssertionError at X.kt:行号`。
- 本地 `:app:testFxDebugUnitTest` 出现成片失败，需要判断是回归还是环境问题。
- `w:` 编译警告需要清零。

***

## 2. 定位流程

1. **先拿 expected/actual，别看行号猜**。CI 日志被 `gradle` 折叠时只有异常类型和行号；本地重跑或用 XML 才能看到断言两侧的值：

   ```
   app/build/test-results/testFxDebugUnitTest/TEST-<完整类名>.xml
   ```

   `<failure message="expected:&lt;5&gt; but was:&lt;3&gt;">` 这种消息直接决定后面查「重力常量」「模式分支」还是「布局参数」。

2. **单类复现优先**。全量跑一遍要 7~8 分钟，先只跑失败类：

   ```powershell
   .\gradlew.bat -PbuildABI=arm64-v8a :app:testFxDebugUnitTest --tests 'org.fcitx.fcitx5.android.input.keyboard.AltLabel*Test'
   ```

3. **同一条断言在多条用例里连挂，先怀疑共享状态**，见第 4 节。

4. **改完用 `python tools/check-junit-results.py` 复核** failures / errors / skipped 全为 0，不要只看 `BUILD SUCCESSFUL`。

***

## 3. 案例：副标签测试 10 连败

### 3.1 现象

`AltLabelLayoutTimingTest` 8 条、`AltLabelSideDirectionTest` 2 条失败，且参数化用例 `[28]` 与默认 SDK 版本同时失败；同类里的其他用例全绿。

解码断言值可以区分两种根因：

| 断言值 | 含义 |
| --- | --- |
| `expected:<5> but was:<3>` | 期望 `Gravity.RIGHT`，实际 `Gravity.LEFT`（落角列不对） |
| `expected:<3> but was:<1>` | 期望 `Gravity.LEFT`，实际 `CENTER_HORIZONTAL`（走进了居中布局） |
| `expected:<17> but was:<19>` | 期望 `CENTER`，实际 `CENTER_VERTICAL\|LEFT` |

重力常量：`CENTER_HORIZONTAL=0x01`、`LEFT=0x03`、`RIGHT=0x05`、`CENTER=0x11`。

### 3.2 根因

1. **语义被有意改过，测试没跟上**。2026-12-05「左右滑动手势」提交把副标签布局改成两种模式，上游测试仍按旧语义断言。
2. **被试中途中止把偏好留给了后面的用例**。`ThemeManager.prefs` 是进程级单例；`for (atLeft in listOf(true, false))` 在第一次迭代断言失败后不再复位 `altLabelSide`，后续用例读到 `Left` 就整片红。

### 3.3 判定「测试过时」还是「产品回归」的检查清单

| 检查点 | 结论 |
| --- | --- |
| 提交信息是否写明布局语义变化 | `784319fa1` 写明「十字形（侧边开启）与四角形（侧边关闭）」→ 有意变更 |
| `strings.xml` 文案是否改名 | 「副标签侧边位置」→「副标签四角分配」，选项文案改成「左上为上滑，左下为左滑」→ 选项含义已变 |
| 设置项启用条件是否反转 | `ThemePrefs.altLabelSide.enableUiOn = { !altLabelOnSide }` → 选项只在侧边开关关闭时可点 |
| 通过用例是否也按新语义断言 | `sidePreferenceAlsoMovesSingleBottomLabel` 等通过 → 不是全局回归 |

结论：产品行为保留，重写过时测试。**不要**为了让测试变绿去反向修改产品代码。

### 3.4 当前副标签语义（写测试时对照）

| `altLabelOnSide` | 布局 | 上滑标签 | 下滑标签 | 左/右滑标签 |
| --- | --- | --- | --- | --- |
| 开启 | 十字 | 顶部居中 | 底部居中 | 左右两侧垂直居中 |
| 关闭 + `altLabelSide=Left` | 四角 | 左上 | 右下 | 左下 / 右上 |
| 关闭 + `altLabelSide=Right` | 四角 | 右上 | 左下 | 左上 / 右下 |

滑动方向由标签身份决定（`altText` 上滑、`altText1` 下滑），与落角无关；`Gravity` 一律用 `LEFT`/`RIGHT` 这类物理方向，`START`/`END` 在 RTL 下会翻面。

***

## 4. 共享状态类测试的隔离规则

- `ThemeManager.prefs`、`Settings` 等单例偏好会跨用例存活，**必须在 `@Before` 显式写回默认值**，不要只依赖各用例 `finally` 复位——断言失败会跳过 `finally`。
- 会改偏好的用例，在 `finally` 里恢复「默认值」而不是「进入前的值」时要注意：默认值应与 `@Before` 保持一致，否则两个用例互相污染。
- 断言里带上区分参数（如 `"${key.javaClass.simpleName} at ${height}dp"`），失败时能直接定位到具体组合。

***

## 5. 本地全量失败不等于回归

Windows 本机跑全量会出现一批与改动无关的失败，CI（Linux）没有：

| 现象 | 原因 | 处理 |
| --- | --- | --- |
| `FilePathGuardTest` 报 `FileSystemException: ... 客户端没有所需的特权` | Windows 非管理员无符号链接权限 | 环境限制，不作为回归依据 |
| `ClipCascadePayloadBudgetTest`、`ProtectedBackupTest` 报 `ExceptionInInitializerError` / `javax.crypto.JarVerifier` | 本机 JVM 的加密提供者初始化失败 | 同上 |
| 单类跑通过、全量跑失败 | 单一 JVM 内 Robolectric 沙箱状态污染 | 以单类/分组结果为准 |

验证手法：把可疑的构建脚本改动临时还原后重跑同类失败。

```powershell
git stash push -- app/build.gradle.kts
# 重跑失败类，结果一致说明与本次改动无关
git stash pop
```

排查结论写清楚「哪些失败是环境导致、哪些已验证」，避免下次重复试错。

***

## 6. 编译警告清零

### 6.1 必须全量重编译

增量编译不会重报未改动文件的警告，普通 `:app:compileFxDebugUnitTestKotlin` 看起来是干净的：

```powershell
.\gradlew.bat -PbuildABI=arm64-v8a :app:compileFxDebugUnitTestKotlin --rerun-tasks 2>&1 | Select-String -Pattern '^w: |^e: '
```

### 6.2 本仓库固定替代写法

| 警告 | 替代 |
| --- | --- |
| `displayMetrics.scaledDensity` 弃用 | `TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, sp, metrics)` |
| `Thread.currentThread().id` 弃用 | 直接比较 `Thread` 对象（`assertSame`） |
| 平台类型 `String?`/`File?` 传给非空参数 | `requireNotNull(...)`，不要用 `!!` 堆砌 |
| 多余 `!!` / 多余 `?.` / 冗余强转 | 先 `requireNotNull` 提为局部变量，再复用 |
| `WorkerFactory.createWorker` 参数名不一致 | 参数必须命名 `workerParameters` |
| AGP 9.5.3 `srcDir`/`setSrcDirs` | `directories` 可变集合；Provider 用 `.get().asFile.absolutePath` 加入 |
| Robolectric 4.17 `@SQLiteMode`、`ShadowPackageManager` resolve-info 全族弃用 | 无替代，最小范围 `@Suppress("DEPRECATION")` 并附一行原因 |
| kotlinx `isClosedForSend` 属 Delicate API | `@OptIn(DelicateCoroutinesApi::class)`，只在断言队列已关闭处使用 |

抑制注解只用于「上游无替代实现」的弃用；能用等价写法替换的一律替换，不要用 `@Suppress` 掩盖行为差异。

***

## 7. 命令速查

```powershell
# 单类 / 多类验证
.\gradlew.bat -PbuildABI=arm64-v8a :app:testFxDebugUnitTest --tests 'org.fcitx.fcitx5.android.input.keyboard.AltLabel*Test'

# 全量单元测试
.\gradlew.bat -PbuildABI=arm64-v8a :app:testFxDebugUnitTest

# 结果核对（failures / errors / skipped 必须为 0）
python tools/check-junit-results.py

# 构建脚本或资源目录改动后的 Debug 构建验证
.\gradlew.bat -PbuildABI=arm64-v8a :app:assembleFxDebug
```
