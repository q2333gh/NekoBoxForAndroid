# NekoBoxForAndroid 仓库规则

## 代码更新后的强制发布流程

每次更新代码后，必须完成以下步骤，不能只修改代码而不发布：

1. 提交并推送代码到 `origin` 对应分支。
2. 通过 GitHub Actions 的 `Release Build`（`.github/workflows/release.yml`）创建 GitHub Release，确认 Release 发布成功并包含 APK 资产。
3. 发布完成后，立即从该 GitHub Release 下载 APK 到本地，并将下载后的本地文件路径告知用户。
4. 若构建或 Release 发布失败，必须修复后重新发布，不得跳过发布步骤。
