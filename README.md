# yagent

基于 Java 17 构建的命令行 Coding Agent，面向日常编码、代码库阅读理解、缺陷排查与自动化重构场景。

## 核心特性

- **实时代码探索与精确编辑**：内置 `glob_files`、`grep_code`、`read_file`、`edit_file`、`write_file`、`execute_command` 等工具，支持派发上下文隔离的只读子 Agent（`spawn_agent`）做大范围代码调研。
- **只读规划模式（`/plan`）**：先用只读工具梳理代码并给出改动方案，确认后再进入执行阶段，需求不明确时先提问确认。
- **多模型热切换与多模态输入**：支持智谱 GLM、DeepSeek、Anthropic Claude、Kimi、阶跃星辰 StepFun 等模型，支持剪贴板粘贴或 `@image:` 传入图片。
- **多层执行安全与回滚**：macOS（Seatbelt）与 Linux（bubblewrap）默认启用进程级命令沙箱，配合路径围栏、HITL 人工审批、操作审计日志，以及基于 JGit 的每轮自动快照与 `/restore` 一键回滚。
- **可扩展生态与多端入口**：支持 MCP 协议（stdio / Streamable HTTP）、Chrome DevTools 浏览器会话联动、Skill 技能按需加载、Hooks 生命周期钩子，并提供本地 HTTP Runtime API 与微信扫码远程交互通道。

## 环境要求

- **JDK**：17 及以上
- **构建工具**：Maven 3.8+
- **可选依赖**：`ripgrep`（`rg`，用于加速 `grep_code` 搜索；未安装时自动回退 Java 内置扫描）

## 快速开始

### 1. 配置 API Key

复制环境变量模板并填入至少一个模型服务商的 API Key（`.env` 已在 `.gitignore` 中排除，请勿将真实密钥提交到仓库）：

```bash
cp .env.example .env
```

编辑 `.env`，按需填写任一 API Key（完整配置项见 `.env.example`）：

```ini
GLM_API_KEY=your_api_key_here
# DEEPSEEK_API_KEY=your_deepseek_api_key_here
# ANTHROPIC_API_KEY=your_anthropic_api_key_here
# KIMI_API_KEY=your_kimi_api_key_here
# STEP_API_KEY=your_step_api_key_here
```

也可以直接通过环境变量导出，无需创建 `.env` 文件：

```bash
export GLM_API_KEY=your_api_key_here
```

### 2. 编译打包

日常打包默认跳过测试，直接生成可执行胖包：

```bash
mvn clean package
```

### 3. 启动运行

```bash
# 启动交互式终端（默认模式）
java -jar target/yagent-1.0-SNAPSHOT.jar
```

其他可选运行方式：

```bash
# 启动本地 HTTP Runtime API 服务（仅监听 127.0.0.1，需指定访问密钥）
PAICLI_RUNTIME_API_KEY=your_local_api_key \
  java -jar target/yagent-1.0-SNAPSHOT.jar serve --http --port 8080

# 扫码绑定并启动微信远程会话通道（默认关闭，需主动绑定）
java -jar target/yagent-1.0-SNAPSHOT.jar wechat setup
java -jar target/yagent-1.0-SNAPSHOT.jar wechat start
```

## 常用交互命令

在终端启动后，输入 `/` 可触发命令提示与 `Tab` 补全：

| 命令 | 说明 |
| :--- | :--- |
| `/plan [任务]` | 进入只读规划模式，输出方案经回车批准后再执行改动 |
| `/model <名称>` | 切换模型或服务商（如 `/model glm-5.3`、`/model deepseek`、`/model claude`） |
| `/thinking <级别>` | 调整推理强度（`low` / `high` / `max` / `off`） |
| `/balance` | 查询当前模型账户余额或资源包余量 |
| `/hitl [on\|off]` | 查看或开关危险操作人工审批 |
| `/policy` | 查看路径围栏、命令沙箱与安全策略状态 |
| `/snapshot` / `/restore <N>` | 查看自动快照记录，或回滚到最近第 N 轮之前的工作区状态 |
| `/memory` / `/save <内容>` | 查看管理长期记忆，或手动保存项目稳定事实（`--global` 保存全局偏好） |
| `/init` | 为当前仓库生成项目级约定文件 `PAI.md` |
| `/mcp` / `/browser` | 管理 MCP 服务状态，或连接/断开本机 Chrome 调试会话 |
| `/skill` / `/hooks` | 查看已加载的技能模块与生命周期钩子配置 |
| `/resume [会话ID]` | 查看最近会话记录并恢复历史上下文 |
| `/compact` / `/clear` | 手动触发上下文摘要压缩，或清空当前会话消息 |
| `/exit` | 退出程序 |

此外，提问时支持用 `@相对路径` 直接附带项目文件上下文，或用 `@image:路径` 附带本地图片。

## 开发与测试

```bash
# 常规快速回归测试
mvn test -Pquick

# 运行单个测试类
mvn test -Dtest=CliCommandParserTest -DskipTests=false

# 全量回归测试
mvn test -DskipTests=false
```
