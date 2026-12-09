# AiAgentDemo — 领域无关的生产级 Agent 引擎

> 一个基于 Spring Boot + LangChain4j + DeepSeek + Milvus 的生产级智能 Agent 引擎。核心设计是 **「领域无关引擎 + 领域插件」**：引擎负责编排、推理、记忆、反思与治理，具体业务通过插件的 5 个抽象接口接入。切换领域只需更换插件包并修改一个配置项，引擎层无需改动一行代码。
>
> 内建混合检索、五级上下文压缩、分层记忆、多子 Agent 协作、反思闭环、SSE 流式输出、请求取消与熔断降级。

![Java](https://img.shields.io/badge/Java-17+-blue.svg)
![Spring Boot](https://img.shields.io/badge/Spring%20Boot-4.0.6-brightgreen.svg)
![LangChain4j](https://img.shields.io/badge/LangChain4j-1.23.0-orange.svg)
![Milvus](https://img.shields.io/badge/Milvus-2.5+-blueviolet.svg)
![License](https://img.shields.io/badge/License-MIT-yellow.svg)

---

## ✨ 核心特性

- **领域无关的引擎架构**：5 个抽象接口（`DomainConfig` / `RetrievalResult` / `DocumentParser` / `ToolPlugin` / `ISubAgent`）解耦业务；新增一个领域插件包、修改 `agent.domain.name` 即可切换，引擎层零改动。
- **混合检索**：语义检索（Milvus 稠密向量）+ 关键词检索（BM25 稀疏向量 / Lucene），RRF 融合排序；领域可自定义重排策略。
- **大模型分层封装**：按 `CallType` 选档（主力 / 推理 / 廉价），每档独立熔断，低档熔断时自动降级到主力档。
- **分层记忆体系**：短期记忆（`ChatMemory` 按 `sessionId` 隔离，支持内存 / Redis 切换）、长期记忆（Milvus 向量库，写入前去重）、工作记忆（跟踪复杂任务的多步执行状态）。
- **无损上下文压缩**：五级降级压缩（工具输出清理 → 实体抢救 → 剪枝 → 合并短消息 → 摘要 → 硬截断），配合 `HistoryStore` 归档被丢弃消息，支持历史原话精确回查，并保证消息序列绝对合法（不产生孤立 tool 消息、避免大模型 API 报 400）。
- **多子 Agent 协作**：`explore`（探索）/ `verify`（验证）/ `plan`（规划）；LLM 结构化路由 + 关键词兜底，路由结果可审计；子 Agent 声明适用领域，调度器按领域过滤。
- **流式与取消**：SSE 逐 token 推送，事件覆盖 `meta` / `token` / `plan` / `tool_calls` / `done` / `error` / `cancelled`；`CancellationToken` 支持按 `requestId` 或 `sessionId` 取消，取消时主动断开 OkHttp 连接与 SSE 流。
- **反思闭环**：LLM 输出后自动评估（多维度加权评分），未达标触发自动修正（最多 3 轮，带时间上限）。
- **生产级防御**：入口层（API Key 鉴权、DTO 参数校验、Resilience4j 限流）、执行层（AOP 切面统一管控工具调用：超时、截断、计数、防死循环）、依赖层（Milvus / LLM 熔断降级）、停机层（优雅停机，拒绝新请求 + 等待在跑请求 + 超时统一取消 + 释放连接池与信号量）。
- **可观测性**：全链路 TraceId、Prometheus 指标、Actuator 健康检查。
- **双服务架构（大脑 + 手脚）**：`allagent`（大脑）负责编排、推理、记忆、反思；`agentmcp`（手脚）是无状态工具执行服务。确定性编排走 HTTP 直连，AI 自主调用走 MCP，按场景选择协议。

---

## 🏗️ 系统架构

### 分层架构

```text
┌─────────────────────────────────────────────────────────┐
│                        接入层                            │
│  · /api/chat          同步对话（返回正文 + 引用）          │
│  · /api/chat/stream   SSE 流式对话                       │
│  · /api/chat/cancel   请求取消                           │
│  · /debug/**          领域专用调试接口（仅本地可用）        │
└────────────────────────────┬────────────────────────────┘
                             │
┌────────────────────────────▼────────────────────────────┐
│              引擎层（领域无关，可复用）                    │
│  ┌───────────────────────────────────────────────────┐  │
│  │ CodeAgentLoopService（主循环）                      │  │
│  │ · 双层限流 · 状态追踪 · 记忆装配 · 反思闭环          │  │
│  │ · CancellationToken 透传 · 优雅停机                 │  │
│  └───────────────────────────────────────────────────┘  │
│  ┌────────────┐ ┌────────────┐ ┌────────────┐           │
│  │ 上下文压缩  │ │ 子 Agent   │ │ 工具调用    │           │
│  │(含历史归档) │ │ 路由(3级)  │ │ AOP 守卫    │           │
│  └────────────┘ └────────────┘ └────────────┘           │
│  ┌────────────┐ ┌────────────┐ ┌────────────┐           │
│  │ 长期记忆    │ │ 自我评估    │ │ 熔断降级 /  │           │
│  │            │ │            │ │ 分层路由    │           │
│  └────────────┘ └────────────┘ └────────────┘           │
└────────────────────────────┬────────────────────────────┘
                             │ 接口注入
┌────────────────────────────▼────────────────────────────┐
│                  领域插件层（可替换）                      │
│  · 实现 5 个抽象接口，承载具体领域逻辑                     │
│  · 示例：代码助手插件、合同审查插件                        │
└────────────────────────────┬────────────────────────────┘
                             │
┌────────────────────────────▼────────────────────────────┐
│                  工具服务层（agentmcp）                   │
│  · 文档解析（Word / PDF） · 内容切分 · 文档导出            │
│  · 外部数据查询代理                                       │
└────────────────────────────┬────────────────────────────┘
                             │
┌────────────────────────────▼────────────────────────────┐
│                        存储层                            │
│  Milvus（向量） · MySQL（业务数据） · Redis（会话）        │
│  Lucene（关键词） · HistoryStore（历史归档）              │
└─────────────────────────────────────────────────────────┘
```

### 主执行流程

```text
用户请求
    │
    ▼
① 入口层安全（API Key 鉴权 → 参数校验 → 限流）
    │
    ▼
② 会话与记忆准备（ChatMemory 按 sessionId 缓存，防并发冲突）
    │
    ▼
③ 状态追踪与指代消解（UserStateTracker 解析“第二个”等指代）
    │
    ▼
④ 上下文压缩与归档（五级降级 → 被丢弃消息存入 HistoryStore → 固化原话）
    │
    ▼
⑤ 复杂任务规划（isComplexTask 判定 → PlanSubAgent，走推理档模型）
    │
    ▼
⑥ 长期记忆召回（Milvus chat_memory，注入 System Prompt）
    │
    ▼
⑦ 调用 LLM Agent（AOP 切面拦截所有工具调用，超时 / 截断保护）
    │  · 全程轮询 CancellationToken，命中即抛 CancelledException
    │  · 同步返回，或经 SSE 逐 token 推送
    ├── 直接回答
    ├── 调工具（领域工具 / MCP 工具）
    └── 委托子 Agent（explore / verify / plan）
    │
    ▼
⑧ 反思闭环（评估 → 未达标 → 自动修正，走推理档模型）
    │
    ▼
⑨ 写回记忆 + 审计 + 返回（取消 / 异常路径统一释放令牌与信号量）
```

---

## 🔌 领域切换能力

引擎层通过 **5 个抽象接口** 与领域解耦：

| 抽象接口 | 作用 |
| --- | --- |
| `DomainConfig` | System Prompt / 领域标识配置化 |
| `RetrievalResult` | 通用检索结果接口，领域数据类实现它 |
| `DocumentParser` | 文档解析器插件，按领域和扩展名动态选择 |
| `ToolPlugin` | 工具集插件，按领域动态装配 |
| `ISubAgent.getDomain()` | 子 Agent 声明适用领域，调度器按领域过滤 |

切换领域只需三步：

1. 新增领域插件包（实现上述接口）；
2. 修改 `application.yml` 中的 `agent.domain.name`；
3. 引擎层零改动。

---

## 🧠 模型分层路由

同一个 `DeepSeekModel` 实例内部按 `CallType` 选择模型档位，互不干扰：

| 档位 | 配置键 | 承接的 CallType | 熔断行为 |
| --- | --- | --- | --- |
| 主力（main） | `deepseek.chat.model.main` | `MAIN_CHAT` / `TOOL_CALL` | 最后一层，熔断直接抛 `ModelCircuitOpenException` |
| 推理（reasoning） | `deepseek.chat.model.reasoning` | `EVALUATION` / `PLAN` | 熔断自动降级到主力档 |
| 廉价（cheap） | `deepseek.chat.model.cheap` | `ROUTING` / `SUMMARY` | 熔断自动降级到主力档 |

- 熔断器按模型名各自独立（`CircuitBreakerRegistry` + 按模型名索引）。
- 后两档未配置时自动回退到主力档，兼容老的 `deepseek.model-name` 单模型配置。

---

## 🧩 核心模块说明（引擎层，领域无关）

| 类 | 作用 |
| --- | --- |
| `CodeAgentLoopService` | Agent 主循环：双层限流、会话记忆缓存、状态追踪、反思闭环、取消令牌透传、优雅停机 |
| `ContextCompressor` | 五级降级上下文压缩，配合 `HistoryStore` 归档 |
| `UserStateTracker` | 指代消解与多轮状态追踪 |
| `SubAgentRoutingService` | 子 Agent 路由（LLM 结构化 + 关键词兜底） |
| `ToolCallGuard` / `ToolCallAspect` | 工具调用守卫：超时、计数、截断、防死循环 |
| `LongTermMemoryService` | 长期记忆：写入前去重 |
| `SelfEvaluationService` | 自我评估：多维度加权评分 |
| `AutoFixerService` | 自动修正：最多 3 轮 |
| `SessionManager` / `SessionStore` | 会话管理：内存 / Redis 切换 |
| `DeepSeekModel` | LLM 封装：三档路由、独立熔断、SSE 流式、Temperature 按场景控制 |
| `CancellationToken` | 协作式请求取消 |

**工具服务层（agentmcp，无状态）** 对外提供文档解析、内容切分、文档导出与外部数据查询等通用能力，由领域插件按需组合调用；该服务不接入大模型，所有智能决策留在 `allagent`。

---

## 🔧 扩展指南

### 新增一个领域

1. 实现 5 个抽象接口：`DomainConfig` / `RetrievalResult` / `DocumentParser` / `ToolPlugin` / `ISubAgent`；
2. 在 `application.yml` 新增 profile（如 `application-xxx.yml`）；
3. 修改 `agent.domain.name` 即可切换，引擎层零改动。

### 新增一个子 Agent

```java
@Component
@ConditionalOnProperty(name = "agent.domain.name", havingValue = "code", matchIfMissing = true)
public class RefactorSubAgent implements ISubAgent {

    @Override public String getName() { return "refactor"; }
    @Override public String getDomain() { return "code"; }
    @Override public String getCapability() { return "重构专家"; }
    @Override public List<String> getRoutingKeywords() { return List.of("重构"); }
    @Override public SubAgentResult execute(String task, Map<String, Object> context) { /* ... */ }
}
```

无需修改路由代码——`SubAgentRoutingService` 启动时自动收集关键词。

### 新增一个工具

只需添加 LangChain4j 的 `@Tool` 注解，`ToolCallAspect` 切面会自动接管超时、计数与截断。

---

## 🚀 快速开始

### 环境要求

| 组件 | 版本 | 说明 |
| --- | --- | --- |
| JDK | 17+ | |
| Maven | 3.8+ | |
| Milvus | 2.5+ | 向量库（BM25 需 2.5+） |
| MySQL | 8.0+ | 业务数据存储（部分领域插件需要） |
| Redis | 6.0+ | 可选，会话持久化 |
| DeepSeek API | — | LLM 推理 |
| Ollama / 硅基流动 | — | Embedding 模型 |

### 1. 启动基础设施

```bash
# Milvus
docker run -d --name milvus-standalone \
  -p 19530:19530 -p 9091:9091 \
  milvusdb/milvus:v2.5.0 standalone

# MySQL（部分领域插件需要）
docker run -d --name law-mysql -p 3306:3306 \
  -e MYSQL_ROOT_PASSWORD=root \
  -e MYSQL_DATABASE=law_agent \
  mysql:8.0

# Redis（可选）
docker run -d --name redis -p 6379:6379 redis:latest
```

### 2. 启动 agentmcp（工具服务，8082）

```bash
cd agentmcp
./mvnw clean package -DskipTests
java -jar target/toolsmcp-*.jar
```

### 3. 启动 allagent（引擎，8001）

```bash
cd allagent
./mvnw clean package -DskipTests
java -jar target/ai-agent-demo-*.jar --spring.profiles.active=law
```

启动后访问 `http://localhost:8001/actuator/health` 确认状态。

---

## 📡 API 使用

业务请求需携带 `X-API-Key` Header（默认 `test-api-key-123`）。

### 基础对话（自动判定新老会话）

```bash
curl -X POST http://localhost:8001/api/chat \
  -H "Content-Type: application/json" \
  -H "X-API-Key: test-api-key-123" \
  -d '{"message": "帮我搜索用户登录相关的代码", "requestId": "req-20261209-001"}'
```

`requestId` 为可选的客户端幂等 ID：同一 ID 在 TTL（默认 10 分钟）内只执行一次，
重试会直接回放首次结果；相同 ID 的并发请求返回 409。不传则保持原行为。

### 流式对话（SSE）

```bash
curl -N "http://localhost:8001/api/chat/stream?message=帮我搜索用户登录相关的代码&sessionId=session-abc123&requestId=req-20261209-002" \
  -H "X-API-Key: test-api-key-123"
```

流式接口同样支持 `requestId`：同一 ID 在途时重复请求会立即收到 `error` 事件并结束，
不会重复执行、重复计费。

| 事件名 | 含义 |
| --- | --- |
| `meta` | 首帧，回传 sessionId |
| `token` | 增量文本片段 |
| `plan` / `event` | 状态事件 |
| `tool_calls` | 工具调用列表 |
| `done` | 全部完成 |
| `error` | 异常结束 |
| `cancelled` | 请求被取消 |

### 请求取消

```bash
curl -X POST http://localhost:8001/api/chat/cancel \
  -H "Content-Type: application/json" \
  -H "X-API-Key: test-api-key-123" \
  -d '{"sessionId": "session-abc123"}'
```

### 健康检查与监控

```bash
curl http://localhost:8001/actuator/health
curl http://localhost:8001/actuator/prometheus
```

---

## ⚠️ 安全与生产注意事项

- 🔐 **API Key 与 Token**：通过环境变量注入，切勿硬编码提交到仓库。
- 🛡️ **路径越界检查**：文档解析工具有路径越界检查，务必配置合理的文件存放目录。
- 🚦 **生产环境**：启动时加上 `--spring.profiles.active=prod`，`/debug` 接口将被自动屏蔽。
- ⚡ **熔断**：所有外部依赖（Milvus、LLM）均配有 Resilience4j 熔断。
- 🩺 **K8s 探针**：`/actuator/health` 涵盖 Milvus、MySQL、LLM 连通性。
- ♻️ **优雅停机**：开启 `server.shutdown: graceful`。
- 🛑 **请求取消**：基于协作式令牌，不会打断第三方线程。
- 🧩 **协议选择**：确定性编排用 HTTP 直连，AI 自主调用走 MCP，按场景选协议。

---

## 🧩 领域插件（示例）

引擎本身不承载任何业务逻辑。仓库内附有两个示例插件（代码助手、合同审查），用于验证「同一套引擎、零改动切换领域」的能力，并作为接入新领域时的参考实现。业务细节请参阅对应插件包及其文档。

---

## 🗺️ Roadmap

### 引擎层（通用能力）

- [x] 混合检索（稠密 + BM25 + RRF）
- [x] 五级上下文压缩 + 历史归档
- [x] 三层记忆体系
- [x] 多子 Agent 协作与路由
- [x] 反思闭环（评估 + 自动修正）
- [x] 领域无关架构
- [x] API Key 鉴权 + DTO 参数校验
- [x] Redis 会话持久化
- [x] 工具调用 AOP 统一横切
- [x] 可观测性（traceId + Prometheus）
- [x] 熔断降级
- [x] 优雅停机
- [x] SSE 流式输出
- [x] 模型分层路由
- [x] 请求取消（CancellationToken）
- [x] 双服务架构（大脑 + 手脚）
- [x] 请求幂等去重（requestId 回放 / 流式与合同审查单飞）
- [x] Cross-Encoder 检索精排（可配置开启，失败自动降级）
- [ ] 补充单元测试与 CI/CD

### 领域插件

- [x] 随仓库提供两个示例插件，验证领域切换与插件接入路径
- [ ] 持续扩充插件样例与接入文档

---

## 📄 License

MIT License

## 🙏 参考

- [LangChain4j](https://github.com/langchain4j/langchain4j)
- [Milvus](https://github.com/milvus-io/milvus)
- [DeepSeek](https://www.deepseek.com/)
- [Spring AI MCP](https://docs.spring.io/spring-ai/reference/api/mcp/mcp-overview.html)
- [JavaParser](https://github.com/javaparser/javaparser)
