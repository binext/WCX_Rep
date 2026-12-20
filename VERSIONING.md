# 版本与发布规则

WCX_Rep 保留原 WCX 的包名、固定签名及上游显示版本号，使用 Git 提交数作为 Android 版本号。

| 字段 | 来源 | 示例 |
| --- | --- | --- |
| versionCode | `git rev-list --count HEAD` | 1567 |
| versionName | `app/build.gradle.kts` 中的上游显示版本 | v351 |
| 正式版标签 | `<versionName>-<versionCode>` | v351-1567 |
| 测试版标签 | `repair-<versionName>-<versionCode>` | repair-v351-1567 |

同一分支持续增加提交时，versionCode 递增；不同分支的提交数可能相同。发布脚本拒绝用已有标签覆盖不同提交，不以手动改号规避冲突。

## 自动构建与发布

[GitHub Actions](https://github.com/binext/WCX_Rep/actions) 中的 CI 工作流在 master、dev_repair 有非文档等有效代码变化时自动运行，也可手动触发。

| 分支 | 发布方式 | 更新说明基线 |
| --- | --- | --- |
| master | 正式 Release，标记 Latest | 之前可达的正式版标签 |
| dev_repair | 每次独立 Pre-release，不改变 Latest | 之前可达的测试版标签；首次以正式版为基线 |
| dev | 只同步上游，不自动构建或发布 | — |
| 其他分支 | 手动构建的 Actions 产物，不自动发布 | — |

正式版与测试版均执行同一套 JDK 21、Rust、Gradle、固定签名和 APK 签名校验流程。签名 Secrets 缺失或校验失败即中止，不生成临时签名发行包。目前发布 standard / arm64-v8a APK。

每个 Release 自动带有 APK、分类更新说明 `CHANGELOG.md`、机器可读版本元数据 `update.json`（versionCode、versionName、commit、channel、tag）。

## 模块内更新

更新源为 [WCX_Rep Releases](https://github.com/binext/WCX_Rep/releases)。正式版默认检查正式发行；测试版默认检查 dev_repair 预发行。设置 → 更新 → 更新渠道可手动切换并保存选择。旧的纯提交数标签、dev-test 和未知标签不参与在线更新比较。首次新格式发布以原 1567 功能代码基线生成更新说明；之后按各渠道的完整版本标签比较。

内置更新器通过 GitHub Release API 识别所选渠道的完整版本标签，并使用末尾提交数进行版本比较，只提示高于已安装 versionCode 且具有匹配 APK 的更新。不自动降级：测试版切回正式版后，需等待正式版版本号超过当前安装版本，或者自行处理降级。

新格式发布记录保留在 Releases；上游的 dev 分支仍独立同步，不发布用户测试包。
