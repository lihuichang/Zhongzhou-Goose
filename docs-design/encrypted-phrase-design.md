# 加密短语功能设计文档

> 状态：已确认，二期代码实施完成；已补充库管理便利性与密码框显示开关（JVM 测试与 Debug 构建通过，设备验证待做）
> 日期：2026-12-09（2026-12-11 增补）
> 作者：需求方 + AI 助手讨论产出

***

## 1. 需求摘要

在中州鹅输入法内新增「加密短语」功能，用于保存密码与快捷短语。核心闭环：

1. **库管理页**：设置 → 菜单首页 → 便捷功能 分组下新增入口。
2. **键盘侧触发**：中文输入时输入别名 → 键盘上方展示备注 chip → 按条目认证模式处理 → 直接 `commitText` 投递，绕过 Rime commit 路径（不进 userdb / 输入历史 / 联想）。
3. **安全底线**：密码不落 SharedPreferences 明文、不常驻内存、用完即清、Keystore 保护、导出二次认证。

### 三种条目认证模式

| 模式   | 图标含义      | 存储                                                                                                           | 触发行为                                          |
| ---- | --------- | ------------------------------------------------------------------------------------------------------------ | --------------------------------------------- |
| 不加密  | 普通快捷短语    | 明文存库文件                                                                                                       | 直接 commitText                                 |
| 密钥认证 | 密钥加密，不绑人  | Keystore 密钥 A（`setUserAuthenticationRequired(false)`）AES-GCM 密文                                              | 直接解密；IME 会话内首次解密后内存缓存明文（用完清零），同条目后续触发免再解密     |
| 生物认证 | 密钥加密 + 绑人 | Keystore 密钥 B（`setUserAuthenticationRequired(true)` + `setInvalidatedByBiometricEnrollment(true)`）AES-GCM 密文 | 每次解密前必须先过 BiometricPrompt；换生物特征后密钥 B 失效，密文不可解 |

> **两密钥架构说明**：`密钥认证` 与 `生物认证` 分别使用两把独立的 Keystore 密钥。密钥 B 设 60 秒认证有效期：首次使用弹指纹，60 秒内连续的写入（新建/编辑）与读取（触发）免再弹，超期重新弹。密钥 A 全程不弹认证。指纹本身不参与 AES 数学计算，也不当盐，它只是硬件强制的「使用许可闸门」。

***

## 2. 已拍板决策

| # | 决策点         | 结论                                                                                                                                                                                                                                                                                                    |
| - | ----------- | ----------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| 1 | 密钥架构        | **双密钥 + 每条独立 IV**。Keystore 密钥 A（密钥认证，不绑生物）与密钥 B（生物认证，绑生物）各管一类条目；每条密码独立随机 IV 加密存文件。**本机纯 Keystore，不引入主密码。**                                                                                                                                                                                            |
| 2 | 认证缓存窗口      | **本次 IME 会话内**。仅对「密钥认证」条目生效：首次解密后内存缓存明文（用完清零），同条目后续触发免再解密。「生物认证」条目每次都弹 BiometricPrompt。                                                                                                                                                                                                               |
| 3 | 导出格式        | **导出先本地解密、外层主密码加密**：导出时用本机 Keystore 解密（密钥认证静默解；生物认证弹一次指纹，60 秒窗口内批量解），组装明文 JSON 后用「主密码 + PBKDF2 派生密钥」整体加密，产出可移植的 `password-vault.enc`。导入时输主密码解开外层得到明文，再在新设备 Keystore 生成密钥 A/B，按条目认证模式重新加密落盘。**原 Keystore 密文不能跨设备使用（密钥不可导出且绑定设备/生物特征），因此不打包原密文。** 主密码只在导出/导入时出现，不进日常使用路径；主密码强度不强制，导出时提示「越弱保护越差、忘了无法恢复」。 |
| 4 | 不加密条目定位     | **普通快捷短语**。密码库同时承担增强版快捷短语角色。                                                                                                                                                                                                                                                                          |
| 5 | 键盘触发方式      | **备注 chip 命中**。输入别名后键盘上方以特殊样式显示备注，点按即触发。                                                                                                                                                                                                                                                              |
| 6 | Keystore 密钥 | **双密钥**：密钥 A `setUserAuthenticationRequired(false)`（全程不弹认证）；密钥 B `setUserAuthenticationRequired(true)` + `setInvalidatedByBiometricEnrollment(true)` + `setUserAuthenticationValidityDurationSeconds(60)`。硬件不区分加密/解密，密钥 B 首次用需弹指纹，60 秒内连续操作免再弹，超过 60 秒或触发时重新弹。                                        |
| 7 | allowBackup | **只排除密码文件**。库文件放 `noBackupFilesDir`，并在 `data_extraction_rules` / `full_backup_content` 显式排除；全局 `allowBackup="true"` 不动。                                                                                                                                                                               |
| 8 | 实施范围        | **分期**。一期：库管理页 + 存储层 + 不加密条目完整闭环；二期：加密/认证/IME 触发。                                                                                                                                                                                                                                                     |
| 9 | 库管理便利性      | **搜索 + 排序 + 置顶 + 清空**。顶部搜索框按别名、备注、不加密内容过滤；排序支持「添加顺序」与「别名 A-Z」（忽略大小写，同别名保持添加顺序），选择状态存 `AppPrefs.Internal`；置顶状态随条目写入库文件，列表里固定排最前；清空全部需二次确认，设备有可用生物识别时再要求认证，无生物识别时降级为普通确认。只影响管理页展示，不改写存储顺序，也不影响 chip 匹配顺序。 |
| 10 | 密码框 chip 策略 | **独立开关，默认关闭**。`Password \|\| Sensitive` 编辑器默认不显示 chip；单独开启「密码框内显示加密短语」后，只显示密钥认证与生物认证条目，不加密条目的明文标签永不出现在这类输入框。该开关与「允许在密码框中使用输入法」解耦：后者只决定按键是否交给 Rime。                                                                                       |

***

## 3. 代码现状核查结论

| 核查项               | 结论                                                                                                                                                    |
| ----------------- | ----------------------------------------------------------------------------------------------------------------------------------------------------- |
| 入口位置              | 已确认：`SettingsGroupSpecs.ID_CONVENIENCE`（便捷功能）分组，新增一条 `SettingsGroupEntry.activity` 指向新 Activity。                                                      |
| 参考页面              | `InputStatsActivity`：纯代码构建（MaterialToolbar + 内容区），页首带导入/导出菜单。新页面复用此模式。                                                                                |
| commitText 先例     | `FcitxInputMethodService.commitText()` 已存在，`CustomActionExecutor` 有直接调用先例，密码走此路径绕过 Rime 可行。                                                           |
| 主 app allowBackup | 当前为 `true`（AndroidManifest 第 61 行），按决策 #7 只排除密码文件。                                                                                                    |
| 依赖                | 项目当前**未引入** androidx.biometric / Jetpack Security。二期需新增 `androidx.biometric:biometric`，Keystore 直接用平台 API（不引 security-crypto，自行封装 EncryptedFile 等价物）。 |

***

## 4. 架构设计

### 4.1 模块划分

```
app/src/main/java/org/fcitx/fcitx5/android/
├── data/password/                  # 新增：存储层
│   ├── PasswordRepository.kt        # 单例，库读写、别名索引、内存缓存管理
│   ├── PasswordEntry.kt            # 数据模型：id、别名、备注、认证模式、密文引用、置顶
│   ├── PasswordVaultOrdering.kt    # 管理页展示：置顶优先、别名 A-Z 排序与搜索过滤
│   ├── PasswordStore.kt             # 文件 IO：库文件读写、序列化格式
│   └── KeystoreManager.kt          # 新增：双 Keystore 密钥（A=密钥认证，B=生物认证）生成/加解密封装
├── ui/main/password/               # 新增：管理界面
│   ├── PasswordVaultActivity.kt   # 库管理主页面（参考 InputStatsActivity）
│   ├── PasswordEntryDialog.kt      # 条目编辑小窗（新增/编辑/删除）
│   └── PasswordExportImport.kt     # 导入导出流程
└── input/password/                # 二期新增：IME 触发层
    ├── PasswordTriggerMatcher.kt   # 别名→条目匹配
    ├── PasswordBiometricBridge.kt  # IME 内 BiometricPrompt 桥接（仅生物认证条目触发）
    └── PasswordCommitter.kt        # 按 authMode 选密钥解密→内存→commitText→清零
```

### 4.2 存储格式

**库文件位置**：`noBackupFilesDir/password_vault/vault.json`

```json
{
  "version": 1,
  "entries": [
    {
      "id": "uuid",
      "alias": "gmail",
      "note": "邮箱",
      "authMode": "NONE | KEY_ONLY | BIOMETRIC",
      "pinned": false,
      "cipher": {
        "iv": "base64",
        "data": "base64"
      }
    }
  ]
}
```

- 不加密条目（`NONE`）：`cipher` 为 `null`，明文存原文在 `plaintext` 字段。
- 密钥认证条目（`KEY_ONLY`）：`cipher.iv` + `cipher.data` 为密钥 A 加密的 AES-GCM 输出。
- 生物认证条目（`BIOMETRIC`）：`cipher.iv` + `cipher.data` 为密钥 B 加密的 AES-GCM 输出。
- `pinned`（默认 `false`）：置顶状态随库文件保存，只影响管理页展示顺序；`entries` 的存储顺序仍按添加顺序，chip 匹配顺序也不随之改变。编辑加密条目重新加密时显式保留该状态。
- 密钥别名固定在 Keystore 内部（`password_vault_key_a` / `password_vault_key_b`），不落库文件，换生物特征后密钥 B 自动失效、对应密文不可解。
- 别名索引（`alias -> id` 映射）：内存构建，启动时从库文件扫描。别名允许字母、匹配时忽略大小写与空白/分隔符，并忽略预编辑后追加的注释、可重复。
- 写入：写 `vault.json.tmp` 后直接 rename 覆盖正式库；仅在 rename 失败的文件系统上先保留 `vault.json.bak` 再复制覆盖。
- 损坏处理：文件不存在视为空库；文件存在但无法读取/解析时进入 `loadFailed` 状态，禁止写盘并提供「重新加载」，避免把损坏库静默覆盖。

### 4.3 内存安全

- 解密后的明文只在 `PasswordCommitter` 局部变量存活，`commitText` 返回后立即 `Arrays.fill` 清零。
- 导出/导入路径同理：明文仅在内存缓冲中暂存，写入外层加密流或重新加密落盘后立即清零；导出 JSON 用可关闭清零的字节流序列化，主密码直接从输入框复制为 `CharArray`。
- 写入操作串行执行：同一时刻只有一个保存流程，避免并发写同一临时文件。
- `PasswordRepository` 永不缓存明文，只缓存密文元数据。
- BiometricPrompt 认证状态（会话内缓存）只存「已认证时间戳 + 认证条目 id 集合」，不存密码内容。

***

## 5. UI 设计

### 5.1 库管理页（PasswordVaultActivity）

**页首工具栏**：
- 加号（新增条目）
- 溢出菜单（导入、导出、排序方式、密码框内显示加密短语、清空全部、说明）

工具栏下方常驻搜索框，按别名、备注与不加密条目的内容过滤；无匹配时显示空状态文案。

**列表项**（紧致单行）：

```
[序号.] [图标] 别名 | 备注摘要/****   [置顶] [删除]
```

- 序号：`1.`、`2.`…，20sp，后面留少量空白；只用于条目较多时对照翻页，不参与匹配或存储，随当前排序/筛选结果重排。
- 图标：文本（不加密）、钥匙（密钥认证）、指纹（生物认证），均使用现有 Material Icons 资源（不新画）；设置页入口使用锁图标。
- 别名与备注（或不加密内容）在同一行，用 `|` 隔开、两侧各留 8dp；不加密条目显示内容，加密条目显示备注，备注为空时显示 `****`。均单行截断。
- 置顶：图钉按钮切换，置顶条目固定排在列表最前；排序方式、置顶状态均持久化。
- 整行点击 → 打开条目编辑小窗。
- 排序方式：`按添加顺序`（默认）与 `按别名 A-Z`（忽略大小写，同别名保持添加顺序）二选一，用稳定排序，不改写库文件顺序。
- 清空全部：二次确认显示条目数、不可撤销并建议先导出；设备有可用生物识别时先验证身份，无生物识别时按普通确认处理；损坏库状态拒绝清空，避免覆盖原文件。

### 5.2 条目编辑小窗（PasswordEntryDialog）

字段：

- 别名（EditText，仅字母，提示不区分大小写、可重复）
- 备注（EditText，可选）
- 认证模式（RadioGroup：不加密 / 密钥认证 / 生物认证）
- 加密内容（仅密钥认证/生物认证模式显示，EditText，输入原文重新加密；不解密展示）
- 不加密内容（仅不加密模式显示，EditText，明文，必填）
- 保存校验：新建任何模式的条目内容不能为空；编辑时同模式留空保留原内容，切换认证模式留空则拒绝保存
- 删除按钮（编辑已有条目时出现，二次确认）

***

### 5.3 备注 chip 与键盘选择

- chip 条放在键盘上方、与预编辑共用同一行，**不占用候选栏宽度**，避免挤掉 Rime 候选数量（修复早期实现直接压缩候选栏导致候选丢失的问题）。
- chip 视作候选 0：默认选中第一条；空格提交当前选中的 chip。
- 左右方向键在多个 chip 与 Rime 候选之间移动；chip 高亮与 Rime 候选高亮互斥，任何时刻最多一处高亮。
- 点按 Rime 候选或方向键把 Rime 光标移走时，chip 自动让出高亮。
- 生物认证由独立 task 的透明 `PasswordAuthActivity` 承载：认证结束回到原应用（不会把后台设置页整任务提到前台），并等输入法重新绑定原编辑器后再提交，避免认证后丢字或提交到错误窗口。
- 密码与敏感输入框（`Password || Sensitive`）默认不显示 chip。用户单独开启「密码框内显示加密短语」后，这类输入框只展示密钥认证/生物认证条目；不加密条目的 chip 标签是明文内容，不允许出现在密码框与敏感输入框。该开关不改变 Rime 路由：能否打出别名仍取决于「允许在密码框中使用输入法」。

## 6. 安全细节清单

| 项         | 措施                                                                                                                                                                                 |
| --------- | ---------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| 密码不落明文    | 不加密条目允许明文（快捷短语定位）；加密条目只存 Keystore AES-GCM 密文。                                                                                                                                      |
| 不进 Rime   | 触发路径：候选栏点备注 → `PasswordCommitter` → `InputConnection.commitText`，完全绕过 Rime commit。                                                                                                 |
| 不进输入历史/统计 | `PasswordCommitter` 直接走 InputConnection，不经过 `InputStats` 记录链路。                                                                                                                     |
| 双密钥保护     | 密钥 A（`setUserAuthenticationRequired(false)`）：解密不弹认证，防文件被拷走；密钥 B（`setUserAuthenticationRequired(true)` + `setInvalidatedByBiometricEnrollment(true)`）：解密必须活人验证，换生物特征后密钥 B 失效、密文不可解。 |
| 导出二次认证    | 导出前弹 BiometricPrompt 确认（存在生物认证条目时）；解密后的明文只驻留内存，外层以「主密码 + PBKDF2」的 AES-GCM 加密，`password-vault.enc` 内不出现明文。导入：主密码解开外层 → 明文仅驻留内存 → 新设备 Keystore 生成密钥 A/B 并按条目认证模式重新加密存盘 → 清零缓冲区。      |
| 备份排除      | 库文件在 `noBackupFilesDir`；`data_extraction_rules` / `full_backup_content` 显式排除 password\_vault 目录。                                                                                   |
| 库文件损坏     | 区分文件不存在与解析失败；解析失败禁止覆盖并提示，支持重新加载；保存使用 tmp + rename，兜底复制前保留 `.bak`。                                                                                                                  |
| 导出强度      | PBKDF2-HMAC-SHA256 默认 600,000 次迭代，导入接受上限 2,000,000 次；KDF 在主线程之外执行。                                                                                                                 |
| 认证后目标校验   | 生物认证返回后同时比对包名、`fieldId` 与 `inputType`，避免提交到同应用的其它输入框。                                                                                                                              |
| 日志        | `commitText` 内容绝不打 log；release 构建不开 verbose。                                                                                                                                       |
| 密码字段检测    | 默认对 `Password || Sensitive` 编辑器隐藏 chip；独立开关「密码框内显示加密短语」开启后，这类输入框只展示 `KEY_ONLY` / `BIOMETRIC` 条目，`NONE` 明文标签不出现。开关独立于 Rime 路由，后者仍由「允许在密码框中使用输入法」控制。                                                                                     |
| 清空整库      | 清空全部需二次确认；设备有可用生物识别时先验证身份，无生物识别时降级为普通确认；损坏库状态禁止写盘；清空复用 `PasswordRepository.persist()`，同时清理会话明文缓存。                                                                                                                        |

***

## 7. 实施分期

### 一期（本次实施范围）

- [x] `data/password/` 存储层骨架（不加密条目完整读写）
- [x] `PasswordVaultActivity` 库管理页（列表 + 新增/编辑/删除小窗）
- [x] 便捷功能分组入口接入
- [x] 备份规则排除 password\_vault
- [x] 字符串资源（本项目中文单语种）
- [x] JVM 单测：库读写、别名索引、空列表保护

### 二期（后续）

- [x] `KeystoreManager` 双密钥生成 + AES-GCM 加解密（按 authMode 选密钥）
- [x] BiometricPrompt 桥接（仅生物认证条目解密时触发；IME 侧经透明 `PasswordAuthActivity` 承载）
- [x] 候选栏别名匹配与备注展示（`KawaiiBarComponent` + `CandidateUi` chip）
- [x] `PasswordCommitter` 解密→commitText→清零（密钥认证条目走会话内明文缓存）
- [x] 导入导出流程（导出：本机 Keystore 解密 → 主密码 + PBKDF2 外层加密；导入：主密码解外层 → 新设备 Keystore 重新加密条目）
- [x] 密码字段检测与不联想（`Password || Sensitive` 默认不展示 chip；独立开关开启后仅展示加密条目；提交绕过 Rime）
- [x] 库管理便利性：搜索、按添加顺序/别名 A-Z 排序（状态持久化）、置顶、清空全部（二次确认 + 生物认证）
- [x] 单测：认证失败、密钥 B 失效、密文损坏、PBKDF2 主密码导出/导入往返

***

## 8. 已确认决策清单

- 密钥 B 写入认证策略：**B（体验优先）**，`validityDuration=60s`，连续录入免重复弹指纹。
- 主密码强度：**不做强制**，导出时提示「越弱保护越差；忘了则备份无法恢复」。
- 图标素材：**使用现有 Material Icons**（设置入口锁；列表内文本 / 钥匙 / 指纹）。
- 导出文件名格式：**`password-vault.enc`**。
- 整体方向：**已认可**。
- 一期范围：**已同意，先只做不加密条目闭环。**

***

## 9. 已完成代码安全审查

### ⑴. chip 在预编辑框的影响分析
- 确认的机制：chip 只是 UI，预编辑文本仍是别名；确认 chip 时由`PasswordCommitter` 直接`commitText` （NONE 明文、加密条目本机解密后明文）， 不走 rime commit、不走剪贴板 （ PasswordCommitter.kt ）。

| 系统 | 影响 |
| --- | --- |
| 输入统计 | chip 确认不产生 `CommitStringEvent`，密文和上屏明文不会进统计。但别名是普通键序列，打字阶段会记录按键（keysym + composing）和热力，可还原**别名**；词频只认汉字，别名/密码不计字符 |
| 不进 userdb | chip 确认只 `clear_composition`，不 select/commit，rime 不会学习别名或密文；`_no_learning` 仅对敏感/直连启动会话生效且不跨会话 |
| 输入历史 | 没有 app 侧历史；历史就是 rime userdb/profile，密文不经 rime，不会进入 |
| 联想 | 方案级补全，同样只在 rime 内，密文不会出现 |

- 结论：**加密内容本身没有进入统计、userdb、历史或联想的路径**。已做两处硬化：`isPasswordField` 从只判断 `Password` 改为 `Password || Sensitive`（[KawaiiBarComponent.kt](file:///h:/Build/StudioProjects/app/src/main/java/org/fcitx/fcitx5/android/input/bar/KawaiiBarComponent.kt#L1058-L1062)），可见密码/禁止个性化学习等敏感编辑器里默认不显示 chip；即使单独开启「密码框内显示加密短语」，也只放行密钥认证与生物认证条目，NONE 条目的明文标签不会出现在这类输入框。
