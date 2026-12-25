# Phase 8 日常体验优化 TODO（2026-12-25）

基线：`c3db6e0`（小爱接入完成）。只做体验修复，不做大规模重构；真实测试数据按唯一 nonce / 精确 ID 清理。
最终验收：`tools/phase8/accept_p8.py` **11/11 PASS**；`tools/xiaoai/accept_xiaoai.py` **14/14 PASS**（本地结果 JSON 不入 Git）。

## P0-1 小爱网络与验证码
- [x] 根因：多个 XiaoGPT 实例同时轮询同一账号（`xiaogpt-s12a` 无有效 token，轮询报错触发 `_retry → login → OTP SMS`）；`MiAccount.login` 失败会删除 `.mi.token`；TTS Bridge 独立 `MiAccount` 在 token 失效时也会自动登录/删 token，且不重载主容器刷新后的 token。另确认账号设备仅 S12A/L15A/LX05，无 LX06。
- [x] 保留有效登录状态：`tools/xiaoai/xiaogpt_guard.py` 启动时停止/禁用旧实例（s12a、l15a-deepseek），仅保留 `xiaogpt-l15a`（duoduo.json）单实例。
- [x] TTS Bridge 改为只读复用 token（`ReadOnlyAccount` 禁止登录、`NoWriteStore` 禁止写/删 token），每请求重载 token，容器重启/worker 退出自动恢复；带 12s 超时。
- [x] 认证冷却：guard 跟踪日志，出现 Auth/OTP/Login failed 立即 `docker pause` 进入冷却；检测到 `.mi.token` 更新后自动恢复，避免重复验证码。
- [x] 真实链路验证：`probe_xiaomi.py` 确认 device_list 与 conversation 轮询 HTTP 200；容器启动日志确认“用 朵朵 开头来提问”；XiaoGPT 真实流式请求 1.4~2.0s；手机工具/记忆/任务与 TTS 播报均通过。

## P0-2 对话上下文连续性
- [x] 根因：① `owner_pending=1` 待归属记忆（“女朋友叫蓝英晓”）在身份已确认时被 `ownerClause` 隐藏；② 真机语音转录绝大多数 `speaker=''`，已确认身份时历史/未整理消息被过滤掉；③ 历史块仅 ~500 字符/8 条且易被旁聊挤掉；④ 异步上下文刷新未绑定身份且可能旧结果覆盖新轮次。
- [x] 修复：已知身份可读家庭共享/待归属记忆（memory/profile）；历史与 PendingRecall 在已确认身份时包含本人 + 未归属消息；历史块预算提升到 ~850 字符/最多 16 条且最新一条回答优先；预算 2000~2200；未整理消息独立预留预算（最多 8 条）。
- [x] 跨终端：短期会话仍按 `term:<id>` 独立；仅在用户明确提到跨终端话题（小爱/手机/我们家…安排/之前说）且关键词有重叠时注入相关线索；普通追问不串话。
- [x] 记忆整理：小爱文本消息累计 4 条触发 `MemoryConsolidator`（仅 `real` 数据；auto_test/debug/mock 不写真实长期记忆）；即时未整理消息重连后可回忆。
- [x] 异步刷新：绑定本轮身份作用域 + 序号防旧检索覆盖；`MemoryRecall` 事件记录实际召回 ID。

## P0-3 回答智力
- [x] 新增 `deep_think` 工具：复杂分析/规划/比较/长上下文时调用现有 LlmGateway `qwen-plus` 辅助，350 字以内，再由 Realtime 口语表达；同题对比记录样本/延迟/费用。
- [x] 对比结果：3 道生活规划/比较/解释题，qwen-flash 代理平均 ~4.1s / ¥0.0006；qwen-plus 平均 ~10.2s / ¥0.0011；deep_think ~6.0~7.4s / 343 字。qwen-plus 结构更完整、更会结合用户偏好，但慢约 2.3 倍；默认继续低延迟 Realtime + 复杂问题按需 deep_think。

## P1-4 记忆准确性
- [x] 云端契约补充长期偏好 vs 单次需求/临时决定/假设/推测、只更新实际改变字段、未否定条件保留、完成/取消停止跟进。
- [x] Writer 结构保护：计划/事实类 SUPERSEDE/UPDATE 不得覆盖旧 PREFERENCE（改为新增并保留旧偏好）；合成决策验证 `preference_preserved` 通过。

## P1-5 跨终端问题
- [x] 偏好工具改用 `MemoryScopeContext.currentOwner`（线程/终端身份），不读手机全局身份。
- [x] `latest` 任务按终端/会话作用域解析，跨终端需先 list_tasks 用明确 task_id。
- [x] 小爱异步联网查询结果路由回小爱（TTS 播报 + 写入终端对话；桥不可用则下次带回），不触发手机播报（仅 `origin!="voice"` 走终端通道）。
- [x] 工具级幂等 + 请求级去重；模型口头答应但漏调 `create_task` / `search_information` 时做一次纠正重试（仍由模型实际调工具）。
- [x] 验收脚本改为唯一 nonce / 精确 task_id / memory_id 清理；不再按关键词删除真实提醒/记忆。
- [x] 小爱单实例 + guard + bridge 自动恢复。

## P1-6 采集
- [x] Capture 补充：`recalled_memory_ids`、`context_hash`、身份结果、重复提问/纠偏反馈信号、终端 `terminal_turn`/`terminal_async_result`、`memory_recall`；终端请求支持 `X-Data-Class` 区分 real/auto_test/debug。

## 验收 A-I（tools/phase8/accept_p8.py，11/11 PASS）
- A 连续追问（香港→澳门→比较→第二个地方一天）PASS
- B 跨会话/重启接续（西湖800/西溪1200，重启后答 1200）PASS
- C 条件继承（自然景观/不冷/预算两千）PASS
- D 即时记忆（钥匙位置，未整理阈值 + 重启）PASS
- E 人物关系（女朋友→结婚→老婆）PASS
- F 跨终端（家庭安排、小爱提醒+手机修改、小爱联网搜索由小爱回答）PASS
- G 模型智力对比（样本/延迟/费用/deep_think）PASS
- H 小爱稳定性（单实例/桥健康/轮询200/token未改写/无认证失败）PASS
- I 记忆准确性结构保护 PASS

## Phase 8 Code Review 收尾（2026-12-25）
- [x] 验收隔离：`accept_xiaoai.py` 改用独立终端 `accept-xiaomi` + 独立 Token（含 XiaoGPT 真实请求覆盖 api_key），不再写入/清理正式终端 `xiaomi-lx06`；结束后移除测试 Token。
- [x] 提醒清理：两套脚本均同时核对本次唯一 nonce 与记录的 `task_id`，仅取消仍满足两者的任务；记忆清理按精确 `memory_id`（trace 返回 / nonce 检索校验）。
- [x] 待归属记忆标记：`Memory`/`ProfileFact` 增加 `ownerPending`；`ContextBuilder` 将家庭共享/已确认内容与“待归属线索（归属未知）”分块，待归属不得当作当前成员个人事实；家庭共享与待归属语义分离。验证：待归属记忆内容只在 pending 块命中（`expect_in_shared=false`、`expect_in_pending=true`、`unknown_owner_lines=12`）。
- [x] 身份声明优先级：`resolveOwner` 当前消息的明确声明优先于 30 分钟历史缓存/默认身份；验证 `owner_male → owner_female → owner_male` 连续切换即时生效；小爱未声明时继续共享 `owner=""`。
- [x] 联网验收假阳性：F3 必须 `job.state=DONE`、`sources>=1`、`summary_len>=10`、无错误且终端收到 `查到啦...` 有效结果，失败 job 不得 PASS；TTS `ACCEPTED` 与播放完成（`unknown_unverified`）分字段统计。回归：DONE/sources=5/summary_len=124/手机未播放。
- [x] 守卫状态一致性：`xiaogpt_guard.py` 增加状态文件与 token 指纹，重启后恢复暂停/检测 token 更新自动恢复/外部恢复清理陈旧状态；移除崩溃自动重启容器（不主动触发登录/验证码）；离线自测 5 场景 PASS；fnOS 重启后单实例运行、无认证失败、桥 ready、token 未改写。
- [x] 回归：`accept_xiaoai.py` 14/14 PASS，正式终端 `xiaomi-lx06` 历史保持为空；测试 Token/任务/记忆已清理。未重复运行付费模型评测。

## 仍需真人/真实设备验证
- 对真实音箱说“小爱同学，朵朵……”的完整语音入口、打断与真实听感（本机 logcat 为空，smoke 双击手势项仍失败；Mock 语音事件链 PASS）。
- 账号实际设备型号（无 LX06，只有 S12A/L15A/LX05）确认；当前 XiaoGPT 单实例与 TTS 桥使用 L15A。
- 真实长期记忆云端整理的语义质量（本次验证了结构保护与契约更新；样例偏好/单次决定仍需持续用真实对话观察）。
