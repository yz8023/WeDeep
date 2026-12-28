# 编辑副本写回流程

本文记录 WeDeep 的编辑副本与写回机制，供维护者和审阅者参考。范围仅限本仓库代码，不涉及外部项目。

## 总览

所有编辑都先发生在本地草稿库中，微信文件只在"写回"步骤被替换。写回有两条路径：

| 路径 | 入口 | 前提 | 结果 |
| --- | --- | --- | --- |
| 应用内写入 | `LiveWriter.install()` | 设备已 root，账号通过 root 读取 | 直接替换微信目录中的数据库 |
| 离线安装包 | `LiveWriter.createPackage()` | 无 | 生成文件夹，由用户手动在设备上执行 `install.sh` |

## 数据位置

- `plain.db`：上一次读取得到的基线快照，只读。
- `editing/draft.db`：草稿库，所有编辑写在这里。
- `editing/draft.pending`：草稿重建时的临时文件。
- 草稿内的元数据表：
  - `__wd_meta.revision`：修订号，每次编辑或恢复递增。
  - `__wd_ops`：操作记录，`kind` 为 `EDIT`、`SEND` 或 `RESTORE`。
  - `__wd_changes`：消息级变更，记录前后值及 `reverted` 标记。
  - `__wd_summary`：会话摘要变更。

## 编辑（`ChatEditorRepository`）

**改消息时间**

1. `preview()` 计算每条消息的前后时间，生成预览，并签发一个 15 分钟有效的票据（`Ticket`）。票据记录修订号、选中范围、会话摘要和每条消息的指纹。
2. `apply()` 执行前核对票据：有效期、预览与票据一致、修订号未变、选中数量未变、会话摘要未变。任一不符即抛出 `EditConflict`，整个事务回滚。
3. 通过后记录一个 `EDIT` 操作，写入每条消息的变更，同步会话摘要，并递增修订号。

**发送文本**

`sendText()` 复制同会话最新一条消息的整行，改写内容后插入草稿，记为 `SEND` 操作。它不会直接到达微信，只有写回后才生效。

**恢复**

`restore()` 可按操作或按消息恢复。恢复前逐条核对当前值，`SEND` 类操作通过删除插入的消息来撤销。冲突时整个请求回滚。

**待写入判断**

`hasUnrestoredEdits()` 检查是否存在 `remaining > 0` 的 `EDIT` 或 `SEND` 操作。`remaining` 为未被恢复的变更数。

## 写入微信（`LiveWriter`）

### 应用内写入 `install()`

1. **前置校验**：账号必须由 root 读取；`meta.accountHash` 与当前目录一致；安卓用户 ID 一致；包名为 `com.tencent.mm`；草稿中存在未恢复的编辑。
2. **生成完整数据库**：`createPackage()` 从草稿导出完整数据库文件，并计算 SHA-256。
3. **推送暂存文件**：通过 root 把数据库推送到微信目录下的 `EnMicroMsg.db.wedeep-<时间戳>.new`。
4. **root 脚本 `directInstallScript`**：
   - 强制停止微信，确认没有残留进程；
   - 检查暂存文件的哈希；
   - **检查实时库未变化**：对微信目录中的 `EnMicroMsg.db`、`-wal`、`-shm` 计算 SHA-256，与快照副本的指纹比较。不一致则删除暂存文件、退出码 9（`WEDEEP_LIVE_CHANGED`），不做任何覆盖。这可以防止覆盖快照之后微信收到的新消息。
   - 备份当前的 db、wal、shm 为 `.wedeep-<时间戳>`；
   - 覆盖正式文件，删除旧的 wal、shm、journal；
   - 恢复属主、权限和安全标签；
   - 对比 SHA-256。失败时用备份回滚，输出 `WEDEEP_ROLLBACK`。
5. **删除草稿**：校验通过后立即删除 `draft.db` 及其附属文件。编辑已在微信数据库中，草稿已无用。这样即使后续刷新失败，也不会残留待写入记录。
6. **刷新本地副本**：`SnapshotBackup.capture()` 重新抓取原始副本，`prepare(force = true)` 重新解密。失败时不影响写入结果，但会设置 `refreshed = false`，界面提示"本地副本刷新未完成，请重新读取该账号"。

### 离线安装包 `createPackage()`

生成 `editing/live/<时间戳>-<随机>/`，包含：

- `EnMicroMsg.db`：完整数据库；
- `install.sh`：离线安装脚本；
- `manifest.json`、`manifest.txt`：记录哈希、修订号、消息数量和目标目录；
- `media/`：如有媒体文件。

`install.sh` 的执行顺序：

1. 强制停止微信；
2. 校验新文件哈希；
2a. 检查实时库与快照指纹一致，不一致则以退出码 9 结束（`WEDEEP_LIVE_CHANGED`），不做任何修改；
3. 备份 `EnMicroMsg.db`、`-wal`、`-shm` 为 `.wedeep-backup`；
4. 设置 EXIT 陷阱：脚本以非零状态退出时，恢复上述三个备份文件，缺少备份的则删除对应文件；
5. 安装新数据库，删除旧 wal、shm、journal；
6. 恢复属主、权限和安全标签；
7. 复制媒体目录到账号目录下；
8. 再次校验哈希。

脚本在沙箱中以模拟目录做过两类测试：校验失败（回滚前未改动任何文件）和安装后失败（恢复原库、wal、shm）。两类结果均正确。真机尚未验证。

## 实时库变化检查（P0）

快照副本是在微信停止时抓取的，因此与抓取时的实时文件内容完全一致。写入前，本地副本的内容哈希与实时文件的哈希逐一比较，包括 wal 和 shm。

- 比较的是内容哈希，不是大小或修改时间。
- wal 必须纳入比较：新消息通常先写入 wal，主库文件的哈希可能不变。
- 不一致时拒绝写入，提示重新读取账号。这是有意的：重新读取会建立新的基线，编辑需要基于最新数据重做。

沙箱测试覆盖两种情况：实时库未变化时正常安装；wal 在快照之后被追加内容时，退出码为 9，原库和 wal 保持不变。直接写入脚本的守卫也做了同样的测试。真机尚未验证。

## 已知限制

- **依赖 root**：应用内写入只支持 root 设备，其他设备只能使用离线包。
- **编辑视图**：草稿删除后，如果本地副本刷新失败，编辑页会以旧快照为基线重新打开，已写入的编辑暂时不可见。需要重新读取账号。
- **媒体文件**：`directInstallScript` 只处理数据库，不处理媒体。媒体复制只在离线脚本中执行。
- **真机验证**：应用内写入和离线脚本尚未在真机上完整验证。实时库变化检查在真机上需要确认 wal 的行为与假设一致。
- **写入后的草稿**：如果写入后、刷新前应用被杀死，草稿已被删除，但本地副本可能仍是旧的。下次读取账号时会重新建立基线。

## 相关文件

- `ZeroUI/app/src/private/java/com/zeroui/template/wechat/Editing.kt`：`ChatEditorRepository`、`LiveWriter`、两个安装脚本。
- `ZeroUI/app/src/private/java/com/zeroui/template/feature/wechat/ChatEditScreen.kt`：写入与导出包的界面入口。
- `ZeroUI/app/src/main/java/com/zeroui/template/wechat/SnapshotBackup.kt`：原始副本抓取。
- `ZeroUI/app/src/stub/java/com/zeroui/template/wechat/Editing.kt`：未启用编辑功能的版本，接口相同，调用时抛出异常。
