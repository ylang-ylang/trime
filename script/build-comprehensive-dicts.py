#!/usr/bin/env python3
"""
Reproducible builder for comprehensive offline English & Zh-En dictionaries
for Rime (Linux fcitx5-rime + Android Trime).

Outputs into --out-dir:
  1. en_ext_ylang.dict.yaml  - Rime native English completion extension (complements untouched dicts/en.dict.yaml)
  2. en_full.tsv             - UTF-8 byte-sorted disk binary-search En->Zh + Phonetic index (~765k+ words)
  3. en_expand_full.tsv      - UTF-8 byte-sorted disk binary-search En expansion index (~150k+ words)
  4. zh_en_full.tsv          - UTF-8 byte-sorted disk binary-search Zh->En index (~200k+ keys)
  5. en_fuzzy_vocab.txt      - Compact high-frequency English vocab + rank tier (~50k words, lazy RAM for <3ms fuzzy)
  6. build-manifest.json     - Exact stats, sizes, histograms, and SHA-256 digests
"""

from __future__ import annotations

import argparse
import csv
import gzip
import hashlib
import json
import os
import re
import struct
import sys
import time
from collections import defaultdict
from pathlib import Path

# =============================================================================
# Curated Modern IT / Linux / AI / Engineering Vocabulary & Gloss Overrides
# (Maintained here in the reproducible build script — NEVER hardcoded in Lua!)
# Note: "preboot" is intentionally excluded so E2E tests have a real unlisted compound.
# =============================================================================
CURATED_TECH_ENTRIES: list[tuple[str, int, str, list[tuple[str, str]]]] = [
    # (word, rime_weight, phonetic, [(label, meaning), ...])
    ("repo", 3500, "'ri:pəu", [("计.", "代码仓库/软件源"), ("n.", "回购协议")]),
    ("repos", 1800, "'ri:pəuz", [("计.", "代码仓库(复数)/软件源")]),
    ("onboarding", 3200, "'ɔnbɔ:diŋ", [("n.", "入职引导/上手流程/新人接入")]),
    ("offboarding", 1500, "'ɔfbɔ:diŋ", [("n.", "离职交接/下线退出流程")]),
    ("onboot", 4500, "'ɔnbu:t", [("计.", "开机启动/引导时执行")]),
    ("on-boot", 900, "'ɔnbu:t", [("计.", "开机启动/引导时执行")]),
    ("ops", 2800, "ɔps", [("计.", "运维/操作"), ("abbr.", "运营/操作(operations)")]),
    ("devops", 2400, "'devɔps", [("计.", "开发运维一体化")]),
    ("mlops", 1800, "", [("计.", "机器学习运维")]),
    ("lxc", 2200, "", [("计.", "Linux 容器(Linux Containers)")]),
    ("backport", 2400, "'bækpɔ:t", [("计.", "反向移植/向旧版合入补丁")]),
    ("backported", 1400, "", [("计.", "已反向移植(过去式)")]),
    ("backporting", 1400, "", [("计.", "反向移植(进行时)")]),
    ("backports", 1400, "", [("计.", "反向移植补丁/向后移植源")]),
    ("rerank", 2400, "ri:'ræŋk", [("计.", "重排/二次排序")]),
    ("reranker", 2000, "ri:'ræŋkə", [("计.", "重排器/二次排序模型")]),
    ("reranking", 1800, "", [("计.", "重排序/候选重排")]),
    ("reranked", 1200, "", [("计.", "已重排(过去式)")]),
    ("unfollow", 2400, "ʌn'fɔləu", [("v.", "取消关注/退订")]),
    ("unfollowed", 1400, "", [("v.", "取消关注(过去式)")]),
    ("unfollowing", 1400, "", [("v.", "取消关注(进行时)")]),
    ("unfollows", 1200, "", [("v.", "取消关注(三单)")]),
    ("subagent", 2400, "", [("计.", "子智能体/子代理")]),
    ("subagents", 1600, "", [("计.", "子智能体(复数)")]),
    ("worktree", 2400, "'wə:ktri:", [("计.", "Git 工作树/并行工作目录")]),
    ("worktrees", 1600, "", [("计.", "Git 工作树(复数)")]),
    ("webhook", 2400, "'webhuk", [("计.", "网络钩子/事件回调通知")]),
    ("webhooks", 1600, "", [("计.", "网络钩子(复数)")]),
    ("systemd", 2600, "'sistəmdi:", [("计.", "系统守护进程"), ("计.", "Linux 系统服务管理器")]),
    ("systemctl", 2200, "", [("计.", "systemd 服务控制命令")]),
    ("journalctl", 1800, "", [("计.", "systemd 日志查询命令")]),
    ("kubectl", 2400, "", [("计.", "Kubernetes 命令行工具")]),
    ("kubernetes", 2400, "", [("计.", "K8s 容器编排系统")]),
    ("preedit", 2200, "", [("计.", "预编辑区/输入法组词串")]),
    ("tailscale", 2400, "", [("计.", "基于 WireGuard 的组网工具")]),
    ("syncthing", 2400, "", [("计.", "去中心化文件同步工具")]),
    ("fcitx", 2400, "", [("计.", "小企鹅输入法框架")]),
    ("fcitx5", 2400, "", [("计.", "小企鹅输入法第五代框架")]),
    ("librime", 2200, "", [("计.", "中州韵输入法核心引擎库")]),
    ("trime", 2200, "", [("计.", "同文输入法(Android Rime)")]),
    ("wanxiang", 2000, "", [("计.", "万象拼音输入方案")]),
    ("shuangpin", 1800, "", [("计.", "双拼输入法")]),
    ("xiaohe", 1800, "", [("计.", "小鹤双拼方案")]),
    ("donut", 2200, "'dəunʌt", [("n.", "甜甜圈/环形甜点")]),
    ("donuts", 1600, "'dəunʌts", [("n.", "甜甜圈(复数)")]),
    ("rebase", 2600, "ri:'beis", [("计.", "变基/重放提交历史")]),
    ("rebased", 1600, "", [("计.", "已变基(过去式)")]),
    ("rebasing", 1600, "", [("计.", "变基操作(进行时)")]),
    ("rebases", 1200, "", [("计.", "变基(三单)")]),
    ("monorepo", 2200, "", [("计.", "单一代码库/大仓架构")]),
    ("podman", 2200, "", [("计.", "无守护进程容器引擎")]),
    ("dockerfile", 2200, "", [("计.", "Docker 镜像构建文件")]),
    ("wireguard", 2200, "", [("计.", "现代轻量级内核 VPN 协议")]),
    ("swaymsg", 2000, "", [("计.", "Sway 窗口管理器控制命令")]),
    ("wayland", 2200, "", [("计.", "Linux 现代显示服务器协议")]),
    ("xwayland", 2000, "", [("计.", "Wayland 下的 X11 兼容层")]),
    ("luajit", 2200, "", [("计.", "Lua 即时编译器引擎")]),
    ("litellm", 2000, "", [("计.", "统一大模型 API 代理层")]),
    ("vllm", 2200, "", [("计.", "高吞吐大模型推理引擎")]),
    ("pytorch", 2400, "", [("计.", "PyTorch 深度学习框架")]),
    ("ollama", 2200, "", [("计.", "本地大模型运行工具")]),
    ("deepseek", 2200, "", [("计.", "深度求索大语言模型")]),
    ("anthropic", 2000, "", [("计.", "Anthropic 人工智能公司")]),
    ("openai", 2400, "", [("计.", "OpenAI 人工智能研究机构")]),
    ("claude", 2200, "", [("计.", "Claude 大语言模型")]),
    ("gemini", 2200, "'dʒeminai", [("计.", "Gemini 大语言模型"), ("n.", "双子座")]),
    ("qwen", 2000, "", [("计.", "通义千问大语言模型")]),
    ("hotfix", 2200, "'hɔtfiks", [("计.", "热修复/紧急线上补丁")]),
    ("hotfixes", 1400, "", [("计.", "热修复补丁(复数)")]),
    ("rollout", 2200, "'rəulaut", [("计.", "灰度发布/逐步上线"), ("n.", "推出/部署")]),
    ("rollback", 2400, "'rəulbæk", [("计.", "回滚/版本回退")]),
    ("failover", 2200, "'feiləuvə", [("计.", "故障转移/容灾切换")]),
    ("autoscale", 1800, "", [("计.", "自动扩缩容")]),
    ("autoscaling", 1800, "", [("计.", "自动弹性伸缩")]),
    ("autostart", 2200, "", [("计.", "开机自启/自动启动")]),
    ("idempotent", 2000, "", [("计.", "幂等的/重复执行结果一致")]),
    ("idempotency", 1800, "", [("计.", "幂等性")]),
    ("observability", 2000, "", [("计.", "可观测性")]),
    ("telemetry", 2000, "ti'lemitri", [("计.", "遥测数据/运行监控")]),
    ("runbook", 2000, "", [("计.", "运维操作手册/应急预案")]),
    ("playbook", 2000, "", [("计.", "自动化剧本/操作指南")]),
    ("postmortem", 2000, "", [("计.", "故障复盘报告"), ("n.", "事后分析")]),
    ("triage", 2000, "'tri:ɑ:ʒ", [("计.", "问题分诊/缺陷分级排查")]),
    ("oncall", 2000, "", [("计.", "值班响应/待命支持")]),
    ("changelog", 2200, "", [("计.", "变更日志/版本更新记录")]),
    ("semver", 1800, "", [("计.", "语义化版本号")]),
    ("lockfile", 2000, "", [("计.", "依赖锁定文件")]),
    ("symlink", 2200, "'simliŋk", [("计.", "符号链接/软链接")]),
    ("symlinks", 1400, "", [("计.", "符号链接(复数)")]),
    ("hardlink", 1800, "", [("计.", "硬链接")]),
    ("tmpfs", 2000, "", [("计.", "基于内存的临时文件系统")]),
    ("btrfs", 2000, "", [("计.", "B树写时复制文件系统")]),
    ("nvme", 2200, "", [("计.", "高速非易失性内存固态硬盘接口")]),
    ("cgroup", 2200, "", [("计.", "Linux 控制组/资源隔离机制")]),
    ("cgroups", 1800, "", [("计.", "Linux 控制组(复数)")]),
    ("ebpf", 2000, "", [("计.", "Linux 内核扩展字节码沙箱")]),
    ("mmap", 2200, "", [("计.", "内存映射文件 I/O")]),
    ("userdb", 2000, "", [("计.", "Rime 用户词频数据库")]),
    ("opencc", 2000, "", [("计.", "开放中文繁简转换库")]),
    ("codebase", 2400, "'kəudbeis", [("计.", "代码库/源码工程")]),
    ("workstream", 1800, "", [("n.", "工作流/并行任务线")]),
    ("agentic", 2000, "", [("计.", "智能体驱动的/自主代理式的")]),
    ("toolcall", 1600, "", [("计.", "工具调用")]),
    ("backpressure", 1800, "", [("计.", "背压/流量反压控制")]),
    ("debounce", 2000, "", [("计.", "防抖/输入去抖动")]),
    ("upsert", 2000, "", [("计.", "插入或更新(update+insert)")]),
    ("sharding", 2000, "", [("计.", "分片/数据库水平切分")]),
    ("coldstart", 1800, "", [("计.", "冷启动")]),
    ("warmstart", 1600, "", [("计.", "热启动")]),
    ("linter", 2000, "", [("计.", "静态代码检查工具")]),
    ("linting", 1800, "", [("计.", "静态代码风格检查")]),
    ("typecheck", 1800, "", [("计.", "静态类型检查")]),
    ("walkthrough", 2000, "'wɔ:kθru:", [("n.", "逐步演示/代码走查")]),
    ("jsonl", 2000, "", [("计.", "按行分隔的 JSON 格式")]),
    ("protobuf", 2000, "", [("计.", "Protocol Buffers 序列化协议")]),
    ("grpc", 2200, "", [("计.", "高性能 RPC 通信框架")]),
    ("graphql", 2000, "", [("计.", "图查询 API 语言")]),
    ("oauth", 2200, "", [("计.", "开放授权认证协议")]),
    ("oidc", 1800, "", [("计.", "OpenID Connect 身份层协议")]),
    ("pkce", 1800, "", [("计.", "OAuth 授权码防拦截扩展")]),
    ("mtls", 1800, "", [("计.", "双向 TLS 证书认证")]),
    ("rbac", 2000, "", [("计.", "基于角色的访问控制")]),
    ("ssot", 2000, "", [("计.", "单一事实来源")]),
    ("sre", 2000, "", [("计.", "站点可靠性工程")]),
    ("slo", 1800, "", [("计.", "服务等级目标")]),
    ("sla", 2000, "", [("计.", "服务等级协议")]),
    ("okr", 2000, "", [("n.", "目标与关键结果")]),
    ("rfc", 2000, "", [("计.", "技术规范草案/征求意见稿")]),
    ("poc", 2000, "", [("计.", "概念验证")]),
    ("mvp", 2000, "", [("n.", "最小可行产品/最有价值球员")]),
    ("e2e", 2200, "", [("计.", "端到端测试")]),
    ("mcp", 2200, "", [("计.", "模型上下文协议")]),
    ("rag", 2000, "ræg", [("计.", "检索增强生成"), ("n.", "抹布/破布")]),
    ("lora", 2000, "", [("计.", "低秩微调适配器")]),
    ("qlora", 1600, "", [("计.", "量化低秩微调")]),
    ("rlhf", 1800, "", [("计.", "基于人类反馈的强化学习")]),
    ("gguf", 1800, "", [("计.", "llama.cpp 量化模型格式")]),
    ("safetensors", 1800, "", [("计.", "安全张量权重文件格式")]),
    ("kvcache", 1800, "", [("计.", "注意力键值缓存")]),
    ("prefill", 1800, "", [("计.", "大模型提示词预填充阶段")]),
    ("tokenizer", 2200, "", [("计.", "分词器/词元化器")]),
    ("embeddings", 2000, "", [("计.", "向量嵌入表示(复数)")]),
    ("quantization", 2000, "", [("计.", "模型量化/数值离散化")]),
    ("checkpointing", 1800, "", [("计.", "检查点保存/梯度重计算")]),
    ("tmux", 2200, "", [("计.", "终端复用器")]),
    ("neovim", 2200, "", [("计.", "现代可扩展 Vim 编辑器")]),
    ("nvim", 2200, "", [("计.", "Neovim 编辑器命令")]),
    ("ripgrep", 2000, "", [("计.", "高速正则代码搜索工具")]),
    ("rsync", 2200, "", [("计.", "增量文件同步工具")]),
    ("rclone", 2200, "", [("计.", "云存储命令行同步工具")]),
    ("proxmox", 2000, "", [("计.", "开源虚拟化管理平台(PVE)")]),
    ("truenas", 2000, "", [("计.", "开源网络附加存储系统")]),
    ("openwrt", 2000, "", [("计.", "开源嵌入式路由器系统")]),
    ("cloudflare", 2200, "", [("计.", "Cloudflare CDN 与安全网络")]),
    ("github", 2600, "", [("计.", "GitHub 代码托管平台")]),
    ("gitlab", 2200, "", [("计.", "GitLab 代码托管与 CI 平台")]),
    ("rustup", 1800, "", [("计.", "Rust 工具链管理器")]),
    ("clippy", 1800, "", [("计.", "Rust 代码规范检查工具")]),
    ("tokio", 1800, "", [("计.", "Rust 异步运行时")]),
    ("serde", 1800, "", [("计.", "Rust 序列化框架")]),
    ("wasm", 2000, "", [("计.", "WebAssembly 字节码格式")]),
    ("pnpm", 2000, "", [("计.", "高效磁盘共享 Node 包管理器")]),
    ("vite", 2000, "", [("计.", "现代前端构建工具")]),
    ("nextjs", 2000, "", [("计.", "React 全栈框架")]),
    ("typescript", 2400, "", [("计.", "带静态类型的 JavaScript 超集")]),
    ("tailwind", 2000, "", [("计.", "原子化 CSS 框架"), ("n.", "顺风")]),
    ("playwright", 2000, "", [("计.", "自动化浏览器测试框架"), ("n.", "剧作家")]),
    ("pytest", 2200, "", [("计.", "Python 测试框架")]),
    ("mypy", 2000, "", [("计.", "Python 静态类型检查器")]),
    ("ruff", 2000, "", [("计.", "高速 Python 检查与格式化工具")]),
    ("eslint", 2000, "", [("计.", "JavaScript 静态代码检查工具")]),
    ("clangd", 2000, "", [("计.", "LLVM C/C++ 语言服务器")]),
    ("cmake", 2400, "", [("计.", "跨平台 C/C++ 构建系统")]),
    ("meson", 1800, "", [("计.", "现代高速构建系统"), ("n.", "介子")]),
    ("bazel", 2000, "", [("计.", "Google 多语言增量构建工具")]),
    ("nixos", 2000, "", [("计.", "声明式可复现 Linux 发行版")]),
    ("homebrew", 2000, "", [("计.", "macOS/Linux 软件包管理器")]),
    ("pacman", 2000, "", [("计.", "Arch/Manjaro 软件包管理器")]),
    ("flatpak", 1800, "", [("计.", "Linux 沙箱应用分发格式")]),
    ("appimage", 1800, "", [("计.", "Linux 单文件便携应用格式")]),
    ("scrcpy", 2000, "", [("计.", "Android 投屏控制工具")]),
    ("logcat", 2000, "", [("计.", "Android 系统日志查看工具")]),
    ("termux", 2000, "", [("计.", "Android 终端模拟与 Linux 环境")]),
    ("leveldb", 2000, "", [("计.", "轻量级键值存储引擎")]),
    ("sqlite", 2400, "", [("计.", "嵌入式关系型数据库")]),
    ("postgres", 2400, "", [("计.", "PostgreSQL 关系型数据库")]),
    ("postgresql", 2200, "", [("计.", "开源对象关系型数据库")]),
    ("redis", 2400, "", [("计.", "高性能内存键值数据库")]),
    ("duckdb", 2000, "", [("计.", "嵌入式列式分析数据库")]),
    ("clickhouse", 2000, "", [("计.", "高性能列式联机分析数据库")]),
    ("kafka", 2200, "", [("计.", "分布式事件流消息队列")]),
    ("minio", 2000, "", [("计.", "S3 兼容对象存储服务")]),
    ("ceph", 2000, "", [("计.", "分布式统一存储系统")]),
    ("etcd", 2200, "", [("计.", "分布式一致键值存储")]),
    ("caddy", 2000, "", [("计.", "自动 HTTPS 现代 Web 服务器")]),
    ("nginx", 2400, "", [("计.", "高性能 HTTP 与反向代理服务器")]),
    ("haproxy", 2000, "", [("计.", "高可用负载均衡器")]),
    ("traefik", 1800, "", [("计.", "云原生边缘反向代理")]),
    ("fastapi", 2200, "", [("计.", "现代高性能 Python Web 框架")]),
    ("uvicorn", 2000, "", [("计.", "Python ASGI 服务器")]),
    ("pydantic", 2000, "", [("计.", "Python 数据校验库")]),
    ("sqlalchemy", 2000, "", [("计.", "Python SQL 工具包与 ORM")]),
    ("slurm", 2000, "", [("计.", "高性能计算集群作业调度器")]),
    ("devcontainer", 1800, "", [("计.", "标准化开发容器配置")]),
    ("dotfiles", 2000, "", [("计.", "个人系统与工具配置文件集")]),
    ("alacritty", 1800, "", [("计.", "GPU 加速终端模拟器")]),
    ("wezterm", 1800, "", [("计.", "跨平台 GPU 加速终端")]),
    ("ghostty", 1800, "", [("计.", "原生高性能终端模拟器")]),
    ("zsh", 2200, "", [("计.", "Z Shell 交互式命令行")]),
    ("direnv", 2000, "", [("计.", "按目录自动加载环境变量工具")]),
    ("zoxide", 1800, "", [("计.", "智能目录快速跳转工具")]),
    ("lazygit", 1800, "", [("计.", "终端交互式 Git 界面")]),
    ("btop", 2000, "", [("计.", "终端系统资源监视器")]),
    ("htop", 2200, "", [("计.", "交互式进程监视器")]),
    ("nvtop", 2000, "", [("计.", "GPU 资源实时监视器")]),
    ("strace", 2000, "", [("计.", "Linux 系统调用跟踪工具")]),
    ("valgrind", 2000, "", [("计.", "内存泄漏与性能分析工具")]),
    ("ccache", 2000, "", [("计.", "C/C++ 编译结果缓存器")]),
    ("golang", 2200, "", [("计.", "Go 编程语言")]),
    ("nuxt", 1800, "", [("计.", "Vue 全栈应用框架")]),
    ("svelte", 1800, "", [("计.", "编译型前端组件框架")]),
    ("supabase", 2000, "", [("计.", "开源后端即服务平台")]),
    ("vercel", 2000, "", [("计.", "前端云部署平台")]),
    ("obsidian", 2000, "", [("计.", "本地双向链接笔记软件"), ("n.", "黑曜石")]),
    ("dendron", 1800, "", [("计.", "层级化个人知识库工具")]),
    ("feishu", 2000, "", [("n.", "飞书协同办公平台")]),
    ("lark", 2000, "lɑ:k", [("n.", "飞书国际版/云雀/百灵鸟")]),
    ("jupyter", 2200, "", [("计.", "交互式计算笔记本环境")]),
    ("polars", 2000, "", [("计.", "Rust 编写的高速 DataFrame 库")]),
    ("numpy", 2400, "", [("计.", "Python 科学计算数组库")]),
    ("scipy", 2200, "", [("计.", "Python 科学计算算法库")]),
    ("opencv", 2200, "", [("计.", "开源计算机视觉库")]),
    ("ffmpeg", 2400, "", [("计.", "跨平台音视频处理工具集")]),
    ("mujoco", 2000, "", [("计.", "机器人物理仿真引擎")]),
    ("urdf", 1800, "", [("计.", "统一机器人描述格式")]),
    ("kinematics", 1800, "", [("n.", "运动学")]),
    ("pointcloud", 1800, "", [("计.", "三维点云数据")]),
    ("splatting", 1800, "", [("计.", "高斯溅射渲染(3DGS)")]),
    ("reflog", 2000, "", [("计.", "Git 引用变更历史日志")]),
    ("submodule", 2200, "", [("计.", "Git 子模块")]),
    ("submodules", 1600, "", [("计.", "Git 子模块(复数)")]),
    ("precommit", 1800, "", [("计.", "Git 提交前自动检查钩子")]),
    ("sha256", 2200, "", [("计.", "SHA-256 密码学哈希算法")]),
    ("ed25519", 2000, "", [("计.", "现代椭圆曲线数字签名算法")]),
    ("passkey", 2000, "", [("计.", "无密码通行密钥")]),
    ("passkeys", 1600, "", [("计.", "通行密钥(复数)")]),
    ("bitwarden", 2000, "", [("计.", "开源密码管理器")]),
    ("vaultwarden", 1800, "", [("计.", "轻量级 Bitwarden 自托管服务端")]),
    ("headscale", 1800, "", [("计.", "开源自托管 Tailscale 控制面")]),
    ("nftables", 2000, "", [("计.", "Linux 现代包过滤防火墙框架")]),
    ("iptables", 2200, "", [("计.", "Linux 防火墙规则工具")]),
    ("pipewire", 2000, "", [("计.", "Linux 现代音视频多媒体服务")]),
    ("waybar", 1800, "", [("计.", "Wayland 状态栏工具")]),
    ("fuzzel", 1800, "", [("计.", "Wayland 轻量应用启动器")]),
    ("grim", 1800, "grim", [("a.", "严峻的/冷酷的"), ("计.", "Wayland 截图工具")]),
    ("slurp", 1800, "slə:p", [("v.", "大声啜饮"), ("计.", "Wayland 区域选区工具")]),
    ("wl-copy", 1800, "", [("计.", "Wayland 剪贴板写入命令")]),
    ("wl-paste", 1800, "", [("计.", "Wayland 剪贴板读取命令")]),
    ("autossh", 1800, "", [("计.", "自动重连 SSH 隧道工具")]),
    ("mosh", 1800, "", [("计.", "抗断网移动终端 SSH 工具")]),
    ("unmount", 2000, "ʌn'maunt", [("计.", "卸载文件系统/取消挂载")]),
    ("remount", 1800, "", [("计.", "重新挂载文件系统")]),
    ("fastboot", 2000, "", [("计.", "Android 引导刷机模式")]),
    ("dualboot", 1800, "", [("计.", "双系统引导启动")]),
    ("netboot", 1800, "", [("计.", "网络引导启动")]),
    ("initramfs", 2000, "", [("计.", "Linux 启动初始内存文件系统")]),
    ("dmesg", 2200, "", [("计.", "Linux 内核启动与环形日志命令")]),
    ("sysctl", 2200, "", [("计.", "Linux 运行时内核参数配置命令")]),
    ("overlayfs", 2000, "", [("计.", "Linux 联合挂载覆盖文件系统")]),
    ("virtio", 2000, "", [("计.", "KVM 半虚拟化高性能设备接口")]),
    ("hugepages", 1800, "", [("计.", "Linux 大页内存机制")]),
    ("zram", 1800, "", [("计.", "Linux 压缩内存交换块设备")]),
    ("rdma", 2000, "", [("计.", "远程直接内存访问技术")]),
    ("nccl", 2000, "", [("计.", "NVIDIA 多 GPU 集合通信库")]),
    ("nvlink", 2000, "", [("计.", "NVIDIA 高速 GPU 互联总线")]),
    ("repro", 2200, "", [("计.", "最小复现步骤/问题复现")]),
    ("flaky", 2000, "'fleiki", [("计.", "不稳定/偶发失败的(测试)"), ("a.", "片状的/古怪的")]),
    ("bisect", 2000, "bai'sekt", [("计.", "二分排查故障提交"), ("v.", "平分/二分")]),
    ("standup", 2000, "'stændʌp", [("n.", "站会/每日进度同步会")]),
    ("roadmap", 2400, "'rəudmæp", [("n.", "路线图/规划图")]),
    ("worklog", 1800, "", [("n.", "工作日志")]),
    ("livestream", 1800, "", [("n.", "实时视频直播")]),
    ("paywall", 1800, "", [("n.", "付费墙")]),
    ("freemium", 1800, "", [("n.", "免费增值模式")]),
    ("saas", 2200, "", [("计.", "软件即服务")]),
    ("paas", 1800, "", [("计.", "平台即服务")]),
    ("iaas", 1800, "", [("计.", "基础设施即服务")]),
    ("onprem", 1800, "", [("计.", "本地私有化部署")]),
    ("baremetal", 1800, "", [("计.", "裸金属物理服务器")]),
    ("multitenant", 1800, "", [("计.", "多租户架构")]),
    ("lockfree", 1800, "", [("计.", "无锁并发编程")]),
    ("zerocopy", 1800, "", [("计.", "零拷贝数据传输")]),
    ("codegen", 2000, "", [("计.", "自动代码生成")]),
    ("regalloc", 1500, "", [("计.", "编译器寄存器分配")]),
    ("bitmask", 2000, "", [("计.", "位掩码")]),
    ("endianness", 1800, "", [("计.", "字节序(大端/小端)")]),
    ("codepoint", 2000, "", [("计.", "Unicode 码位")]),
    ("grapheme", 1800, "", [("计.", "字素/用户感知字符单元")]),
    ("regex", 2400, "'redʒeks", [("计.", "正则表达式")]),
    ("regexp", 2000, "", [("计.", "正则表达式")]),
]

# Also override high-priority modern meanings on existing core words (without touching en.dict.yaml)
CURATED_TRANS_ONLY_OVERRIDES: dict[str, tuple[str, list[tuple[str, str]]]] = {
    "patch": ("pætʃ", [("计.", "补丁/修补"), ("n.", "补丁/碎片/斑块"), ("v.", "修补/打补丁")]),
    "key": ("ki:", [("n.", "钥匙/键/关键"), ("计.", "键/密钥/主键"), ("a.", "关键的/主要的")]),
    "pod": ("pɒd", [("计.", "容器组/豆荚"), ("n.", "豆荚/舱体/外壳")]),
    "deploy": ("di'plɒi", [("计.", "部署/发布上线"), ("v.", "部署/展开/配置")]),
    "latency": ("'leitnsi", [("计.", "延迟/传输时延"), ("n.", "潜伏期/潜在")]),
    "fault tolerance": ("", [("计.", "容错/故障容忍")]),
    "default": ("di'fɒ:lt", [("计.", "默认/默认值/缺省"), ("n.", "违约/缺席"), ("v.", "默认/拖欠")]),
    "official": ("ə'fiʃəl", [("a.", "官方的/正式的/公务的"), ("n.", "官员/公务员")]),
    "computer": ("kəm'pju:tə", [("n.", "电脑/计算机")]),
    "function": ("'fʌŋkʃən", [("n.", "功能/函数/职责"), ("v.", "运行/起作用")]),
    "close": ("kləuz", [("v.", "关闭/结束"), ("a.", "接近的/亲密的/严密的"), ("n.", "结束/结尾")]),
    "boot": ("bu:t", [("计.", "启动/引导系统"), ("n.", "靴子/行李箱"), ("v.", "引导/踢")]),
    "onboard": ("'ɒnbɔ:d", [("计.", "板载的/内置的"), ("v.", "引导新人上手/接入"), ("adv.", "在船上/在机上")]),
    "container": ("kən'teinə", [("计.", "容器(Docker/K8s)"), ("n.", "容器/集装箱")]),
    "daemon": ("'di:mən", [("计.", "守护进程/后台服务进程"), ("n.", "精灵/守护神")]),
    "cache": ("kæʃ", [("计.", "缓存/高速缓冲存储器"), ("v.", "缓存/贮藏")]),
    "proxy": ("'prɒksi", [("计.", "代理服务器/代理"), ("n.", "代理人/委托书")]),
    "token": ("'təukən", [("计.", "令牌/词元/凭证"), ("n.", "象征/代币/记号")]),
    "branch": ("brɑ:ntʃ", [("计.", "代码分支"), ("n.", "树枝/分支/分部"), ("v.", "分叉/分支")]),
    "merge": ("mə:dʒ", [("计.", "合并分支/归并"), ("v.", "合并/融合")]),
    "commit": ("kə'mit", [("计.", "提交代码/上屏确认"), ("v.", "提交/承诺/犯(错)")]),
    "fork": ("fɔ:k", [("计.", "派生仓库/创建子进程"), ("n.", "叉子/分叉")]),
    "hook": ("huk", [("计.", "钩子/回调拦截点"), ("n.", "挂钩"), ("v.", "钩住")]),
    "diff": ("dif", [("计.", "差异对比/补丁差异"), ("v.", "比较文件差异")]),
    "kernel": ("'kə:nl", [("计.", "操作系统内核/卷积核"), ("n.", "核心/果仁")]),
    "socket": ("'sɒkit", [("计.", "套接字/网络通信端点"), ("n.", "插座/插槽")]),
    "thread": ("θred", [("计.", "线程/话题楼"), ("n.", "线/线索"), ("v.", "穿线")]),
    "cluster": ("'klʌstə", [("计.", "计算集群/聚类"), ("n.", "簇/群"), ("v.", "聚集")]),
    "node": ("nəud", [("计.", "节点/网点"), ("n.", "结/节")]),
    "pipeline": ("'paiplain", [("计.", "流水线/管道/工作流"), ("n.", "管道/渠道")]),
    "sandbox": ("'sændbɒks", [("计.", "沙箱/隔离运行环境"), ("n.", "沙盒")]),
    "overlay": ("'əuvəlei", [("计.", "覆盖层/叠加配置"), ("v.", "覆盖/叠加")]),
    "mount": ("maunt", [("计.", "挂载文件系统"), ("v.", "安装/登上"), ("n.", "山峰/支架")]),
    "fallback": ("'fɔ:lbæk", [("计.", "回退/兜底降级方案"), ("n.", "退路/备选方案")]),
    "prompt": ("prɒmpt", [("计.", "提示词/命令提示符"), ("a.", "迅速的/及时的"), ("v.", "提示/促使")]),
    "agent": ("'eidʒənt", [("计.", "智能体/代理程序"), ("n.", "代理人/特工/介质")]),
    "benchmark": ("'bentʃmɑ:k", [("计.", "性能基准测试"), ("n.", "基准/标准")]),
    "throttle": ("'θrɒtl", [("计.", "限流/节流控制"), ("n.", "节气门/油门")]),
    "payload": ("'peiləud", [("计.", "有效载荷/报文体"), ("n.", "有效负载")]),
    "schema": ("'ski:mə", [("计.", "模式定义/输入方案/数据结构"), ("n.", "纲要/图式")]),
    "snippet": ("'snipit", [("计.", "代码片段"), ("n.", "片段/摘录")]),
    "artifact": ("'ɑ:tifækt", [("计.", "构建产物/文档产出"), ("n.", "人工制品/伪影")]),
    "upstream": ("'ʌp'stri:m", [("计.", "上游仓库/上游服务"), ("adv.", "向上游/逆流")]),
    "downstream": ("'daun'stri:m", [("计.", "下游依赖/下游服务"), ("adv.", "向下游/顺流")]),
}

CURATED_EN_EXPANSIONS: dict[str, list[tuple[str, str]]] = {
    "repo": [("repos", "复数"), ("repository", "全称"), ("repositories", "复数")],
    "onboot": [("on-boot", "连字符"), ("boot", "词根"), ("boots", "复数"), ("booted", "过去式"), ("booting", "进行时"), ("reboot", "派生")],
    "on-boot": [("onboot", "合并"), ("boot", "词根"), ("boots", "复数"), ("booted", "过去式"), ("booting", "进行时")],
    "onboarding": [("onboard", "词根"), ("onboarded", "过去式"), ("onboards", "三单"), ("offboarding", "反义")],
    "backport": [("backported", "过去式"), ("backporting", "进行时"), ("backports", "三单")],
    "unfollow": [("unfollowed", "过去式"), ("unfollowing", "进行时"), ("unfollows", "三单"), ("follow", "词根")],
    "rebase": [("rebased", "过去式"), ("rebasing", "进行时"), ("rebases", "三单")],
    "rerank": [("reranker", "派生·名"), ("reranking", "进行时"), ("reranked", "过去式"), ("reranks", "三单")],
    "donut": [("donuts", "复数"), ("doughnut", "变体"), ("doughnuts", "复数")],
    "ops": [("operations", "全称"), ("devops", "派生"), ("mlops", "派生")],
    "lxc": [("linux containers", "全称"), ("container", "相关")],
    "worktree": [("worktrees", "复数")],
    "webhook": [("webhooks", "复数")],
    "subagent": [("subagents", "复数"), ("agent", "词根")],
    "hotfix": [("hotfixes", "复数")],
    "symlink": [("symlinks", "复数"), ("symbolic link", "全称")],
    "cgroup": [("cgroups", "复数"), ("control group", "全称")],
    "submodule": [("submodules", "复数")],
    "passkey": [("passkeys", "复数")],
    "systemd": [("systemctl", "相关"), ("journalctl", "相关"), ("daemon", "相关")],
    "kubectl": [("kubernetes", "相关"), ("k8s", "缩·常用")],
    "key": [("keys", "复数"), ("keyed", "过去式"), ("keying", "进行时"), ("keyword", "派生")],
    "pod": [("pods", "复数"), ("podman", "相关"), ("container", "相关")],
}

CURATED_ZH_EN_OVERRIDES: dict[str, list[str]] = {
    "官方": ["official", "government", "authorities", "formal", "authoritative"],
    "部署": ["deploy", "deployment", "rollout", "provision", "dispose"],
    "延迟": ["latency", "delay", "lag", "postpone", "defer", "retard", "procrastinate"],
    "容错": ["fault tolerance", "fault-tolerant", "resilience", "error tolerance", "fail-safe"],
    "开机启动": ["on boot", "autostart", "onboot", "on-boot", "boot startup", "startup"],
    "自启": ["autostart", "onboot", "on-boot", "auto-launch", "startup"],
    "开机自启": ["autostart", "on boot", "onboot", "boot startup"],
    "入职": ["onboarding", "onboard", "join", "commence employment", "enter a company"],
    "上手": ["onboarding", "get started", "ramp up", "quickstart", "get the hang of"],
    "代码仓库": ["repo", "repository", "codebase", "git repo"],
    "仓库": ["repo", "repository", "warehouse", "depot", "storehouse", "storage"],
    "变基": ["rebase", "git rebase"],
    "重排": ["rerank", "reranking", "reorder", "rearrange", "resequence"],
    "取消关注": ["unfollow", "unsubscribe"],
    "反向移植": ["backport", "backporting"],
    "守护进程": ["daemon", "systemd", "background service"],
    "甜甜圈": ["donut", "doughnut"],
    "补丁": ["patch", "hotfix", "patches", "fix"],
    "容器": ["container", "pod", "lxc", "vessel", "receptacle"],
    "工作树": ["worktree", "working tree"],
    "子代理": ["subagent", "sub-agent"],
    "子智能体": ["subagent", "sub-agent"],
    "网络钩子": ["webhook", "callback"],
    "预编辑": ["preedit", "pre-edit", "composition"],
    "热部署": ["hot deploy", "hot reload", "live reload", "hotfix"],
    "热修复": ["hotfix", "hot patch", "emergency fix"],
    "回滚": ["rollback", "revert", "roll back"],
    "灰度发布": ["canary release", "rollout", "staged rollout", "gray release"],
    "幂等": ["idempotent", "idempotency"],
    "可观测性": ["observability", "telemetry", "monitoring"],
    "故障转移": ["failover", "disaster recovery"],
    "服务器": ["server", "host", "node", "daemon"],
    "启动": ["start", "launch", "boot", "startup", "activate", "initiate", "enable", "trigger"],
    "配置": ["config", "configuration", "configure", "setup", "settings", "profile"],
    "缓存": ["cache", "caching", "buffer", "memoize"],
    "同步": ["sync", "synchronize", "synchronization", "syncthing"],
    "代理": ["proxy", "agent", "delegate", "broker"],
    "镜像": ["image", "mirror", "snapshot", "replica"],
    "鉴权": ["auth", "authentication", "authorization", "oauth"],
    "权限": ["permission", "privilege", "access control", "rbac", "authority"],
    "日志": ["log", "logging", "journal", "changelog", "audit log"],
    "索引": ["index", "indexing", "lookup", "catalog"],
    "分词": ["tokenize", "tokenization", "segmentation", "word segmentation"],
    "词典": ["dictionary", "dict", "lexicon", "vocabulary", "glossary"],
    "输入法": ["ime", "input method", "rime", "fcitx", "fcitx5"],
    "复盘": ["postmortem", "retrospective", "review", "debrief"],
    "值班": ["oncall", "on-call", "on duty", "duty"],
    "软链接": ["symlink", "symbolic link", "soft link"],
    "硬链接": ["hardlink", "hard link"],
    "沙箱": ["sandbox", "isolated environment"],
    "流水线": ["pipeline", "workflow", "ci/cd"],
    "基准测试": ["benchmark", "benchmarking"],
    "限流": ["rate limit", "throttle", "throttling", "backpressure"],
    "防抖": ["debounce", "debouncing"],
    "分片": ["sharding", "shard", "partitioning"],
    "冷启动": ["cold start", "coldstart"],
    "上游": ["upstream"],
    "下游": ["downstream"],
    "挂载": ["mount", "mounting"],
    "卸载": ["unmount", "uninstall", "remove"],
    "兜底": ["fallback", "backstop", "safety net"],
    "回退": ["fallback", "rollback", "revert"],
    "双拼": ["shuangpin", "double pinyin"],
    "内核": ["kernel", "core"],
    "线程": ["thread", "worker thread"],
    "进程": ["process", "daemon", "task"],
    "协程": ["coroutine", "goroutine", "fiber"],
    "集群": ["cluster", "fleet"],
    "节点": ["node", "host", "peer"],
    "分支": ["branch", "fork"],
    "合并": ["merge", "combine", "consolidate", "coalesce"],
    "提交": ["commit", "submit", "push"],
}

# =============================================================================
# Helpers
# =============================================================================
RE_SINGLE_EN_COMPLETION = re.compile(r"^[A-Za-z][A-Za-z0-9'-]{2,31}$")
RE_PURE_ALPHA = re.compile(r"^[a-z]{3,28}$")
RE_POS_PREFIX = re.compile(
    r"^(?:\[([^\]]{1,6})\]\s*|(n|v|vt|vi|a|adj|adv|prep|conj|pron|num|art|int|interj|abbr|aux|modal|pl|pref|suff|det|phr)\.\s*)",
    re.IGNORECASE,
)
RE_HAN_ONLY = re.compile(r"^[\u4e00-\u9fff]+$")
RE_PAREN = re.compile(r"（[^）]*）|\([^)]*\)|\[[^\]]*\]|【[^】]*】|<[^>]*>|〈[^〉]*〉")
RE_SPLIT_ZH = re.compile(r"[,，;；/、\n]+")

# 3-letter Xiaohe / Pinyin codes to guard from low-value English completion noise
EXCLUDED_COMPLETION_WORDS = {"preboot"}

POS_MAP = {
    "计": "计.",
    "电": "电.",
    "医": "医.",
    "化": "化.",
    "生": "生.",
    "数": "数.",
    "物": "物.",
    "法": "法.",
    "经": "经.",
    "机": "机.",
    "建": "建.",
    "军": "军.",
    "音": "音.",
    "体": "体.",
    "地": "地.",
    "史": "史.",
    "天": "天.",
    "农": "农.",
    "矿": "矿.",
    "纺": "纺.",
    "美": "美.",
    "英": "英.",
    "口": "口.",
    "古": "古.",
    "俗": "俗.",
    "俚": "俚.",
}

EXCHANGE_LABELS = {
    "s": "复数",
    "p": "过去式",
    "d": "过去分词",
    "i": "进行时",
    "3": "三单",
    "r": "比较级",
    "t": "最高级",
    "0": "原形",
}


def sha256_file(path: Path) -> str:
    h = hashlib.sha256()
    with path.open("rb") as f:
        for chunk in iter(lambda: f.read(1 << 20), b""):
            h.update(chunk)
    return h.hexdigest()


def clean_tsv_field(s: str) -> str:
    if not s:
        return ""
    return re.sub(r"[\t\r\n]+", " ", s).strip()


def normalize_en_word(s: str) -> str:
    return clean_tsv_field(s).lower()


def normalize_en_phrase(s: str) -> str:
    s = clean_tsv_field(s)
    s = re.sub(r"\s+", " ", s)
    return s.lower()


def clean_gloss_text(text: str, max_chars: int = 64) -> str:
    """Clean raw ECDICT translation line into concise '/'-separated Chinese glosses."""
    t = clean_tsv_field(text)
    if not t:
        return ""
    # Replace Chinese/English commas and semicolons outside parens gently
    parts = [p.strip() for p in re.split(r"[,，;；]+", t) if p.strip()]
    out: list[str] = []
    seen: set[str] = set()
    total_len = 0
    for p in parts:
        # Collapse whitespace
        p = re.sub(r"\s+", " ", p).strip(" .;；,，/")
        if not p or p in seen:
            continue
        if out and total_len + len(p) + 1 > max_chars:
            break
        seen.add(p)
        out.append(p)
        total_len += len(p) + 1
        if len(out) >= 4:
            break
    if not out and parts:
        first = parts[0].strip(" .;；,，/")
        if len(first) > max_chars:
            first = first[: max_chars - 1] + "…"
        return first
    return "/".join(out)


def parse_ecdict_translation(raw_tr: str) -> list[tuple[str, str]]:
    """Parse ECDICT multi-line translation field into up to 3 concise (label, meaning) groups."""
    if not raw_tr:
        return []
    # ECDICT stores literal '\n' inside CSV strings
    lines = raw_tr.replace("\\n", "\n").splitlines()
    parsed: list[tuple[int, str, str]] = []
    seen_pairs: set[tuple[str, str]] = set()

    for idx, line in enumerate(lines):
        line = clean_tsv_field(line)
        if not line:
            continue
        # Skip pure reference-only lines if we already have meanings
        label = ""
        rest = line
        m = RE_POS_PREFIX.match(line)
        if m:
            if m.group(1):
                tag = m.group(1).strip()
                label = POS_MAP.get(tag, tag + ".")
            elif m.group(2):
                pos = m.group(2).lower()
                if pos == "adj":
                    pos = "a"
                label = pos + "."
            rest = line[m.end() :].strip()
        gloss = clean_gloss_text(rest, max_chars=56)
        if not gloss:
            continue
        key = (label, gloss)
        if key in seen_pairs:
            continue
        seen_pairs.add(key)
        # Prioritize [计] technical glosses and core POS (n./v./a./adv.)
        prio = 10 + idx
        if label == "计.":
            prio = 0
        elif label in ("n.", "v.", "vt.", "vi.", "a.", "adv.", "abbr."):
            prio = 2 + idx
        elif label in ("医.", "化.", "生.", "矿.", "古."):
            prio = 20 + idx
        parsed.append((prio, label, gloss))

    parsed.sort(key=lambda x: x[0])
    # Merge same-label groups if compact, keep up to 3 groups
    result: list[tuple[str, str]] = []
    for _, lbl, gl in parsed:
        if len(result) >= 3:
            break
        result.append((lbl, gl))
    return result


def parse_fscd(path: Path) -> dict[str, int]:
    """Parse Fcitx5 FSCD0000 spell dictionary -> {word: uint16_weight}."""
    if not path.exists():
        return {}
    data = path.read_bytes()
    if len(data) < 12 or data[:8] != b"FSCD0000":
        raise ValueError(f"Unexpected FSCD header in {path}")
    count = struct.unpack("<I", data[8:12])[0]
    pos = 12
    out: dict[str, int] = {}
    for _ in range(count):
        wt = struct.unpack("<H", data[pos : pos + 2])[0]
        pos += 2
        nul = data.index(b"\x00", pos)
        word = data[pos:nul].decode("utf-8", errors="replace")
        pos = nul + 1
        out[word] = wt
    return out


def load_en_dict_yaml(path: Path) -> set[str]:
    """Load existing lowercase words from untouched upstream dicts/en.dict.yaml."""
    existing: set[str] = set()
    in_body = False
    with path.open("r", encoding="utf-8") as f:
        for line in f:
            line = line.rstrip("\r\n")
            if not in_body:
                if line == "...":
                    in_body = True
                continue
            if not line or line.startswith("#"):
                continue
            parts = line.split("\t")
            if parts[0]:
                existing.add(parts[0].strip().lower())
    return existing


def load_customphrase(path: Path) -> set[str]:
    words: set[str] = set()
    if not path.exists():
        return words
    with path.open("r", encoding="utf-8", errors="replace") as f:
        for line in f:
            line = line.strip()
            if not line or line.startswith("#") or "=" not in line:
                continue
            w = line.split("=", 1)[1].strip()
            if w:
                words.add(w)
    return words


def load_english_translation_dict(path: Path) -> dict[str, tuple[str, list[tuple[str, str]]]]:
    """Load existing english-translation.dict -> {lower_word: (phonetic, [(label, trans), ...])}."""
    out: dict[str, tuple[str, list[tuple[str, str]]]] = {}
    if not path.exists():
        return out
    with path.open("r", encoding="utf-8", errors="replace") as f:
        for line in f:
            line = line.rstrip("\r\n")
            if not line or line.startswith("#") or "\t" not in line:
                continue
            parts = line.split("\t")
            w = normalize_en_word(parts[0])
            if not w:
                continue
            label = clean_tsv_field(parts[1]) if len(parts) > 1 else ""
            trans = clean_tsv_field(parts[2]) if len(parts) > 2 else ""
            ph = clean_tsv_field(parts[3]) if len(parts) > 3 else ""
            if len(parts) == 2:
                label, trans = "", clean_tsv_field(parts[1])
            if not trans and not ph:
                continue
            cur_ph, cur_m = out.get(w, ("", []))
            if not cur_ph and ph:
                cur_ph = ph
            if trans and (label, trans) not in cur_m and len(cur_m) < 3:
                cur_m.append((label, trans))
            out[w] = (cur_ph, cur_m)
    return out


def load_english_chinese_txt(path: Path) -> dict[str, str]:
    """Load Wanxiang lua/data/english_chinese.txt, demoting lines <= 85 periodic-table elements."""
    out: dict[str, str] = {}
    header_only: set[str] = set()
    if not path.exists():
        return out
    with path.open("r", encoding="utf-8", errors="replace") as f:
        for lineno, line in enumerate(f, 1):
            line = line.rstrip("\r\n")
            if not line or line.startswith("#") or "\t" not in line:
                continue
            parts = [clean_tsv_field(p) for p in line.split("\t")]
            w = parts[0].lower()
            glosses = [p for p in parts[1:] if p]
            if not w or not glosses:
                continue
            joined = "/".join(dict.fromkeys(glosses))
            if w not in out:
                out[w] = joined
                if lineno <= 85:
                    header_only.add(w)
            else:
                if w in header_only and lineno > 85:
                    header_only.discard(w)
                    merged = list(dict.fromkeys(joined.split("/") + out[w].split("/")))
                    out[w] = "/".join(merged[:5])
                else:
                    merged = list(dict.fromkeys(out[w].split("/") + joined.split("/")))
                    out[w] = "/".join(merged[:5])
    return out


def load_english_expansion_dict(path: Path) -> dict[str, list[tuple[str, str]]]:
    """Load existing english-expansion.dict -> {norm_phrase: [(val, lbl), ...]}."""
    out: dict[str, list[tuple[str, str]]] = {}
    if not path.exists():
        return out
    with path.open("r", encoding="utf-8", errors="replace") as f:
        for line in f:
            line = line.rstrip("\r\n")
            if not line or line.startswith("#"):
                continue
            parts = line.split("\t")
            if len(parts) < 3:
                continue
            src = normalize_en_phrase(parts[0])
            val = clean_tsv_field(parts[1])
            lbl = clean_tsv_field(parts[2])
            if not src or not val or not lbl:
                continue
            lst = out.setdefault(src, [])
            if not any(v == val for v, _ in lst):
                lst.append((val, lbl))
    return out


def load_zh_en_dict(path: Path) -> dict[str, list[str]]:
    out: dict[str, list[str]] = {}
    if not path.exists():
        return out
    with path.open("r", encoding="utf-8", errors="replace") as f:
        for line in f:
            line = line.rstrip("\r\n")
            if not line or line.startswith("#") or "\t" not in line:
                continue
            parts = line.split("\t")
            if len(parts) != 2:
                continue
            zh = clean_tsv_field(parts[0])
            en = clean_tsv_field(parts[1])
            if zh and en:
                out.setdefault(zh, []).append(en)
    return out


def is_clean_completion_word(w: str) -> bool:
    if not w or w.lower() in EXCLUDED_COMPLETION_WORDS:
        return False
    if not RE_SINGLE_EN_COMPLETION.match(w):
        return False
    if w.startswith("'") or w.endswith("'") or w.startswith("-") or w.endswith("-"):
        return False
    if "--" in w or "''" in w:
        return False
    # Exclude possessive 's bloat (e.g. aardvark's)
    if w.lower().endswith("'s"):
        return False
    alpha_cnt = sum(1 for c in w if c.isalpha())
    if alpha_cnt < 2:
        return False
    return True


def is_clean_cedict_gloss(g: str) -> str | None:
    """Clean a single CC-CEDICT gloss segment into a concise English candidate, or None."""
    g = g.strip()
    if not g:
        return None
    low = g.lower()
    if low.startswith((
        "cl:", "see ", "see also ", "variant of ", "old variant of ",
        "erhua variant", "surname ", "abbr. for ", "abbr. to ",
        "used in ", "also written ", "also pr. ", "same as ",
        "lit. ", "fig. ", "e.g. ", "i.e. ", "(bound form)", "(literary)",
    )):
        return None
    # Strip leading parenthetical domain/grammar tags like (computing), (coll.), (Tw)
    g = re.sub(r"^(?:\([^)]{1,24}\)\s*)+", "", g).strip()
    # Strip trailing parenthetical notes
    g = re.sub(r"\s*\([^)]*\)\s*$", "", g).strip()
    # Strip leading "to " for concise verb glosses? Keep only if clean!
    if g.lower().startswith("to ") and len(g.split()) <= 3:
        g = g[3:].strip()
    g = g.strip(" .;,\"'")
    if not g or len(g) < 2 or len(g) > 32:
        return None
    words = g.split()
    if len(words) > 3:
        return None
    if not re.match(r"^[A-Za-z][A-Za-z0-9' -]*$", g):
        return None
    if any(tok in ("sth", "sb", "etc", "oneself", "one's") for tok in [w.lower().strip(".") for w in words]):
        return None
    return g


def load_cedict(path: Path) -> dict[str, list[str]]:
    """Extract concise simplified-Chinese -> English glosses from CC-CEDICT."""
    out: dict[str, list[str]] = {}
    if not path.exists():
        return out
    opener = gzip.open if path.suffix == ".gz" else open
    line_re = re.compile(r"^(\S+)\s+(\S+)\s+\[[^\]]+\]\s+/(.+)/\s*$")
    with opener(path, "rt", encoding="utf-8", errors="replace") as f:
        for line in f:
            if not line or line.startswith("#"):
                continue
            m = line_re.match(line.strip())
            if not m:
                continue
            simp = m.group(2).strip()
            if not simp or len(simp) > 8:
                continue
            raw_defs = m.group(3).split("/")
            cands: list[str] = []
            seen: set[str] = set()
            for raw_d in raw_defs:
                for sub_d in raw_d.split(";"):
                    cg = is_clean_cedict_gloss(sub_d)
                    if cg and cg.lower() not in seen:
                        seen.add(cg.lower())
                        cands.append(cg)
            if cands:
                dst = out.setdefault(simp, [])
                for c in cands:
                    if not any(x.lower() == c.lower() for x in dst):
                        dst.append(c)
    return out


def extract_zh_terms_from_ecdict_trans(raw_tr: str, allow_single_han: bool) -> list[tuple[str, int]]:
    """Extract clean Chinese headwords with position index from ECDICT translation."""
    if not raw_tr:
        return []
    lines = raw_tr.replace("\\n", "\n").splitlines()
    terms: list[tuple[str, int]] = []
    seen: set[str] = set()
    pos_idx = 0
    for line in lines:
        line = clean_tsv_field(line)
        if not line:
            continue
        m = RE_POS_PREFIX.match(line)
        is_tech = False
        if m:
            if m.group(1) == "计":
                is_tech = True
            line = line[m.end() :].strip()
        # Strip parentheticals & bracket annotations
        cleaned = RE_PAREN.sub("", line)
        for seg in RE_SPLIT_ZH.split(cleaned):
            seg = seg.strip(" .·~…\"'“”‘’：:?!！？")
            if not seg:
                continue
            # Only pure Han characters (no English/punctuation/clauses)
            if not RE_HAN_ONLY.match(seg):
                continue
            slen = len(seg)
            if slen < 2:
                if not (allow_single_han and slen == 1):
                    continue
            elif slen > 5:
                continue
            # Skip overly vague or particle-trailing fragments when reversing
            if slen >= 3 and seg.endswith(("的", "地", "得", "了", "着", "过", "者", "人")):
                # Keep 2-char words ending with these? Above checks slen >= 3.
                # Allow well-formed 3-char technical nouns like 开发者/管理者? Skip trailing 的/地/得/了/着/过.
                if seg.endswith(("的", "地", "得", "了", "着", "过")):
                    continue
            if seg not in seen:
                seen.add(seg)
                # Tech glosses get slightly better pos_idx
                terms.append((seg, 0 if is_tech else pos_idx))
                pos_idx += 1
    return terms


def main() -> int:
    parser = argparse.ArgumentParser(description="Build comprehensive offline Rime English & Zh-En dictionaries.")
    parser.add_argument("--sources-dir", required=True, type=Path, help="Directory with ecdict.csv, en_dict.fscd, etc.")
    parser.add_argument("--en-dict-yaml", required=True, type=Path, help="Path to untouched upstream dicts/en.dict.yaml")
    parser.add_argument("--out-dir", required=True, type=Path, help="Output directory for generated dictionaries")
    args = parser.parse_args()

    t0 = time.monotonic()
    src: Path = args.sources_dir
    out: Path = args.out_dir
    out.mkdir(parents=True, exist_ok=True)

    print("[1/6] Loading upstream dicts/en.dict.yaml and auxiliary sources...")
    upstream_en_lower = load_en_dict_yaml(args.en_dict_yaml)
    fscd_words = parse_fscd(src / "en_dict.fscd")
    customphrase_words = load_customphrase(src / "customphrase")
    en_trans_existing = load_english_translation_dict(src / "english-translation.dict")
    en_ec_txt = load_english_chinese_txt(src / "english_chinese.txt")
    en_expand_existing = load_english_expansion_dict(src / "english-expansion.dict")
    zh_en_existing = load_zh_en_dict(src / "chinese-english.dict")
    zh_en_prev = load_zh_en_dict(src / "chinese-english.dict.previous")
    cedict_map = load_cedict(src / "cedict_ts.u8.gz")

    print(
        f"  Loaded: upstream_en={len(upstream_en_lower)}, fscd={len(fscd_words)}, "
        f"en_trans_old={len(en_trans_existing)}, ec_txt={len(en_ec_txt)}, "
        f"en_expand_old={len(en_expand_existing)}, zh_en_old={len(zh_en_existing)}, "
        f"zh_en_prev={len(zh_en_prev)}, cedict={len(cedict_map)}"
    )

    # =========================================================================
    # [2/6] Stream ECDICT (770k+ rows): populate en_full, en_ext candidates,
    #       en_expand inflections, en_fuzzy_vocab, and zh->en reverse pool.
    # =========================================================================
    print("[2/6] Streaming full ECDICT (ecdict.csv)...")
    ecdict_path = src / "ecdict.csv"
    if not ecdict_path.exists():
        print(f"ERROR: missing {ecdict_path}", file=sys.stderr)
        return 1

    # Full English -> (phonetic, [(label, trans), ...])
    en_full: dict[str, tuple[str, list[tuple[str, str]]]] = {}
    # Completion extension candidates: lower -> (display_word, weight)
    en_ext: dict[str, tuple[str, int]] = {}
    # Fuzzy high-frequency vocab: lower_alpha -> tier (1=core, 2=common, 3=medium)
    fuzzy_vocab: dict[str, int] = {}
    # Frequency rank map for scoring zh->en candidates: lower -> rank (smaller = more frequent)
    en_freq_rank: dict[str, int] = {}
    # Valid known English words set (for cleaning zh_en_prev typos like "serer")
    valid_en_words: set[str] = set(upstream_en_lower)
    # Reverse Zh->En candidates from ECDICT: zh -> list[(score_tuple, en_word)]
    ecdict_zh_rev: dict[str, list[tuple[tuple[int, int, int, int], str]]] = defaultdict(list)
    # ECDICT exchange reverse/forward
    en_expand: dict[str, list[tuple[str, str]]] = {k: list(v) for k, v in en_expand_existing.items()}

    def add_ext(word: str, weight: int) -> None:
        if not is_clean_completion_word(word):
            return
        wl = word.lower()
        if wl in upstream_en_lower or wl in EXCLUDED_COMPLETION_WORDS:
            return
        prev = en_ext.get(wl)
        if prev is None or weight > prev[1]:
            # Prefer lowercase if previous was all-caps or this weight is higher
            disp = word
            if prev is not None and prev[0].islower() and not word.islower():
                disp = prev[0]
            en_ext[wl] = (disp, weight)

    def add_fuzzy(word_lower: str, tier: int) -> None:
        if word_lower in EXCLUDED_COMPLETION_WORDS:
            return
        if not RE_PURE_ALPHA.match(word_lower):
            return
        prev = fuzzy_vocab.get(word_lower)
        if prev is None or tier < prev:
            fuzzy_vocab[word_lower] = tier

    def add_expand_edge(src_key: str, val: str, lbl: str) -> None:
        if not src_key or not val or not lbl or src_key == val.lower():
            return
        lst = en_expand.setdefault(src_key, [])
        if len(lst) >= 24:
            return
        val_low = val.lower()
        for ev, _ in lst:
            if ev.lower() == val_low:
                return
        lst.append((val, lbl))

    ecdict_rows = 0
    ecdict_with_trans = 0
    ecdict_rev_words = 0

    with ecdict_path.open("r", encoding="utf-8", errors="replace", newline="") as f:
        reader = csv.DictReader(f)
        for row in reader:
            ecdict_rows += 1
            raw_w = clean_tsv_field(row.get("word") or "")
            if not raw_w:
                continue
            wl = raw_w.lower()
            if wl in EXCLUDED_COMPLETION_WORDS:
                continue
            ph = clean_tsv_field(row.get("phonetic") or "")
            raw_tr = row.get("translation") or ""
            ex = clean_tsv_field(row.get("exchange") or "")
            tag = clean_tsv_field(row.get("tag") or "")
            ox = clean_tsv_field(row.get("oxford") or "")
            col_s = clean_tsv_field(row.get("collins") or "")
            col = int(col_s) if col_s.isdigit() else 0
            frq_s = clean_tsv_field(row.get("frq") or "")
            bnc_s = clean_tsv_field(row.get("bnc") or "")
            frq = int(frq_s) if frq_s.isdigit() else 0
            bnc = int(bnc_s) if bnc_s.isdigit() else 0

            valid_en_words.add(wl)

            # Best frequency rank (smaller is more frequent)
            best_rank = 999999
            if frq > 0 and frq < best_rank:
                best_rank = frq
            if bnc > 0 and bnc < best_rank:
                best_rank = bnc
            if best_rank < 999999:
                old_r = en_freq_rank.get(wl, 999999)
                if best_rank < old_r:
                    en_freq_rank[wl] = best_rank

            has_auth = bool(frq > 0 or bnc > 0 or tag or ox or col > 0)

            # 1) Parse ECDICT translation into en_full
            groups = parse_ecdict_translation(raw_tr)
            if groups or ph:
                ecdict_with_trans += 1
                prev_entry = en_full.get(wl)
                if prev_entry is None:
                    en_full[wl] = (ph, groups)
                else:
                    p_ph, p_gr = prev_entry
                    new_ph = p_ph or ph
                    if not p_gr and groups:
                        en_full[wl] = (new_ph, groups)
                    elif new_ph != p_ph:
                        en_full[wl] = (new_ph, p_gr)

            # 2) Parse ECDICT exchange into en_expand (both directions)
            if ex:
                lemma = None
                for part in ex.split("/"):
                    if ":" not in part:
                        continue
                    code, target = part.split(":", 1)
                    code = code.strip()
                    target = clean_tsv_field(target)
                    if not target:
                        continue
                    if code == "0":
                        lemma = target
                        add_expand_edge(wl, target, "原形")
                    elif code in EXCHANGE_LABELS:
                        add_expand_edge(wl, target, EXCHANGE_LABELS[code])
                        # Reverse link: inflection -> base form
                        if " " not in raw_w:
                            add_expand_edge(target.lower(), raw_w, "原形")
                if lemma and " " not in raw_w:
                    # Also check code 1 tags (like 1:s / 1:p / 1:d / 1:i) for lemma -> word
                    for part in ex.split("/"):
                        if part.startswith("1:"):
                            inf_tags = part[2:].strip()
                            for ch in inf_tags:
                                if ch in EXCHANGE_LABELS and ch != "0":
                                    add_expand_edge(lemma.lower(), raw_w, EXCHANGE_LABELS[ch])
                                    break

            # 3) Rime native completion candidates from ECDICT
            if is_clean_completion_word(raw_w):
                if has_auth:
                    wt = 10
                    if best_rank < 999999:
                        wt = max(8, min(6000, int(180000 / (best_rank + 30))))
                    if ox == "1" or col >= 4 or "zk" in tag or "gk" in tag or "cet4" in tag:
                        wt = max(wt, 260)
                    elif tag or col >= 2:
                        wt = max(wt, 90)
                    # For 3-letter words, require clear frequency or exam tag (avoid obscure 3-letter acronyms)
                    if len(raw_w) == 3:
                        if best_rank <= 25000 or ox == "1" or col >= 2 or tag:
                            add_ext(raw_w.lower() if raw_w.islower() else raw_w, min(wt, 1200))
                    else:
                        add_ext(raw_w, wt)
                elif len(raw_w) >= 4 and ex and groups and raw_w[0].islower():
                    add_ext(raw_w, 15)

            # 4) Fuzzy vocab (high-frequency pure alpha words)
            if RE_PURE_ALPHA.match(wl):
                if best_rank <= 5000 or ox == "1" or col >= 3:
                    add_fuzzy(wl, 1)
                elif best_rank <= 25000 or tag or col >= 1:
                    add_fuzzy(wl, 2)
                elif best_rank < 999999:
                    add_fuzzy(wl, 3)

            # 5) Reverse Zh->En extraction from high-quality ECDICT words
            # Include all freq/tag words + clean phonetic single words + [计] technical phrases
            is_tech_phrase = ("[计]" in raw_tr) and (len(raw_w.split()) <= 3) and (len(raw_w) <= 32)
            is_good_single = (
                " " not in raw_w
                and 2 <= len(raw_w) <= 24
                and re.match(r"^[A-Za-z][A-Za-z0-9'-]*$", raw_w) is not None
                and not raw_w.endswith("'s")
            )
            if raw_tr and ((is_good_single and (has_auth or (ph and raw_w[0].islower()))) or is_tech_phrase):
                ecdict_rev_words += 1
                allow_1char = best_rank <= 3000 or ox == "1"
                zh_terms = extract_zh_terms_from_ecdict_trans(raw_tr, allow_single_han=allow_1char)
                # Tier for reverse scoring: smaller is better
                if ox == "1" or col >= 4 or best_rank <= 3000:
                    f_tier = 1
                elif best_rank <= 15000 or tag or col >= 2:
                    f_tier = 2
                elif best_rank < 999999 or is_tech_phrase:
                    f_tier = 3
                else:
                    f_tier = 4
                for zh, pos_idx in zh_terms:
                    # Only take top glosses for lower-frequency words to prevent noisy tail pollution
                    if f_tier >= 4 and pos_idx > 2:
                        continue
                    if f_tier == 3 and pos_idx > 4:
                        continue
                    score = (f_tier, pos_idx, best_rank, len(raw_w))
                    ecdict_zh_rev[zh].append((score, raw_w))

    print(
        f"  ECDICT processed: rows={ecdict_rows}, with_trans_or_ph={ecdict_with_trans}, "
        f"rev_source_words={ecdict_rev_words}, rev_zh_keys={len(ecdict_zh_rev)}"
    )

    # =========================================================================
    # [3/6] Merge existing high-value translations, FSCD words, curated IT terms
    # =========================================================================
    print("[3/6] Merging existing translations, FSCD words, and curated modern IT overrides...")

    # Merge english_chinese.txt into en_full (fill missing or append unique concise gloss)
    for w, gloss in en_ec_txt.items():
        if w in EXCLUDED_COMPLETION_WORDS:
            continue
        valid_en_words.add(w)
        if w not in en_full:
            en_full[w] = ("", [("", gloss)])
        else:
            ph, grs = en_full[w]
            if not grs:
                en_full[w] = (ph, [("", gloss)])
        if len(w) >= 4 and RE_PURE_ALPHA.match(w):
            add_ext(w, 12)

    # Merge existing english-translation.dict with PRIORITY over raw ECDICT
    # (preserves curated [计] technical glosses, OEWN disambiguated meanings, and clean phonetics)
    for w, (ph, grs) in en_trans_existing.items():
        if w in EXCLUDED_COMPLETION_WORDS:
            continue
        valid_en_words.add(w)
        if w not in en_full:
            en_full[w] = (ph, grs)
        else:
            old_ph, old_grs = en_full[w]
            final_ph = ph or old_ph
            # Keep existing english-translation.dict groups first (already curated), supplement up to 3 from ECDICT
            merged = list(grs)
            seen_g = {(l, t) for l, t in merged}
            for l, t in old_grs:
                if len(merged) >= 3:
                    break
                if (l, t) not in seen_g:
                    seen_g.add((l, t))
                    merged.append((l, t))
            en_full[w] = (final_ph, merged)

    # Apply curated translation overrides on existing words (highest priority!)
    for w, (ph, grs) in CURATED_TRANS_ONLY_OVERRIDES.items():
        old_ph, old_grs = en_full.get(w, ("", []))
        final_ph = ph or old_ph
        merged = list(grs)
        seen_g = {(l, t) for l, t in merged}
        for l, t in old_grs:
            if len(merged) >= 3:
                break
            if (l, t) not in seen_g:
                seen_g.add((l, t))
                merged.append((l, t))
        en_full[w] = (final_ph, merged)

    # Apply curated modern IT entries (completion + translation + fuzzy tier 1)
    for w, wt, ph, grs in CURATED_TECH_ENTRIES:
        wl = w.lower()
        valid_en_words.add(wl)
        add_ext(w, wt)
        add_fuzzy(wl, 1)
        en_freq_rank[wl] = min(en_freq_rank.get(wl, 999999), 800)
        old_ph, old_grs = en_full.get(wl, ("", []))
        final_ph = ph or old_ph
        merged = list(grs)
        seen_g = {(l, t) for l, t in merged}
        for l, t in old_grs:
            if len(merged) >= 3:
                break
            if (l, t) not in seen_g:
                seen_g.add((l, t))
                merged.append((l, t))
        en_full[wl] = (final_ph, merged)

    # Apply curated English expansions (prepended ahead of existing/ECDICT)
    for src_w, items in CURATED_EN_EXPANSIONS.items():
        existing = en_expand.get(src_w, [])
        merged: list[tuple[str, str]] = []
        seen_v: set[str] = set()
        for v, l in items + existing:
            vl = v.lower()
            if vl not in seen_v:
                seen_v.add(vl)
                merged.append((v, l))
        en_expand[src_w] = merged[:24]

    # Merge FSCD missing words into en_ext & fuzzy_vocab
    fscd_added = 0
    for w, fwt in fscd_words.items():
        wl = w.lower()
        if wl in EXCLUDED_COMPLETION_WORDS:
            continue
        valid_en_words.add(wl)
        if not is_clean_completion_word(w):
            continue
        if len(w) == 3 and fwt < 22000:
            continue
        # Map FSCD uint16 weight smoothly onto Rime scale
        rime_wt = max(4, int(((fwt / 65535.0) ** 3) * 1500))
        if wl not in upstream_en_lower:
            prev = en_ext.get(wl)
            if prev is None:
                fscd_added += 1
            add_ext(w, rime_wt)
        if RE_PURE_ALPHA.match(wl):
            if fwt >= 40000:
                add_fuzzy(wl, 2)
            elif fwt >= 22000:
                add_fuzzy(wl, 3)

    # Merge customphrase (rime-ice exact lowercase words)
    for w in customphrase_words:
        wl = w.lower()
        if len(w) >= 4 and is_clean_completion_word(w):
            add_ext(w, 40)
            if RE_PURE_ALPHA.match(wl):
                add_fuzzy(wl, 3)

    # =========================================================================
    # [4/6] Build expanded Zh->En dictionary (zh_en_full.tsv)
    # =========================================================================
    print("[4/6] Merging & ranking expanded Zh->En dictionary...")
    zh_en_final: dict[str, list[str]] = {}
    MAX_ZH_EN_CANDS = 20

    # Existing core Chinese keys (before adding new reverse keys)
    base_zh_keys = set(CURATED_ZH_EN_OVERRIDES.keys()) | set(zh_en_existing.keys()) | set(cedict_map.keys())
    # Also enrich zh_en from english_chinese.txt (71k Wanxiang common words)
    for w, gloss in en_ec_txt.items():
        if w in EXCLUDED_COMPLETION_WORDS or " " in w or len(w) < 2 or len(w) > 24:
            continue
        if not re.match(r"^[a-z][a-z0-9'-]*$", w):
            continue
        rank = en_freq_rank.get(w, 999999)
        tier = 1 if rank <= 3000 else (2 if rank <= 15000 else 3)
        for pos_idx, seg in enumerate(gloss.split("/")):
            seg = seg.strip()
            if RE_HAN_ONLY.match(seg) and 2 <= len(seg) <= 5:
                ecdict_zh_rev[seg].append(((tier, pos_idx, rank, len(w)), w))

    # Filter reverse-only new Chinese keys: only create brand-new keys backed by freq/tag (f_tier <= 2) or >=2 distinct English candidates
    all_zh_keys = set(base_zh_keys)
    for zh, rev_list in ecdict_zh_rev.items():
        if zh in all_zh_keys:
            continue
        if any(sc[0] <= 2 for sc, _ in rev_list) or len({c.lower() for _, c in rev_list}) >= 2:
            all_zh_keys.add(zh)
    for zh in zh_en_prev:
        if zh in all_zh_keys:
            continue
        if len(zh_en_prev[zh]) >= 2:
            all_zh_keys.add(zh)

    def en_quality_ok(cand: str) -> bool:
        c = clean_tsv_field(cand)
        if not c or len(c) > 48:
            return False
        # Filter single-word typos (like "serer") not in any known English dict unless multi-word phrase
        if " " not in c and "-" not in c:
            cl = c.lower()
            if cl not in valid_en_words and cl not in en_full:
                return False
        return True

    # Known bogus typos in legacy chinese-english.dict (not intended translations)
    ZH_EN_BLOCKLIST = {("服务器", "serer")}

    for zh in all_zh_keys:
        if not zh or len(zh) > 12:
            continue
        chosen: list[str] = []
        seen_low: set[str] = set()

        def push(cand: str, check_valid: bool = False) -> None:
            if len(chosen) >= MAX_ZH_EN_CANDS:
                return
            c = clean_tsv_field(cand)
            if not c or (zh, c.lower()) in ZH_EN_BLOCKLIST:
                return
            if check_valid and not en_quality_ok(c):
                return
            cl = c.lower()
            if cl in seen_low:
                return
            seen_low.add(cl)
            chosen.append(c)

        # Tier 0: Curated modern engineering & daily overrides
        if zh in CURATED_ZH_EN_OVERRIDES:
            for c in CURATED_ZH_EN_OVERRIDES[zh]:
                push(c, check_valid=False)

        # Tier 1: Existing chinese-english.dict (validated against known English words to drop typos like 'serer')
        if zh in zh_en_existing:
            for c in zh_en_existing[zh]:
                push(c, check_valid=True)

        # Tier 2: CC-CEDICT clean concise glosses
        if zh in cedict_map:
            for c in cedict_map[zh]:
                push(c, check_valid=False)

        # Tier 3: ECDICT frequency-ranked reverse matches (dramatically enriches 1-2 candidate entries!)
        if zh in ecdict_zh_rev:
            rev_list = ecdict_zh_rev[zh]
            rev_list.sort(key=lambda x: x[0])
            for _, c in rev_list:
                if len(chosen) >= MAX_ZH_EN_CANDS:
                    break
                push(c, check_valid=False)

        # Tier 4: Previous chinese-english.dict.previous validated extras
        if zh in zh_en_prev and len(chosen) < MAX_ZH_EN_CANDS:
            for c in zh_en_prev[zh]:
                push(c, check_valid=True)

        if chosen:
            zh_en_final[zh] = chosen

    # =========================================================================
    # [5/6] Write outputs strictly sorted by raw UTF-8 byte order
    # =========================================================================
    print("[5/6] Writing sorted output files...")

    # 5a. en_ext_ylang.dict.yaml
    ext_yaml_path = out / "en_ext_ylang.dict.yaml"
    ext_items = sorted(en_ext.values(), key=lambda x: (-x[1], x[0].lower(), x[0]))
    with ext_yaml_path.open("w", encoding="utf-8", newline="\n") as f:
        f.write("# Rime dictionary\n")
        f.write("# encoding: utf-8\n")
        f.write("# Generated by build-comprehensive-dicts.py (reproducible)\n")
        f.write("---\n")
        f.write("name: en_ext_ylang\n")
        f.write('version: "1.0"\n')
        f.write("sort: by_weight\n")
        f.write("...\n")
        for word, wt in ext_items:
            # If a hyphenated word collides under derive/[-]// with a non-hyphenated word
            # (e.g. on-boot vs onboot), share the non-hyphenated code with lower weight so
            # TableTranslator ranks the exact non-hyphenated form strictly #1.
            code = word
            out_wt = wt
            if "-" in word:
                flat = word.replace("-", "")
                flat_low = flat.lower()
                if flat_low in en_ext:
                    code = flat
                    out_wt = min(wt, max(1, en_ext[flat_low][1] // 5))
                elif flat_low in upstream_en_lower:
                    code = flat
                    out_wt = min(wt, 5)
            f.write(f"{word}\t{code}\t{out_wt}\n")

    # 5b. en_full.tsv (strict UTF-8 byte-sorted, 0 header lines)
    en_full_path = out / "en_full.tsv"
    en_full_keys = sorted(en_full.keys(), key=lambda k: k.encode("utf-8"))
    en_full_ph_cnt = 0
    with en_full_path.open("w", encoding="utf-8", newline="\n") as f:
        for k in en_full_keys:
            ph, grs = en_full[k]
            if ph:
                en_full_ph_cnt += 1
            cols = [k, clean_tsv_field(ph)]
            for lbl, tr in grs[:3]:
                cols.append(clean_tsv_field(lbl))
                cols.append(clean_tsv_field(tr))
            f.write("\t".join(cols) + "\n")

    # 5c. en_expand_full.tsv (strict UTF-8 byte-sorted, 0 header lines)
    en_expand_path = out / "en_expand_full.tsv"
    en_expand_keys = sorted(en_expand.keys(), key=lambda k: k.encode("utf-8"))
    en_expand_pairs = 0
    with en_expand_path.open("w", encoding="utf-8", newline="\n") as f:
        for k in en_expand_keys:
            pairs = en_expand[k][:20]
            if not pairs:
                continue
            cols = [k]
            for v, l in pairs:
                cols.append(clean_tsv_field(v))
                cols.append(clean_tsv_field(l))
            en_expand_pairs += len(pairs)
            f.write("\t".join(cols) + "\n")

    # 5d. zh_en_full.tsv (strict UTF-8 byte-sorted, 0 header lines)
    zh_en_path = out / "zh_en_full.tsv"
    zh_en_keys = sorted(zh_en_final.keys(), key=lambda k: k.encode("utf-8"))
    zh_en_total_pairs = 0
    zh_en_le2 = 0
    with zh_en_path.open("w", encoding="utf-8", newline="\n") as f:
        for k in zh_en_keys:
            cands = zh_en_final[k]
            zh_en_total_pairs += len(cands)
            if len(cands) <= 2:
                zh_en_le2 += 1
            f.write(k + "\t" + "\t".join(cands) + "\n")

    # 5e. en_fuzzy_vocab.txt (only keep words that exist in en_full)
    fuzzy_path = out / "en_fuzzy_vocab.txt"
    fuzzy_keys = sorted(k for k in fuzzy_vocab.keys() if k in en_full)
    with fuzzy_path.open("w", encoding="utf-8", newline="\n") as f:
        for k in fuzzy_keys:
            f.write(f"{k}\t{fuzzy_vocab[k]}\n")

    # =========================================================================
    # [6/6] Verify strict UTF-8 byte sort invariants & emit manifest
    # =========================================================================
    print("[6/6] Verifying strict UTF-8 byte-order sort invariants...")
    for p in (en_full_path, en_expand_path, zh_en_path):
        prev_k = b""
        n_lines = 0
        with p.open("rb") as f:
            for raw_line in f:
                n_lines += 1
                tab = raw_line.find(b"\t")
                assert tab > 0, f"Malformed line #{n_lines} in {p}"
                cur_k = raw_line[:tab]
                assert cur_k > prev_k, f"Sort violation at line #{n_lines} in {p}: {cur_k!r} <= {prev_k!r}"
                prev_k = cur_k
        print(f"  OK {p.name}: {n_lines:,} unique sorted keys, {p.stat().st_size / (1024*1024):.2f} MiB")

    # Compare enrichment on the original 134,896 chinese-english.dict keys
    old_keys_new_cnts = [len(zh_en_final[k]) for k in zh_en_existing if k in zh_en_final]
    old_keys_avg = (sum(old_keys_new_cnts) / len(old_keys_new_cnts)) if old_keys_new_cnts else 0.0
    old_keys_le2 = sum(1 for c in old_keys_new_cnts if c <= 2)

    # Check common 2-char zh_en richness too
    zh_2char = [len(zh_en_final[k]) for k in zh_en_keys if len(k) == 2 and RE_HAN_ONLY.match(k)]
    zh_2char_avg = (sum(zh_2char) / len(zh_2char)) if zh_2char else 0.0
    zh_2char_le2 = sum(1 for c in zh_2char if c <= 2)

    manifest = {
        "built_at": time.strftime("%Y-%m-%dT%H:%M:%S%z"),
        "elapsed_sec": round(time.monotonic() - t0, 2),
        "completion": {
            "upstream_en_words": len(upstream_en_lower),
            "ext_added_words": len(ext_items),
            "fscd_unique_added": fscd_added,
            "total_completion_words": len(upstream_en_lower) + len(ext_items),
            "ext_yaml_bytes": ext_yaml_path.stat().st_size,
            "ext_yaml_sha256": sha256_file(ext_yaml_path),
        },
        "en_full": {
            "entries": len(en_full_keys),
            "with_phonetic": en_full_ph_cnt,
            "bytes": en_full_path.stat().st_size,
            "sha256": sha256_file(en_full_path),
        },
        "en_expand_full": {
            "entries": len(en_expand_keys),
            "total_expansions": en_expand_pairs,
            "bytes": en_expand_path.stat().st_size,
            "sha256": sha256_file(en_expand_path),
        },
        "zh_en_full": {
            "entries": len(zh_en_keys),
            "total_candidates": zh_en_total_pairs,
            "avg_candidates": round(zh_en_total_pairs / max(len(zh_en_keys), 1), 2),
            "le2_count": zh_en_le2,
            "le2_pct": round(100.0 * zh_en_le2 / max(len(zh_en_keys), 1), 2),
            "orig_135k_avg_candidates": round(old_keys_avg, 2),
            "orig_135k_le2_pct": round(100.0 * old_keys_le2 / max(len(old_keys_new_cnts), 1), 2),
            "han2_entries": len(zh_2char),
            "han2_avg_candidates": round(zh_2char_avg, 2),
            "han2_le2_pct": round(100.0 * zh_2char_le2 / max(len(zh_2char), 1), 2),
            "bytes": zh_en_path.stat().st_size,
            "sha256": sha256_file(zh_en_path),
        },
        "en_fuzzy_vocab": {
            "entries": len(fuzzy_keys),
            "bytes": fuzzy_path.stat().st_size,
            "sha256": sha256_file(fuzzy_path),
        },
    }
    manifest_path = out / "build-manifest.json"
    manifest_path.write_text(json.dumps(manifest, indent=2, ensure_ascii=False) + "\n", encoding="utf-8")

    print("\n=== BUILD SUMMARY ===")
    print(json.dumps(manifest, indent=2, ensure_ascii=False))

    # Print spot checks
    print("\n=== SPOT CHECKS ===")
    for w in ["repo", "onboarding", "onboot", "on-boot", "donut", "unfollow", "backport", "rebase", "ops", "lxc", "systemd", "key", "pod", "patch", "computer", "preboot"]:
        e = en_full.get(w)
        ext_w = en_ext.get(w)
        print(f"  EN[{w}]: in_upstream={w in upstream_en_lower} ext={ext_w} trans={e}")
    for z in ["官方", "部署", "延迟", "开机启动", "容错", "入职", "启动", "补丁", "服务器", "配置", "缓存"]:
        print(f"  ZH[{z}] ({len(zh_en_final.get(z, []))}): {zh_en_final.get(z, [])[:8]}")

    return 0


if __name__ == "__main__":
    raise SystemExit(main())
