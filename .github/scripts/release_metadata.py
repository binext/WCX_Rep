"""Generate channel-specific GitHub release assets from the checked-out commit."""
import json
import os
import re
import subprocess
from pathlib import Path


def git(*args):
    return subprocess.check_output(["git", *args], text=True).strip()


def previous_tag(tags, prefix, head):
    candidates = []
    for tag in tags:
        match = re.fullmatch(re.escape(prefix) + r"[0-9]+-([0-9]+)", tag)
        if match and git("rev-parse", f"{tag}^{{commit}}") != head:
            candidates.append((int(match[1]), tag))
    return max(candidates, default=(0, ""))[1]


def changelog(previous):
    if not previous:
        return "首次发布（暂无同渠道历史版本供比较）。\n"
    subjects = git("log", "--format=%s", f"{previous}..HEAD").splitlines()
    groups = [
        ("新增功能", r"^(feat|新增|添加|增加|实现)", []),
        ("修复问题", r"^(fix|修复|bug|解决|修)", []),
        ("优化改进", r"^(perf|refactor|style|优化|改善|重构|完善)", []),
        ("移除功能", r"^(remove|删除|移除|去掉)", []),
        ("其他变更", r".*", []),
    ]
    for subject in subjects:
        if subject:
            for _, pattern, items in groups:
                if re.match(pattern, subject, re.I):
                    items.append(subject)
                    break
    return "\n\n".join(f"### {title}\n" + "\n".join(f"- {item}" for item in items)
                       for title, _, items in groups if items) + "\n" if subjects else "无新的提交。\n"


def main():
    channel = os.environ["RELEASE_CHANNEL"]
    if channel not in ("stable", "repair"):
        raise ValueError(f"Invalid release channel: {channel}")
    head = git("rev-parse", "HEAD")
    count = int(git("rev-list", "--count", "HEAD"))
    version = re.search(r'versionName\s*=\s*"([^"]+)"', Path("app/build.gradle.kts").read_text())[1]
    if not re.fullmatch(r"v[0-9]+", version):
        raise ValueError(f"Expected numeric v-prefixed versionName, got {version!r}")
    prefix = "repair-v" if channel == "repair" else "v"
    tag = f"{'repair-' if channel == 'repair' else ''}{version}-{count}"
    all_tags = git("tag", "--list").splitlines()
    if tag in all_tags and git("rev-parse", f"{tag}^{{commit}}") != head:
        raise RuntimeError(f"Tag {tag} already points to a different commit")
    merged = git("tag", "--merged", "HEAD").splitlines()
    previous = previous_tag(merged, prefix, head)
    if not previous and channel == "repair":
        previous = previous_tag(merged, "v", head)
    # Initial release after history cleanup: compare with the preserved functional baseline.
    if not previous:
        initial_base = "86fde59ef9fa2e204e8b9ac83eac295a0b602b22"
        if subprocess.run(["git", "merge-base", "--is-ancestor", initial_base, head]).returncode == 0:
            previous = initial_base
    title = f"WCX_Rep {version}-{count}" + (" 测试版" if channel == "repair" else " 正式版")
    label = "测试版（dev_repair，可能存在尚未验证的问题）" if channel == "repair" else "正式版（master）"
    changes = changelog(previous)
    artifacts = Path("artifacts")
    artifacts.mkdir(exist_ok=True)
    (artifacts / "update.json").write_text(json.dumps({
        "versionCode": count, "versionName": version, "commit": git("rev-parse", "--short", "HEAD"),
        "channel": channel, "tag": tag
    }, ensure_ascii=False, indent=2) + "\n")
    (artifacts / "CHANGELOG.md").write_text(changes)
    (artifacts / "RELEASE_NOTES.md").write_text(
        f"## {title}\n\n{label}\n\n提交：`{head}`\n\n"
        f"比较基线：`{previous or '无'}`\n\n{changes}\n"
        "### 下载\n- 在 Assets 中选择对应的 APK（standard / arm64-v8a）。\n"
        "- APK 使用仓库固定签名；update.json 为构建版本元数据。\n")
    with open(os.environ["GITHUB_OUTPUT"], "a") as output:
        output.write(f"tag={tag}\nname={title}\n")
    print(f"{tag}: base={previous or 'none'} commit={head}")


if __name__ == "__main__":
    main()
