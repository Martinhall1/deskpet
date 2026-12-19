---
name: find-skills
description: 发现、评估和复用已有 Skills。遇到新技术领域或复杂流程时先检查本地技能库和 docs/TOOL_REGISTRY.md，再按需搜索成熟开源技能。安装前必须完成安全评估。
---

# 技能发现与评估

## 查找顺序

1. 本项目 `.trae/skills/` 和 TRAE 内置技能列表——先确认没有等效能力。
2. docs/TOOL_REGISTRY.md 中已记录的技能与脚本。
3. 仍无覆盖时，搜索成熟来源（已知高质量仓库）：
   - https://github.com/anthropics/skills （Apache 2.0，官方示例）
   - https://github.com/obra/superpowers （开发方法论技能集）
   - https://skills.sh / vercel-labs/skills 生态（MIT）
   - https://github.com/trae-community/trae-skills
4. 找到候选后不直接安装，先走评估。

## 评估清单（每项必须检查）

- **内容**：SKILL.md 指令是否与本项目冲突，是否包含危险操作。
- **许可证**：必须为 MIT / Apache-2.0 等允许使用的开源协议。
- **维护状态**：最近提交时间、open issue 数。
- **依赖**：是否需要额外下载二进制、调用付费服务、申请 API Key。
- **兼容性**：是否为标准 SKILL.md 格式（YAML frontmatter: name + description），TRAE 能否识别。

## 安装规则

- 优先复制精简改造成项目技能（放入 `.trae/skills/<name>/SKILL.md`），而不是全量引入。
- 来源不明的安装脚本一律不执行。
- 安装后验证 TRAE 能识别，并登记到 docs/TOOL_REGISTRY.md。
