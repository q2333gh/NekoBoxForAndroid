# NekoBoxForAndroid 仓库规则

## 手机侧代码硬性要求（最高性能 + 最省电）

所有运行在手机/Android 侧的代码必须同时满足：

1. **最高性能、最省电、满足用户需求**：
   - 不新增常驻进程/常驻前台服务/额外通知；控制面只寄生在已有 `VpnService` 生命周期内
   - 空闲时零轮询、零定时器、零 Alarm/JobScheduler、零 wake lock；只允许阻塞 `accept()` 的 daemon 线程
   - 不在请求路径写访问日志/频繁落盘/无意义刷新 UI；无变化时不做 DB 写入、不重启内核
   - 节点测速等重网络操作必须按需触发、并发受控（默认 ≤4，上限 8），不做后台周期测速
   - VPN 停止/销毁时必须关闭 socket、退出线程、释放所有引用，不得拖住 `:bg` 进程
   - 每次改动都要考虑 CPU/内存/网络/电量开销，不能为功能牺牲常驻功耗
2. **控制端/手机侧边界**：
   - Android App 内 HTTP 控制 API 使用 Kotlin（JVM 侧），只监听 `127.0.0.1:19090`，Bearer token 鉴权
   - Termux 控制客户端 `nbx` 保持纯 Rust，只做本地名单 JSON + localhost HTTP 调用
   - 不做 legacy/直接改 SQLite/`su`/`am` 备用路径；API 是唯一控制路径
3. **满足用户要求优先**：用户明确提出省电、性能、功能要求时，以用户要求为准，并同步更新本文件。

## 模拟器测试 CI/CD 流水线（唯一入口）

模拟器端到端测试必须使用单命令流水线，禁止手动重复执行多条 adb/emulator/gradle 命令：

```powershell
pwsh -NoProfile -ExecutionPolicy Bypass -File X:\t1_workspace\NekoBoxForAndroid\scripts\emulator-e2e.ps1
```

- 流水线自动完成：构建 APK + 构建 Rust `nbx` → 启动/等待 AVD `bgfreeze-a16` → `adb root` → 安装 APK → 配置测试环境/token → 以**非 root shell 用户**执行全部 API 测试 → 校验 `tun0`/PID 不变和分流结果 → 输出日志与结果摘要 → 清理模拟器
- 默认从固定快照 `nbx-e2e-base` 以只读模式启动（`-read-only -snapshot nbx-e2e-base -no-snapshot-save -no-snapshot-update-time`）：启动约 4 秒，测试改动进入临时 overlay，退出即丢弃；**禁止自动保存/重写大快照（避免每次数 GB SSD 写入）**
- 默认本地快速构建：Gradle daemon + build cache + `NBX_ONLY_ABI=x86_64` + `nkmr_minify=0` + 跳过 lintVital；`-FullBuild` 强制完整 4 ABI + minify + lint
- 常用参数：`-Fast`（跳过 `nodes test --all`，迭代用）、`-FullBuild`、`-ColdBoot`、`-Snapshot <name>`、`-SkipBuild`、`-SkipNbxBuild`、`-KeepRunning`、`-NbxRepo <path>`
- 旧快照已清理，只保留 `nbx-e2e-base`；除非明确要重建，不要删除该快照
- 快照基准：`C:\Users\12531\.android\avd\bgfreeze-a16.avd\snapshots\nbx-e2e-base`（已装 NekoBox + 已导入 profile + 已有 control token，VPN 停止状态）
- 日志与结果输出到 `X:\t1_workspace\NekoBoxForAndroid\artifacts\emulator-e2e\`
- 模拟器测试必须验证：API 鉴权、规则 apply 后热重载、`tun0` ifindex/地址和 App PID 不变、白名单强制代理、黑名单强制直连、冲突拒绝、节点并发测速、错误 token 被拒、非 root 控制
- 任何改动手机侧代码后都必须跑该流水线；失败的步骤必须修复到流水线全绿

## 可观测性（开发过程 + CI/CD）

- 本地模拟器 E2E：每次运行输出 `artifacts/emulator-e2e/<timestamp>/pipeline.log` 与 `result.json`；`result.json` 含每个 step 的耗时 `ms`、总耗时 `total_ms`、APK 大小 `apk_bytes`、nbx 大小 `nbx_bytes`。
- GitHub Actions：workflow 的 `$GITHUB_STEP_SUMMARY` 记录 LibCore cache/go-cache 命中、APK 大小、release 是否复用已有 Build APK artifact；可在 Actions run 页面直接查看。
- 历史汇总：`pwsh -NoProfile -File X:\t1_workspace\NekoBoxForAndroid\scripts\ci-metrics.ps1`（默认最近 8 次 CI + 本地 E2E；支持 `-Limit N`、`-Json`、`-LocalOnly`、`-CiOnly`、`-OutFile path`）。
- 缓存/复用策略：LibCore cache key 只由 `libcore/**` 与 `buildScript/**` 的确定性哈希决定（不包含 `.github/workflows/*`，且 `find/sort` 排序保证稳定）；Go build cache 加速 libcore 重编；Release Build 优先复用同 commit 的 `Build APK` workflow 产出的 `NekoBox-APKs` artifact（复用失败自动回退本地 Gradle 构建）。
- Release workflow 输入：`tag` 必填；`play=y` 才额外构建 Play Bundle（默认跳过）；`publish=y` 只做 dry-run 不发布 GitHub Release。

## 代码更新后的强制发布流程

每次更新代码后，必须完成以下步骤，不能只修改代码而不发布：

1. 提交并推送代码到 `origin` 对应分支。
2. 通过 GitHub Actions 的 `Release Build`（`.github/workflows/release.yml`）创建 GitHub Release，确认 Release 发布成功并包含 APK 资产。
3. 发布完成后，立即从该 GitHub Release 下载 APK 到本地，并将下载后的本地文件路径告知用户。
4. 若构建或 Release 发布失败，必须修复后重新发布，不得跳过发布步骤。
