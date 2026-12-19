---
name: test-driven-development
description: 测试策略与回归验证。每次代码修改后必须确定验证方式；涉及业务逻辑实现、修复后验证、发布前检查时使用。核心原则：编译成功不等于功能正常，必须有运行时证据。
---

# 测试驱动与回归验证

## 验证分层（每次修改选够够用的最低层）

1. **单元测试**：纯逻辑（解析、状态机、数据转换）用 JVM 单测，`python tools/run_tests.py --unit`。快、免费，优先覆盖。
2. **集成测试**：多组件协作（数据库 + 仓库 + 网络 mock）。
3. **设备测试**：UI、摄像头、音频、功耗相关必须在真机验证。步骤：
   - `python tools/build.py` 编译 → `python tools/deploy.py` 安装 → `python tools/launch.py` 启动
   - 用 `tools/screenshot.py` + `tools/collect_logs.py` 采集运行证据
   - 动画流畅度检查见 android-ui-review 技能，功耗检查见 android-power-optimization 技能

## 硬性规则

- 每次代码修改必须先明确"如何验证"，再动手改。说不清验证方式就不开工。
- 修复 bug 时：先写一个能复现 bug 的失败测试，修复后该测试必须通过（防止回归）。
- 编译成功 ≠ 功能正常。任何"已完成"声明必须附带运行证据（测试输出、截图、日志片段）。
- 未经过测试的功能必须在交付说明中标记 NOT TESTED，禁止虚报完成度。
- 不重复执行已通过且相关代码未变动的测试。

## 分层验证（本项目强制）

1. 本地：Gradle 编译通过 + 静态检查。
2. WSA 自动化：`python tools/run_tests.py --smoke --target wsa`（编译→安装→启动→双击→Mock 会话→日志断言→SQLite→资源释放）。
3. vivo 真机验收：同一 `--smoke --target vivo`，人工点安装授权。
- 断言优先用 logcat 关键字（`STATE LISTENING`/`STREAM`/`DB_MSG`/`AUDIO_RELEASED`）和 Debug 广播返回的 JSON，其次才看截图。
- 编译成功不等于功能正常；未在目标设备实测的条目必须写 NOT TESTED。
- 失败先看 `tools/output/raw/` 原始日志，再决定修改，禁止盲改。
